package radiosmile.client.audio;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import radiosmile.SmileSRadio;
import radiosmile.client.config.RadioClientConfig;
import radiosmile.client.radio.ClientRadioNetwork;
import radiosmile.net.http.HttpAudioConfig;
import radiosmile.net.http.HttpKeys;
import radiosmile.net.http.RadioFrameCodec;
import radiosmile.radio.AudioFormat;

/** 客户端 HTTP 高质量音频拉流（BETA）。 */
public final class HttpAudioClient {
	private static final Map<Long, StreamTask> ACTIVE = new ConcurrentHashMap<>();
	private static final java.util.Set<Long> FALLBACK = ConcurrentHashMap.newKeySet();
	/** 迁移期间同一方块会同时有高码率旧流和低码率新流，单独登记。 */
	private static final Map<Long, Migration> MIGRATIONS = new ConcurrentHashMap<>();

	private static volatile boolean serverEnabled;
	private static volatile int serverPort;
	private static volatile String advertiseHost = "";
	private static volatile byte[] handshakeKey;
	private static volatile List<String> bitrates = List.of("128k");
	private static volatile String defaultBitrate = "128k";
	private static volatile int maxProbeMs = 5000;
	private static volatile boolean rotateNextHandshake;

	private HttpAudioClient() {
	}

	/** 由 {@code S2C_STATIONS} 的追加字段更新。 */
	public static void configure(boolean enabled, int port, String host, String key,
			String rates, String fallback, int probeMs) {
		serverEnabled = enabled;
		serverPort = port;
		advertiseHost = host == null ? "" : host.trim();
		handshakeKey = HttpKeys.parseHex16(key);
		List<String> parsed = new ArrayList<>();
		if (rates != null) {
			for (String rate : rates.split(",")) {
				String clean = rate.trim().toLowerCase(Locale.ROOT);
				if (HttpAudioConfig.bitrateKbps(clean) > 0) {
					parsed.add(clean);
				}
			}
		}
		bitrates = parsed.isEmpty() ? List.of("128k") : List.copyOf(parsed);
		defaultBitrate = fallback == null || !bitrates.contains(fallback.toLowerCase(Locale.ROOT))
				? bitrates.get(bitrates.size() - 1) : fallback.toLowerCase(Locale.ROOT);
		maxProbeMs = Math.max(1000, Math.min(5000, probeMs));
	}

	public static boolean canUse() {
		return RadioClientConfig.get().useHttpAudio && serverEnabled && serverPort > 0
				&& handshakeKey != null;
	}

	public static boolean isActive(BlockPos pos) {
		return pos != null && (ACTIVE.containsKey(pos.asLong()) || MIGRATIONS.containsKey(pos.asLong()));
	}

	public static boolean shouldFallback(BlockPos pos) {
		return pos != null && FALLBACK.contains(pos.asLong());
	}

	public static void markFallback(BlockPos pos) {
		if (pos != null) {
			FALLBACK.add(pos.asLong());
		}
	}

	/**
	 * 配置保存后调用：开启时清掉回退记录，<b>关闭时必须把正在播的方块交还 S2C</b>。
	 *
	 * <h2>为什么关掉开关不能只 stopAll()</h2>
	 * HTTP 模式下服务端是<b>空壳订阅</b>（只记状态、不建源、不推包），
	 * 而客户端的流对象还在 {@code STREAMS} 里。于是关掉开关之后：
	 * <ul>
	 *   <li>服务端那边仍按 HTTP 记账，一条 S2C 音频都不会推；</li>
	 *   <li>客户端 {@code isStreaming(pos)} 仍为 true，{@code AutoSubscriber} 既不算
	 *       「新频道」也不算「订阅缺失」，<b>永远不重订阅</b>（只有 {@code stale} 分支，
	 *       而那里刻意只点故障、不发订阅）；</li>
	 *   <li>混音器看到「玩家还想听 + 没有音源」，判定成故障，开始持续输出底噪。</li>
	 * </ul>
	 * 合起来就是用户报的现象：<b>关掉 HTTP 后一直沙沙响、收不到音频包，换台才恢复</b>
	 * （换台会重建订阅，顺带把通道切回 S2C）。
	 *
	 * <p>所以在关闭时逐个方块走 {@link ClientAudioPlayer#handOverToS2C}：
	 * 拆掉 HTTP 留下的解码器与已解码 PCM，再用 {@code useHttp=false} 重新订阅。
	 * 必须回主线程——订阅包与播放实例都只允许主线程碰。
	 */
	public static void onConfigChanged() {
		boolean enabled = RadioClientConfig.get().useHttpAudio;
		Map<Long, StreamTask> running = new ConcurrentHashMap<>(ACTIVE);
		stopAll();
		FALLBACK.clear();
		if (enabled || running.isEmpty()) {
			return;
		}
		for (StreamTask task : running.values()) {
			Minecraft.getInstance().execute(() ->
					ClientAudioPlayer.handOverToS2C(task.pos, task.stationId));
		}
		SmileSRadio.LOGGER.info("HTTP 高质量音频已关闭：{} 条流交还 S2C 通道", running.size());
	}

