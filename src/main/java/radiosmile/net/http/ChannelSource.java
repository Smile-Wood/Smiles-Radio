package radiosmile.net.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import radiosmile.SmileSRadio;
import radiosmile.net.AudioStreamManager;
import radiosmile.radio.AudioSource;
import radiosmile.radio.AudioTranscoder;
import radiosmile.radio.LoudnessNormalizer;
import radiosmile.radio.RadioStationRegistry;

/**
 * 频道级共享音源。
 *
 * <p>一个 {@code ChannelSource} 对应「一个电台 + 一个相近码率共享组」，
 * 只有一个 {@link AudioSource}、最多一条 ffmpeg 重编码进程，N 个订阅者各自持有
 * 自己的帧队列与序号。订阅归零立即关闭源和进程，避免空转占 CPU。
 */
public final class ChannelSource {
	/** 环形缓冲默认 4 秒；慢订阅者落后超限会跳到最新位置并换会话号。 */
	private static final int RING_SECONDS = 4;

	private final String stationId;
	private final int bitrateKbps;
	private final int groupAnchorKbps;
	private final AudioSource source;
	/**
	 * 静音模板；<b>延迟生成</b>。
	 *
	 * <p>早期在构造函数里就调 {@code SilenceMp3.template()}，而它是同步跑一次 ffmpeg
	 * （实测 100~200 ms）。构造函数跑在 HTTP 请求线程上、返回之前订阅者拿不到会话号，
	 * 于是「第一个听众」永远要多等一次进程启动；磁盘紧张时这段等待更明显。
	 * 静音只有推流线程真正需要时才会用到，放到 {@link #pumpSilence()} 里取即可。
	 */
	private volatile byte[] silence;

	private final ConcurrentHashMap<Subscriber, Boolean> subscribers = new ConcurrentHashMap<>();
	private final byte[] sessionNonce = HttpKeys.random16();
	private volatile long sessionVersion;
	private volatile boolean closed;
	private volatile long lastDataAt = System.currentTimeMillis();
	private volatile int lastSourceSession;
	private volatile int lastTrackIndex = -1;
	private volatile float lastGain = -1.0F;

	private Process transcodeProcess;
	private Thread inputThread;
	private Thread outputThread;
	private Thread heartbeatThread;
	/** 推流线程是否已经起来；只由 {@link #subscribe} 触发一次。 */
	private boolean pumpStarted;

	ChannelSource(String stationId, int bitrateKbps, int groupAnchorKbps) throws IOException {
		this.stationId = stationId;
		this.bitrateKbps = bitrateKbps;
		this.groupAnchorKbps = groupAnchorKbps;
		// 带上目标码率：让音源在打开时就挑「目标档」的产物，
		// 而不是挑完再由 needsTranscode() 事后发现码率不对、白开一条重编码进程。
		this.source = AudioStreamManager.openHttpSource(stationId, groupAnchorKbps);
		if (this.source == null) {
			throw new IOException("电台没有可用音源：" + stationId);
		}
		this.lastSourceSession = source.sessionId();
		// <b>不能在这里起线程</b>：本对象由 ChannelSourceRegistry 用 computeIfAbsent 建出来，
		// 第一个订阅者要等构造函数返回之后才登记。推流循环的判据是「有没有订阅者」，
		// 线程若抢在登记之前跑，会看到空表、直接走到 finally → close() → 整个源当场作废，
		// 那个还没来得及出声的订阅者永远收不到一个字节。
		// 这个窗口在「码率迁移」里必现：低码率共享组就是在迁移那一刻新建的，
		// 建完立刻要被用，没有余量去等一次竞态。
	}

	public String stationId() {
		return stationId;
	}

