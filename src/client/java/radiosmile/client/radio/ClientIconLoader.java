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
import radiosmile.radio.IconLibrary;

/**
 * 频道图标的客户端拉取：<b>HTTP 优先，失败回退 S2C</b>。
 *
 * <h2>两条通道</h2>
 * <ul>
 *   <li>HTTP：{@code GET http://<host>:<port>/icon/<频道 id>?px=<像素>}，走服务端
 *       已经开着的音频端口，不占 Minecraft 的主通道；</li>
 *   <li>S2C：{@code C2S_REQUEST_ICON} → {@code S2C_ICON}，HTTP 不可用时用它，
 *       服务端同样按请求的像素出图。</li>
 * </ul>
 * 两条路都只回<b>请求的那一档</b>，客户端不猜服务端会给什么。
 *
 * <p>HTTP 一旦在<b>连接层</b>失败（端口没映射、服务端没开），本次会话就不再试它，
 * 后面的图标全部直接走 S2C——否则每张图都要先等一次 4 秒连接超时，
 * 一屏十行就是四十秒的空白。重进服务器（{@link #resetAll()}）才重新给 HTTP 机会。
 * 这条回退是图标自己的状态，与音频通道（{@code HttpAudioClient.FALLBACK}，按方块记）
 * 完全独立，互不污染。
 *
 * <p>同一时刻只允许<b>一个</b>图标请求在飞（{@link #HTTP_PERMIT}）：
 * 服务端那边对每个客户端也只放一个连接，客户端自己先排好队比撞回去再重试划算。
 *
 * <h2>加载策略：填充档 + 目标档（不做逐级细分传输）</h2>
 * 打开界面先要<b>最小档</b>（16px，几百字节，几乎立即到）当填充，
 * 紧接着要<b>当前界面尺寸的那一档</b>；目标档到达后替换掉填充图（旧纹理随之释放）。
 * 中间档位不做渐进爬梯——那是 BETA 时代的方案，实测收益小、请求多，已移除。
 * 玩家中途改 GUI 缩放时，下一帧直接按新目标档请求；新图到达前旧图继续拉伸显示，
 * 到达后替换（新档位进服务端缓存，旧纹理删掉）。
 *
 * <h2>原图不够大时不再请求更大档</h2>
 * 服务端不会把小图放大：原图只有 24×24 时，要 32px 回来的还是 24px。
 * 检测到「要的档比回来的图大」就说明<b>没有更大的贴图存在</b>，
 * 该频道本次会话不再发起更大档的请求（换了图标内容时解除）。
 *
 * <h2>内容版本（5 位哈希）与 304</h2>
 * 每次响应都带一个原图内容的五字符版本（{@link #HASH}）。界面重新打开时先问一次
 * 只有 5 字节的 {@code hashonly}：一致就什么都不做，不一致才重新拉整张图。
 * 重拉整张时会把已知版本放在请求头里，服务端图没换就回 304——一个字节都不用下。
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

	/** 被服务端 429/406 挡回来后的重试时刻：不要每帧都去撞同一个闸门。 */
	private static final Map<String, Long> RETRY_AT = new ConcurrentHashMap<>();

	/**
	 * 「确认没有更大贴图」的频道。
	 *
	 * <p>服务端不会把小图放大：原图 24×24 时要 32px 回来的还是 24px。
	 * 出现这种情况说明这张图<b>不可能有更大的档</b>，继续请求只是白费流量
	 * （服务端还得把同一张图再渲染一遍）。换了图标内容（{@link #invalidate}、
	 * hash 校验发现变化）或重连服务器时解除。
	 */
	private static final Set<String> NO_BIGGER = ConcurrentHashMap.newKeySet();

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
			// 上一档还在路上：等它回来再要下一档，否则同时开一堆连接抢带宽
			return;
		}
		Long retryAt = RETRY_AT.get(stationId);
		if (retryAt != null && System.currentTimeMillis() < retryAt) {
			return;
		}
		int target = wantedPixels();
		int shown = SHOWN.getOrDefault(stationId, 0);
		boolean check = shown > 0 && NEED_CHECK.contains(stationId);
		if (!check && (shown >= target || NO_BIGGER.contains(stationId))) {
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
					// 变了（或本地还没有版本记录）：允许更小的图顶掉旧图，并从头拉
					FORCE_REPLACE.add(stationId);
					SHOWN.remove(stationId);
					NO_BIGGER.remove(stationId);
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
			if (result == Fetch.BUSY || result == Fetch.UNAVAILABLE) {
				// BUSY：服务端闸门满了；UNAVAILABLE：图标暂时取不到（406）。
				// 都不退回 S2C（那只会让服务端更忙/把同一次失败放大成两份请求），
				// 按服务端给的节奏稍后再来。
				IN_FLIGHT.remove(stationId, want);
				IN_FLIGHT.remove(stationId, CHECK);
				long delay = result == Fetch.UNAVAILABLE ? 30_000L : 500L;
				RETRY_AT.put(stationId, System.currentTimeMillis() + delay);
				return;
			}
			if (result == Fetch.UNCHANGED) {
				// 304：服务端的图和本地已是同一版本。没有新字节，
				// 只推进档位让状态机继续走（新目标档同样命中 304）。
				String known = HASH.get(stationId);
				int asked = want;
				Minecraft.getInstance().execute(() -> {
					IN_FLIGHT.remove(stationId, asked);
					ClientIconLoader.onIconReceived(stationId, asked, known);
				});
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

	/**
	 * 取图标的结果。
	 *
	 * <ul>
	 *   <li>{@code MISSING}：服务端明确没有图标（404）；</li>
	 *   <li>{@code BUSY}：服务端限流（429），半秒后重试；</li>
	 *   <li>{@code UNAVAILABLE}：图标暂时取不到（406），30 秒后再来；</li>
	 *   <li>{@code UNCHANGED}：304，本地那张就是最新版，不用下字节；</li>
	 *   <li>{@code FALLBACK}：HTTP 通道不可用，退回 S2C。</li>
	 * </ul>
	 */
	private record Fetch(byte[] bytes, String hash) {
		static final Fetch MISSING = new Fetch(null, "");
		static final Fetch BUSY = new Fetch(null, "");
		static final Fetch UNAVAILABLE = new Fetch(null, "");
		static final Fetch UNCHANGED = new Fetch(null, "");
		static final Fetch FALLBACK = new Fetch(null, "");
	}

	private static Fetch fetchIcon(String base, String stationId, int px) {
		// 只有「这一档已经在屏上」时才带已知版本：304 的语义是「你手里那张就是
		// 最新版」。若还没显示这一档却带上 hash，服务端回 304 会让档位空推进、
		// 屏上永远等不到这张图——所以这里宁可不省这次流量。
		boolean onScreen = SHOWN.getOrDefault(stationId, 0) >= px;
		String known = onScreen ? HASH.getOrDefault(stationId, "") : "";
		Reply reply = httpGet(iconUrl(base, stationId, px, false), known.isEmpty() ? null : known);
		if (reply == null) {
			// 连接层失败（端口被挡 / 服务端没开）：本次会话不再试 HTTP
			httpDisabled = true;
			return Fetch.FALLBACK;
		}
		if (reply.code() == 200 && reply.body() != null && reply.body().length > 0) {
			return new Fetch(reply.body(), reply.hash() == null ? "" : reply.hash());
		}
		if (reply.code() == 304) {
			return Fetch.UNCHANGED;
		}
		if (reply.code() == 404) {
			return Fetch.MISSING;
		}
		if (reply.code() == 429) {
			return Fetch.BUSY;
		}
		if (reply.code() == 406) {
			// 「暂时取不到」：不是没有图标，别记 MISSING，稍后再来
			return Fetch.UNAVAILABLE;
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
		Reply reply = httpGet(iconUrl(base, stationId, 0, true), null);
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

	/**
	 * 拼图标端点 URL（低22）：<b>px 与 hashonly 都是查询参数</b>。
	 *
	 * <p>老形式 {@code /icon/<id>/<px>} 有个说不清的歧义——频道 id 里允许出现斜杠，
	 * 还可能以数字结尾，{@code /icon/91.2/128} 谁都分不清哪个是 id。
	 * 查询串跟在 {@code ?} 后面，id 无论长什么样都无歧义；服务端对老形式仍兼容。
	 */
	private static String iconUrl(String base, String stationId, int px, boolean hashOnly) {
		StringBuilder url = new StringBuilder(base).append("/icon/")
				.append(URLEncoder.encode(stationId, StandardCharsets.UTF_8));
		if (hashOnly) {
			url.append("?hashonly");
		} else {
			url.append("?px=").append(px);
		}
		return url.toString();
	}

	/** 发一次 GET；{@code knownHash} 非空时放在请求头里，服务端图没换会回 304。 */
	private static Reply httpGet(String url, String knownHash) {
		HTTP_PERMIT.acquireUninterruptibly();
		try {
			HttpURLConnection connection = null;
			try {
				connection = (HttpURLConnection) new java.net.URL(url).openConnection();
				connection.setRequestMethod("GET");
				connection.setConnectTimeout(4000);
				connection.setReadTimeout(6000);
				connection.setUseCaches(false);
				if (knownHash != null) {
					connection.setRequestProperty("X-Radio-Icon-Hash", knownHash);
				}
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
	 * 这一轮该要哪一档：<b>填充档 → 目标档</b>，不做逐级细分传输。
	 *
	 * <p>还没有图时先要最小档（16px，几百字节，几乎立即到）当填充，
	 * 有图之后无论目标多远一步到位直接要目标档。玩家改 GUI 缩放后，
	 * 下一帧就按新目标档请求；新图到达前旧图拉伸显示。
	 */
	private static int step(int shown, int target) {
		return shown <= 0 ? IconLibrary.SIZES[0] : target;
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
	 * 偶发丢包与「真的没有图」必须区分开。406（暂时取不到）也不进这里。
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
	 * 检测到「没有更大的贴图」：服务端不放大，要的档比回来的图大说明这张图
	 * 到头了。记下来后本会话不再对它发起更大档的请求；换了图标内容时解除。
	 */
	public static void markNoBigger(String stationId) {
		if (stationId != null) {
			NO_BIGGER.add(stationId);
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
			NO_BIGGER.remove(stationId);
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
		NO_BIGGER.clear();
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

	/**
	 * 图标规整（低18）：先<b>中心裁剪成正方形</b>、再把非 2 次幂的边长放大到最近的 2 次幂。
	 *
	 * <h2>为什么裁剪而不是缩放</h2>
	 * 显示框是 16×16 的正方形，非方形图硬塞进去等于拉伸——圆形图标变椭圆、
	 * 文字变扁。取 {@code min(w, h)} 为边长的中心方形（@c getSubimage 是零拷贝的，
	 * 只是把原 BufferedImage 的视图挪个位置），主体保持原始像素不变形。
	 *
	 * <h2>为什么放大到 2 的次幂，用什么算法</h2>
	 * 统一 POT 后 mipmap/采样行为在所有驱动上可预期。放大用<b>双三次插值</b>
	 * （{@code VALUE_INTERPOLATION_BICUBIC}）：比双线性保留更多主体细节，
	 * 代价是放大倍数大时画面偏软——这里明确允许「模糊些」，软比锯齿好。
	 * 本来就是 POT 方形（绝大多数 64/128 档图）时原样返回，一个像素都不动。
	 *
	 * @return 保证是 {@code 2^n × 2^n} 的方形图；输入 null 时返回 null
	 */
	public static java.awt.image.BufferedImage normalizeSquare(java.awt.image.BufferedImage src) {
		if (src == null) {
			return null;
		}
		int w = src.getWidth();
		int h = src.getHeight();
		// 中心方形：本来方就跳过（getSubimage 自身视图，零拷贝）
		int side = Math.min(w, h);
		java.awt.image.BufferedImage square = (w == h) ? src
				: src.getSubimage((w - side) / 2, (h - side) / 2, side, side);
		// 最近的 2 次幂：向上取（32×32 → 64×64），不向下丢细节。
		// side 已经是 POT 时 nextPow2 == side，走不进重绘分支。
		int pot = Integer.highestOneBit(Math.max(1, side - 1)) * 2;
		if (pot <= side) {
			pot = side;
		}
		if (pot == side && square == src) {
			return src;
		}
		java.awt.image.BufferedImage out = new java.awt.image.BufferedImage(
				pot, pot, java.awt.image.BufferedImage.TYPE_INT_ARGB);
		java.awt.Graphics2D g = out.createGraphics();
		try {
			g.setRenderingHint(java.awt.RenderingHints.KEY_INTERPOLATION,
					java.awt.RenderingHints.VALUE_INTERPOLATION_BICUBIC);
			g.setRenderingHint(java.awt.RenderingHints.KEY_RENDERING,
					java.awt.RenderingHints.VALUE_RENDER_QUALITY);
			g.drawImage(square, 0, 0, pot, pot, null);
		} finally {
			g.dispose();
		}
		return out;
	}
}
