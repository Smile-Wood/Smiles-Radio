package radiosmile.radio;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;
import java.util.List;

import radiosmile.SmileSRadio;

/**
 * <b>网络音频地址的本地缓存</b>：把 http(s) 音频下载到本地、转成 MP3，并保留一份
 * 小巧的「校验包」用来判断缓存是否还能复用。
 *
 * <h2>为什么网络地址也要走"本地文件"这条路</h2>
 * 整个播放架构是建立在<b>可随机定位的本地 MP3</b> 上的（多人同步要从文件中段开始读，
 * 见 {@link AudioTranscoder} 的说明）。直播流不可 seek、没有时长，
 * 一旦混进播放列表就无法参与时间轴计算。
 *
 * <p>所以 txt 里写的网络地址会被<b>下载成本地文件</b>，之后与普通本地音频
 * 完全同等地参与缓存、转码、时间轴——架构上不需要为此增加第二条播放路径。
 *
 * <h2>校验包（proof）是什么</h2>
 * 判断"网络文件变了没有"不能靠完整下载：那等于每次都把整个文件重拉一遍。
 * 这里用 HTTP <b>Range 请求</b>只取头 {@link #PROOF_BYTES} 字节存成
 * {@code .proof} 小文件（几 KB），之后每次校验只需再取一次头部做对比：
 * <ul>
 *   <li>服务器支持 Range：只下载几 KB，成本极低；</li>
 *   <li>服务器不支持（返回 200 而非 206）：退回"下载完整文件后比对"，
 *       此时本方法会直接复用已下载的完整文件，不会浪费；</li>
 *   <li>校验通过 → 直接复用本地已转码的 MP3，完全不重新下载。</li>
 * </ul>
 *
 * <p>这与本地文件的 {@link RadioStationRegistry#quickHash} 是同一条思路：
 * <b>用文件头 + 大小代表整个文件</b>，只用于"变了没有"的判断，不做加密用途。
 *
 * <h2>目录布局</h2>
 * <pre>
 *   cache/remote/
 *   ├── &lt;urlHash&gt;.tmp     下载下来的原始音频（临时名即正式名，全程零改名；
 *   │                     格式由 {@link AudioTranscoder#extensionOf} 按内容魔数识别）
 *   ├── &lt;urlHash&gt;.proof   校验包：头部若干 KB + 总大小（有它 = 完整下完）
 *   └── &lt;urlHash&gt;.json    元信息：原始 URL、校验包哈希
 * </pre>
 */
public final class RemoteAudioCache {
	/** 校验包长度：取几 KB 即可代表文件头部。 */
	private static final int PROOF_BYTES = 8 * 1024;
	private static final int CONNECT_TIMEOUT_MS = 15000;
	private static final int READ_TIMEOUT_MS = 30000;

	private RemoteAudioCache() {
	}

	/** 网络缓存目录（{@code cache/remote}）。 */
	public static Path remoteDir() {
		Path cache = RadioStationRegistry.cacheDir();
		if (cache == null) {
			return null;
		}
		Path dir = cache.resolve("remote");
		try {
			Files.createDirectories(dir);
		} catch (IOException e) {
			SmileSRadio.LOGGER.warn("无法创建网络音频缓存目录 {}", dir, e);
		}
		return dir;
	}

	/**
	 * 把 URL 映射成一个稳定、安全的文件名前缀。
	 *
	 * <p>不能用原始 URL 直接当文件名（含 {@code ://}、{@code ?} 等非法字符，
	 * 且可能超长）。用 URL 的 SHA-256 前 16 位：同一个 URL 永远得到同一个名字。
	 */
	public static String cacheIdFor(String url) {
		return RadioStationRegistry.sha256Text(url).substring(0, 16);
	}

	// ---------------------------------------------------------------- DRM 守卫

	/**
	 * 「受 DRM 保护、放不出来」的标记后缀：{@code <urlHash>.drm}。
	 *
	 * <h2>为什么需要这个标记</h2>
	 * 有些链（Spotify / Apple Music 的 CDN 直链）给的是 <b>CENC 加密的 fMP4</b>：
	 * 文件本身完整（MD5 与 ETag 一致、长度一致），但音频载荷是密文，
	 * 任何解码器都只能报 {@code invalid band type} 之类的错。
	 *
	 * <p>没有标记的话会形成死循环：转码失败 → 当成"缓存损坏"删掉 →
	 * 下次解析播放列表又整份重下（实测 4.7&nbsp;MB）→ 再失败一次。
	 * 一首歌 4~8&nbsp;MB、每次 reload 都来一遍，纯属白烧流量和 CPU。
	 *
	 * <p>标记文件本身很小（一行原因），过期后自动失效，给"同一 URL 换了内容"
	 * 留一条自愈的路。
	 */
	private static final String DRM_SUFFIX = ".drm";

	/** 标记有效期：30 天。到期后允许再试一次，避免永久性误判。 */
	private static final long DRM_TTL_MILLIS = 30L * 24 * 60 * 60 * 1000;

	/** 检测加密特征时最多读取的头部字节数（moov / 首个 moof 都在这个范围内）。 */
	private static final int DRM_SCAN_BYTES = 256 * 1024;

	/** 该 URL 的缓存是否已被判定为「DRM 加密、无法播放」（标记未过期）。 */
	public static boolean isDrmBlocked(String url) {
		if (url == null || url.isBlank()) {
			return false;
		}
		Path marker = drmMarkerFor(cacheIdFor(url));
		if (marker == null || !Files.isRegularFile(marker)) {
			return false;
		}
		try {
			long age = System.currentTimeMillis() - Files.getLastModifiedTime(marker).toMillis();
			return age >= 0 && age < DRM_TTL_MILLIS;
		} catch (IOException e) {
			// 读不到时间就保守当作仍被标记：重下一次的代价比反复失败更大
			return true;
		}
	}

	private static Path drmMarkerFor(String id) {
		Path dir = remoteDir();
		return dir == null ? null : dir.resolve(id + DRM_SUFFIX);
	}

	/**
	 * 给某个缓存文件打上「DRM 加密」标记（按文件名反推缓存 id，不需要原始 URL）。
	 *
	 * <p>打标记的调用方随后应当把音频本体与校验包删掉：既省磁盘，也不留一个
	 * 每次都被当成"可播候选"的坏文件。以后解析播放列表时 {@link #cachedFileIfValid}
	 * 与 {@link #requestDownload} 都会直接跳过它，不再重下。
	 *
	 * @return 是否成功写入标记（失败时调用方不该删文件，否则下次又是一轮重下）
	 */
	public static boolean markDrmForFile(Path audioFile, String reason) {
		if (audioFile == null) {
			return false;
		}
		String name = audioFile.getFileName().toString();
		int dot = name.lastIndexOf('.');
		String id = dot > 0 ? name.substring(0, dot) : name;
		Path marker = drmMarkerFor(id);
		if (marker == null) {
			return false;
		}
		try {
			String text = (reason == null ? "" : reason.replace('\r', ' ').replace('\n', ' ')).trim();
			Files.writeString(marker, text.isEmpty() ? "DRM protected" : text,
					java.nio.charset.StandardCharsets.UTF_8);
			return true;
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("写 DRM 标记失败：{}", e.toString());
			return false;
		}
	}

	/**
	 * 这个文件是不是 <b>CENC 加密的 MP4</b>（DRM）。
	 *
	 * <p>判据来自文件结构，不靠 ffmpeg 的报错文本：加密的 fMP4 会在
	 * {@code moov} 里带 <b>{@code pssh}</b>（保护系统头），在每段
	 * {@code moof/traf} 里带 <b>{@code senc}</b>（样本加密表）。
	 * 实测 Spotify 的 CDN 直链正是这个形态，ffmpeg 只会报 AAC 解码错，
	 * 看不出是加密——那就会被误当成"下载损坏"无限重下。
	 *
	 * <p>实现是一段标准的 MP4 box 遍历：只认结构合法、大小自洽的 box，
	 * 不在字节流里瞎搜，避免把音频载荷里的随机 4 字节当成 box 名。
	 * 头部没有 {@code moov}（非 faststart 的 mp4 放在文件尾）时再扫一次尾部。
	 */
	public static boolean looksDrmProtected(Path file) {
		if (file == null || !Files.isRegularFile(file)) {
			return false;
		}
		byte[] head = readPrefix(file, DRM_SCAN_BYTES);
		if (head.length < 16) {
			return false;
		}
		if (scanCencBoxes(head, 0, head.length, 0)) {
			return true;
		}
		// 头部扫完没结论：若连 moov 都不在头部，说明它可能被放到文件尾
		if (indexOfBoxType(head, "moov")) {
			return false;
		}
		byte[] tail = readSuffix(file, DRM_SCAN_BYTES);
		return tail.length > 0 && containsCencSignature(tail);
	}

	/** MP4 box 遍历：命中加密相关 box 返回 true；结构不完整（头部被截断）返回 false。 */
	private static boolean scanCencBoxes(byte[] buf, int start, int end, int depth) {
		if (depth > 6) {
			return false;
		}
		int pos = start;
		while (pos + 8 <= end) {
			long size = readU32(buf, pos);
			String type = boxType(buf, pos + 4);
			int header = 8;
			if (size == 1) {
				if (pos + 16 > end) {
					return false;
				}
				size = readU64(buf, pos + 8);
				header = 16;
			} else if (size == 0) {
				size = end - pos;
			}
			if (size < header || size > end - pos) {
				// 这一段被读取窗口截断了：当作"没有结论"
				return false;
			}
			if (isEncryptionBox(type)) {
				return true;
			}
			if (isContainerBox(type)
					&& scanCencBoxes(buf, pos + header, pos + (int) size, depth + 1)) {
				return true;
			}
			pos += (int) size;
		}
		return false;
	}

	/** 在字节流里找加密盒签名（仅用于"moov 在尾部"的兜底扫描，带大小字段校验）。 */
	private static boolean containsCencSignature(byte[] buf) {
		for (int i = 4; i + 4 <= buf.length; i++) {
			if (!isEncryptionBox(boxType(buf, i))) {
				continue;
			}
			long size = readU32(buf, i - 4);
			if (size >= 8 && size <= (64L << 20)) {
				return true;
			}
		}
		return false;
	}

	private static boolean indexOfBoxType(byte[] buf, String type) {
		for (int i = 4; i + 4 <= buf.length; i++) {
			if (boxType(buf, i).equals(type)) {
				return true;
			}
		}
		return false;
	}

	/** 加密相关的 box：保护系统头 / 样本加密表 / 轨道加密参数。 */
	private static boolean isEncryptionBox(String type) {
		return "pssh".equals(type) || "senc".equals(type) || "tenc".equals(type);
	}

	/** 需要往里递归的容器 box（只列音频文件里会遇到的）。 */
	private static boolean isContainerBox(String type) {
		return switch (type) {
			case "moov", "trak", "mdia", "minf", "stbl", "moof", "traf", "mvex",
					"edts", "dinf", "sinf", "schi", "meta", "udta" -> true;
			default -> false;
		};
	}

