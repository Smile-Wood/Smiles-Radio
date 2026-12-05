package radiosmile.radio;

/**
 * MP3 帧解析所需的标准表（MPEG-1/2/2.5 Layer III）。
 *
 * <p>这四张表是完全标准化的定值，<b>绝不应在各处重复定义</b>。
 * 过去在 {@code AudioDuration} / {@code AudioDurationEstimator} / {@code Mp3FrameAligner}
 * / {@code RemoteMedia} 四个文件里各存一份，导致改动极易漏改、不一致。
 * 现统一集中至此，所有解析代码直接引用。
 */
public final class Mp3Tables {

	/**
	 * MPEG-1 Layer III 码率表（kbps），索引即帧头的 bitrate_index (0..15)。
	 * 索引 0 = free（不定码率）、15 = bad（保留），这两个在合法性检查中直接拦截。
	 */
	public static final int[] BITRATE_V1_L3 = {
			0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
	};

	/**
	 * MPEG-2 / MPEG-2.5 Layer III 码率表（kbps）。
	 * 最高仅 160 kbps，索引 0/15 同理非法。
	 */
	public static final int[] BITRATE_V2_L3 = {
			0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
	};

	/** MPEG-1 采样率表（Hz），索引即 sample_rate_index (0..3)，3 = 保留。 */
	public static final int[] SAMPLE_RATE_V1 = {44100, 48000, 32000, 0};

	/** MPEG-2 采样率表（Hz）。 */
	public static final int[] SAMPLE_RATE_V2 = {22050, 24000, 16000, 0};

	/** MPEG-2.5 采样率表（Hz，非官方但广泛支持）。 */
	public static final int[] SAMPLE_RATE_V25 = {11025, 12000, 8000, 0};

	/** Layer III 每帧采样数：MPEG-1 为 1152，MPEG-2/2.5 为 576。 */
	public static final int SAMPLES_PER_FRAME_V1 = 1152;
	public static final int SAMPLES_PER_FRAME_V2 = 576;

	/**
	 * 判断 versionBits 是否为 MPEG-1（3）、MPEG-2（2）、MPEG-2.5（0）。
	 * versionBits == 1 为保留值，直接视为非法。
	 */
	public static boolean isMpeg1(int versionBits) {
		return versionBits == 3;
	}

	public static boolean isMpeg2(int versionBits) {
		return versionBits == 2;
	}

	public static boolean isMpeg25(int versionBits) {
		return versionBits == 0;
	}

	/** 取指定版本的 Layer III 码率表。 */
	public static int[] bitrateTable(int versionBits) {
		return isMpeg1(versionBits) ? BITRATE_V1_L3 : BITRATE_V2_L3;
	}

	/** 取指定版本的采样率表。 */
	public static int[] sampleRateTable(int versionBits) {
		if (isMpeg1(versionBits)) {
			return SAMPLE_RATE_V1;
		}
		return isMpeg2(versionBits) ? SAMPLE_RATE_V2 : SAMPLE_RATE_V25;
	}

	/** 取指定版本的每帧采样数。 */
	public static int samplesPerFrame(int versionBits) {
		return isMpeg1(versionBits) ? SAMPLES_PER_FRAME_V1 : SAMPLES_PER_FRAME_V2;
	}

	/**
	 * 计算帧字节长度（含 padding）。
	 *
	 * @param bitrate     码率（kbps）
	 * @param sampleRate  采样率（Hz）
	 * @param padding     padding bit (0/1)
	 * @param versionBits MPEG 版本位（3/2/0）
	 * @return 帧长；参数非法返回 -1
	 */
	public static int frameLength(int bitrate, int sampleRate, int padding, int versionBits) {
		if (bitrate <= 0 || sampleRate <= 0) {
			return -1;
		}
		int samples = samplesPerFrame(versionBits);
		// 公式：samples/8 * bitrate * 1000 / sampleRate + padding
		// 等价：MPEG1 用 144000，MPEG2/2.5 用 72000
		int coeff = isMpeg1(versionBits) ? 144000 : 72000;
		return coeff * bitrate / sampleRate + padding;
	}

	private Mp3Tables() {
	}
}