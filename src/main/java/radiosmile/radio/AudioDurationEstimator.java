package radiosmile.radio;

import radiosmile.SmileSRadio;

/**
 * 估算一段音频字节所代表的播放时长（毫秒）。
 *
 * <p><b>为什么必须精确</b>：服务端按「本块承载多少毫秒音频」决定下一次发送时间。
 * 若只是用「平均码率」粗估，块小的时候误差会被放大，发送节奏就会忽快忽慢——
 * 客户端缓冲时而堆积、时而吃空，听感就是周期性卡顿。
 *
 * <h2>为什么只解析 MP3 帧</h2>
 * 这里算的是<b>服务端真正发出去的字节</b>，而服务端只推 MP3：
 * 本地音频经预热转码成 MP3，网络流是 MP3，OGG 链路已被彻底移除
 * （理由见 {@link AudioFormat}）。所以只要能从 MP3 帧头读出比特率与采样率，
 * 就能按帧长前进并累加出准确时长；扫不出帧就说明数据还没对齐到帧边界
 * （例如首块从帧中间开始），这时退回平均码率估算即可，后续块统计上会自我修正。
 *
 * <h2>必须支持 MPEG2 / MPEG2.5（这是「切歌后时序错乱」的根因）</h2>
 * MP3 不是只有 MPEG1。采样率 22050/24000/16000 只能落在 <b>MPEG2</b>，
 * 11025/12000/8000 只能落在 <b>MPEG2.5</b>，两者的码率表、每帧采样数（576 而非 1152）
 * 和帧长公式（{@code 72·br/sr} 而非 {@code 144·br/sr}）<b>全都不同</b>。
 *
 * <p>本类曾经只接受 {@code versionBits == 3}（MPEG1 Layer III），于是任何
 * 22.05kHz 的曲目（低码率转码产物、或源文件本身就是 22050Hz）<b>一帧都解析不出来</b>，
 * 每块都退回「字节数 ÷ 码率」的兜底换算。而兜底用的那个码率
 * （{@code AudioSubscription.bytesPerSecond}）是<b>订阅创建时按第一首曲目固定下来的</b>，
 * 整场播放再也不会更新。
 *
 * <p>后果因此与「前后两首的码率差多少」严格绑定：
 * 第一首 320k（40000 B/s）、后面来一首 64k（8000 B/s）时，每块音频被算成
 * 实际时长的 <b>1/5</b>，服务端以五分之一的实时速度下发 → 客户端缓冲被吃空、
 * 大片欠载；反过来第一首 64k、后面 320k 时则以约 5 倍速猛灌 → 缓冲撞上限、
 * {@code dropFront} 丢掉最旧音频。两种表现的听感都是「部分音乐时序全乱」，
 * 而且只在<b>两首歌码率不同</b>时出现——正是玩家反馈的现象。
 *
 * <h2>为什么不能逐帧做整数除法</h2>
 * 早期写成 {@code totalMs += 1152L * 1000L / sampleRate}：
 * 44.1kHz 下 {@code 1152000 / 44100} 的整数结果是 <b>26</b>（真值 26.122），
 * 每帧固定偏短 0.47%。这个误差<b>不是随机的</b>，会顺着闭环配速一直累积：
 * 服务端越算越快 0.47%，客户端缓冲每秒钟净增约 4.7ms，
 * 约七分钟后撞上缓冲上限触发一次 {@code dropFront}——听感正是
 * 「播着播着突然少一段、后面的接上来」。所以这里改为累加
 * {@code double} 秒数、最后只舍入一次。
 */
public final class AudioDurationEstimator {
	/** MPEG1 Layer III 码率表（kbps）。 */
	private static final int[] BITRATE_V1_L3 = {
			0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
	};

	/** MPEG2 / MPEG2.5 Layer III 码率表（kbps）。 */
	private static final int[] BITRATE_V2_L3 = {
			0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
	};

	private static final int[] SAMPLE_RATE_V1 = {44100, 48000, 32000, 0};
	private static final int[] SAMPLE_RATE_V2 = {22050, 24000, 16000, 0};
	private static final int[] SAMPLE_RATE_V25 = {11025, 12000, 8000, 0};

