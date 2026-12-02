package radiosmile.radio;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Collection;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import javax.imageio.ImageIO;

import radiosmile.SmileSRadio;

/**
 * 频道图标的<b>来源解析、缩放与编码</b>。
 *
 * <h2>为什么单独拎出来</h2>
 * 图标现在有两条来源（服务器上的文件、任意 http(s) 图片地址）和两条出口
 * （S2C 与 HTTP），这些逻辑塞在 {@code RadioStationRegistry} 里会让那个类继续膨胀，
 * 也不利于「同一份原图、多个尺寸」的缓存复用。
 *
 * <h2>统一输出 PNG</h2>
 * 服主放的可能是 JPEG / GIF / BMP / WebP，而客户端的 {@code ImageIO}
 * 未必装了解码器（WebP 尤其常见）。所以这里<b>一律转成 PNG</b> 再发出去：
 * PNG 是客户端唯一确定能解的格式，尺寸小时体积也不比 JPEG 大多少。
 * 唯一的例外是「本来就是 PNG 且已经不比目标大」——原样返回，省一次编解码。
 *
 * <h2>按像素档位出图</h2>
 * 界面里图标按 16×16 个 GUI 单位绘制，实际需要多少物理像素取决于 GUI 缩放
 * （1~4 倍），所以固定 32px 会在 3、4 倍缩放下糊掉——那正是「降得有点过头」。
 * 现在由客户端报需求、服务端按档位出图：缓存键里带档位，
 * 同一张原图的不同尺寸各自缓存，互不干扰。
 *
 * <h2>内容版本（5 位哈希）</h2>
 * 只按「地址」缓存有两个死角：远程图换了内容但地址没变、本地文件被同名替换。
 * 所以每个来源都算一个<b>内容版本</b>——原图字节 SHA-1 的前
 * {@value #HASH_CHARS} 位——它既是渲染缓存的键的一部分，也随响应发给客户端：
 * 客户端存着上次看到的版本，之后只问一次 {@code hashonly} 就能判断要不要重拉整张图。
 */
public final class IconLibrary {
	/**
	 * 支持的档位。
	 *
	 * <p>界面显示框是 16 个 GUI 单位，1~4 倍缩放分别需要 16 / 32 / 48 / 64，
	 * 48 会吸附到 64。128 / 256 是高分屏与大图展示的余量，不请求就不会生成。
	 */
	public static final int[] SIZES = {16, 32, 64, 128, 256};

	/** 请求里没写尺寸时用的档位（也是旧调用方的行为）。 */
	public static final int DEFAULT_PX = 32;

	/** 网络图标的有效期：过期后重新拉一次。 */
	private static final long REMOTE_TTL_MS = 6L * 60L * 60L * 1000L;
	/** 下载失败后的冷却，避免每次打开界面都卡在同一个坏地址上。 */
	private static final long REMOTE_RETRY_MS = 60_000L;
	/** 单张图标的体积上限（原图，未缩放）。 */
	private static final long MAX_REMOTE_BYTES = 16L * 1024L * 1024L;
	private static final int HTTP_TIMEOUT_MS = 8000;

	private static final byte[] EMPTY = new byte[0];

	/**
	 * 内容版本的长度：原图字节 SHA-1 的<b>前 5 位</b>十六进制。
	 *
	 * <p>只用来判断「换没换过图」，不承担任何安全职责，5 位（约一百万种）足够——
	 * 它要出现在每个响应里，太长纯属浪费上行。
	 */
	public static final int HASH_CHARS = 5;

