package radiosmile.radio;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.server.MinecraftServer;

import radiosmile.SmileSRadio;
import radiosmile.net.RadioServerNetwork;

/**
 * <b>把「其实是文件」的远程频道接进缓存体系</b>。
 *
 * <h2>要解决什么</h2>
 * {@code stations.json} 里 {@code file} 写 http(s) 地址时，播放层一律当成<b>直播流</b>
 * （客户端直连上游）。这对网络电台是对的，但音乐平台的签名直链不是流——
 * 例如 Qobuz 的 MP3：
 * <pre>
 *   https://streaming-qobuz-std.akamaized.net/file?uid=…&amp;fmt=5&amp;profile=raw&amp;…&amp;hmac=…
 * </pre>
 * 它长度有限、支持 Range，本该像本地文件一样参与时间轴（可缓存、可定位、多人同步）。
 * 当成直播流处理的结果是：客户端各自直连、读完就断、没有时长也谈不上同步。
 *
 * <h2>做法</h2>
 * 启动/重载后，在后台线程逐个探测这些地址（判据见 {@link RemoteMedia}）：
 * <ul>
 *   <li><b>直播流</b>：什么都不做，维持原有客户端直连；</li>
 *   <li><b>文件</b>：走 {@link RemoteAudioCache#startProgressive} 缓存（先缓冲十几秒就能开播），
 *       然后把这个频道<b>就地换成本地文件</b>（见 {@code RadioStationRegistry#promoteRemoteFile}）。
 *       换完之后 {@code isStreaming()} 为 false，后面的时间轴、定位、增益、
 *       循环全部自动走本地那条成熟路径，其它模块一行都不用改。</li>
 * </ul>
 *
 * <h2>为什么换完要重发频道列表</h2>
 * 客户端是靠<b>自己那份</b>频道列表判断「要不要直连上游」的（{@code RadioStation#isStreaming}）。
 * 服务端换了而客户端没换，就会出现「客户端直连上游 + 服务端又推一份」的双声道。
 * 所以换代之后必须把新列表推给在线玩家。
 */
public final class RemoteStationFiles {
	private static final Set<String> QUEUED = ConcurrentHashMap.newKeySet();
	private static final LinkedHashSet<Task> PENDING = new LinkedHashSet<>();
	private static volatile Thread worker;

	/** 等转码产物出现的上限（非 MP3 的远程文件要先转成 MP3 才能进时间轴）。 */
	private static final long BAKE_WAIT_MS = 60_000L;

	/** 当前服务端（用于换代后重发频道列表）；由主初始化器在启停时维护。 */
	private static volatile MinecraftServer server;

	private record Task(String stationId, String url) {
	}

	private RemoteStationFiles() {
	}

	/** 由主初始化器在服务端启停时维护。 */
	public static void setServer(MinecraftServer running) {
		server = running;
	}

	/**
	 * 把「还是远程地址」的频道排进后台解析队列（幂等）。
	 *
	 * <p>由配置加载流程调用：只入队，不做任何网络请求，绝不阻塞主线程。
	 */
	public static void resolveAll(List<RadioStation> stations) {
		if (stations == null || stations.isEmpty()) {
			return;
		}
		// 排队前先清一次崩溃残留（预分配但没下完的文件），见 RemoteAudioCache#sweepIncomplete
		RemoteAudioCache.sweepIncomplete();
		boolean queued = false;
		for (RadioStation station : stations) {
			if (station == null || !station.isStreaming()) {
				continue;
			}
			Task task = new Task(station.id(), station.file());
			// 键里带 URL：服主把地址换掉后，新地址要能重新排一次队
			if (!QUEUED.add(task.stationId() + "|" + task.url())) {
				continue;
			}
			synchronized (PENDING) {
				PENDING.add(task);
				PENDING.notifyAll();
			}
			queued = true;
		}
		if (queued) {
			ensureWorker();
		}
	}

	private static void ensureWorker() {
		if (worker != null) {
			return;
		}
		synchronized (RemoteStationFiles.class) {
			if (worker != null) {
				return;
			}
			Thread thread = new Thread(() -> {
				while (true) {
					Task task;
					synchronized (PENDING) {
						while (PENDING.isEmpty()) {
							try {
								PENDING.wait(1000L);
							} catch (InterruptedException e) {
								return;
							}
						}
						task = PENDING.iterator().next();
						PENDING.remove(task);
					}
					try {
						resolve(task);
					} catch (Throwable error) {
						SmileSRadio.LOGGER.warn("远程频道解析失败：{}", task.url(), error);
					} finally {
						QUEUED.remove(task.stationId() + "|" + task.url());
					}
				}
			}, "RadioSmile-RemoteStation");
			thread.setDaemon(true);
			thread.start();
			worker = thread;
		}
	}