	/** 解析失败日志的限流间隔：每块都会调用，不能刷屏。 */
	private static final long FAILURE_LOG_INTERVAL_MILLIS = 30_000L;

	private static volatile long lastFailureLogAt;

	private AudioDurationEstimator() {
	}

	/**
	 * 估算该段字节的播放时长。
	 *
	 * @param data        音频数据
	 * @param fallbackBps 兜底码率（字节/秒），用于无法解析时
	 * @return 时长毫秒；始终返回正数
	 */
	public static long estimateMillis(byte[] data, int fallbackBps) {
		if (data == null || data.length == 0) {
			return 1L;
		}
		long mp3 = estimateMp3(data);
		if (mp3 > 0) {
			return mp3;
		}
		// 兜底：按平均码率。注意这条路径的精度完全取决于 fallbackBps 是否属于
		// <b>本块所在的这首曲子</b>——调用方必须传「当前曲目」的码率，
		// 不能传整个订阅固定的那一个值（见类注释里那段事故说明）。
		noteParseFailure(data, fallbackBps);
		return Math.max(1L, data.length * 1000L / Math.max(1, fallbackBps));
	}

	/**
	 * 记录一次「一帧都没解析出来」。
	 *
	 * <p>这条日志存在的意义：兜底路径的精度由调用方传进来的码率决定，
	 * 出问题时如果日志里什么都没有，就只能靠听感猜。限流到 30 秒一条，
	 * 既能看见，又不会把日志刷满。
	 */
	private static void noteParseFailure(byte[] data, int fallbackBps) {
		long now = System.currentTimeMillis();
		if (now - lastFailureLogAt < FAILURE_LOG_INTERVAL_MILLIS) {
			return;
		}
		lastFailureLogAt = now;
		SmileSRadio.LOGGER.debug(
				"本块 MP3 帧解析失败（{} 字节），退回按 {} B/s 估算时长；"
						+ "若持续出现请确认该块是否从帧中间开始",
				data.length, fallbackBps);
	}

	/** 逐帧解析 MP3，累加每帧时长；一帧都解析不出时返回 -1。 */
	private static long estimateMp3(byte[] data) {
		int i = 0;
		// 跳过 ID3v2 头
		if (data.length > 10 && data[0] == 'I' && data[1] == 'D' && data[2] == '3') {
			int size = ((data[6] & 0x7F) << 21) | ((data[7] & 0x7F) << 14)
					| ((data[8] & 0x7F) << 7) | (data[9] & 0x7F);
			i = 10 + size;
		}
		int frames = 0;
		double totalSeconds = 0.0;
		while (i + 4 <= data.length) {
			if ((data[i] & 0xFF) != 0xFF || (data[i + 1] & 0xE0) != 0xE0) {
				i++;
				continue;
			}
			int h1 = data[i + 1] & 0xFF;
			int h2 = data[i + 2] & 0xFF;
			int versionBits = (h1 >> 3) & 0x03;
			int layerBits = (h1 >> 1) & 0x03;
			int bitrateIndex = (h2 >> 4) & 0x0F;
			int sampleRateIndex = (h2 >> 2) & 0x03;
			int padding = (h2 >> 1) & 0x01;

			// versionBits == 1 是保留值；Layer 必须是 III（01）。
			if (versionBits == 1 || layerBits != 1
					|| bitrateIndex == 0 || bitrateIndex == 15 || sampleRateIndex == 3) {
				i++;
				continue;
			}
			int bitrate;
			int sampleRate;
			int samplesPerFrame;
			if (versionBits == 3) {
				// MPEG1
				bitrate = BITRATE_V1_L3[bitrateIndex];
				sampleRate = SAMPLE_RATE_V1[sampleRateIndex];
				samplesPerFrame = 1152;
			} else if (versionBits == 2) {
				// MPEG2
				bitrate = BITRATE_V2_L3[bitrateIndex];
				sampleRate = SAMPLE_RATE_V2[sampleRateIndex];
				samplesPerFrame = 576;
			} else {
				// MPEG2.5
				bitrate = BITRATE_V2_L3[bitrateIndex];
				sampleRate = SAMPLE_RATE_V25[sampleRateIndex];
				samplesPerFrame = 576;
			}
			if (bitrate <= 0 || sampleRate <= 0) {
				i++;
				continue;
			}
			// 帧长：(每帧采样数 / 8) × 码率 × 1000 / 采样率 + padding
			int frameLength = (samplesPerFrame / 8) * bitrate * 1000 / sampleRate + padding;
			if (frameLength <= 4) {
				i++;
				continue;
			}
			// <b>帧链校验</b>：真帧的下一帧位置必然又是合法帧头。
			//
			// 压缩数据里偶然出现 {@code FF Ex} 的概率并不低，仅凭「版本/层/码率索引
			// 都合法」仍会误命中——实测 64kbps 的曲子按 2KB 分块时，
			// 30 秒内会因此少算近 300ms（约 1%），且方向随机、无法靠闭环纠正。
			// 要求「下一帧位置也是合法帧头」后，误命中率降到可忽略。
			//
			// 落到块尾的那一帧没有下一帧可供校验（它的后半段在下一个块里），
			// 直接接受——每个帧头只会在它所在的那个块里被计一次，
			// 所以不会重复计数。
			if (i + frameLength < data.length - 2 && !looksLikeFrameHeader(data, i + frameLength)) {
				i++;
				continue;
			}
			// Xing/Info/VBRI 是 VBR 头帧，本身不含音频：只跳过它，不计时长。
			if (!isHeaderFrame(data, i, frameLength)) {
				totalSeconds += (double) samplesPerFrame / sampleRate;
				frames++;
			}
			i += frameLength;
		}
		if (frames == 0) {
			return -1L;
		}
		return Math.max(1L, Math.round(totalSeconds * 1000.0));
	}

