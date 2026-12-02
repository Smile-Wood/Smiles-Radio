package radiosmile.radio;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import radiosmile.DebugMode;
import radiosmile.SmileSRadio;
import radiosmile.net.http.HttpAudioConfig;

/**
 * 服务端电台配置的加载、校验与临时文件（拼接音频）缓存管理。
 *
 * <p>目录布局（位于世界存档目录下 {@code serverconfig/radio-smile/}）：
 * <pre>
 *   stations.json     电台列表（服务端广播）
 *   audio/            原始音频文件（file 字段指向这里）
 *   icons/            图标文件（icon 字段指向这里）
 *   cache/            拼接后的临时音频与校验清单
 * </pre>
 *
 * <p>服务端启动或重载时：若 cache 存在则校验各 station 的 file 哈希；只有变化时才重新生成。
 * 无论是否重新生成，都会把播放计时基准（{@link #startEpochMillis}）重置为当前时刻，
 * 从而保证所有客户端用同一个基准计算播放偏移。
 */
public final class RadioStationRegistry {
	/**
	 * 配置文件写出用的 Gson。
	 *
	 * <p><b>必须关闭 HTML 转义</b>（{@code disableHtmlEscaping}）：默认实现会把
	 * {@code =}、{@code <}、{@code >}、{@code &} 转成 {@code =} 之类的转义序列，
	 * 于是配置文件里出现 {@code mode=block} 这种东西——
	 * 人能读但完全没法一眼看懂，而这正是我们写"说明"字段要避免的。
	 */
	private static final Gson GSON = new GsonBuilder()
			.setPrettyPrinting()
			.disableHtmlEscaping()
			.create();
	private static final String INDEX_NAME = "stations.json";
	private static final String CACHE_MANIFEST = "manifest.json";
	/** 示例配置文件名：永远不被加载，仅作为格式参考；文件名不以 .json 结尾以外无特殊含义。 */
	/**
	 * 示例条目的保留 id：id 等于该值的条目永远不会被加载、也不会参与哈希校验。
	 * 服主可以放心把示例留在 stations.json 里作为格式参考，改掉 id 即正式生效。
	 */
	public static final String EXAMPLE_ID = "example";
	/** 示例音频 / 图标所在目录名，会被哈希与加载流程整体排除。 */
	private static final String EXAMPLE_ASSETS_DIR = "example";
	/** 顶层频道列表的键名。写进用户文件，故用英文、不翻译。 */
	private static final String STATIONS_KEY = "stations";
	/** 顶层 {@code stations} 的说明文字键名（下划线开头 = 给人看的注释，不会被当成配置读）。 */
	private static final String DESC_STATIONS_KEY = "_说明_stations";
	/**
	 * 顶层 {@code stations} 的说明文字。
	 *
	 * <p>提成常量是因为 {@link #writeDefaultIndex}（整份新建）与
	 * {@link #addDefaultStations}（加载时补缺失）要写同一段话：
	 * 这两条路径对用户是同一件事，分散成两份字面量迟早会不一致。
	 */
	private static final String DESC_STATIONS =
		"电台列表：每个元素是一个频道，至少要有 id（频道标识，同一文件内不能重复）"
		+ "与 file（audio/ 下的文件名、子目录、.txt 播放列表，或 http 直播地址）。"
		+ "mode 决定播放方式：block/false/0 单曲循环，sequence/loop/true/1 按列表顺序循环，"
		+ "random 随机播放（各客户端听到的顺序一致）；rate 只影响列表右侧显示的频率档位。"
		+ "id 为 " + EXAMPLE_ID + " 的条目只是示范、不会被加载，把 id 改成别的名字即正式生效";
	/** 正常补齐缺失键时的备份后缀：原文件复制成 {@code stations.json.bak}。 */
	private static final String BACKUP_SUFFIX = ".bak";
	/** 顶层整份文件无法解析时的备份后缀：{@code stations.json.broken.bak}。 */
	private static final String BROKEN_BACKUP_SUFFIX = ".broken.bak";

	private static volatile List<RadioStation> stations = List.of();
	private static volatile Map<String, String> fileHashes = Map.of();

	/**
	 * <b>配置校验失败的频道 id</b>：有配置条目，但音频/文件不可用。
	 *
	 * <h2>为什么要把"配置失败"与"没配置"分开</h2>
	 * 用户要求两句截然不同的处理：
	 * <ol>
	 *   <li><b>配置失败就不显示这个频道</b>——它根本不该出现在选台列表里，
	 *       玩家没法选一个注定放不出来的台；</li>
	 *   <li>但<b>已经配置好、被重载搞坏</b>的频道（以及完全不存在的未知频道）
	 *       要<b>持续噪音 + 显示 NOSIGNAL</b>——因为玩家的收音机方块上
	 *       还记着那个频道 id，不能让他面对一块"什么都不显示"的死方块。</li>
	 * </ol>
	 *
	 * <p>判据的差别就在这：<b>列表要不要展示</b>用「配置是否有效」；
	 * <b>方块要不要报警</b>用「该方块记的频道能否播出来」。
	 */
	private static volatile java.util.Set<String> invalidStationIds = java.util.Set.of();

	/** 配置校验失败（音频不可用）的频道 id 集合（不可变快照）。 */
	public static java.util.Set<String> invalidStationIds() {
		return invalidStationIds;
	}
	/** 播放计时基准：所有客户端用它计算「当前应播放到第几毫秒」。 */
	private static volatile long startEpochMillis = System.currentTimeMillis();
	private static Path baseDir;

	private RadioStationRegistry() {
	}

	public static List<RadioStation> stations() {
		return stations;
	}

	/**
	 * 把一个「远程文件频道」<b>就地换成本地缓存文件</b>。
	 *
	 * <h2>为什么要改 {@code file} 字段，而不是加一个「远程文件」标志</h2>
	 * 播放层判断「这个频道怎么播」的<b>唯一</b>依据是 {@link RadioStation#isStreaming()}
	 * （客户端也一样，见 {@code AutoSubscriber}）。换成 http 地址以外的路径后，
	 * 时间轴、定位、循环、增益、播放列表全部自动走本地那条成熟路径，
	 * <b>不需要给每个模块都加一个「其实它是文件」的分支</b>。
	 * 多一个标志位就等于多出十几处可能漏判的地方。
	 *
	 * <p>只在「地址没变」时换代：服主可能在下载期间把地址改了，
	 * 那种情况下旧结论对新地址无效，宁可等下一轮重新判定。
	 *
	 * @param stationId 频道 id
	 * @param url       判定时用的远程地址（必须与当前配置一致）
	 * @param localFile 已经可播的本地 MP3
	 * @return 是否真的换代了
	 */
	public static synchronized boolean promoteRemoteFile(String stationId, String url, Path localFile) {
		if (stationId == null || url == null || localFile == null || !Files.isRegularFile(localFile)) {
			return false;
		}
		List<RadioStation> current = stations;
		List<RadioStation> next = new ArrayList<>(current.size());
		boolean changed = false;
		for (RadioStation station : current) {
			if (!changed && stationId.equals(station.id()) && url.equals(station.file())) {
				next.add(new RadioStation(station.id(), station.name(), station.icon(),
						localFile.toAbsolutePath().normalize().toString(),
						station.mode(), station.seed(), station.rate()));
				changed = true;
			} else {
				next.add(station);
			}
		}
		if (!changed) {
			return false;
		}
		stations = java.util.Collections.unmodifiableList(next);
		// 时间轴按「曲目文件」缓存：换了文件必须让它失效，否则新订阅仍按旧路径算位置
		PlaylistTimeline.clearCacheFor(stationId);
		return true;
	}

	public static long startEpochMillis() {
		return startEpochMillis;
	}

	/**
	 * 频道级的额外播放偏移（毫秒）。
	 *
	 * <p>由 {@code /radio play <频道> <序号>} 设定：把该频道「此刻该播到哪」整体挪一段，
	 * 于是这个频道的所有听众同时跳到目标曲目开头，其他频道不受影响。
	 * 重载配置时清空——那时计时基准也会重置，旧偏移没有意义。
	 */
	private static final Map<String, Long> stationShifts = new java.util.concurrent.ConcurrentHashMap<>();

	/**
	 * 重载瞬间各频道「正在播」的曲目。
	 *
	 * <p>重建时间轴时要避开它，否则重载后第一首还是刚才那首。
	 * 取值在 {@link #load} 清缓存之前抓取，只在下次构建时间轴时使用。
	 */
	private static final Map<String, Path> headsBeforeReload = new java.util.concurrent.ConcurrentHashMap<>();

	/** 取某频道的额外播放偏移（毫秒），未设定时为 0。 */
	public static long stationShiftMillis(String stationId) {
		Long shift = stationId == null ? null : stationShifts.get(stationId);
		return shift == null ? 0L : shift;
	}

	/** 设定某频道的额外播放偏移（毫秒）。 */
	public static void setStationShiftMillis(String stationId, long millis) {
		if (stationId != null) {
			stationShifts.put(stationId, millis);
		}
	}

	/** 清空所有频道的额外播放偏移。 */
	public static void clearStationShifts() {
		stationShifts.clear();
	}

	/**
	 * 只刷新一个频道（{@code /radio reload <频道>}）。
	 *
	 * <p>与 {@link #load} 的区别：<b>不动计时基准、不清其他频道的缓存</b>。
	 * 因此其他频道正在播的内容完全不受影响，只有目标频道的订阅会被重建
	 * （重建由 {@code AudioStreamManager.rebuildStation} 完成）。
	 *
	 * <p>做三件事：记住它此刻播的是哪首（新时间轴要避让）、清掉它自己的
	 * 时间轴缓存（这样曲目列表变化会立刻生效）、清掉偏移（回到统一基准）。
	 *
	 * @param stationId 目标频道 id
	 * @return 该频道是否存在
	 */
	public static synchronized boolean reloadStation(String stationId) {
		RadioStation target = null;
		for (RadioStation station : stations) {
			if (station.id().equals(stationId)) {
				target = station;
				break;
			}
		}
		if (target == null) {
			return false;
		}
		long elapsed = Math.max(0L, System.currentTimeMillis() - startEpochMillis);
		headsBeforeReload.clear();
		captureHead(target, elapsed);
		// txt 重定向列表可能被改过，一并清掉；它按内容哈希缓存，重算成本很低。
		TxtPlaylist.clearCache();
		PlaylistTimeline.clearCacheFor(stationId);
		stationShifts.remove(stationId);
		SmileSRadio.LOGGER.info("频道 {}：已单独刷新（计时基准不变）", stationId);
		return true;
	}

	/** 重载瞬间该频道正在播的曲目（实际推流的 MP3），没有则为 {@code null}。 */
	public static Path headBeforeReload(String stationId) {
		return stationId == null ? null : headsBeforeReload.get(stationId);
	}

	/** 配置根目录名。 */
	private static final String CONFIG_DIR_NAME = "radio-smile";

	public static Path baseDir() {
		return baseDir;
	}

	/**
	 * 解析配置文件根目录：{@code <游戏根目录>/config/radio-smile/}。
	 *
	 * <p>用 Fabric 的 {@code getConfigDir()} 而不是自己拼 `.`：
	 * 专用服务器与开发环境的"根目录"不同（{@code run/} vs 服务器目录），
	 * Fabric 已经帮我们处理了。
	 */
	private static Path resolveConfigRoot() {
		return net.fabricmc.loader.api.FabricLoader.getInstance()
				.getConfigDir().resolve(CONFIG_DIR_NAME);
	}

