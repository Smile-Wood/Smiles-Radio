package radiosmile.client.radio;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.imageio.ImageIO;

import net.minecraft.client.Minecraft;

import radiosmile.client.audio.HttpAudioClient;
import radiosmile.client.config.RadioClientConfig;
import radiosmile.radio.IconLibrary;

/**
 * 频道图标的客户端拉取：<b>HTTP 优先，失败回退 S2C</b>。
 *
 * <h2>两条通道</h2>
 * <ul>
 *   <li>HTTP：{@code GET http://<host>:<port>/icon/<频道 id>/<像素>}，走服务端
 *       已经开着的音频端口，不占 Minecraft 的主通道；</li>
 *   <li>S2C：{@code C2S_REQUEST_ICON} → {@code S2C_ICON}，HTTP 不可用时用它，
 *       服务端同样按请求的像素出图。</li>
 * </ul>
 * 两条路都只回<b>请求的那一档</b>，客户端不猜服务端会给什么。
 *
 * <h2>渐进式（{@code fastIcon}，BETA，默认关）</h2>
 * 一次要 64px 的图，肉眼要等整张到齐才看得到东西。开启后改成爬楼梯：
 * 先要 1/16 的像素（边长 1/4，{@code 64 -> 16}）立刻上屏，再要 1/4
 * （{@code 32}），最后要满档。每一档到达都重新注册纹理，绘制侧因为
 * 一直按「纹理实际尺寸」传参，会自动把新图缩放铺满同一个 16×16 方框——
 * 观感就是同一张图先糊后清，而不是先空一块再突然出现。
 *
 * <h2>为什么用「已显示档位」驱动，而不是给每个请求配回调</h2>
 * 请求与响应的对应关系在这里很难保持：HTTP 有同步返回值，S2C 没有；
 * 玩家中途改 GUI 缩放会让目标档变化；切换频道还会让旧响应晚到。
 * 这里只维护一个「这个频道已经显示到第几档」（{@link #SHOWN}），
 * 每帧渲染时算「下一个该爬的档位」并请求。响应晚到或错位最多让某一次
 * 判断偏旧，下一帧就会自己纠正——不需要取消、不需要令牌、不会卡死。
 *
 * <h2>为什么按「可见行」懒加载</h2>
 * 一屏十几行、频道多的时候有几十上百个。打开界面就把所有图标拉一遍，
 * 是几十个请求、几百 KB；而玩家通常只看前几行。这里在渲染循环里对
 * <b>即将画出来的行</b>调用 {@link #request(String)}，滚动到哪就拉到哪。
 *
 * <h2>中途改 GUI 缩放</h2>
 * 目标档每帧按 {@code 16 × getGuiScale()} 重算（{@link #wantedPixels()}），
 * 缩放调大后下一帧就自动去要更大的一档，不需要任何通知。新图到达之前
 * 旧纹理照常绘制：绘制侧固定画 16×16 个 GUI 单位、按纹理实际尺寸传源矩形，
 * 所以低清图只是被拉伸，不会缺一块也不会错位。
 *
 * <p>响应按<b>面积只升不降</b>使用：缩放刚变大时，上一档的小图可能还在路上，
 * 它回来得比新目标早，贴上去就是「清楚一下又变糊」；这种小图只推进档位、
 * 不动纹理。真正换了图标（{@code invalidate}）是例外，那时允许小图直接顶掉，
 * 否则换了地址后会一直显示上一张。
 */
public final class ClientIconLoader {
	/**
	 * 正在请求中的档位：频道 -> 像素。
	 *
	 * <p>存「档位」而不只是一个占位集合：响应回来时靠它知道
	 * 「刚才那一次要的是多少像素」，从而正确推进 {@link #SHOWN}。
	 * 每个频道同一时刻最多一个请求在飞（阶梯是串行的），所以不会打架。
	 */
	private static final java.util.Map<String, Integer> IN_FLIGHT = new ConcurrentHashMap<>();

	/**
	 * 本次会话里确认「没有图标」的频道。
	 *
	 * <p>服务端对没有图标的频道回空字节；如果不记住这一点，渲染循环每帧
	 * 都会再请求一次，等于把「一个不存在的图标」变成持续的网络风暴。
	 * 重新打开界面时 {@link #resetMissing()} 会清掉，留一次重试机会。
	 */
	private static final Set<String> MISSING = ConcurrentHashMap.newKeySet();

	/**
	 * 已经上屏的<b>档位</b>（不是图片实际边长）。
	 *
	 * <p>两者可能不同：原图只有 24×24 时服务端不会放大，实际边长是 24，
	 * 但它已经满足了 32 这一档的需求。用实际边长判断会导致「每帧都重请求」，
	 * 所以这里记「曾经请求并成功上屏的档位」。
	 */
	private static final java.util.Map<String, Integer> SHOWN = new ConcurrentHashMap<>();

