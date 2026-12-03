package radiosmile.radio;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import radiosmile.SmileSRadio;

/**
 * 把本地音频转码成<b>可随机定位</b>的 MP3，并在服务端启动/重载时预热。
 *
 * <h2>为什么要转码</h2>
 * 多人同步要求所有人从同一位置开始听，这需要能「跳到文件中段」。
 * 但 OGG 的 Vorbis 解码依赖前序包的连续状态（MDCT 重叠相加），
 * 页序号一跳变就报 {@code Failed to read Ogg file}，<b>根本无法从中段解码</b>。
 *
 * <p>MP3 则不同：每一帧自包含（帧头含比特率/采样率），从任意帧边界都能独立解码。
 * 实测从第 50 帧起可连续解出 100 帧。网络电台之所以一直正常，正因为它就是 MP3。
 *
 * <h2>什么时候转</h2>
 * <b>服务端启动 / 重载时</b>按源文件哈希批量预热。这样订阅时直接流式传输，
 * 首个听众也无需等待。已转过的（哈希相同）直接复用缓存，不重复转码。
 *
 * <p>转码在后台线程池串行执行，不阻塞服务端启动流程。
 */
public final class AudioTranscoder {
	/** 转码产物存放目录名（位于 cache 目录下）。 */
	private static final String BAKED_DIR = "baked";

	/**
	 * 可转码的源文件扩展名——<b>这是全模组唯一的「什么算音频」白名单</b>。
	 *
	 * <h2>为什么定义在这里</h2>
	 * 一条音频能不能用，唯一的标准是<b>ffmpeg 能不能转码</b>，而不是它叫什么名字。
	 * 这个判断的语义归属于转码方，所以白名单放在这里；
	 * {@link RadioPlaylist} 只是引用它，<b>不自己另存一份</b>——
	 * 两处白名单必然会漂移，而漂移的表现是最难查的那种：
	 * 同一个文件「单文件频道能放、放进目录就消失」。
	 *
	 * <p>正因如此，这里刻意<b>不</b>按「模组有没有对应解码器」来筛选：
	 * 模组只推 MP3（见 {@link AudioFormat}），但上述格式都会被转成 MP3，
	 * 所以它们都是合法输入。反过来，{@code ogg} 出现在这里<b>不</b>意味着恢复了 OGG 推流路径。
	 *
	 * <p>只收「容器/编码明确、ffmpeg 普遍支持」的格式；图片、文本、字幕等一律不在其中，
	 * 避免把 .txt 也拖去跑一遍失败的 ffmpeg。
	 */
	public static final java.util.Set<String> SOURCE_EXTENSIONS = java.util.Set.of(
			// 原生可推：无需转码
			"mp3",
			// 常见无损 / 有损音频源格式，全部经 ffmpeg 转成 MP3 后再推流
			"wav", "ogg", "oga", "flac", "m4a", "aac", "opus",
			"wma", "aiff", "aif", "alac", "ape", "wv",
			// <b>流媒体分片格式</b>：B 站等站点的音轨分片就是 .m4s
			// （实际是 MP4/ISO-BMFF 容器，实测 magic 为 `ftypiso5`）。
			// 有些站点还会把 Content-Type 误标成 audio/mpeg，
			// 所以<b>不能靠响应头判断格式，只能看扩展名 + 交给 ffmpeg</b>。
			// 注意：这里收 \"m4s\" 只是让 ffmpeg 有机会试着解码，
			// 真正能不能转仍由 ffmpeg 决定——这正是本白名单的一贯原则。
			"m4s",
			// 常见视频容器（有些音频直链其实封装在视频容器里，取音轨即可）
			"mp4", "mkv", "webm");

	/**
	 * 该文件是否是「可转码的音频源」。
	 *
	 * <p>只看扩展名：真正能不能转由 ffmpeg 决定，扩展名只用来把
	 * 图片/文本之类的非音频文件提前拦掉，省下一次注定失败的转码。
	 */
	public static boolean isTranscodableSource(Path source) {
		return source != null && SOURCE_EXTENSIONS.contains(extensionOf(source));
	}