	/**
	 * 这条共享源<b>此刻正在播的文件</b>；不是播放列表型音源时返回 {@code null}。
	 *
	 * <p>供「曲目下载中止」事件定位 HTTP 听众用（低21 的 HTTP 适配）：
	 * S2C 订阅者有 AudioStreamManager 逐个通知，HTTP 听众挂在各共享源上，
	 * 从这里才能知道谁在听「正在断的那一首」。
	 */
	public java.nio.file.Path currentPlaylistFile() {
		return this.source instanceof radiosmile.radio.PlaylistAudioSource playlist
				? playlist.currentFile() : null;
	}

	public int bitrateKbps() {
		return bitrateKbps;
	}

	public int groupAnchorKbps() {
		return groupAnchorKbps;
	}

	public int subscriberCount() {
		return subscribers.size();
	}

	public boolean isClosed() {
		return closed;
	}

	Subscriber subscribe(byte[] subscriptionKey, int requestedKbps, UUID playerId,
			int minAcceptableKbps) {
		Subscriber sub = new Subscriber(subscriptionKey, requestedKbps, playerId, minAcceptableKbps);
		subscribers.put(sub, Boolean.TRUE);
		// 订阅者已经登记，此刻起线程才安全（见构造函数里那段注释）。
		startPumpOnce();
		sub.sendSession(sessionNonce, sessionVersion, 0);
		sub.sendTrack(source.trackIndex(), 0L);
		if (lastGain >= 0.0F) {
			sub.sendGain(lastGain);
		}
		return sub;
	}

	private synchronized void startPumpOnce() {
		if (pumpStarted) {
			return;
		}
		pumpStarted = true;
		startPump();
	}

	/** 当前节目位置，供跨码率迁移的对齐声明使用。 */
	long positionMillis() {
		return source.positionMillis();
	}

	/** 快照，避免迁移扫描时被 {@link #subscribers} 的并发修改打断。 */
	List<Subscriber> subscribersSnapshot() {
		return new ArrayList<>(subscribers.keySet());
	}

	/** 只给尚未迁移的订阅发一次迁移指令；重复调用幂等。 */
	void sendMigrate(Subscriber sub, int migrationId, long sourcePos, long targetPos,
			int targetKbps) {
		if (sub != null && sub.markMigration(migrationId)) {
			sub.sendControl(RadioFrameCodec.TYPE_MIGRATE,
					RadioFrameCodec.migratePayload(migrationId, sourcePos, targetPos, targetKbps));
		}
	}

	void unsubscribe(Subscriber sub) {
		if (subscribers.remove(sub) != null) {
			sub.close();
		}
		if (subscribers.isEmpty()) {
			close();
		}
	}

	private void startPump() {
		boolean needsTranscode = needsTranscode();
		if (needsTranscode && AudioTranscoder.ffmpegAvailable()) {
			try {
				ProcessBuilder pb = new ProcessBuilder(
						AudioTranscoder.currentFfmpegPath(),
						"-hide_banner", "-loglevel", "error",
						// <b>管道输入的启动延迟全在「探测」上</b>：默认 probesize 5 MB、
						// analyzeduration 5 s，而源是按实时节奏喂进来的——ffmpeg 会先
						// 攒够这几个参数要求的数据才开始解码，起步就慢半秒到几秒。
						// 输入格式已经由 `-f mp3` 明确指定，不需要它自己猜，
						// 因此把窗口压到「几帧」即可，首包延迟随之下降。
						"-probesize", "32768", "-analyzeduration", "0", "-fflags", "+nobuffer",
						"-f", "mp3", "-i", "pipe:0", "-vn",
						"-c:a", "libmp3lame", "-b:a", groupAnchorKbps + "k",
						"-map_metadata", "-1", "-write_xing", "0", "-id3v2_version", "0",
						// 每个 packet 立刻写出去：转码组要的是「尽快出声」，
						// 而不是攒满 32 KB AVIO 缓冲再一次性交付。
						"-flush_packets", "1",
						"-f", "mp3", "pipe:1");
				transcodeProcess = pb.start();
			} catch (IOException e) {
				SmileSRadio.LOGGER.warn("A′ 转码进程启动失败，改用源码率透传：{}", e.getMessage());
				transcodeProcess = null;
			}
		}
		SmileSRadio.debug("HTTP 共享源 {}：{}（源 {}k → 组锚点 {}k）", stationId,
				transcodeProcess != null ? "A′ 重编码" : "B 直读", sourceKbps(), groupAnchorKbps);

		if (transcodeProcess != null) {
			inputThread = new Thread(this::feedTranscoder, "RadioSmile-HttpTranscodeIn-" + stationId);
			outputThread = new Thread(this::readTranscoder, "RadioSmile-HttpTranscodeOut-" + stationId);
			inputThread.setDaemon(true);
			outputThread.setDaemon(true);
			inputThread.start();
			outputThread.start();
		} else {
			inputThread = new Thread(this::pumpDirect, "RadioSmile-HttpSource-" + stationId);
			inputThread.setDaemon(true);
			inputThread.start();
		}
		heartbeatThread = new Thread(this::pumpSilence, "RadioSmile-HttpSilence-" + stationId);
		heartbeatThread.setDaemon(true);
		heartbeatThread.start();
	}