	public static void start(BlockPos pos, String stationId) {
		if (!canUse() || pos == null || stationId == null || FALLBACK.contains(pos.asLong())) {
			return;
		}
		long key = pos.asLong();
		StreamTask existing = ACTIVE.get(key);
		if (existing != null && existing.stationId.equals(stationId) && !existing.stopped) {
			return;
		}
		if (existing != null) {
			existing.stop();
		}
		StreamTask task = new StreamTask(pos.immutable(), stationId);
		ACTIVE.put(key, task);
		task.start();
	}

	public static void stop(BlockPos pos) {
		if (pos == null) {
			return;
		}
		Migration migration = MIGRATIONS.remove(pos.asLong());
		if (migration != null) {
			migration.cancel();
		}
		StreamTask task = ACTIVE.remove(pos.asLong());
		if (task != null) {
			task.stop();
		}
	}

	public static void stopAll() {
		for (Migration migration : new ArrayList<>(MIGRATIONS.values())) {
			migration.cancel();
		}
		MIGRATIONS.clear();
		for (StreamTask task : new ArrayList<>(ACTIVE.values())) {
			task.stop();
		}
		ACTIVE.clear();
	}

	/** HTTP 失败后转回 S2C：只切换通道，不撤销「玩家还想听」的播放意图。 */
	private static void fallbackToS2C(StreamTask task) {
		if (task.stopped) {
			return;
		}
		task.stop();
		ACTIVE.remove(task.pos.asLong(), task);
		Migration migration = MIGRATIONS.remove(task.pos.asLong());
		if (migration != null) {
			migration.cancel();
		}
		FALLBACK.add(task.pos.asLong());
		// 不能走 unsubscribeAudio()：它会清掉 REQUESTED，回退后服务端再回 OK
		// 时播放意图已经没了，底噪与自动重订阅都会失去依据。
		//
		// 也不能只发一条 useHttp=false 的订阅：这条 HTTP 流留下的解码器和
		// 已解码 PCM 还挂在播放实例上，而服务端此刻一条 S2C 包都不会推
		// （它仍按 HTTP 记账）。留着它们等于「有音源、没数据」，
		// 混音器会判定成故障并持续输出底噪。必须先把这个方块整个拆掉再重订阅。
		Minecraft.getInstance().execute(() ->
				ClientAudioPlayer.handOverToS2C(task.pos, task.stationId));
	}

	private static String bitrateText(int kbps) {
		return kbps + "k";
	}

	/** 握手响应取值：缺失返回占位符，对象/数组保留 JSON 形态。 */
	private static String jsonText(JsonObject json, String key) {
		if (json == null || !json.has(key) || json.get(key).isJsonNull()) {
			return "<缺失>";
		}
		com.google.gson.JsonElement element = json.get(key);
		return element.isJsonPrimitive() ? element.getAsString() : element.toString();
	}

	/** {@code code} 是密钥：日志只展示前 6 位，缺字段或格式非法时给占位符。 */
	private static String codePrefix(JsonObject json) {
		if (json == null || !json.has("code") || json.get("code").isJsonNull()) {
			return "<缺失>";
		}
		try {
			byte[] code = HttpKeys.parseHex16(json.get("code").getAsString());
			return code == null ? "<非法>" : HttpKeys.shortHex(code, 6);
		} catch (RuntimeException e) {
			return "<非法>";
		}
	}

	private static String baseUrl() throws IOException {
		String host = advertiseHost;
		if (host == null || host.isBlank()) {
			net.minecraft.client.multiplayer.ServerData data = Minecraft.getInstance().getCurrentServer();
			host = data == null || data.ip == null ? "127.0.0.1" : data.ip;
		}
		host = host.trim();
		if (host.startsWith("[") && host.contains("]")) {
			int end = host.indexOf(']');
			return "http://" + host.substring(0, end + 1) + ":" + serverPort;
		}
		int colon = host.lastIndexOf(':');
		if (colon > 0 && host.substring(colon + 1).chars().allMatch(Character::isDigit)) {
			host = host.substring(0, colon);
		}
		return "http://" + host + ":" + serverPort;
	}