	/**
	 * 「下次到货无条件替换纹理」的频道。
	 *
	 * <p>正常换档只会往上爬，所以比当前更小的图没有价值（见
	 * {@code ClientRadioData.acceptIcon} 的只升不降）。但 {@link #invalidate}
	 * 是<b>图标内容变了</b>：新图的第一档可能就比旧图小，严格只升不降会一直
	 * 显示旧图标。这类频道打一次标记，下一张（哪怕 16px）直接顶掉。
	 */
	private static final Set<String> FORCE_REPLACE = ConcurrentHashMap.newKeySet();

	/**
	 * 拉取线程。
	 *
	 * <p>用「调度」而不是普通线程池：S2C 兜底没有完成回调，
	 * 得靠一个超时把 {@link #IN_FLIGHT} 里的占位清掉，否则一次丢包
	 * 会让那个频道此后再也不重试。
	 */
	private static final ScheduledExecutorService EXECUTOR =
			new ScheduledThreadPoolExecutor(2, runnable -> {
				Thread thread = new Thread(runnable, "RadioSmile-IconClient");
				thread.setDaemon(true);
				return thread;
			});

	private ClientIconLoader() {
	}

	/**
	 * 当前界面真正需要多少像素的图标。
	 *
	 * <p>列表里按 16×16 个 GUI 单位绘制，物理像素 = 16 × GUI 缩放。
	 * 取不小于需求的最小档位：1 倍 16、2 倍 32、3 倍 48→64、4 倍 64。
	 */
	public static int wantedPixels() {
		double scale;
		try {
			scale = Minecraft.getInstance().getWindow().getGuiScale();
		} catch (Throwable t) {
			scale = 2.0;
		}
		return snapUp((int) Math.ceil(16.0 * scale));
	}

	/**
	 * 按需拉取某个频道的图标（幂等，可从渲染循环每帧调用）。
	 *
	 * <p>已经有足够大的图就直接返回；否则发起<b>下一个该爬的档位</b>。
	 * 目标档位随 GUI 缩放与配置变化，每次进来都重新算，不需要额外通知。
	 */
	public static void request(String stationId) {
		if (stationId == null || stationId.isBlank() || MISSING.contains(stationId)) {
			return;
		}
		int target = wantedPixels();
		int shown = SHOWN.getOrDefault(stationId, 0);
		if (shown >= target) {
			return;
		}
		if (IN_FLIGHT.containsKey(stationId)) {
			// 上一档还在路上：等它回来再爬下一档，否则同时开一堆连接抢带宽
			return;
		}

		// BETA 关闭时一步到位；开启时先要 1/16 像素数（边长 1/4）再逐级补齐
		int px = RadioClientConfig.get().fastIcon ? nextStep(shown, target) : target;
		IN_FLIGHT.put(stationId, px);

		String base = HttpAudioClient.iconBase();
		if (base == null) {
			requestOverS2C(stationId, px);
			return;
		}
		EXECUTOR.execute(() -> {
			byte[] bytes = fetchHttp(base, stationId, px);
			if (bytes == null) {
				// HTTP 不通（服务端没开、端口被挡、或者服务端刚重启）：
				// 退回原版通道，两条路至少能通一条。同一档，不丢进度。
				requestOverS2C(stationId, px);
				return;
			}
			// 空数组也在里面：acceptIcon 会当成「服务端确认没有图」处理
			Minecraft.getInstance().execute(() -> ClientRadioData.acceptIcon(stationId, bytes));
		});
	}

	private static void requestOverS2C(String stationId, int px) {
		Minecraft.getInstance().execute(() -> {
			radiosmile.client.radio.ClientRadioNetwork.requestIcon(stationId, px);
			// 服务端不保证回包（玩家可能在下载途中退出），超时后放开重试。
			// 用 (key, value) 形式删：万一下一档已经发起，别把新占位一起删了。
			EXECUTOR.schedule(() -> IN_FLIGHT.remove(stationId, px), 8L, TimeUnit.SECONDS);
		});
	}

	private static byte[] fetchHttp(String base, String stationId, int px) {
		java.net.HttpURLConnection connection = null;
		try {
			// 端点写死尺寸：服务端只生成这一档，客户端不必下整张原图
			String url = base + "/icon/"
					+ java.net.URLEncoder.encode(stationId, StandardCharsets.UTF_8)
					+ "/" + px;
			connection = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
			connection.setRequestMethod("GET");
			connection.setConnectTimeout(4000);
			connection.setReadTimeout(6000);
			connection.setUseCaches(false);
			int code = connection.getResponseCode();
			if (code == 404) {
				// 服务端明确说「这个频道没有图标」：别再走 S2C 多问一遍
				return new byte[0];
			}
			if (code != 200) {
				return null;
			}
			try (java.io.InputStream in = connection.getInputStream()) {
				byte[] data = in.readNBytes((1 << 20) + 1);
				if (data.length == 0 || data.length > (1 << 20)) {
					return null;
				}
				return data;
			}
		} catch (Throwable t) {
			return null;
		} finally {
			if (connection != null) {
				connection.disconnect();
			}
		}
	}

	// ------------------------------------------------------------------
	// 阶梯
	// ------------------------------------------------------------------