	/**
	 * 已缩放的图：{@code 源键|档位} -> PNG 字节。
	 *
	 * <p>LRU 逐出（访问序）：超上限只丢「最久没用的一张」，不再整表清空——
	 * 频道×档位一多，整表清空会让下一轮请求全部重新渲染，CPU 周期性抖动。
	 */
	private static final Map<String, byte[]> RENDERED = java.util.Collections.synchronizedMap(
			new java.util.LinkedHashMap<>(64, 0.75F, true) {
				@Override
				protected boolean removeEldestEntry(Map.Entry<String, byte[]> eldest) {
					return size() > 256;
				}
			});
	/** 网络图标的当前内容：缓存名 -> 字节、抓取时间与内容版本。 */
	private static final Map<String, Remote> REMOTE = new ConcurrentHashMap<>();
	/** 本地图标的内容版本：{@code file:路径@时间/长度} -> 5 位哈希（省掉重复读盘）。 */
	private static final Map<String, String> LOCAL_HASH = new ConcurrentHashMap<>();
	/** 下载失败的时刻：缓存名 -> 时间戳（负缓存）。 */
	private static final Map<String, Long> FAILED = new ConcurrentHashMap<>();
	/** 同一份缓存的抓取锁（不同图标之间互不阻塞）。 */
	private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();

	/**
	 * 「重载时核对远程图有没有换」的线程。
	 *
	 * <p>单线程足够：重载是低频操作，而且这里全是网络等待，
	 * 线程多了只会让同一时刻的上行互相抢带宽。
	 */
	private static final java.util.concurrent.ExecutorService VERIFY_EXECUTOR =
			java.util.concurrent.Executors.newSingleThreadExecutor(runnable -> {
				Thread thread = new Thread(runnable, "RadioSmile-IconVerify");
				thread.setDaemon(true);
				return thread;
			});

	private IconLibrary() {
	}

	/** 解析结果：一把能判断「是否换过图」的键 + 原始字节。 */
	private record Source(String key, byte[] bytes) {
	}

	/** 网络图标的当前内容；{@code hash} 是原图字节的内容版本（见 {@link #HASH_CHARS}）。 */
	private record Remote(byte[] bytes, long fetchedAt, String hash) {
	}

	/**
	 * 把任意像素需求吸附到档位：向上取最近的一档，超出上限取最大档。
	 *
	 * <p>{@code 0} 或负数表示「没指定」，返回 {@link #DEFAULT_PX}。
	 */
	public static int snap(int px) {
		if (px <= 0) {
			return DEFAULT_PX;
		}
		for (int size : SIZES) {
			if (size >= px) {
				return size;
			}
		}
		return SIZES[SIZES.length - 1];
	}

	/** 是不是一个 http(s) 图片地址（而不是 {@code icons/} 下的文件名）。 */
	public static boolean isRemote(String icon) {
		if (icon == null) {
			return false;
		}
		String value = icon.trim();
		return value.regionMatches(true, 0, "http://", 0, 7)
				|| value.regionMatches(true, 0, "https://", 0, 8);
	}

	/**
	 * 把 {@code icon} 字段解析成本地路径（仅本地来源）。
	 *
	 * <p>与音频路径同理：Windows 写的 {@code \} 在 Linux 上不是分隔符，
	 * 所以先统一成正斜杠；{@code icons/} 下找不到时再按 {@code stations.json}
	 * 所在目录找一次。
	 */
	public static Path resolveLocal(String icon) {
		if (icon == null || icon.isBlank() || isRemote(icon)) {
			return null;
		}
		String normalized = icon.trim().replace('\\', '/');
		// 示例配置里的占位路径不属于任何真实文件，当成「没有图标」
		if (normalized.startsWith("example-assets/") || normalized.contains("/example-assets/")) {
			return null;
		}
		Path icons = RadioStationRegistry.iconDir();
		Path base = RadioStationRegistry.baseDir();
		if (icons == null || base == null) {
			return null;
		}
		Path inIcons = icons.resolve(normalized).normalize();
		if (Files.isRegularFile(inIcons)) {
			return inIcons;
		}
		Path direct = base.resolve(normalized).normalize();
		return Files.isRegularFile(direct) ? direct : inIcons;
	}

