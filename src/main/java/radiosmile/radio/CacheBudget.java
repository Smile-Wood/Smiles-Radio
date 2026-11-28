package radiosmile.radio;

import java.io.IOException;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Predicate;
import java.util.stream.Stream;

import radiosmile.SmileSRadio;

/**
 * 缓存预算：按磁盘剩余空间决定「能存多少、用什么码率、先删谁」。
 *
 * <h2>为什么需要它</h2>
 * 在此之前，{@code cache/baked}（转码产物）和 {@code cache/remote}（下载的远程音频）
 * 都<b>没有总量上限</b>，唯一的数字是 {@code RemoteAudioCache.MAX_CACHE_BYTES}，
 * 它挡的是「单个文件的体积」（防止无限直播流把磁盘写满），不是目录总量。
 *
 * <p>在 10&nbsp;GB 的小盘上，这直接导致磁盘被写到 99%：转码产物按曲库规模线性增长
 * （128&nbsp;kbps 约 {@code 0.96 MB/分钟}，300 首 4 分钟的曲子就是 1.1&nbsp;GB），
 * 而远程缓存每下载一首就多一份原件。磁盘写满之后 Minecraft 写存档会失败，
 * <b>那是这套系统里唯一会造成真实损失的故障</b>——缓存本身反倒是可以随时重建的派生数据。
 *
 * <h2>三道闸门</h2>
 * <ol>
 *   <li><b>预算</b>（{@link #limitBytes()}）：缓存总量不超过「清空缓存后可用空间」的一定比例，
 *       比例与硬性预留见 {@link #SHARE} / {@link #RESERVE_BYTES}。</li>
 *   <li><b>降质</b>（{@link #bitrate()}）：空间越紧，新转码产物用的码率越低。
 *       128k → 96k → 64k 对应体积约 100% / 75% / 50%，是「装得下」与「音质」之间
 *       唯一不需要用户动手的调节手段。</li>
 *   <li><b>淘汰</b>（{@link #enforce}）：超预算时按<b>最后访问时间</b>从旧到新删，
 *       让出空间给新内容。</li>
 * </ol>
 *
 * <h2>为什么用文件的 mtime 当「最后访问时间」</h2>
 * 命中缓存时主动 {@code touch} 一下 mtime（见 {@link #touch}），于是 mtime 天然就是
 * LRU 时间戳：常播的曲子一直被刷新、排在后面，不播的停留在很久以前、先被删。
 *
 * <p>这样做而不是在内存里维护 {@code Map<Path, Long>}，有两个实际好处：
 * 一是<b>跨重启有效</b>（内存表重启即丢，重启后所有文件都变成「一样旧」，
 * 淘汰就退化成随机）；二是<b>没有额外内存结构</b>，不存在自己泄漏的可能。
 * 代价是每次命中多一次 {@code setLastModifiedTime}，只发生在订阅时，频率很低。
 *
 * <h2>「可用空间」为什么要加上缓存已占用量</h2>
 * 判断档位时用的是 {@link #headroomBytes()}（= 可用 + 缓存已占），而不是裸的可用空间。
 * 否则会形成自我强化的死循环：缓存越大 → 可用越少 → 档位越低 → 降质越狠，
 * 而实际上把这堆缓存清掉空间就回来了。用「清空缓存后能有多少」来判断，
 * 反映的才是磁盘的真实紧张程度。
 */
public final class CacheBudget {

	/**
	 * 磁盘压力档位。
	 *
	 * <p>由 {@link #headroomBytes()} 落在哪个区间决定，驱动码率与是否继续写缓存。
	 */
	public enum Pressure {
		/** 宽裕：正常 128k 转码。 */
		OK,
		/** 偏紧：降到 96k，产出体积压下约四分之一。 */
		TIGHT,
		/** 危急：降到 64k，并更激进地淘汰。 */
		CRITICAL,
		/** 耗尽：不再写任何新缓存，已有缓存仍可播放。 */
		EXHAUSTED
	}