	/**
	 * 取小写扩展名（不含点）；没有扩展名返回空串。
	 *
	 * <p>远程缓存的正式文件是 <code>&lt;id&gt;.tmp</code>（保持临时名、零改名，
	 * 见 {@code RemoteAudioCache}）：名字上看不出格式，改按<b>文件头魔数</b>识别——
	 * 读 12 字节头部，代价可忽略。识别不出来返回空串（不算可转码，也不算 MP3）。
	 */
	public static String extensionOf(Path source) {
		if (source == null || source.getFileName() == null) {
			return "";
		}
		String name = source.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
		int dot = name.lastIndexOf('.');
		String ext = dot < 0 || dot == name.length() - 1 ? "" : name.substring(dot + 1);
		if (ext.equals("tmp")) {
			return RemoteAudioCache.sniffAudioKind(source);
		}
		return ext;
	}

	/** 正在转码的目标文件，避免重复任务。 */
	private static final java.util.Set<String> IN_PROGRESS =
			java.util.concurrent.ConcurrentHashMap.newKeySet();
	/** 已完成的转码：源文件键 -> MP3 路径。 */
	private static final Map<String, Path> READY = new ConcurrentHashMap<>();

	/**
	 * 转码产物 -> 源文件（绝对路径字符串为键）。
	 *
	 * <h2>为什么需要这张反查表</h2>
	 * 非 MP3 源实际推流的是<b>转码产物</b>，{@code PlaylistTimeline.fileAt()} 返回的
	 * 就是产物路径（见 {@code streamFileOf}）。而响度归一化的实测元数据是按
	 * <b>源文件</b>的 {@link RadioStationRegistry#quickHash} 命名的——
	 * 直接拿产物路径去算哈希，永远查不到，归一化会静默失效（增益一直是兜底值）。
	 *
	 * <p>映射只在这里登记，调用方（{@link LoudnessNormalizer}）通过
	 * {@link #sourceOf} 反查，不需要自己拼路径或猜命名规则。
	 */
	private static final Map<String, Path> BAKED_SOURCE = new ConcurrentHashMap<>();

	/** 登记「产物 -> 源」映射。 */
	private static void rememberSource(Path baked, Path source) {
		if (baked != null && source != null) {
			BAKED_SOURCE.put(baked.toAbsolutePath().toString(), source);
		}
	}

	/**
	 * 把「实际播放的文件」还原成它的源文件。
	 *
	 * <p>传入非转码产物时原样返回；传 {@code null} 返回 {@code null}。
	 */
	public static Path sourceOf(Path played) {
		if (played == null) {
			return null;
		}
		Path source = BAKED_SOURCE.get(played.toAbsolutePath().toString());
		return source != null ? source : played;
	}

	private AudioTranscoder() {
	}

	public static Path bakedDir() {
		Path cache = RadioStationRegistry.cacheDir();
		if (cache == null) {
			return null;
		}
		Path dir = cache.resolve(BAKED_DIR);
		try {
			Files.createDirectories(dir);
		} catch (IOException e) {
			SmileSRadio.LOGGER.warn("无法创建转码缓存目录 {}", dir, e);
		}
		return dir;
	}

	/**
	 * 源文件对应的缓存键前缀（{@code 文件名-内容哈希前12位}），不含码率与扩展名。
	 *
	 * <p>哈希用 {@link RadioStationRegistry#quickHash}（文件头 + 大小），
	 * 与缓存校验流程<b>同一条判定链</b>——两处必须用同一个函数，
	 * 否则会出现"校验认为没变、但缓存键已经变了"的错位：
	 * 表现为每次启动都重新转码一遍，却始终命中不了缓存。
	 */
	private static String keyStem(Path source) {
		String name = source.getFileName().toString();
		String base = name;
		int dot = name.lastIndexOf('.');
		if (dot > 0) {
			base = name.substring(0, dot);
		}
		String hash = RadioStationRegistry.quickHash(source);
		if (hash.isEmpty()) {
			return null;
		}
		return base + "-" + hash.substring(0, 12);
	}