	/**
	 * 是否需要重编码（A′）。判据<b>只看方向</b>：源高于目标档才转。
	 *
	 * <p>反过来（源比目标档低）绝不能转：把 64k 重新编码成 128k 不会恢复任何细节，
	 * 只会白烧一路 ffmpeg，还要为它多开一条管道。正确行为是直读现成的低档产物
	 * （B 的降级形态），并由 {@code X-Radio-Bitrate} 如实告诉客户端实际码率。
	 */
	private boolean needsTranscode() {
		int sourceKbps = sourceKbps();
		if (sourceKbps <= 0) {
			// 直播流没有码率字段：只有转码才能保证输出档稳定。
			return true;
		}
		return sourceKbps - groupAnchorKbps > Math.max(8, groupAnchorKbps * 10 / 100);
	}

	/** 当前音源的实测码率（kbps）；拿不到返回 0。 */
	private int sourceKbps() {
		return source == null ? 0 : Math.round(source.bytesPerSecond() * 8.0F / 1000.0F);
	}

	/**
	 * 实际推给客户端的码率。
	 *
	 * <p>重编码时输出恒为组锚点；直读时就是产物自身的码率——两者可能不同，
	 * 早期统一回显「请求档」等于对客户端说谎，日志里也就看不出到底降没降级。
	 */
	int actualKbps() {
		if (transcodeProcess != null) {
			return groupAnchorKbps;
		}
		int measured = sourceKbps();
		return measured > 0 ? measured : groupAnchorKbps;
	}

	/** 取静音模板；首次调用时才跑 ffmpeg 生成，之后复用。 */
	private byte[] silenceTemplate() {
		byte[] cached = silence;
		if (cached == null) {
			cached = SilenceMp3.template(groupAnchorKbps);
			if (cached != null) {
				silence = cached;
			}
		}
		return cached;
	}

