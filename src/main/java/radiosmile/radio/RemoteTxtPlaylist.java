package radiosmile.radio;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;

import radiosmile.SmileSRadio;

/**
 * <b>网络 txt 播放列表</b>：把 {@code file} 写成 http(s) 的 .txt 地址时，
 * 下载成本地 txt，再交给 {@link TxtPlaylist} 按<b>完全相同的格式</b>解析。
 *
 * <h2>为什么下载成本地文件，而不是直接解析远端文本</h2>
 * 整个播放架构建立在「本地可定位音频」之上（见 {@link RemoteAudioCache} 类注释）。
 * txt 里的每一行还可以是网络地址，那些条目本就要逐条缓存。
 * 把 txt 本身也落地后，<b>解析、哈希、时间轴、预热全部复用本地那条成熟路径</b>，
 * 不需要给每个模块加「这个 txt 其实来自网络」的分支。
 *
 * <h2>缓存命名：与网络音频完全统一</h2>
 * 缓存目录里的数据文件一律叫 {@code <id>.tmp}，校验一律叫 {@code <id>.proof}：
 * <pre>
 *   cache/remote/
 *   ├── &lt;id&gt;.tmp     数据：音频字节 或 txt 文本（统一后缀）
 *   ├── &lt;id&gt;.proof   校验包 + 类型标记（有它 = 完整下完）
 *   └── &lt;id&gt;.json    元信息（音频缓存用）
 * </pre>
 * 这份 {@code .tmp} 到底是音频还是播放列表，<b>靠 {@code .proof} 区分</b>：
 * txt 的 proof 首行是 magic {@value #PROOF_MAGIC}，音频 proof 是二进制
 * （8 字节长度 + 头部字节），不可能撞。{@link AudioFormatDetector#extensionOf}
 * 据此把 txt 缓存识别成 {@code "txt"}，于是 {@link TxtPlaylist#isTxtPlaylist(Path)}
 * 与整条播放链路都无需改动。
 *
 * <p>命名统一还有个实在好处：{@link RemoteAudioCache#sweepIncomplete} 的清扫规则
 * 对 txt 缓存同样成立，不会出现「另起一套 .txt/.meta 被误当半截垃圾删除」的问题。
 *
 * <h2>变更检测</h2>
 * 每次 reload 都会重新走一遍这里。用 HTTP <b>ETag / Last-Modified</b> 做条件请求：
 * 没变就返回 304 直接复用本地文件（零下载）；变了或服务器不支持条件请求时
 * 才拉取全文并<b>原子替换</b>。校验头连同 magic 一起写进 {@code .proof}。
 * 这样服主在线改远端列表后，一次 reload 即可生效。
 */
public final class RemoteTxtPlaylist {
	private static final int CONNECT_TIMEOUT_MS = 15_000;
	private static final int READ_TIMEOUT_MS = 30_000;
	/** 防止误把整个网站当列表拉下来：txt 上限 4 MB，足够几万行 URL。 */
	private static final long MAX_BYTES = 4L * 1024 * 1024;
	/** proof 首行的类型标记：表明配套 .tmp 是 txt 播放列表而非音频。 */
	private static final String PROOF_MAGIC = "SRTXT1";

	private RemoteTxtPlaylist() {
	}

	/**
	 * 该 URL 是否是 txt 播放列表（<b>纯字符串判断，不发请求</b>）。
	 *
	 * <p>按 URL <b>路径</b>（去掉 {@code ?} 与 {@code #}）的扩展名判断，与
	 * {@link TxtPlaylist#isTxtPlaylist(Path)} 接受的扩展名保持一致。
	 * 网络电台的直播地址即便以 {@code .m3u8} 结尾也属于 HLS 清单，
	 * 这里把它排除——HLS 没有我们要的「每行一个音频文件」语义。
	 */
	public static boolean isTxtUrl(String url) {
		if (!RemoteMedia.isHttp(url)) {
			return false;
		}
		String path = url;
		int q = path.indexOf('?');
		if (q >= 0) {
			path = path.substring(0, q);
		}
		int h = path.indexOf('#');
		if (h >= 0) {
			path = path.substring(0, h);
		}
		int dot = path.lastIndexOf('.');
		if (dot < 0 || dot == path.length() - 1) {
			return false;
		}
		String ext = path.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
		return ext.equals("txt") || ext.equals("list");
	}

