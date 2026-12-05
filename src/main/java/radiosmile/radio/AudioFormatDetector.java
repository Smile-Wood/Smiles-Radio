package radiosmile.radio;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * 音频格式判定唯一入口。
 *
 * <p>把原来分散在 {@link AudioFormat}、{@link AudioTranscoder}、
 * {@code ClientAudioPlayer}、{@code PlaylistTimeline}、{@code RemoteAudioCache}
 * 里的格式判定逻辑收口到这里，避免同一个格式在不同代码路上判定不一致。
 *
 * <h2>分层（三份白名单语义不同，刻意保持分层）</h2>
 * <ul>
 *   <li><b>网络流协议层</b>：{@link AudioFormat#ofFile(String)}——只认 .mp3，
 *       因为 MP3 才能流式传输；这层归 {@link AudioFormat}，不搬进来。</li>
 *   <li><b>本地转码层</b>：{@link #isTranscodableSource(Path)}——ffmpeg 白名单
 *       （{@link AudioTranscoder#SOURCE_EXTENSIONS}），输入格式随意，转出一定是 MP3。</li>
 *   <li><b>内容识别层</b>：{@link #sniffContainer(Path)} / {@link #fromContent(byte[])} /
 *       {@link #fromStreaming(byte[])}——读字节，不看名字。远程缓存的
 *       {@code &lt;id&gt;.tmp} 与无扩展名网络流只认内容。</li>
 * </ul>
 *
 * <p><b>OGG/FLAC/WAV/M4A 等非 MP3 格式在「能不能播」的口径上一律 UNKNOWN</b>：
 * 客户端只解 MP3，非 MP3 内容进入 JLayer 只会空转。「能不能转」另走
 * {@link #isTranscodableSource}，两者不混。
 */
public final class AudioFormatDetector {
	private AudioFormatDetector() {
	}

	/**
	 * 取小写扩展名（不含点）；没有扩展名返回空串。只看文件名，不读文件。
	 */
	public static String fromExtension(Path file) {
		if (file == null || file.getFileName() == null) {
			return "";
		}
		String name = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
		int dot = name.lastIndexOf('.');
		return dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1);
	}

	/**
	 * 「这个文件是什么扩展名」的完整判定。
	 *
	 * <p>普通文件直接返回扩展名；远程缓存的 {@code &lt;id&gt;.tmp} 与无扩展名文件
	 * 名字上看不出格式，改按<b>文件头魔数</b>识别（见 {@link #sniffContainer(Path)}）。
	 *
	 * <p>全工程扩展名解析只应有这一处实现，否则大小写/多点文件名
	 * （例如 {@code a.b.FLAC}）在不同地方会得出不同结论。
	 *
	 * @return 小写扩展名（不含点）；识别不出来返回空串
	 */
	public static String extensionOf(Path file) {
		String ext = fromExtension(file);
		if ("tmp".equals(ext) || ext.isEmpty()) {
			// .tmp 缓存文件与无扩展名文件：一律看内容，不做扩展名猜测。
			// 缓存目录里音频与网络 txt 共用 .tmp 后缀（统一命名），txt 是纯文本、
			// 没有音频魔数，靠同名 .proof 的类型标记区分（见 RemoteTxtPlaylist）。
			if (RemoteTxtPlaylist.isTxtCache(file)) {
				return "txt";
			}
			return sniffContainer(file);
		}
		return ext;
	}

	/**
	 * 按文件头魔数识别音频容器，返回<b>扩展名字符串</b>。
	 *
	 * <p>读 12 字节头部，代价可忽略；识别不出来返回空串（不算可转码，也不算 MP3）。
	 * 这是 {@code RemoteAudioCache} 旧 {@code detectByMagic} 的收口版：
	 * MP3 帧头判据与 {@link AudioDuration} 一致（layer 比特 + 码率/采样率索引合法性），
	 * 避免 AAC ADTS（同步字同为 0xFF 0xF0）被误判成 MP3。
	 *
	 * @return {@code mp3}/{@code ogg}/{@code flac}/{@code wav}/{@code m4a}；识别不出返回空串
	 */
	public static String sniffContainer(Path file) {
		if (file == null || !Files.isRegularFile(file)) {
			return "";
		}
		try (java.io.InputStream in = Files.newInputStream(file)) {
			byte[] head = in.readNBytes(12);
			return containerKind(head);
		} catch (java.io.IOException e) {
			return "";
		}
	}

	/**
	 * 按 12 字节头部识别容器，返回扩展名字符串。
	 */
	public static String containerKind(byte[] head) {
		if (head == null || head.length < 4) {
			return "";
		}
		// ID3 标签：必然是 MP3
		if (head[0] == 'I' && head[1] == 'D' && head[2] == '3') {
			return "mp3";
		}
		// MP3 帧同步（严格判据，与 AudioDuration 逐帧扫描同一套校验）
		if (isStrictMp3FrameHeader(head[0], head[1], head.length >= 3 ? head[2] : 0)) {
			return "mp3";
		}
		// OGG / FLAC / RIFF-WAVE / MP4-ISO-BMFF（m4s/mp4 的 ftyp）
		if (head[0] == 'O' && head[1] == 'g' && head[2] == 'g' && head[3] == 'S') {
			return "ogg";
		}
		if (head[0] == 'f' && head[1] == 'L' && head[2] == 'a' && head[3] == 'C') {
			return "flac";
		}
		if (head[0] == 'R' && head[1] == 'I' && head[2] == 'F' && head[3] == 'F') {
			return "wav";
		}
		if (head.length >= 8 && head[4] == 'f' && head[5] == 't'
				&& head[6] == 'y' && head[7] == 'p') {
			return "m4a";
		}
		return "";
	}

	/**
	 * 严格 MP3 帧头校验：同步字 11 位 + layer=01（Layer III）+
	 * 码率索引非 0000/1111 + 采样率索引非 11。
	 *
	 * <p>宽松的 {@code 0xFF 0xE0} 会把 AAC ADTS 流（同步字同样命中）误判成 MP3；
	 * {@link AudioDuration} 的逐帧扫描早就用了完整判据，这里与其对齐。
	 */
	private static boolean isStrictMp3FrameHeader(byte b0, byte b1, byte b2) {
		if ((b0 & 0xFF) != 0xFF || (b1 & 0xE0) != 0xE0) {
			return false;
		}
		int layerBits = (b1 >> 1) & 0x03;
		if (layerBits != 1) {
			return false;
		}
		if (b2 == 0) {
			// 12 字节只读了 2 个：帧头第 3 字节拿不到时按宽松判据放行（ID3 路径已覆盖多数场景）
			return true;
		}
		int h2 = b2 & 0xFF;
		int bitrateIndex = (h2 >> 4) & 0x0F;
		int sampleRateIndex = (h2 >> 2) & 0x03;
		return bitrateIndex != 0 && bitrateIndex != 15 && sampleRateIndex != 3;
	}

	/**
	 * 按文件头魔数判定「能不能播」（只认 MP3）。
	 *
	 * <p>用于：下载完成的文件、无扩展名的网络流、远程缓存 {@code .tmp} 文件。
	 *
	 * @return 识别出的格式；非 MP3 或识别不出返回 {@link AudioFormat#UNKNOWN}
	 *         （客户端只解 MP3，见类注释的分层说明）
	 */
	public static AudioFormat fromContent(byte[] prefix) {
		return "mp3".equals(containerKind(prefix))
				? AudioFormat.MP3
				: AudioFormat.UNKNOWN;
	}

	/**
	 * 从文件读前 12 字节判定「能不能播」。
	 */
	public static AudioFormat fromContent(Path file) {
		if (file == null || !Files.isRegularFile(file)) {
			return AudioFormat.UNKNOWN;
		}
		return "mp3".equals(sniffContainer(file))
				? AudioFormat.MP3
				: AudioFormat.UNKNOWN;
	}

	/**
	 * 流式场景：从字节块里判断是否为 MP3。
	 *
	 * <p>扫描范围可配置（默认前 2 KB），用于客户端首块兜底猜测。
	 * 与 {@link #fromContent(byte[])} 的区别：首块可能切在任意位置，
	 * 所以逐字节找帧同步而不是只看开头。
	 */
	public static AudioFormat fromStreaming(byte[] chunk, int scanLimit) {
		if (chunk == null || chunk.length == 0) {
			return AudioFormat.UNKNOWN;
		}
		int scan = Math.min(chunk.length - 3, scanLimit);
		for (int i = 0; i < scan; i++) {
			// ID3 标签
			if (chunk[i] == 'I' && chunk[i + 1] == 'D' && chunk[i + 2] == '3') {
				return AudioFormat.MP3;
			}
			// MP3 帧同步 + 码率/采样率索引合法性
			if ((chunk[i] & 0xFF) == 0xFF && (chunk[i + 1] & 0xE0) == 0xE0) {
				int layerBits = (chunk[i + 1] >> 1) & 0x03;
				if (layerBits == 1 && i + 2 < chunk.length) {
					int h2 = chunk[i + 2] & 0xFF;
					int bitrateIndex = (h2 >> 4) & 0x0F;
					int sampleRateIndex = (h2 >> 2) & 0x03;
					if (bitrateIndex != 0 && bitrateIndex != 15 && sampleRateIndex != 3) {
						return AudioFormat.MP3;
					}
				}
			}
		}
		return AudioFormat.UNKNOWN;
	}

	/**
	 * 流式场景：从字节块里判断是否为 MP3（扫描前 2 KB）。
	 */
	public static AudioFormat fromStreaming(byte[] chunk) {
		return fromStreaming(chunk, 1 << 11);
	}

	/**
	 * 流式场景：块里有没有 {@code OggS} 魔数。
	 *
	 * <p>首块可能正好切在 OGG 页中间，页头不一定在最前面，所以要扫完整块
	 * （服务端单块上限 8KB，只在建流时扫一次，开销可忽略）。MP3 压缩数据里
	 * 偶然出现 "OggS" 的概率约 1/2^32，可以不管。原 {@code ClientAudioPlayer.looksLikeOgg}
	 * 的收口版，扫描口径保持 8KB 不变。
	 */
	public static boolean looksLikeOgg(byte[] data) {
		if (data == null || data.length < 4) {
			return false;
		}
		int scan = Math.min(data.length, 1 << 13);
		for (int i = 0; i + 3 < scan; i++) {
			if (data[i] == 'O' && data[i + 1] == 'g' && data[i + 2] == 'g' && data[i + 3] == 'S') {
				return true;
			}
		}
		return false;
	}

	/**
	 * 判定某文件是否为可直接推流的 MP3。
	 *
	 * <p>供时间轴入口与推流网关使用（原 {@code PlaylistTimeline.isMp3} 与
	 * {@code AudioTranscoder.isMp3} 的收口版）。普通文件看扩展名；
	 * {@code .tmp} 远程缓存文件按内容魔数识别。识别为 MP3 即可放入时间轴，
	 * 非 MP3 剔除。
	 */
	public static boolean isPlayableMp3(Path file) {
		return file != null && "mp3".equals(extensionOf(file));
	}

	/**
	 * 判定是否在转码白名单内（可给 ffmpeg 转码）。
	 *
	 * <p>白名单来自 {@link AudioTranscoder#SOURCE_EXTENSIONS}。
	 * {@code ogg} 出现在这里<b>不</b>意味着恢复 OGG 推流路径——它只是「ffmpeg 能否转」的
	 * 输入标识，转出的一定是 MP3。
	 *
	 * <p><b>.tmp 与无扩展名文件走内容识别</b>：远程下载的 .ogg/.flac/.wav/.m4a
	 * 都以 {@code &lt;id&gt;.tmp} 落盘，若只认扩展名它们会全部被拒转码（历史 bug）。
	 */
	public static boolean isTranscodableSource(Path file) {
		if (file == null) {
			return false;
		}
		String ext = fromExtension(file);
		if ("tmp".equals(ext) || ext.isEmpty()) {
			return AudioTranscoder.SOURCE_EXTENSIONS.contains(sniffContainer(file));
		}
		return AudioTranscoder.SOURCE_EXTENSIONS.contains(ext);
	}
}