	/**
	 * 取该频道图标的指定尺寸 PNG。
	 *
	 * <p>缓存键是 {@code 源键|档位}，而源键里已经带了内容版本；所以<b>先查缓存、
	 * 再读源</b>是安全且必要的：本地图标只做一次 stat（路径 + 修改时间 + 长度），
	 * 远程图标只在内存里查已下载的那份。以前是「先整张读出来再查缓存」，
	 * 等于缓存只省了缩放、没省 IO——每帧每行一次全量读盘。
	 *
	 * @param px 期望的长边像素；会吸附到 {@link #SIZES} 的一档
	 * @return PNG 字节；没有图标或读取失败返回空数组
	 */
	public static byte[] png(RadioStation station, int px) {
		if (station == null) {
			return EMPTY;
		}
		int size = snap(px);
		// 1) 便宜的一步：本地只 stat、远程只查内存
		String cheap = cheapKey(station);
		if (cheap != null) {
			byte[] hit = rendered(cheap, size);
			if (hit != null) {
				return hit;
			}
		}
		// 2) 没命中才真正读盘 / 下载
		Source source = source(station);
		if (source == null) {
			return EMPTY;
		}
		byte[] hit = rendered(source.key(), size);
		if (hit != null) {
			return hit;
		}
		byte[] rendered = render(source.bytes(), size);
		if (rendered.length == 0) {
			return EMPTY;
		}
		RENDERED.put(source.key() + "|" + size, rendered);
		return rendered;
	}

	private static byte[] rendered(String key, int size) {
		synchronized (RENDERED) {
			return RENDERED.get(key + "|" + size);
		}
	}

	/**
	 * 不读内容的「来源键」：本地文件的路径 + 修改时间 + 长度，或远程图标当前的地址 + 版本。
	 *
	 * <p>返回 {@code null} 表示「还没拿到过原图」（远程首次请求、或文件不存在），
	 * 调用方据此决定要不要付出读盘/下载的代价。
	 */
	private static String cheapKey(RadioStation station) {
		String icon = station.icon();
		if (icon == null || icon.isBlank()) {
			return null;
		}
		if (isRemote(icon)) {
			String url = icon.trim();
			Remote cached = REMOTE.get(cacheBase(station.id(), url));
			return cached == null ? null : remoteKey(url, cached.hash());
		}
		Path path = resolveLocal(icon);
		if (path == null || !Files.isRegularFile(path)) {
			return null;
		}
		return fileKey(path);
	}

	/** 本地文件的内容标识：只 stat，不读一个字节。 */
	private static String fileKey(Path path) {
		try {
			return "file:" + path.toAbsolutePath() + "@" + Files.getLastModifiedTime(path).toMillis()
					+ "/" + Files.size(path);
		} catch (IOException e) {
			return "file:" + path.toAbsolutePath();
		}
	}

	/** 网络图标的内容标识：地址 + 内容版本，地址没变但图换了也能区分。 */
	private static String remoteKey(String url, String hash) {
		return "url:" + url + "#" + hash;
	}

	/**
	 * 该图标的缓存标识（ETag 用）。
	 *
	 * <p>本地文件带修改时间，换图后自动变；网络图标带<b>内容版本</b>——
	 * 以前只算地址，等于「地址不变就永远回 304」，站点换了图客户端也发现不了。
	 */
	public static String etag(RadioStation station, int px) {
		if (station == null || station.icon() == null) {
			return "0";
		}
		String version = cheapKey(station);
		if (version == null) {
			String icon = station.icon().trim();
			Path path = isRemote(icon) ? null : resolveLocal(icon);
			version = path != null ? fileKey(path) : "url:" + icon;
		}
		return digest(version + "|" + snap(px)).substring(0, 16);
	}

	/**
	 * 该频道图标的<b>内容版本</b>：原图字节 SHA-1 的前 {@value #HASH_CHARS} 位。
	 *
	 * <p>客户端拿它做「图换没换」的快速校验：请求时随响应带回去，之后可以只问
	 * {@code hashonly} 端点（五个字节）就知道要不要重新拉整张图。
	 *
	 * <p>远程图标没缓存过时会走一次下载——这正是它第一次被请求时本来就要付的代价；
	 * 之后都命中内存/磁盘缓存。
	 *
	 * @return 5 位十六进制；没有图标或读不到返回空串
	 */
	public static String hash(RadioStation station) {
		if (station == null) {
			return "";
		}
		String icon = station.icon();
		if (icon == null || icon.isBlank()) {
			return "";
		}
		if (isRemote(icon)) {
			Remote remote = remoteEntry(station.id(), icon.trim());
			return remote == null ? "" : remote.hash();
		}
		Path path = resolveLocal(icon);
		if (path == null || !Files.isRegularFile(path)) {
			return "";
		}
		String key = fileKey(path);
		String cached = LOCAL_HASH.get(key);
		if (cached != null) {
			return cached;
		}
		try {
			String hash = hash5(Files.readAllBytes(path));
			if (LOCAL_HASH.size() > 512) {
				LOCAL_HASH.clear();
			}
			LOCAL_HASH.put(key, hash);
			return hash;
		} catch (IOException e) {
			return "";
		}
	}