	private static HttpURLConnection open(String url, String method) throws IOException {
		HttpURLConnection connection = (HttpURLConnection) new java.net.URL(url).openConnection();
		connection.setRequestMethod(method);
		connection.setConnectTimeout(5000);
		// 5 秒没有任何完整帧就回退；读超时必须不晚于这个判定窗。
		connection.setReadTimeout(5000);
		connection.setUseCaches(false);
		return connection;
	}

	private static byte[] readBody(HttpURLConnection connection, int limit) throws IOException {
		try (InputStream in = connection.getInputStream()) {
			byte[] data = in.readNBytes(limit + 1);
			if (data.length > limit) {
				throw new IOException("响应过长");
			}
			return data;
		}
	}

	/** 迁移确认：失败只记日志，音频切换本身已经完成，不能反过来打断播放。 */
	private static void sendAck(StreamTask task, int migrationId, String acceptedSession,
			int consumedSequence) {
		try {
			JsonObject json = new JsonObject();
			json.addProperty("migrationId", migrationId);
			json.addProperty("acceptedSession", acceptedSession);
			json.addProperty("consumedSequence", consumedSequence);
			byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
			HttpURLConnection connection = open(baseUrl() + "/ack", "POST");
			try {
				connection.setRequestProperty("X-Radio-Station", task.stationId);
				connection.setRequestProperty("X-Radio-Key", HttpKeys.hex(
						HttpKeys.subscriptionKey(task.code, task.stationId)));
				connection.setRequestProperty("X-Radio-Key-Generation", HttpKeys.hex(task.generation));
				connection.setRequestProperty("Content-Type", "application/json");
				connection.setDoOutput(true);
				connection.setFixedLengthStreamingMode(bytes.length);
				try (OutputStream out = connection.getOutputStream()) {
					out.write(bytes);
				}
				int status = connection.getResponseCode();
				if (status != 204) {
					SmileSRadio.LOGGER.debug("迁移 ACK 未被接受：{}", status);
				}
			} finally {
				connection.disconnect();
			}
		} catch (Throwable t) {
			SmileSRadio.LOGGER.debug("迁移 ACK 发送失败：{}", t.getMessage());
		}
	}

	/** 服务端主动结束这条流（重载配置、换源、重启）时的标记，与链路故障区分开。 */
	private static final class ServerEnded extends IOException {
		ServerEnded() {
			super("服务端结束流");
		}
	}

	private static final class StreamTask {
		/** 服务端主动结束后的重连次数：每轮最多静音约 3 秒，累计不到 10 秒。 */
		private static final int MAX_END_RECONNECTS = 5;
		/**
		 * 链路错误的重连次数。
		 *
		 * <p>不能是 1：服务端重载改了 {@code http_audio} 端口时，新端口要靠一次
		 * S2C 频道列表重发才能到客户端，只给一次重连根本等不到它。
		 */
		private static final int MAX_ERROR_RECONNECTS = 4;
		/** 连接维持超过这个时长就算「稳定过」，重连计数归零，避免长跑后被历史失败拖累。 */
		private static final long STABLE_MS = 10_000L;

		private final BlockPos pos;
		private final String stationId;
		/** >0 时不再测速，直接按迁移目标码率建流。 */
		private final int forcedBitrate;
		private volatile Migration migration;
		private volatile byte[] code;
		private volatile byte[] generation;
		/** 首次连接选定的档位；重连沿用，不重复测速。 */
		private volatile String chosenBitrate;
		/** 连续重连次数，收到数据并稳定一段时间后归零。 */
		private int reconnects;
		/** 测速成功时允许服务端降到最低档；测速失败则视为明确要求当前档。 */
		private volatile int flexibleKbps;
		private volatile boolean probeSucceeded;
		private volatile int lastSequence;
		private volatile boolean stopped;
		private volatile Thread thread;
		/** 当前正在读的长连接，{@link #stop()} 要靠它把阻塞的 read 踢醒。 */
		private volatile HttpURLConnection activeConnection;
		private final java.util.Set<Integer> seenSequences = ConcurrentHashMap.newKeySet();

		StreamTask(BlockPos pos, String stationId) {
			this(pos, stationId, 0, null);
		}