	/**
	 * 该位置是否像一个合法的 MP3 帧头（只做字段合法性判断，不推进）。
	 *
	 * <p>供帧链校验使用：真帧的下一帧位置必然又是合法帧头。
	 */
	private static boolean looksLikeFrameHeader(byte[] data, int p) {
		if (p < 0 || p + 4 > data.length) {
			return false;
		}
		if ((data[p] & 0xFF) != 0xFF || (data[p + 1] & 0xE0) != 0xE0) {
			return false;
		}
		int h1 = data[p + 1] & 0xFF;
		int versionBits = (h1 >> 3) & 0x03;
		int layerBits = (h1 >> 1) & 0x03;
		if (versionBits == 1 || layerBits != 1) {
			return false;
		}
		int h2 = data[p + 2] & 0xFF;
		int bitrateIndex = (h2 >> 4) & 0x0F;
		int sampleRateIndex = (h2 >> 2) & 0x03;
		return bitrateIndex != 0 && bitrateIndex != 15 && sampleRateIndex != 3;
	}

	/**
	 * 这一帧是否 VBR 头帧（{@code Xing} / {@code Info} / {@code VBRI}）。
	 *
	 * <p>头帧是合法 MP3 帧，但不承载音频样本。把它算进时长会让每首曲目开头
	 * 多出约一帧（26ms @44.1kHz）的虚增——量很小，但方向单一、会累积。
	 * 只在帧头的 side-info 区域（帧内前 40 字节）里找，不会误伤音频数据。
	 *
	 * @param start       帧头在 {@code data} 中的位置
	 * @param frameLength 该帧长度
	 */
	private static boolean isHeaderFrame(byte[] data, int start, int frameLength) {
		int from = start + 4;
		int to = Math.min(Math.min(start + frameLength, data.length) - 4, start + 40);
		for (int p = from; p <= to; p++) {
			if (data[p] == 'X' && data[p + 1] == 'i' && data[p + 2] == 'n' && data[p + 3] == 'g') {
				return true;
			}
			if (data[p] == 'I' && data[p + 1] == 'n' && data[p + 2] == 'f' && data[p + 3] == 'o') {
				return true;
			}
			if (data[p] == 'V' && data[p + 1] == 'B' && data[p + 2] == 'R' && data[p + 3] == 'I') {
				return true;
			}
		}
		return false;
	}
}