	/**
	 * 把旧位置（存档内 {@code serverconfig/radio-smile/}）的配置迁移到新的全局位置。
	 *
	 * <p>只在<b>新位置还没有 stations.json</b> 且旧位置存在时执行，
	 * 因此不会覆盖服主已经在新位置改好的配置。
	 *
	 * <p>迁移是<b>整棵目录复制</b>（含 audio/ icons/），因为配置文件里的
	 * {@code file}/{@code icon} 都是相对路径，只搬 json 会让它们全部失效。
	 */
	private static void migrateFromWorldIfNeeded(Path worldRoot) {
		if (worldRoot == null) {
			return;
		}
		Path oldDir = worldRoot.resolve("serverconfig").resolve(CONFIG_DIR_NAME);
		Path oldIndex = oldDir.resolve(INDEX_NAME);
		Path newIndex = baseDir.resolve(INDEX_NAME);
		if (Files.exists(newIndex) || !Files.exists(oldIndex)) {
			// 新位置已有配置（不覆盖），或旧位置根本没有（无需迁移）
			return;
		}
		try {
			Files.walkFileTree(oldDir, new java.nio.file.SimpleFileVisitor<Path>() {
				@Override
				public java.nio.file.FileVisitResult visitFile(Path file,
						java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
					Path target = baseDir.resolve(oldDir.relativize(file).toString());
					Files.createDirectories(target.getParent());
					Files.copy(file, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
					return java.nio.file.FileVisitResult.CONTINUE;
				}
			});
			SmileSRadio.LOGGER.info("电台配置已从旧位置迁移到全局 config：{} -> {}", oldDir, baseDir);
		} catch (IOException e) {
			SmileSRadio.LOGGER.warn("电台配置迁移失败（旧位置 {}），请手动搬移到 {}", oldDir, baseDir, e);
		}
	}

	public static Path audioDir() {
		return baseDir == null ? null : baseDir.resolve("audio");
	}

	public static Path iconDir() {
		return baseDir == null ? null : baseDir.resolve("icons");
	}

	public static Path cacheDir() {
		return baseDir == null ? null : baseDir.resolve("cache");
	}

	/**
	 * 加载 / 重载电台配置。服务端启动与 /reload 都走这里。
	 *
	 * <h2>配置位置已从「存档内」迁到「全局 config 下」</h2>
	 * 早期路径是 {@code <世界存档>/serverconfig/radio-smile/}——按<b>存档</b>隔离。
	 * 那带来两个实际麻烦：
	 * <ol>
	 *   <li>换存档、开新世界就要把音频和配置重配一遍（几十 MB 的文件复制）；</li>
	 *   <li>服务端开多个存档/多世界时，每个存档各有一份，改了一处别处不同步。</li>
	 * </ol>
	 * 现在统一放到 {@code <游戏根目录>/config/radio-smile/}（全局唯一），
	 * 与客户端的 {@code config/radio-smile-client.json} 同级，服主只需维护一份。
	 *
	 * <p><b>旧位置会自动迁移</b>：若新位置还没有配置、而旧存档里有，
	 * 首次加载时把整棵目录搬过来（见 {@link #migrateFromWorldIfNeeded}），
	 * 服主无需手动搬文件。
	 *
	 * @param worldRoot 世界存档根目录（仅用于旧位置迁移，不再作为配置主目录）
	 */
	public static synchronized void load(Path worldRoot) {
		baseDir = resolveConfigRoot();
		try {
			Files.createDirectories(baseDir);
			Files.createDirectories(audioDir());
			Files.createDirectories(iconDir());
			Files.createDirectories(cacheDir());
		} catch (IOException e) {
			SmileSRadio.LOGGER.error("无法创建电台目录 {}", baseDir, e);
			return;
		}
		// 旧位置（存档内 serverconfig）→ 新位置，只在"新位置还没有配置"时搬
		migrateFromWorldIfNeeded(worldRoot);

		// 配置重载：清掉各层缓存，保证内容变更立即生效。
		// PlaylistTimeline 也要清：它固化了「起点轮次随机偏移」，
		// 复用旧实例会导致重载后打乱模式的第一首仍然是同一首。
		// 顺序很重要：必须在清缓存<b>之前</b>抓取「此刻正在播哪首」，
		// 新时间轴据此避开它（否则重载后第一首还是刚才那首）。
		captureHeadsBeforeReload();
		TxtPlaylist.clearCache();
		radiosmile.radio.PlaylistTimeline.clearCache();
		clearStationShifts();
		clearIconCache();
		// 响度增益缓存也要清：目标电平可能改了，且曲目集合可能变了。
		// 磁盘上的实测元数据保留——它只跟文件内容有关，与配置无关。
		LoudnessNormalizer.clearCache();

		List<RadioStation> all = readIndex();
		// <b>加载时即校验</b>：把"配置了但放不出来"的频道挑出来。
		//
		// 用户要求「配置失败就不显示这个频道」——所以无效条目<b>不进入 stations</b>，
		// 客户端列表里根本看不到它；同时把 id 记进 invalidStationIds，
		// 供"方块上还记着它"的场景去报警（持续噪音 + NOSIGNAL）。
		//
		// 注意这里<b>不能</b>把无效频道直接丢掉不管：玩家的收音机方块 NBT 里
		// 可能还存着那个 id，需要在播放/显示层据此判定为未知频道。
		java.util.Set<String> invalid = new java.util.LinkedHashSet<>();
		List<RadioStation> valid = new ArrayList<>();
		for (RadioStation station : all) {
			if (isPlayable(station)) {
				valid.add(station);
			} else {
				invalid.add(station.id());
				SmileSRadio.LOGGER.warn("频道 {} 配置无效，将从列表中隐藏：{}",
						station.id(), station.file());
			}
		}
		invalidStationIds = java.util.Collections.unmodifiableSet(invalid);
		stations = java.util.Collections.unmodifiableList(valid);
		// 图标的磁盘缓存以「频道 + 地址」为归属：频道删了、或 icon 换了地址，
		// 那份缓存就再也不会有人用，这里顺手回收掉，不留垃圾。
		IconLibrary.retain(stations);
		// 每次加载/重载都核对一遍远程图标的内容版本：地址没变、图却换了的情况
		// 只有这样才被发现（客户端在档位够了之后就不再请求了）。
		IconLibrary.verifyRemote(stations);
		rebuildCacheIfChanged();

		// 开局把上一次运行的缓存压回当前预算。
		// 放在 rebuildCacheIfChanged 之后：那一步可能刚好生成/校验了产物，
		// 先让它跑完再统一算账，避免「刚转好的被当成旧文件删掉」。
		// 这里必须绕过 enforce 的节流（force=true），否则两个目录只有第一个会被处理。
		try {
			AudioTranscoder.sweepCache();
			RemoteAudioCache.sweepCache();
		} catch (RuntimeException e) {
			// 缓存清理失败不该拖垮配置加载——缓存是可重建的派生数据，
			// 而配置加载失败会让所有频道消失。
			SmileSRadio.LOGGER.warn("启动时清理缓存失败，本次跳过", e);
		}

		// 每次加载 / 重载都重置播放计时基准
		startEpochMillis = System.currentTimeMillis();
		// 记下本次加载的配置指纹：下次 /radio reload 先做 hash 对比，
		// 结果只用于提示语（「有变化的重载」还是「纯粹重置进度」）。
		lastFingerprint = computeFingerprint();
		SmileSRadio.LOGGER.info("电台配置已加载：{} 个频道（另有 {} 个配置无效已隐藏），计时基准 {}",
				stations.size(), invalid.size(), startEpochMillis);
	}

	/** 后台扫描线程：重载前的 hash 对比与网络校验预热都丢给它，主线程零阻塞。 */
	private static final java.util.concurrent.ExecutorService SCAN_POOL =
			java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
				Thread t = new Thread(r, "radio-reload-scan");
				t.setDaemon(true);
				return t;
			});

	/** 上一次 {@link #load} 完成时的配置指纹（相对路径 -> {@link #quickHash}）。 */
	private static volatile java.util.Map<String, String> lastFingerprint = java.util.Map.of();

	/**
	 * <b>重载前的异步扫描</b>：hash 对比 + 网络校验预热，扫完才回调做正式 reload。
	 *
	 * <p>旧流程把所有扫描都压在命令主线程上：解析 txt 时每条网络地址要发一次
	 * Range 校验（境外源实测约 1 秒/条），几十首的曲库一次 reload 卡好几秒。
	 * 现在拆成两段：
	 * <ol>
	 *   <li><b>异步（本方法）</b>：
	 *     <ul>
	 *       <li><b>hash 对比</b>——遍历配置目录（排除派生缓存），对每个文件算
	 *           {@link #quickHash}（文件头 + 大小，不读整文件），与上次加载的指纹比对。
	 *           结果<b>只用于提示语</b>（告诉服主这次是「有变化的重载」还是
	 *           「纯粹重置进度」），不改变 reload 是否执行；</li>
	 *       <li><b>网络校验预热</b>——把所有 txt 里的网络地址先在后台做一遍
	 *           {@link RemoteAudioCache#cachedFileIfValid(String, boolean)}
	 *           （结果进 VERIFIED 缓存，TTL 10 分钟），正式 reload 主线程上
	 *           的 isPlayable 直接命中缓存，不再等网络。</li>
	 *     </ul></li>
	 *   <li><b>正式 reload（回调，由调用方切回主线程执行）</b>：{@link #load} +
	 *       订阅重建 + 客户端通知——到这里都是快路径了。</li>
	 * </ol>
	 *
	 * <p>正式 reload <b>无论有无变化都执行</b>：计时基准一重置，正在听的订阅
	 * 必须重建才能对齐（只重置基准不重建会让同频道新老听众失步）；
	 * 重建只是重新打开文件，毫秒级，见 {@code RadioCommand#finishReload}。
	 *
	 * @param worldRoot 世界存档根目录（透传给正式 reload）
	 * @param onScanDone 扫描完成回调；参数 {@code changed} = 配置自上次加载后是否有变化。
	 *                   回调在扫描线程上触发，操作游戏状态前请自行切回主线程。
	 */
	public static void beginReloadScan(Path worldRoot, java.util.function.Consumer<Boolean> onScanDone) {
		SCAN_POOL.execute(() -> {
			boolean changed;
			try {
				changed = !computeFingerprint().equals(lastFingerprint);
			} catch (Throwable t) {
				SmileSRadio.LOGGER.warn("重载前扫描失败，按有变化处理", t);
				changed = true;
			}
			try {
				prewarmNetworkVerification();
			} catch (Throwable t) {
				// 预热失败不影响正确性：正式 reload 会自己再做一遍校验
				SmileSRadio.LOGGER.debug("网络校验预热失败（reload 会自行重试）：{}", t.toString());
			}
			onScanDone.accept(changed);
		});
	}

	/**
	 * 当前配置目录的指纹：相对路径 -> {@link #fingerprintHash}。
	 *
	 * <p>排除 {@code cache/}（下载/转码缓存是派生数据，时刻在变，
	 * 它的变化不该触发 reload）；其余文件全部参与——电台列表与全局设置
	 * 都在 {@code stations.json} 里，各频道的 txt、audio/、icons/ 也一并覆盖。
	 * 小文件全量哈希、大文件头部采样，见 {@link #fingerprintHash}。
	 */
	private static java.util.Map<String, String> computeFingerprint() {
		Path root = baseDir;
		if (root == null || !Files.isDirectory(root)) {
			return java.util.Map.of();
		}
		Path cacheRoot = root.resolve("cache").toAbsolutePath().normalize();
		java.util.Map<String, String> out = new java.util.HashMap<>();
		try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
			walk.filter(Files::isRegularFile).forEach(file -> {
				Path abs = file.toAbsolutePath().normalize();
				if (abs.startsWith(cacheRoot)) {
					return;
				}
				String rel = root.toAbsolutePath().relativize(abs).toString();
				out.put(rel, fingerprintHash(file));
			});
		} catch (IOException e) {
			SmileSRadio.LOGGER.warn("扫描配置目录失败：{}", root, e);
		}
		return java.util.Map.copyOf(out);
	}

	/** 小文件全量哈希的大小上限：之上（音频）才退回头部采样。 */
	private static final long FINGERPRINT_FULL_HASH_MAX_BYTES = 8L * 1024 * 1024;

	/**
	 * 重载指纹用的文件哈希：与 {@link #quickHash} 不同，按文件大小分两档。
	 *
	 * <ul>
	 *   <li><b>≤ 8MB（stations.json、txt、图标等）→ 全量哈希</b>。电台列表、
	 *       全局设置这类改动常常是<b>同长度</b>的（换个数值、改个名字），
	 *       只采样头部 64KB 会把 64KB 之后的改动整个漏掉——以偏概全；</li>
	 *   <li><b>&gt; 8MB（音频）→ 头部 64KB + 大小 + 修改时间</b>。曲库动辄
	 *       几个 GB，全量读会把后台扫描拖慢到秒级以上；大小变化 +
	 *       头部变化 + mtime 变化三者都命中不了的情形实际不存在。</li>
	 * </ul>
	 *
	 * <p>不复用 {@link #quickHash} 的原因：它还被转码产物命名、响度归一缓存键
	 * 复用，改哈希口径会让现有缓存键集体失效（全部重转一遍）。
	 */
	private static String fingerprintHash(Path file) {
		try {
			long size = Files.size(file);
			java.security.MessageDigest digest =
					java.security.MessageDigest.getInstance("SHA-256");
			digest.update(java.nio.ByteBuffer.allocate(Long.BYTES).putLong(size).array());
			if (size <= FINGERPRINT_FULL_HASH_MAX_BYTES) {
				try (var in = Files.newInputStream(file)) {
					byte[] buf = new byte[8192];
					int read;
					while ((read = in.read(buf)) > 0) {
						digest.update(buf, 0, read);
					}
				}
			} else {
				digest.update(java.nio.ByteBuffer.allocate(Long.BYTES)
						.putLong(Files.getLastModifiedTime(file).toMillis()).array());
				try (var in = Files.newInputStream(file)) {
					byte[] buf = new byte[HASH_HEAD_BYTES];
					int read = in.readNBytes(buf, 0, buf.length);
					if (read > 0) {
						digest.update(buf, 0, read);
					}
				}
			}
			return HexFormat.of().formatHex(digest.digest());
		} catch (IOException | NoSuchAlgorithmException e) {
			SmileSRadio.LOGGER.error("计算重载指纹失败 {}", file, e);
			return "";
		}
	}

	/**
	 * 网络校验预热：把配置里所有 txt 的网络地址先跑一遍带校验的缓存查询。
	 *
	 * <p>这条查询的实代价是一次 Range 请求（约 1 秒/条），但结果有 10 分钟 TTL
	 * （{@code RemoteAudioCache.VERIFIED}）——后台先跑完，正式 reload 的
	 * {@code isPlayable} 全部命中缓存，主线程上就只剩纯内存计算了。
	 */
	private static void prewarmNetworkVerification() {
		Path root = baseDir;
		if (root == null || !Files.isDirectory(root)) {
			return;
		}
		Path cacheRoot = root.resolve("cache").toAbsolutePath().normalize();
		try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
			walk.filter(Files::isRegularFile)
					.filter(f -> TxtPlaylist.isTxtPlaylist(f))
					.forEach(txt -> {
						Path abs = txt.toAbsolutePath().normalize();
						if (abs.startsWith(cacheRoot)) {
							return;
						}
						for (String url : TxtPlaylist.networkOrder(abs).keySet()) {
							RemoteAudioCache.cachedFileIfValid(url, true);
						}
					});
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("预热扫描 txt 失败：{}", e.toString());
		}
	}

	/**
	 * 记录各频道在重载瞬间正在播的曲目。
	 *
	 * <p>用<b>旧</b>计时基准算位置，并且刻意走 {@link PlaylistTimeline#of} 取缓存实例
	 * （此时缓存还没清），因此不会额外扫一遍时长。
	 * 非播放列表频道、曲池只有一首的频道不需要避让，直接跳过。
	 */
	private static void captureHeadsBeforeReload() {
		headsBeforeReload.clear();
		long elapsed = Math.max(0L, System.currentTimeMillis() - startEpochMillis);
		for (RadioStation station : stations) {
			captureHead(station, elapsed);
		}
	}

	/** 记录单个频道在这一刻正在播的曲目（见 {@link #captureHeadsBeforeReload()}）。 */
	private static void captureHead(RadioStation station, long elapsed) {
		if (station == null || !isPlaylistStation(station)) {
			return;
		}
		List<Path> tracks = resolveTracks(station);
		if (tracks.size() <= 1) {
			return;
		}
		PlaylistTimeline timeline = PlaylistTimeline.of(
				station.id(), tracks, isRandomEffective(station), station.seed(), null);
		if (timeline == null) {
			return;
		}
		int round = timeline.roundOf(elapsed);
		long[] located = timeline.locate(round, timeline.positionInRound(elapsed));
		Path head = timeline.fileAt(round, (int) located[0]);
		if (head != null) {
			headsBeforeReload.put(station.id(), head);
		}
	}

	private static List<RadioStation> readIndex() {
		Path index = baseDir.resolve(INDEX_NAME);
		// 记下「这份文件是不是这一轮刚生成的」：刚生成的默认文件就是按代码里的
		// 键表写的，必然一个键都不缺，因此不必再走一遍 diff
		// （否则每次删配置重启都会白多一个 .bak）。
		boolean justCreated = !Files.exists(index);
		if (justCreated) {
			writeDefaultIndex(index);
		}
		try (Reader reader = Files.newBufferedReader(index, StandardCharsets.UTF_8)) {
			// 注意变量名：下面（同一个 try 块里）还有一个频道列表变量 parsed，
			// 同块同名会编译不过，所以解析结果单独叫 parsedRoot。
			JsonElement parsedRoot = null;
			try {
				parsedRoot = JsonParser.parseReader(reader);
			} catch (RuntimeException e) {
				// 整份文件语法错误（少个逗号、多个括号、编辑器存成半截）。
				// 这里不直接放弃：交给下面 prepareConfig(parsed == null) 走
				// 「备份成 stations.json.broken.bak → 重建默认配置 → 继续加载」，
				// 玩家的频道至少还有一份备份能抄回来，而不是一片空白。
				SmileSRadio.LOGGER.warn("电台配置 {} 语法错误，无法解析：{}", index, e.getMessage());
			}

			// <b>先按代码里的键表把配置补齐，再读字段——顺序是硬要求</b>。
			//
			// 补齐会把这一版新增的顶层键补进 root，下面的 readTopLevel* 与
			// {@link HttpAudioConfig#fromJson} 才读得到它们。反过来写
			// （先读字段、后补齐）的后果是：老配置这一次加载仍然读不到 http_audio，
			// 非得再重启一次才生效——用户看到的现象是「日志说补齐了，
			// 但服务还是没起来」，最难查的那种半生效。
			JsonObject root = prepareConfig(parsedRoot, index, justCreated);

			// <b>顶层非频道字段：ffmpeg 可执行文件路径</b>（频道列表之外，用户要求）。
			//
			// 用途：某些服务器上 ffmpeg 不在 PATH 里（自建容器、精简系统、
			// 多版本共存需要指定某个特定构建），或根本没有安装名就叫 ffmpeg 的程序。
			// 允许在这里写绝对路径，转码预热就会用它。
			//
			// 走到这里 root 一定是对象：老的裸数组格式已经在补齐时被包成
			// {"stations": [...]}，所以下面全部按对象读，不再分两种格式，
			// 也就不会出现「补齐了但字段还是按老分支读」的错位。
			readTopLevelFfmpeg(root);
			readTopLevelTargetLoudness(root);
			readTopLevelCacheLimit(root);
			readTopLevelDownload(root);
			httpAudioConfig = HttpAudioConfig.fromJson(root);

			JsonArray arr = root.getAsJsonArray(STATIONS_KEY);
			if (arr == null) {
				return List.of();
			}
			List<RadioStation> parsed = new ArrayList<>();
			for (JsonElement el : arr) {
				if (!el.isJsonObject()) {
					continue;
				}
				RadioStation station = RadioStation.fromJson(el.getAsJsonObject());
				if (station.id() == null || station.id().isBlank()) {
					continue;
				}
				// 预留 id 的条目视为示例，不加载
				if (isExampleStation(station)) {
					continue;
				}
				parsed.add(station);
			}
			return Collections.unmodifiableList(parsed);
		} catch (Exception e) {
			SmileSRadio.LOGGER.error("读取电台配置失败 {}", index, e);
			return List.of();
		}
	}

	/**
	 * <b>加载前按「代码里的键表」把配置补成可以安全读取的结构，必要时写回文件；幂等。</b>
	 *
	 * <h2>为什么不再记版本号</h2>
	 * 这里曾经有一个写进文件的 {@code configVersion}：加载时按它判断「这份文件是哪一版结构」，
	 * 旧了就补缺失的顶层键。它能工作，但判据在<b>文件里</b>：谁把那个数字改错、抄坏，
	 * 或者从别处拷了一份配置过来，补齐逻辑就整套失灵；而且每新增一个顶层键都得记得
	 * 同时升版本号——忘了就永远补不上，症状还特别安静（读取端一路回退默认值，
	 * 日志看起来一切正常）。
	 *
	 * <p>现在判据只有一条：<b>代码里的键表和文件里的键做一次 diff</b>。缺哪个补哪个，
	 * 一个都不缺就什么也不做。「这份文件是不是最新的」由 diff 结果自己回答
	 * ——<b>幂等 diff 就是判据</b>。新增顶层键时只需要在下面加一行 helper 调用，
	 * 不用记得升任何号，老配置下次启动自动补齐。
	 *
	 * <h2>幂等：第二次加载必须零 IO</h2>
	 * 「已是最新」的定义是<b>本次一个键都没补、也没有做任何格式修复</b>。
	 * 此时本方法在写下任何东西之前就返回：不备份、不写盘、不打汇总 INFO，
	 * 于是正常启动是一次纯读。这是去掉版本号之后「怎么知道不用改」的唯一依据，
	 * 所以下面每个 helper 都必须写成「has 才跳过」——任何一处无条件 add 都会变成
	 * 每次启动都重写一遍用户配置、再多出一个 .bak。
	 *
	 * <h2>只增不改</h2>
	 * 已经存在的键<b>一个字符都不动</b>：用户手填的 ffmpeg 路径、目标电平、缓存上限、
	 * 端口、频道列表全部原样保留，补的只是「文件里还没有」的键。
	 * 老文件里如果还留着上个版本写的 {@code configVersion}，这里同样不去删它
	 * ——同样属于「只增不改」。
	 *
	 * <h2>写前备份</h2>
	 * 有任何改动时先把原文件复制成 {@code stations.json.bak}（重名追加时间戳），
	 * 再写回内存里这份 root。写盘失败只 WARN 并用内存 root 继续读取：
	 * 配置读取绝不能因为「盘只读」这类原因整体失败。
	 *
	 * <h2>格式修复的边界</h2>
	 * 只修<b>没有歧义</b>的两种：
	 * <ul>
	 *   <li>顶层是裸数组（早期格式）→ 包成 {@code {"stations": [...]}}，条目原样搬进去；</li>
	 *   <li>顶层是标量或整份文件语法错误 → 原文件备份成 {@code stations.json.broken.bak}，
	 *       重建默认配置，<b>然后按新文件继续加载</b>（不再返回 null 让频道列表变空）。</li>
	 * </ul>
	 * <b>可能承载用户数据、又存在多种合理改法的，一律只报警不动</b>：
	 * {@code http_audio} 存在但不是对象、{@code stations} 存在但不是数组。
	 * 这两种情况下读取端本来就各自回退默认值（{@link HttpAudioConfig#fromJson}、
	 * {@link #readIndex()}），再打一条 WARN 说明实际类型就够了——改成什么形状应该由人决定，
	 * 模组替人猜一次，猜错就是把人写的数据冲掉。
	 *
	 * <h2>唯一的一个例外：调试环境里新补的 {@code http_audio} 是开着的</h2>
	 * 「只补缺失」如果只是往文件里塞一个 {@code enabled=false} 的小节，
	 * 对本地 Debug 调试的人几乎没有帮助：小节补了、日志也说了，但服务依然不启动，
	 * 现象一模一样。所以留了一个范围极窄的例外，三个条件<b>同时</b>成立才生效：
	 * <ol>
	 *   <li><b>这一节是本次新补的</b>：文件里已有 {@code http_audio}（哪怕 enabled=false）
	 *       就一个字都不动——用户显式写下的选择必须被尊重；</li>
	 *   <li><b>当前 JVM 处于调试环境</b>（{@link DebugMode#verbose()}：挂着 JDWP 调试器，
	 *       或显式 {@code -Dradiosmile.debug=true} / {@code RADIOSMILE_DEBUG=1}）；</li>
	 *   <li><b>只绑本机</b>：写的是 {@code bind=127.0.0.1}（{@link HttpAudioConfig#DEV_BIND}），
	 *       不是 DEFAULT 的 {@code 0.0.0.0}。</li>
	 * </ol>
	 * 正式服不会有人挂着调试器跑，第 2 条根本不成立；就算真有，第 3 条也把监听限制在
	 * 回环地址，局域网里的玩家连不上。<b>暴露面的边界是监听地址，不是开关</b>。
	 *
	 * @param parsed      刚从磁盘解析出来的 JSON 根节点；整份文件语法错误时为 {@code null}
	 * @param index       {@code stations.json} 的绝对路径（备份与写回都针对它）
	 * @param justCreated 本次加载是否刚由 {@link #writeDefaultIndex} 创建
	 *                    （新建的文件就是按下面的键表生成的，必然不缺键，无需 diff）
	 * @return 可以按对象读取的根节点；<b>永远不为 {@code null}</b>
	 */
	private static JsonObject prepareConfig(JsonElement parsed, Path index, boolean justCreated) {
		JsonObject root;
		// 是否做过「格式修复」。它与「补了哪些键」一起构成写盘判据：
		// 只补键不修格式要写盘，只修格式（裸数组）不补键也要写盘。
		boolean repaired = false;
		if (parsed != null && parsed.isJsonObject()) {
			root = parsed.getAsJsonObject();
		} else if (parsed != null && parsed.isJsonArray()) {
			// 早期格式：顶层直接是数组。包成对象后才能承载顶层键；
			// 数组本身原样放回 stations，条目内容一个字节都不改。
			root = new JsonObject();
			root.add(STATIONS_KEY, parsed.getAsJsonArray());
			repaired = true;
			SmileSRadio.LOGGER.info("电台配置 {} 的顶层是数组（早期格式），已包成对象再用（条目一个字段都没动）",
					INDEX_NAME);
		} else {
			// 顶层是标量 / 整份文件语法错误（parsed == null）：它已经不能当配置读了，
			// 但里面可能有人手抄进去的东西，所以先原样备份，再重建默认配置。
			return rebuildBrokenConfig(index);
		}

		if (justCreated) {
			// 刚写出的默认文件就是按下面的键表生成的，必然一个键都不缺：
			// 再走一遍 diff 只会白算。
			return root;
		}

		// <b>键表遍历（只增不改）</b>：每个 helper 内部都是「has 才跳过」。
		// 新增顶层键时在这里加一行即可，不需要任何版本号。
		List<String> patched = new ArrayList<>();
		addDefaultFfmpeg(root, patched);
		addDefaultTargetLoudness(root, patched);
		addDefaultCacheLimit(root, patched);
		addDefaultDownload(root, patched);
		addDefaultStations(root, patched);
		// http_audio 不能套用上面三个 helper 的写法——它没有「单键缺失」这种半残状态可补：
		// {@link HttpAudioConfig#fromJson} 要么整节读到、要么整节回退默认，
		// 所以只有「整节缺失」才需要动手。而 addDefaultJson 是<b>无条件</b>
		// root.add(HTTP_AUDIO 键, 默认对象)：一旦在「已存在」时调用，用户改过的端口、开关、
		// 码率档位会被一次性全部冲掉——这是整条路径上最危险的一行，必须自己判空。
		boolean devHttpAudio = false;
		boolean addedHttpAudio = false;
		JsonElement rawHttpAudio = root.get(HttpAudioConfig.KEY);
		if (rawHttpAudio == null || rawHttpAudio.isJsonNull()) {
			// 只在真的要补的时候才问「是不是调试环境」：正常启动（无缺失）走不到这里，
			// 不会因为 DebugMode 去扫线程列表。
			devHttpAudio = DebugMode.verbose();
			HttpAudioConfig.addDefaultJson(root, devHttpAudio);
			patched.add(HttpAudioConfig.KEY);
			addedHttpAudio = true;
		} else if (!rawHttpAudio.isJsonObject()) {
			// 存在但不是对象（例如手滑写成 "http_audio": false）：<b>不修</b>。
			// 「已经存在的键一个都不覆盖」是硬底线，而这一条恰恰是用户写过内容的键——
			// 哪怕写错了，也该由人来决定改成什么。但它确实会让 fromJson 静默回退 DEFAULT
			// （服务永远不启动），所以必须出声，否则又是一个「日志里看不出问题」的坑。
			// 注意日志文案里不要写相邻的花括号对：SLF4J 会把那一对当占位符吃掉，
			// 于是本该是提示文字的地方变成「（实际是 」这种断句。
			SmileSRadio.LOGGER.warn("{} 里的 {} 存在但不是对象（实际是 {}），已按默认值处理（HTTP 服务关闭）；"
							+ "请把它改成一个 JSON 对象，形如 左花括号 若干字段 右花括号 的小节",
					INDEX_NAME, HttpAudioConfig.KEY, rawHttpAudio.getClass().getSimpleName());
		}

		// <b>幂等判据</b>：一个键都没补、也没有格式修复 → 已是最新，零 IO 直接返回。
		// 正常启动（文件已是当前结构）就是走这一条：不备份、不写盘、不打 INFO。
		if (patched.isEmpty() && !repaired) {
			return root;
		}

		// 有改动才写：先备份再落盘，失败只 WARN 并用内存 root 继续。
		String summary = patched.isEmpty() ? "（无缺键，仅修复顶层格式）" : String.join(", ", patched);
		try {
			// 重名时追加时间戳：同一个文件可能被自动改写多次，
			// 不覆盖上一次的备份，用户永远能回滚到任意一次之前。
			Path backup = backupIndex(index, BACKUP_SUFFIX);
			// 写回的是内存里这个 root：它已经是「原文件全部内容 + 补上的键」，
			// 直接序列化即可，不需要再从磁盘读一次。
			Files.writeString(index, GSON.toJson(root), StandardCharsets.UTF_8);
			SmileSRadio.LOGGER.info("电台配置已按代码里的键表补齐：新增 {}；原文件备份在 {}（已有键一个都没改）",
					summary, backup);
			if (addedHttpAudio && devHttpAudio) {
				// 开发分支也必须说清楚：为什么它自己开了、开的范围有多大（只有本机）、
				// 以及怎么关掉。不解释清楚，用户会以为模组擅自对外开了端口。
				SmileSRadio.LOGGER.info("检测到调试器（或已显式打开调试日志），新补的 http_audio 已按开发默认开启，"
							+ "且只监听 {}:{}；不需要就把它改成 false",
					HttpAudioConfig.DEV_BIND, HttpAudioConfig.DEFAULT_PORT);
			} else if (addedHttpAudio) {
				// 必须 INFO 而不是 DEBUG：用户补齐后最关心的是「那我现在能用了吗」，
				// 而答案是「还不能」——补的只是小节，开关仍然是关的。
				// 开端口等于多一个对外暴露面，模组不替用户做这个决定。
				SmileSRadio.LOGGER.info("HTTP 高质量音频服务仍是关闭状态：本次只补了 http_audio 小节，"
							+ "要用请把 {} 里的 http_audio.enabled 改成 true（开端口是对外暴露面，不替你打开）",
					INDEX_NAME);
			}
		} catch (IOException e) {
			// 写盘失败（只读盘、权限、备份名冲突……）不能让配置加载整体失败：
			// root 已经在内存里补齐了，这一次照常按它解析，下次启动会再试。
			SmileSRadio.LOGGER.warn("电台配置补齐后写盘失败（{}），本次仅在内存里按补齐后的结构解析，下次启动会重试",
					index, e);
		}
		return root;
	}

	/**
	 * 顶层完全没法当配置读时（标量、整份语法错误）的恢复路径：<b>备份原件 → 重建默认配置</b>。
	 *
	 * <p>旧实现在这里返回 {@code null}，调用方随即 {@code return List.of()}——
	 * 于是玩家的频道列表凭空清空，而其实那份文件多半只是顶层格式不对、内容还在。
	 * 现在改成「备份 + 重建 + 按新文件继续」：最坏情况是回到默认配置，
	 * 但原件一定在 {@code stations.json.broken.bak} 里躺着，用户可以自己抄回来。
	 *
	 * @return 重建后的根对象（由 {@link #writeDefaultIndex} 生成，永远非 {@code null}）
	 */
	private static JsonObject rebuildBrokenConfig(Path index) {
		Path backup = null;
		try {
			if (Files.exists(index)) {
				backup = backupIndex(index, BROKEN_BACKUP_SUFFIX);
			}
		} catch (IOException e) {
			// 备份失败也要继续：能重建总比整份读不出来强。但必须说清楚
			// 「原件没备份成功」，否则用户会以为还能回滚。
			SmileSRadio.LOGGER.warn("电台配置 {} 无法解析，且备份失败（{}）；将直接重建默认配置，"
							+ "原文件内容可能已被覆盖", index, e.getMessage());
		}
		if (backup != null) {
			SmileSRadio.LOGGER.warn("电台配置 {} 无法作为配置读取（顶层既不是对象也不是数组），"
							+ "已把原文件备份为 {} 并重建默认配置；"
							+ "如果你在里面手写过频道，请从备份里把 stations 的内容抄回来",
					index, backup);
		}
		return writeDefaultIndex(index);
	}

	/**
	 * 把 {@code index} 复制成同目录下的备份，返回备份路径。
	 *
	 * <p>名字固定（{@code stations.json.bak} 或 {@code stations.json.broken.bak}），
	 * <b>只有重名时才追加时间戳</b>：正常情况用户永远只看到两个确定的文件名，
	 * 不用在一堆带时间戳的 .bak 里猜哪个是补键之前的原样。
	 *
	 * @param suffix 备份后缀（含点），见 {@link #BACKUP_SUFFIX} / {@link #BROKEN_BACKUP_SUFFIX}
	 */
	private static Path backupIndex(Path index, String suffix) throws IOException {
		Path backup = index.resolveSibling(INDEX_NAME + suffix);
		if (Files.exists(backup)) {
			backup = index.resolveSibling(INDEX_NAME + suffix + "-" + System.currentTimeMillis());
		}
		Files.copy(index, backup);
		return backup;
	}

	/**
	 * 逐曲响度归一化的默认目标电平（LUFS）。
	 *
	 * <h2>为什么是 -19：本地对齐网络，网络不动</h2>
	 * 基准取<b>网络电台的实测电平</b>，而不是某段录音的听感。
	 * 2026-11-26 对 {@code FM90.7}（杭州潮流音乐电台，64kbps MP3 直播流）
	 * 抓取真实流做 EBU R128 实测，五段样本：
	 * <b>-19.1 / -19.6 / -18.2 / -18.3 / -19.07 LUFS</b>
	 * （真峰 -9.2 ~ -9.9 dBFS，LRA 1.7~2.2 LU）。电台侧有 AGC + 限幅，
	 * 电平长时间恒定，均值 -18.9、中位 -19.07，取 <b>-19.0</b>。
	 *
	 * <p><b>方向是单向的</b>：网络直播流原样透传，服务端和客户端都不给它乘任何系数；
	 * 要统一的是<b>本地曲目</b>——它们按各自的实测响度衰减到 -19，
	 * 于是切台时本地台和网络台是同一个响度，不会一面震耳一面听不清。
	 *
	 * <p>这取代了更早的 -30（当时拿一段游戏录像的 BGM 做听感基准）。
	 * 那个值对齐的是"游戏 BGM 的音量"，比网络电台低了约 11 dB，
	 * 混在一起听就是"本地台明显偏小"——用户实听后要求改成对齐网络台。
	 *
	 * <p><b>为什么不会把正常曲子放大</b>：只衰减不放大（见
	 * {@link LoudnessNormalizer#gainFor}）。常见母带在 -11 ~ -13 LUFS，
	 * 到 -19 仍是衰减 6~8 dB；只有比 -19 更轻的素材停在原电平——
	 * 这正是用户要的"本身偏轻不用抬"。
	 */
	public static final float DEFAULT_TARGET_LOUDNESS = -19.0F;

	/**
	 * 逐曲响度归一化的目标电平（LUFS），默认 {@link #DEFAULT_TARGET_LOUDNESS}。
	 *
	 * <p>负数才有效；{@code 0}（或正数）表示<b>关闭归一化</b>，此时本地曲目
	 * 原样播放（不做任何压缩）。
	 */
	private static volatile float targetLoudness = DEFAULT_TARGET_LOUDNESS;

	/** 当前 HTTP 音频服务配置；服务端启动时由 {@link #readIndex()} 更新。 */
	private static volatile HttpAudioConfig httpAudioConfig = HttpAudioConfig.DEFAULT;

	public static HttpAudioConfig httpAudio() {
		return httpAudioConfig;
	}

	/** 当前生效的目标电平（LUFS）；{@code >= 0} 表示归一化已关闭。 */
	public static float targetLoudness() {
		return targetLoudness;
	}

	/**
	 * 读取顶层的 {@code targetLoudness}（LUFS，如 {@code -30}；{@code 0} = 关闭）。
	 *
	 * <p>缺失 / 非法都回落到默认值。这是「逐曲归一化」唯一的调节旋钮：
	 * 实测电平存在缓存元数据里，这里只决定<b>要拉到多响</b>。
	 */
	private static void readTopLevelTargetLoudness(JsonObject root) {
		if (!root.has("targetLoudness") || root.get("targetLoudness").isJsonNull()) {
			targetLoudness = DEFAULT_TARGET_LOUDNESS;
			SmileSRadio.LOGGER.info("响度归一化：未配置 targetLoudness，按默认 {} LUFS", DEFAULT_TARGET_LOUDNESS);
			return;
		}
		float raw;
		try {
			raw = root.get("targetLoudness").getAsFloat();
		} catch (Exception e) {
			SmileSRadio.LOGGER.warn("配置项 targetLoudness 不是数字，已按默认 {} 处理：{}",
					DEFAULT_TARGET_LOUDNESS, root.get("targetLoudness"));
			targetLoudness = DEFAULT_TARGET_LOUDNESS;
			return;
		}
		if (Float.isNaN(raw)) {
			targetLoudness = DEFAULT_TARGET_LOUDNESS;
			return;
		}
		if (raw >= 0.0F) {
			targetLoudness = 0.0F;
			SmileSRadio.LOGGER.info("响度归一化已关闭（targetLoudness={}），本地曲目原样播放", raw);
			return;
		}
		// 低于 -70 LUFS 的目标没有意义（人耳听不见），按默认处理
		if (raw < -70.0F) {
			SmileSRadio.LOGGER.warn("配置项 targetLoudness={} 过低，已按默认 {} 处理",
					raw, DEFAULT_TARGET_LOUDNESS);
			targetLoudness = DEFAULT_TARGET_LOUDNESS;
			return;
		}
		targetLoudness = raw;
		SmileSRadio.LOGGER.info("响度归一化：目标 {} LUFS（逐曲按实测电平换算增益）", raw);
	}

	/**
	 * 读取顶层的 {@code cache_limit_mb} 字段（缓存总上限，单位 MB）。
	 *
	 * <h2>为什么默认是「自动」而不是一个固定数字</h2>
	 * 同一个模组会被装在 10&nbsp;GB 的小 VPS 和几百 GB 的独立机上，
	 * 任何写死的数字在另一半机器上都是错的：写 2&nbsp;GB，小盘会被撑爆；
	 * 写 256&nbsp;MB，大盘白白浪费、每天都在重转。
	 *
	 * <p>所以缺省交给 {@link CacheBudget} 按磁盘剩余空间推算，
	 * 这里的字段只在服主明确想「压得更紧」或「放宽一点」时才需要填。
	 *
	 * <p>即使填了，也不会突破「可用空间的一定比例」这个上限——手填的数字
	 * 不该成为把磁盘写满的许可证。
	 */
	private static void readTopLevelCacheLimit(JsonObject root) {
		if (!root.has("cache_limit_mb") || root.get("cache_limit_mb").isJsonNull()) {
			CacheBudget.setLimitMb(0);
			SmileSRadio.LOGGER.info("缓存上限：未配置 cache_limit_mb，按磁盘剩余空间自动决定（{}）",
					CacheBudget.describe());
			return;
		}
		long raw;
		try {
			raw = root.get("cache_limit_mb").getAsLong();
		} catch (Exception e) {
			CacheBudget.setLimitMb(0);
			SmileSRadio.LOGGER.warn("配置项 cache_limit_mb 不是整数，已改为自动决定：{}",
					root.get("cache_limit_mb"));
			return;
		}
		if (raw <= 0) {
			CacheBudget.setLimitMb(0);
			SmileSRadio.LOGGER.info("缓存上限：cache_limit_mb={} 视为自动，按磁盘剩余空间决定（{}）",
					raw, CacheBudget.describe());
			return;
		}
		CacheBudget.setLimitMb(raw);
		SmileSRadio.LOGGER.info("缓存上限：配置 {} MB，实际生效 {}（{}）",
				raw, CacheBudget.limitBytes() / 1024 / 1024, CacheBudget.describe());
	}

	/**
	 * 读取顶层的 {@code ffmpeg} 字段并应用。
	 *
	 * <p>处理三种情况，且都必须有明确日志——转码失败是"猜不出来"的故障：
	 * <ul>
	 *   <li>字段缺失 / 空串 → 用 PATH 里的 ffmpeg（默认行为，不打扰）；</li>
	 *   <li>字段指向的文件存在 → 应用，并记一行 INFO；</li>
	 *   <li>字段指向的文件<b>不存在</b> → 打 WARN 并说明"回退到默认，
	 *       若 PATH 里也没有则转码会失败"，而不是悄悄忽略。</li>
	 * </ul>
	 */
	private static void readTopLevelFfmpeg(JsonObject root) {
		if (!root.has("ffmpeg") || root.get("ffmpeg").isJsonNull()) {
			AudioTranscoder.setFfmpegPath(null);
			return;
		}
		String configured;
		try {
			configured = root.get("ffmpeg").getAsString();
		} catch (Exception e) {
			SmileSRadio.LOGGER.warn("配置项 ffmpeg 不是字符串，已忽略：{}", root.get("ffmpeg"));
			AudioTranscoder.setFfmpegPath(null);
			return;
		}
		if (configured == null || configured.isBlank()) {
			AudioTranscoder.setFfmpegPath(null);
			return;
		}
		configured = configured.trim();
		// 含路径分隔符才当文件校验；裸命令名（如 "ffmpeg"）交给系统去 PATH 找
		boolean looksLikePath = configured.contains("/") || configured.contains("\\");
		if (looksLikePath && !Files.isRegularFile(Path.of(configured))) {
			SmileSRadio.LOGGER.warn(
					"配置的 ffmpeg 路径不存在：{} —— 将回退到 PATH 里的 ffmpeg，"
							+ "若那里也没有则无法转码（非 MP3 频道会被拒绝播放）",
					configured);
			AudioTranscoder.setFfmpegPath(null);
			return;
		}
		AudioTranscoder.setFfmpegPath(configured);
		SmileSRadio.LOGGER.info("已按配置指定 ffmpeg：{}", configured);
	}