	/**
	 * 缓存之外必须给磁盘留出的余量（字节）。
	 *
	 * <p>取 800&nbsp;MB：小于这个数时存档写入、日志滚动、服务端自身临时文件
	 * 就已经在冒险了，此时缓存必须完全让路。这个值刻意不跟总容量挂钩——
	 * 1&nbsp;GB 的余量在 10&nbsp;GB 盘和 100&nbsp;GB 盘上都是同一个安全含义。
	 */
	private static final long RESERVE_BYTES = 800L * 1024 * 1024;

	/** 缓存最多占用「清空缓存后可用空间」的比例。 */
	private static final double SHARE = 0.25;

	/** 配置了上限时，再多也不能超过这个比例（防止手填一个大数字又把盘写满）。 */
	private static final double CONFIGURED_CAP = 0.60;

	/** 低于此可用空间时降到 96k。 */
	private static final long TIGHT_AT = 3L * 1024 * 1024 * 1024;

	/** 低于此可用空间时降到 64k。 */
	private static final long CRITICAL_AT = 1536L * 1024 * 1024;

	/** 无法探测磁盘（非本地文件系统等）时的保守预算。 */
	private static final long FALLBACK_LIMIT = 1024L * 1024 * 1024;

	/** 预算里分给转码产物的比例，其余给远程原件。 */
	private static final double BAKED_SHARE = 0.75;

	/** 缓存占用量扫描的最小间隔：避免每首歌都遍历一次目录。 */
	private static final long SCAN_INTERVAL_MS = 10_000L;

	/** 淘汰的最小间隔：一次预热可能连转几十首，不必每首扫一遍目录。 */
	private static final long ENFORCE_INTERVAL_MS = 2_000L;

	/** 档位名称与对应 ffmpeg 码率参数，从高到低。 */
	private static final String[] LADDER = {"128k", "96k", "64k"};

	/** 由 {@code stations.json} 顶层 {@code cache_limit_mb} 设置；0 表示自动。 */
	private static volatile long configuredLimitBytes;

	private static volatile long cachedUsedBytes;
	private static volatile long scannedAt;

	/** 各目录上次执行淘汰的时间（按目录分开，见 {@link #enforce} 的说明）。 */
	private static final java.util.Map<Path, Long> lastEnforceAt =
			new java.util.concurrent.ConcurrentHashMap<>();

	private CacheBudget() {
	}

	/**
	 * 设置缓存总上限（MB）。
	 *
	 * @param megabytes 上限；{@code <= 0} 表示「按磁盘自动决定」（推荐）
	 */
	public static void setLimitMb(long megabytes) {
		configuredLimitBytes = megabytes <= 0 ? 0L : megabytes * 1024L * 1024L;
	}

	/** 当前配置的上限（字节）；0 表示自动。 */
	public static long configuredLimitBytes() {
		return configuredLimitBytes;
	}

	/**
	 * 磁盘上还能给缓存用多少（不含已有缓存）。
	 *
	 * <p>探测不到时返回 {@code -1}，调用方按「未知」处理而不是当成 0——
	 * 把未知当成 0 会导致一次把全部缓存删光，那比不淘汰更糟。
	 */
	public static long usableBytes() {
		Path probe = probePath();
		if (probe == null) {
			return -1;
		}
		try {
			FileStore store = Files.getFileStore(probe);
			return store.getUsableSpace();
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("读取磁盘可用空间失败 {}", probe, e);
			return -1;
		}
	}

	/**
	 * 「清空缓存后能有多少空间」——档位判断与预算都基于它。
	 *
	 * <p>见类注释里解释的自我强化问题：用裸可用空间判断会让缓存越大、档位越低。
	 */
	public static long headroomBytes() {
		long usable = usableBytes();
		if (usable < 0) {
			return -1;
		}
		return usable + usedBytes();
	}

	/** 缓存当前占用的总字节数（两个目录之和，结果缓存 10 秒）。 */
	public static long usedBytes() {
		long now = System.currentTimeMillis();
		if (now - scannedAt < SCAN_INTERVAL_MS) {
			return cachedUsedBytes;
		}
		scannedAt = now;
		long sum = dirSize(RadioStationRegistry.cacheDir());
		cachedUsedBytes = sum;
		return sum;
	}