	private static String boxType(byte[] buf, int at) {
		if (at < 0 || at + 4 > buf.length) {
			return "";
		}
		return new String(buf, at, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
	}

	private static long readU32(byte[] buf, int at) {
		return ((long) (buf[at] & 0xFF) << 24) | ((buf[at + 1] & 0xFF) << 16)
				| ((buf[at + 2] & 0xFF) << 8) | (buf[at + 3] & 0xFF);
	}

	private static long readU64(byte[] buf, int at) {
		return (readU32(buf, at) << 32) | readU32(buf, at + 4);
	}

	private static byte[] readPrefix(Path file, int max) {
		try (InputStream in = Files.newInputStream(file)) {
			return in.readNBytes(max);
		} catch (IOException e) {
			return new byte[0];
		}
	}

	private static byte[] readSuffix(Path file, int max) {
		try (java.nio.channels.FileChannel ch = java.nio.channels.FileChannel.open(
				file, java.nio.file.StandardOpenOption.READ)) {
			long size = ch.size();
			int len = (int) Math.min(size, max);
			java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(len);
			ch.read(buf, size - len);
			return buf.array();
		} catch (IOException e) {
			return new byte[0];
		}
	}

	/** 已排队/正在下载的 URL（避免同一地址被反复提交）。 */
	private static final java.util.Set<String> QUEUED =
			java.util.concurrent.ConcurrentHashMap.newKeySet();

	/**
	 * 「刚给播放端让过路」的 URL。
	 *
	 * <p>重新排队不能写在下载线程里：那时 {@link #QUEUED} 里还留着这个地址，
	 * {@link #requestDownload} 会把它当成「已经排过队」直接忽略，而紧接着
	 * {@link #downloadOne} 的 finally 又把它移出 QUEUED——这一首就凭空消失了。
	 * 所以只在这里记一笔，由 finally 移除 QUEUED 之后再重新排队。
	 */
	private static final java.util.Set<String> YIELDED =
			java.util.concurrent.ConcurrentHashMap.newKeySet();

	/**
	 * 待下载队列：{@code URL -> 播放顺序}（小的先下）。
	 *
	 * <h2>为什么按「播放顺序」而不是「入队先后」</h2>
	 * 入队先后取决于<b>txt 被解析了多少次、这次从哪一行开始</b>——解析在播放期间
	 * 会被反复触发（订阅、换台、哈希校验），后入队的反而可能是马上要播的那首。
	 *
	 * <p>而播放顺序是稳定的事实：txt 的行序就是播放顺序（{@code sequence} 模式），
	 * 未缓存的条目只会出现在「播放前沿之后」——因为已缓存的都会被排进可播列表，
	 * 播放只能顺着它们往前走。所以「行序最靠前的未缓存条目」正好就是
	 * <b>下一个会播到、但还没下好的音频</b>。
	 *
	 * <p>{@code LinkedHashMap} 同时保留了插入序：同一顺序值时先入队的先下，
	 * 这样多份 txt 交叉排队时也不会来回跳。
	 */
	private static final java.util.LinkedHashMap<String, Integer> PENDING =
			new java.util.LinkedHashMap<>();

	/**
	 * 「下载中途放弃已发布半截文件」的监听者（低21）。
	 *
	 * <p>下载失败且已经发布过（正在渐进式播放的那一首），旧的处置是把文件删掉；
	 * 现在改成保留有效部分、通知播放端跳下一首。监听者（{@code AudioStreamManager}）
	 * 收到文件路径后，找出正在播这一首的订阅者下发 {@code S2C_TRACK_ABORT}，
	 * 客户端据此起一段调台噪掩盖跳曲突变。
	 */
	private static final java.util.concurrent.CopyOnWriteArrayList<java.util.function.Consumer<Path>>
			ABORT_LISTENERS = new java.util.concurrent.CopyOnWriteArrayList<>();

	/** 注册下载中止监听者（调用方持强引用，随服务端生命周期常驻）。 */
	public static void addAbortListener(java.util.function.Consumer<Path> listener) {
		ABORT_LISTENERS.add(listener);
	}

	private static void fireAborted(Path target) {
		if (target == null) {
			return;
		}
		for (java.util.function.Consumer<Path> listener : ABORT_LISTENERS) {
			try {
				listener.accept(target);
			} catch (Throwable t) {
				SmileSRadio.LOGGER.debug("下载中止监听者处理失败：{}", t.toString());
			}
		}
	}


	/** 调度线程（只负责取任务、起工作线程，自己不下载）。 */
	private static volatile Thread dispatcher;

	/** 还活着的工作线程数，以及它的互斥量（见 {@link #dispatchLoop()}）。 */
	private static final Object WORKERS_LOCK = new Object();
	private static int workersAlive;

	/**
	 * <b>请求后台下载</b>该 URL（幂等、不阻塞）。
	 *
	 * <p>用于"未缓存网络条目"的<b>挂起</b>流程：解析时先把它记为挂起并调用本方法，
	 * 播放到那一行会直接跳过；等这里下载完成后，下次解析它就会出现在可播列表里。
	 */
	public static void requestDownload(String url) {
		requestDownload(url, Integer.MAX_VALUE);
	}

	/**
	 * 请求后台下载，并给出它在<b>播放顺序</b>里的位置（小的先下）。
	 *
	 * <p>同一个 URL 重复请求是幂等的：已经排队时只会在「新顺序更靠前」的情况下
	 * 把它的位置提前，不会重新排到队尾——否则每次解析都会把刚要下的那首挤到最后。
	 *
	 * @param playOrder 播放顺序（txt 里的条目序号）；{@link Integer#MAX_VALUE} 表示不关心
	 */
	public static void requestDownload(String url, int playOrder) {
		if (url == null || url.isBlank()) {
			return;
		}
		// 磁盘余量不足时连排队都不必：反正下下来也写不进去，
		// 排进队列只会「下载→被拦→移除→下次解析再排」地空转，还把日志刷满。
		//
		// 不在这里打日志：解析是高频调用，说明由 localFileFor 那条节流后的 WARN 承担。
		// 空间恢复后不需要手动干预——下一次解析走到这里就会正常排队。
		if (!CacheBudget.writable()) {
			return;
		}
		// DRM 加密的源永远转不出可播产物，重下多少次都一样：直接不排队
		if (isDrmBlocked(url)) {
			return;
		}
		if (!QUEUED.add(url)) {
			// 已排队或正在下载：只可能把顺序提前，见上面的说明
			synchronized (PENDING) {
				Integer old = PENDING.get(url);
				if (old != null && playOrder < old) {
					PENDING.put(url, playOrder);
				}
			}
			return;
		}
		ensureDispatcher();
		synchronized (PENDING) {
			PENDING.put(url, playOrder);
			PENDING.notifyAll();
		}
	}

	private static void ensureDispatcher() {
		if (dispatcher != null) {
			return;
		}
		synchronized (RemoteAudioCache.class) {
			if (dispatcher != null) {
				return;
			}
			Thread t = new Thread(RemoteAudioCache::dispatchLoop, "RadioSmile-RemoteDispatch");
			t.setDaemon(true);
			t.start();
			dispatcher = t;
		}
	}

	/**
	 * 调度循环：只保证「工作线程数 = 当前并发额度」，自己从不下载。
	 *
	 * <p>工作线程是<b>常驻</b>的（见 {@link #workerLoop()}）：一个线程下完一首之后
	 * <b>立刻</b>去队列取下一首，而不是等调度器发现「少了一个」再新建线程。
	 * 这一点直接决定列表预热的速度：队列是 1~5、其中第 2 首先下完时，
	 * 空出来的那一路应当马上接上第 6 首（1、6、3、4、5），
	 * 而不是空等一次线程创建。
	 *
	 * <p>线程数不超过当前额度：额度调大后最多 500&nbsp;ms 内补上新线程；
	 * 额度调小时，多出来的线程把手头那一首下完就自行退出（见 {@link #workerLoop()}）。
	 */
	private static void dispatchLoop() {
		while (true) {
			synchronized (WORKERS_LOCK) {
				while (workersAlive >= Math.max(1, DownloadConfig.maxConcurrent())) {
					try {
						WORKERS_LOCK.wait(500L);
					} catch (InterruptedException e) {
						return;
					}
				}
				workersAlive++;
			}
			Thread worker = new Thread(RemoteAudioCache::workerLoop, "RadioSmile-RemoteFetch");
			worker.setDaemon(true);
			worker.start();
		}
	}

	/**
	 * 工作线程主体：<b>取一首 → 下完 → 立刻取下一首</b>，直到队列空或被中断。
	 *
	 * <p>这就是「谁先下完谁顶上」：线程不随任务结束而销毁，所以列表里
	 * 第 2 首先下完时，它那一路立刻接下第 6 首，其余 1、3、4、5 完全不受影响。
	 */
	private static void workerLoop() {
		try {
			while (true) {
				// 额度被调小：多余线程把手里这一首下完就退出（下一轮再检查）
				synchronized (WORKERS_LOCK) {
					if (workersAlive > Math.max(1, DownloadConfig.maxConcurrent())) {
						return;
					}
				}
				Queued next = takeNextUrl();
				if (next == null) {
					return;
				}
				downloadOne(next);
			}
		} finally {
			synchronized (WORKERS_LOCK) {
				workersAlive--;
				WORKERS_LOCK.notifyAll();
			}
		}
	}

	/** 队列里取出来的一项：地址 + 它在播放顺序里的位置（让路重排时要用）。 */
	private record Queued(String url, int order) {
	}

	/** 下载一首（带校验：若期间已被其它路径下好就直接复用），并在结束后转码。 */
	private static void downloadOne(Queued task) {
		String url = task.url();
		boolean failed = false;
		boolean permanent = false;
		try {
			Path local = fetchForQueue(url, task.order());
			if (local != null) {
				SmileSRadio.LOGGER.info("网络音频后台下载完成：{}", local.getFileName());
				// <b>下载完必须立刻转码</b>，这是修复"时序完全乱"的关键一步。
				//
				// 时间轴只接受 MP3（见 PlaylistTimeline.of）：若这里不转，
				// 后续 resolveTracks() 拿到的仍是 .m4s/.flac 原文件，
				// 会被时间轴剔除或算不出时长 —— 表现为整条列表定位错乱。
				//
				// 早期这里是"下载完成 → 清缓存"，指望下一轮预热去转码；
				// 但预热只在 load()/reload 时跑一次，下载完成后没有任何东西
				// 再触发它，于是那个文件永远停在"已下载、未转码"的状态。
				AudioTranscoder.preheat(List.of(local));
				// 完成后清 txt 解析缓存，让下次解析把它并入可播列表
				radiosmile.radio.TxtPlaylist.clearCache();
			} else {
				failed = true;
				permanent = isPermanentGiveUp(url);
			}
		} catch (Throwable error) {
			SmileSRadio.LOGGER.warn("网络音频后台下载失败：{}", url, error);
			failed = true;
		} finally {
			QUEUED.remove(url);
			// 让过路的一首按原播放顺序重新排队：不这么做它就真的从队列里消失了，
			// 等下次解析 txt 才回来——而那可能是几分钟以后。
			if (YIELDED.remove(url)) {
				requestDownload(url, task.order());
			} else if (failed && !permanent) {
				// <b>失败自动重排队</b>：以前失败后要等下一次 txt 解析才回来，
				// 而解析只在订阅/换台/重载时触发——上游抖一下，这首就可能
				// 整个会话都下不回来。这里带退避自动补几轮；判定为「永久失败」
				// 的（4xx 已注释、超限、磁盘放不下）不重试，别对死地址空转。
				scheduleRetry(url, task.order());
			}
		}
	}

	/** 失败重试：最多 {@value #MAX_RETRY_ATTEMPTS} 次，间隔按次数翻倍（30s 起）。 */
	private static final int MAX_RETRY_ATTEMPTS = 3;
	private static final long RETRY_BASE_DELAY_MS = 30_000L;
	/** 失败次数的记仇窗口：超过这么久没再失败就清零（上游可能已经修好了）。 */
	private static final long RETRY_WINDOW_MS = 10 * 60_000L;
	/** URL -> 重试时刻（到点前 takeNextUrl 不碰它）。 */
	private static final java.util.Map<String, Long> RETRY_AT =
			new java.util.concurrent.ConcurrentHashMap<>();
	/** URL -> [失败次数, 上次失败时刻]。 */
	private static final java.util.Map<String, long[]> FAIL_COUNT =
			new java.util.concurrent.ConcurrentHashMap<>();

	private static void scheduleRetry(String url, int order) {
		long[] record = FAIL_COUNT.compute(url, (key, old) -> {
			long now = System.currentTimeMillis();
			if (old == null || now - old[1] > RETRY_WINDOW_MS) {
				return new long[] {1, now};
			}
			old[0]++;
			old[1] = now;
			return old;
		});
		if (record[0] > MAX_RETRY_ATTEMPTS) {
			SmileSRadio.LOGGER.warn("网络音频连续 {} 次下载失败，本轮放弃（下次解析列表时会再试）：{}",
					record[0], url);
			FAIL_COUNT.remove(url);
			return;
		}
		long delay = RETRY_BASE_DELAY_MS << (record[0] - 1);
		RETRY_AT.put(url, System.currentTimeMillis() + delay);
		requestDownload(url, order);
	}

	/**
	 * 该 URL 刚才那次失败是不是「不值得再试」的永久性失败。
	 *
	 * <p>下载线程在确定失败原因时会把它记进 {@link #PERMANENT_FAILED}：
	 * 4xx 已自动注释、被判定为直播流、超过体积上限、磁盘放不下——
	 * 这些重试一万次也是同样结果；5xx/超时/断流这类暂时性故障才会重试。
	 */
	private static boolean isPermanentGiveUp(String url) {
		return PERMANENT_FAILED.remove(url);
	}

	/** 本次进程里被判定为「永久失败」的 URL（只影响紧接着的一次重试判断）。 */
	private static final java.util.Set<String> PERMANENT_FAILED =
			java.util.concurrent.ConcurrentHashMap.newKeySet();

	/**
	 * 该 URL 是否已被判定为<b>「永久失败、确认无法获取」</b>。
	 *
	 * <p>4xx、直播流、超体积上限、磁盘放不下这类重试无意义的原因（见
	 * {@link #isPermanentGiveUp}）。播放列表解析用它决定「这条到底还占不占位」：
	 * 只有它和 DRM 标记才算「确定资源无法获取」，其余未缓存条目一律以占位形式
	 * 留在列表内（保证曲池曲目数与 txt 逻辑列表一致，不随下载进度波动）。
	 */
	public static boolean isPermanentFailed(String url) {
		return url != null && PERMANENT_FAILED.contains(url);
	}

	/**
	 * 该 URL 的缓存<b>目标路径</b>（{@code <id>.tmp}），无论下载是否已经开始。
	 *
	 * <p><b>临时名即正式名</b>（全程零改名），所以这个路径在「排队未下载 → 下载中 →
	 * 已下完」三个阶段恒定不变——挂起条目用它占位进入播放列表，下好之后
	 * 同一个路径自然成为普通曲目，列表结构不需要任何调整。
	 *
	 * @return 目标路径；缓存目录不可用（世界还没加载等）时返回 {@code null}
	 */
	public static Path expectedFileFor(String url) {
		Path dir = remoteDir();
		if (dir == null || url == null || url.isBlank()) {
			return null;
		}
		return dir.resolve(cacheIdFor(url) + ".tmp");
	}

	/** 后台队列取一首：带上播放顺序，让路后能按原位重排。 */
	private static Path fetchForQueue(String url, int order) {
		return fetch(url, true, order);
	}

	/**
	 * 取出播放顺序最靠前的待下载 URL；队列为空时阻塞等待。
	 *
	 * <p><b>每次取任务前都重新轮询一遍当前的播放列表</b>，把队列顺序刷新成
	 * 「现在的列表里谁排最前」：txt 会在播放期间被服主增删曲目，解析时记下的
	 * 行序很快就会过时——马上要播的那首必须永远最先下载。
	 */
	private static Queued takeNextUrl() {
		while (true) {
			synchronized (PENDING) {
				while (PENDING.isEmpty()) {
					try {
						PENDING.wait(1000L);
					} catch (InterruptedException e) {
						return null;
					}
				}
			}
			refreshOrdering();
			synchronized (PENDING) {
				String best = null;
				int bestOrder = Integer.MAX_VALUE;
				long now = System.currentTimeMillis();
				for (java.util.Map.Entry<String, Integer> entry : PENDING.entrySet()) {
					// 到不了重试时刻的先放一边；全都在等就回外层再等一秒
					Long retryAt = RETRY_AT.get(entry.getKey());
					if (retryAt != null && retryAt > now) {
						continue;
					}
					if (entry.getValue() < bestOrder) {
						bestOrder = entry.getValue();
						best = entry.getKey();
					}
				}
				if (best == null) {
					// 全都在等重试时刻：等一秒再轮询，不要空转
					try {
						PENDING.wait(1000L);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return null;
					}
					continue;
				}
				RETRY_AT.remove(best);
				PENDING.remove(best);
				return new Queued(best, bestOrder);
			}
		}
	}

	/**
	 * 按当前播放列表刷新下载排序。
	 *
	 * <p>对每个 txt 频道现取一次「网络条目的行序」（不下载、只读文本），
	 * 同一 URL 取各列表里最靠前的行序；已经不在任何列表里的挪到最后。
	 * 队列空转一次的成本只有几次小文件读取，换来的是「下一首要播的永远最先下」。
	 */
	private static void refreshOrdering() {
		java.util.Map<String, Integer> fresh = new java.util.HashMap<>();
		try {
			for (RadioStation station : RadioStationRegistry.stations()) {
				if (station == null || station.isStreaming()) {
					continue;
				}
				Path txt = RadioStationRegistry.playlistTxtOf(station);
				if (txt == null) {
					continue;
				}
				for (java.util.Map.Entry<String, Integer> entry
						: TxtPlaylist.networkOrder(txt).entrySet()) {
					fresh.merge(entry.getKey(), entry.getValue(), Math::min);
				}
			}
		} catch (Throwable t) {
			SmileSRadio.debug("刷新下载排序失败（沿用原顺序）：{}", t.toString());
			return;
		}
		if (fresh.isEmpty()) {
			return;
		}
		synchronized (PENDING) {
			for (String url : PENDING.keySet()) {
				Integer order = fresh.get(url);
				PENDING.put(url, order != null ? order : Integer.MAX_VALUE);
			}
		}
	}

	/**
	 * 启动清扫：删掉上次进程崩溃留下的<b>预分配但没下完</b>的缓存文件，
	 * 并把<b>旧命名的完整缓存</b>统一迁移成 {@code <id>.tmp}。
	 *
	 * <p>预分配让「文件存在」不再等于「数据完整」：半截文件没有校验包（.proof），
	 * 后面整段是零填充，一旦被当成缓存播出去就是一片噪声。完整文件必定有
	 * .proof（下载收尾必然写），所以「没有 .proof 的都是垃圾」，开服时清一次
	 * 最安全——那时还没有任何下载任务在跑。
	 *
	 * <p><b>迁移</b>：升级前的缓存是 {@code <id>.<ext>}（按探测出的扩展名命名）。
	 * 新命名只有 {@code <id>.tmp} 一种，读取侧虽由 {@link #findAnyCachedFile} 兜底，
	 * 但目录里两种名字并存没有必要——有 .proof（= 完整）的旧文件就地改名成
	 * {@code .tmp}，从此目录里只有一种正式文件名。每份只迁一次，之后启动零成本。
	 */
	public static void sweepIncomplete() {
		if (!SWEEP_DONE.compareAndSet(false, true)) {
			return;
		}
		Path dir = remoteDir();
		if (dir == null) {
			// 目录还不可用（比如配置还没加载）：允许下次再试
			SWEEP_DONE.set(false);
			return;
		}
		// 先收齐列表再动文件：边遍历目录边改名/删除在 Windows 上可能
		// 让枚举失效（抛 DirectoryIteratorException），逐条处理不可靠。
		java.util.List<Path> files;
		try (java.util.stream.Stream<Path> list = Files.list(dir)) {
			files = list.filter(Files::isRegularFile).toList();
		} catch (Throwable t) {
			SmileSRadio.LOGGER.debug("清扫未完成的下载缓存失败：{}", t.toString());
			return;
		}
		int migrated = 0;
		for (Path path : files) {
			if (GROWING.containsKey(absolute(path))) {
				continue;
			}
			String name = path.getFileName().toString();
			// 校验包自己与元信息永远保留：它们是「完整」的判据来源
			if (name.endsWith(".proof") || name.endsWith(".json")) {
				continue;
			}
			int dot = name.lastIndexOf('.');
			String stem = dot > 0 ? name.substring(0, dot) : name;
			String ext = dot > 0 && dot < name.length() - 1
					? name.substring(dot + 1).toLowerCase(java.util.Locale.ROOT) : "";
			if (ext.equals("tmp")) {
				continue;
			}
			boolean hasProof = Files.isRegularFile(dir.resolve(stem + ".proof"));
			// 没有 .proof 就是「没下完」：正式文件 <id>.tmp 与旧命名的半截都一样处理
			if (!hasProof) {
				try {
					Files.deleteIfExists(path);
				} catch (IOException e) {
					SmileSRadio.LOGGER.debug("清扫半截缓存失败 {}: {}", name, e.toString());
				}
				continue;
			}
			// 完整的旧命名缓存：统一迁移成 <id>.tmp
			Path target = dir.resolve(stem + ".tmp");
			try {
				if (Files.isRegularFile(target)) {
					// 同 id 已经有一份 .tmp（升级后的新缓存）：旧文件是残留，删掉
					Files.deleteIfExists(path);
					SmileSRadio.LOGGER.debug("旧命名缓存与新缓存并存，删除残留：{}", name);
				} else {
					try {
						Files.move(path, target, StandardCopyOption.ATOMIC_MOVE);
					} catch (java.nio.file.AtomicMoveNotSupportedException e) {
						Files.move(path, target);
					}
					migrated++;
					SmileSRadio.LOGGER.debug("旧命名缓存已统一为 .tmp：{}", name);
				}
			} catch (IOException e) {
				// 改名失败不致命：findAnyCachedFile 的兜底还在，旧文件照常可播
				SmileSRadio.LOGGER.debug("旧命名缓存迁移失败 {}: {}", name, e.toString());
			}
		}
		if (migrated > 0) {
			SmileSRadio.LOGGER.info("旧版网络缓存已统一为 .tmp 命名：{} 个文件", migrated);
		}
	}

	private static final java.util.concurrent.atomic.AtomicBoolean SWEEP_DONE =
			new java.util.concurrent.atomic.AtomicBoolean();

	/**
	 * 下载额度：<b>全进程</b>同时进行的下载数上限（配置项 {@code max_concurrent_downloads}）。
	 *
	 * <p>它管的是「真正在传字节」的线程数，而不是队列长度：队列可以很长，
	 * 但同时连上游的连接数必须受控——服务端上行本就有限，并发太多会把
	 * <b>正在播放的那条流</b>也拖下水，听感上就是「一下载就卡」。
	 */
	private static final Slots SLOTS = new Slots();

	/** 配置改动后调用：立刻把新额度应用到限流器（已排队的任务不必重启）。 */
	public static void onDownloadSettingsChanged() {
		SLOTS.setLimit(DownloadConfig.maxConcurrent());
	}

	/**
	 * 带优先级的信号量。
	 *
	 * <h2>为什么不用 {@code java.util.concurrent.Semaphore}</h2>
	 * 它没有优先级：播放中的那一首（{@code interactive}）会和后台预热的几首
	 * 排在同一条 FIFO 里，最坏情况要等前面几首下完才轮到自己——用户听到的是
	 * 「切到一首没缓存的歌，先卡十几秒」。而「马上要播」和「提前准备」对延迟的
	 * 敏感度差了两个数量级，值得单独一条队。
	 *
	 * <p>另外它需要支持<b>运行时改额度</b>（`/radio reload` 改配置），
	 * 以及「一次取多个额度」（快速下载要把一个文件切成几片并行）——
	 * 后者用 {@link #tryAcquire(int)} 非阻塞地能做几个做几个：拿不到足够分片时
	 * 少切几片照样能下，绝不因此死等（多个任务互相占着一部分额度时，
	 * 谁都不肯放，硬等就是死锁）。
	 *
	 * <h2>「让路」是一条真规则，不只是排队顺序</h2>
	 * 排队顺序只解决「还没开始的」：如果额度已经被 5 首后台预热占满，
	 * 播放端仍要等某一首<b>整首</b>下完（几分钟）。所以播放端进入等待时会挂一个
	 * 「让路票」（{@link #wantYield()}），正在传字节的后台任务在下一个检查点
	 * 领到票就自己中断、把额度退回来——退回来的那一份正好给播放端。
	 * 票只会被领走一次，不会出现「五路同时撤退」的浪费。
	 */
	private static final class Slots {
		private int limit = Math.max(1, DownloadConfig.maxConcurrent());
		private int active;
		/** 等待中的调用方，按到达顺序（用于「立即要播的排在后台前面」）。 */
		private final java.util.ArrayDeque<Waiter> waiters = new java.util.ArrayDeque<>();
		/** 「有人在等额度」的无锁快查：下载循环每个检查点只看这个布尔。 */
		private volatile boolean demandHint;
		/** 让路票的时刻：0 表示没有票。 */
		private long yieldTicket;

		synchronized int limit() {
			return this.limit;
		}

		synchronized void setLimit(int value) {
			this.limit = Math.max(1, value);
			notifyAll();
		}

		/** 取一个额度；调用方必须在 finally 里 {@link #release(int)}。 */
		synchronized void acquire(GrowingDownload job) throws InterruptedException {
			Waiter me = new Waiter(job);
			this.waiters.addLast(me);
			if (job.isInteractive()) {
				// 新来的播放请求要抢在后面的后台等待者之前
				notifyAll();
			}
			try {
				while (!canEnter(me)) {
					if (job.isInteractive()) {
						wantYield();
					}
					// 500ms 兜底：任务可能在等待期间被提权（后台预热 -> 正在播放）
					wait(500L);
				}
				this.active++;
				if (job.isInteractive()) {
					// 目的已经达到，票作废
					this.demandHint = false;
					this.yieldTicket = 0L;
				}
			} finally {
				this.waiters.remove(me);
				// 自己走了也可能给别人腾出了「前面没有高优先级」的条件
				notifyAll();
			}
		}

		/** 非阻塞地再取最多 {@code max} 个额度，返回真正拿到的数量。 */
		synchronized int tryAcquire(int max) {
			if (interactiveWaiting()) {
				// 播放端正等着额度：分片不许把剩下的全吃掉
				return 0;
			}
			int got = 0;
			while (got < max && this.active < this.limit) {
				this.active++;
				got++;
			}
			return got;
		}

		synchronized void release(int count) {
			if (count <= 0) {
				return;
			}
			this.active = Math.max(0, this.active - count);
			notifyAll();
		}

		/** 有任务被提权：唤醒等待者按新优先级重判。 */
		synchronized void wake() {
			notifyAll();
		}

		/** 下载循环的快查：值不值得去领让路票。 */
		boolean demandHint() {
			return this.demandHint;
		}

		synchronized void wantYield() {
			this.demandHint = true;
			this.yieldTicket = System.currentTimeMillis();
		}

		/**
		 * 领一张让路票：领到的那一路应当立刻收摊、退回额度。
		 *
		 * <p>票只发一次；而且必须确认「确实还有播放端在等」——否则刚响应完就会
		 * 被后台任务白白浪费一次已经下了一半的传输。
		 */
		boolean claimYield() {
			if (!this.demandHint) {
				return false;
			}
			synchronized (this) {
				if (!this.demandHint) {
					return false;
				}
				this.demandHint = false;
				if (!interactiveWaiting() || System.currentTimeMillis() - this.yieldTicket > 15_000L) {
					this.yieldTicket = 0L;
					return false;
				}
				this.yieldTicket = 0L;
				return true;
			}
		}

		/** 还有没有「马上要播」的调用方在等额度。 */
		private boolean interactiveWaiting() {
			for (Waiter other : this.waiters) {
				if (other.job != null && other.job.isInteractive()) {
					return true;
				}
			}
			return false;
		}

		/**
		 * 能不能进：额度没满，且<b>排在我前面的等待者里没有「马上要播」的</b>。
		 *
		 * <p>不能用「等待者数量」做判据：那样两个后台等待者会互相把对方判成
		 * 「前面有人」，谁都进不去（并发数一大于 1 就会集体卡死）。
		 * 这里按队列里<b>各自的先后</b>看——同档之间不互斥，本来就该一起下。
		 */
		private boolean canEnter(Waiter me) {
			if (this.active >= this.limit) {
				return false;
			}
			if (me.job != null && me.job.isInteractive()) {
				return true;
			}
			for (Waiter other : this.waiters) {
				if (other == me) {
					return true;
				}
				if (other.job != null && other.job.isInteractive()) {
					return false;
				}
			}
			return true;
		}

		/** 等待者：只需要拿到任务本身，优先级可能被中途改掉（见 {@link GrowingDownload#promote()}）。 */
		private static final class Waiter {
			private final GrowingDownload job;

			Waiter(GrowingDownload job) {
				this.job = job;
			}
		}
	}

	/** 在缓存目录里找该 id 对应的旧命名文件（<code>&lt;id&gt;.&lt;扩展名&gt;</code>，升级前的缓存）。 */
	private static Path findAnyCachedFile(Path dir, String id) {
		try (java.util.stream.Stream<Path> files = Files.list(dir)) {
			return files.filter(Files::isRegularFile)
					.filter(p -> {
						String n = p.getFileName().toString();
						return n.startsWith(id + ".") && !n.endsWith(".proof")
								&& !n.endsWith(".tmp");
					})
					.findFirst().orElse(null);
		} catch (IOException e) {
			return null;
		}
	}

	/**
	 * 该 URL 是否仍在等待下载（挂起状态）。
	 *
	 * <p>供播放层判断"这条是暂时跳过"还是"永远不可用"。
	 *
	 * <p>注意：<b>播放层并不需要主动查询它</b>——挂起条目根本不会进入
	 * {@code TxtPlaylist} 返回的可播列表，所以"播到就跳过"是天然成立的。
	 * 本方法只留给诊断/未来 UI 使用。
	 */
	public static boolean isPending(String url) {
		return url != null && QUEUED.contains(url);
	}

	/**
	 * <b>只查缓存，绝不下载</b>：返回该 URL 已缓存且仍然有效的本地文件。
	 *
	 * <p>用途：解析 txt 时先用本方法快速判断"这条已经缓存了吗"，命中就直接排进可播队列，
	 * 不必等网络。<b>未命中的条目不参与排序，也不需要特殊处理</b>——
	 * 它会走到 {@link #requestDownload} 进入后台下载队列，播放到那一行时自动跳过
	 * （见 {@code TxtPlaylist} 的挂起逻辑）。
	 *
	 * <p>早期这里曾配合"三级优先级"（本地 &gt; 已缓存网络 &gt; 未缓存网络）使用，
	 * 但那个设计<b>会打乱按行顺序</b>，与"播放顺序 = txt 行从上到下"冲突，
	 * 已移除。现在只保留"已缓存就排进去"这一条简单规则。
	 *
	 * <p>校验成本很低：一次 Range 请求只取头部几 KB。若服务器不支持 Range
	 * 或网络异常，返回 {@code null}（按"未缓存"处理，宁可重下也不拿旧缓存）。
	 *
	 * @return 已缓存且通过校验的本地文件；否则 {@code null}
	 */
	public static Path cachedFileIfValid(String url) {
		return cachedFileIfValid(url, true);
	}

	/**
	 * 只查缓存，可选择是否做网络校验。
	 *
	 * <h2>为什么需要"跳过网络校验"这个开关</h2>
	 * {@link #cachedFileIfValid(String)} 每次都要发一次 Range 请求，
	 * 实测对境外主机<b>每次约 1 秒</b>。而它被 {@code resolveTracks()} 调用，
	 * 后者又会在订阅、哈希校验、每次 /reload 时反复执行——
	 * 一份含 4 个网络条目的 txt 解析一次就要 4.5 秒，明显卡顿。
	 *
	 * <p>因此区分两种调用场景：
	 * <ul>
	 *   <li><b>播放路径</b>（需要确定能不能播）：做校验，但要缓存校验结果（见 {@link #VERIFIED}）；
	 *   <li><b>预检路径</b>（只是想知道"大概在不在"）：跳过网络，直接看文件存在性。</li>
	 * </ul>
	 *
	 * @param verify {@code true} 时做 Range 校验；{@code false} 只看本地文件是否存在
	 */
	public static Path cachedFileIfValid(String url, boolean verify) {
		Path dir = remoteDir();
		if (dir == null || url == null || url.isBlank()) {
			return null;
		}
		String id = cacheIdFor(url);
		// 已判定为 DRM 加密的条目：连排队都不必，它永远转不出可播的 MP3
		if (isDrmBlocked(url)) {
			return null;
		}
		// <b>下载中的临时文件就是正式文件</b>（不再重命名，见 GrowingDownload 的类注释）：
		// 最终形态是 <code>&lt;id&gt;.tmp</code>；老版本缓存的 <code>&lt;id&gt;.&lt;ext&gt;</code>
		// 由 findAnyCachedFile 兜底，两者共用同一份 .proof。
		Path audio = dir.resolve(id + ".tmp");
		Path proof = dir.resolve(id + ".proof");
		Path existing = Files.isRegularFile(audio) ? audio : findAnyCachedFile(dir, id);
		if (existing == null) {
			return null;
		}
		if (!verify) {
			// 「有缓存」= 完整下完（有校验包）或确实有下载任务正在补齐。
			//
			// 加了后半句是因为渐进式缓存会在文件还没写完时就发布：那种文件值得立刻播，
			// 但「有文件」不能等于「有缓存」——否则上次崩溃留下的半截文件
			// 会被当成可播曲目，播到断点就没了下文。重启后 ACTIVE 是空的，
			// 半截文件自然被排除，下次解析会重新下载。
			return Files.isRegularFile(proof) || ACTIVE.containsKey(url) ? existing : null;
		}
		// 校验结果缓存：同一 URL 在 TTL 内不重复发请求。
		// 这是解析速度的关键——否则每次 resolveTracks() 都要等 1 秒/条目。
		long now = System.currentTimeMillis();
		Boolean cachedVerdict = VERIFIED.get(url);
		Long verifiedAt = VERIFIED_AT.get(url);
		if (cachedVerdict != null && verifiedAt != null
				&& now - verifiedAt < VERIFY_TTL_MILLIS) {
			return cachedVerdict ? existing : null;
		}
		boolean ok = matchesProof(url, proof);
		VERIFIED.put(url, ok);
		VERIFIED_AT.put(url, now);
		return ok ? existing : null;
	}

	/** 校验结果缓存（URL -> 是否仍然有效）。 */
	private static final java.util.Map<String, Boolean> VERIFIED =
			new java.util.concurrent.ConcurrentHashMap<>();
	private static final java.util.Map<String, Long> VERIFIED_AT =
			new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * 校验结果的缓存时长（毫秒）。
	 *
	 * <p>取 10 分钟：足够让同一次播放会话内的反复解析都命中缓存，
	 * 又不会让"上游文件真的改了"很久都发现不了。
	 * 服主想强制刷新时可用 {@link #clearVerification()}。
	 */
	private static final long VERIFY_TTL_MILLIS = 10 * 60 * 1000L;

	/** 清空校验结果缓存（配置重载时调用，确保改动立即生效）。 */
	public static void clearVerification() {
		VERIFIED.clear();
		VERIFIED_AT.clear();
	}

	/**
	 * 取得该 URL 对应的<b>本地音频文件</b>，必要时下载<b>并等它下完</b>。
	 *
	 * <p>返回的路径可以直接交给 {@link AudioTranscoder} 转码，
	 * 与普通本地文件没有区别。
	 *
	 * <p>想「边下边播」请用 {@link #startProgressive(String)}：本方法会一直等到整个文件
	 * 落到本地才返回，适合「必须拿到完整文件」的场合（转码、txt 预热）。
	 *
	 * @param url 网络音频地址（http/https）
	 * @return 本地文件路径；下载失败返回 {@code null}
	 */
	public static Path localFileFor(String url) {
		return fetch(url, true);
	}

	/**
	 * <b>渐进式缓存</b>：下到一小段（{@value #PUBLISH_BYTES} 字节）就发布成可播文件并返回，
	 * 剩余字节在后台继续补齐——与视频网站「先缓冲一段就能播」是同一套做法。
	 *
	 * <h2>为什么播放不该等整首歌下完</h2>
	 * 一首 320kbps 的歌约 8&nbsp;MB，境外源实测要十几秒。这期间若把条目当「没缓存」，
	 * 播放层就会跳过它（{@code TxtPlaylist} 的挂起语义）——用户听到的是「列表里少了一首」。
	 * 而播放速度（320kbps ≈ 40&nbsp;KB/s）远低于下载速度，只要先缓冲十几秒的量，
	 * 后面边播边补就永远追得上。
	 *
	 * <h2>发布的前提</h2>
	 * 只有<b>能算出整首歌真实时长</b>时才提前发布（见
	 * {@link RemoteMedia#durationMillis(byte[], long)}）。时间轴靠
	 * {@code (now - epoch) % 总时长} 定位，拿半个文件算出的偏短时长会让这首歌
	 * 每十几秒就被判「该下一首」——比不缓存更糟。算不出时长（非 MP3 / 头里没有帧）
	 * 就退回「下完再发布」。
	 *
	 * @return 已可播的本地文件（可能仍在补齐）；失败或仍在等待首批数据时返回 {@code null}
	 */
	public static Path startProgressive(String url) {
		return fetch(url, false);
	}

	/**
	 * 取（必要时启动）该 URL 的下载任务。
	 *
	 * @param waitComplete {@code true} 等整个文件下完；{@code false} 等「够开播」即可
	 */
	private static Path fetch(String url, boolean waitComplete) {
		return fetch(url, waitComplete, Integer.MAX_VALUE);
	}

	/**
	 * @param playOrder 播放顺序；让路后按它重新排队（{@link Integer#MAX_VALUE} 表示不关心）
	 */
	private static Path fetch(String url, boolean waitComplete, int playOrder) {
		Path dir = remoteDir();
		if (dir == null || url == null || url.isBlank()) {
			return null;
		}
		String id = cacheIdFor(url);
		Path audio = dir.resolve(id + ".tmp");
		Path proof = dir.resolve(id + ".proof");

		// 已判定为 DRM 加密：本地就算还留着文件也放不出来，直接当"没有"
		if (isDrmBlocked(url)) {
			return null;
		}

		if (Files.isRegularFile(audio) && matchesProof(url, proof)) {
			// 校验通过：完全不下载，直接复用
			return audio;
		}
		// 老版本缓存的文件名带扩展名（<id>.mp3 等，升级前下载的）：
		// 检查同 id 下是否有任意已缓存的实体文件
		Path anyExisting = findAnyCachedFile(dir, id);
		if (anyExisting != null && matchesProof(url, proof)) {
			return anyExisting;
		}

		// 接下来必须下载（会新增磁盘占用）。磁盘余量不足时不写：
		// 已经缓存过的照常可播，只是这条新的这次放不出来——
		// 这比「为了放一首歌把存档写坏」的代价小得多。
		if (!CacheBudget.writable()) {
			warnDiskLow(url);
			return null;
		}

		// 同一 URL 只允许一个下载任务：渐进式缓存下，播放层可能在下载途中
		// 又来问一次（每次都重新连上游会把源站请求数翻几倍）。
		//
		// interactive = 「马上要播」：播放路径（开始渐进式缓存）优先于后台预热，
		// 见 {@link Slots}。等整首下完的调用方（后台队列、转码预热）算后台。
		boolean interactive = !waitComplete;
		GrowingDownload job = ACTIVE.compute(url, (key, existing) -> {
			if (existing != null && !existing.isDone()) {
				if (interactive) {
					// 后台预热已经建好了任务，玩家现在切到了这一首：
					// 就地提权，让它插到后台队的前面（否则还要等一整首下完）。
					existing.promote();
				}
				return existing;
			}
			GrowingDownload created = new GrowingDownload(url, dir, id, interactive, playOrder);
			created.start();
			return created;
		});
		return waitComplete ? job.awaitComplete() : job.awaitPublished();
	}

	/** 已发布、仍在补齐的文件（绝对路径 -> 下载任务）。 */
	private static final java.util.Map<Path, GrowingDownload> GROWING =
			new java.util.concurrent.ConcurrentHashMap<>();
	/** 正在下载的 URL -> 任务。 */
	private static final java.util.Map<String, GrowingDownload> ACTIVE =
			new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * 这个文件是不是「还在长」（已发布一部分、后续字节仍在下载）。
	 *
	 * <p>读端据此区分「读到文件末尾」与「只是暂时读到末尾」：
	 * 前者是真的播完了，后者应当等一会儿再读，而不是切下一首。
	 */
	public static boolean isGrowing(Path file) {
		return file != null && GROWING.containsKey(absolute(file));
	}

	/**
	 * <b>「已排进下载队列、但还没下完」的跳过标识</b>。
	 *
	 * <p>语义对应播放编排的规则：列表 12345 里若第 1 首正在下载（渐进式已发布）、
	 * 第 4 首还在队列里等额度，则这一轮的播放顺序就是 1、2、3、5——
	 * 第 4 首<b>本轮直接跳过</b>，等它哪轮真正下好了自然回到轮里。
	 *
	 * <p>判据直接用 {@link #QUEUED}（队列本身就是标识，不再另造一套状态）：
	 * <ol>
	 *   <li>文件在远程缓存目录里——本地音频永远返回 {@code false}；</li>
	 *   <li>不在 {@link #GROWING} 里——在长说明已有任务在为它补字节，
	 *       属于「正在下载」，应当走渐进式播放而不是跳过；</li>
	 *   <li>QUEUED 里有某个 URL 的缓存 id 与该文件同名——它已排进队列还没下完
	 *       （可能卡在额度上、也可能是崩溃残留等重下），本轮跳过。</li>
	 * </ol>
	 */
	public static boolean isQueuedUnstarted(Path file) {
		if (file == null) {
			return false;
		}
		Path dir = remoteDir();
		if (dir == null) {
			return false;
		}
		Path a = absolute(file);
		if (!a.startsWith(absolute(dir)) || GROWING.containsKey(a)) {
			return false;
		}
		String name = a.getFileName().toString();
		int dot = name.lastIndexOf('.');
		String stem = dot > 0 ? name.substring(0, dot) : name;
		for (String url : QUEUED) {
			if (cacheIdFor(url).equals(stem)) {
				return true;
			}
		}
		return false;
	}

	/** 该文件所属下载任务声明的<b>整首时长</b>（毫秒）；没有任务或算不出时返回 {@code -1}。 */
	public static long declaredDurationMillis(Path file) {
		GrowingDownload job = jobOf(file);
		return job == null ? -1L : job.durationMillis;
	}

	/** 该文件所属下载任务声明的<b>总字节数</b>；没有任务时返回 {@code -1}。 */
	public static long declaredSize(Path file) {
		GrowingDownload job = jobOf(file);
		return job == null || job.totalBytes <= 0 ? -1L : job.totalBytes;
	}

	/**
	 * 该文件从开头起<b>连续有效</b>的字节数（真正的数据末尾）。
	 *
	 * <p>预分配让文件长度恒等于整首大小，但后面的字节是零填充；
	 * 读端（{@code FileAudioSource}）必须以本方法的结果为 EOF 判据，
	 * 否则会把预分配的零当音频推给客户端。
	 */
	public static long validBytes(Path file) {
		GrowingDownload job = jobOf(file);
		if (job != null) {
			return job.validBytes;
		}
		try {
			return Files.isRegularFile(file) ? Files.size(file) : 0L;
		} catch (IOException e) {
			return 0L;
		}
	}

	private static GrowingDownload jobOf(Path file) {
		return file == null ? null : GROWING.get(absolute(file));
	}

	private static Path absolute(Path file) {
		try {
			return file.toAbsolutePath().normalize();
		} catch (RuntimeException e) {
			return file;
		}
	}

	/**
	 * 淘汰远程缓存时的保护判定：最近访问过的、或校验包刚写出的不删。
	 *
	 * <p>远程文件没有「正在转码」这个状态（转码读的是它，但转码对象在
	 * baked 目录里），所以保护窗口比 baked 设得短一些——远程原件重下的代价
	 * 是网络流量，而 baked 重转的代价是 CPU，两者都远小于「删掉正在播的文件」。
	 */
	private static boolean isProtected(Path file) {
		if (file == null) {
			return false;
		}
		try {
			long age = System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis();
			return age < REMOTE_PROTECT_WINDOW_MS;
		} catch (IOException e) {
			return false;
		}
	}

	/**
	 * 远程原件在淘汰时的保护窗口。
	 *
	 * <p>与 {@code AudioTranscoder} 同样的道理：远程原件在转码前会被直接播放，
	 * 窗口必须覆盖单曲时长，否则「播到一半源文件被删」会让流中断。
	 */
	private static final long REMOTE_PROTECT_WINDOW_MS = 45L * 60 * 1000;

	private static volatile long lastDiskWarnAt;

	/**
	 * 磁盘不足导致的「跳过下载」告警，每分钟最多一条。
	 *
	 * <p>不加节流的话，一份写着几十个网络地址的 txt 每次解析都会刷几十行同样的 WARN，
	 * 而这条信息本身只需要让服主看到一次——他知道该清盘了。
	 */
	private static void warnDiskLow(String url) {
		long now = System.currentTimeMillis();
		if (now - lastDiskWarnAt < 60_000L) {
			return;
		}
		lastDiskWarnAt = now;
		SmileSRadio.LOGGER.warn(
				"磁盘余量不足（{}），已暂停缓存新下载；已有缓存仍可播放。"
						+ "本条暂不可播：{}（同类告警每分钟最多一条）",
				CacheBudget.describe(), url);
	}

	/**
	 * 按当前预算压缩远程原件目录。
	 *
	 * <p>由启动/重载流程调用，理由与 {@link AudioTranscoder#sweepCache()} 相同：
	 * 开局先把上一次运行的残留压回预算，别等它涨到把盘写满。
	 *
	 * <p>校验结果缓存也要一并清掉——被删掉的文件还留在 {@code VERIFIED} 里
	 * 会让「本地有缓存」的判断继续为真，下一次校验却直接读文件失败。
	 */
	public static void sweepCache() {
		Path dir = remoteDir();
		if (dir == null) {
			return;
		}
		long freed = CacheBudget.enforce(dir, CacheBudget.remoteBudget(),
				RemoteAudioCache::isProtected, true);
		if (freed > 0) {
			clearVerification();
			SmileSRadio.LOGGER.info("网络音频缓存已压回预算，释放 {} MB（{}）",
					freed / 1024 / 1024, CacheBudget.describe());
		}
	}

	/**
	 * <b>单个</b>网络音频文件的大小上限（字节）。
	 *
	 * <p>它挡的不是「目录总量」——那是 {@link CacheBudget} 的事。
	 * 它挡的是「无限直播流」：那种地址没有 Content-Length、chunked 无限传输，
	 * 若不设上限会一直下载，磁盘被写满、转码永远不启动。
	 *
	 * <p>取 256MB：320kbps 下约 106 分钟，够放一整场演唱会或超长混音，
	 * 又能在 10&nbsp;GB 的小盘上留下回旋余地。
	 * （原值 512MB 是按宽裕磁盘定的，单个文件就吃掉 10&nbsp;GB 盘的 5%，
	 * 对缓存这种可重建的派生数据来说不划算。）
	 */
	private static final long MAX_CACHE_BYTES = 256L * 1024 * 1024;

	/**
	 * 「够开播」的字节数：下到这么多就先发布，剩下的边播边补。
	 *
	 * <p>取 512&nbsp;KB：320kbps 约 13 秒、128kbps 约 32 秒的音频量。
	 * 播放本身只吃约 40&nbsp;KB/s，只要开头有十几秒的余量，
	 * 即使后续下载偶尔卡顿也不会播到空。
	 */
	private static final long PUBLISH_BYTES = 512L * 1024;

	/**
	 * 启用「分片并行下载」的最小文件长度。
	 *
	 * <p>太小的文件切片反而更慢：每片都要一次 TLS 握手 + 一次请求往返，
	 * 一个 200&nbsp;KB 的文件分成 5 片，光是建立连接就比下载本身久。
	 * 取 1&nbsp;MB（320kbps 约 26 秒音频）：短于此的单流下完也就一两秒，没必要分片。
	 */
	private static final long FAST_MIN_TOTAL_BYTES = 1024L * 1024;

	/**
	 * 后台下载「让路检查」的颗粒度：每传这么多字节看一眼有没有播放端在等额度。
	 *
	 * <p>取 256&nbsp;KB：太小会让每个分块都进一次锁，太大则让路慢半拍。
	 * 检查本身是无锁的布尔读，只有真的要让路时才去领票。
	 */
	private static final long YIELD_CHECK_BYTES = 256L * 1024;

	/**
	 * 在 txt 播放列表里把某个"流式传输"的地址<b>注释掉</b>。
	 *
	 * <p>等价于 {@code commentOutInTxt(url, "流式传输，无法缓存")}，见后者。
	 */
	public static synchronized void markStreamingInTxt(String url) {
		commentOutInTxt(url, "流式传输，无法缓存");
	}

	/**
	 * 在 txt 播放列表里把某个地址所在行<b>注释掉</b>（行首加 {@code # }）。
	 *
	 * <h2>为什么要改用户的文件</h2>
	 * 进入播放列表的网络源只有两种结局：要么能下载、能转码、能算时长，要么压根放不出来。
	 * 后者仅靠日志里一行 WARN 是<b>看不见</b>的——服主下次打开 txt 看到的仍是一行正常的地址，
	 * 会以为"只是这次网络不好"，于是每次开服都重试一遍、每次都在日志里刷同样的失败。
	 *
	 * <p>直接注释掉，服主打开文件就能看到原因：
	 * <pre>
	 *   # [已禁用：流式传输，无法缓存] https://x/live.mp3
	 *   # [已禁用：HTTP 403，源文件已失效] https://y/dead.mp3
	 * </pre>
	 *
	 * <h2>为什么保留原行内容</h2>
	 * 不删除、只注释：服主可能想把它改好再启用（直播流应当配在频道上而不是放进 txt，
	 * 失效的签名直链需要重新取一次），保留原文便于直接编辑或复制。
	 * 要恢复这一行，删掉行首的 {@code # [已禁用…] } 前缀即可。
	 *
	 * <h2>写入方式</h2>
	 * 先写同目录临时文件再原子替换：这份文本<b>正被播放线程读</b>，
	 * 直接原地覆写会让它有机会读到半截文件（表现为"播放列表突然变空"）。
	 *
	 * @param url    要禁用的地址（按整行匹配，允许行尾带注释）
	 * @param reason 写进注释行的原因，如 {@code HTTP 404，源文件已失效}
	 */
	public static synchronized void commentOutInTxt(String url, String reason) {
		if (url == null || url.isBlank()) {
			return;
		}
		// 扫描范围：配置根目录下的所有 txt（audio/ 是常规位置，
		// 但 file 字段也允许指向 config/radio-smile/ 下的任意相对路径，
		// 所以两处都扫，避免"放在根目录的 txt 不会被注释"）。
		Path base = RadioStationRegistry.baseDir();
		if (base == null || !Files.isDirectory(base)) {
			// 配置目录尚未初始化（例如单元测试环境）：无从注释，直接返回
			SmileSRadio.LOGGER.debug("配置目录未初始化，跳过 txt 注释：{}", url);
			return;
		}
		java.util.List<Path> txtFiles = new java.util.ArrayList<>();
		try (java.util.stream.Stream<Path> walk = Files.walk(base, 3)) {
			walk.filter(Files::isRegularFile)
					.filter(TxtPlaylist::isTxtPlaylist)
					.forEach(txtFiles::add);
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("扫描 txt 播放列表失败", e);
		}
		for (Path txt : txtFiles) {
			commentLineIn(txt, url, reason);
		}
	}

	/** 把 txt 中提到该 URL 的行注释掉（已注释的跳过，避免重复加前缀）。 */
	private static void commentLineIn(Path txt, String url, String reason) {
		try {
			java.nio.charset.Charset charset = java.nio.charset.StandardCharsets.UTF_8;
			java.util.List<String> lines = Files.readAllLines(txt, charset);
			boolean changed = false;
			for (int i = 0; i < lines.size(); i++) {
				String line = lines.get(i);
				String trimmed = line == null ? "" : line.trim();
				if (trimmed.startsWith("#")) {
					// 已经是注释：可能在上一轮已经处理过
					continue;
				}
				// 只处理"整行就是这个 URL"或"以它开头"的情况，避免误伤其它内容
				if (trimmed.equals(url) || trimmed.startsWith(url + " ")) {
					lines.set(i, "# [已禁用：" + reason + "] " + trimmed);
					changed = true;
				}
			}
			if (!changed) {
				return;
			}
			// 复用 TxtPlaylist 的原子写入：同一份文本可能正被播放线程读，
			// 直接原地覆写会让它读到半截内容。
			TxtPlaylist.writeAtomically(txt, lines);
			SmileSRadio.LOGGER.info("已在 txt 中注释掉一条失效源（{}）：{}", reason, txt.getFileName());
			// 内容变了，解析缓存要失效
			TxtPlaylist.clearCache();
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("注释 txt 行失败 {}", txt, e);
		}
	}

	/**
	 * 一个 URL 的<b>下载任务</b>：自己跑在后台线程上，支持「先发布一小段、其余继续补齐」。
	 *
	 * <h2>为什么从「同步下载」改成任务对象</h2>
	 * 渐进式缓存有两个消费者：想立刻开播的播放层（只要前面一小段）和必须拿到完整文件的
	 * 转码流程。若下载是同步方法，第二个消费者就会再开一条连接、把同一首歌下两遍。
	 * 做成任务后，同一个 URL 全局只有一个下载，两个消费者用不同的等待方式取结果：
	 * <ul>
	 *   <li>{@link #awaitComplete()}：等到整首落地（转码、txt 预热用）；</li>
	 *   <li>{@link #awaitPublished()}：等到「够开播」就返回（播放层用）。</li>
	 * </ul>
	 *
	 * <h2>发布（publish）是什么</h2>
	 * 下载先按整首大小预分配 {@code <id>.tmp}（Steam 式预留磁盘空间）；写满 {@link #PUBLISH_BYTES} 且能算出整首时长时，
	 * 把任务登记进 {@link #GROWING}——读端据此知道
	 * 「读到末尾只是暂时没有，等下还会有」。剩下没下完的字节继续往同一个文件填充。
	 * <b>临时名就是正式名</b>（<code>&lt;id&gt;.tmp</code>，全程零改名）：
	 * 下载完成的字节本来就是正式文件，改一次名只多一次目录项写，
	 * 而格式识别交给 {@link AudioTranscoder#extensionOf} 的内容嗅探。
	 */
	private static final class GrowingDownload {
		private final String url;
		private final Path dir;
		private final String id;
		/** 它在播放顺序里的位置：让路之后要按原位置重新排队，不能掉到队尾。 */
		private final int playOrder;
		/**
		 * 「马上要播」的任务优先拿下载额度（见 {@link Slots}）。
		 *
		 * <p>不是 final：后台预热可能先把任务建起来，玩家随后切到那一首——
		 * 这时必须能把已经存在的任务<b>提权</b>，否则它仍然排在后台队里等，
		 * 表现就是「切到一首正在排队的歌还要卡十几秒」。
		 */
		private volatile boolean interactive;

		private volatile boolean done;
		private volatile boolean failed = true;
		private volatile Path target;
		private volatile Path proof;
		private volatile Path published;
		private volatile Path finished;
		/**
		 * 文件开头起<b>连续有效</b>的字节数。
		 *
		 * <p>预分配之后文件长度恒等于整首大小，读端不能再拿「文件长度」当数据末尾——
		 * 那后面是预分配的零填充，不是音频。读端据此判断真正的 EOF（见
		 * {@code FileAudioSource} 的读循环）。只有顺序下载会渐进发布，
		 * 因此这里只在顺序路径上推进；分片下载在全部到齐前不发布。
		 */
		private volatile long validBytes;
		/** 本次任务是不是「给播放端腾额度」主动中断的：要按原顺序重新排队。 */
		private volatile boolean yielded;
		/** 服务器声明的总字节数；未知为 -1。 */
		private volatile long totalBytes = -1L;
		/** 由头部算出的整首时长；算不出为 -1（此时不提前发布）。 */
		private volatile long durationMillis = -1L;
		/** 本次下载是否允许「够一段就发布」。 */
		private volatile boolean canPublish;
		/** 本任务当前持有的下载额度数（基础 1 个 + 快速下载额外要到的分片数）。 */
		private int slots;

		GrowingDownload(String url, Path dir, String id, boolean interactive, int playOrder) {
			this.url = url;
			this.dir = dir;
			this.id = id;
			this.interactive = interactive;
			this.playOrder = playOrder;
		}

		boolean isInteractive() {
			return this.interactive;
		}

		/**
		 * 提权成「马上要播」并唤醒等待者。
		 *
		 * <p>后台预热已经把任务建起来（此时它可能正卡在 {@link Slots#acquire} 里），
		 * 玩家切到这一首时走的就是这里：优先级当场生效，不需要取消重建。
		 */
		void promote() {
			if (this.interactive) {
				return;
			}
			this.interactive = true;
			SLOTS.wake();
		}

		void start() {
			Thread worker = new Thread(this::run, "RadioSmile-RemoteFetch");
			worker.setDaemon(true);
			worker.start();
		}

		boolean isDone() {
			return this.done;
		}

		/** 等到「够开播」为止；失败返回 {@code null}。 */
		Path awaitPublished() {
			synchronized (this) {
				while (this.published == null && !this.done) {
					try {
						wait(500L);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return null;
					}
				}
				return this.published;
			}
		}

		/** 等到整个文件落地；失败返回 {@code null}。 */
		Path awaitComplete() {
			synchronized (this) {
				while (!this.done) {
					try {
						wait(1000L);
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						return null;
					}
				}
				return this.failed ? null : this.finished;
			}
		}

		private void run() {
			// <b>真正的并发上限在这里</b>：调度线程只管排队，连上游之前必须拿到额度。
			// 拿不到就等着——队列可以很长，但同时连出去的连接数必须受控。
			try {
				SLOTS.acquire(this);
				this.slots = 1;
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				abandon();
				return;
			}
			HttpURLConnection conn = null;
			Path temp = this.dir.resolve(this.id + ".tmp");
			try {
				// 1) 先判定性质：直播流永远下不完，绝不能进缓存。
				//    判据看响应头（icy-metaint / Content-Length / Content-Range），
				//    见 {@link RemoteMedia}。
				RemoteMedia.Info info = RemoteMedia.probe(this.url);
				if (info != null && info.kind() == RemoteMedia.Kind.LIVE) {
					SmileSRadio.LOGGER.warn(
							"网络地址是流式传输（{}），已在 txt 中自动注释并跳过：{}",
							info.reason(), this.url);
					markStreamingInTxt(this.url);
					PERMANENT_FAILED.add(this.url);
					return;
				}

				conn = open(this.url);
				int code = conn.getResponseCode();
				if (code != 200) {
					if (isPermanentFailure(code)) {
						// <b>先看本地有没有完整副本</b>：上游失效 ≠ 这条不能播。
						// 可能是校验包（.proof）丢失、或上游换了签名导致校验必然失败，
						// 但音频本体早就完整落在 cache/remote 里了。
						// 那种情况下注释掉这一行等于亲手删掉一个能播的曲目。
						Path usable = findAnyCachedFile(this.dir, this.id);
						if (usable != null && Files.isRegularFile(usable) && Files.size(usable) > 0) {
							SmileSRadio.LOGGER.warn(
									"网络音频源已失效（HTTP {}），但本地已有缓存，继续使用：{}", code, this.url);
							this.finished = usable;
							this.published = usable;
							this.failed = false;
							return;
						}
						// <b>确定性的 4xx = 这条源确实失效了</b>：过期签名直链返回 403/404，
						// 地址写错返回 400/404，权限不足返回 401——同一个请求再发一万次
						// 也是同样的结果，重试只是白等。此时直接在 txt 里注释掉这一行，
						// 服主打开文件就知道"这行为什么没了"，而不是每次开服都在日志里刷一遍。
						SmileSRadio.LOGGER.warn(
								"网络音频源已失效（HTTP {}），已在 txt 中自动注释并跳过：{}", code, this.url);
						commentOutInTxt(this.url, "HTTP " + code + "，源文件已失效");
						PERMANENT_FAILED.add(this.url);
					} else {
						// 5xx / 408 / 429：上游故障或限流，属于暂时性问题，
						// <b>绝不能</b>因为一次失败就去改配置文件。
						SmileSRadio.LOGGER.warn("下载网络音频失败（HTTP {}，属暂时性，稍后重试）：{}",
								code, this.url);
					}
					return;
				}

				long declared = conn.getContentLengthLong();
				if (declared < 0 && info != null && info.length() > 0) {
					declared = info.length();
				}
				if (declared < 0) {
					// 没有总长度：chunked 无限传输，下不完就是下不完。
					// 用户要求：发现流式传输的文件时<b>自动在 txt 里注释掉并跳过</b>，
					// 这样服主下次打开 txt 就能直接看到"这行被禁用了"以及原因。
					SmileSRadio.LOGGER.warn(
							"网络地址是流式传输（无文件长度），已在 txt 中自动注释并跳过：{}", this.url);
					markStreamingInTxt(this.url);
					PERMANENT_FAILED.add(this.url);
					return;
				}
				if (declared > MAX_CACHE_BYTES) {
					SmileSRadio.LOGGER.warn("网络音频过大（{} MB > 上限 {} MB），拒绝缓存：{}",
							declared / 1024 / 1024, MAX_CACHE_BYTES / 1024 / 1024, this.url);
					markStreamingInTxt(this.url);
					PERMANENT_FAILED.add(this.url);
					return;
				}
				// 光看「现在能不能写」不够：余量 900MB 时写一个 300MB 的文件，
				// 写下去余量只剩 600MB，后面所有缓存都得停。这一笔要单独算。
				if (!CacheBudget.canFit(declared)) {
					SmileSRadio.LOGGER.warn(
							"磁盘余量不足以再放这个文件（需要 {} MB，{}），跳过下载：{}",
							declared / 1024 / 1024, CacheBudget.describe(), this.url);
					PERMANENT_FAILED.add(this.url);
					return;
				}
				this.totalBytes = declared;

				// <b>预分配磁盘空间</b>（Steam 式）：先把临时文件占到整首大小，
				// 之后顺序/分片下载都往相应位置填数据。好处是下到一半磁盘满了
				// 会立刻报错，而不是像「边下边长」那样最后才发现放不下。
				preallocate(temp, declared);

				// 快速下载：先把<b>能要到的</b>额度要来，再按额度切片。
				// 要不到足够的片也没关系——少切几片照样下（见 Slots#tryAcquire 的说明）。
				// 只在文件够大时才要额度：几秒钟就能下完的小文件多占额度没有意义。
				int parts = 1;
				if (DownloadConfig.fastUsable() && declared >= FAST_MIN_TOTAL_BYTES) {
					int extra = SLOTS.tryAcquire(Math.max(0, SLOTS.limit() - 1));
					this.slots += extra;
					parts = 1 + extra;
				}

				long written;
				boolean released;
				boolean parallel = false;
				if (parts >= 2) {
					// 这条连接只用来读响应头（状态码、总长度）：分片要另开自己的连接，
					// 所以先把它放掉。留着它不读，几 MB 的响应体会把源站的写缓冲填满，
					// 等于白白占着一条连接，源站还可能因此卡住（首包都要等它写完）。
					if (conn != null) {
						conn.disconnect();
						conn = null;
					}
					try {
						long startedAt = System.currentTimeMillis();
						downloadParallel(temp, declared, parts);
						parallel = true;
						SmileSRadio.LOGGER.info("网络音频分片下载完成：{} 片，用时 {} ms，{} KB：{}",
								parts, System.currentTimeMillis() - startedAt,
								declared / 1024, this.url);
					} catch (RangeUnsupported e) {
						// 源站回 200 而不是 206：不支持按偏移取。这不是错误——
						// 很多老站点都这样，打一条 INFO 让人能解释「为什么开了快速下载也没变快」。
						SmileSRadio.LOGGER.info("源站不支持 Range 分片，退回单流下载：{}", this.url);
						Files.deleteIfExists(temp);
					}
				}
				if (parallel) {
					// 分片是按偏移写进同一个文件的：到齐了才是一个完整文件。
					// 所以这里不发布「半截」——渐进式开播只由单流下载提供
					// （取舍见 DownloadConfig 的类注释）。
					byte[] head = readHead(temp, 2048);
					prepareTarget(head, head.length, info);
					written = declared;
					released = true;
				} else {
					if (conn == null) {
						// 分片失败退回时连接已经放掉了，重开一条。
						// 状态码再确认一次：这期间源站可能刚好把文件下架。
						conn = open(this.url);
						int again = conn.getResponseCode();
						if (again != HttpURLConnection.HTTP_OK) {
							throw new IOException("重新打开下载连接失败 HTTP " + again);
						}
					}
					Progress progress = downloadSequential(conn, temp, declared, info);
					written = progress.written();
					released = progress.released();
				}
			// 长度校验：声明的和实际写到的不一致，说明下载被截断了。
			// （低21）已发布的部分<b>不再删除</b>——播放端可能正持有这个文件读半截，
			// Windows 上也删不掉。改成截到有效长度并通知播放端跳曲。
			if (declared > 0 && written != declared) {
				SmileSRadio.LOGGER.warn("网络音频下载不完整（{}/{} 字节）：{}", written, declared, this.url);
				Files.deleteIfExists(temp);
				abortPublished();
				return;
			}
				if (!released) {
					// 临时文件即正式文件（<id>.tmp），写完就位，不再改名。
					// 这里只需确保 target 字段已初始化（头部一直没触发过 prepareTarget 时）。
					prepareTarget(null, 0, info);
				}
				writeProof(this.url, this.target, this.proof);
				this.finished = this.target;
				if (this.published == null) {
					this.published = this.target;
				}
				this.failed = false;
				SmileSRadio.LOGGER.info("网络音频已缓存到本地：{} -> {}（{}，{}）",
						this.url, this.target.getFileName(),
						declared / 1024 / 1024 + " MB",
						this.durationMillis > 0 ? (this.durationMillis / 1000 + " 秒") : "时长未知");
				// 新文件落盘后立即按预算压缩，保证「一边下一边删旧的」，
				// 而不是攒到下次启动才发现超了（那时磁盘可能早就满了）。
				CacheBudget.enforceRemote(this.dir, RemoteAudioCache::isProtected);
			} catch (Yielded e) {
				// <b>让路</b>：播放端在等额度，这次不算失败，也不留半截文件。
				// 删除后由 {@link #downloadOne} 按原来的播放顺序重新排队，
				// 等播放端那首开了头再继续。
				try {
					Files.deleteIfExists(temp);
				} catch (IOException ignored) {
					// 删不掉就留给下次覆盖
				}
				this.yielded = true;
				YIELDED.add(this.url);
				SmileSRadio.LOGGER.debug("后台下载先让路给正在播放的曲目：{}", this.url);
			} catch (IOException e) {
				SmileSRadio.LOGGER.warn("下载网络音频失败：{}", this.url, e);
				// （低21）已发布出去的半截文件<b>不再删除</b>：播放端可能正持有它。
				// 截到有效长度、通知播放端跳曲，文件本体留给启动清扫/预算回收。
				abortPublished();
				try {
					Files.deleteIfExists(temp);
				} catch (IOException ignored) {
					// 清理失败无妨，下次会覆盖
				}
			} finally {
				if (conn != null) {
					conn.disconnect();
				}
				Path targetPath = this.target;
				if (targetPath != null) {
					GROWING.remove(absolute(targetPath));
				}
				synchronized (this) {
					this.done = true;
					notifyAll();
				}
				ACTIVE.remove(this.url, this);
				// 额度一定要还：漏还一个，重启前就永久少一路并发，
				// 而且现象是「下载越用越慢」——不报错，只能靠数线程发现。
				SLOTS.release(this.slots);
				this.slots = 0;
			}
		}

		/**
		 * 下载中途放弃<b>已经发布过的</b>半截文件（低21）。
		 *
		 * <p>旧做法是把 target 直接删掉，问题有二：播放端此刻可能正持有这个文件
		 * （Windows 上删不掉，留下清不掉的半截），而且删掉等于把正在播的那首硬掐断。
		 * 现在的处置：
		 * <ol>
		 *   <li><b>截断到有效长度</b>——预分配让文件长度恒等于整首大小，任务移出
		 *       {@link #GROWING} 后读端只能按文件长度判 EOF，不截的话预分配的
		 *       零填充会被当成音频推出一串杂音；</li>
		 *   <li>{@code published = null + notifyAll}——等待中的调用方如实看到失败；</li>
		 *   <li>触发中止监听者——播放编排会顺着 EOF 跳下一首
		 *       （{@code swapTo} 关闭旧源、释放文件句柄），订阅者收到换曲提示。</li>
		 * </ol>
		 * 文件本体保留（无 .proof，启动清扫与缓存预算会回收）。
		 */
		private void abortPublished() {
			Path target = this.target;
			if (target == null || this.published == null) {
				// 还没发布过：磁盘上只有 .tmp，由调用方清理，无需惊动播放端
				return;
			}
			long valid = Math.max(0L, this.validBytes);
			try {
				if (Files.isRegularFile(target) && Files.size(target) > valid) {
					try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
							target, java.nio.file.StandardOpenOption.WRITE)) {
						channel.truncate(valid);
					}
				}
			} catch (IOException e) {
				// 截断失败（极端：句柄被占）：文件按预分配大小留着，读端最多把
				// 零填充当成尾部数据播一小段杂音，比删掉正在播的文件好得多
				SmileSRadio.LOGGER.warn("截断半截缓存文件失败，留待清扫回收：{}", target.getFileName());
			}
			synchronized (this) {
				this.published = null;
				notifyAll();
			}
			SmileSRadio.LOGGER.warn("网络音频下载中断，保留 {} KB 有效数据，播放端将跳到下一首：{}",
					valid / 1024, this.url);
			fireAborted(target);
		}

		/**
		 * 单流下载（原有行为，含「够一段就发布」的渐进式缓存）。
		 *
		 * <p>从 run() 里抽出来只是为了和分片下载并列，逻辑一字未改。
		 */
		private Progress downloadSequential(HttpURLConnection conn, Path temp, long declared,
				RemoteMedia.Info info) throws IOException {
			long written = 0;
			long nextYieldCheck = YIELD_CHECK_BYTES;
			boolean released = false;
			// 文件已按整首大小预分配好：<b>绝不能</b>用默认的 TRUNCATE_EXISTING 打开，
			// 否则预分配就被截回 0，「预留磁盘空间」的意义全无。显式给 CREATE+WRITE，
			// 写指针从 0 开始顺序前进，文件长度恒等于 declared。
			OutputStream out = Files.newOutputStream(temp,
					java.nio.file.StandardOpenOption.CREATE,
					java.nio.file.StandardOpenOption.WRITE);
			try {
				try (InputStream in = conn.getInputStream()) {
					byte[] buf = new byte[8192];
					byte[] head = new byte[2048];
					int headLen = 0;
					while (true) {
						int n = in.read(buf);
						if (n <= 0) {
							break;
						}
						if (headLen < head.length) {
							int copy = Math.min(n, head.length - headLen);
							System.arraycopy(buf, 0, head, headLen, copy);
							headLen += copy;
						}
						out.write(buf, 0, n);
						written += n;
						this.validBytes = written;
						// 播放端在等额度就收摊：已经发布出去的（released）不让，
						// 那说明这一首已经在播了，让路只会把自己掐断。
						if (!released && !this.interactive && written >= nextYieldCheck) {
							nextYieldCheck = written + YIELD_CHECK_BYTES;
							if (SLOTS.demandHint() && SLOTS.claimYield()) {
								throw new Yielded();
							}
						}
						if (written > MAX_CACHE_BYTES) {
							throw new IOException("超过缓存上限 " + MAX_CACHE_BYTES + " 字节");
						}
						if (!released) {
							// 头部到手后才谈得上「确定扩展名」与「算整首时长」
							prepareTarget(head, headLen, info);
							// 播放速度（约 40 KB/s）远低于下载速度，先缓冲十几秒的量，
							// 后面边播边补就永远追得上。
							this.canPublish = this.durationMillis > 0L && declared > PUBLISH_BYTES;
							if (this.canPublish && written >= PUBLISH_BYTES) {
								out = release(out, temp, written);
								released = true;
							}
						}
					}
				}
			} catch (IOException e) {
				// 中途失败也要把句柄关干净：Windows 上没关的文件删不掉，
				// 会在 cache/remote 里留下一个永远清不掉的 .tmp。
				try {
					out.close();
				} catch (IOException ignored) {
					// 已经在出错路径上，关闭失败不再追究
				}
				throw e;
			}
			out.close();
			return new Progress(written, released);
		}

		/**
		 * <b>分片并行下载</b>：把 {@code total} 字节等分成 {@code parts} 段，
		 * 每段一个 {@code Range} 请求，直接按偏移写进同一个临时文件。
		 *
		 * <h2>为什么写同一个文件而不是各自写 .partN</h2>
		 * 各写一个分片文件的话，结束之后还要再拼一次（额外一次全量 IO + 一份临时空间）。
		 * 分片的目标偏移互不重叠，{@code FileChannel.write(buffer, position)} 是
		 * 定位写，天然可以并发——落盘之后直接就是成品，只剩一次改名。
		 *
		 * <h2>为什么失败时整份作废</h2>
		 * 分片可能有的成功有的失败，缺任何一段都不是可播文件；而「补齐缺的那几段」
		 * 需要记录进度，收益不大（重下一首也就几秒）。所以任何一片失败就整份删除，
		 * 由下一轮解析重新排队。
		 */
		private void downloadParallel(Path temp, long total, int parts) throws IOException {
			long partSize = (total + parts - 1) / parts;
			// 先按最终长度占好文件：各分片按偏移写，文件大小与完整性由长度校验兜底。
			try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(temp.toFile(), "rw")) {
				raf.setLength(total);
			}
			java.util.concurrent.ExecutorService pool =
					java.util.concurrent.Executors.newFixedThreadPool(parts);
			java.util.List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>(parts);
			try {
				for (int i = 0; i < parts; i++) {
					long start = i * partSize;
					long end = Math.min(total, start + partSize) - 1;
					if (start > end) {
						break;
					}
					futures.add(pool.submit(() -> {
						downloadRange(temp, start, end);
						return null;
					}));
				}
				for (java.util.concurrent.Future<?> future : futures) {
					try {
						future.get();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
						throw new IOException("分片下载被中断");
					} catch (java.util.concurrent.ExecutionException e) {
						Throwable cause = e.getCause();
						if (cause instanceof RangeUnsupported unsupported) {
							throw unsupported;
						}
						if (cause instanceof Yielded given) {
							throw given;
						}
						throw cause instanceof IOException io ? io
								: new IOException("分片下载失败：" + cause, cause);
					}
				}
			} finally {
				pool.shutdownNow();
			}
		}

