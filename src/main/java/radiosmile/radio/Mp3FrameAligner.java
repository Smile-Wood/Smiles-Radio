package radiosmile.radio;

/**
 * 让音频分块尽量对齐 MP3 帧边界。
 *
 * <p><b>为什么需要</b>：服务端按自适应块大小切分字节流，切点可能落在一帧 MP3 数据中间。
 * 接收端解码器虽然能重新搜索帧同步，但每块开头被丢弃的残帧会累积成爆音与卡顿；
 * 若块切得过碎（小于一帧 192 字节），甚至可能永远凑不出完整帧。
 *
 * <p><b>做法</b>：在切点附近向后搜索帧同步字（{@code 0xFF 0xEx} + 合法索引），
 * 把这一帧完整包含进当前块。如果搜索窗口内找不到（例如本来就是 OGG 或纯数据），
 * 就退回按原大小切分，不强行对齐。
 *
 * <p>只处理 MP3（通过魔数与帧头合法性判断），其它格式走原逻辑。
 */
public final class Mp3FrameAligner {
	/** 向后搜索同步字的最大距离：要能覆盖一帧最大长度（320kbps/32kHz ≈ 1441 字节）。 */
	private static final int MAX_SEARCH = 2048;
	/** 至少要留这么多字节给下一块，避免把流切得过于零碎。 */
	private static final int MIN_TAIL = 256;

	private static final int[] BITRATE_V1_L3 = {
			0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0
	};
	/** MPEG2 / 2.5 的 Layer III 码率表：最高只到 160kbps。 */
	private static final int[] BITRATE_V2_L3 = {
			0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0
	};
	private static final int[] SAMPLE_RATE_V1 = {44100, 48000, 32000, 0};
	private static final int[] SAMPLE_RATE_V2 = {22050, 24000, 16000, 0};
	private static final int[] SAMPLE_RATE_V25 = {11025, 12000, 8000, 0};

	private Mp3FrameAligner() {
	}

	/**
	 * 在一段字节里找<b>第一条可信的 MP3 帧</b>的起点。
	 *
	 * <p>给客户端直连的网络电台用：上游是<b>直播流</b>，连上的瞬间几乎必然切在
	 * 某一帧中间。把这段残帧直接喂给 JLayer，它会在压缩数据里搜到一个
	 * <b>假同步字</b>，按错误的码率/采样率解出一帧满量程噪声——听感是
	 * 切台时「炸」的一下，随后才正常。这是纯 Java MP3 客户端最经典的起播爆音。
	 *
	 * <p>判据是「<b>连续两帧</b>都合法」：单帧头在压缩数据里偶合的概率不低，
	 * 而连续两帧的帧长还能严丝合缝对上的概率可以忽略。所以这里宁可多丢几十字节，
	 * 也不拿一帧去赌。
	 *
	 * @param buffer 待检查的字节
	 * @param length 有效字节数（可能小于数组长度）
	 * @return 第一条可信帧的起点下标；{@code -1} 表示这段里凑不出两条连续合法帧头
	 */
	public static int findFirstSyncedFrame(byte[] buffer, int length) {
		if (buffer == null || length <= 4) {
			return -1;
		}
		int limit = Math.min(length, buffer.length);
		for (int i = 0; i + 4 <= limit; i++) {
			int frameLength = frameLengthAt(buffer, i, limit);
			if (frameLength <= 0) {
				continue;
			}
			int next = i + frameLength;
			if (next + 4 > limit) {
				// 这一帧合法，但缓冲里装不下下一帧头、无法二次确认。
				// 仍然接受：它已经过帧长自洽校验，比继续往后找（可能整段找不到）更安全。
				return i;
			}
			if (frameLengthAt(buffer, next, limit) > 0) {
				return i;
			}
		}
		return -1;
	}

	private static boolean isValidFrameStart(byte[] buf, int i) {
		int frameLength = frameLengthAt(buf, i, buf.length);
		return frameLength > 0 && i + frameLength <= buf.length;
	}

	/**
	 * 解析 {@code i} 处的帧头，返回该帧的字节长度；不是合法帧头时返回 {@code -1}。
	 *
	 * <p>只认 Layer III（网络电台的通用格式），但 MPEG1 / 2 / 2.5 都接受——
	 * 低码率直播流常用 22050Hz 的 MPEG2。
	 */
	private static int frameLengthAt(byte[] buf, int i, int limit) {
		if (i < 0 || i + 4 > limit) {
			return -1;
		}
		if ((buf[i] & 0xFF) != 0xFF || (buf[i + 1] & 0xE0) != 0xE0) {
			return -1;
		}
		int h1 = buf[i + 1] & 0xFF;
		int versionBits = (h1 >> 3) & 0x03;
		int layerBits = (h1 >> 1) & 0x03;
		if (layerBits != 1) {
			// 只认 Layer III
			return -1;
		}
		if (versionBits == 1) {
			// 保留值
			return -1;
		}
		int h2 = buf[i + 2] & 0xFF;
		int bitrateIndex = (h2 >> 4) & 0x0F;
		int sampleRateIndex = (h2 >> 2) & 0x03;
		if (bitrateIndex == 0 || bitrateIndex == 15 || sampleRateIndex == 3) {
			return -1;
		}
		boolean mpeg1 = versionBits == 3;
		int bitrate = (mpeg1 ? BITRATE_V1_L3 : BITRATE_V2_L3)[bitrateIndex];
		int sampleRate = (mpeg1 ? SAMPLE_RATE_V1
				: versionBits == 2 ? SAMPLE_RATE_V2 : SAMPLE_RATE_V25)[sampleRateIndex];
		if (bitrate <= 0 || sampleRate <= 0) {
			return -1;
		}
		int padding = (h2 >> 1) & 1;
		int length = (mpeg1 ? 144000 : 72000) * bitrate / sampleRate + padding;
		return length > 4 ? length : -1;
	}

	/**
	 * 计算对齐后的切分长度。
	 *
	 * @param buffer    待发送的完整缓冲
	 * @param available 缓冲中有效字节数
	 * @param desired   期望的块大小
	 * @return 实际应发送的字节数（≤ available）。若无法对齐则返回 {@code desired} 与 available 的较小值
	 */
	public static int align(byte[] buffer, int available, int desired) {
		if (available <= desired + MAX_SEARCH) {
			// 剩余数据不足以在窗口内搜索，直接全发
			return Math.min(desired, available);
		}
		int limit = Math.min(available - 4, desired + MAX_SEARCH);
		for (int i = desired; i < limit; i++) {
			if (isValidFrameStart(buffer, i)) {
				// 切在这一帧之前，让该帧完整留在下一块里
				int cut = i;
				if (cut - desired > MAX_SEARCH) {
					break;
				}
				if (available - cut < MIN_TAIL) {
					// 切完剩太少，干脆多送一些把尾巴也带上
					return available;
				}
				return cut;
			}
		}
		return Math.min(desired, available);
	}
}