	private void pumpDirect() {
		int targetBps = Math.max(4096, groupAnchorKbps * 1024 / 8);
		int want = Math.max(1024, targetBps / 4);
		long nextAt = System.currentTimeMillis();
		try {
			// 判据是「源还活着」，不是「现在有订阅者」：订阅在迁移/重连的瞬间会短暂归零，
			// 用后者会让线程提前退出并把整个源 close 掉，正在等它出声的订阅者就永远等不到。
			// 没有人听的时候原地等着，绝不推进 source（那会白白吃掉节目）。
			while (!closed) {
				if (subscribers.isEmpty()) {
					sleep(50);
					continue;
				}
				// <b>每个块都重新取一次源码率</b>：透传组里「组锚点码率」只是共享组的标签，
				// 和源的真实字节率允许相差 10%（见 {@link #needsTranscode()} 的容差），
				// 播放列表换曲时各首的码率也可能不同。拿标签或旧值配速，
				// 供数就会比实时慢一点点，客户端缓冲被慢慢抽干，
				// 最后是周期性的「播一下、断一下」——很难和网络问题区分。
				int sourceBps = source.bytesPerSecond();
				int paceBps = sourceBps > 512 ? sourceBps : targetBps;
				want = Math.max(1024, paceBps / 4);
				byte[] data = source.read(want);
				if (data == null || data.length == 0) {
					if (data == null) {
						if (source instanceof radiosmile.radio.PlaylistAudioSource) {
							break;
						}
						if (stationHasStream()) {
							source.reopen();
							rotateSession();
						}
					}
					sleep(50);
					continue;
				}
				onBeforeAudio();
				broadcastProgram(data);
				lastDataAt = System.currentTimeMillis();
				nextAt += data.length * 1000L / paceBps;
				long delay = nextAt - System.currentTimeMillis();
				if (delay > 0) {
					sleep(delay);
				} else {
					nextAt = System.currentTimeMillis();
				}
			}
		} catch (IOException e) {
			if (!closed) {
				SmileSRadio.LOGGER.warn("HTTP 共享音源读取失败：{}", e.getMessage());
			}
		} finally {
			close();
		}
	}

	private boolean stationHasStream() {
		for (radiosmile.radio.RadioStation station : RadioStationRegistry.stations()) {
			if (station.id().equals(stationId)) {
				return station.isStreaming();
			}
		}
		return false;
	}

	/**
	 * 把源音频按<b>源自己的节奏</b>喂给 ffmpeg。
	 *
	 * <h2>为什么直播流绝不能按「目标档位」节流</h2>
	 * 早期这里写成「拿不到源码率就用 {@code groupAnchorKbps}」，看似安全，实际是把
	 * <b>输出</b>档位当成了<b>输入</b>速率。网络直播流本来就没有码率字段（实测上游 320k），
	 * 配上 128k 档之后，输入按 128k 的字节速率节流，<b>喂进去的只有实际的 40%</b>——
	 * 转码输出自然也只有实时的 40%：客户端每秒只收到 0.4 秒的音乐，抖动缓冲被慢慢抽干，
	 * 听感就是「音乐被切成很多碎片、一半以上不见了」，而且一条错误日志都没有。
	 *
	 * <p>直播流本身就是实时的（{@code read} 会阻塞到有数据），再加节拍器只会让它更慢，
	 * 所以这一类<b>不节流</b>；文件源读起来是瞬时的，必须靠这里的节拍器压成实时，
	 * 否则会把整首歌在几秒内灌给 ffmpeg，客户端缓冲反而被灌爆。
	 */
	private void feedTranscoder() {
		boolean liveStream = source instanceof radiosmile.radio.StreamAudioSource;
		// 0 = 不节流；只有「直播流」或「文件源码率确实拿得到」两种情况才有值
		int want = 8192;
		if (liveStream) {
			SmileSRadio.debug("A′ 转码输入为直播流，不做输入节流：{}", stationId);
		}
		long nextAt = System.currentTimeMillis();
		// <b>预热窗口</b>：先不等节拍地把前 32 KB 灌进去。
		//
		// ffmpeg 要攒够一段数据才结束探测（即使 probesize 已压到 32 KB），
		// 而按实时节奏 10 KB/250 ms 地喂，光凑够探测量就要将近 1 秒。
		// 这 32 KB 约等于 0.8 秒的音频（320k 源），先填进去紧接着按实时配速，
		// 既把首包延迟压掉大半，又不会让客户端缓冲额外鼓起来。
		int primeTarget = 32 * 1024;
		int primed = 0;
		try (OutputStream stdin = transcodeProcess.getOutputStream()) {
			while (!closed) {
				if (subscribers.isEmpty()) {
					sleep(50);
					continue;
				}
				// 码率每块重取：播放列表换曲后各首的码率可能不同，用开播时那首的
				// 码率配速会让整段供数偏快或偏慢（偏慢就是「音乐被抽干」）。
				int paceBps = 0;
				if (!liveStream) {
					int sourceBps = source.bytesPerSecond();
					paceBps = sourceBps > 512 ? sourceBps
							: Math.max(4096, groupAnchorKbps * 1024 / 8);
					want = Math.max(1024, paceBps / 4);
				}
				byte[] data = source.read(want);
				if (data == null || data.length == 0) {
					if (data == null) {
						if (source instanceof radiosmile.radio.PlaylistAudioSource) {
							break;
						}
						source.reopen();
						rotateSession();
					}
					sleep(50);
					continue;
				}
				onBeforeAudio();
				stdin.write(data);
				stdin.flush();
				lastDataAt = System.currentTimeMillis();
				if (paceBps <= 0) {
					continue;
				}
				if (primed < primeTarget) {
					// 预热期不等待：把探测所需的数据一次给足，节拍从这之后才开始。
					primed += data.length;
					nextAt = System.currentTimeMillis();
					continue;
				}
				nextAt += data.length * 1000L / paceBps;
				long delay = nextAt - System.currentTimeMillis();
				if (delay > 0) {
					sleep(delay);
				} else {
					nextAt = System.currentTimeMillis();
				}
			}
		} catch (IOException e) {
			if (!closed) {
				SmileSRadio.LOGGER.warn("A′ 转码输入失败：{}", e.getMessage());
			}
		} finally {
			// 输入侧结束（列表读完 / ffmpeg 挂了 / 出错）时整个共享源已经没有意义，
			// 必须 close 自己：订阅者才会收到 EOF 并重连，而不是挂在那里等一条
			// 永远不会再来数据的流。「看着连着、一直没有声音」比断开难排查得多。
			close();
		}
	}