		StreamTask(BlockPos pos, String stationId, int forcedBitrate, Migration migration) {
			this.pos = pos;
			this.stationId = stationId;
			this.forcedBitrate = forcedBitrate;
			this.migration = migration;
		}

		void start() {
			Thread t = new Thread(this::run, "RadioSmile-HttpAudio-" + pos.asLong());
			t.setDaemon(true);
			thread = t;
			t.start();
		}

		void stop() {
			stopped = true;
			// <b>必须主动断开连接，不能只置标志 + interrupt</b>。
			//
			// {@code HttpURLConnection} 的 {@code read} 不响应线程中断：
			// 线程会一直阻塞到服务端关掉这条流为止。迁移（切码率）时旧流被 stop，
			// 服务端却因为 ACK 只清迁移记录、不关旧订阅，会继续往这条没人读的连接
			// 推数据——高码率共享源因此迟迟关不掉，客户端的线程与连接也一起泄漏。
			// disconnect 会让阻塞的 read 立刻抛 IOException，线程随即退出。
			HttpURLConnection connection = this.activeConnection;
			if (connection != null) {
				try {
					connection.disconnect();
				} catch (Throwable ignored) {
					// 断开失败不影响后续：线程仍会因 stopped 标志退出
				}
			}
			Thread t = thread;
			if (t != null) {
				t.interrupt();
			}
		}

		private void run() {
			while (!stopped) {
				// 通道已经不可用（玩家关掉了开关，或服务端撤掉了 HTTP 能力）：
				// 再重连多少次都不会通，直接交还 S2C，别让玩家先吃满退避再听底噪。
				if (!canUse()) {
					SmileSRadio.LOGGER.info("HTTP 音频已不可用，交还 S2C：{} @{}", stationId, pos);
					fallbackToS2C(this);
					return;
				}
				long attemptStart = System.currentTimeMillis();
				try {
					openAndStream();
					// 响应体正常收尾 = 这条流是服务端主动关掉的（重载配置、换源、重启），
					// 不是链路故障。必须重连：早期版本直接结束线程，结果是
					// /reload 之后 HTTP 通道彻底没声音，S2C 也没恢复——因为服务端那边
					// 仍然以为这位听众在用 HTTP，一条音频都不推。
					if (stopped) {
						return;
					}
					if (System.currentTimeMillis() - attemptStart > STABLE_MS) {
						reconnects = 0;
					}
					if (!scheduleReconnect(MAX_END_RECONNECTS, "服务端结束流")) {
						SmileSRadio.LOGGER.info("HTTP 音频服务端连续结束，回退 S2C：{} @{}", stationId, pos);
						fallbackToS2C(this);
						return;
					}
				} catch (ServerEnded ended) {
					if (stopped) {
						return;
					}
					if (System.currentTimeMillis() - attemptStart > STABLE_MS) {
						reconnects = 0;
					}
					if (!scheduleReconnect(MAX_END_RECONNECTS, "服务端发送 END")) {
						SmileSRadio.LOGGER.info("HTTP 音频服务端连续结束，回退 S2C：{} @{}", stationId, pos);
						fallbackToS2C(this);
						return;
					}
				} catch (IOException e) {
					if (stopped) {
						return;
					}
					if (System.currentTimeMillis() - attemptStart > STABLE_MS) {
						reconnects = 0;
					}
					if (!scheduleReconnect(MAX_ERROR_RECONNECTS, e.getMessage())) {
						SmileSRadio.LOGGER.info("HTTP 音频失败，回退 S2C：{} @{}（{}）",
								stationId, pos, e.getMessage());
						fallbackToS2C(this);
						return;
					}
				} catch (Throwable t) {
					if (stopped) {
						return;
					}
					SmileSRadio.LOGGER.warn("HTTP 音频异常，回退 S2C：{} @{}", stationId, pos, t);
					fallbackToS2C(this);
					return;
				}
			}
		}

		/**
		 * 退避后继续重连；返回 {@code false} 表示已到上限，调用方应当回退 S2C。
		 *
		 * <p>每次重连都重新握手：服务端重载后旧代际可能已被撤销，
		 * 拿着旧订阅密钥去连只会 403。第二次起再要一份频道列表，
		 * 把可能变过的端口与握手密钥刷新掉（改端口时配置重发是唯一的信息来源）。
		 */
		private boolean scheduleReconnect(int max, String reason) {
			if (stopped || reconnects >= max) {
				return false;
			}
			reconnects++;
			if (reconnects >= 2) {
				Minecraft.getInstance().execute(ClientRadioNetwork::requestStations);
			}
			long delay = Math.min(3000L, 300L << Math.min(3, reconnects - 1));
			SmileSRadio.LOGGER.info("HTTP 音频重连 {}/{}（{}）：{} @{}",
					reconnects, max, reason == null ? "流中断" : reason, stationId, pos);
			long deadline = System.currentTimeMillis() + delay;
			while (!stopped && System.currentTimeMillis() < deadline) {
				try {
					Thread.sleep(20L);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					return false;
				}
			}
			return !stopped;
		}