	/**
	 * 源文件在指定码率下的缓存键（文件名）。
	 *
	 * <h2>为什么码率要进文件名</h2>
	 * 磁盘紧张时会降质转码（见 {@link CacheBudget#bitrate()}）。如果产物都叫同一个名字，
	 * 一次降质就会把原来 128k 的产物覆盖掉；等空间恢复、想换回高码率时，
	 * 缓存里那份「看起来存在、其实已经是 64k」的文件会被当成命中，音质永远回不来。
	 *
	 * <p>把码率写进文件名后，各档位并存、互不覆盖，降质只影响<b>新增</b>的曲目，
	 * 已缓存的高码率产物原样保留。
	 */
	private static String cacheKey(Path source, String quality) {
		String stem = keyStem(source);
		return stem == null ? null : stem + "-" + quality + ".mp3";
	}

	/**
	 * 取已转码好的 MP3。
	 *
	 * <p>只查缓存，不做转码——转码由 {@link #preheat} 在启动时完成。
	 *
	 * @return MP3 路径；尚未转好返回 {@code null}（调用方走降级路径）
	 */
	public static Path mp3For(Path source) {
		// 逐档回溯：先当前码率，再更高的档位（可能是空间宽裕时转的），
		// 最后是不带码率的旧命名（升级前转的产物）。
		//
		// 这个顺序保证了「升级不会触发全量重转」：旧缓存没有码率后缀，
		// 会被最后一个候选命中；只有当曲库新增/文件变动时才真正转码。
		// 反过来（只查当前档位）会导致升级瞬间所有非 MP3 曲目一起重转，
		// 在磁盘已经 99% 的机器上等于自己制造一次 CPU 与 IO 风暴。
		return lookup(source, candidateQualities());
	}

	/**
	 * 取与「请求档」最匹配的已转码产物；这就是共享源降级链的入口。
	 *
	 * <p>顺序对应 <b>B &gt; A′ &gt; A</b>：
	 * <ol>
	 *   <li><b>同档</b>：直读，零转码；</li>
	 *   <li><b>更低档中最高的一份</b>：直读。降一档的听感损失远小于再开一条重编码进程，
	 *       而且<b>升码率重编码没有任何收益</b>——64k 的源不会因为被重新编码成 128k 而变好，
	 *       只会白烧一路 CPU；</li>
	 *   <li><b>更高档中最低的一份</b>：交给 {@code ChannelSource} 降档重编码（A′），
	 *       这是唯一「转码真的能提升质量」的情况；</li>
	 *   <li>旧的无后缀命名：码率未知，先开播，由实测码率再判。</li>
	 * </ol>
	 *
	 * @param preferredKbps 共享组锚点码率；{@code <= 0} 时退回策略档位（旧行为）
	 */
	public static Path mp3For(Path source, int preferredKbps) {
		if (preferredKbps <= 0) {
			return mp3For(source);
		}
		return lookup(source, orderedQualities(preferredKbps));
	}

	/** 实际的逐档查找；{@code qualities} 决定优先级。 */
	private static Path lookup(Path source, List<String> qualities) {
		Path dir = bakedDir();
		if (dir == null || source == null || !Files.isRegularFile(source)) {
			return null;
		}
		String stem = keyStem(source);
		if (stem == null) {
			return null;
		}
		for (String quality : qualities) {
			String key = quality.isEmpty() ? stem + ".mp3" : stem + "-" + quality + ".mp3";
			Path cached = READY.get(key);
			if (cached != null) {
				if (Files.isRegularFile(cached)) {
					rememberSource(cached, source);
					return cached;
				}
				// 被淘汰逻辑删掉了：从索引里一并清掉，否则这张表会越积越多失效条目
				READY.remove(key);
			}
			Path target = dir.resolve(key);
			if (Files.isRegularFile(target)) {
				READY.put(key, target);
				rememberSource(target, source);
				// 注意这里<b>不</b> touch：本方法在构造播放时间轴时会对全部曲目调用一遍，
				// 在这里刷新 mtime 会让所有缓存都变成「刚刚访问过」，LRU 直接失效。
				// 真正的访问时间由 AudioStreamManager.openTrack 在开播时刷新。
				return target;
			}
		}
		return null;
	}