	/** 单个频道的解析：网络 txt 先落地，其余按文件/直播流判定。 */
	private static void resolve(Task task) {
		// <b>网络 txt 播放列表优先拦截</b>：file 写 http(s) 的 .txt 时，
		// 它不是音频文件也不是直播流，而是「每行一个音频来源」的列表。
		// 下载成本地 txt 后换代，后续解析/时间轴/预热全部走本地播放列表那条路
		// （与 txt 里逐条网络地址的处理完全同构，见 RemoteTxtPlaylist）。
		if (RemoteTxtPlaylist.isTxtUrl(task.url())) {
			Path txt = RemoteTxtPlaylist.resolve(task.url());
			if (txt == null) {
				SmileSRadio.LOGGER.warn("网络播放列表下载失败，暂不切换：{}", task.url());
				return;
			}
			if (!RadioStationRegistry.promoteRemoteFile(
					task.stationId(), task.url(), txt)) {
				SmileSRadio.debug("网络播放列表换代跳过（频道已变更）：{}", task.stationId());
				return;
			}
			// 换代后清一次解析缓存：新 txt 的 quickHash 已变，旧解析结果必须失效。
			// 其中每条网络地址会在下次 parse 时由 TxtPlaylist 自动排队下载，
			// 不需要在这里额外预热（那是 load 阶段一次性做的事）。
			TxtPlaylist.clearCache();
			SmileSRadio.LOGGER.info("频道 {} 已切换为网络播放列表：{}",
					task.stationId(), task.url());
			refreshClients();
			return;
		}

		Path cached = RemoteAudioCache.cachedFileIfValid(task.url(), true);
		if (cached == null) {
			RemoteMedia.Info info = RemoteMedia.probe(task.url());
			if (info == null) {
				// 探测失败（超时/4xx）：保持原样当直播流，别因为一次网络抖动改配置含义
				SmileSRadio.debug("远程频道性质探测失败，继续按直播流处理：{}", task.url());
				return;
			}
			if (!info.isFile()) {
				SmileSRadio.LOGGER.info("远程频道仍是直播流，保持客户端直连：{}（{}）",
						task.stationId(), info.reason());
				return;
			}
			SmileSRadio.LOGGER.info("远程频道被判定为文件（{}），转入缓存：{}",
					info, task.url());
			// 渐进式：缓冲到够开播就先发布，剩下的边播边补
			cached = RemoteAudioCache.startProgressive(task.url());
			if (cached == null) {
				SmileSRadio.LOGGER.warn("远程频道缓存失败，暂不切换：{}", task.url());
				return;
			}
		}

		// 非 MP3 必须先下完再转码：拿半个文件喂 ffmpeg 会转出一段残缺音频，
		// 而残缺产物一旦落进 baked 缓存，后面每次播放都会用它。
		// 判定走 extensionOf：正式缓存文件是 <id>.tmp，按内容魔数识别格式。
		if (!"mp3".equals(AudioTranscoder.extensionOf(cached))
				&& RemoteAudioCache.isGrowing(cached)) {
			Path complete = RemoteAudioCache.localFileFor(task.url());
			if (complete != null) {
				cached = complete;
			}
		}

		Path playable = playableFile(cached);
		if (playable == null) {
			SmileSRadio.LOGGER.warn("远程频道缺少可播的 MP3（转码未完成），暂不切换：{}",
					cached.getFileName());
			return;
		}
		if (!RadioStationRegistry.promoteRemoteFile(task.stationId(), task.url(), playable)) {
			// 换代失败通常意味着频道已被删除或地址已改：不是错误
			SmileSRadio.debug("远程频道换代跳过（频道已变更）：{}", task.stationId());
			return;
		}
		SmileSRadio.LOGGER.info("频道 {} 已切换为本地缓存播放：{}",
				task.stationId(), playable.getFileName());
		refreshClients();
	}

	/**
	 * 取真正能进时间轴的 MP3：本身就是 MP3 直接返回，否则等转码产物。
	 *
	 * <p>等待是必要的：时间轴只接受 MP3（见 {@code PlaylistTimeline}），
	 * 若把刚下下来的 .flac 直接换上去，频道会因为「没有可播曲目」而消失。
	 */
	private static Path playableFile(Path file) {
		if ("mp3".equals(AudioTranscoder.extensionOf(file))) {
			return file;
		}
		Path baked = AudioTranscoder.mp3For(file);
		if (baked != null) {
			return baked;
		}
		AudioTranscoder.preheat(List.of(file));
		long deadline = System.currentTimeMillis() + BAKE_WAIT_MS;
		while (System.currentTimeMillis() < deadline) {
			try {
				Thread.sleep(500L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				return null;
			}
			baked = AudioTranscoder.mp3For(file);
			if (baked != null) {
				return baked;
			}
			if (!Files.isRegularFile(file)) {
				// 期间被缓存淘汰删掉了
				return null;
			}
		}
		return null;
	}

	/** 频道列表变了：让在线客户端拿到最新的「哪些是流、哪些是本地」。 */
	private static void refreshClients() {
		MinecraftServer running = server;
		if (running == null) {
			return;
		}
		running.execute(() -> {
			for (net.minecraft.server.level.ServerPlayer player : running.getPlayerList().getPlayers()) {
				RadioServerNetwork.sendStations(running, player);
			}
		});
	}
}