	private void readTranscoder() {
		int targetBps = Math.max(4096, groupAnchorKbps * 1024 / 8);
		byte[] buf = new byte[Math.max(1024, targetBps / 4)];
		InputStream stdout = transcodeProcess.getInputStream();
		try {
			while (!closed) {
				int n = stdout.read(buf);
				if (n < 0) {
					break;
				}
				if (n > 0) {
					byte[] data = new byte[n];
					System.arraycopy(buf, 0, data, 0, n);
					broadcastProgram(data);
					lastDataAt = System.currentTimeMillis();
				} else {
					sleep(20);
				}
			}
		} catch (IOException e) {
			if (!closed) {
				SmileSRadio.LOGGER.warn("A′ 转码输出失败：{}", e.getMessage());
			}
		} finally {
			// 输出侧断了 = 转码管道已死，同样不能让订阅者继续挂着。
			close();
		}
	}

	/**
	 * 静音泵：没有节目字节时用<b>真静音 MP3</b> 维持链路心跳与数字静音。
	 *
	 * <h2>为什么必须限速到「一个模板的时长」</h2>
	 * 静音模板是 500 ms 的音频，而早期这个循环每 250 ms 就发一次——等于以
	 * <b>两倍实时速度</b>往订阅者的队列里灌静音。客户端的抖动缓冲按实时消费，
	 * 多出来的部分只能从队首丢弃，而队首是<b>真正的节目字节</b>：
	 * 听感就是音乐被切成碎片、一半以上的内容不见了，且不会报任何错。
	 *
	 * <p>这个坑在码率迁移里最容易踩到：迁移新建的低码率共享组要等 ffmpeg 起转，
	 * 起步那几百毫秒一条节目字节都没有，静音泵正好连发好几轮，
	 * 于是「刚切完档就没声/断续」——看起来像迁移撕了音频，其实是静音把音乐挤掉了。
	 */
	private void pumpSilence() {
		long lastSilenceAt = 0L;
		while (!closed) {
			sleep(250);
			if (subscribers.isEmpty()) {
				continue;
			}
			long now = System.currentTimeMillis();
			long quietMs = now - lastDataAt;
			if (quietMs < 400 && !source.isPreloadingTracks()) {
				continue;
			}
			// 静音也是音频：发得比它播得快，就是在用静音挤掉节目。
			if (now - lastSilenceAt < SILENCE_PERIOD_MILLIS) {
				continue;
			}
			lastSilenceAt = now;
			// 模板在这里才生成（见 {@link #silence} 的注释）：这条线程不在订阅的关键路径上，
			// 一次 ffmpeg 启动的 100~200 ms 不会让第一个听众多等。
			byte[] template = silenceTemplate();
			for (Subscriber sub : subscribers.keySet()) {
				sub.sendControl(RadioFrameCodec.TYPE_SILENCE_WINDOW,
						RadioFrameCodec.silenceWindowPayload(SILENCE_PERIOD_MILLIS));
				if (template != null) {
					sub.sendAudio(RadioFrameCodec.TYPE_KEEPALIVE_SILENCE, template);
				}
			}
		}
	}

