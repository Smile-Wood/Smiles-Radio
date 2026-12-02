package radiosmile.client.radio;

import java.io.ByteArrayInputStream;
import java.net.HttpURLConnection;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.Semaphore;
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
 * <p>HTTP 一旦在<b>连接层</b>失败（端口没映射、服务端没开），本次会话就不再试它，
 * 后面的图标全部直接走 S2C——否则每张图都要先等一次 4 秒连接超时，
 * 一屏十行就是四十秒的空白。重进服务器（{@link #resetAll()}）才重新给 HTTP 机会。
 *
 * <p>同一时刻只允许<b>一个</b>图标请求在飞（{@link #HTTP_PERMIT}）：
 * 服务端那边对每个客户端也只放一个连接，客户端自己先排好队比撞回去再重试划算。
 *
 * <h2>渐进式（{@code fastIcon}，BETA，默认关）</h2>
 * 一次要 64px 的图，肉眼要等整张到齐才看得到东西。开启后改成爬楼梯：
 * 先要 1/16 的像素（边长 1/4，{@code 64 -> 16}）立刻上屏，再要 1/4
 * （{@code 32}），最后要满档。每一档到达都重新注册纹理，绘制侧因为
 * 一直按「纹理实际尺寸」传参，会自动把新图缩放铺满同一个 16×16 方框——
 * 观感就是同一张图先糊后清，而不是先空一块再突然出现。
 *
 * <h2>内容版本（5 位哈希）</h2>
 * 光按「有没有图」缓存会漏掉一种情况：服主换了图，但地址没变、档位也没变，
 * 客户端因为「已显示档位够大」再也不请求了。所以每次响应都带一个原图内容的
 * 五字符版本（{@link #HASH}），界面重新打开时先问一次只有 5 字节的
 * {@code hashonly}：一致就什么都不做，不一致才重新拉整张图。
 *
 * <h2>为什么用「已显示档位」驱动，而不是给每个请求配回调</h2>
 * 请求与响应的对应关系在这里很难保持：HTTP 有同步返回值，S2C 没有；
 * 玩家中途改 GUI 缩放会让目标档变化；切换频道还会让旧响应晚到。
 * 这里只维护一个「这个频道已经显示到第几档」（{@link #SHOWN}），
 * 每帧渲染时算「还差哪一档」并请求。响应晚到或错位最多让某一次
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
 * 不动纹理。真正换了图标（{@code invalidate}、或内容版本变了）是例外，
 * 那时允许小图直接顶掉，否则换了地址后会一直显示上一张。
 */
public final class ClientIconLoader {
	/** 「正在做内容版本校验」的占位：真实档位都大于 0。 */
	private static final int CHECK = 0;

	/** 图标的体积上限（一档 256px 的 PNG 也就几十 KB，留足余量）。 */
	private static final int MAX_ICON_BYTES = 1 << 20;

	/**
	 * 正在请求中的档位：频道 -> 像素（{@link #CHECK} 表示正在校验内容版本）。
	 *
	 * <p>存「档位」而不只是一个占位集合：HTTP 响应回来时靠它知道
	 * 「刚才那一次要的是多少像素」，从而正确推进 {@link #SHOWN}。
	 * 每个频道同一时刻最多一个请求在飞（阶梯是串行的），所以不会打架。
	 */
	private static final Map<String, Integer> IN_FLIGHT = new ConcurrentHashMap<>();

	/**
	 * 本次会话里确认「没有图标」的频道。
	 *
	 * <p>服务端对没有图标的频道回空字节；如果不记住这一点，渲染循环每帧
	 * 都会再请求一次，等于把「一个不存在的图标」变成持续的网络风暴。
	 * 重新打开界面时 {@link #onScreenOpened()} 会清掉，留一次重试机会。
	 */
	private static final Set<String> MISSING = ConcurrentHashMap.newKeySet();

	/**
	 * 已经上屏的<b>档位</b>（不是图片实际边长）。
	 *
	 * <p>两者可能不同：原图只有 24×24 时服务端不会放大，实际边长是 24，
	 * 但它已经满足了 32 这一档的需求。用实际边长判断会导致「每帧都重请求」，
	 * 所以这里记「曾经请求并成功上屏的档位」。
	 */
	private static final Map<String, Integer> SHOWN = new ConcurrentHashMap<>();

	/**
	 * 「下次到货无条件替换纹理」的频道。
	 *
	 * <p>正常换档只会往上爬，所以比当前更小的图没有价值（见
	 * {@code ClientRadioData.acceptIcon} 的只升不降）。但 {@link #invalidate}
	 * 是<b>图标内容变了</b>：新图的第一档可能就比旧图小，严格只升不降会一直
	 * 显示旧图标。这类频道打一次标记，下一张（哪怕 16px）直接顶掉。
	 */
	private static final Set<String> FORCE_REPLACE = ConcurrentHashMap.newKeySet();

	/** 已经上屏的那张图的内容版本（服务端原图字节哈希的前 5 位）。 */
	private static final Map<String, String> HASH = new ConcurrentHashMap<>();

	/**
	 * 待校验内容版本的频道。
	 *
	 * <p>界面每次打开时全量登记一次：只要问 5 个字节就能知道服务端的图
	 * 有没有被换掉，比「重新下一整张」便宜两个数量级。
	 */
	private static final Set<String> NEED_CHECK = ConcurrentHashMap.newKeySet();

	/** 被服务端 429 挡回来后的重试时刻：不要每帧都去撞同一个闸门。 */
	private static final Map<String, Long> RETRY_AT = new ConcurrentHashMap<>();

	/**
	 * HTTP 图标通道是否已判定不可用（连接层失败）。
	 *
	 * <p>一旦为真，本次会话不再尝试 HTTP，全部直接走 S2C；只有
	 * {@link #resetAll()}（断开/重连服务器）才允许重新试。
	 */
	private static volatile boolean httpDisabled;

	/** 同一时刻只放一个图标请求在飞，与服务端「每客户端 1 个连接」对齐。 */
	private static final Semaphore HTTP_PERMIT = new Semaphore(1, true);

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
		if (IN_FLIGHT.containsKey(stationId)) {
			// 上一档还在路上：等它回来再爬下一档，否则同时开一堆连接抢带宽
			return;
		}
		Long retryAt = RETRY_AT.get(stationId);
		if (retryAt != null && System.currentTimeMillis() < retryAt) {
			return;
		}
		int target = wantedPixels();
		int shown = SHOWN.getOrDefault(stationId, 0);
		boolean check = shown > 0 && NEED_CHECK.contains(stationId);
		if (!check && shown >= target) {
			return;
		}
		String base = httpDisabled ? null : HttpAudioClient.iconBase();
		if (check && base == null) {
			// 没有 HTTP 就做不了「只问 5 个字节」的便宜校验：放弃这次校验，按需取图。
			NEED_CHECK.remove(stationId);
			check = false;
		}
		int px = step(shown, target);
		IN_FLIGHT.put(stationId, check ? CHECK : px);
		if (base == null) {
			requestOverS2C(stationId, px);
			return;
		}

		final boolean verify = check;
		final String api = base;
		EXECUTOR.execute(() -> {
			int want = px;
			if (verify) {
				NEED_CHECK.remove(stationId);
				String remote = fetchHash(api, stationId);
				String current = HASH.get(stationId);
				if (remote != null && !remote.isEmpty() && remote.equals(current)) {
					// 内容没变：屏幕上那张就是最新的，一个字节都不用下
					IN_FLIGHT.remove(stationId, CHECK);
					return;
				}
				if (remote != null) {
					// 变了（或本地还没有版本记录）：允许更小的图顶掉旧图，并从头爬
					FORCE_REPLACE.add(stationId);
					SHOWN.remove(stationId);
					want = step(0, target);
					IN_FLIGHT.put(stationId, want);
				}
				// remote == null：校验没做成，按原计划取图
			}

			Fetch result = fetchIcon(api, stationId, want);
			if (result == Fetch.FALLBACK) {
				// HTTP 这条通道不通：原地退回 S2C，不再等第二次超时
				IN_FLIGHT.remove(stationId, want);
				IN_FLIGHT.remove(stationId, CHECK);
				requestOverS2C(stationId, want);
				return;
			}
			if (result == Fetch.BUSY) {
				// 服务端闸门满了：半秒后再来，别退回 S2C（那只会让服务端更忙）
				IN_FLIGHT.remove(stationId, want);
				IN_FLIGHT.remove(stationId, CHECK);
				RETRY_AT.put(stationId, System.currentTimeMillis() + 500L);
				return;
			}
			if (result == Fetch.MISSING) {
				int asked = want;
				Minecraft.getInstance().execute(() -> {
					IN_FLIGHT.remove(stationId, asked);
					ClientRadioData.acceptIcon(stationId, null, asked, "");
				});
				return;
			}
			byte[] bytes = result.bytes();
			String hash = result.hash();
			int asked = want;
			IN_FLIGHT.put(stationId, asked);
			Minecraft.getInstance().execute(() -> ClientRadioData.acceptIcon(stationId, bytes, asked, hash));
		});
	}

	/**
	 * 走 S2C 要图。
	 *
	 * <p>占位在这里写：调用方只管「要这一档」，重试状态由本方法维护。
	 */
	private static void requestOverS2C(String stationId, int px) {
		IN_FLIGHT.put(stationId, px);
		Minecraft.getInstance().execute(() -> {
			radiosmile.client.radio.ClientRadioNetwork.requestIcon(stationId, px);
			// 兜底：万一服务端没回（玩家在准备途中退出等），30 秒后放开重试。
			// 正常情况下响应自带 px，档位由 {@link #onIconReceived} 自己推进，
			// 不需要这个定时器——以前是 8 秒，远程图还没下完就会误判，
			// 每隔 8 秒重发一次整张图。
			EXECUTOR.schedule(() -> IN_FLIGHT.remove(stationId, px), 30L, TimeUnit.SECONDS);
		});
	}

	// ------------------------------------------------------------------
	// HTTP
	// ------------------------------------------------------------------

	/** 一次 HTTP 往返的结果。 */
	private record Reply(int code, byte[] body, String hash) {
	}

	/** 取图标的结果：正常 / 没有图 / 让路重试 / 退回 S2C。 */
	private record Fetch(byte[] bytes, String hash) {
		static final Fetch MISSING = new Fetch(null, "");
		static final Fetch BUSY = new Fetch(null, "");
		static final Fetch FALLBACK = new Fetch(null, "");
	}

	private static Fetch fetchIcon(String base, String stationId, int px) {
		Reply reply = httpGet(base + "/icon/" + URLEncoder.encode(stationId, StandardCharsets.UTF_8)
				+ "/" + px);
		if (reply == null) {
			// 连接层失败（端口被挡 / 服务端没开）：本次会话不再试 HTTP
			httpDisabled = true;
			return Fetch.FALLBACK;
		}
		if (reply.code() == 200 && reply.body() != null && reply.body().length > 0) {
			return new Fetch(reply.body(), reply.hash() == null ? "" : reply.hash());
		}
		if (reply.code() == 404) {
			return Fetch.MISSING;
		}
		if (reply.code() == 429) {
			return Fetch.BUSY;
		}
		// 其它状态码（5xx 等）：这张图改用 S2C 再要一次
		return Fetch.FALLBACK;
	}

	/**
	 * 只问内容版本（5 个字节）。
	 *
	 * @return 5 位版本；服务端明确没有图标返回空串；没做成返回 {@code null}
	 */
	private static String fetchHash(String base, String stationId) {
		Reply reply = httpGet(base + "/icon/" + URLEncoder.encode(stationId, StandardCharsets.UTF_8)
				+ "/hashonly");
		if (reply == null) {
			httpDisabled = true;
			return null;
		}
		if (reply.code() == 404) {
			return "";
		}
		if (reply.code() != 200 || reply.body() == null) {
			return null;
		}
		return new String(reply.body(), StandardCharsets.UTF_8).trim();
	}

	/** 发一次 GET；连接层失败返回 {@code null}，其余情况返回状态码（含非 200）。 */
	private static Reply httpGet(String url) {
		HTTP_PERMIT.acquireUninterruptibly();
		try {
			HttpURLConnection connection = null;
			try {
				connection = (HttpURLConnection) new java.net.URL(url).openConnection();
				connection.setRequestMethod("GET");
				connection.setConnectTimeout(4000);
				connection.setReadTimeout(6000);
				connection.setUseCaches(false);
				int code = connection.getResponseCode();
				String hash = connection.getHeaderField("X-Radio-Icon-Hash");
				if (code != 200) {
					return new Reply(code, null, hash == null ? "" : hash.trim());
				}
				try (java.io.InputStream in = connection.getInputStream()) {
					byte[] data = in.readNBytes(MAX_ICON_BYTES + 1);
					if (data.length == 0 || data.length > MAX_ICON_BYTES) {
						return new Reply(code, null, hash == null ? "" : hash.trim());
					}
					return new Reply(code, data, hash == null ? "" : hash.trim());
				}
			} catch (Throwable t) {
				return null;
			} finally {
				if (connection != null) {
					connection.disconnect();
				}
			}
		} finally {
			HTTP_PERMIT.release();
		}
	}

	/** 该频道当前显示的是哪个内容版本；没有返回空串。 */
	public static String hashOf(String stationId) {
		return stationId == null ? "" : HASH.getOrDefault(stationId, "");
	}

	/**
	 * 这一张的内容版本和上次上屏的不一样吗（= 服务端换了图，不是换档）。
	 *
	 * <p>只有「两边都有版本且不同」才算：本地没记录时无从判断，
	 * 交给尺寸规则处理即可。
	 */
	public static boolean isNewContent(String stationId, String hash) {
		if (stationId == null || hash == null || hash.isBlank()) {
			return false;
		}
		String old = HASH.get(stationId);
		return old != null && !old.isBlank() && !old.equals(hash);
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

	/** 这一轮该要哪一档：BETA 关闭时一步到位，开启时按阶梯爬。 */
	private static int step(int shown, int target) {
		return RadioClientConfig.get().fastIcon ? nextStep(shown, target) : target;
	}

	// ------------------------------------------------------------------
	// 状态回调
	// ------------------------------------------------------------------

	/**
	 * 收到图标后调用（S2C 与 HTTP 都走这里）：放开占位、推进档位、记下内容版本。
	 *
	 * <p>{@code px} 由响应自己带回来（服务端回显），所以响应晚到也不会错位——
	 * 以前靠「发出时的占位」推档位，超时清掉占位后晚到的响应就推进不了，
	 * 于是同一档每 8 秒重发一次。
	 */
	public static void onIconReceived(String stationId, int px, String hash) {
		if (stationId == null) {
			return;
		}
		MISSING.remove(stationId);
		IN_FLIGHT.remove(stationId);
		if (px > 0) {
			SHOWN.merge(stationId, px, Math::max);
		}
		if (hash != null && !hash.isBlank()) {
			HASH.put(stationId, hash);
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

	/**
	 * 界面打开时调用：给上次没拿到图标的频道一次重试机会，并登记一次版本校验。
	 *
	 * <p>校验只针对「已经显示过图」的频道：没显示过的本来就要整张拉，
	 * 单独问一次版本反而多一个来回。
	 */
	public static void onScreenOpened() {
		MISSING.clear();
		NEED_CHECK.addAll(HASH.keySet());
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
			HASH.remove(stationId);
			FORCE_REPLACE.add(stationId);
		}
	}

	/**
	 * 断开/重连服务器时整体作废，避免把上一台服的同名频道当成本服的。
	 *
	 * <p>顺带把 HTTP 通道的「不可用」判定重置掉：换一台服、或者同一台服重连，
	 * 端口映射可能已经修好了，该重新给 HTTP 一次机会。
	 */
	public static void resetAll() {
		MISSING.clear();
		SHOWN.clear();
		IN_FLIGHT.clear();
		FORCE_REPLACE.clear();
		HASH.clear();
		NEED_CHECK.clear();
		RETRY_AT.clear();
		httpDisabled = false;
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