	/** 配置重载时清空：本地文件可能被替换，网络地址也可能被改掉。 */
	public static void clear() {
		synchronized (RENDERED) {
			RENDERED.clear();
		}
		LOCAL_HASH.clear();
		REMOTE.clear();
		FAILED.clear();
		LOCKS.clear();
	}

	/**
	 * 按<b>当前配置</b>清理图标缓存。
	 *
	 * <p>缓存的归属是「某个频道的某个图标地址」，所以判定很简单：
	 * <ul>
	 *   <li>频道还在、地址没变 → 留着；</li>
	 *   <li>频道被删掉、或 {@code icon} 换了地址 → 那份缓存没有任何人会再用，删掉；</li>
	 *   <li>地址相同但内容换了（远程 TTL 到期）→ 由下载流程覆盖同名文件。</li>
	 * </ul>
	 *
	 * <p>这正是「换图/删台之后不该在磁盘上留垃圾」的实现方式：
	 * 不需要定时清扫，每次配置加载顺手对一遍就够了。
	 */
	public static void retain(Collection<RadioStation> stations) {
		Set<String> alive = new HashSet<>();
		for (RadioStation station : stations) {
			if (station != null && isRemote(station.icon())) {
				alive.add(cacheBase(station.id(), station.icon().trim()));
			}
		}

		// 缩略图与来源绑定（键里含地址 / 修改时间 / 档位），地址一换自然查不到；
		// 这里整表清掉，避免「频道删了但字节还挂在堆上」。
		synchronized (RENDERED) {
			RENDERED.clear();
		}
		REMOTE.keySet().retainAll(alive);
		FAILED.keySet().retainAll(alive);
		// <b>不清 LOCKS</b>：锁对象是「同一份缓存的互斥量」，正在下载的线程手里
		// 拿的就是 map 里那个对象；把它删掉后新的请求会构造第二个锁，两个线程
		// 同时写同一个 .tmp。几百个空对象远小于一次写坏的代价。

		Path dir = remoteDir();
		if (dir == null) {
			return;
		}
		int removed = 0;
		try (java.nio.file.DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
			for (Path path : stream) {
				String name = path.getFileName().toString();
				String base = name.endsWith(".meta")
						? name.substring(0, name.length() - 5)
						: name.endsWith(".img") ? name.substring(0, name.length() - 4) : null;
				if (base == null) {
					// 上次写到一半的 .tmp：只有放了足够久（不可能再有写入方）才清。
					// 写入方拿着同一把锁正在写时删它，Windows 上会抛异常，
					// 更糟的是会截断正在写的内容——按修改时间让路就没这些事。
					if (name.endsWith(".tmp")) {
						try {
							long age = System.currentTimeMillis()
									- Files.getLastModifiedTime(path).toMillis();
							if (age > 60_000L) {
								Files.deleteIfExists(path);
							}
						} catch (IOException ignored) {
							// 读不到时间/删不掉：留给下一轮
						}
					}
					continue;
				}
				if (alive.contains(base)) {
					continue;
				}
				Files.deleteIfExists(path);
				removed++;
			}
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("清理图标缓存失败：{}", e.toString());
		}
		if (removed > 0) {
			SmileSRadio.LOGGER.info("已清理 {} 个失效的图标缓存文件", removed);
		}
	}

	// ------------------------------------------------------------------
	// 来源
	// ------------------------------------------------------------------