	/** 静音模板的时长，也是静音泵的最小间隔。 */
	private static final int SILENCE_PERIOD_MILLIS = 500;

	private void onBeforeAudio() {
		int sourceSession = source.sessionId();
		if (sourceSession != lastSourceSession) {
			lastSourceSession = sourceSession;
			rotateSession();
		}
		int track = source.trackIndex();
		if (track != lastTrackIndex) {
			lastTrackIndex = track;
			for (Subscriber sub : subscribers.keySet()) {
				sub.sendTrack(track, source.positionMillis());
			}
		}
		java.nio.file.Path file = source.currentFile();
		float gain = gainFor(file);
		if (gain >= 0.0F && Math.abs(gain - lastGain) > 0.0001F) {
			lastGain = gain;
			for (Subscriber sub : subscribers.keySet()) {
				sub.sendGain(gain);
			}
		}
	}

	private static float gainFor(java.nio.file.Path file) {
		if (file == null) {
			return 1.0F;
		}
		float normalized = LoudnessNormalizer.gainFor(file);
		if (normalized >= 0.0F) {
			return normalized;
		}
		return RadioStationRegistry.targetLoudness() >= 0.0F
				? 1.0F : LoudnessNormalizer.UNMEASURED_GAIN;
	}

	private void rotateSession() {
		sessionVersion++;
		byte[] nonce = HttpKeys.random16();
		System.arraycopy(nonce, 0, sessionNonce, 0, nonce.length);
		for (Subscriber sub : subscribers.keySet()) {
			sub.sendSession(sessionNonce, sessionVersion, 1);
		}
	}