		private void openAndStream() throws IOException {
			JsonObject handshake = handshake();
			if (handshake == null) {
				throw new IOException("握手失败");
			}
			String codeHex = handshake.get("code").getAsString();
			String generationHex = handshake.get("key_generation").getAsString();
			byte[] handshakeCode = HttpKeys.parseHex16(codeHex);
			byte[] handshakeGeneration = HttpKeys.parseHex16(generationHex);
			if (handshakeCode == null || handshakeGeneration == null) {
				throw new IOException("握手响应格式错误");
			}
			this.code = handshakeCode;
			this.generation = handshakeGeneration;
			// 档位已经定过就直接沿用：重连再测速一次等于白白多静音一秒。
			String bitrate = chosenBitrate;
			if (bitrate == null) {
				if (forcedBitrate > 0) {
					bitrate = bitrateText(forcedBitrate);
				} else {
					bitrate = probe(handshakeCode, handshakeGeneration);
					if (probeSucceeded) {
						flexibleKbps = bitrates.stream().mapToInt(HttpAudioConfig::bitrateKbps)
								.filter(v -> v > 0).min().orElse(0);
					}
				}
				chosenBitrate = bitrate;
			}
			stream(handshakeCode, handshakeGeneration, bitrate);
		}

		private JsonObject handshake() throws IOException {
			String url = baseUrl() + "/statu";
			String method = rotateNextHandshake ? "POST" : "GET";
			long started = System.currentTimeMillis();
			HttpURLConnection connection = open(url, method);
			rotateNextHandshake = false;
			try {
				connection.setRequestProperty("X-Radio-Handshake", HttpKeys.hex(handshakeKey));
				int status = connection.getResponseCode();
				byte[] body = status >= 400
						? connection.getErrorStream().readAllBytes()
						: readBody(connection, 4096);
				String text = new String(body, StandardCharsets.UTF_8);
				// 解析失败仍然向上抛（行为不变），只是不再单独打日志。
				JsonObject json = JsonParser.parseString(text).getAsJsonObject();
				if (json.has("code") && json.has("key_generation")) {
					// 唯一保留的一条握手日志：code 是密钥只留前 6 位，代际是不透明值可完整打印。
					// 用 SmileSRadio.debug：调试器下升级成 INFO，直接打在控制台。
					SmileSRadio.debug("HTTP 握手：成功 耗时={}ms 代际={} code={} 档位={} 测速上限={}ms",
							System.currentTimeMillis() - started, jsonText(json, "key_generation"), codePrefix(json),
							jsonText(json, "bitrates"), jsonText(json, "max_probe_ms"));
					return json;
				}
				return null;
			} finally {
				connection.disconnect();
			}
		}

		private String probe(byte[] code, byte[] generation) throws IOException {
			long deadline = System.currentTimeMillis() + maxProbeMs;
			long bytes = 0;
			long started = System.currentTimeMillis();
			try {
				byte[] probeKey = HttpKeys.subscriptionKey(code, "_probe");
				HttpURLConnection connection = open(baseUrl() + "/probe?bytes=262144", "GET");
				try {
					connection.setRequestProperty("X-Radio-Station", "_probe");
					connection.setRequestProperty("X-Radio-Key", HttpKeys.hex(probeKey));
					connection.setRequestProperty("X-Radio-Key-Generation", HttpKeys.hex(generation));
					int status = connection.getResponseCode();
					if (status != 200) {
						// 测速失败不致命：直接落到默认档建流。
						return defaultBitrate;
					}
					long remaining = Math.max(100, deadline - System.currentTimeMillis());
					connection.setReadTimeout((int) Math.min(Integer.MAX_VALUE, remaining));
					try (InputStream in = connection.getInputStream()) {
						byte[] buf = new byte[8192];
						int n;
						while (System.currentTimeMillis() < deadline && (n = in.read(buf)) > 0) {
							bytes += n;
							if (bytes >= 262144) {
								break;
							}
						}
					}
				} finally {
					connection.disconnect();
				}
			} catch (IOException e) {
				SmileSRadio.LOGGER.debug("HTTP 测速失败，使用默认档：{}", e.getMessage());
				return defaultBitrate;
			}
			long elapsed = Math.max(1L, System.currentTimeMillis() - started);
			long kbps = bytes * 8L / elapsed;
			long target = kbps * 60L / 100L;
			String best = defaultBitrate;
			int bestRate = 0;
			for (String rate : bitrates) {
				int value = HttpAudioConfig.bitrateKbps(rate);
				if (value <= target && value > bestRate) {
					best = rate;
					bestRate = value;
				}
			}
			if (bestRate == 0) {
				long min = Long.MAX_VALUE;
				for (String rate : bitrates) {
					int value = HttpAudioConfig.bitrateKbps(rate);
					if (Math.abs(value - target) < min) {
						min = Math.abs(value - target);
						best = rate;
					}
				}
			}
			probeSucceeded = true;
			return best;
		}