	/**
	 * 按请求档位给「已经选好的产物」换一份同目录兄弟档位。
	 *
	 * <p>播放列表的曲目路径由 {@link PlaylistTimeline} 一次性选好并缓存，时间轴本身
	 * 不知道监听者的档位；换曲时用它把每首都拉回同一条码率，避免「第一首 64k、
	 * 第二首 128k」这种组内漂移。
	 *
	 * <p>只处理 {@code cache/baked/} 下的产物：服主自己放的 .mp3 不属于缓存，
	 * 也不存在别的档位，原样返回。
	 */
	public static Path retier(Path played, int preferredKbps) {
		if (played == null || preferredKbps <= 0) {
			return played;
		}
		Path dir = bakedDir();
		if (dir == null) {
			return played;
		}
		Path absolute = played.toAbsolutePath();
		Path parent = absolute.getParent();
		if (parent == null || !parent.equals(dir.toAbsolutePath())) {
			return played;
		}
		String name = absolute.getFileName().toString();
		if (!name.endsWith(".mp3")) {
			return played;
		}
		String stem = name.substring(0, name.length() - 4);
		for (String quality : CacheBudget.ladder()) {
			String suffix = "-" + quality;
			if (stem.endsWith(suffix)) {
				stem = stem.substring(0, stem.length() - suffix.length());
				break;
			}
		}
		for (String quality : orderedQualities(preferredKbps)) {
			if (quality.isEmpty()) {
				continue;
			}
			Path candidate = dir.resolve(stem + "-" + quality + ".mp3");
			if (Files.isRegularFile(candidate)) {
				return candidate;
			}
		}
		return played;
	}

	/** 按请求档排出候选档位：同档 → 更低档（高到低）→ 更高档（低到高）→ 旧命名。 */
	private static List<String> orderedQualities(int preferredKbps) {
		List<String> ladder = new ArrayList<>(java.util.Arrays.asList(CacheBudget.ladder()));
		ladder.sort((a, b) -> Integer.compare(kbpsOf(b), kbpsOf(a)));
		List<String> ordered = new ArrayList<>(ladder.size() + 1);
		for (String quality : ladder) {
			if (kbpsOf(quality) == preferredKbps) {
				ordered.add(quality);
			}
		}
		for (String quality : ladder) {
			if (kbpsOf(quality) < preferredKbps) {
				ordered.add(quality);
			}
		}
		for (int i = ladder.size() - 1; i >= 0; i--) {
			String quality = ladder.get(i);
			if (kbpsOf(quality) > preferredKbps) {
				ordered.add(quality);
			}
		}
		ordered.add("");
		return ordered;
	}