	/**
	 * 缓存总预算（字节）。
	 *
	 * <p>没有配置时取 {@code headroom × SHARE}；配置了就以配置为准，
	 * 但仍受 {@code headroom × CONFIGURED_CAP} 封顶——服主手填的 MB 数
	 * 不该成为「把盘写满」的许可证。
	 */
	public static long limitBytes() {
		long headroom = headroomBytes();
		if (headroom < 0) {
			return configuredLimitBytes > 0 ? configuredLimitBytes : FALLBACK_LIMIT;
		}
		long auto = (long) (headroom * SHARE);
		if (configuredLimitBytes <= 0) {
			return auto;
		}
		return Math.min(configuredLimitBytes, (long) (headroom * CONFIGURED_CAP));
	}

	/** 转码产物（{@code cache/baked}）的预算份额。 */
	public static long bakedBudget() {
		return (long) (limitBytes() * BAKED_SHARE);
	}

	/** 远程原件（{@code cache/remote}）的预算份额。 */
	public static long remoteBudget() {
		return limitBytes() - bakedBudget();
	}

	/** 当前磁盘压力档位。 */
	public static Pressure pressure() {
		long headroom = headroomBytes();
		if (headroom < 0) {
			return Pressure.OK;
		}
		if (headroom < RESERVE_BYTES) {
			return Pressure.EXHAUSTED;
		}
		if (headroom < CRITICAL_AT) {
			return Pressure.CRITICAL;
		}
		if (headroom < TIGHT_AT) {
			return Pressure.TIGHT;
		}
		return Pressure.OK;
	}

	/**
	 * 当前应当使用的转码码率（如 {@code 128k}）。
	 *
	 * <p>空间耗尽时仍返回最低档而不是拒绝转码：此时不该新增文件（由
	 * {@link #writable()} 拦住），但已有缓存按最低档重算没有意义，
	 * 给一个确定值能让缓存键保持稳定。
	 */
	public static String bitrate() {
		switch (pressure()) {
			case EXHAUSTED:
			case CRITICAL:
				return LADDER[2];
			case TIGHT:
				return LADDER[1];
			default:
				return LADDER[0];
		}
	}

	/** 所有档位，从高到低（用于命中时逐档回溯）。 */
	public static String[] ladder() {
		return LADDER.clone();
	}

	/**
	 * 现在还能不能写新缓存。
	 *
	 * <p>磁盘余量低于 {@link #RESERVE_BYTES} 时返回 {@code false}：
	 * 此时播放仍然照常（已缓存的内容直接用，未缓存的走在线播放），
	 * 只是不再往盘上添东西。
	 */
	public static boolean writable() {
		return pressure() != Pressure.EXHAUSTED;
	}

	/**
	 * 磁盘是否放得下「再写 {@code bytes} 字节」。
	 *
	 * <p>{@link #writable()} 回答的是「现在能不能写」，这个回答的是
	 * 「这一笔具体的写入会不会把余量压到安全线以下」。
	 * 下载网络音频时用得上：余量 900&nbsp;MB 看着能写，
	 * 但这个文件本身就有 300&nbsp;MB，写下去余量只剩 600&nbsp;MB，就该拒。
	 *
	 * <p>探测不到磁盘时一律放行（宁可写，也不要因为读不到信息就拒绝播放）。
	 */
	public static boolean canFit(long bytes) {
		if (bytes <= 0) {
			return true;
		}
		long usable = usableBytes();
		if (usable < 0) {
			return true;
		}
		return usable - bytes >= RESERVE_BYTES;
	}

	/**
	 * 刷新某个缓存文件的「最后访问时间」。
	 *
	 * <p>把 mtime 当成 LRU 时间戳，见类注释。失败时静默跳过——
	 * 只读挂载、权限不足都会抛异常，但这只影响淘汰顺序，不影响播放。
	 */
	public static void touch(Path file) {
		if (file == null) {
			return;
		}
		try {
			Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
		} catch (IOException | UnsupportedOperationException ignored) {
			// 仅影响淘汰顺序，不值得打扰服主
		}
	}

