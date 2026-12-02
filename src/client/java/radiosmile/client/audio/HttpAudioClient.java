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

import com.google.gson.JsonArray;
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

	/**
	 * 「曲目下载中止」事件轮询线程（低21 的 HTTP 适配）。
	 *
	 * <p>S2C 通道有实时的 {@code S2C_TRACK_ABORT} 包；HTTP 通道的音频是连续字节流，
	 * 服务端无法往里插事件，只能客户端低频轮询 {@code GET /events} 领走——
	 * 每条流一个 3 秒周期的轻量 GET（几十字节 JSON），命中自己频道就起调台噪掩盖。
	 */
	private static final java.util.concurrent.ScheduledExecutorService EVENT_POLLER =
			java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
				Thread t = new Thread(r, "RadioSmile-HttpEvents");
				t.setDaemon(true);
				return t;
			});
	/** 事件轮询周期（秒）。 */
	private static final int EVENT_POLL_SECONDS = 3;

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

	/**
	 * 图标的 HTTP 根地址；服务端没开 HTTP 时返回 {@code null}。
	 *
	 * <p>不要求握手密钥：{@code /icon} 是公开的图片端点，玩家界面还没连上音频、
	 * 或者关掉了「高质量音频」开关时，图标照样可以走这条路，省下 MC 主通道的流量。
	 */
	public static String iconBase() {
		if (!serverEnabled || serverPort <= 0) {
			return null;
		}
		try {
			return baseUrl();
		} catch (IOException e) {
			return null;
		}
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
	 * 上次真正生效的 HTTP 开关值。
	 *
	 * <p>配置页<b>每保存一次</b>都会走到 {@link #onConfigChanged()}，而改的通常是
	 * 别的项（图标、缓冲、带宽）。用这个值判断「这次保存到底有没有动开关」，
	 * 没动就什么都不做。{@code null} 表示还没记录过，第一次保存不算变更。
	 */
	private static volatile Boolean appliedHttpAudio;

	/**
	 * 配置保存后调用：<b>只有开关真的从开变关</b>时才拆流并交还 S2C。
	 *
	 * <p>从关变开只清回退记录；开关没变（改的是别的项）时一条流都不碰。
	 *
	 * <h2>为什么「开关没变」也必须完全不动</h2>
	 * 早期这里无条件 {@code stopAll()}：玩家在配置页动一下<b>任何</b>开关
	 * （比如打开「快速图标」），整条 HTTP 通道就被掐断，而且没有任何地方会
	 * 把它重新拉起来——服务端仍按 HTTP 记账、一条 S2C 包都不推，
	 * 客户端 {@code STREAMS} 里还留着播放实例，{@code AutoSubscriber} 判定
	 * 「订阅没缺」。表现出来的就是<b>保存配置后彻底没声音，换台才恢复</b>。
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
		Boolean previous = appliedHttpAudio;
		appliedHttpAudio = enabled;
		if (enabled) {
			// 打开（或本来就开着）：清掉回退记录，允许重新尝试 HTTP，
			// 但正在跑的流一条都不动。
			//
			// <b>「关→开不自动升级在用的方块」是刻意行为</b>：正在用 S2C 的方块
			// 要等换台/重进世界才走 HTTP——不做静默升级，避免听感突变。
			FALLBACK.clear();
			return;
		}
		if (Boolean.FALSE.equals(previous)) {
			// 本来就关着，这次保存改的是别的项：不动流。
			return;
		}
		Map<Long, StreamTask> running = new ConcurrentHashMap<>(ACTIVE);
		stopAll();
		FALLBACK.clear();
		if (running.isEmpty()) {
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
		JsonObject json = new JsonObject();
		json.addProperty("migrationId", migrationId);
		json.addProperty("acceptedSession", acceptedSession);
		json.addProperty("consumedSequence", consumedSequence);
		postAck(task, json, "迁移 ACK");
	}

	/**
	 * 告诉服务端「这次迁移我放弃了」。
	 *
	 * <p>必须发：服务端在发出 MIGRATE 时就给这条订阅打了「已迁过」的标记，
	 * 不撤销的话它<b>永远不会</b>再收到降档指令。而 {@code /ack} 的正常语义是
	 * 「我切过去了，把旧订阅摘掉」——用它来报失败等于迁移没成还赔掉旧流。
	 *
	 * @return 是否真的把消息发出去了（发不出去也不影响音频，服务端 5 秒后会自然过期）
	 */
	private static void sendAbort(StreamTask task, int migrationId) {
		if (task == null) {
			return;
		}
		JsonObject json = new JsonObject();
		json.addProperty("migrationId", migrationId);
		json.addProperty("result", "abort");
		postAck(task, json, "迁移放弃");
	}

	private static void postAck(StreamTask task, JsonObject json, String what) {
		try {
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
					SmileSRadio.LOGGER.debug("{} 未被接受：{}", what, status);
				}
			} finally {
				connection.disconnect();
			}
		} catch (Throwable t) {
			SmileSRadio.LOGGER.debug("{} 发送失败：{}", what, t.getMessage());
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

		/**
		 * 收到一个静音保活帧时，为混音器打开的过渡窗（毫秒）。
		 *
		 * <p>取值与服务端静音模板的时长一致（500 ms）：服务端每 500 ms 发一帧，
		 * 客户端每收到一帧就把窗口顺延同样长度，于是「链路活着但暂时没节目」的整段时间
		 * 都被这个窗覆盖，混音器不会把正常的静音窗当成弱网去响底噪。
		 */
		private static final int SILENCE_FRAME_MILLIS = 500;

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
		/**
		 * 当前正在播的那一首在本轮内的序号（来自服务端 {@code TRACK} 帧）。
		 *
		 * <h2>为什么这条流<b>必须</b>跟着换曲序号走</h2>
		 * 早期这里恒传 0，理由写的是「自然换曲由连续 MP3 字节流承载，不用重建解码器」。
		 * 那个假设是错的：JLayer 首帧之后会切到 {@code STRICT_SYNC}，而
		 * {@code syncword = header & 0xFFF80CC0} <b>把码率索引、采样率、声道模式都算在内</b>
		 * （见 jlayer {@code Header.read_header}）。播放列表里两首曲子的<b>码率不同</b>
		 * （典型：320k 原曲接 128k 转码产物）时，解码器此后<b>永远</b>匹配不上同步字：
		 * 不抛异常、不产帧、线程也不死，字节全被 {@code do{}while(!sync)} 吃掉。
		 * 客户端要等 {@code STALL_BYTES}(128 KB) 才判定僵死并重建——
		 * 128 kbps 下那是<b>八秒</b>的完全静音：听感正是「换歌延迟特别大」，
		 * 这段时间抖动缓冲被抽干，混音器同时把弱网底噪拉满。
		 *
		 * <p>所以 HTTP 通道也要像 S2C 一样按换曲序号重建解码器：
		 * {@code ClientAudioPlayer.handleChunk} 的 {@code trackChanged} 分支会换掉解码器，
		 * 但<b>不</b> flush 抖动缓冲（旧曲尾巴继续播完），只开一个很短的过渡窗。
		 */
		private volatile int trackIndex;
		private volatile boolean stopped;
		private volatile Thread thread;
		/** 当前正在读的长连接，{@link #stop()} 要靠它把阻塞的 read 踢醒。 */
		private volatile HttpURLConnection activeConnection;
		/** 事件轮询任务句柄，stop 时撤销。 */
		private volatile java.util.concurrent.ScheduledFuture<?> eventPollFuture;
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
			// 挂上「曲目下载中止」事件轮询（见 EVENT_POLLER 的说明）；
			// 服务端领走即清空，所以每条流各自轮询、各自命中自己的频道。
			eventPollFuture = EVENT_POLLER.scheduleWithFixedDelay(this::pollAbortEvents,
					EVENT_POLL_SECONDS, EVENT_POLL_SECONDS, TimeUnit.SECONDS);
		}

		void stop() {
			stopped = true;
			java.util.concurrent.ScheduledFuture<?> poll = eventPollFuture;
			if (poll != null) {
				poll.cancel(false);
			}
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
						if (abortMigrationIfPriming("服务端反复结束新流")) {
							return;
						}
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
						if (abortMigrationIfPriming("服务端反复发送 END")) {
							return;
						}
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
						if (abortMigrationIfPriming("新流重连失败：" + e.getMessage())) {
							return;
						}
						SmileSRadio.LOGGER.info("HTTP 音频失败，回退 S2C：{} @{}（{}）",
								stationId, pos, e.getMessage());
						fallbackToS2C(this);
						return;
					}
				} catch (Throwable t) {
					if (stopped) {
						return;
					}
					if (abortMigrationIfPriming("新流异常：" + t)) {
						return;
					}
					SmileSRadio.LOGGER.warn("HTTP 音频异常，回退 S2C：{} @{}", stationId, pos, t);
					fallbackToS2C(this);
					return;
				}
			}
		}

		/**
		 * 迁移的<b>新流</b>彻底失败时：放弃这次迁移，旧流照常播，不拖累整条通道。
		 *
		 * <h2>为什么不能直接回退 S2C</h2>
		 * 迁移期间同一方块上有两条流：正在出声的旧高码率流、还在预热的新低码率流。
		 * 新流失败（低码率共享组起不来、ffmpeg 转码没就绪、端口抖动）时，
		 * 旧流<b>完好无损</b>，玩家本来可以继续按原码率听。
		 * 早期这里直接走 {@link #fallbackToS2C}，两个后果都很难看：
		 * <ul>
		 *   <li>它会把<b>旧流一起 stop</b>（见 fallbackToS2C 里的 migration.cancel），
		 *       本来没出问题的那条流也被关掉；</li>
		 *   <li>整条通道降级成 S2C，音质直接掉一档，还要走一遍拆音源/重订阅。</li>
		 * </ul>
		 * 更要紧的是观感：玩家听到的是「本来好好的，一降档就断断续续」——
		 * 而真正的原因只是一次可以安全放弃的优化。
		 *
		 * @return {@code true} 表示这条任务只是迁移的探路者、已经退出，调用方应直接返回
		 */
		private boolean abortMigrationIfPriming(String reason) {
			Migration active = migration;
			if (active == null) {
				return false;
			}
			return active.abort(this, reason);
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

		/**
		 * 领一次「曲目下载中止」事件（低21 的 HTTP 适配）。
		 *
		 * <p>命中本任务的频道就在对应收音机方位起一段调台噪——与 S2C 通道收到
		 * {@code S2C_TRACK_ABORT} 的行为保持一致。轮询本身失败完全静默：
		 * 这只是掩盖音的数据源，绝不能反过来影响音频流。
		 */
		private void pollAbortEvents() {
			if (stopped || !canUse() || handshakeKey == null) {
				return;
			}
			try {
				HttpURLConnection connection = open(baseUrl() + "/events", "GET");
				try {
					connection.setRequestProperty("X-Radio-Handshake", HttpKeys.hex(handshakeKey));
					int status = connection.getResponseCode();
					if (status != 200) {
						return;
					}
					byte[] body = readBody(connection, 4096);
					JsonObject json = JsonParser.parseString(
							new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
					if (!json.has("aborts")) {
						return;
					}
					JsonArray aborts = json.getAsJsonArray("aborts");
					for (int i = 0; i < aborts.size(); i++) {
						JsonObject item = aborts.get(i).getAsJsonObject();
						if (!item.has("station")) {
							continue;
						}
						if (this.stationId.equals(item.get("station").getAsString())) {
						SmileSRadio.LOGGER.info("{} 的曲目下载中断，播放已跳下一首（调台噪已掩盖）",
								this.stationId);
						PcmSink.INSTANCE.playTuningNoise(this.pos);
							break;
						}
					}
				} finally {
					connection.disconnect();
				}
			} catch (Throwable t) {
				SmileSRadio.LOGGER.debug("事件轮询失败（忽略）：{}", t.toString());
			}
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
				case RadioFrameCodec.TYPE_PROGRAM -> {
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
					// 换曲序号随帧一起下来：客户端据此在喂<b>新曲第一个字节之前</b>
					// 换掉解码器（见 {@link #trackIndex} 的注释）。这里只记序号，
					// 真正的重建发生在 {@code ClientAudioPlayer.handleChunk}。
					ClientAudioPlayer.enqueueHttp(pos, stationId, trackIndex, session[0], payload);
				}
				case RadioFrameCodec.TYPE_KEEPALIVE_SILENCE -> {
					// <b>静音保活帧绝不能喂进解码器。</b>
					//
					// 它是服务端用「组锚点码率 + 44100 Hz 立体声」现生成的 MP3，而节目流
					// 的采样率、声道、码率索引都可能与它不同。JLayer 首帧之后是
					// {@code STRICT_SYNC}，其 {@code syncword = header & 0xFFF80C00}
					// <b>把码率索引与采样率都算在内</b>：一旦插进一帧不匹配的静音，
					// 之后<b>所有</b>节目字节都再也匹配不上，不抛异常、不产帧、线程也不死。
					// 客户端要等僵死判据（或换曲）才重建，这段时间就是「切歌先是没声、
					// 接着沙沙响、再等好几秒才接上」。
					//
					// 而静音帧本来要提供的东西，客户端<b>并不需要</b>：
					// 混音器没有数据时输出的是数字 0，和真静音完全等价；
					// 「别把这个空窗当弱网」由 {@code SILENCE_WINDOW} 帧
					// （{@code beginTransitionSilence}）负责，本来就有独立通路。
					// 所以这里只留「链路还活着」这一个语义。
					Migration active = migration;
					if (active != null) {
						if (active.switched && active.targetTask != this) {
							// 已切换后旧流的残帧：连过渡窗都不该由它来续。
							return;
						}
						if (active.targetTask == this && !active.switched) {
							// 预热期只想知道「新流确实在出帧」，同样不喂解码器。
							active.onPrimingFrame(frame, session[0]);
							return;
						}
					}
					PcmSink.INSTANCE.beginTransitionSilence(SILENCE_FRAME_MILLIS);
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
				case RadioFrameCodec.TYPE_TRACK -> {
					// payload = [trackIndex:int32][positionMillis:int64]
					if (payload.length >= 4) {
						trackIndex = ByteBuffer.wrap(payload).order(ByteOrder.BIG_ENDIAN).getInt();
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
						long sourcePos = buf.getLong();
						long targetPos = buf.getLong();
						int targetKbps = buf.getShort() & 0xFFFF;
						if (targetKbps > 0) {
							beginMigration(migrationId, targetKbps, sourcePos, targetPos);
						}
					}
				}
				case RadioFrameCodec.TYPE_END -> throw new ServerEnded();
				default -> SmileSRadio.LOGGER.debug("忽略未知 HTTP 音频帧：{}", frame.type());
			}
		}

		/** 收到 MIGRATE：旧流继续供数，另开低码率流预热。 */
		private void beginMigration(int migrationId, int targetKbps, long sourcePos, long targetPos) {
			long key = pos.asLong();
			Migration existing = MIGRATIONS.get(key);
			if (existing != null && existing.migrationId == migrationId) {
				return;
			}
			if (existing != null) {
				existing.cancel();
			}
			Migration migration = new Migration(key, migrationId, this, pos, stationId,
					sourcePos, targetPos);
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
		/** 服务端给出的两条流的节目位置（毫秒，未知为 -1），只用于校验与留痕。 */
		private final long sourcePos;
		private final long targetPos;
		private final List<RadioFrameCodec.Frame> primed = new ArrayList<>();
		/**
		 * 预热期间收到的<b>最新一个节目帧</b>。
		 *
		 * <p>单独存一份，不受 {@link #primed} 的长度上限约束：新流起步时若先来一串
		 * 静音保活帧，那个列表会被静音占满，之后真正的节目帧一个都进不去，
		 * 切换时 {@code lastProgramFrame()} 只能返回 {@code null} —— 衔接帧丢失，
		 * 听感就是「切档处缺一小段」。
		 */
		private RadioFrameCodec.Frame lastProgram;
		private volatile StreamTask targetTask;
		private volatile int targetKbps;
		private volatile boolean switched;
		private volatile boolean aborted;
		private volatile long firstFrameAt;

		Migration(long key, int migrationId, StreamTask oldTask, BlockPos pos, String stationId,
				long sourcePos, long targetPos) {
			this.key = key;
			this.migrationId = migrationId;
			this.oldTask = oldTask;
			this.pos = pos;
			this.stationId = stationId;
			this.sourcePos = sourcePos;
			this.targetPos = targetPos;
		}

		void startTarget(int bitrateKbps) {
			targetKbps = bitrateKbps;
			StreamTask task = new StreamTask(pos, stationId, bitrateKbps, this);
			targetTask = task;
			task.start();
		}

		synchronized void onPrimingFrame(RadioFrameCodec.Frame frame, String sessionId) {
			if (switched || aborted || targetTask == null) {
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
			lastProgram = frame;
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
				// <b>旧流还得留够衔接余量</b>：切过去之后新流是按实时节奏来的，
				// 旧流缓冲里压着的那几百毫秒就是唯一的缓冲。见底时切换，
				// 混音器下一块就没数据，听感是切档处一截空白。
				// 缓冲实在回不上来（上游本身在抖）也不能无限等，2 秒后照切。
				int buffered = PcmSink.INSTANCE.bufferedMillis(pos.asLong());
				if (buffered >= MIN_HANDOVER_BUFFER_MILLIS
						|| System.currentTimeMillis() - firstFrameAt >= 2000L) {
					switchTo(sessionId, buffered);
				}
			}
		}

		/** 切换时旧流至少要留下的缓冲（毫秒）。 */
		private static final int MIN_HANDOVER_BUFFER_MILLIS = 200;

		/**
		 * 预热帧里<b>最后一个节目帧</b>（跳过静音保活帧）。
		 *
		 * <p>只留这一帧：它离切换点最近，重复量最小；静音保活帧绝不能当衔接——
		 * 那会在切档处插进一段真静音，听感是「咔」的一下断掉。
		 *
		 * <p>取自 {@link #lastProgram} 而不是扫描 {@link #primed}：新流起步时若先来一串
		 * 静音保活帧，列表会被静音占满，真正的节目帧再也进不去，扫描只能得到
		 * {@code null}，衔接帧就这么丢了。
		 */
		private RadioFrameCodec.Frame lastProgramFrame() {
			return lastProgram;
		}

		private synchronized void switchTo(String sessionId, int bufferedMillis) {
			if (switched || MIGRATIONS.get(key) != this) {
				// 退订 / 配置关闭 / 回退都可能已经取消这次迁移。
				switched = true;
				return;
			}
			if (aborted) {
				return;
			}
			// <b>位置校验</b>：两个共享组各自持有一个 AudioSource，节目位置并不天然相等。
			// 差得远说明两条流根本不是同一段节目（例如低档源刚定位到别的曲目），
			// 这时候切过去就是「跳一大段」或「来回打转」。宁可放弃这次降档——
			// 降档只是省 CPU 的优化，听感才是底线。
			if (sourcePos > 0L && targetPos > 0L) {
				long drift = Math.abs(targetPos - sourcePos);
				if (drift > MAX_MIGRATION_DRIFT_MILLIS) {
					aborted = true;
					MIGRATIONS.remove(key, this);
					SmileSRadio.LOGGER.info(
							"放弃 HTTP 音频降档迁移：两条流节目位置差 {} ms（{} vs {}），"
									+ "切换会跳段，保持原码率 @{}",
							drift, sourcePos, targetPos, pos);
					if (targetTask != null) {
						targetTask.migration = null;
						targetTask.stop();
					}
					if (oldTask != null) {
						oldTask.migration = null;   // 旧流从未停过，恢复供数即可
					}
					sendAbort(targetTask != null ? targetTask : oldTask, migrationId);
					return;
				}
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
				// 迁移不换曲，两条流的曲目序号必然相同；用新流的（它刚从订阅响应里拿到最新值）。
				int bridgeTrack = targetTask != null ? targetTask.trackIndex : oldTask.trackIndex;
				ClientAudioPlayer.enqueueHttp(pos, stationId, bridgeTrack, sessionId, bridge.payload());
			}
			// 切换点必须能事后复盘：位置差是「两条流是否同一段节目」的唯一证据，
			// 缓冲深度是「衔接后会不会立刻断粮」的唯一证据。两者都不打日志的话，
			// 下次再有人报「切档后声音碎了」，只能靠猜。
			SmileSRadio.debug("HTTP 迁移切换：{} {}k 位置 {}->{}，旧流缓冲 {} ms，衔接帧 {} B",
					stationId, targetKbps, sourcePos, targetPos, bufferedMillis,
					bridge == null ? 0 : bridge.payload().length);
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

		/**
		 * 允许的最大节目位置偏差（毫秒）。
		 *
		 * <p>两个共享组各自读同一个文件、按同一个基准定位，正常应在几百毫秒内；
		 * 转码管道本身也有百毫秒级延迟，所以留到 1.5 秒。超过它就不是「同一个位置」，
		 * 而是「两条不同的节目」，切过去必然跳段。
		 */
		private static final long MAX_MIGRATION_DRIFT_MILLIS = 1500L;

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

		/**
		 * <b>放弃这次迁移</b>：旧流继续原码率播放，新流与迁移登记一起撤掉。
		 *
		 * <p>与 {@link #cancel()} 的区别只有一条，但很关键：
		 * {@code cancel()} 会把<b>旧流也停掉</b>（那是「用户退订/关通道」的语义），
		 * 而这里旧流是健康的、玩家还在听，绝不能连坐。所以只把旧流身上的
		 * {@code migration} 标记摘掉，它的帧照常流向解码器。
		 *
		 * @param reporter 发起放弃的那条任务（通常是失败的新流），只用于日志与兜底发消息
		 * @param reason   放弃原因，直接写进日志便于服主定位
		 * @return 是否真的执行了放弃（{@code false} 表示已经切换过或早已放弃）
		 */
		boolean abort(StreamTask reporter, String reason) {
			StreamTask old;
			synchronized (this) {
				if (switched || aborted) {
					return false;
				}
				aborted = true;
				MIGRATIONS.remove(key, this);
				StreamTask target = targetTask;
				if (target != null) {
					target.migration = null;
					target.stop();
				}
				old = oldTask;
				if (old != null) {
					old.migration = null;   // 旧流一直在供数，摘掉标记即恢复正常
				}
			}
			SmileSRadio.LOGGER.info("放弃 HTTP 音频降档迁移（{}）：{} -> {}k，旧流继续 @{}",
					reason, stationId, targetKbps, pos);
			// 必须告诉服务端，否则这条订阅带着「已迁过」的标记，此后永远不会再降档。
			// 用<b>新流</b>的凭据发（它刚握过手，代际最新）；新流连握手都没走完时退回旧流的。
			StreamTask auth = (reporter != null && reporter.code != null
					&& reporter.generation != null) ? reporter : old;
			sendAbort(auth, migrationId);
			return true;
		}
	}
}