	private void broadcastProgram(byte[] data) {
		for (Subscriber sub : subscribers.keySet()) {
			sub.sendAudio(RadioFrameCodec.TYPE_PROGRAM, data);
		}
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(Math.max(1L, millis));
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	public void close() {
		if (closed) {
			return;
		}
		closed = true;
		for (Subscriber sub : subscribers.keySet()) {
			sub.close();
		}
		subscribers.clear();
		if (transcodeProcess != null && transcodeProcess.isAlive()) {
			transcodeProcess.destroyForcibly();
		}
		try {
			source.close();
		} catch (Throwable ignored) {
		}
	}

	/** 一个 HTTP 订阅自己的帧队列与序号。 */
	public final class Subscriber {
		private final ArrayDeque<byte[]> frames = new ArrayDeque<>();
		private final int maxQueuedBytes = Math.max(128 * 1024, groupAnchorKbps * 1024 / 8 * RING_SECONDS);
		private final byte[] subscriptionKey;
		private final int requestedKbps;
		private final int minAcceptableKbps;
		private final UUID playerId;
		private final byte[] currentNonce = new byte[16];
		private long currentSessionVersion;
		private volatile int pendingMigrationId;
		private int sequence;
		private int queuedBytes;
		private volatile boolean closed;

		Subscriber(byte[] subscriptionKey, int requestedKbps, UUID playerId,
				int minAcceptableKbps) {
			this.subscriptionKey = subscriptionKey.clone();
			this.requestedKbps = requestedKbps;
			this.playerId = playerId;
			this.minAcceptableKbps = minAcceptableKbps > 0 ? minAcceptableKbps : requestedKbps;
			System.arraycopy(sessionNonce, 0, currentNonce, 0, 16);
			this.currentSessionVersion = sessionVersion;
		}

		int requestedKbps() {
			return requestedKbps;
		}

		int minAcceptableKbps() {
			return minAcceptableKbps;
		}

		UUID playerId() {
			return playerId;
		}

		/** 同一订阅只发一次迁移；返回 {@code true} 表示本次真的登记了。 */
		synchronized boolean markMigration(int migrationId) {
			if (closed || pendingMigrationId != 0) {
				return false;
			}
			pendingMigrationId = migrationId;
			return true;
		}

		/**
		 * 客户端放弃这次迁移（低码率新流没起来，或位置对不上）。
		 *
		 * <p>必须把占位清掉，否则这条订阅<b>永远</b>不会再被降档——
		 * 早期版本没有这个入口，客户端一旦拒绝一次迁移，之后所有降档机会都被吃掉。
		 */
		synchronized void clearMigration(int migrationId) {
			if (pendingMigrationId == migrationId) {
				pendingMigrationId = 0;
			}
		}

		public byte[] sessionId() {
			return HttpKeys.sessionId(subscriptionKey, stationId, currentNonce);
		}

		public synchronized void close() {
			closed = true;
			frames.clear();
			queuedBytes = 0;
			notifyAll();
		}

		public boolean isClosed() {
			return closed;
		}

		public synchronized byte[] poll(long waitMs) throws InterruptedException {
			long deadline = System.currentTimeMillis() + waitMs;
			while (!closed && frames.isEmpty()) {
				long left = deadline - System.currentTimeMillis();
				if (left <= 0) {
					return null;
				}
				wait(left);
			}
			if (closed) {
				return null;
			}
			return frames.pollFirst();
		}

		synchronized void sendSession(byte[] nonce, long version, int reason) {
			if (closed) {
				return;
			}
			System.arraycopy(nonce, 0, currentNonce, 0, 16);
			currentSessionVersion = version;
			byte[] id = HttpKeys.sessionId(subscriptionKey, stationId, currentNonce);
			enqueue(RadioFrameCodec.TYPE_SESSION,
					RadioFrameCodec.sessionPayload(id, reason), false);
		}

		synchronized void sendTrack(int track, long positionMillis) {
			enqueue(RadioFrameCodec.TYPE_TRACK,
					RadioFrameCodec.trackPayload(track, Math.max(0L, positionMillis)), false);
		}

		synchronized void sendGain(float gain) {
			enqueue(RadioFrameCodec.TYPE_OUTPUT_GAIN,
					RadioFrameCodec.gainPayload(gain, HttpKeys.stationHash(stationId)), false);
		}

		synchronized void sendControl(int type, byte[] payload) {
			enqueue(type, payload, false);
		}

		/**
		 * 服务端主动收尾。
		 *
		 * <p>客户端收到 END 会重新握手重连，而不是把这段静音当成链路故障回退到 S2C。
		 * 必须在 {@link #close()} 之前调用——close 会清空帧队列。
		 */
		synchronized void sendEnd() {
			enqueue(RadioFrameCodec.TYPE_END, new byte[0], false);
		}

		synchronized void sendAudio(int type, byte[] payload) {
			enqueue(type, payload, true);
		}

		private void enqueue(int type, byte[] payload, boolean audio) {
			if (closed) {
				return;
			}
			byte[] frame = RadioFrameCodec.encode(type, 0, payload, sequence++);
			frames.addLast(frame);
			queuedBytes += frame.length;
			while (queuedBytes > maxQueuedBytes && frames.size() > 1) {
				byte[] dropped = frames.pollFirst();
				queuedBytes -= dropped.length;
			}
			notifyAll();
		}
	}
}
