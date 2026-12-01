package radiosmile.radio;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * <b>远程音频地址的性质判定</b>：它到底是一个「能下完的文件」，还是一条「永远读不完的直播流」。
 *
 * <h2>为什么需要判定，而不是看扩展名</h2>
 * 音乐平台的签名直链长这样（Qobuz 的 MP3 直链就是典型）：
 * <pre>
 *   https://streaming-qobuz-std.akamaized.net/file?uid=…&amp;eid=…&amp;fmt=5&amp;profile=raw&amp;…&amp;hmac=…
 * </pre>
 * 路径是 {@code /file}，<b>没有任何扩展名</b>，但它是一段有限长度的 MP3（实测
 * {@code Content-Type: audio/mpeg}、{@code Content-Length: 8834611}、
 * {@code Accept-Ranges: bytes}）。反过来，网络电台的直播地址常常长得很像文件
 * （{@code …/live/15318146/64k.mp3}），却永远没有结尾。
 *
 * <p>只看 URL 无法区分这两者，只能问服务器。这里用一次极轻量的请求（{@code Range: bytes=0-2047}）
 * 取响应头 + 头 2&nbsp;KB 字节，按下面的证据链下结论。
 *
 * <h2>判据（按优先级）</h2>
 * <ol>
 *   <li>{@code icy-metaint} 存在 —— 网络电台的 ICY 元数据分片，<b>必定是直播流</b>；</li>
 *   <li>内容类型是 HLS/M3U 清单，或头字节以 {@code #EXTM3U} 开头 —— 分片清单，
 *       不是单个音频（模组没有 HLS 解码路径）；</li>
 *   <li>服务器回了 {@code 206} 且 {@code Content-Range} 里带总长（{@code bytes 0-2047/8834611}）
 *       —— 有总长 = 文件，且支持随机定位（可断点续传、缓存）；</li>
 *   <li>{@code Content-Length > 0} —— 有总长 = 文件；</li>
 *   <li>以上都不成立（典型是 {@code Transfer-Encoding: chunked} 且没有长度）——
 *       按直播流处理：<b>读不完的东西不能进缓存</b>，那会一直写盘直到把盘写满。</li>
 * </ol>
 *
 * <p><b>拿不到结论时返回 {@code null}</b>（4xx/5xx、超时、DNS 失败）：
 * 那是「这次没问到」，不是「它是文件」或「它是流」。调用方据此保持原有行为，
 * 不要把一次网络抖动当成结论写进配置文件。
 *
 * <p>本类会发网络请求，<b>只应在后台线程调用</b>。播放/配置解析等主线程路径请只用
 * {@link #isHttp(String)} 这类纯字符串判断。
 */
public final class RemoteMedia {
	/** 探测请求只取响应头 + 这么点头部字节，够认 MP3/FLAC 魔数与 HLS 清单。 */
	private static final int PROBE_BYTES = 2048;
	private static final int CONNECT_TIMEOUT_MS = 10_000;
	private static final int READ_TIMEOUT_MS = 10_000;

	/** 地址的性质。 */
	public enum Kind {
		/** 有限长度的文件：可以下载、缓存、转码、参与时间轴。 */
		FILE,
		/** 连续直播流：只能原样转发（{@link StreamAudioSource}），不能进缓存。 */
		LIVE
	}

	/**
	 * 探测结论。
	 *
	 * @param kind        文件还是直播流
	 * @param length      总字节数；未知（直播流）为 {@code -1}
	 * @param contentType 响应里的 {@code Content-Type}，没有则为空串
	 * @param ranges      服务器是否声明支持 {@code Range}
	 * @param reason      下结论的依据，写进日志给服主看（例如 {@code Content-Length}）
	 */
	public record Info(Kind kind, long length, String contentType, boolean ranges, String reason) {
		public boolean isFile() {
			return this.kind == Kind.FILE;
		}

		@Override
		public String toString() {
			return this.kind + "(" + this.reason
					+ (this.length > 0 ? ", " + this.length + "B" : "")
					+ (this.contentType.isEmpty() ? "" : ", " + this.contentType) + ")";
		}
	}

	private RemoteMedia() {
	}

	/** 是不是 http(s) 地址（纯字符串判断，不发请求）。 */
	public static boolean isHttp(String url) {
		return url != null
				&& (url.startsWith("http://") || url.startsWith("https://"));
	}

	/**
	 * 探测该地址是文件还是直播流。
	 *
	 * <p><b>会阻塞</b>（连接超时 10s、读超时 10s），只允许在后台线程调用。
	 *
	 * @return 结论；无法判定（非 http、4xx/5xx、超时）返回 {@code null}
	 */
	public static Info probe(String url) {
		if (!isHttp(url)) {
			return null;
		}
		HttpURLConnection conn = null;
		try {
			conn = (HttpURLConnection) URI.create(url).toURL().openConnection();
			conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
			conn.setReadTimeout(READ_TIMEOUT_MS);
			conn.setInstanceFollowRedirects(true);
			conn.setRequestProperty("User-Agent", "SmileRadio/1.0");
			// 只要头 2KB：文件服务器会回 206 + Content-Range（顺便暴露总长），
			// 直播服务器通常忽略 Range 直接回 200 长连接。
			conn.setRequestProperty("Range", "bytes=0-" + (PROBE_BYTES - 1));

			int code = conn.getResponseCode();
			if (code != HttpURLConnection.HTTP_OK && code != 206) {
				// 4xx/5xx 不构成「性质」结论：交给调用方原有的错误处理。
				return null;
			}
			String contentType = normalize(conn.getContentType());
			boolean ranges = "bytes".equalsIgnoreCase(normalize(conn.getHeaderField("Accept-Ranges")));

			// 1) ICY：网络电台特有的元数据分片声明，见到它就不用再看别的了。
			int icy = parseInt(conn.getHeaderField("icy-metaint"));
			if (icy > 0) {
				return new Info(Kind.LIVE, -1L, contentType, false, "icy-metaint=" + icy);
			}
			// 2) HLS/M3U 清单：分片播放列表，不是单个可缓存音频。
			if (isPlaylistType(contentType)) {
				return new Info(Kind.LIVE, -1L, contentType, false, "清单类型 " + contentType);
			}

			long total = code == 206 ? totalFromContentRange(conn.getHeaderField("Content-Range"))
					: conn.getContentLengthLong();
			byte[] head = readHead(conn, PROBE_BYTES);

			// 3) 有些服务器用 200 回 HLS 清单（不带长度），只能看内容。
			if (looksLikePlaylist(head)) {
				return new Info(Kind.LIVE, -1L, contentType, ranges, "内容以 #EXTM3U 开头");
			}
			// 4) 有总长 = 文件（206 的 Content-Range 与 200 的 Content-Length 都算）。
			if (total > 0) {
				return new Info(Kind.FILE, total, contentType, ranges,
						code == 206 ? "Content-Range 总长" : "Content-Length");
			}
			// 5) 没有总长：chunked 无限传输，按直播流处理。
			return new Info(Kind.LIVE, -1L, contentType, ranges,
					"无文件长度（chunked）");
		} catch (IOException | IllegalArgumentException e) {
			// 连不上 / URL 非法：不构成结论，交给调用方按原逻辑处理。
			return null;
		} finally {
			if (conn != null) {
				try {
					conn.disconnect();
				} catch (RuntimeException ignored) {
					// 断开失败无所谓，这条连接只用一次
				}
			}
		}
	}

	/**
	 * 按头部字节 + {@code Content-Type} 猜一个音频扩展名。
	 *
	 * <h2>为什么必须在下载<b>之前</b>就知道</h2>
	 * 渐进式缓存会在下载到一半时就发布文件让播放层开播，而播放层只认 {@code .mp3}
	 * （见 {@code PlaylistTimeline}）。签名直链的路径往往没有扩展名
	 * （{@code /file?fmt=5}），若等到下载完再按魔数改名，
	 * 中途发布的那个 {@code .bin} 会被时间轴直接剔除——表现为「缓存了却播不出来」。
	 *
	 * @return {@code mp3}/{@code flac}/{@code m4a}/{@code ogg}/{@code wav}；认不出返回空串
	 */
	public static String extensionFor(byte[] head, String contentType) {
		String type = contentType == null ? "" : contentType.toLowerCase(java.util.Locale.ROOT);
		if (head != null && head.length >= 4) {
			if (head[0] == 'I' && head[1] == 'D' && head[2] == '3') {
				return "mp3";
			}
			if ((head[0] & 0xFF) == 0xFF && (head[1] & 0xE0) == 0xE0) {
				return "mp3";
			}
			if (head[0] == 'f' && head[1] == 'L' && head[2] == 'a' && head[3] == 'C') {
				return "flac";
			}
			if (head[0] == 'O' && head[1] == 'g' && head[2] == 'g' && head[3] == 'S') {
				return "ogg";
			}
			if (head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F') {
				return "wav";
			}
			if (head.length >= 8 && head[4] == 'f' && head[5] == 't'
					&& head[6] == 'y' && head[7] == 'p') {
				return "m4a";
			}
		}
		if (type.contains("mpeg") || type.contains("mp3")) {
			return "mp3";
		}
		if (type.contains("flac")) {
			return "flac";
		}
		if (type.contains("mp4") || type.contains("m4a")) {
			return "m4a";
		}
		if (type.contains("ogg") || type.contains("opus")) {
			return "ogg";
		}
		if (type.contains("wav")) {
			return "wav";
		}
		return "";
	}

	/**
	 * 用「头 2&nbsp;KB + 服务器声明的总长度」算出整首歌的时长。
	 *
	 * <h2>为什么需要它</h2>
	 * 渐进式缓存要在文件还没下完时就开播，而时间轴靠 {@code (now - epoch) % 总时长}
	 * 定位「此刻该播到第几毫秒」。若拿半个文件去逐帧扫时长，会算出一个偏短的值，
	 * 于是这首歌每播十几秒就被判「该下一首」——比不缓存还糟。
	 *
	 * <p>总长度是服务器在响应头里给的（{@code Content-Length} / {@code Content-Range}），
	 * 头 2&nbsp;KB 里又带着首帧的比特率：
	 * <ul>
	 *   <li>带 {@code Xing}/{@code Info} 头（VBR 常见）：直接取总帧数，精确；</li>
	 *   <li>不带（CBR）：{@code 总字节 × 8 / 比特率}。</li>
	 * </ul>
	 *
	 * @param head       文件头部字节
	 * @param totalBytes 服务器声明的总字节数
	 * @return 时长毫秒；算不出来（不是 MP3 / 头里没有帧）返回 -1
	 */
	public static long durationMillis(byte[] head, long totalBytes) {
		if (head == null || head.length < 4 || totalBytes <= 0) {
			return -1L;
		}
		int pos = 0;
		if (head.length > 10 && head[0] == 'I' && head[1] == 'D' && head[2] == '3') {
			int size = ((head[6] & 0x7F) << 21) | ((head[7] & 0x7F) << 14)
					| ((head[8] & 0x7F) << 7) | (head[9] & 0x7F);
			pos = 10 + size;
		}
		while (pos + 4 <= head.length) {
			if ((head[pos] & 0xFF) != 0xFF || (head[pos + 1] & 0xE0) != 0xE0) {
				pos++;
				continue;
			}
			int h1 = head[pos + 1] & 0xFF;
			int h2 = head[pos + 2] & 0xFF;
			int versionBits = (h1 >> 3) & 0x03;
			int layerBits = (h1 >> 1) & 0x03;
			int bitrateIndex = (h2 >> 4) & 0x0F;
			int sampleRateIndex = (h2 >> 2) & 0x03;
			if (layerBits != 1 || bitrateIndex == 0 || bitrateIndex == 15 || sampleRateIndex == 3) {
				pos++;
				continue;
			}
			boolean v1 = versionBits == 3;
			int bitrate = v1 ? MP3_BITRATE_V1_L3[bitrateIndex] : MP3_BITRATE_V2_L3[bitrateIndex];
			int sampleRate = v1 ? MP3_SAMPLE_RATE_V1[sampleRateIndex]
					: versionBits == 2 ? MP3_SAMPLE_RATE_V2[sampleRateIndex]
							: MP3_SAMPLE_RATE_V25[sampleRateIndex];
			if (bitrate <= 0 || sampleRate <= 0) {
				pos++;
				continue;
			}
			int samplesPerFrame = v1 ? 1152 : 576;
			int frameLength = (samplesPerFrame / 8) * bitrate * 1000 / sampleRate;
			if (frameLength <= 4) {
				pos++;
				continue;
			}
			// Xing/Info：帧头之后（侧信息区末尾）通常是 "Xing"/"Info" 标记，
			// 标记后第 8 字节起是总帧数。窗口取宽一点，避免不同编码器的边信息长度差异。
			int searchEnd = Math.min(head.length - 12, pos + frameLength + 64);
			for (int i = pos + 4; i < searchEnd; i++) {
				boolean xing = head[i] == 'X' && head[i + 1] == 'i' && head[i + 2] == 'n' && head[i + 3] == 'g';
				boolean info = head[i] == 'I' && head[i + 1] == 'n' && head[i + 2] == 'f' && head[i + 3] == 'o';
				if (!xing && !info) {
					continue;
				}
				int flags = ((head[i + 4] & 0xFF) << 24) | ((head[i + 5] & 0xFF) << 16)
						| ((head[i + 6] & 0xFF) << 8) | (head[i + 7] & 0xFF);
				if ((flags & 0x0001) == 0) {
					// 没有帧数字段：退回按总字节估算
					break;
				}
				long frames = ((long) (head[i + 8] & 0xFF) << 24) | ((head[i + 9] & 0xFF) << 16)
						| ((head[i + 10] & 0xFF) << 8) | (head[i + 11] & 0xFF);
				if (frames > 0) {
					return frames * samplesPerFrame * 1000L / sampleRate;
				}
				break;
			}
			// CBR：总字节 / 比特率
			return totalBytes * 8L * 1000L / (bitrate * 1000L);
		}
		return -1L;
	}

	private static final int[] MP3_BITRATE_V1_L3 = {
			0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
	};
	private static final int[] MP3_BITRATE_V2_L3 = {
			0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
	};
	private static final int[] MP3_SAMPLE_RATE_V1 = {44100, 48000, 32000, 0};
	private static final int[] MP3_SAMPLE_RATE_V2 = {22050, 24000, 16000, 0};
	private static final int[] MP3_SAMPLE_RATE_V25 = {11025, 12000, 8000, 0};

	/**
	 * 读响应头部的若干字节（用于识别 HLS 清单与音频魔数）。
	 *
	 * <p>读到多少算多少：直播流可能很慢，{@code readNBytes} 会在读满或 EOF 时返回，
	 * 读超时由 {@link HttpURLConnection} 兜底。
	 */
	private static byte[] readHead(InputStream in, int limit) throws IOException {
		try (in) {
			return in.readNBytes(limit);
		}
	}

	private static byte[] readHead(HttpURLConnection conn, int limit) throws IOException {
		InputStream in = conn.getInputStream();
		if (in == null) {
			return new byte[0];
		}
		return readHead(in, limit);
	}

	/** {@code Content-Range: bytes 0-2047/8834611} 里的总长；{@code *} 或缺失返回 -1。 */
	private static long totalFromContentRange(String header) {
		if (header == null) {
			return -1L;
		}
		int slash = header.lastIndexOf('/');
		if (slash < 0 || slash == header.length() - 1) {
			return -1L;
		}
		String tail = header.substring(slash + 1).trim();
		if ("*".equals(tail)) {
			return -1L;
		}
		try {
			return Long.parseLong(tail);
		} catch (NumberFormatException e) {
			return -1L;
		}
	}

	/** 内容类型是否是播放清单（HLS/DASH/M3U）。 */
	private static boolean isPlaylistType(String contentType) {
		if (contentType == null || contentType.isEmpty()) {
			return false;
		}
		String lower = contentType.toLowerCase(java.util.Locale.ROOT);
		return lower.contains("mpegurl") || lower.contains("m3u")
				|| lower.contains("dash+xml") || lower.contains("scpls");
	}

	/** 头部字节是不是 {@code #EXTM3U}（有些服务器把清单当文本直出）。 */
	private static boolean looksLikePlaylist(byte[] head) {
		if (head == null || head.length < 7) {
			return false;
		}
		String prefix = new String(head, 0, 7, StandardCharsets.US_ASCII);
		return "#EXTM3U".equalsIgnoreCase(prefix);
	}

	private static String normalize(String value) {
		return value == null ? "" : value.trim();
	}

	private static int parseInt(String value) {
		if (value == null || value.isBlank()) {
			return 0;
		}
		try {
			return Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			return 0;
		}
	}
}