	/** 从 {@code "128k"} 这样的档位名里取出千比特数；解析不出来按 0 处理。 */
	private static int kbpsOf(String quality) {
		if (quality == null || quality.isEmpty()) {
			return 0;
		}
		String digits = quality.trim();
		if (digits.endsWith("k") || digits.endsWith("K")) {
			digits = digits.substring(0, digits.length() - 1);
		}
		try {
			return Integer.parseInt(digits);
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/** 查找转码产物时依次尝试的码率档位，末尾附一个空串表示旧的无后缀命名。 */
	private static List<String> candidateQualities() {
		String current = CacheBudget.bitrate();
		List<String> qualities = new ArrayList<>(4);
		qualities.add(current);
		for (String quality : CacheBudget.ladder()) {
			if (!quality.equals(current)) {
				qualities.add(quality);
			}
		}
		qualities.add("");
		return qualities;
	}

	/**
	 * 判断某个源文件是否还需要转码。
	 *
	 * <p>由哈希校验流程调用（它已经算过 SHA-256，正好复用）。
	 *
	 * @return true 表示需要转码（非 MP3 且产物不存在）
	 */
	public static boolean needsBake(Path source) {
		if (source == null || !Files.isRegularFile(source)) {
			return false;
		}
		// 本身就是 MP3：直接按帧定位即可，无需转码
		if (isMp3(source)) {
			return false;
		}
		if (bakedDir() == null) {
			return false;
		}
		// 任意档位已有产物都算「不用转」——降质只影响新转的曲目，不追溯已缓存的
		return mp3For(source) == null;
	}

	/**
	 * 预热给定文件：把它们转成 MP3 供订阅时直接流式传输。
	 *
	 * <p>由哈希校验流程收集好清单后调用（{@link #needsBake}）。
	 * 在后台单线程串行执行——同时跑多个 ffmpeg 会抢满 CPU，拖慢服务端。
	 * 统一只打两行日志：开始与完成，避免刷屏。
	 *
	 * @param sources 待转码的源文件
	 */
	public static void preheat(List<Path> sources) {
		Path dir = bakedDir();
		if (dir == null || sources == null || sources.isEmpty()) {
			return;
		}
		if (!ffmpegAvailable()) {
			// 不再提「降级方案」：转码不可用时本地非 MP3 频道会被直接拒绝播放
			// （见 AudioStreamManager.openTrack），而不是放出一段看着能响、实则不同步的音频。
			//
			// 这里必须把「哪些格式受影响」写清楚：服主看到 .flac 放不出来时，
			// 第一反应会是「格式不支持」，实际上缺的是 ffmpeg——
			// 不点明这一点，这次故障就会被误诊成格式问题。
			SmileSRadio.LOGGER.warn(
					"ffmpeg 未安装，以下源格式无法转码，相关频道将被拒绝播放：{}（共 {} 个文件待转）。"
							+ "请安装 ffmpeg 后重启服务器，或改用 .mp3 文件",
					SOURCE_EXTENSIONS, sources.size());
			return;
		}

		List<Path> pending = new ArrayList<>(sources);
		SmileSRadio.LOGGER.info("转码预热：{} 个文件，后台开始（{}）", pending.size(), CacheBudget.describe());

		Thread worker = new Thread(() -> {
			long totalStart = System.currentTimeMillis();
			int done = 0;
			int skipped = 0;
			for (Path source : pending) {
				// 每首转码前重新取一次码率：预热可能持续几分钟，
				// 中途服主清出空间或写入更多文件都会改变档位。
				//
				// 档位必须固定在这一首的 key 与 ffmpeg 参数之间——中途再变一次，
				// 就会出现「文件名标 96k、内容是 64k」的错位，之后永远对不上。
				if (!CacheBudget.writable()) {
					// 余量不足：停止预热，但已转好的照常可用。
					// 不静默跳过——服主需要知道「有些曲目还没转」，
					// 否则只会看到自己那几首 flac「莫名其妙放不出来」。
					SmileSRadio.LOGGER.warn(
							"磁盘余量不足（{}），转码预热提前停止：已完成 {}/{}，剩余 {} 个未转。"
									+ "清理磁盘后执行 /radio reload 可继续",
							CacheBudget.describe(), done, pending.size(), pending.size() - done - skipped);
					break;
				}

				String quality = CacheBudget.bitrate();
				String key = cacheKey(source, quality);
				if (key == null) {
					skipped++;
					continue;
				}
				Path target = dir.resolve(key);
				// 转码<b>之前</b>先按预算腾一次地方：否则「缓存已经超预算、还要往里写」
				// 会先转出文件、再立刻把它（或别人）删掉，白烧一次 CPU。
				// 这一句和循环末尾那句不重复——末尾那句负责「转完后的总量回归」，
				// 这里的负责「别在没有空间的时候开转」。enforce 有节流，不必担心开销。
				CacheBudget.enforceBaked(dir, AudioTranscoder::isProtected);
				// 先登记映射再转码：转码完成前后都要能反查出源文件（响度归一化用）
				rememberSource(target, source);
				FfmpegResult result = runFfmpeg(source, target, quality);
				if (result.ok()) {
					READY.put(key, target);
					done++;
				} else {
					// 失败必须带原因：ffmpeg 的报错就在它的 stderr 里，
					// 只打一行文件名等于让服主对着一个哈希名猜。源文件大小一起给，
					// 「0 KB」一眼就能看出是半截文件/空文件而不是格式问题。
					SmileSRadio.LOGGER.warn("[预热] 转码失败 {}（{} KB）：{}",
							source.getFileName(), sizeOf(source) / 1024, result.output());
					try {
						Files.deleteIfExists(target);
					} catch (IOException ignored) {
						// 忽略
					}
					// <b>先分辨「加密」和「损坏」</b>：两者在 ffmpeg 的报错里长得一样
					// （都是 AAC 解码错），但处理方式完全相反。
					if (RemoteAudioCache.looksDrmProtected(source)) {
						// 加密源（Spotify / Apple Music 之类的 CDN 直链）：文件是完整的，
						// 只是载荷是密文。当成「损坏」删掉只会导致每次解析都整份重下、
						// 再失败一次。这里打标 + 删掉本体，以后既不重下也不重试。
						if (RemoteAudioCache.markDrmForFile(source, result.output())) {
							SmileSRadio.LOGGER.error(
									"「{}」是 DRM 加密音频（Spotify / Apple Music 等受保护直链），"
											+ "无法解码播放；已标记为不可用，不会重复下载。"
											+ "请换成未加密的直链（mp3 / m4a / flac）或本地文件。",
									source.getFileName());
							recycleRemoteCache(source, true);
						}
					} else if (result.corruptSource()) {
						recycleRemoteCache(source, false);
					}
				}
				// 每转完一首就尝试压回预算：空间紧张时，「一边转一边删旧的」
				// 才能保证转码过程中不把磁盘顶满。enforce 内部有节流，不必担心开销。
				CacheBudget.enforceBaked(dir, AudioTranscoder::isProtected);
			}
			SmileSRadio.LOGGER.info("转码预热完成：成功 {}/{}，跳过 {}，耗时 {} ms，当前 {}",
					done, pending.size(), skipped, System.currentTimeMillis() - totalStart,
					CacheBudget.describe());
		}, "RadioSmile-Preheat");
		worker.setDaemon(true);
		worker.start();
	}

	/**
	 * 淘汰缓存时用的保护判定：正在转码、或刚刚被访问过的产物不删。
	 *
	 * <p>「刚访问过」按 15 分钟算：订阅是按需发生的，一首正在播的曲目
	 * 在 mtime 上应该非常新。留这个窗口是为了覆盖「播放器已打开、但这次
	 * touch 还没来得及发生」的空档，避免把正在推流的文件删掉。
	 *
	 * @param file 待判定的缓存文件
	 * @return true 表示本轮淘汰应跳过它
	 */
	private static boolean isProtected(Path file) {
		if (file == null) {
			return false;
		}
		if (IN_PROGRESS.contains(file.toString())) {
			return true;
		}
		try {
			long age = System.currentTimeMillis() - Files.getLastModifiedTime(file).toMillis();
			return age < PROTECT_WINDOW_MS;
		} catch (IOException e) {
			return false;
		}
	}

	/**
	 * 最近访问过的缓存文件在淘汰时的保护窗口。
	 *
	 * <h2>为什么是 45 分钟而不是几分钟</h2>
	 * {@code openTrack} 只在<b>开播那一刻</b>刷新 mtime，所以播放中的曲目，
	 * 其 mtime 是「开播时间」而非「当前时间」。一首 20 分钟的曲子播到第 18 分钟时，
	 * mtime 已经旧了 18 分钟——窗口若只有 15 分钟，这一首就会被判定为「久未使用」
	 * 而在播放中途删掉，表现为推到一半突然断流。
	 *
	 * <p>45 分钟覆盖了绝大多数单曲（含现场版、混音集），代价是「45 分钟内播过的」
	 * 暂时不参与淘汰；相对「删掉正在播的文件」，这个代价可以接受。
	 */
	private static final long PROTECT_WINDOW_MS = 45L * 60 * 1000;

	/**
	 * 按当前预算压缩转码产物目录，跳过 READY 索引里的失效条目。
	 *
	 * <p>由启动/重载流程调用：上一次运行留下的产物可能已经超过当前预算
	 * （换了更小的磁盘、曲库变多、或者服主刚清过空间），
	 * 开局就压回预算比等它涨到写满盘要安全得多。
	 */
	public static void sweepCache() {
		Path dir = bakedDir();
		if (dir == null) {
			return;
		}
		long freed = CacheBudget.enforce(dir, CacheBudget.bakedBudget(),
				AudioTranscoder::isProtected, true);
		// 被删掉的产物要从索引里摘掉，否则 mp3For 每查一次都要多做一次
		// 「文件不存在」的判断，且 READY 会随着反复转码/淘汰持续膨胀
		READY.entrySet().removeIf(e -> !Files.isRegularFile(e.getValue()));
		BAKED_SOURCE.entrySet().removeIf(e -> !Files.isRegularFile(java.nio.file.Paths.get(e.getKey())));
		if (freed > 0) {
			SmileSRadio.LOGGER.info("转码缓存已压回预算，释放 {} MB（{}）",
					freed / 1024 / 1024, CacheBudget.describe());
		}
	}

	private static boolean isMp3(Path file) {
		// 复用 extensionOf：扩展名解析只应有一处实现，否则大小写/多点文件名
		// （例如 "a.b.FLAC"）在不同地方会得出不同结论。
		return "mp3".equals(extensionOf(file));
	}

	/** 转码结果：是否成功；失败时附原因（含 ffmpeg 的报错输出）。 */
	private record FfmpegResult(boolean ok, String output, boolean corruptSource) {
		static final FfmpegResult SUCCESS = new FfmpegResult(true, "", false);
	}

	/** 文件大小（字节）；读不到返回 0。 */
	private static long sizeOf(Path file) {
		try {
			return Files.size(file);
		} catch (IOException e) {
			return 0L;
		}
	}

	/**
	 * 调用外部 ffmpeg 转码。
	 *
	 * <p>用外部进程而非内嵌编码器：MP3 编码器体积大、许可证也需单独考虑；
	 * ffmpeg 是服主侧常见工具，缺失时自动降级，不影响基本可用性。
	 *
	 * <p>失败时把 ffmpeg 的输出（{@code -loglevel error} 下就是报错原文）带回给
	 * 调用方——转码失败是「猜不出来」的故障，日志里没有这段输出就只能靠猜。
	 */
	private static FfmpegResult runFfmpeg(Path source, Path target, String quality) {
		String key = target.toString();
		if (!IN_PROGRESS.add(key)) {
			return new FfmpegResult(false, "同一产物已在转码中", false);
		}
		try {
			ProcessBuilder pb = new ProcessBuilder(
					ffmpegCommand(), "-y", "-hide_banner", "-loglevel", "error",
					"-i", source.toString(),
					"-vn",
					"-c:a", "libmp3lame", "-b:a", quality,
					target.toString());
			pb.redirectErrorStream(true);
			Process process = pb.start();
			// 消费输出，避免管道写满导致进程阻塞
			String output = new String(process.getInputStream().readAllBytes(),
					java.nio.charset.StandardCharsets.UTF_8).trim();
			boolean finished = process.waitFor(300, TimeUnit.SECONDS);
			if (!finished) {
				process.destroyForcibly();
				return new FfmpegResult(false, "转码超时（>300 秒），已强制终止", false);
			}
			int exit = process.exitValue();
			if (exit == 0 && Files.isRegularFile(target) && Files.size(target) > 1024) {
				return FfmpegResult.SUCCESS;
			}
			// ffmpeg 真跑起来了、非零退出、还有报错输出——这是源文件解码失败，
			// 典型如下载中途损坏/上游分片错位。超时（源文件太长）与此无关，
			// 不能把好文件当坏的回收。
			boolean corrupt = exit != 0 && !output.isEmpty();
			String reason = "ffmpeg 退出码 " + exit;
			if (exit == 0 && Files.isRegularFile(target)) {
				// 进程说成功了但产物过小：多半是源文件本身极短（转出的 MP3 不足 1KB）
				reason += "（产物仅 " + Files.size(target) + " 字节，过小判失败）";
			}
			if (output.isEmpty()) {
				reason += "；ffmpeg 无输出";
			} else {
				if (output.length() > 600) {
					output = "…" + output.substring(output.length() - 600);
				}
				reason += "：" + output.replace('\r', ' ').replace('\n', ' ');
			}
			return new FfmpegResult(false, reason, corrupt);
		} catch (IOException e) {
			return new FfmpegResult(false, "ffmpeg 无法启动：" + e.getMessage(), false);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return new FfmpegResult(false, "转码被中断", false);
		} finally {
			IN_PROGRESS.remove(key);
		}
	}

	/**
	 * 回收转码失败的<b>远程缓存</b>原件（删音频本体与校验包）。
	 *
	 * <p>远程缓存是可重建的派生数据。两种来源都会走到这里：
	 * <ul>
	 *   <li><b>{@code drm == false}（缓存损坏）</b>：ffmpeg 明确报了解码错误
	 *       （非超时、非无法启动），基本可以断定这份文件坏了——下载中途出错、
	 *       上游分片错位、磁盘损坏都有可能。留着它只会每次启动预热都失败一遍，
	 *       永远自愈不了。删掉后，下次解析播放列表会按缓存 id 重新下载。</li>
	 *   <li><b>{@code drm == true}（DRM 加密）</b>：文件本身是好的，只是载荷加密，
	 *       重新下载也没用。此时调用方已经写过 {@code .drm} 标记，
	 *       删文件纯粹为了省磁盘——<b>标记在，就不会重下</b>。</li>
	 * </ul>
	 *
	 * <p><b>只动 cache/remote 里的文件</b>：audio/ 下服主自己的本地文件不是缓存，
	 * 转码失败也绝不能删。判定用路径前缀，简单可靠。
	 */
	private static void recycleRemoteCache(Path source, boolean drm) {
		try {
			Path remote = RemoteAudioCache.remoteDir();
			if (remote == null) {
				return;
			}
			Path abs = source.toAbsolutePath().normalize();
			if (!abs.startsWith(remote.toAbsolutePath().normalize())) {
				return;
			}
			String name = source.getFileName().toString();
			int dot = name.lastIndexOf('.');
			String stem = dot > 0 ? name.substring(0, dot) : name;
			Files.deleteIfExists(abs);
			Files.deleteIfExists(remote.resolve(stem + ".proof"));
			if (!drm) {
				SmileSRadio.LOGGER.warn("已回收损坏的远程缓存 {}（含校验包），下次解析播放列表时会重新下载", name);
			} else {
				SmileSRadio.LOGGER.warn("已删除 DRM 加密的远程缓存 {}（含校验包），标记保留，不会重复下载", name);
			}
		} catch (Throwable t) {
			// 回收失败（如文件正被播放占用）不致命：下次启动预热会再试
			SmileSRadio.LOGGER.debug("回收远程缓存失败：{}", t.toString());
		}
	}

	/** 探测 ffmpeg 是否可用。 */
	public static boolean ffmpegAvailable() {
		try {
			Process p = new ProcessBuilder(ffmpegCommand(), "-version")
					.redirectErrorStream(true).start();
			p.getInputStream().readAllBytes();
			return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
		} catch (Exception e) {
			return false;
		}
	}

	/**
	 * ffmpeg 可执行文件路径（{@code null} / 空 = 用 PATH 里的 {@code ffmpeg}）。
	 *
	 * <p>由 {@code stations.json} 顶层的 {@code ffmpeg} 字段设置，见
	 * {@link RadioStationRegistry#setFfmpegPath(String)}。
	 * 供 {@link #ffmpegCommand()} 与 {@link #runFfmpeg} 共用——
	 * <b>两处必须走同一个函数</b>，否则会出现"探测说可用、转码却找不到"
	 * 这种自相矛盾的状态。
	 */
	private static volatile String configuredFfmpegPath;

	/**
	 * 设置 ffmpeg 路径。
	 *
	 * @param path 绝对路径（如 {@code C:\tools\ffmpeg\bin\ffmpeg.exe}），
	 *             或裸命令名（如 {@code ffmpeg}）；空白视为"用默认值"
	 */
	public static void setFfmpegPath(String path) {
		configuredFfmpegPath = (path == null || path.isBlank()) ? null : path.trim();
	}

	/** 当前生效的 ffmpeg 命令（用于日志展示与诊断）。 */
	public static String currentFfmpegPath() {
		String configured = configuredFfmpegPath;
		return configured != null ? configured : "ffmpeg";
	}

	/**
	 * 组装实际要执行的 ffmpeg 命令。
	 *
	 * <p>未配置时回退到 PATH 里的 {@code ffmpeg}——这是绝大多数服主的用法，
	 * 不该强迫他们写路径。
	 */
	private static String ffmpegCommand() {
		String configured = configuredFfmpegPath;
		return configured != null ? configured : "ffmpeg";
	}

	/** 已就绪的转码产物数量（用于日志）。 */
	public static int readyCount() {
		return READY.size();
	}
}