	/**
	 * 只在文件确实位于缓存目录内时刷新访问时间。
	 *
	 * <h2>为什么必须区分「在缓存里」和「不在缓存里」</h2>
	 * 播放层拿到的路径有两种来源：缓存里的转码产物/远程原件，
	 * 以及 {@code audio/} 下服主自己放的源文件。对后者调 touch
	 * 会改动<b>服主自己的文件</b>的修改时间——那是他们用来判断
	 * 「这个文件是不是刚换过」的依据，不该被我们动。
	 *
	 * <h2>为什么调用点必须是「真正开始播放」而不是「查找产物」</h2>
	 * 查找（{@code mp3For}）在构造播放时间轴时会对<b>全部</b>曲目调用一遍。
	 * 如果在那里 touch，一轮解析下来所有缓存的 mtime 都变成「刚刚」，
	 * 淘汰就再也分不出新旧——LRU 直接退化成随机删除。
	 * 所以刷新只发生在 {@code AudioStreamManager.openTrack}，即真正开播的那一刻。
	 */
	public static void touchIfCached(Path file) {
		if (file == null) {
			return;
		}
		Path cache = RadioStationRegistry.cacheDir();
		if (cache == null) {
			return;
		}
		try {
			Path abs = file.toAbsolutePath().normalize();
			if (!abs.startsWith(cache.toAbsolutePath().normalize())) {
				return;
			}
			touch(abs);
		} catch (RuntimeException ignored) {
			// 路径无法规范化（极少见）：跳过，不影响播放
		}
	}

	/**
	 * 把目录压到预算以内，按 mtime 从旧到新删。
	 *
	 * <p>{@code keep} 命中的文件不删（用于保护正在播放/正在转码的目标）。
	 *
	 * <p>只有超过 {@link #ENFORCE_INTERVAL_MS} 才真正执行：一次启动预热会连续转几十首，
	 * 每首扫一遍目录既没必要也浪费 IO。<b>节流按目录分别计算</b>——
	 * 用一个全局时间戳的话，baked 刚压过就会把紧随其后的 remote 也挡掉。
	 *
	 * @param dir    要压缩的目录
	 * @param budget 该目录的预算（字节）
	 * @param keep   保护判定；可为 {@code null}
	 * @return 实际删除的字节数
	 */
	public static long enforce(Path dir, long budget, Predicate<Path> keep) {
		return enforce(dir, budget, keep, false);
	}

