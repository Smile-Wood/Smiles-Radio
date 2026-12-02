package radiosmile.client.audio;

import java.util.Random;

/**
 * 「换碟声」发生器：电台曲目因下载中断被跳过时的提示拟音（低21）。
 *
 * <h2>语义</h2>
 * 服务端下载一首网络音频中途失败（已发布、渐进式播放的那一半用完了），
 * 播放进程会释放该文件并跳到下一首。对听众来说这是<b>非预期的换曲</b>
 * ——没有正常换曲的淡入淡出，前一首戛然而止。这个效果音就是给这次
 * 意外换曲一个可听的解释：像唱片机取下旧碟、换上新碟的「咔哒——咚」，
 * 玩家听到就明白「刚才那首没放完，机器跳碟了」，而不是设备坏了。
 *
 * <h2>为什么在混音器里合成，而不是播放一个原版音效</h2>
 * 与 {@link TuningNoise} 相同的理由：原版音效走 OpenAL，与本模组的
 * {@code SourceDataLine} 是两条独立的时钟，无法与跳曲那一刻对齐；
 * 而且原版也没有「换碟」的音色。合成三段拟音拼起来反而更贴切：
 * <ol>
 *   <li><b>咔</b>（t=0）：唱针抬起——高频阻尼噪声脉冲，30ms 快速衰减；</li>
 *   <li><b>哒</b>（t=90ms）：旧碟落进碟仓——同样的脉冲、音色稍闷；</li>
 *   <li><b>咚</b>（t=160ms）：新碟放上转盘——120Hz 衰减正弦，模拟木质箱体共鸣。</li>
 * </ol>
 *
 * <h2>时长固定、无需跟随</h2>
 * 与调台噪不同，这里是<b>提示音</b>而不是掩盖音：固定 ~260ms 放完即退，
 * 不需要 {@code followSilence()} 那套跟随逻辑，也因此可以安全地在
 * 混音器的静音分支里渲染（不会出现调台噪那种「卡在 active 上无限响」的问题）。
 *
 * <h2>音量与方位</h2>
 * 只产出单声道样本，由混音器按锚点方块的音量/距离/声像增益链播放
 * （见 {@code TuningNoise#generateMono} 的说明）——效果音自动继承全部空间语义。
 */
public final class DiscChangeNoise {
	/** 第二声「哒」相对第一声「咔」的延迟（毫秒）。 */
	private static final int SECOND_CLICK_DELAY_MILLIS = 90;
	/** 「咚」的延迟（毫秒）。 */
	private static final int THUD_DELAY_MILLIS = 160;
	/** 总时长（毫秒）：到点整段缓冲自然放完。 */
	private static final int TOTAL_MILLIS = 260;

	/** 噪声脉冲的衰减速度：值越大衰减越快。30ms 内基本归零 = 干脆的「咔」。 */
	private static final double CLICK_DECAY = 1.0 / 0.010; // 每 10ms 衰减 1/e
	/** 「咚」的频率（Hz）：低频鼓点，音色接近木箱体。 */
	private static final float THUD_FREQ = 120.0F;
	/** 「咚」的衰减速度：110ms 内归零。 */
	private static final double THUD_DECAY = 1.0 / 0.035;

	private final Random random = new Random();
	private final int rate;

	/** trigger 时预合成的整段样本；generateMono 只负责按进度吐出。 */
	private float[] samples;
	/** 已吐出的样本位置。 */
	private int position;

	public DiscChangeNoise(int sampleRate) {
		this.rate = Math.max(8000, sampleRate);
	}

	/**
	 * 触发一次换碟声。重复触发直接从头再来（连续跳两首歌就该响两次）。
	 */
	public void trigger() {
		this.samples = synth();
		this.position = 0;
	}

	/** 当前是否在发声。 */
	public boolean isActive() {
		return this.samples != null && this.position < this.samples.length;
	}

	/**
	 * 生成单声道样本。
	 *
	 * @param out    输出缓冲（单声道样本）
	 * @param frames 要生成的帧数
	 * @return 实际生成的样本数
	 */
	public int generateMono(float[] out, int frames) {
		if (this.samples == null || out == null || frames <= 0) {
			return 0;
		}
		int usable = Math.min(frames, out.length);
		int n = 0;
		while (n < usable && this.position < this.samples.length) {
			out[n++] = this.samples[this.position++];
		}
		if (this.position >= this.samples.length) {
			this.samples = null;
		}
		return n;
	}

	/** 立即静音（断开连接/释放设备时）。 */
	public void reset() {
		this.samples = null;
		this.position = 0;
	}

	/** 合成整段：咔（0ms）→ 哒（90ms）→ 咚（160ms）。 */
	private float[] synth() {
		int total = this.rate * TOTAL_MILLIS / 1000;
		float[] out = new float[total];
		click(out, 0, 0.55F, 1.0F);
		click(out, this.rate * SECOND_CLICK_DELAY_MILLIS / 1000, 0.55F, 0.7F);
		thud(out, this.rate * THUD_DELAY_MILLIS / 1000);
		return out;
	}

	/**
	 * 一个噪声脉冲「咔」：白噪声过单极低通（把刺耳高频削成「塑料咔哒」），
	 * 指数衰减包络。{@code tone} 越小音色越闷。
	 */
	private void click(float[] out, int startAt, float level, float tone) {
		float lowpass = 0.0F;
		for (int i = 0; i < out.length - startAt && i < this.rate / 20; i++) {
			double t = (double) i / this.rate;
			float envelope = (float) Math.exp(-CLICK_DECAY * t);
			if (envelope < 0.003F) {
				break;
			}
			float noise = this.random.nextFloat() * 2.0F - 1.0F;
			// tone 越小低通截止越低：第二声「哒」比第一声「咔」闷一点，区分先后
			lowpass += tone * 0.6F * (noise - lowpass);
			out[startAt + i] += lowpass * envelope * level;
		}
	}

	/** 一记低频「咚」：衰减正弦 + 少量噪声起振（让鼓点有个「触碟」的瞬态）。 */
	private void thud(float[] out, int startAt) {
		for (int i = 0; i < out.length - startAt; i++) {
			double t = (double) i / this.rate;
			float envelope = (float) Math.exp(-THUD_DECAY * t);
			if (envelope < 0.003F) {
				break;
			}
			float wave = (float) Math.sin(2.0 * Math.PI * THUD_FREQ * t);
			float strike = (this.random.nextFloat() * 2.0F - 1.0F)
					* (float) Math.exp(-CLICK_DECAY * 2.0 * t) * 0.25F;
			out[startAt + i] += (wave + strike) * envelope * 0.5F;
		}
	}
}