	private static Source source(RadioStation station) {
		String icon = station.icon();
		if (icon == null || icon.isBlank()) {
			return null;
		}
		if (isRemote(icon)) {
			String url = icon.trim();
			Remote remote = remoteEntry(station.id(), url);
			return remote == null ? null : new Source(remoteKey(url, remote.hash()), remote.bytes());
		}
		Path path = resolveLocal(icon);
		if (path == null || !Files.isRegularFile(path)) {
			return null;
		}
		try {
			return new Source(fileKey(path), Files.readAllBytes(path));
		} catch (IOException e) {
			SmileSRadio.LOGGER.warn("读取图标失败 {}", path, e);
			return null;
		}
	}

	/**
	 * 配置加载/重载后核对一遍远程图标：<b>地址没变、内容却换了</b>的情况。
	 *
	 * <p>以前只有 6 小时的 TTL 会触发刷新，而客户端在「已显示档位够大」之后
	 * 根本不再请求——结果是服主换了图，玩家得重启客户端才看得到。
	 * 现在每次加载/重载都主动拉一次原图比对内容版本，变了就换缓存、
	 * 客户端下次问 {@code hashonly} 立刻就能发现。
	 *
	 * <p>在后台线程做：一次重载可能有十几张图，网络最长 8 秒一张，
	 * 绝不能压在服务端主线程上。
	 */
	public static void verifyRemote(Collection<RadioStation> stations) {
		for (RadioStation station : stations) {
			if (station == null || !isRemote(station.icon())) {
				continue;
			}
			String id = station.id();
			String url = station.icon().trim();
			VERIFY_EXECUTOR.execute(() -> revalidate(id, url));
		}
	}

	private static void revalidate(String stationId, String url) {
		String base = cacheBase(stationId, url);
		Object lock = LOCKS.computeIfAbsent(base, key -> new Object());
		synchronized (lock) {
			byte[] fresh = download(url);
			if (fresh == null) {
				// 拿不到就沿用手上那份：重载不该让已经显示出来的图标消失
				FAILED.put(base, System.currentTimeMillis());
				return;
			}
			String hash = hash5(fresh);
			Remote old = REMOTE.get(base);
			if (old == null) {
				// 冷启动：内存里还没有，先看磁盘上那份是什么版本
				Path dir = remoteDir();
				Remote disk = dir == null ? null
						: readDisk(dir.resolve(base + ".img"), dir.resolve(base + ".meta"), url);
				if (disk != null) {
					REMOTE.putIfAbsent(base, disk);
					old = REMOTE.get(base);
				}
			}
			FAILED.remove(base);
			Path dir = remoteDir();
			Path bin = dir == null ? null : dir.resolve(base + ".img");
			Path meta = dir == null ? null : dir.resolve(base + ".meta");
			if (old != null && hash.equals(old.hash())) {
				// 内容没变：只把抓取时间往前推，省得下次访问又整张下一遍
				REMOTE.put(base, new Remote(old.bytes(), System.currentTimeMillis(), old.hash()));
				writeDisk(bin, meta, url, old.bytes(), old.hash());
				return;
			}
			REMOTE.put(base, new Remote(fresh, System.currentTimeMillis(), hash));
			writeDisk(bin, meta, url, fresh, hash);
			synchronized (RENDERED) {
				RENDERED.clear();
			}
			SmileSRadio.LOGGER.info("网络图标内容已更新：{}（版本 {}）", stationId, hash);
		}
	}

	/** 缓存名是「频道 id + 地址哈希」：换地址就是另一份文件，旧文件会被回收。 */
	private static String cacheBase(String stationId, String url) {
		return sanitize(stationId) + "." + digest(url).substring(0, 12);
	}