	/**
	 * 同 {@link #enforce(Path, long, Predicate)}，但可强制跳过节流。
	 *
	 * <p>用于启动/重载这类「必须立刻把上一次运行的残留压回预算」的场合，
	 * 否则第一次推送刚压完、第二次推送就被节流跳过，超额的缓存会一直留到下次重启。
	 */
	public static long enforce(Path dir, long budget, Predicate<Path> keep, boolean force) {
		if (dir == null || budget <= 0 || !Files.isDirectory(dir)) {
			return 0L;
		}
		long now = System.currentTimeMillis();
		if (!force) {
			Long last = lastEnforceAt.get(dir);
			if (last != null && now - last < ENFORCE_INTERVAL_MS) {
				return 0L;
			}
		}
		lastEnforceAt.put(dir, now);

		List<Entry> files = new ArrayList<>();
		long total = 0L;
		try (Stream<Path> walk = Files.walk(dir, 2)) {
			for (Path p : (Iterable<Path>) walk.filter(Files::isRegularFile)::iterator) {
				long size;
				long mtime;
				try {
					size = Files.size(p);
					mtime = Files.getLastModifiedTime(p).toMillis();
				} catch (IOException e) {
					// 正在被删除/移动：跳过，下一轮再看
					continue;
				}
				total += size;
				files.add(new Entry(p, size, mtime));
			}
		} catch (IOException e) {
			SmileSRadio.LOGGER.warn("扫描缓存目录失败 {}", dir, e);
			return 0L;
		}

		if (total <= budget) {
			return 0L;
		}

		files.sort(Comparator.comparingLong(Entry::mtime));

		long freed = 0L;
		int removed = 0;
		for (Entry e : files) {
			if (total <= budget) {
				break;
			}
			if (keep != null && keep.test(e.path())) {
				continue;
			}
			try {
				long size = e.size();
				Path proof = proofOf(e.path());
				// 只有真正删掉了才计入释放量。校验包可能在处理同名音频时已被连带删除，
				// 此时 deleteIfExists 返回 false——若照样累加，日志里的释放量会虚高，
				// 看起来「删了很多」实际没有。
				if (Files.deleteIfExists(e.path())) {
					total -= size;
					freed += size;
					removed++;
				}
				// 远程缓存是「音频 + .proof 校验包」成对的，只删音频会留下一堆孤儿校验包
				if (!proof.equals(e.path())) {
					Files.deleteIfExists(proof);
				}
			} catch (IOException ex) {
				// 正在被播放线程读（Windows 上会锁文件）：留到下一轮
				SmileSRadio.LOGGER.debug("删除缓存文件失败 {}", e.path(), ex);
			}
		}

		if (removed > 0) {
			scannedAt = 0L; // 让 usedBytes() 下次重新统计
			SmileSRadio.LOGGER.info("缓存超出预算（{}/{} MB），已淘汰 {} 个最旧文件，释放 {} MB",
					total / 1024 / 1024, budget / 1024 / 1024, removed, freed / 1024 / 1024);
		}
		return freed;
	}

	/**
	 * 按当前预算压缩转码产物目录。
	 *
	 * @param dir  通常是 {@code AudioTranscoder.bakedDir()}
	 * @param keep 保护判定
	 */
	public static long enforceBaked(Path dir, Predicate<Path> keep) {
		return enforce(dir, bakedBudget(), keep);
	}

	/** 按当前预算压缩远程原件目录。 */
	public static long enforceRemote(Path dir, Predicate<Path> keep) {
		return enforce(dir, remoteBudget(), keep);
	}

	/** 当前档位的一句话描述，用于日志。 */
	public static String describe() {
		long usable = usableBytes();
		long limit = limitBytes();
		return String.format("%s / %s码率 / 预算 %d MB / 已用 %d MB / 磁盘可用 %s",
				pressure(), bitrate(), limit / 1024 / 1024, usedBytes() / 1024 / 1024,
				usable < 0 ? "未知" : (usable / 1024 / 1024) + " MB");
	}

	// ---------------------------------------------------------------- 内部实现

	/** 探测磁盘剩余空间用的路径：缓存目录本身。 */
	private static Path probePath() {
		Path cache = RadioStationRegistry.cacheDir();
		if (cache != null) {
			return cache;
		}
		return RadioStationRegistry.baseDir();
	}

	/** 目录内所有普通文件的总字节数。 */
	private static long dirSize(Path dir) {
		if (dir == null || !Files.isDirectory(dir)) {
			return 0L;
		}
		long[] sum = {0L};
		try (Stream<Path> walk = Files.walk(dir, 2)) {
			walk.filter(Files::isRegularFile).forEach(p -> {
				try {
					sum[0] += Files.size(p);
				} catch (IOException ignored) {
					// 文件在遍历时消失，忽略
				}
			});
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("统计缓存目录大小失败 {}", dir, e);
		}
		return sum[0];
	}

	/** 远程音频对应的校验包路径（{@code <id>.<ext>} → {@code <id>.proof}）。 */
	private static Path proofOf(Path audio) {
		if (audio == null || audio.getFileName() == null) {
			return audio;
		}
		String name = audio.getFileName().toString();
		int dot = name.lastIndexOf('.');
		String stem = dot > 0 ? name.substring(0, dot) : name;
		return audio.resolveSibling(stem + ".proof");
	}

	/** 淘汰时用的文件快照。 */
	private record Entry(Path path, long size, long mtime) {
	}
}