	/**
	 * 下载（或复用）该 URL 对应的本地 txt。
	 *
	 * <p><b>阻塞</b>，只允许在后台线程调用。返回的是 {@code <id>.tmp}，
	 * 可由 {@link #isTxtCache(Path)} 识别为播放列表。
	 *
	 * @return 本地 txt 路径；失败返回 {@code null}
	 */
	public static Path resolve(String url) {
		Path dir = RemoteAudioCache.remoteDir();
		if (dir == null || url == null || url.isBlank()) {
			return null;
		}
		String id = RemoteAudioCache.cacheIdFor(url);
		Path local = dir.resolve(id + ".tmp");
		Path proof = dir.resolve(id + ".proof");

		try {
			HttpURLConnection conn = open(url);
			// 带上本地已有的校验头：远端没变时服务器回 304，零下载
			List<String> validators = readValidators(proof);
			if (!validators.isEmpty()) {
				if (!validators.get(0).isBlank()) {
					conn.setRequestProperty("If-None-Match", validators.get(0));
				}
				if (validators.size() > 1 && !validators.get(1).isBlank()) {
					conn.setRequestProperty("If-Modified-Since", validators.get(1));
				}
			}
			int code = conn.getResponseCode();
			if (code == HttpURLConnection.HTTP_NOT_MODIFIED && Files.isRegularFile(local)) {
				conn.disconnect();
				SmileSRadio.LOGGER.debug("网络播放列表未变化，复用本地缓存：{}", url);
				return local;
			}
			if (code != HttpURLConnection.HTTP_OK) {
				conn.disconnect();
				SmileSRadio.LOGGER.warn("下载网络播放列表失败：{}（HTTP {}）", url, code);
				return null;
			}
			String etag = conn.getHeaderField("ETag");
			String lastModified = conn.getHeaderField("Last-Modified");
			byte[] body;
			try (InputStream in = conn.getInputStream()) {
				body = readLimited(in);
			} finally {
				conn.disconnect();
			}
			if (body == null) {
				SmileSRadio.LOGGER.warn("网络播放列表过大或读取失败：{}", url);
				return null;
			}
			// 原子替换：解析线程可能正在读这份缓存。临时名不能占用正式的 .tmp，
			// 否则清扫线程会把正在写的 .tmp 当成正式缓存。
			Path tmp = dir.resolve(id + ".tmp.part");
			Files.write(tmp, body);
			try {
				Files.move(tmp, local, StandardCopyOption.REPLACE_EXISTING,
						StandardCopyOption.ATOMIC_MOVE);
			} catch (java.nio.file.AtomicMoveNotSupportedException e) {
				Files.move(tmp, local, StandardCopyOption.REPLACE_EXISTING);
			}
			writeProof(proof, etag, lastModified);
			SmileSRadio.LOGGER.info("网络播放列表已缓存：{}（{} 字节）", url, body.length);
			return local;
		} catch (IOException | IllegalArgumentException e) {
			SmileSRadio.LOGGER.warn("下载网络播放列表失败：{}", url, e);
			return null;
		}
	}

	/**
	 * 该数据文件是否是网络 txt 播放列表缓存。供 {@link AudioFormatDetector}
	 * 在判定 {@code .tmp} 类型时调用——音频与 txt 共用 .tmp 后缀，靠 proof 区分。
	 */
	public static boolean isTxtCache(Path data) {
		if (data == null || data.getFileName() == null) {
			return false;
		}
		String name = data.getFileName().toString();
		int dot = name.lastIndexOf('.');
		String stem = dot > 0 ? name.substring(0, dot) : name;
		return isTxtProof(data.resolveSibling(stem + ".proof"));
	}

	/** proof 是否带 txt 类型标记（音频 proof 是二进制，不会命中）。 */
	private static boolean isTxtProof(Path proof) {
		if (proof == null || !Files.isRegularFile(proof)) {
			return false;
		}
		try (InputStream in = Files.newInputStream(proof)) {
			byte[] head = in.readNBytes(PROOF_MAGIC.length());
			return new String(head, StandardCharsets.US_ASCII).equals(PROOF_MAGIC);
		} catch (IOException e) {
			return false;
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

	/** 读取正文，超过 {@link #MAX_BYTES} 立即放弃，避免把异常大响应写进缓存。 */
	private static byte[] readLimited(InputStream in) throws IOException {
		java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
		byte[] buf = new byte[8192];
		int total = 0;
		int n;
		while ((n = in.read(buf)) != -1) {
			total += n;
			if (total > MAX_BYTES) {
				return null;
			}
			out.write(buf, 0, n);
		}
		return out.toByteArray();
	}

	/** 校验头存三行：magic、ETag、Last-Modified；后两行可为空。 */
	private static List<String> readValidators(Path proof) {
		if (!isTxtProof(proof)) {
			return List.of();
		}
		try {
			List<String> lines = Files.readAllLines(proof, StandardCharsets.UTF_8);
			if (lines.size() >= 3) {
				return List.of(lines.get(1), lines.get(2));
			}
		} catch (IOException e) {
			// 校验头读不出来只是下次多下载一次，不影响播放
			SmileSRadio.LOGGER.debug("读取播放列表校验头失败 {}", proof, e);
		}
		return List.of();
	}

	private static void writeProof(Path proof, String etag, String lastModified) {
		try {
			Files.write(proof, List.of(PROOF_MAGIC,
					etag == null ? "" : etag,
					lastModified == null ? "" : lastModified), StandardCharsets.UTF_8);
		} catch (IOException e) {
			// 校验头丢了只是下次多下载一次，不影响播放
			SmileSRadio.LOGGER.debug("写入播放列表校验头失败 {}", proof, e);
		}
	}
}
