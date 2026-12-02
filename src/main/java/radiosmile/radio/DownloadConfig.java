package radiosmile.radio;

/**
 * 网络音频<b>下载策略</b>：并发上限与「快速下载」（单文件分片并行）。
 *
 * <h2>为什么并发数要可配，而不是写死</h2>
 * 同一个模组会跑在两种完全不同的机器上：
 * <ul>
 *   <li><b>小 VPS</b>：上行/带宽本来就紧，而且音乐是边下边播的，
 *       并发太多会和正在播放的流抢带宽，听感上就是「下载一开就卡」；</li>
 *   <li><b>独立机/大带宽</b>：串行下载一首 8&nbsp;MB 的歌要十几秒，
 *       一个几十首的列表预热要十几分钟——这段时间里玩家听到的是「列表少了好几首」。</li>
 * </ul>
 * 所以既要有上限（不能无限开连接），也要能调（默认 {@value #DEFAULT_MAX_CONCURRENT}）。
 *
 * <h2>「快速下载」是什么，代价是什么</h2>
 * 开启后，<b>单个文件</b>会按并发数等分成若干段，用 HTTP {@code Range} 并行拉取
 * （见 {@code RemoteAudioCache} 的分片下载）。
 *
 * <p>代价有两个，都是刻意的取舍：
 * <ul>
 *   <li><b>不能边下边播</b>：分片是按偏移写的，只有全部到齐才是一个完整文件。
 *       关闭时保留原有的「下够 512&nbsp;KB 就发布开播」的渐进式缓存；</li>
 *   <li><b>需要服务器支持 Range</b>：源站回 {@code 200} 而不是 {@code 206} 时
 *       自动退回单流下载（并打一行 INFO），不会因此失败。</li>
 * </ul>
 * 默认关闭：多数场景下「提前把下一首下好」比「把当前这首下得更快」更有用，
 * 而前者靠的是调度顺序（见 {@code RemoteAudioCache} 的队列），不是并发。
 */
public final class DownloadConfig {
	/** 同时进行的下载任务数上限的默认值。 */
	public static final int DEFAULT_MAX_CONCURRENT = 5;

	/**
	 * 并发数上限的硬顶。
	 *
	 * <p>不是性能限制，而是<b>防手滑</b>：写成 500 会让一台机器瞬间开几百个
	 * TCP 连接，源站多半直接限流或封 IP，症状是「所有下载都失败」，比慢更难查。
	 */
	public static final int MAX_CONCURRENT_CAP = 32;

	/** 快速下载默认关闭（理由见类注释）。 */
	public static final boolean DEFAULT_FAST = false;

	private static volatile int maxConcurrent = DEFAULT_MAX_CONCURRENT;
	private static volatile boolean fast = DEFAULT_FAST;

	private DownloadConfig() {
	}

	public static int maxConcurrent() {
		return maxConcurrent;
	}

	public static boolean fast() {
		return fast;
	}

	/**
	 * 设置并发上限（自动夹到 {@code 1..}{@link #MAX_CONCURRENT_CAP}）。
	 *
	 * <p>会立刻通知 {@link RemoteAudioCache} 调整下载限流器的额度：
	 * 已排队的任务不需要重启，下一次取任务时就会按新额度并行。
	 */
	public static void setMaxConcurrent(int value) {
		int clamped = Math.max(1, Math.min(MAX_CONCURRENT_CAP, value));
		boolean changed = clamped != maxConcurrent;
		maxConcurrent = clamped;
		if (changed) {
			RemoteAudioCache.onDownloadSettingsChanged();
		}
	}

	public static void setFast(boolean value) {
		fast = value;
	}

	/**
	 * 快速下载现在是否<b>真的能用</b>。
	 *
	 * <p>并发数为 1 时「等分成 1 份」没有意义，等于把单流下载又实现了一遍，
	 * 所以这里要求至少 2 路。
	 */
	public static boolean fastUsable() {
		return fast && maxConcurrent >= 2;
	}
}
