package radiosmile.client.audio;

import java.util.Random;

/**
 * 「换碟声」发生器：模拟黑胶碟片被手按停的效果（vinyl brake / tape stop）。
 *
 * <h2>为什么是「搓停」而不是合成拟音</h2>
 * 最初版本是纯合成的「咔哒——咚」三段拟音，用户反馈这与预期不符：
 * 想要的是 dj 软件（如 algoriddim djay）里那种 <b>stop</b> 效果——
 * 当前正在放的音乐像被手按住的唱片一样<b>转速骤降、音调跟着往下掉</b>，
 * 直到近乎停住。GTA 系列换台瞬间的静电扫频也证明了「提示感」不靠拟音、
 * 靠的是对<b>正在播的音频本身</b>做文章。所以这版不再凭空合成音色，
 * 而是把<b>刚刚播出去的那段真实节目音频</b>取出来，用一条指数衰减的
 * 转速曲线重放：速度从 1.0 滑到接近 0，音高随重采样自然下滑，
 * 听感就是「碟被搓停」。
 *
 * <h2>音频从哪来</h2>
 * {@code PcmSink} 在混音时为每个音源维护一个「最近 1 秒播放内容」的
 * 环形缓冲（{@code offer} 进来、已被混出去的音频），触发换碟时把这条
 * 尾巴交给本类。没有真实尾巴（配置页试听、机器根本没出过声）时用
 * {@link #startDemo()} 合成一小段旋律代替——旋律的音高下滑最容易被听出来。
 *
 * <h2>转速曲线</h2>
 * {@code speed(t) = MIN_RATE + (1 - MIN_RATE) · e^(-t/τ)}。
 * 指数衰减对应真实唱片被手指按住时的角速度衰减（恒定摩擦力矩），
 * 比线性更自然：起手快、将停时缓慢蠕动。
 *
 * <h2>自终止、可安全放静音分支</h2>
 * 与调台噪不同，这里是固定时长的<b>提示音</b>：{@link #TOTAL_MILLIS}
 * 放完（含末尾淡出）即退，不需要 followSilence 跟随逻辑，
 * 因此混音器的静音分支也可以安全渲染。
 */
public final class VinylStop {
	// ==================== 可调参数 ====================

	/** 转速衰减时间常数（毫秒）：越大停得越慢。320 ≈ 约 1 秒后贴近最低转速。 */
	private static final double SPEED_TAU_MILLIS = 320.0;
	/** 效果总时长（毫秒）：到点整段结束（含末尾淡出），自终止。 */
	private static final int TOTAL_MILLIS = 1500;
	/** 末尾淡出时长（毫秒）：防止「将停未停」时硬切产生爆音。 */
	private static final int END_FADE_MILLIS = 200;
	/** 最低转速：0.04 ≈ 每分钟 2.4 转，接近停住仍有轻微蠕动。 */
	private static final double MIN_RATE = 0.04;
	/** 唱片灰尘/静电爆点强度：偶发的细小爆音，0 = 干净的纯搓停。 */
	private static final float CRACKLE_LEVEL = 0.05F;
	/**
	 * 起始位置向回裁剪的帧数（对齐设备缓冲延迟）。
	 *
	 * <p>环形尾巴的末端对应「刚交给声卡」的样本，但声卡里还压着约 150ms
	 * 没播出去的节目。效果音从 {@code 尾巴末端 - 本值} 起播，搓停的起始点
	 * 恰好对上听众耳朵里此刻的位置，不会出现「先听完正常半句才刹车」。
	 */
	private static final int DEVICE_LATENCY_TRIM_FRAMES = 48 * 150; // 150ms @48k

	private final Random random = new Random();
	private final int rate;

	/** 被搓停的音频尾巴（单声道 48k，start 时拷贝）。 */
	private float[] tail;
	/** 尾巴的帧数。 */
	private int tailFrames;
	/** 重放游标（尾内采样位置，按 48k 计）。 */
	private double outPos;
	/** 已输出的效果帧数。 */
	private long played;
	/** 效果总帧数（由 TOTAL_MILLIS 决定）。 */
	private long totalFrames;

	public VinylStop(int sampleRate) {
		this.rate = Math.max(8000, sampleRate);
	}

