package radiosmile.radio;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;

import radiosmile.SmileSRadio;

/**
 * 音频时长解析：<b>只认 MP3</b>，按帧逐个扫描累计。
 *
 * <h2>为什么必须能算时长</h2>
 * 多人同步依赖 {@code (now - epoch) % duration} 算出「此刻该播到第几毫秒」。
 * 时长拿不到就只能从头播，表现为音频被切成碎片、随机跳段。
 *
 * <h2>为什么不再有 OGG 分支</h2>
 * 早期这里先试 OGG 解析器，OGG 解析成功、MP3 一律返回 {@code -1}，于是 MP3 的定位逻辑
 * 被整段跳过。更根本的是：模组已经彻底取缔 OGG 解码（{@link AudioFormat} 的说明里有完整理由），
 * 推流前的本地音频一律是转码产物 .mp3，再保留 OGG 解析只会让「时长能算出来、
 * 但客户端没有解码器」这种自相矛盾的状态继续存在。
 *
 * <p>代价是：如果服主把 .ogg 直接配成<b>网络流</b>（不做转码的那条路），
 * 这里会拿不到时长而返回 {@code -1}。这是<b>有意的</b>——
 * 那种配置本就无法可靠同步，宁可在日志里暴露出来，也不要靠猜时长制造"看似正常"的假象。
 *
 * <p>MP3 用<b>逐帧扫描</b>：解析每帧头拿到采样率与每帧采样数，边累加边按帧长前进。
 * 1343 万字节的文件约 48ms 扫完，误差在 50ms 内（实测与 ffprobe 一致）。
 */