	/**
	 * 把任意像素需求向上吸附到档位（不超过最大档）。
	 *
	 * <p>服务端只会出 16/32/64/128/256，报别的数字它也得先吸附，
	 * 不如在客户端就对齐，缓存键与服务端一一对应。
	 */
	private static int snapUp(int px) {
		int need = Math.max(1, px);
		for (int size : IconLibrary.SIZES) {
			if (size >= need) {
				return size;
			}
		}
		return IconLibrary.SIZES[IconLibrary.SIZES.length - 1];
	}

	/**
	 * 首档的像素上限：32px。
	 *
	 * <p>32×32 PNG 只有几百字节，随便哪档目标的「第一眼」都该快到几乎无感；
	 * 再往上（64）就已经进入用户能明显等到的量级了。所有阶梯的首档都压在这条线以下。
	 */
	private static final int FIRST_STAGE_PX = 32;

	/**
	 * 渐进阶梯：按<b>面积</b>分档，因为要等的时间与字节数成正比。
	 *
	 * <p>起点是目标面积的 1/16（边长 1/4），边长逐级翻倍直到目标：
	 * {@code 64 -> [16, 32, 64]}、{@code 128 -> [32, 64, 128]}。
	 *
	 * <p>但起点一律压到 {@link #FIRST_STAGE_PX} 以下——目标是 256 时 1/16 的
	 * 面积已经是 64px，第一眼要等太久，索性从 32px（面积 1/64）起：
	 * {@code 256 -> [32, 64, 128, 256]}。
	 *
	 * @return 升序、无重复的档位数组，最后一项恒等于 {@code target}
	 */
	private static int[] ladder(int target) {
		int[] out = new int[5];
		int n = 0;
		int px = snapUp(Math.min(target / 4, FIRST_STAGE_PX));
		out[n++] = px;
		while (px * 2 < target) {
			px *= 2;
			if (px > out[n - 1]) {
				out[n++] = px;
			}
		}
		if (target > out[n - 1]) {
			out[n++] = target;
		}
		return java.util.Arrays.copyOf(out, n);
	}

	/** 阶梯里第一个比 {@code already} 大的档位；没有更细的就直接给终档。 */
	private static int nextStep(int already, int target) {
		for (int px : ladder(target)) {
			if (px > already) {
				return px;
			}
		}
		return target;
	}

	// ------------------------------------------------------------------
	// 状态回调
	// ------------------------------------------------------------------

	/**
	 * 收到图标后调用：放开该频道的重试占位，并把「已显示档位」推进到
	 * 本次请求的那一档。
	 *
	 * <p>不推进到目标档——中间档只证明中间档到了，还差最后一步。
	 */
	public static void onIconReceived(String stationId) {
		if (stationId == null) {
			return;
		}
		MISSING.remove(stationId);
		Integer px = IN_FLIGHT.remove(stationId);
		if (px != null) {
			SHOWN.merge(stationId, px, (a, b) -> Math.max(a, b));
		}
	}

	/**
	 * 服务端明确「这个频道没有图标」：本次会话不再重复请求。
	 *
	 * <p>只在收到空回复时调用；网络失败走的是超时重试，不进这里——
	 * 偶发丢包与「真的没有图」必须区分开。
	 */
	public static void onIconMissing(String stationId) {
		if (stationId != null) {
			MISSING.add(stationId);
			IN_FLIGHT.remove(stationId);
			SHOWN.remove(stationId);
			FORCE_REPLACE.remove(stationId);
		}
	}

	/**
	 * 取走「下一张必须替换」的标记（取即清）。
	 *
	 * <p>由 {@code ClientRadioData.acceptIcon} 在判断尺寸之前调用一次，
	 * 保证标记一定被消费掉，不会挂到下一张更晚到的图上。
	 */
	public static boolean consumeForcedReplace(String stationId) {
		return stationId != null && FORCE_REPLACE.remove(stationId);
	}

	/** 重新打开界面时调用：给上次没拿到图标的频道一次重试机会。 */
	public static void resetMissing() {
		MISSING.clear();
	}

	/**
	 * 某个频道的图标地址变了：作废已有结果，下次渲染会重新拉。
	 *
	 * <p>旧纹理保留到新图到达为止——中间不显示比显示一张旧图更糟。但这是
	 * <b>换了内容</b>而不是换档，新图第一档可能更小，得允许它直接顶掉旧图，
	 * 否则会一直显示上一张图标。
	 */
	public static void invalidate(String stationId) {
		if (stationId != null) {
			MISSING.remove(stationId);
			SHOWN.remove(stationId);
			IN_FLIGHT.remove(stationId);
			FORCE_REPLACE.add(stationId);
		}
	}

	/** 断开/重连服务器时整体作废，避免把上一台服的同名频道当成本服的。 */
	public static void resetAll() {
		MISSING.clear();
		SHOWN.clear();
		IN_FLIGHT.clear();
		FORCE_REPLACE.clear();
	}

	/** 解码服务端下发的 PNG（也兼容直接给单张 JPEG/PNG 的情况）。 */
	public static java.awt.image.BufferedImage decode(byte[] bytes) {
		if (bytes == null || bytes.length == 0) {
			return null;
		}
		try {
			return ImageIO.read(new ByteArrayInputStream(bytes));
		} catch (Throwable t) {
			return null;
		}
	}
}