	/**
	 * 用真实节目尾巴触发一次搓停。
	 *
	 * @param mono 最近播放内容的单声道样本（48k）；会被内部拷贝
	 */
	public void start(float[] mono) {
		if (mono == null || mono.length == 0) {
			this.tail = null;
			return;
		}
		this.tail = mono.clone();
		this.tailFrames = mono.length;
		// 对齐设备缓冲延迟：从「听众此刻正听到」的位置起播，而不是尾巴末端
		this.outPos = Math.max(0, this.tailFrames - DEVICE_LATENCY_TRIM_FRAMES);
		this.played = 0;
		this.totalFrames = (long) this.rate * TOTAL_MILLIS / 1000;
	}

	/**
	 * 无真实节目时的试听：合成一小段「和弦垫 + 旋律」的尾巴。
	 *
	 * <p>旋律音高明显，搓停时的下滑一听便知；调参时听这个就够了。
	 */
	public void startDemo() {
		start(synthDemo(this.rate));
	}

	/** 当前是否在发声。 */
	public boolean isActive() {
		return this.tail != null && this.played < this.totalFrames;
	}

	/**
	 * 生成单声道样本。
	 *
	 * @param out    输出缓冲（单声道样本）
	 * @param frames 要生成的帧数
	 * @return 实际生成的样本数
	 */
	public int generateMono(float[] out, int frames) {
		if (this.tail == null || out == null || frames <= 0) {
			return 0;
		}
		int usable = Math.min(frames, out.length);
		double tau = SPEED_TAU_MILLIS / 1000.0;
		long endFade = (long) this.rate * END_FADE_MILLIS / 1000;
		int n = 0;
		while (n < usable && this.played < this.totalFrames) {
			// 转速指数衰减：恒定摩擦力矩按住唱片的物理直觉
			double t = (double) this.played / this.rate;
			double speed = MIN_RATE + (1.0 - MIN_RATE) * Math.exp(-t / tau);
			int i0 = (int) this.outPos;
			if (i0 >= this.tailFrames - 1) {
				// 尾巴放完：真实音频就这么多，自然结束
				break;
			}
			double frac = this.outPos - i0;
			// 变速重放的线性插值：speed 下降 = 相邻样本被拉长 = 音调下滑
			float s = (float) (this.tail[i0] * (1.0 - frac) + this.tail[i0 + 1] * frac);
			// 末尾淡出，避免「将停未停」被截断时的咔声
			long remain = this.totalFrames - this.played;
			float env = remain < endFade ? (float) remain / endFade : 1.0F;
			// 唱片灰尘爆点：稀疏的细小爆音，强化「黑胶」的质感
			float crackle = 0.0F;
			if (CRACKLE_LEVEL > 0.0F && this.random.nextInt(2048) < 3) {
				crackle = (this.random.nextFloat() * 2.0F - 1.0F) * CRACKLE_LEVEL;
			}
			out[n++] = s * env + crackle;
			this.played++;
			this.outPos += speed;
		}
		if (this.played >= this.totalFrames) {
			this.tail = null;
		}
		return n;
	}

	/** 立即静音（断开连接/释放设备时）。 */
	public void reset() {
		this.tail = null;
		this.played = 0;
		this.outPos = 0;
	}

	/**
	 * 合成一段 1.2 秒的「小曲」当试听尾巴：A 大调三和弦垫 + 三颗旋律音。
	 * 音高元素越多，搓停时的下滑越明显。
	 */
	private static float[] synthDemo(int rate) {
		int frames = rate * 1200 / 1000;
		float[] out = new float[frames];
		double[] chord = {220.00, 277.18, 329.63}; // A3 C#4 E4
		double[] melody = {554.37, 659.25, 880.00}; // C#5 E5 A5，每 400ms 一颗
		for (int i = 0; i < frames; i++) {
			double t = (double) i / rate;
			float attack = (float) Math.min(1.0, t / 0.05);
			float s = 0.10F;
			for (double f : chord) {
				s += 0.08F * (float) Math.sin(2.0 * Math.PI * f * t);
			}
			int mi = Math.min(melody.length - 1, (int) (t / 0.4));
			double leadT = t - mi * 0.4;
			float leadEnv = (float) Math.exp(-leadT * 3.0);
			s += 0.14F * (float) Math.sin(2.0 * Math.PI * melody[mi] * t) * leadEnv;
			out[i] = s * attack;
		}
		return out;
	}
}
