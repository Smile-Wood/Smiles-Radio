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

	/** 已缩放的图：{@code 源键|档位} -> PNG 字节。 */
	private static final Map<String, byte[]> RENDERED = new java.util.HashMap<>();
	/** 网络图标的当前内容：缓存名 -> 字节与抓取时间。 */
	private static final Map<String, Remote> REMOTE = new ConcurrentHashMap<>();
	/** 下载失败的时刻：缓存名 -> 时间戳（负缓存）。 */
	private static final Map<String, Long> FAILED = new ConcurrentHashMap<>();
	/** 同一份缓存的抓取锁（不同图标之间互不阻塞）。 */
	private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();

	private IconLibrary() {
	}

	/** 解析结果：一把能判断「是否换过图」的键 + 原始字节。 */
	private record Source(String key, byte[] bytes) {
	}

	private record Remote(byte[] bytes, long fetchedAt) {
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
	 * @param px 期望的长边像素；会吸附到 {@link #SIZES} 的一档
	 * @return PNG 字节；没有图标或读取失败返回空数组
	 */
	public static byte[] png(RadioStation station, int px) {
		if (station == null) {
			return EMPTY;
		}
		Source source = source(station);
		if (source == null) {
			return EMPTY;
		}
		int size = snap(px);
		String key = source.key() + "|" + size;
		synchronized (RENDERED) {
			byte[] hit = RENDERED.get(key);
			if (hit != null) {
				return hit;
			}
		}
		byte[] rendered = render(source.bytes(), size);
		if (rendered.length == 0) {
			return EMPTY;
		}
		synchronized (RENDERED) {
			// 图标数量与档位组合天然有限，超了整表清空即可：重建比维护 LRU 便宜。
			if (RENDERED.size() > 256) {
				RENDERED.clear();
			}
			RENDERED.put(key, rendered);
		}
		return rendered;
	}

	/**
	 * 该图标的缓存标识（ETag 用）。
	 *
	 * <p>本地文件带修改时间，换图后自动变；网络地址只算地址本身——
	 * 远程内容变了但地址没变时靠 {@link #REMOTE_TTL_MS} 过期刷新，
	 * 不适合当成强缓存校验，所以 HTTP 侧同时给了较短的 max-age。
	 */
	public static String etag(RadioStation station, int px) {
		if (station == null || station.icon() == null) {
			return "0";
		}
		String base = station.icon();
		if (!isRemote(base)) {
			Path path = resolveLocal(base);
			if (path != null) {
				try {
					base = base + "@" + Files.getLastModifiedTime(path).toMillis();
				} catch (IOException ignored) {
					// 拿不到时间就用路径本身
				}
			}
		}
		return digest(base + "|" + snap(px)).substring(0, 16);
	}

	/** 配置重载时清空：本地文件可能被替换，网络地址也可能被改掉。 */
	public static void clear() {
		synchronized (RENDERED) {
			RENDERED.clear();
		}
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
		LOCKS.keySet().retainAll(alive);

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
					// 上次写到一半的 .tmp：直接清掉
					if (name.endsWith(".tmp")) {
						Files.deleteIfExists(path);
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
			byte[] bytes = remoteBytes(station.id(), url);
			return bytes == null ? null : new Source("url:" + url, bytes);
		}
		Path path = resolveLocal(icon);
		if (path == null || !Files.isRegularFile(path)) {
			return null;
		}
		String key;
		try {
			key = "file:" + path.toAbsolutePath() + "|" + Files.getLastModifiedTime(path).toMillis();
		} catch (IOException e) {
			key = "file:" + path.toAbsolutePath();
		}
		try {
			return new Source(key, Files.readAllBytes(path));
		} catch (IOException e) {
			SmileSRadio.LOGGER.warn("读取图标失败 {}", path, e);
			return null;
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
	 * 取网络图标的字节：内存 → 磁盘 → 重新下载。
	 *
	 * <p>下载失败时如果有旧缓存就<b>继续用旧的</b>——站点临时抽风不该让
	 * 已经显示出来的图标突然消失。
	 */
	private static byte[] remoteBytes(String stationId, String url) {
		long now = System.currentTimeMillis();
		String base = cacheBase(stationId, url);
		Remote cached = REMOTE.get(base);
		if (cached != null && now - cached.fetchedAt() < REMOTE_TTL_MS) {
			return cached.bytes();
		}

		Path dir = remoteDir();
		Path bin = dir == null ? null : dir.resolve(base + ".img");
		Path meta = dir == null ? null : dir.resolve(base + ".meta");
		Remote disk = readDisk(bin, meta, url);
		if (disk != null) {
			REMOTE.putIfAbsent(base, disk);
			cached = REMOTE.get(base);
			if (now - cached.fetchedAt() < REMOTE_TTL_MS) {
				return cached.bytes();
			}
		}

		Long failedAt = FAILED.get(base);
		if (failedAt != null && now - failedAt < REMOTE_RETRY_MS) {
			return cached != null ? cached.bytes() : (disk != null ? disk.bytes() : null);
		}

		Object lock = LOCKS.computeIfAbsent(base, key -> new Object());
		synchronized (lock) {
			Remote again = REMOTE.get(base);
			if (again != null && System.currentTimeMillis() - again.fetchedAt() < REMOTE_TTL_MS) {
				return again.bytes();
			}
			byte[] fresh = download(url);
			if (fresh == null) {
				FAILED.put(base, System.currentTimeMillis());
				return again != null ? again.bytes() : (disk != null ? disk.bytes() : null);
			}
			FAILED.remove(base);
			Remote created = new Remote(fresh, System.currentTimeMillis());
			REMOTE.put(base, created);
			writeDisk(bin, meta, url, fresh);
			return fresh;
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
			return new Remote(Files.readAllBytes(bin), fetchedAt);
		} catch (Throwable t) {
			// 半截文件 / 时间戳坏了都当成没有缓存，下次会重新下载
			return null;
		}
	}

	private static void writeDisk(Path bin, Path meta, String url, byte[] bytes) {
		if (bin == null || meta == null) {
			return;
		}
		try {
			Path tempBin = bin.resolveSibling(bin.getFileName() + ".tmp");
			Path tempMeta = meta.resolveSibling(meta.getFileName() + ".tmp");
			try (OutputStream out = Files.newOutputStream(tempBin)) {
				out.write(bytes);
			}
			Files.writeString(tempMeta, url + "\n" + System.currentTimeMillis() + "\n",
					StandardCharsets.UTF_8);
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
		ensureHeadless();
		try {
			BufferedImage src = ImageIO.read(new ByteArrayInputStream(original));
			if (src == null) {
				// 解不了的格式：原样发。客户端 ImageIO 也用同一套内置解码器，
				// 通常同样解不了，但至少不会比返回空更糟。
				return original;
			}
			int w = src.getWidth();
			int h = src.getHeight();
			if (w <= px && h <= px) {
				// 已经够小：本身就是 PNG 就直接复用，否则重编码成 PNG 统一格式
				return isPng(original) ? original : encodePng(src);
			}
			return encodePng(downscale(src, px));
		} catch (Throwable t) {
			SmileSRadio.LOGGER.debug("图标缩放失败（将发送原图）", t);
			return original;
		}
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

	private static void ensureHeadless() {
		if (java.awt.GraphicsEnvironment.isHeadless()) {
			return;
		}
		try {
			System.setProperty("java.awt.headless", "true");
		} catch (Throwable ignored) {
			// 安全策略不允许改属性时忽略：上面的 try/catch 会兜住后果
		}
	}

	private static String digest(String value) {
		try {
			MessageDigest md = MessageDigest.getInstance("SHA-1");
			byte[] hash = md.digest(value.getBytes(StandardCharsets.UTF_8));
			StringBuilder sb = new StringBuilder(hash.length * 2);
			for (byte b : hash) {
				sb.append(Character.forDigit((b >> 4) & 0xF, 16));
				sb.append(Character.forDigit(b & 0xF, 16));
			}
			return sb.toString();
		} catch (Exception e) {
			return Integer.toHexString(value.hashCode());
		}
	}
}