		/** 取一段字节并写到 {@code temp} 的 {@code [start, end]} 位置。 */
		private void downloadRange(Path temp, long start, long end) throws IOException {
			HttpURLConnection conn = open(this.url);
			try {
				conn.setRequestProperty("Range", "bytes=" + start + "-" + end);
				int code = conn.getResponseCode();
				if (code == HttpURLConnection.HTTP_OK) {
					// 服务器忽略了 Range：整份重发。交给单流下载，别在这里把整首吞掉。
					throw new RangeUnsupported();
				}
				if (code != 206) {
					throw new IOException("分片下载失败 HTTP " + code);
				}
				long expected = end - start + 1;
				long pos = start;
				long nextYieldCheck = start + YIELD_CHECK_BYTES;
				byte[] buf = new byte[64 * 1024];
				try (InputStream in = conn.getInputStream();
						java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
								temp, java.nio.file.StandardOpenOption.WRITE)) {
					while (pos <= end) {
						int want = (int) Math.min(buf.length, end - pos + 1);
						int n = in.read(buf, 0, want);
						if (n <= 0) {
							break;
						}
						channel.write(java.nio.ByteBuffer.wrap(buf, 0, n), pos);
						pos += n;
						if (!this.interactive && pos >= nextYieldCheck) {
							nextYieldCheck = pos + YIELD_CHECK_BYTES;
							if (SLOTS.demandHint() && SLOTS.claimYield()) {
								throw new Yielded();
							}
						}
					}
				}
				if (pos - start != expected) {
					throw new IOException("分片长度不足（" + (pos - start) + "/" + expected + " 字节）");
				}
			} finally {
				conn.disconnect();
			}
		}

		/** 从已下好的文件里读头部，用于确定扩展名与时长（分片下载走这条路）。 */
		private static byte[] readHead(Path file, int max) {
			try (InputStream in = Files.newInputStream(file)) {
				return in.readNBytes(max);
			} catch (IOException e) {
				return new byte[0];
			}
		}

		/** 拿不到额度 / 被中断：按「失败」收尾，让等待方立刻醒来。 */
		private void abandon() {
			synchronized (this) {
				this.done = true;
				notifyAll();
			}
			ACTIVE.remove(this.url, this);
		}

		/** 一次下载的进度：写了多少字节、是否已经把半截文件发布出去。 */
		private record Progress(long written, boolean released) {
		}

		/** 源站不支持 {@code Range}（回了 200）：调用方据此退回单流下载。 */
		private static final class RangeUnsupported extends IOException {
			RangeUnsupported() {
				super("源站不支持 Range 请求");
			}
		}

		/**
		 * 主动让路：播放端在等下载额度，后台任务从这里中断。
		 *
		 * <p>不是错误：调用方会删掉半截文件、按原播放顺序重新排队，
		 * 等播放端那首拿到额度之后自己会再轮上。
		 */
		private static final class Yielded extends IOException {
			Yielded() {
				super("让出下载额度给正在播放的曲目");
			}
		}

		/**
		 * 发布：登记「还在长」，返回可以从已写位置继续填充的输出流。
		 *
		 * <p>临时文件即正式文件（<code>&lt;id&gt;.tmp</code>，不再改名——那是一次纯粹的
		 * 元数据操作，能省则省）。文件已按整首大小预分配，所以续写<b>不能</b>用 APPEND
		 * （会写到文件末尾之外，长度校验随之失效），必须定位到「已写到的位置」继续填充。
		 */
		private OutputStream release(OutputStream out, Path temp, long writtenSoFar)
				throws IOException {
			out.close();
			GROWING.put(absolute(this.target), this);
			synchronized (this) {
				this.published = this.target;
				notifyAll();
			}
			SmileSRadio.LOGGER.info("网络音频已缓存首批数据，可立即开播（{} KB / 共 {} MB）：{}",
					PUBLISH_BYTES / 1024, this.totalBytes / 1024 / 1024, this.url);
			// 这一条刚刚从「未缓存」变成「可播」：让 txt 解析结果重算一次，
			// 否则含本地曲目的列表会因为结果被缓存而一直把它排除在外（表现为「跳过」）。
			TxtPlaylist.clearCache();
			java.io.RandomAccessFile raf =
					new java.io.RandomAccessFile(this.target.toFile(), "rw");
			raf.seek(writtenSoFar);
			return new OutputStream() {
				@Override
				public void write(int b) throws IOException {
					raf.write(b);
				}

				@Override
				public void write(byte[] b, int off, int len) throws IOException {
					raf.write(b, off, len);
				}

				@Override
				public void close() throws IOException {
					raf.close();
				}
			};
		}

		/** 按声明的总大小把临时文件占到位（预分配磁盘空间）；失败即放弃本次下载。 */
		private void preallocate(Path temp, long declared) {
			try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(temp.toFile(), "rw")) {
				raf.setLength(declared);
			} catch (IOException e) {
				throw new IllegalStateException("预分配 " + declared + " 字节失败：" + temp, e);
			}
		}

		/**
		 * 确定正式文件路径与校验包路径，并在头部到手时算出整首时长。
		 *
		 * <p><b>正式文件名恒为 <code>&lt;id&gt;.tmp</code></b>（保持临时名，不再重命名——
		 * 每次改名都是一次元数据操作 + 目录项变更，能省则省；语义见 GrowingDownload 类注释）。
		 * 旧版按扩展名命名的 <code>&lt;id&gt;.&lt;ext&gt;</code> 由读取侧的
		 * {@link #findAnyCachedFile} 与 {@link AudioTranscoder#extensionOf}（按内容魔数识别）兜底。
		 */
		private void prepareTarget(byte[] head, int headLen, RemoteMedia.Info info) {
			if (this.target != null) {
				return;
			}
			this.target = this.dir.resolve(this.id + ".tmp");
			this.proof = this.dir.resolve(this.id + ".proof");
			if (head != null && headLen > 0 && this.totalBytes > 0) {
				this.durationMillis = RemoteMedia.durationMillis(
						java.util.Arrays.copyOf(head, headLen), this.totalBytes);
			}
		}
	}

	/**
	 * 该 HTTP 状态码是否代表「这条链接<b>确定性失效</b>」。
	 *
	 * <h2>判据：4xx 里排除掉两个「重试就好」的</h2>
	 * 4xx 是<b>客户端侧</b>被拒绝——同样的 URL、同样的请求头，重发多少次都是同样结果：
	 * <ul>
	 *   <li>{@code 400} 地址本身不合法；</li>
	 *   <li>{@code 401}/{@code 403} 需要鉴权 / 签名已过期（临时签名直链的典型表现）；</li>
	 *   <li>{@code 404}/{@code 410} 文件不存在 / 已被删除。</li>
	 * </ul>
	 * 唯一的例外是 {@code 408 Request Timeout} 与 {@code 429 Too Many Requests}——
	 * 这两个明确表示「过会儿再来」，与链接是否有效无关。
	 *
	 * <p>反过来，{@code 5xx} 是<b>上游故障</b>：换一台源站、重启一次网关就好了，
	 * 因一次 502 就把服主的播放列表改掉是不可接受的。所以只有 4xx 才触发自动注释。
	 *
	 * @param code HTTP 状态码
	 * @return {@code true} 表示应当把该行在 txt 里注释掉
	 */
	private static boolean isPermanentFailure(int code) {
		if (code < 400 || code >= 500) {
			return false;
		}
		return code != 408 && code != 429;
	}

	/**
	 * 用 Range 请求取头部字节，写校验包。
	 *
	 * <p>校验包内容 = 头部字节原文。判断"变了没有"就是重新取一次头部做逐字节比较
	 * （再由 {@link #matchesProof} 折算成哈希比较）。
	 */
	private static void writeProof(String url, Path audio, Path proof) {
		try {
			byte[] head;
			long total = Files.size(audio);
			HttpURLConnection conn = null;
			try {
				conn = open(url);
				conn.setRequestProperty("Range", "bytes=0-" + (PROOF_BYTES - 1));
				int code = conn.getResponseCode();
				if (code == 206) {
					try (InputStream in = conn.getInputStream()) {
						head = in.readNBytes(PROOF_BYTES);
					}
				} else {
					// 服务器不支持 Range：用已下载文件的开头即可（不再发请求）
					try (InputStream in = Files.newInputStream(audio)) {
						head = in.readNBytes(PROOF_BYTES);
					}
				}
			} finally {
				if (conn != null) {
					conn.disconnect();
				}
			}
			java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(head.length + Long.BYTES);
			buf.putLong(total);
			buf.put(head);
			Files.write(proof, buf.array());
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("写入网络音频校验包失败：{}", url, e);
		}
	}

	/**
	 * 判断本地缓存是否仍然匹配上游。
	 *
	 * <h2>关键取舍：拿不到证明 ≠ 文件变了</h2>
	 * 早期这里"任何异常都视为不匹配"。在真实场景下这是错的，因为
	 * 很多音频直链是<b>临时签名地址</b>（带 {@code deadline}/{@code e}/{@code sign} 等参数），
	 * 几个小时后必然失效：
	 * <pre>
	 *   https://.../x.m4s?...&amp;deadline=1795441514&amp;upsig=...
	 * </pre>
	 * URL 过期后请求返回 403，校验失败 —— 但我们<b>早就把文件完整下载到本地了</b>，
	 * 那个本地文件是完全有效的音频。此时若判定"不匹配"并丢弃缓存，
	 * 就等于把一个能播的文件扔了、去重下一个注定失败的链接。
	 *
	 * <p>所以现在的判据分两类：
	 * <ul>
	 *   <li><b>拿到了新的头部且与校验包不一致</b> → 文件确实变了，缓存失效；</li>
	 *   <li><b>请求失败 / 服务器不支持 Range / 无网络</b> → <b>继续信任已有缓存</b>。
	 *       理由：本地文件是完整的，播放它比"什么都不播"好得多。</li>
	 * </ul>
	 */
	private static boolean matchesProof(String url, Path proof) {
		if (!Files.isRegularFile(proof)) {
			return false;
		}
		HttpURLConnection conn = null;
		try {
			byte[] saved = Files.readAllBytes(proof);
			if (saved.length < Long.BYTES) {
				return false;
			}
			java.nio.ByteBuffer buf = java.nio.ByteBuffer.wrap(saved);
			long savedTotal = buf.getLong();
			byte[] savedHead = new byte[buf.remaining()];
			buf.get(savedHead);

			conn = open(url);
			conn.setRequestProperty("Range", "bytes=0-" + (savedHead.length - 1));
			int code = conn.getResponseCode();
			if (code != 206) {
				// 服务器不支持 Range（或链接已失效返回 403）：
				// 无法低成本校验，但<b>本地缓存本来就是完整的</b>，继续用它。
				// 只有在"能拿到新头部却对不上"时才真正判失效（见下方比较）。
				SmileSRadio.LOGGER.debug(
						"服务器未返回 Range（HTTP {}），沿用本地缓存：{}", code, url);
				return true;
			}
			byte[] currentHead;
			try (InputStream in = conn.getInputStream()) {
				currentHead = in.readNBytes(savedHead.length);
			}
			if (!java.util.Arrays.equals(savedHead, currentHead)) {
				return false;
			}
			// Content-Range 里带总大小，用它做第二道校验
			String contentRange = conn.getHeaderField("Content-Range");
			if (contentRange != null) {
				int slash = contentRange.lastIndexOf('/');
				if (slash > 0) {
					try {
						long currentTotal = Long.parseLong(contentRange.substring(slash + 1).trim());
						return currentTotal == savedTotal;
					} catch (NumberFormatException ignored) {
						// 解析不了就只信头部比对
					}
				}
			}
			return true;
		} catch (Exception e) {
			// <b>拿不到证明就继续用本地缓存</b>（见方法注释：
			// 临时签名地址过期后必然请求失败，但本地文件仍然完好）。
			SmileSRadio.LOGGER.debug("无法校验网络音频（沿用本地缓存）：{} - {}", url, e.getMessage());
			return true;
		} finally {
			if (conn != null) {
				conn.disconnect();
			}
		}
	}

	/**
	 * 按文件头魔数识别音频容器（公开入口）。
	 *
	 * <p>为什么需要：正式文件名不再带扩展名（<code>&lt;id&gt;.tmp</code>），
	 * 转码白名单与「原生 MP3 直推」的判定都改走内容识别——读 12 字节头部，
	 * 零拷贝零改名，代价可忽略。
	 *
	 * @return 识别出的扩展名（{@code mp3}/{@code ogg}/{@code flac}/{@code wav}/
	 *         {@code m4a}）；识别不出来返回空串
	 */
	public static String sniffAudioKind(Path file) {
		if (file == null || !Files.isRegularFile(file)) {
			return "";
		}
		String detected = detectByMagic(file);
		return detected == null ? "" : detected;
	}

	/**
	 * 按文件头魔数识别音频容器。
	 *
	 * <p>为什么需要：有些服务返回的 URL 没有扩展名（如 {@code /stream?id=123}），
	 * 只能看内容。识别不出来返回 {@code null}。
	 */
	private static String detectByMagic(Path file) {
		try (InputStream in = Files.newInputStream(file)) {
			byte[] head = in.readNBytes(12);
			if (head.length < 4) {
				return null;
			}
			// ID3 标签或 MP3 帧同步
			if (head[0] == 'I' && head[1] == 'D' && head[2] == '3') {
				return "mp3";
			}
			if ((head[0] & 0xFF) == 0xFF && (head[1] & 0xE0) == 0xE0) {
				return "mp3";
			}
			// OGG
			if (head[0] == 'O' && head[1] == 'g' && head[2] == 'g' && head[3] == 'S') {
				return "ogg";
			}
			// FLAC
			if (head[0] == 'f' && head[1] == 'L' && head[2] == 'a' && head[3] == 'C') {
				return "flac";
			}
			// RIFF/WAVE
			if (head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F') {
				return "wav";
			}
			// MP4/ISO-BMFF：第 4..8 字节是 "ftyp"（B 站的 .m4s 就是这种）
			if (head.length >= 8 && head[4] == 'f' && head[5] == 't'
					&& head[6] == 'y' && head[7] == 'p') {
				return "m4a";
			}
			return null;
		} catch (IOException e) {
			return null;
		}
	}

	private static HttpURLConnection open(String url) throws IOException {
		HttpURLConnection conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
		conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
		conn.setReadTimeout(READ_TIMEOUT_MS);
		conn.setInstanceFollowRedirects(true);
		conn.setRequestProperty("User-Agent", "SmileRadio/1.0");
		return conn;
	}
}