/**
	 * 写入默认的 {@code ffmpeg} 顶层小节（新建配置时用）。
	 *
	 * <p>与 {@link #addDefaultFfmpeg(JsonObject, List)} 的区别只是不收集「补了哪些」，
	 * 供首次生成配置的路径调用——那时整份文件都是新的，无所谓"补"。
	 */
	private static void addDefaultFfmpeg(JsonObject root) {
		addDefaultFfmpeg(root, null);
	}

	/**
	 * <b>只在缺失时</b>补上 {@code ffmpeg} 与它的说明（加载时按需补齐用）。
	 *
	 * <p>为什么必须是「has 才跳过」而不是无条件 {@code addProperty}：
	 * 这个方法的一半调用者在加载路径上，而那条路径的核心承诺是
	 * <b>用户已填的值一个都不改</b>。{@code JsonObject.addProperty} 是覆盖语义，
	 * 一旦无条件调用，服主手填的 ffmpeg 绝对路径就会被空串顶掉——
	 * 表现是「配置被补过之后就再也转不了码」，而且没有任何日志提示。
	 *
	 * <p><b>幂等是硬要求</b>：本方法在「文件已经是当前结构」时必须一个字段都不写，
	 * 因为调用方（{@link #prepareConfig}）用「有没有补过键」当作要不要写盘的判据。
	 * 任何一处无条件 {@code add} 都会让正常启动每次都重写一遍用户配置、再多一个 .bak。
	 *
	 * @param added 收集「本次补了哪些键」用于写一条汇总日志；
	 *              传 {@code null} 表示调用方不需要（首次生成配置的路径）
	 */
	private static void addDefaultFfmpeg(JsonObject root, List<String> added) {
		boolean changed = false;
		if (!root.has("ffmpeg")) {
			// 空串 = 用系统 PATH 里的 ffmpeg，绝大多数情况保持默认即可。
			root.addProperty("ffmpeg", "");
			changed = true;
		}
		if (!root.has("_说明_ffmpeg")) {
			root.addProperty("_说明_ffmpeg", "ffmpeg 可执行文件的完整路径。留空则使用系统 PATH 里的 ffmpeg；"
					+ "仅当服务器上 ffmpeg 不在 PATH、或需要指定某个特定版本时才填"
					+ "（例如 C:\\tools\\ffmpeg\\bin\\ffmpeg.exe 或 /usr/local/bin/ffmpeg）");
			// 说明文字同样按「键表里的一项」处理：缺了就补，补了就算一次变更。
			// 否则会出现「内存里补了、文件里没写」的半生效状态——
			// 下一次启动又要再补一遍，而且永远落不了盘。
			changed = true;
		}
		if (changed && added != null) {
			added.add("ffmpeg");
		}
	}

	/** 写入默认的 {@code targetLoudness} 顶层小节（新建配置时用，语义同 {@link #addDefaultFfmpeg}）。 */
	private static void addDefaultTargetLoudness(JsonObject root) {
		addDefaultTargetLoudness(root, null);
	}

	/**
	 * <b>只在缺失时</b>补上 {@code targetLoudness} 与它的说明（加载时按需补齐用，幂等要求同 {@link #addDefaultFfmpeg}）。
	 *
	 * <p>为什么要这么长一段说明写进用户文件：这个键的默认值 -19 有来历
	 * （见 {@link #DEFAULT_TARGET_LOUDNESS} 的注释），但用户打开配置时看不到代码注释，
	 * 只看到一个负数很容易以为写错了而改成 0——那等于关掉归一化，
	 * 于是「本地台明显偏小」的老问题会原样回来。说明写进文件就不会丢。
	 */
	private static void addDefaultTargetLoudness(JsonObject root, List<String> added) {
		boolean changed = false;
		if (!root.has("targetLoudness")) {
			root.addProperty("targetLoudness", DEFAULT_TARGET_LOUDNESS);
			changed = true;
		}
		if (!root.has("_说明_targetLoudness")) {
			root.addProperty("_说明_targetLoudness",
					"逐曲响度归一化的目标电平（LUFS），默认 " + DEFAULT_TARGET_LOUDNESS
							+ "；填 0 或正数表示关闭。"
							+ "开启后服务器会在预热阶段用 ffmpeg 实测每首曲目的响度，"
							+ "结果存进 cache/loudness/（按文件哈希命名），播放时按"
							+ "「目标电平 − 实测电平」自动换算增益下发，"
							+ "多首不同母带的曲子响度就能对齐。"
							+ "实测只在首次预热时做一次，改这个目标值立刻生效、不用重测；"
							+ "要重测某首，删掉 cache/loudness/ 下对应条目再重载配置即可。"
							+ "默认值 -19 是按网络电台的实测电平定的：本地曲目对齐网络电台，"
							+ "网络电台本身原样透传、不做任何处理。"
							+ "只衰减不放大——比目标还轻的曲子保持原电平，不会被抬起来");
			// 缺说明也算一次变更，理由同 {@link #addDefaultFfmpeg}。
			changed = true;
		}
		if (changed && added != null) {
			added.add("targetLoudness");
		}
	}

	/** 写入默认的 {@code cache_limit_mb} 顶层小节（新建配置时用，语义同 {@link #addDefaultFfmpeg}）。 */
	private static void addDefaultCacheLimit(JsonObject root) {
		addDefaultCacheLimit(root, null);
	}

	/**
	 * <b>只在缺失时</b>补上 {@code cache_limit_mb} 与它的说明（加载时按需补齐用，幂等要求同 {@link #addDefaultFfmpeg}）。
	 *
	 * <p>补的值是 {@code 0}（自动），因为 {@link CacheBudget} 会按磁盘剩余空间推算上限：
	 * 写死一个数字在别人的机器上一定不合适（小盘会被撑爆、大盘白白浪费）。
	 */
	private static void addDefaultCacheLimit(JsonObject root, List<String> added) {
		boolean changed = false;
		if (!root.has("cache_limit_mb")) {
			root.addProperty("cache_limit_mb", 0);
			changed = true;
		}
		if (!root.has("_说明_cache_limit_mb")) {
			root.addProperty("_说明_cache_limit_mb",
					"缓存总上限（MB）。填 0 或不填 = 按磁盘剩余空间自动决定，推荐保持 0。"
							+ "自动规则：缓存最多占用「清理缓存后的可用空间」的 25%，"
							+ "并且磁盘余量低于 800MB 时完全停止写入缓存（只在线播放）——"
							+ "避免把磁盘写满导致 Minecraft 写存档失败。"
							+ "空间越紧自动降质转码：128k → 96k → 64k。"
							+ "超出上限的部分按「最后访问时间」从旧到新删除，"
							+ "所以常听的曲子会被保留，久放不播的会先被清掉。"
							+ "手动填一个数值可以压得更紧（例如 300），"
							+ "但实际生效值不会超过可用空间的 60%，填再大也不会写满磁盘");
			// 缺说明也算一次变更，理由同 {@link #addDefaultFfmpeg}。
			changed = true;
		}
		if (changed && added != null) {
			added.add("cache_limit_mb");
		}
	}

	/** 写入默认的下载策略（新建配置时用，语义同 {@link #addDefaultFfmpeg}）。 */
	private static void addDefaultDownload(JsonObject root) {
		addDefaultDownload(root, null);
	}

	/**
	 * <b>只在缺失时</b>补上 {@code max_concurrent_downloads} / {@code fast_download}
	 * 与它们的说明（加载时按需补齐用，幂等要求同 {@link #addDefaultFfmpeg}）。
	 *
	 * <p>为什么这两个键要写进用户文件：它们直接决定「下载会不会把正在播的那条流拖卡」，
	 * 而默认值（5 路、不开快速）只适合带宽中等的机器——
	 * 小水管需要调小，大带宽多曲目列表想更快就需要开快速下载。
	 * 说明写在文件里，服主不必回来翻文档也能判断该不该改。
	 */
	private static void addDefaultDownload(JsonObject root, List<String> added) {
		boolean changed = false;
		if (!root.has("max_concurrent_downloads")) {
			root.addProperty("max_concurrent_downloads", DownloadConfig.DEFAULT_MAX_CONCURRENT);
			changed = true;
		}
		if (!root.has("_说明_max_concurrent_downloads")) {
			root.addProperty("_说明_max_concurrent_downloads",
					"同时下载的网络音频数量上限，默认 " + DownloadConfig.DEFAULT_MAX_CONCURRENT
							+ "（可填 1~" + DownloadConfig.MAX_CONCURRENT_CAP + "）。"
							+ "txt 播放列表里还没缓存的网络条目会在后台按**播放顺序**依次下载："
							+ "先把下一个要播的拉下来，再顺着往后补。"
							+ "并发太多会和正在播放的流抢带宽（听感是「一下载就卡」），"
							+ "上行很小的机器建议调成 2~3；"
							+ "带宽充足、列表几十首的机器可以调到 8~16，预热更快。"
							+ "改完 /radio reload 立即生效，不用重启");
			changed = true;
		}
		if (!root.has("fast_download")) {
			root.addProperty("fast_download", DownloadConfig.DEFAULT_FAST);
			changed = true;
		}
		if (!root.has("_说明_fast_download")) {
			root.addProperty("_说明_fast_download",
					"快速下载：默认 false。开启后把**单个文件**按上面的并发数等分成若干段，"
							+ "用 HTTP Range 并行拉取（需要源站支持 Range，不支持会自动退回单流下载并打一条日志）。"
							+ "代价是**不能边下边播**——分片按偏移写入，必须整首到齐才是完整文件，"
							+ "所以开启后首次播放某首要等它整个下完；关闭时仍然是「下够 512KB 就先开播」。"
							+ "宽带够、更在意「尽快把整个列表补齐」时再打开");
			changed = true;
		}
		if (changed && added != null) {
			added.add("max_concurrent_downloads, fast_download");
		}
	}

	/**
	 * 读取顶层的 {@code max_concurrent_downloads} 与 {@code fast_download} 并应用。
	 *
	 * <p>缺省 / 非法一律回落默认值并说明原因：这两个值直接决定下载并发，
	 * 「静默用了默认」会让服主误以为自己填的值生效了（尤其填了 20 却还是 5 路时）。
	 */
	private static void readTopLevelDownload(JsonObject root) {
		int concurrent = DownloadConfig.DEFAULT_MAX_CONCURRENT;
		if (root.has("max_concurrent_downloads")
				&& !root.get("max_concurrent_downloads").isJsonNull()) {
			try {
				concurrent = root.get("max_concurrent_downloads").getAsInt();
			} catch (Exception e) {
				SmileSRadio.LOGGER.warn("配置项 max_concurrent_downloads 不是整数，已按默认 {} 处理：{}",
						DownloadConfig.DEFAULT_MAX_CONCURRENT, root.get("max_concurrent_downloads"));
				concurrent = DownloadConfig.DEFAULT_MAX_CONCURRENT;
			}
		}
		if (concurrent < 1) {
			SmileSRadio.LOGGER.warn("配置项 max_concurrent_downloads={} 小于 1，已按 1 处理", concurrent);
			concurrent = 1;
		}
		if (concurrent > DownloadConfig.MAX_CONCURRENT_CAP) {
			SmileSRadio.LOGGER.warn("配置项 max_concurrent_downloads={} 超过上限，已按 {} 处理",
					concurrent, DownloadConfig.MAX_CONCURRENT_CAP);
			concurrent = DownloadConfig.MAX_CONCURRENT_CAP;
		}
		DownloadConfig.setMaxConcurrent(concurrent);

		boolean fast = DownloadConfig.DEFAULT_FAST;
		if (root.has("fast_download") && !root.get("fast_download").isJsonNull()) {
			try {
				fast = root.get("fast_download").getAsBoolean();
			} catch (Exception e) {
				SmileSRadio.LOGGER.warn("配置项 fast_download 不是布尔值，已按默认关闭处理：{}",
						root.get("fast_download"));
			}
		}
		DownloadConfig.setFast(fast);

		SmileSRadio.LOGGER.info("网络音频下载：最多 {} 路并发，快速下载（分片并行）{}",
				concurrent, fast
						? (concurrent >= 2 ? "已开启" : "已开启但没有意义——并发数为 1")
						: "关闭");
	}

	/**
	 * <b>只在缺失时</b>补上 {@code stations} 与它的说明（加载时按需补齐用，幂等要求同 {@link #addDefaultFfmpeg}）。
	 *
	 * <p>补的是<b>空数组</b>，不是示例条目：这份文件是用户的，往里塞五条
	 * {@code example} 频道会让他打开配置时以为模组给自己加了几个假台
	 * （虽然保留 id 的条目根本不会被加载）。示例只在「文件本就不存在、
	 * 整份由模组生成」时写（见 {@link #writeDefaultIndex}）——
	 * 那是模组的地盘，用户本来就没写过东西。
	 *
	 * <p>{@code "stations": null} 也算缺失：它和「键不存在」在读端完全是同一个结果
	 * （列表为空），但 null 是一个明显没写完的状态，包成空数组没有歧义。
	 */
	private static void addDefaultStations(JsonObject root, List<String> added) {
		boolean changed = false;
		if (!root.has(STATIONS_KEY) || root.get(STATIONS_KEY).isJsonNull()) {
			root.add(STATIONS_KEY, new JsonArray());
			changed = true;
		} else if (!root.get(STATIONS_KEY).isJsonArray()) {
			// 存在但不是数组（例如手滑写成 "stations": {...}）：<b>不修</b>，只出声。
			// 与 http_audio 同理：这是用户写过内容的键，改成什么形状该由人决定。
			// 读端本来就会因为取不到数组而返回空列表，这里补一条 WARN 让人知道为什么是空的。
			SmileSRadio.LOGGER.warn("{} 里的 {} 存在但不是数组（实际是 {}），已按空列表处理；"
					+ "请把它改成一个 JSON 数组，每个元素是一个频道对象",
					INDEX_NAME, STATIONS_KEY, root.get(STATIONS_KEY).getClass().getSimpleName());
		}
		if (!root.has(DESC_STATIONS_KEY)) {
			root.addProperty(DESC_STATIONS_KEY, DESC_STATIONS);
			changed = true;
		}
		if (changed && added != null) {
			added.add(STATIONS_KEY);
		}
	}

	/**
	 * 自动创建配置文件 {@code stations.json}，并在其中放入示例条目。
	 *
	 * <p>示例条目的 {@code id} 使用保留值 {@link #EXAMPLE_ID}（即 {@code example}）。
	 * 加载时会跳过所有 id 为 {@code example} 的条目，因此示例：
	 * <ul>
	 *   <li>不会出现在游戏内的电台列表中</li>
	 *   <li>不会被扫描音频哈希，不会产生「文件不存在」噪声警告</li>
	 * </ul>
	 * 服主只需把示例的 id 改成别的名字，它就成为正式电台。
	 */
	private static JsonObject writeDefaultIndex(Path index) {
		JsonObject root = new JsonObject();

		// <b>顶层：ffmpeg 可执行文件路径</b>（频道列表之外，用户要求）。
		// 空串 = 用系统 PATH 里的 ffmpeg，绝大多数情况保持默认即可。
		addDefaultFfmpeg(root);

		// <b>逐曲响度归一化</b>：实测电平进缓存元数据，播放时按曲换算增益
		addDefaultTargetLoudness(root);

		// <b>缓存总上限</b>：缺省按磁盘剩余空间自动决定（推荐）
		addDefaultCacheLimit(root);

		// <b>网络音频下载策略</b>：并发上限与「快速下载」开关
		addDefaultDownload(root);

		// HTTP 高质量音频服务（BETA）：默认关闭，服主显式开启才会监听端口。
		//
		// <b>调试环境里和补齐路径保持同一条规则</b>：只要「这一节是模组自己补出来的」，
		// 就按运行环境决定开关——调试器在就 enabled=true 且只绑 {@link HttpAudioConfig#DEV_BIND}，
		// 否则 enabled=false。
		//
		// 为什么不再区分「首次生成」与「加载时补缺失」：两条路径对用户是同一件事
		// ——<b>这一节不是他写的</b>。同一个现象（删掉配置后本地调试又没有 HTTP 了）
		// 如果只在补齐路径上自动打开，规则就变成「取决于你的文件是新是旧」，
		// 既难解释也难预测。统一成一句话：模组补的 http_audio 在调试环境里是开的、
		// 且只绑回环地址；用户自己写的这一节一个字都不动（见 {@link #prepareConfig}）。
		HttpAudioConfig.addDefaultJson(root, DebugMode.verbose());

		// 配置说明：写进文件本身，服主打开就能看懂，不必回来翻文档。
		root.addProperty("_说明_播放模式", "mode 可选值见下面的示例条目；"
				+ "单曲循环=block/false/0，列表循环=sequence/loop/true/1，随机播放=random");
		root.addProperty("_说明_rate", "rate 是列表右侧显示的频率/档位，例如 FM90.7；不填显示 NETWORK");
		root.addProperty("_说明_icon", "icon 可以写 icons/ 下的文件名，也可以直接写 http(s) 图片地址；"
				+ "服务端会按客户端界面尺寸自动缩放并统一转成 PNG（远程图会缓存到 icons/.remote/）");
		root.addProperty("_说明_txt", "file 也可以指向一个 .txt（每行一个本地文件或网络地址）；"
				+ "txt 的第一行是打乱顺序开关：false/0=按顺序（默认），true/1=打乱");
		root.addProperty("_说明_示例", "id 为 " + EXAMPLE_ID + " 的条目只是示范，不会被加载；"
				+ "把 id 改成别的名字即生效");

		JsonArray arr = new JsonArray();
		arr.add(sampleStation(EXAMPLE_ID,
				"示例1：单个音频｜单曲循环（mode=block，也可写 false / 0）",
				EXAMPLE_ASSETS_DIR + "/sample.png", EXAMPLE_ASSETS_DIR + "/sample.mp3",
				"block"));
		arr.add(sampleStation(EXAMPLE_ID,
				"示例2：文件夹列表循环，按文件名 1,2,3…（mode=sequence，也可写 loop / true / 1）",
				EXAMPLE_ASSETS_DIR + "/playlist.png", EXAMPLE_ASSETS_DIR + "/myfolder",
				"sequence"));
		arr.add(sampleStation(EXAMPLE_ID,
				"示例3：文件夹随机播放，固定 seed 保证所有玩家顺序一致（mode=random）",
				EXAMPLE_ASSETS_DIR + "/playlist.png", EXAMPLE_ASSETS_DIR + "/myfolder2",
				"random"));
		arr.add(sampleStation(EXAMPLE_ID,
				"示例4：txt 重定向播放列表，可混写本地文件与网络地址（file 指向 .txt）",
				EXAMPLE_ASSETS_DIR + "/playlist.png", EXAMPLE_ASSETS_DIR + "/mylist.txt",
				"sequence"));
		arr.add(sampleStation(EXAMPLE_ID,
				"示例5：网络直播流（file 直接写 http 地址，不能写进 txt）",
				EXAMPLE_ASSETS_DIR + "/webradio.png", "https://example.com/stream.mp3",
				"block"));
		// 说明紧挨着列表写：打开文件第一眼就能看到「这个数组是什么、每个元素要填什么」。
		root.addProperty(DESC_STATIONS_KEY, DESC_STATIONS);
		root.add(STATIONS_KEY, arr);

		try {
			Files.writeString(index, GSON.toJson(root), StandardCharsets.UTF_8);
			SmileSRadio.LOGGER.info("已自动创建电台配置 {}，其中 id 为 {} 的条目不会被加载",
					index, EXAMPLE_ID);
			// 和补齐路径（{@link #prepareConfig}）说同一句话：
			// 只要这一节是模组补出来的，就要交代「为什么它自己开着」以及「开的范围有多大」，
			// 否则用户会以为模组擅自对外开了端口。两条路径行为一致，说明也必须一致。
			if (DebugMode.verbose()) {
				SmileSRadio.LOGGER.info("检测到调试器（或已显式打开调试日志），新生成配置里的 http_audio 已按开发默认开启，"
								+ "且只监听 {}:{}；不需要就把它改成 false",
						HttpAudioConfig.DEV_BIND, HttpAudioConfig.DEFAULT_PORT);
			}
			// 顺手生成一份 txt 播放列表示例，让"示例4"能直接参考格式
			writeSampleTxt();
		} catch (IOException e) {
			SmileSRadio.LOGGER.error("写入电台配置失败", e);
		}
		// 返回内存里这份 root：即便写盘失败，调用方（{@link #rebuildBrokenConfig}）
		// 也能拿它在内存里按默认配置继续读取，而不是再一次把频道清空。
		return root;
	}

	/**
	 * 生成 {@code example/mylist.txt} 示例文件（txt 重定向播放列表的格式参考）。
	 *
	 * <p>放在 {@code example/} 目录下：与示例图片/音频同处一地，
	 * 且该目录被哈希校验与加载流程整体排除，不会产生"文件不存在"的警告。
	 */
	private static void writeSampleTxt() {
		Path exampleDir = baseDir.resolve(EXAMPLE_ASSETS_DIR);
		try {
			Files.createDirectories(exampleDir);
			Path txt = exampleDir.resolve("mylist.txt");
			if (Files.exists(txt)) {
				return;
			}
			String content = String.join("\n",
					"# txt 重定向播放列表示例",
					"#",
					"# 【第一行】打乱顺序开关：",
					"#   false（或 0、或整行省略）= 不打乱，严格按下面从上到下的顺序播放",
					"#   true （或 1）             = 打乱顺序，所有玩家听到的顺序一致",
					"false",
					"",
					"# 【之后每行】一个音频来源，可以是：",
					"#   本地文件（相对 audio/ 目录）：",
					"sample.mp3",
					"#   网络地址（会先下载到本地缓存，再转成 MP3 播放）：",
					"# https://example.com/song.mp3",
					"",
					"# 空行、以及 # 开头的行都会被忽略");
			Files.writeString(txt, content, StandardCharsets.UTF_8);
		} catch (IOException e) {
			SmileSRadio.LOGGER.debug("写入示例 txt 失败", e);
		}
	}

	private static JsonObject sampleStation(String id, String name, String icon, String file, String mode) {
		JsonObject obj = new JsonObject();
		obj.addProperty("id", id);
		obj.addProperty("name", name);
		obj.addProperty("icon", icon);
		obj.addProperty("file", file);
		obj.addProperty("mode", mode);
		// rate 可选：列表右侧显示的频率/档位（如 FM90.7、"第一期"）。
		// 不填则显示 NETWORK（见 RadioStation#displayRate）。
		obj.addProperty("rate", "");
		return obj;
	}

	/**
	 * 若缓存缺失或任一 file 的哈希与清单不一致，则重新生成拼接音频；否则直接复用。
	 */
	/**
	 * 校验音频哈希，并<b>顺带预热转码缓存</b>。
	 *
	 * <p>两者共用同一趟遍历：这里已经为每个频道解析出音频文件、算好 SHA-256，
	 * 正好可以据此判断「转码产物是否已存在」。合并后只需扫一次磁盘，
	 * 也保证「哈希校验」和「转码预热」看到的是完全一致的频道集合。
	 */
	private static synchronized void rebuildCacheIfChanged() {
		Map<String, String> current = new LinkedHashMap<>();
		// 需要转码预热的源文件（非 MP3，且对应产物尚不存在）
		List<Path> needBake = new ArrayList<>();
		// 需要响度实测的源文件（含 MP3——它们不转码，但同样要归一化）
		List<Path> needMeasure = new ArrayList<>();

		for (RadioStation station : stations) {
			if (station.isStreaming()) {
				continue;
			}
			List<Path> tracks = resolveTracks(station);
			if (tracks.isEmpty()) {
				SmileSRadio.LOGGER.warn("频道 {} 没有可用音频：{}", station.id(), station.file());
				continue;
			}
			// 播放列表：把所有曲目的哈希合并成一个频道级哈希，
			// 这样任一首新增/修改/删除都会使缓存失效。
			//
			// <b>用 quickHash 而不是整文件 sha256</b>：这里每个文件都要算，
			// 频道一多就是"每次 /reload 重读所有音频"。音频头 + 文件大小
			// 已经足够判断"变了没有"（见 quickHash 的说明）。
			StringBuilder combined = new StringBuilder();
			for (Path track : tracks) {
				combined.append(track.getFileName().toString()).append(':')
						.append(quickHash(track)).append(';');
			}
			current.put(station.id(), tracks.size() == 1
					? quickHash(tracks.get(0))
					: sha256Text(combined.toString()));

			// 同一趟遍历里收集待转码文件
			for (Path track : tracks) {
				if (AudioTranscoder.needsBake(track)) {
					needBake.add(track);
				}
				// 响度实测覆盖<b>全部</b>本地曲目（含直接用 MP3 推流的那些）：
				// 归一化的对象是「放出来的声音」，不是「需要转码的文件」。
				needMeasure.add(track);
			}
		}

		Map<String, String> cached = readManifest();
		boolean same = !cached.isEmpty() && cached.equals(current);
		if (same) {
			fileHashes = Collections.unmodifiableMap(current);
			SmileSRadio.LOGGER.debug("音频哈希校验通过，复用缓存");
		} else {
			SmileSRadio.LOGGER.info("音频哈希已变更，更新清单（{} 个文件）", current.size());
			writeManifest(current);
			fileHashes = Collections.unmodifiableMap(current);
		}

		// 校验完顺手预热：还没转码成 MP3 的文件在这里统一排队
		AudioTranscoder.preheat(needBake);

		// 响度归一化：还没实测过的曲目在后台补测一次，结果写进缓存元数据。
		// 与转码预热分开排队——本方法返回前不会阻塞服务端启动。
		LoudnessNormalizer.preheat(needMeasure);

		// <b>txt 里的网络地址也要在后台下载</b>：
		// 上面的 resolveTracks() 用的是 parseCached，首次遇到网络条目会同步下载——
		// 那是发生在主线程上的（load() 由服务端启动/reload 调用）。
		// 因此这里单独起一次后台预热，让"首次下载"发生在后台线程，
		// 玩家进入时若还没下完就当"暂时没有音频"，下完后再订阅即可。
		preheatTxtNetworkEntries();

		// <b>远程频道也要判定性质</b>：{@code file} 写 http(s) 不等于「一定是直播流」——
		// 音乐平台的签名直链就是有限长度的文件。这里只入队，探测/下载都在后台线程，
		// 判定为文件的频道会被换成本地缓存（见 RemoteStationFiles）。
		RemoteStationFiles.resolveAll(stations);
	}

	/**
	 * 该频道<b>配置是否有效</b>（能不能真正放出声）。
	 *
	 * <p>用于「配置失败就不显示这个频道」：
	 * <ul>
	 *   <li><b>网络电台</b>：只要地址是合法 http(s) 就认为有效——
	 *       上游此刻通不通<b>不在配置校验范围内</b>（那是运行时的事，
	 *       断流时客户端显示 NOSIGNAL，而不是把它从列表里删掉）。</li>
	 *   <li><b>本地电台</b>：解析出的音频文件列表非空，且<b>至少有一首能转码/直接播</b>。
	 *       文件不存在、目录为空、格式无法转码 → 无效。</li>
	 * </ul>
	 *
	 * <p>这样「配了一个放不出来的本地台」不会挂在列表里误导玩家，
	 * 而「配好的网络台偶尔断流」仍然留在列表里正常报警。
	 */
	public static boolean isPlayable(RadioStation station) {
		if (station == null || station.id() == null || station.id().isBlank()) {
			return false;
		}
		if (station.isStreaming()) {
			return true;
		}
		// <b>txt 播放列表要特殊处理</b>：resolveTracks() 会下载网络条目，
		// 而本方法在服务端启动主线程上被调用——下载几十 MB 会把开服卡死。
		// 这里只解析本地条目，网络条目交给后台预热（见 preheat 流程）。
		Path direct = resolveAudioPath(station);
		List<Path> tracks;
		if (direct != null && Files.isRegularFile(direct)
				&& TxtPlaylist.isTxtPlaylist(direct)) {
			TxtPlaylist.Parsed local = TxtPlaylist.parseLocalOnly(direct, audioDir());
			tracks = local == null ? List.of() : local.entries();
			if (tracks.isEmpty()) {
				// 还没有任何本地可用条目：先不判定为无效。
				// 含网络地址的 txt 要等后台预热下载完成后才算"能播"，
				// 此时返回 true 让它留在列表里（预热完成后再由实际播放验证）。
				return TxtPlaylist.hasNetworkEntries(direct);
			}
		} else {
			tracks = resolveTracks(station);
		}
		if (tracks.isEmpty()) {
			return false;
		}
		// 至少有一首是可播的（MP3 原文件，或能转码的格式）
		for (Path track : tracks) {
			if (radiosmile.radio.AudioFormat.ofFile(track.getFileName().toString())
					== radiosmile.radio.AudioFormat.MP3) {
				return true;
			}
			if (AudioTranscoder.isTranscodableSource(track)) {
				return true;
			}
		}
		return false;
	}

	/** 是否已启动过 txt 网络预热线程（避免重复提交）。 */
	private static volatile boolean txtPreheatStarted;

	/**
	 * 后台预热 txt 播放列表：<b>先跑启动检查</b>（注释掉失效行），再下载未缓存的网络条目。
	 *
	 * <p>为什么要单独做：{@code resolveTracks()} 遇到网络地址会同步下载，
	 * 而它在首次 {@link #load} 时是被主线程调用的。若某个 txt 里放了几个
	 * 几十 MB 的网络音频，开服会卡住很久——用户看到的是"服务器卡在启动"。
	 *
	 * <p>这里把下载放到后台单线程：启动立刻返回，音频在后台陆续就绪。
	 * 下载完成后 {@link TxtPlaylist#parseCached} 会命中缓存，播放时无需再等。
	 *
	 * <h2>启动检查的顺序很重要</h2>
	 * 先 {@link TxtPlaylist#sanitizeLocalMissing}（纯本地判存在性，不发请求），
	 * 再解析 + 下载。两步都在这一个线程里串行执行，所以「注释掉本地缺失行」
	 * 与「注释掉 4xx 失效网络行」不会同时写同一个文件、互相覆盖。
	 */
	private static void preheatTxtNetworkEntries() {
		if (txtPreheatStarted) {
			return;
		}
		txtPreheatStarted = true;
		Thread thread = new Thread(() -> {
			// <b>第一步：启动检查</b>——把指向不存在的本地文件的注释掉。
			// 放在下载之前：只读本地文件系统，几毫秒完成，且不会与后面的写冲突。
			try {
				int commented = TxtPlaylist.sanitizeLocalMissing(baseDir, audioDir());
				if (commented > 0) {
					SmileSRadio.LOGGER.info("启动检查：共注释掉 {} 条指向不存在文件的播放列表行", commented);
				}
			} catch (Throwable t) {
				SmileSRadio.LOGGER.warn("启动检查 txt 播放列表失败", t);
			}
			// 收集所有 txt 频道（只读配置，不碰世界状态）
			for (RadioStation station : stations) {
				if (station.isStreaming()) {
					continue;
				}
				Path path = resolveAudioPath(station);
				if (path == null || !Files.isRegularFile(path)
						|| !TxtPlaylist.isTxtPlaylist(path)) {
					continue;
				}
				try {
					// parse()（无缓存版）会真正下载网络条目
					TxtPlaylist.Parsed parsed = TxtPlaylist.parse(path, audioDir());
					if (parsed != null) {
						SmileSRadio.LOGGER.info("txt 播放列表已预热：{}（{} 个条目）",
								path.getFileName(), parsed.entries().size());
					}
				} catch (Throwable t) {
					SmileSRadio.LOGGER.warn("预热 txt 播放列表失败 {}", path.getFileName(), t);
				}
			}
			// 预热完成后清一次解析缓存，让下次 resolveTracks() 拿到完整结果
			TxtPlaylist.clearCache();
		}, "RadioSmile-TxtPreheat");
		thread.setDaemon(true);
		thread.start();
	}

	/** 是否为示例条目：id 等于保留值 {@link #EXAMPLE_ID} 时整条忽略。 */
	public static boolean isExampleStation(RadioStation station) {
		return station != null && EXAMPLE_ID.equalsIgnoreCase(station.id());
	}

	/** 是否为示例素材路径（{@code example/} 下的内容永远不参与加载与校验）。 */
	private static boolean isExamplePath(String path) {
		if (path == null || path.isBlank()) {
			return true;
		}
		String normalized = path.replace('\\', '/');
		return normalized.startsWith(EXAMPLE_ASSETS_DIR + "/")
				|| normalized.contains("/" + EXAMPLE_ASSETS_DIR + "/")
				|| normalized.startsWith(EXAMPLE_ASSETS_DIR + "/");
	}

	/**
	 * 该频道的 txt 播放列表文件；不是列表频道或文件不存在返回 {@code null}。
	 *
	 * <p>供下载调度实时轮询（{@code RemoteAudioCache#refreshOrdering}）使用。
	 */
	public static Path playlistTxtOf(RadioStation station) {
		Path path = resolveAudioPath(station);
		return path != null && Files.isRegularFile(path) && TxtPlaylist.isTxtPlaylist(path)
				? path : null;
	}

	/**
	 * 解析 {@code file} 字段指向的路径。
	 *
	 * <p>既可能是单个音频文件，也可能是一个目录（播放列表模式）。
	 */
	private static Path resolveAudioPath(RadioStation station) {
		if (station.isStreaming() || station.file() == null || station.file().isBlank()) {
			return null;
		}
		// 示例路径直接视为不存在，避免哈希校验产生噪声
		if (isExamplePath(station.file())) {
			return null;
		}
		String relative = normalizeSeparators(station.file());
		Path direct = baseDir.resolve(relative).normalize();
		if (Files.isRegularFile(direct) || Files.isDirectory(direct)) {
			return direct;
		}
		return audioDir().resolve(relative).normalize();
	}

	/**
	 * 把配置里的路径统一成当前平台的分隔符。
	 *
	 * <h2>为什么必须做这一步</h2>
	 * 服主常在 Windows 上配好文件、再上传到 Linux 服务器运行。
	 * Windows 的 resource pack / 配置里习惯写 {@code audio\song.mp3}，
	 * 而 <b>Linux 上反斜杠是合法的文件名字符，不是分隔符</b>——
	 * 于是 {@code Path.resolve("audio\\song.mp3")} 会去找一个名叫
	 * {@code audio\song.mp3} 的单层文件，永远找不到。
	 *
	 * <p>症状极其隐晦：日志只说"频道没有可用音频"，服主看着目录里明明有文件。
	 * 反过来（Linux 的 {@code /} 用在 Windows 上）Java 本来就能正确处理，
	 * 所以只需要把 {@code \} 换成 {@code /}。
	 *
	 * <p>注意：<b>不处理 URL</b>（网络地址里不会出现反斜杠作为分隔符），
	 * 调用方已先排除 {@code isStreaming()}。
	 */
	private static String normalizeSeparators(String path) {
		return path == null ? null : path.replace('\\', '/');
	}

	/**
	 * 解析一个电台实际要播放的音频文件列表。
	 *
	 * <ul>
	 *   <li>单文件模式：返回长度为 1 的列表</li>
	 *   <li>目录 + {@code sequence}：按文件名自然序（1,2,10）</li>
	 *   <li>目录 + {@code random}：用 {@link RadioStation#seed()} 打乱，
	 *       所有客户端结果一致，从而保证「大家听到同一首」</li>
	 *   <li>网络流：返回空列表（由播放层直接拉流）</li>
	 * </ul>
	 */
	public static List<Path> resolveTracks(RadioStation station) {
		if (station == null || station.isStreaming()) {
			return List.of();
		}
		Path path = resolveAudioPath(station);
		if (path == null) {
			return List.of();
		}
		if (Files.isRegularFile(path)) {
			// <b>txt 重定向播放列表</b>：文件里逐行列出本地文件或网络地址。
			// 网络地址会在这里被下载并缓存到本地（见 TxtPlaylist / RemoteAudioCache），
			// 解析后得到的就是一份普通的本地文件列表。
			// 用带缓存的入口：避免每次 resolveTracks() 都重新访问网络
			if (TxtPlaylist.isTxtPlaylist(path)) {
				TxtPlaylist.Parsed parsed = TxtPlaylist.parseCached(path, audioDir());
				if (parsed == null || parsed.entries().isEmpty()) {
					SmileSRadio.LOGGER.warn("txt 播放列表没有可用条目：{}", path.getFileName());
					return List.of();
				}
				return parsed.entries();
			}
			// 单文件：无论 mode 为何都按单曲循环处理
			return List.of(path);
		}
		if (Files.isDirectory(path)) {
			return RadioPlaylist.scan(path, isRandomEffective(station), station.seed());
		}
		return List.of();
	}

	/**
	 * 该频道是否按<b>播放列表</b>处理（需要时间轴、需要逐曲轮播）。
	 *
	 * <p>判据是「有多条来源」，而<b>不是</b>「mode 写了 playlist」：
	 * <ul>
	 *   <li>目录：天然可能有多首，由 {@code mode} 决定顺序；</li>
	 *   <li><b>txt 重定向列表：它本身就是一份播放列表</b>。
	 *       服主常常只写 {@code file: mylist.txt} 而不写 {@code mode}
	 *       （默认 block）——早期这里要求 {@code station.isPlaylist()}，
	 *       于是这种配置被当成「只有第一首的单曲循环」，永远播同一首。
	 *       用户看到的正是「列表播放 / 随机播放失效」。</li>
	 * </ul>
	 *
	 * <p>是否打乱由 {@link #isRandomEffective} 决定，两者分开：
	 * 「这是不是列表」与「列表要不要打乱」是两件事，混在一个判断里
	 * 就是「一个值承担两种语义」的老问题。
	 */
	public static boolean isPlaylistStation(RadioStation station) {
		if (station == null || station.isStreaming()) {
			return false;
		}
		if (station.isPlaylist()) {
			return true;
		}
		Path path = resolveAudioPath(station);
		return path != null && Files.isRegularFile(path) && TxtPlaylist.isTxtPlaylist(path);
	}

	/**
	 * 该频道<b>实际是否按「打乱顺序」播放</b>。
	 *
	 * <h2>为什么不能只看 {@link RadioStation#isRandom()}</h2>
	 * 打乱这件事在配置里有<b>两个入口</b>：
	 * <ol>
	 *   <li>频道条目上的 {@code mode: random}；</li>
	 *   <li>txt 播放列表<b>首行的 {@code true}</b>（文档里叫「打乱顺序」开关）。</li>
	 * </ol>
	 *
	 * <p>而这两种写法此前的行为<b>完全不同</b>：
	 * {@code mode=random} 交给 {@link PlaylistTimeline}，每轮重新洗牌；
	 * txt 首行 {@code true} 只在解析时用「文件名派生的固定 seed」洗<b>一次</b>，
	 * 之后每轮、每次重启都是那一份顺序——用户看到的就是「打了乱，但每次顺序都一样」，
	 * 即反馈的「列表播放的随机播放又失效了」。
	 *
	 * <p>现在把两者<b>合并</b>：只要任一处要求打乱，就交给时间轴做真正的逐轮随机。
	 * 顺序模式不受影响（两处都是 false 时仍然是自然序）。
	 *
	 * <p>注意：这里<b>不改</b>{@link TxtPlaylist} 解析时的那次打乱——它决定了
	 * 「顺序模式下标了 true 的列表」的第一轮顺序，删掉会改变现有部署的听感。
	 */
	public static boolean isRandomEffective(RadioStation station) {
		if (station == null) {
			return false;
		}
		if (station.isRandom()) {
			return true;
		}
		Path path = resolveAudioPath(station);
		if (path == null || !Files.isRegularFile(path) || !TxtPlaylist.isTxtPlaylist(path)) {
			return false;
		}
		TxtPlaylist.Parsed parsed = TxtPlaylist.parseCached(path, audioDir());
		return parsed != null && parsed.random();
	}

	/**
	 * 解析 {@code icon} 字段对应的本地文件。
	 *
	 * <p>远程地址（{@code http(s)://}）没有本地路径，返回 {@code null}；
	 * 实际字节由 {@link IconLibrary} 负责抓取与缓存。
	 */
	public static Path resolveIcon(RadioStation station) {
		if (station == null || station.icon() == null || station.icon().isBlank()
				|| isExamplePath(station.icon())) {
			return null;
		}
		return IconLibrary.resolveLocal(station.icon());
	}

	private static Map<String, String> readManifest() {
		Path manifest = cacheDir().resolve(CACHE_MANIFEST);
		if (!Files.isRegularFile(manifest)) {
			return Map.of();
		}
		try (Reader reader = Files.newBufferedReader(manifest, StandardCharsets.UTF_8)) {
			JsonElement root = JsonParser.parseReader(reader);
			if (!root.isJsonObject()) {
				return Map.of();
			}
			Map<String, String> map = new LinkedHashMap<>();
			for (Map.Entry<String, JsonElement> e : root.getAsJsonObject().entrySet()) {
				map.put(e.getKey(), e.getValue().getAsString());
			}
			return map;
		} catch (Exception e) {
			SmileSRadio.LOGGER.warn("读取缓存清单失败，将重新生成", e);
			return Map.of();
		}
	}

	private static void writeManifest(Map<String, String> hashes) {
		JsonObject obj = new JsonObject();
		hashes.forEach(obj::addProperty);
		try {
			Files.writeString(cacheDir().resolve(CACHE_MANIFEST), GSON.toJson(obj), StandardCharsets.UTF_8);
		} catch (IOException e) {
			SmileSRadio.LOGGER.error("写入缓存清单失败", e);
		}
	}

	/** 对内存字符串计算 SHA-256（用于合并播放列表哈希）。 */
	public static String sha256Text(String text) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			digest.update(text.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest.digest());
		} catch (NoSuchAlgorithmException e) {
			SmileSRadio.LOGGER.error("计算哈希失败", e);
			return "";
		}
	}

	/**
	 * <b>轻量哈希</b>：只读文件头 + 文件大小，用于缓存校验。
	 *
	 * <h2>为什么不再对整文件算 SHA-256</h2>
	 * 缓存校验的唯一目的是回答「这个文件变了没有」。
	 * 对一个 20MB 的音频做完整 SHA-256 要几十毫秒，而频道一多、
	 * 每次 {@code /reload} 都要把全部文件重算一遍——纯粹浪费算力，
	 * 而且这些计算发生在<b>服务端启动路径</b>上，会拖慢开服。
	 *
	 * <p>改用「前 {@link #HASH_HEAD_BYTES} 字节 + 文件大小」：
	 * <ul>
	 *   <li>音频文件（MP3/OGG/FLAC…）的头部含编码参数、ID3 等，
	 *       音频被替换/重新导出时几乎必然变化；</li>
	 *   <li>再叠加<b>文件大小</b>，可排除"头部相同但内容不同"的常见情形；</li>
	 *   <li>代价从"读整个文件"降到"读 64KB"，几十 MB 的文件从 ~50ms 降到 ~0.1ms。</li>
	 * </ul>
	 *
	 * <p><b>这不是加密用途</b>：只用于"变了没有"的本地判断，
	 * 不需要抗碰撞强度。真正的唯一性由 {@link #sha256Text(String)} 处理的事情保证。
	 *
	 * <p>读失败（文件不存在/无权限）返回空串，调用方按"无法校验"处理。
	 */
	public static String quickHash(Path file) {
		if (file == null || !Files.isRegularFile(file)) {
			return "";
		}
		try {
			long size = Files.size(file);
			java.security.MessageDigest digest =
					java.security.MessageDigest.getInstance("SHA-256");
			// 先吃进文件大小，再吃头部字节：两者共同决定哈希
			digest.update(java.nio.ByteBuffer.allocate(Long.BYTES).putLong(size).array());
			try (var in = Files.newInputStream(file)) {
				byte[] buf = new byte[(int) Math.min(HASH_HEAD_BYTES, Math.max(1, size))];
				int read = in.readNBytes(buf, 0, buf.length);
				if (read > 0) {
					digest.update(buf, 0, read);
				}
			}
			return HexFormat.of().formatHex(digest.digest());
		} catch (IOException | NoSuchAlgorithmException e) {
			SmileSRadio.LOGGER.error("计算轻量哈希失败 {}", file, e);
			return "";
		}
	}

	/**
	 * 缓存校验时读取的文件头字节数。
	 *
	 * <p>取 64KB：足够覆盖 MP3 的 ID3/首帧、OGG 的页头与首个 Vorbis 头、
	 * FLAC 的 STREAMINFO 等编码标识；读取成本可忽略（一次 64KB 顺序读）。
	 */
	private static final int HASH_HEAD_BYTES = 64 * 1024;

	public static String sha256(Path file) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			try (var in = Files.newInputStream(file)) {
				byte[] buf = new byte[8192];
				int read;
				while ((read = in.read(buf)) > 0) {
					digest.update(buf, 0, read);
				}
			}
			return HexFormat.of().formatHex(digest.digest());
		} catch (IOException | NoSuchAlgorithmException e) {
			SmileSRadio.LOGGER.error("计算哈希失败 {}", file, e);
			return "";
		}
	}

	/**
	 * 读取并自动降分辨率后的图标字节（PNG）。
	 *
	 * @return PNG 字节；无图标返回空数组
	 */
	public static byte[] readIconBytes(RadioStation station) {
		return IconLibrary.png(station, IconLibrary.DEFAULT_PX);
	}

	/**
	 * 读取指定档位的图标字节（PNG）。
	 *
	 * <p>客户端按自己的 GUI 缩放报一个需求，服务端只生成这一档，
	 * 不必把 1024×1024 的原图整张发过去。
	 *
	 * @param px 期望的长边像素；{@code <= 0} 表示用默认档
	 * @return PNG 字节；无图标返回空数组
	 */
	public static byte[] readIconBytes(RadioStation station, int px) {
		return IconLibrary.png(station, px);
	}

	/** 清空图标缓存并回收失效的磁盘缓存（配置重载时调用）。 */
	public static void clearIconCache() {
		IconLibrary.clear();
	}

	public static String fileHash(String stationId) {
		return fileHashes.getOrDefault(stationId, "");
	}

	/** 供网络层使用：把 ASCII 字符串编码成可直接塞进数据包的 Base64。 */
	public static String b64(byte[] data) {
		return Base64.getEncoder().encodeToString(data);
	}
}