		private void stream(byte[] code, byte[] generation, String bitrate) throws IOException {
			String url = baseUrl() + "/" + URLEncoder.encode(stationId, StandardCharsets.UTF_8);
			HttpURLConnection connection = open(url, "GET");
			// 登记为「正在读的长连接」：stop() 需要它来踢醒阻塞的 read（见 stop 的注释）。
			this.activeConnection = connection;
			byte[] subKey = HttpKeys.subscriptionKey(code, stationId);
			connection.setRequestProperty("X-Radio-Station", stationId);
			connection.setRequestProperty("X-Radio-Key", HttpKeys.hex(subKey));
			connection.setRequestProperty("X-Radio-Key-Generation", HttpKeys.hex(generation));
			connection.setRequestProperty("X-Radio-Bitrate", bitrate);
			if (flexibleKbps > 0) {
				connection.setRequestProperty("X-Radio-Flexible-Bitrate", bitrateText(flexibleKbps));
			}
			int status = connection.getResponseCode();
			if (status == 403) {
				// 连续 403 才回退；这里先轮换一次握手码重试。
				rotateNextHandshake = true;
				connection.disconnect();
				JsonObject fresh = handshake();
				if (fresh == null) {
					throw new IOException("403 后握手失败");
				}
				byte[] newCode = HttpKeys.parseHex16(fresh.get("code").getAsString());
				byte[] newGen = HttpKeys.parseHex16(fresh.get("key_generation").getAsString());
				if (newCode == null || newGen == null) {
					throw new IOException("403 后握手格式错误");
				}
				this.code = newCode;
				this.generation = newGen;
				connection = open(url, "GET");
				this.activeConnection = connection;
				connection.setRequestProperty("X-Radio-Station", stationId);
				connection.setRequestProperty("X-Radio-Key",
						HttpKeys.hex(HttpKeys.subscriptionKey(newCode, stationId)));
				connection.setRequestProperty("X-Radio-Key-Generation", HttpKeys.hex(newGen));
				connection.setRequestProperty("X-Radio-Bitrate", bitrate);
				if (flexibleKbps > 0) {
					connection.setRequestProperty("X-Radio-Flexible-Bitrate", bitrateText(flexibleKbps));
				}
				status = connection.getResponseCode();
				if (status == 403) {
					connection.disconnect();
					throw new IOException("连续 403");
				}
			}
			if (status != 200) {
				connection.disconnect();
				if (status == 409) {
					// 服务端不认这个档位了（重载改过 bitrates / default_bitrate）：
					// 丢掉已选档位，下次重连重新测速。
					chosenBitrate = null;
				}
				throw new IOException("音频响应 " + status);
			}
			String sessionHeader = connection.getHeaderField("X-Radio-Session");
			final String[] session = {sessionHeader};
			RadioFrameCodec.Decoder decoder = new RadioFrameCodec.Decoder();
			long lastFrameAt = System.currentTimeMillis();
			try (InputStream in = connection.getInputStream()) {
				byte[] buf = new byte[16384];
				int n;
				while (!stopped && (n = in.read(buf)) > 0) {
					decoder.feed(buf, 0, n);
					RadioFrameCodec.Frame frame;
					while (!stopped && (frame = decoder.next()) != null) {
						// 合法静音帧也刷新这里；5 秒没有「任何完整帧」才判无信号。
						lastFrameAt = System.currentTimeMillis();
						handle(frame, session, bitrate);
					}
					if (System.currentTimeMillis() - lastFrameAt > 5000L) {
						throw new IOException("5 秒没有有效帧");
					}
				}
			} finally {
				if (this.activeConnection == connection) {
					this.activeConnection = null;
				}
				connection.disconnect();
			}
		}

