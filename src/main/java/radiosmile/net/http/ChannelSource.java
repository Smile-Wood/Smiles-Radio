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
	private final byte[] silence;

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

	ChannelSource(String stationId, int bitrateKbps, int groupAnchorKbps) throws IOException {
		this.stationId = stationId;
		this.bitrateKbps = bitrateKbps;
		this.groupAnchorKbps = groupAnchorKbps;
		this.source = AudioStreamManager.openHttpSource(stationId);
		if (this.source == null) {
			throw new IOException("电台没有可用音源：" + stationId);
		}
		this.silence = SilenceMp3.template(groupAnchorKbps);
		this.lastSourceSession = source.sessionId();
		startPump();
	}

	public String stationId() {
		return stationId;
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
		sub.sendSession(sessionNonce, sessionVersion, 0);
		sub.sendTrack(source.trackIndex(), 0L);
		if (lastGain >= 0.0F) {
			sub.sendGain(lastGain);
		}
		return sub;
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
						"-f", "mp3", "-i", "pipe:0", "-vn",
						"-c:a", "libmp3lame", "-b:a", groupAnchorKbps + "k",
						"-map_metadata", "-1", "-write_xing", "0", "-id3v2_version", "0",
						"-f", "mp3", "pipe:1");
				transcodeProcess = pb.start();
			} catch (IOException e) {
				SmileSRadio.LOGGER.warn("A′ 转码进程启动失败，改用源码率透传：{}", e.getMessage());
				transcodeProcess = null;
			}
		}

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

	private boolean needsTranscode() {
		int sourceKbps = Math.round(source.bytesPerSecond() * 8.0F / 1000.0F);
		return sourceKbps <= 0 || Math.abs(sourceKbps - groupAnchorKbps) > Math.max(8, sourceKbps * 10 / 100);
	}

	private void pumpDirect() {
		int targetBps = Math.max(4096, groupAnchorKbps * 1024 / 8);
		int want = Math.max(1024, targetBps / 4);
		long nextAt = System.currentTimeMillis();
		try {
			while (!closed && !subscribers.isEmpty()) {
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
				nextAt += data.length * 1000L / targetBps;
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

	private void feedTranscoder() {
		int sourceBps = source.bytesPerSecond() > 512 ? source.bytesPerSecond() : groupAnchorKbps * 1024 / 8;
		int want = Math.max(1024, sourceBps / 4);
		long nextAt = System.currentTimeMillis();
		try (OutputStream stdin = transcodeProcess.getOutputStream()) {
			while (!closed && !subscribers.isEmpty()) {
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
				nextAt += data.length * 1000L / sourceBps;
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
		}
	}

	private void readTranscoder() {
		int targetBps = Math.max(4096, groupAnchorKbps * 1024 / 8);
		byte[] buf = new byte[Math.max(1024, targetBps / 4)];
		InputStream stdout = transcodeProcess.getInputStream();
		try {
			while (!closed && !subscribers.isEmpty()) {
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
		}
	}

	private void pumpSilence() {
		while (!closed && !subscribers.isEmpty()) {
			sleep(250);
			if (closed || subscribers.isEmpty()) {
				continue;
			}
			long quietMs = System.currentTimeMillis() - lastDataAt;
			if (quietMs < 400 && !source.isPreloadingTracks()) {
				continue;
			}
			for (Subscriber sub : subscribers.keySet()) {
				sub.sendControl(RadioFrameCodec.TYPE_SILENCE_WINDOW,
						RadioFrameCodec.silenceWindowPayload(500));
				if (silence != null) {
					sub.sendAudio(RadioFrameCodec.TYPE_KEEPALIVE_SILENCE, silence);
				}
			}
		}
	}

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