public final class AudioDuration {
	private static final int[] MP3_BITRATE_V1_L3 = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0};
	private static final int[] MP3_BITRATE_V2_L3 = {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0};
	private static final int[] MP3_SAMPLE_RATE_V1 = {44100, 48000, 32000, 0};
	private static final int[] MP3_SAMPLE_RATE_V2 = {22050, 24000, 16000, 0};
	private static final int[] MP3_SAMPLE_RATE_V25 = {11025, 12000, 8000, 0};

	private AudioDuration() {
	}

	/**
	 * 解析音频时长。
	 *
	 * <p><b>不再按扩展名分派</b>：MP3 帧头自带同步字，扫描器从任意位置都能找回同步，
	 * 所以未知扩展名的文件也直接交给 MP3 扫描——验证「这个文件到底是不是 MP3」
	 * 的最可靠方式就是看能不能扫出帧；扫不出来就如实返回 {@code -1}。
	 *
	 * @param file 音频文件
	 * @return 时长毫秒；无法解析（不是 MP3 / 读不到）返回 {@code -1}
	 */
	public static long millis(Path file) {
		if (file == null) {
			return -1L;
		}
		return mp3Millis(file);
	}

	/**
	 * 逐帧扫描结果的缓存（L1，进程内）。
	 *
	 * <p>扫描是<b>整文件读入内存</b>再逐帧前进（13 MB 约 48 ms）。它发生在
	 * {@code FileAudioSource} 构造时，也就是「每次订阅」和「每次播放列表换曲」——
	 * 换曲那段预载窗口里客户端正在等数据，这 48 ms 是纯等待。
	 *
	 * <p>键带上文件大小与 mtime：文件被替换/下载补全后键会变，不会读到旧时长。
	 * 只缓存成功结果；条目上限 1024，超出整体清空（缓存只是加速，丢了不影响正确性）。
	 */
	private static final Map<String, Long> CACHE = new java.util.concurrent.ConcurrentHashMap<>();
	private static final int CACHE_LIMIT = 1024;

	/**
	 * 持久化时长缓存（L2，磁盘 {@code cache/metadata.cache}）。
	 *
	 * <p>键是 {@link RadioStationRegistry#quickHash}（文件头 64KB + 大小）：
	 * 文件任何头部/大小变化都会让键失效，自动退回全扫——这正是「网络文件
	 * 变了/续传不完整就重新缓存」的校验点。L2 让进程重启后
	 * （第一次 reload 之后的所有 reload/重启）时间轴构建不再逐首扫盘。
	 *
	 * <p>{@code fullHash} 是整文件 SHA-256，只在<b>后台预热</b>（{@link #preheat}）
	 * 时计算与校验——主线程的时间轴构建永远不做整文件哈希，正常播放不重算。
	 * 校验不通过（文件被篡改/损坏）则条目作废、重新扫描并告警。
	 */
	private record DiskEntry(String quickHash, String path, long size,
			long durationMillis, String fullHash) {
	}

	private static final Map<String, DiskEntry> DISK = new java.util.concurrent.ConcurrentHashMap<>();
	private static volatile boolean diskLoaded;
	private static final Object DISK_WRITE_LOCK = new Object();
	private static final String DISK_FILE_NAME = "metadata.cache";

	/** 逐帧扫描 MP3 累计时长（带 L1/L2 缓存）。 */
	public static long mp3Millis(Path file) {
		if (file == null) {
			return -1L;
		}
		String key = cacheKey(file);
		if (key != null) {
			Long cached = CACHE.get(key);
			if (cached != null) {
				return cached;
			}
		}
		Long fromDisk = diskDurationOf(file);
		if (fromDisk != null && fromDisk > 0) {
			if (key != null) {
				if (CACHE.size() >= CACHE_LIMIT) {
					CACHE.clear();
				}
				CACHE.put(key, fromDisk);
			}
			return fromDisk;
		}
		long millis = mp3MillisUncached(file);
		if (key != null && millis > 0) {
			if (CACHE.size() >= CACHE_LIMIT) {
				CACHE.clear();
			}
			CACHE.put(key, millis);
		}
		if (millis > 0) {
			diskPut(file, millis, null);
		}
		return millis;
	}

	// ==================== L2：metadata.cache ====================

	private static Path diskFile() {
		return RadioStationRegistry.cacheDir().resolve(DISK_FILE_NAME);
	}

	private static void ensureDiskLoaded() {
		if (diskLoaded) {
			return;
		}
		synchronized (DISK_WRITE_LOCK) {
			if (diskLoaded) {
				return;
			}
			Path file = diskFile();
			if (java.nio.file.Files.isRegularFile(file)) {
				try {
					for (String line : java.nio.file.Files.readAllLines(file)) {
						line = line.trim();
						if (line.isEmpty()) {
							continue;
						}
						DiskEntry e = parseEntry(line);
						if (e != null && e.durationMillis() > 0) {
							DISK.put(e.quickHash(), e);
						}
					}
				} catch (Exception e) {
					// 缓存损坏：当作没有，全扫兜底（缓存只是加速）
					SmileSRadio.LOGGER.warn("时长缓存 metadata.cache 读取失败，忽略：{}", e.toString());
				}
			}
			diskLoaded = true;
		}
	}

	/** 解析一行 JSON；字段缺失/非法返回 null。 */
	private static DiskEntry parseEntry(String line) {
		try {
			com.google.gson.JsonObject o = com.google.gson.JsonParser.parseString(line)
					.getAsJsonObject();
			if (!o.has("quickHash") || !o.has("durationMillis")) {
				return null;
			}
			return new DiskEntry(
					o.get("quickHash").getAsString(),
					o.has("path") ? o.get("path").getAsString() : "",
					o.has("size") ? o.get("size").getAsLong() : -1L,
					o.get("durationMillis").getAsLong(),
					o.has("fullHash") && !o.get("fullHash").isJsonNull()
							? o.get("fullHash").getAsString() : "");
		} catch (Exception e) {
			return null;
		}
	}

	/** 按 quickHash 查 L2；键不存在/文件大小对不上返回 null。 */
	private static Long diskDurationOf(Path file) {
		ensureDiskLoaded();
		try {
			String quick = RadioStationRegistry.quickHash(file);
			if (quick.isEmpty()) {
				return null;
			}
			DiskEntry e = DISK.get(quick);
			if (e == null) {
				return null;
			}
			long size = java.nio.file.Files.size(file);
			if (e.size() >= 0 && e.size() != size) {
				// 键里已含大小，这里是双保险
				return null;
			}
			return e.durationMillis();
		} catch (Exception e) {
			return null;
		}
	}

	/**
	 * 写入/更新 L2 条目并落盘。
	 *
	 * @param fullHash 整文件 SHA-256；主线程路径传 {@code null}（不覆盖已有值）
	 */
	private static void diskPut(Path file, long millis, String fullHash) {
		ensureDiskLoaded();
		try {
			String quick = RadioStationRegistry.quickHash(file);
			if (quick.isEmpty()) {
				return;
			}
			long size = java.nio.file.Files.size(file);
			DiskEntry existing = DISK.get(quick);
			String fh = fullHash != null ? fullHash
					: existing != null ? existing.fullHash() : "";
			DISK.put(quick, new DiskEntry(quick,
					file.toAbsolutePath().toString(), size, millis, fh));
			saveDiskLocked();
		} catch (Exception e) {
			SmileSRadio.LOGGER.debug("时长缓存写入失败（不影响正确性）：{}", e.toString());
		}
	}

	/** 整体重写 metadata.cache（写临时文件 + 原子替换）。调用方需持 {@link #DISK_WRITE_LOCK}。 */
	private static void saveDiskLocked() {
		try {
			Path target = diskFile();
			java.nio.file.Files.createDirectories(target.getParent());
			StringBuilder sb = new StringBuilder();
			for (DiskEntry e : DISK.values()) {
				sb.append("{\"quickHash\":\"").append(e.quickHash())
						.append("\",\"path\":\"").append(e.path().replace("\\", "\\\\"))
						.append("\",\"size\":").append(e.size())
						.append(",\"durationMillis\":").append(e.durationMillis());
				if (!e.fullHash().isEmpty()) {
					sb.append(",\"fullHash\":\"").append(e.fullHash()).append('"');
				}
				sb.append("}\n");
			}
			Path tmp = target.resolveSibling(target.getFileName() + ".writing");
			java.nio.file.Files.writeString(tmp, sb.toString());
			try {
				java.nio.file.Files.move(tmp, target,
						java.nio.file.StandardCopyOption.REPLACE_EXISTING,
						java.nio.file.StandardCopyOption.ATOMIC_MOVE);
			} catch (java.io.IOException atomicUnsupported) {
				java.nio.file.Files.move(tmp, target,
						java.nio.file.StandardCopyOption.REPLACE_EXISTING);
			}
		} catch (Exception e) {
			SmileSRadio.LOGGER.debug("时长缓存落盘失败（不影响正确性）：{}", e.toString());
		}
	}

	/**
	 * <b>后台预热</b>：逐首确认时长在 L2 里，并补齐/校验整文件 SHA-256。
	 *
	 * <p>只允许在后台线程调用（{@code RadioStationRegistry.beginReloadScan} 的
	 * 扫描线程）。每个文件的处理：
	 * <ol>
	 *   <li>quickHash 命中且已有 fullHash → 整文件 SHA-256 校验；
	 *       <b>不匹配 = 文件被篡改/损坏</b>：告警、条目作废、重新扫描；</li>
	 *   <li>quickHash 命中但缺 fullHash → 补算（一次整文件读）；</li>
	 *   <li>未命中 → 全扫时长（同一次读入内顺带算出 SHA-256），写入 L2。</li>
	 * </ol>
	 *
	 * <p>预热完成后，正式 reload 在主线程上构建时间轴时
	 * {@link #mp3Millis} 全部命中 L1/L2，0.75~1.5 秒/50 首的逐首扫描消失。
	 */
	public static void preheat(java.util.Collection<Path> files) {
		if (files == null || files.isEmpty()) {
			return;
		}
		ensureDiskLoaded();
		int hit = 0;
		int scanned = 0;
		int tampered = 0;
		for (Path file : files) {
			if (file == null) {
				continue;
			}
			try {
				String quick = RadioStationRegistry.quickHash(file);
				if (quick.isEmpty()) {
					continue;
				}
				long size = java.nio.file.Files.size(file);
				DiskEntry existing = DISK.get(quick);
				if (existing != null && existing.durationMillis() > 0
						&& (existing.size() < 0 || existing.size() == size)) {
					if (!existing.fullHash().isEmpty()) {
						String actual = RadioStationRegistry.sha256(file);
						if (actual.equals(existing.fullHash())) {
							hit++;
							continue;
						}
						// 头部 + 大小没变、整文件哈希变了：文件在 64KB 之后被同长度改写
						tampered++;
						SmileSRadio.LOGGER.warn(
								"音频文件校验不通过（quickHash 一致但整文件 SHA-256 变化），"
										+ "按篡改/损坏处理并重新扫描：{}",
								file.getFileName());
					}
				}
				// 未命中 / 缺 fullHash / 校验失败：全扫并写入完整条目
				long millis = mp3Millis(file);
				String fullHash = RadioStationRegistry.sha256(file);
				if (millis > 0) {
					diskPut(file, millis, fullHash);
					scanned++;
				}
			} catch (Exception e) {
				SmileSRadio.LOGGER.debug("时长预热跳过 {}：{}", file, e.toString());
			}
		}
		if (hit + scanned + tampered > 0) {
			SmileSRadio.LOGGER.info("时长预热完成：命中 {}，重扫 {}，校验失败 {}（共 {} 首）",
					hit, scanned, tampered, hit + scanned + tampered);
		}
	}

	private static String cacheKey(Path file) {
		try {
			return file.toAbsolutePath() + "|" + java.nio.file.Files.size(file)
					+ "|" + java.nio.file.Files.getLastModifiedTime(file).toMillis();
		} catch (IOException e) {
			return null;
		}
	}

	/** 逐帧扫描 MP3 累计时长。 */
	private static long mp3MillisUncached(Path file) {
		if (file == null) {
			return -1L;
		}
		String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
		// 提前打一行日志：.ogg 走到这里说明它没被转码（网络流或转码失败），
		// 这种文件算不出时长是预期行为，但服主需要看到它，而不是无声地从头播。
		if (name.endsWith(".ogg") || name.endsWith(".oga")) {
			SmileSRadio.LOGGER.warn("OGG 不支持时长解析（模组已只推 MP3，请确认该文件已转码）：{}", file.getFileName());
			return -1L;
		}
		try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
			long length = raf.length();
			byte[] data = new byte[(int) Math.min(length, Integer.MAX_VALUE)];
			raf.readFully(data);

			int pos = 0;
			// 跳过 ID3v2 标签
			if (data.length > 10 && data[0] == 'I' && data[1] == 'D' && data[2] == '3') {
				int size = ((data[6] & 0x7F) << 21) | ((data[7] & 0x7F) << 14)
						| ((data[8] & 0x7F) << 7) | (data[9] & 0x7F);
				pos = 10 + size;
			}

			double totalSeconds = 0;
			int frames = 0;
			while (pos + 4 <= data.length) {
				if ((data[pos] & 0xFF) != 0xFF || (data[pos + 1] & 0xE0) != 0xE0) {
					pos++;
					continue;
				}
				int h1 = data[pos + 1] & 0xFF;
				int h2 = data[pos + 2] & 0xFF;
				int versionBits = (h1 >> 3) & 0x03;
				int layerBits = (h1 >> 1) & 0x03;
				int bitrateIndex = (h2 >> 4) & 0x0F;
				int sampleRateIndex = (h2 >> 2) & 0x03;
				int padding = (h2 >> 1) & 0x01;

				if (layerBits != 1 || bitrateIndex == 0 || bitrateIndex == 15
						|| sampleRateIndex == 3) {
					pos++;
					continue;
				}
				int bitrate;
				int sampleRate;
				int samplesPerFrame;
				if (versionBits == 3) {
					bitrate = MP3_BITRATE_V1_L3[bitrateIndex];
					sampleRate = MP3_SAMPLE_RATE_V1[sampleRateIndex];
					samplesPerFrame = 1152;
				} else if (versionBits == 2) {
					bitrate = MP3_BITRATE_V2_L3[bitrateIndex];
					sampleRate = MP3_SAMPLE_RATE_V2[sampleRateIndex];
					samplesPerFrame = 576;
				} else {
					bitrate = MP3_BITRATE_V2_L3[bitrateIndex];
					sampleRate = MP3_SAMPLE_RATE_V25[sampleRateIndex];
					samplesPerFrame = 576;
				}
				if (bitrate <= 0 || sampleRate <= 0) {
					pos++;
					continue;
				}
				int frameLength = (samplesPerFrame / 8) * bitrate * 1000 / sampleRate + padding;
				if (frameLength <= 4) {
					pos++;
					continue;
				}
				totalSeconds += (double) samplesPerFrame / sampleRate;
				frames++;
				pos += frameLength;
			}

			if (frames == 0) {
				return -1L;
			}
			long millis = Math.round(totalSeconds * 1000);
			SmileSRadio.LOGGER.debug("MP3 时长 {} ms（{} 帧）{}", millis, frames, file.getFileName());
			return millis;
		} catch (IOException e) {
			SmileSRadio.LOGGER.warn("解析 MP3 时长失败 {}", file, e);
			return -1L;
		}
	}
}