		private void handle(RadioFrameCodec.Frame frame, String[] session, String bitrate)
				throws IOException {
			lastSequence = frame.sequence();
			byte[] payload = frame.payload();
			switch (frame.type()) {
				case RadioFrameCodec.TYPE_PROGRAM, RadioFrameCodec.TYPE_KEEPALIVE_SILENCE -> {
					Migration active = migration;
					if (active != null && active.switched && active.targetTask != this) {
						// 迁移完成后旧高码率流可能还有在途帧：绝不能再喂进同一解码器。
						return;
					}
					if (active != null && active.targetTask == this && !active.switched) {
						active.onPrimingFrame(frame, session[0]);
						return;
					}
					if (seenSequences.add(frame.sequence()) && seenSequences.size() > 2048) {
						seenSequences.clear();
						seenSequences.add(frame.sequence());
					}
					// 自然换曲由连续 MP3 字节流承载，不用 trackIndex 触发重建；
					// 真正的字节流跳变由 SESSION 帧表达。
					ClientAudioPlayer.enqueueHttp(pos, stationId, 0, session[0], payload);
				}
				case RadioFrameCodec.TYPE_SILENCE_WINDOW -> {
					if (payload.length >= 4) {
						int millis = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).getInt();
						PcmSink.INSTANCE.beginTransitionSilence(Math.max(0, millis));
					}
				}
				case RadioFrameCodec.TYPE_OUTPUT_GAIN -> {
					if (payload.length >= 8) {
						ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
						float gain = buf.getFloat();
						int hash = buf.getInt();
						if (hash == HttpKeys.stationHash(stationId)) {
							PcmSink.INSTANCE.setStreamGain(pos.asLong(), stationId, gain);
						}
					}
				}
				case RadioFrameCodec.TYPE_SESSION -> {
					if (payload.length >= 16) {
						session[0] = HttpKeys.hex(Arrays.copyOf(payload, 16));
					}
				}
				case RadioFrameCodec.TYPE_KEY_ROTATED -> rotateNextHandshake = true;
				case RadioFrameCodec.TYPE_MIGRATE -> {
					if (payload.length >= 20) {
						ByteBuffer buf = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN);
						int migrationId = buf.getInt();
						buf.getLong();  // sourcePositionMs：首版以节目位置对齐，暂不跳转
						buf.getLong();  // targetPositionMs：同上
						int targetKbps = buf.getShort() & 0xFFFF;
						if (targetKbps > 0) {
							beginMigration(migrationId, targetKbps);
						}
					}
				}
				case RadioFrameCodec.TYPE_END -> throw new ServerEnded();
				default -> SmileSRadio.LOGGER.debug("忽略未知 HTTP 音频帧：{}", frame.type());
			}
		}

		/** 收到 MIGRATE：旧流继续供数，另开低码率流预热。 */
		private void beginMigration(int migrationId, int targetKbps) {
			long key = pos.asLong();
			Migration existing = MIGRATIONS.get(key);
			if (existing != null && existing.migrationId == migrationId) {
				return;
			}
			if (existing != null) {
				existing.cancel();
			}
			Migration migration = new Migration(key, migrationId, this, pos, stationId);
			this.migration = migration;
			MIGRATIONS.put(key, migration);
			migration.startTarget(targetKbps);
			SmileSRadio.LOGGER.info("开始 HTTP 音频降档迁移：{} -> {}k（migrationId={}）",
					stationId, targetKbps, migrationId);
		}
	}

	/**
	 * 一次跨码率迁移的状态。
	 *
	 * <p>旧流在 ACK 前保持供数；新流先攒够 2 个节目帧或 500 ms 作为「确实通了」的证据，
	 * 然后<b>丢掉这些预热帧</b>、直接把后续帧接到旧流的时间线上（见 {@link #switchTo}）。
	 * 两条流都不全速追赶，避免弱网被瞬时双压。
	 */
	private static final class Migration {
		private final long key;
		private final int migrationId;
		private final StreamTask oldTask;
		private final BlockPos pos;
		private final String stationId;
		private final List<RadioFrameCodec.Frame> primed = new ArrayList<>();
		private volatile StreamTask targetTask;
		private volatile boolean switched;
		private volatile long firstFrameAt;

		Migration(long key, int migrationId, StreamTask oldTask, BlockPos pos, String stationId) {
			this.key = key;
			this.migrationId = migrationId;
			this.oldTask = oldTask;
			this.pos = pos;
			this.stationId = stationId;
		}

		void startTarget(int bitrateKbps) {
			StreamTask task = new StreamTask(pos, stationId, bitrateKbps, this);
			targetTask = task;
			task.start();
		}

		synchronized void onPrimingFrame(RadioFrameCodec.Frame frame, String sessionId) {
			if (switched || targetTask == null) {
				return;
			}
			int type = frame.type();
			if (type != RadioFrameCodec.TYPE_PROGRAM && type != RadioFrameCodec.TYPE_KEEPALIVE_SILENCE) {
				return;
			}
			if (primed.size() < 16) {
				primed.add(frame);
			}
			if (type != RadioFrameCodec.TYPE_PROGRAM) {
				return;
			}
			if (firstFrameAt <= 0L) {
				firstFrameAt = System.currentTimeMillis();
			}
			int programs = 0;
			for (RadioFrameCodec.Frame primedFrame : primed) {
				if (primedFrame.type() == RadioFrameCodec.TYPE_PROGRAM) {
					programs++;
				}
			}
			if (programs >= 2 || System.currentTimeMillis() - firstFrameAt >= 500L) {
				switchTo(sessionId);
			}
		}

		/**
		 * 预热帧里<b>最后一个节目帧</b>（跳过静音保活帧）。
		 *
		 * <p>只留这一帧：它离切换点最近，重复量最小；静音保活帧绝不能当衔接——
		 * 那会在切档处插进一段真静音，听感是「咔」的一下断掉。
		 */
		private RadioFrameCodec.Frame lastProgramFrame() {
			for (int i = primed.size() - 1; i >= 0; i--) {
				RadioFrameCodec.Frame frame = primed.get(i);
				if (frame.type() == RadioFrameCodec.TYPE_PROGRAM) {
					return frame;
				}
			}
			return null;
		}

		private synchronized void switchTo(String sessionId) {
			if (switched || MIGRATIONS.get(key) != this) {
				// 退订 / 配置关闭 / 回退都可能已经取消这次迁移。
				switched = true;
				return;
			}
			switched = true;
			// <b>不重放全部预热帧</b>（这是「切码率时跳一下」的直接来源）。
			//
			// 新流是按「建连那一刻的实时节目位置」开始推的，旧流也一直在推实时位置，
			// 两条流承载的是<b>同一段音乐</b>。primed 里攒的这 2 帧（约 500 ms）
			// 是建连之后、切换之前收到的，而这段时间旧流早已播过——
			// 把它们全灌进同一个解码器，等于把这段音乐<b>再播一遍</b>，
			// 听感就是「切档时卡一下 / 重复半秒」。
			//
			// 但也不能全丢：旧流停下时混音器里通常还压着几百毫秒已解码的 PCM，
			// 而新流的下一帧是「建连 500 ms 之后」的内容。全丢 = 直接跳过这半秒，
			// 听感是「音乐缺一小段」。保留<b>最后一个节目帧</b>作为衔接，
			// 让重叠量与缓冲深度大致相当（一两帧以内），比缺口更容易被听漏。
			RadioFrameCodec.Frame bridge = lastProgramFrame();
			primed.clear();
			if (bridge != null) {
				ClientAudioPlayer.enqueueHttp(pos, stationId, 0, sessionId, bridge.payload());
			}
			ACTIVE.remove(key, oldTask);
			if (targetTask != null) {
				targetTask.migration = null;
				ACTIVE.put(key, targetTask);
			}
			// 旧流在 ACK 前始终没有停；此刻才断开，避免切换瞬间无声。
			oldTask.stop();
			// <b>不要插过渡静音窗</b>：{@code beginTransitionSilence} 是给「换台」用的
			// 拟音间隙（旧台已经断开、新台还没来）。迁移是同一条节目换编码档位，
			// 玩家的预期是<b>连续</b>的；插 100 ms 静音在听感上就是一声断点。
			StreamTask ackTask = targetTask == null ? oldTask : targetTask;
			sendAck(ackTask, migrationId, sessionId, oldTask.lastSequence);
			MIGRATIONS.remove(key, this);
		}

		void cancel() {
			switched = true;
			if (oldTask != null) {
				oldTask.migration = null;
				oldTask.stop();
			}
			if (targetTask != null) {
				targetTask.migration = null;
				targetTask.stop();
			}
			MIGRATIONS.remove(key, this);
		}
	}
}