	private static String sanitize(String value) {
		if (value == null || value.isBlank()) {
			return "_";
		}
		return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "_");
	}

	/**
	 * 取网络图标的当前内容：内存 → 磁盘 → 重新下载。
	 *
	 * <p>下载失败时如果有旧缓存就<b>继续用旧的</b>——站点临时抽风不该让
	 * 已经显示出来的图标突然消失。
	 */
	private static Remote remoteEntry(String stationId, String url) {
		long now = System.currentTimeMillis();
		String base = cacheBase(stationId, url);
		Remote cached = REMOTE.get(base);
		if (cached != null && now - cached.fetchedAt() < REMOTE_TTL_MS) {
			return cached;
		}

		Path dir = remoteDir();
		Path bin = dir == null ? null : dir.resolve(base + ".img");
		Path meta = dir == null ? null : dir.resolve(base + ".meta");
		Remote disk = readDisk(bin, meta, url);
		if (disk != null) {
			REMOTE.putIfAbsent(base, disk);
			cached = REMOTE.get(base);
			if (now - cached.fetchedAt() < REMOTE_TTL_MS) {
				return cached;
			}
		}

		Long failedAt = FAILED.get(base);
		if (failedAt != null && now - failedAt < REMOTE_RETRY_MS) {
			return cached != null ? cached : disk;
		}

		Object lock = LOCKS.computeIfAbsent(base, key -> new Object());
		synchronized (lock) {
			Remote again = REMOTE.get(base);
			if (again != null && System.currentTimeMillis() - again.fetchedAt() < REMOTE_TTL_MS) {
				return again;
			}
			byte[] fresh = download(url);
			if (fresh == null) {
				FAILED.put(base, System.currentTimeMillis());
				return again != null ? again : disk;
			}
			FAILED.remove(base);
			String hash = hash5(fresh);
			Remote created = new Remote(fresh, System.currentTimeMillis(), hash);
			REMOTE.put(base, created);
			writeDisk(bin, meta, url, fresh, hash);
			return created;
		}
	}

	private static byte[] download(String url) {
		HttpURLConnection connection = null;
		try {
			connection = (HttpURLConnection) new URL(url).openConnection();
			connection.setRequestMethod("GET");
			connection.setConnectTimeout(HTTP_TIMEOUT_MS);
			connection.setReadTimeout(HTTP_TIMEOUT_MS);
			connection.setInstanceFollowRedirects(true);
			connection.setUseCaches(false);
			connection.setRequestProperty("User-Agent", "RadioSmile/1.0 (Minecraft mod)");
			connection.setRequestProperty("Accept", "image/*");
			int code = connection.getResponseCode();
			if (code != 200) {
				SmileSRadio.LOGGER.warn("图标地址返回 {}，跳过：{}", code, url);
				return null;
			}
			long declared = connection.getContentLengthLong();
			if (declared > MAX_REMOTE_BYTES) {
				SmileSRadio.LOGGER.warn("图标过大（{} 字节），跳过：{}", declared, url);
				return null;
			}
			try (InputStream in = connection.getInputStream()) {
				byte[] data = in.readNBytes((int) MAX_REMOTE_BYTES + 1);
				if (data.length > MAX_REMOTE_BYTES) {
					SmileSRadio.LOGGER.warn("图标超过 {} 字节上限，跳过：{}", MAX_REMOTE_BYTES, url);
					return null;
				}
				if (data.length == 0) {
					return null;
				}
				SmileSRadio.LOGGER.info("网络图标已缓存：{} KB（{}）", data.length / 1024, url);
				return data;
			}
		} catch (Throwable t) {
			// 站点不可达、证书问题、DNS 失败都走这里：一条 WARN 就够，
			// 负缓存会挡住随后的重复尝试。
			SmileSRadio.LOGGER.warn("网络图标下载失败：{}（{}）", url, t.toString());
			return null;
		} finally {
			if (connection != null) {
				connection.disconnect();
			}
		}
	}

	/** 网络图标落盘目录：{@code icons/.remote/}。拿不到目录就只做内存缓存。 */
	private static Path remoteDir() {
		Path icons = RadioStationRegistry.iconDir();
		if (icons == null) {
			return null;
		}
		Path dir = icons.resolve(".remote");
		try {
			Files.createDirectories(dir);
			return dir;
		} catch (IOException e) {
			return null;
		}
	}

	private static Remote readDisk(Path bin, Path meta, String url) {
		if (bin == null || meta == null || !Files.isRegularFile(bin) || !Files.isRegularFile(meta)) {
			return null;
		}
		try {
			String[] lines = Files.readString(meta, StandardCharsets.UTF_8).split("\n");
			if (lines.length < 2 || !lines[0].trim().equals(url)) {
				return null;
			}
			long fetchedAt = Long.parseLong(lines[1].trim());
			byte[] bytes = Files.readAllBytes(bin);
			// 旧版本的 .meta 只有两行：内容版本按字节现算，算完顺手补齐
			String hash = lines.length >= 3 && !lines[2].isBlank() ? lines[2].trim() : hash5(bytes);
			return new Remote(bytes, fetchedAt, hash);
		} catch (Throwable t) {
			// 半截文件 / 时间戳坏了都当成没有缓存，下次会重新下载
			return null;
		}
	}

	private static void writeDisk(Path bin, Path meta, String url, byte[] bytes, String hash) {
		if (bin == null || meta == null) {
			return;
		}
		try {
			Path tempBin = bin.resolveSibling(bin.getFileName() + ".tmp");
			Path tempMeta = meta.resolveSibling(meta.getFileName() + ".tmp");
			try (OutputStream out = Files.newOutputStream(tempBin)) {
				out.write(bytes);
			}
			Files.writeString(tempMeta, url + "\n" + System.currentTimeMillis() + "\n"
					+ (hash == null ? "" : hash) + "\n", StandardCharsets.UTF_8);
			// 先 bin 后 meta：meta 出现才代表这份 bin 是完整的
			Files.move(tempBin, bin, StandardCopyOption.REPLACE_EXISTING);
			Files.move(tempMeta, meta, StandardCopyOption.REPLACE_EXISTING);
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("网络图标写入磁盘缓存失败：{}", e.toString());
		}
	}

	// ------------------------------------------------------------------
	// 缩放与编码
	// ------------------------------------------------------------------

	private static byte[] render(byte[] original, int px) {
		try {
			BufferedImage src = ImageIO.read(new ByteArrayInputStream(original));
			if (src == null) {
				// 解不了的格式：原样发。客户端 ImageIO 也用同一套内置解码器，
				// 通常同样解不了，但至少不会比返回空更糟。
				return original;
			}
			// 非正方形：取<b>正中央的方形</b>（低18）。缩放是「拉伸变形」，
			// 裁剪才是「看全主体」——显示框是 16×16 方形，两侧多出来的部分本来也画不下。
			// 裁完再缩（而不是缩完再裁）：同样的目标像素，裁前缩放等于把
			// 侧边像素也算进采样里，主体细节反而更糊。
			BufferedImage square = centerSquare(src);
			int side = square.getWidth();
			if (side <= px) {
				// 已经够小：不放大（服务端承诺「不会放大」）。
				// 本来就是方形且是 PNG 才能直接复用原字节；裁过的必须重编码。
				return (square == src && isPng(original)) ? original : encodePng(square);
			}
			return encodePng(downscale(square, px));
		} catch (Throwable t) {
			SmileSRadio.LOGGER.debug("图标缩放失败（将发送原图）", t);
			return original;
		}
	}

	/**
	 * 中心方形裁剪（低18）。
	 *
	 * <p>取 {@code min(w, h)} 为边长、以图像中心为基准裁剪；本来就是方形时原样返回。
	 * 偶数边长与奇数边长都从「左边/上边丢一半多余」开始算，保证主体居中。
	 */
	private static BufferedImage centerSquare(BufferedImage src) {
		int w = src.getWidth();
		int h = src.getHeight();
		if (w == h) {
			return src;
		}
		int side = Math.min(w, h);
		int x = (w - side) / 2;
		int y = (h - side) / 2;
		return src.getSubimage(x, y, side, side);
	}

	/**
	 * 逐级减半再精确缩放。
	 *
	 * <p>一次性把 1024 缩到 64 时，双线性只采样源图的 1/16 像素，
	 * 细线和小字会整片糊掉甚至出现摩尔纹；先按 1/2 逐级降，每一步都做插值，
	 * 等效于一次质量好得多的重采样。
	 */
	private static BufferedImage downscale(BufferedImage src, int target) {
		int w = src.getWidth();
		int h = src.getHeight();
		if (target <= 0) {
			return src;
		}
		double scale = (double) target / Math.max(w, h);
		int nw = Math.max(1, (int) Math.round(w * scale));
		int nh = Math.max(1, (int) Math.round(h * scale));
		BufferedImage current = src;
		while (current.getWidth() > nw * 2 || current.getHeight() > nh * 2) {
			int halfW = Math.max(nw, current.getWidth() / 2);
			int halfH = Math.max(nh, current.getHeight() / 2);
			if (halfW == current.getWidth() && halfH == current.getHeight()) {
				break;
			}
			current = smoothScale(current, halfW, halfH);
		}
		return smoothScale(current, nw, nh);
	}

	private static BufferedImage smoothScale(BufferedImage src, int width, int height) {
		BufferedImage dst = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
		Graphics2D g = dst.createGraphics();
		try {
			g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,
					RenderingHints.VALUE_INTERPOLATION_BILINEAR);
			g.setRenderingHint(RenderingHints.KEY_RENDERING,
					RenderingHints.VALUE_RENDER_QUALITY);
			g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,
					RenderingHints.VALUE_ANTIALIAS_ON);
			g.drawImage(src, 0, 0, width, height, null);
		} finally {
			g.dispose();
		}
		return dst;
	}

	private static byte[] encodePng(BufferedImage image) throws IOException {
		BufferedImage argb = image;
		if (image.getType() != BufferedImage.TYPE_INT_ARGB) {
			argb = new BufferedImage(image.getWidth(), image.getHeight(),
					BufferedImage.TYPE_INT_ARGB);
			Graphics2D g = argb.createGraphics();
			try {
				// Src 而不是默认的 SrcOver：JPEG 没有 alpha，但带透明通道的
				// 源图（网上常见）若走 SrcOver 会与画布的黑底混一次。
				g.setComposite(java.awt.AlphaComposite.Src);
				g.drawImage(image, 0, 0, null);
			} finally {
				g.dispose();
			}
		}
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(argb, "png", out);
		return out.toByteArray();
	}

	private static boolean isPng(byte[] data) {
		return data.length > 8
				&& (data[0] & 0xFF) == 0x89 && data[1] == 'P' && data[2] == 'N' && data[3] == 'G';
	}

	// （低17）ensureHeadless 已删：运行时设 java.awt.headless 改变不了已初始化的
	// GraphicsEnvironment，历来就是死代码。无头环境由 JVM 启动参数保证，
	// 而服务端本来就没有开 AWT 窗口。

	/**
	 * 原图字节的内容版本：SHA-1 的前 {@value #HASH_CHARS} 位。
	 *
	 * <p>取字节而不是「路径 + 时间」：远程图换了内容 URL 往往不变，
	 * 客户端要的正是「内容变没变」这一个判断。
	 */
	private static String hash5(byte[] bytes) {
		if (bytes == null || bytes.length == 0) {
			return "";
		}
		try {
			String hex = hex(MessageDigest.getInstance("SHA-1").digest(bytes));
			return hex.length() >= HASH_CHARS ? hex.substring(0, HASH_CHARS) : hex;
		} catch (Exception e) {
			String fallback = Integer.toHexString(java.util.Arrays.hashCode(bytes));
			while (fallback.length() < HASH_CHARS) {
				fallback = "0" + fallback;
			}
			return fallback.substring(0, HASH_CHARS);
		}
	}

	private static String hex(byte[] hash) {
		StringBuilder sb = new StringBuilder(hash.length * 2);
		for (byte b : hash) {
			sb.append(Character.forDigit((b >> 4) & 0xF, 16));
			sb.append(Character.forDigit(b & 0xF, 16));
		}
		return sb.toString();
	}

	private static String digest(String value) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-1");
			return hex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
		} catch (Exception e) {
			return Integer.toHexString(value.hashCode());
		}
	}
}
