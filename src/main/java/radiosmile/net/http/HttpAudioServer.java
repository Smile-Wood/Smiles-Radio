package radiosmile.net.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;

import radiosmile.SmileSRadio;
import radiosmile.radio.HttpAudioRuntime;
import radiosmile.radio.RadioStation;
import radiosmile.radio.RadioStationRegistry;

/**
 * HTTP 高质量音频服务。
 *
 * <p>只传输音频字节与 {@code RSF1} 帧；订阅状态、距离/方块校验、音量仍由既有 S2C
 * 通道负责。HTTP 服务失败不会影响 S2C。
 */
public final class HttpAudioServer {
	private static HttpServer server;
	private static ExecutorService executor;
	private static String signature = "";
	private static volatile int boundPort;
	private static final AtomicInteger ACTIVE_SESSIONS = new AtomicInteger();
	private static final Map<Object, ChannelSourceRegistry.TrackedSubscriber> LIVE = new ConcurrentHashMap<>();

	/** 一条待领取的中止事件：频道 id + 记录时刻。 */
	record AbortEvent(String stationId, long at) {
	}

	/**
	 * 「曲目下载中止」事件队列（低21 的 HTTP 适配）：玩家 UUID -> 待领取事件。
	 *
	 * <p>S2C 听众会收到实时的 {@code S2C_TRACK_ABORT} 包；HTTP 听众的音频是
	 * 一条连续的 MP3 字节流，没有第二条实时通道可插入事件，所以事件落在这里，
	 * 客户端每几秒轮询一次 {@code GET /events} 领走。领走即清空（一次性消费）。
	 */
	private static final ConcurrentHashMap<UUID, java.util.Queue<AbortEvent>> ABORT_EVENTS =
			new ConcurrentHashMap<>();

	/** 事件保留时长：超过没被领走就当作没人听，丢弃。 */
	private static final long ABORT_EVENT_TTL_MS = 60_000L;

	/**
	 * 记一条「某玩家在听的频道有一首曲目下载中止了」。
	 *
	 * <p>由 {@code ChannelSourceRegistry#notifyTrackAborted} 调用（它已经做过
	 * 「共享源正在播的就是被中止的那首」的匹配），这里只负责存。
	 */
	static void recordTrackAbort(UUID playerId, String stationId) {
		if (playerId == null || stationId == null || stationId.isEmpty()) {
			return;
		}
		ABORT_EVENTS.computeIfAbsent(playerId, key -> new java.util.concurrent.ConcurrentLinkedQueue<>())
				.add(new AbortEvent(stationId, System.currentTimeMillis()));
		SmileSRadio.debug("曲目下载中止事件已记录（HTTP）：玩家={} 频道={}", playerId, stationId);
	}

	private HttpAudioServer() {
	}

	/** 配置加载/重载后调用；配置不变则幂等。 */
	public static synchronized void reconfigure() {
		HttpAudioConfig config = RadioStationRegistry.httpAudio();
		String next = config.bind() + ":" + config.port() + ":" + config.enabled();
		if (next.equals(signature)) {
			return;
		}
		// stop() 之后 server 就被置空了，所以「这次是不是从开启变成关闭」必须提前判。
		boolean wasRunning = server != null;
		stop();
		signature = next;
		if (!config.enabled()) {
			SmileSRadio.LOGGER.info("HTTP 高质量音频服务已关闭（BETA）");
			// <b>关闭时不能只是关端口</b>：HTTP 模式下的订阅在服务端是无源空壳
			// （subscribe() 只登记不建源），只 stop() 会让这些玩家一条音频都收不到。
			// 这里把它们按原带宽降级回 S2C，客户端听感上只断一次 END 的传输时间。
			if (wasRunning) {
				radiosmile.net.AudioStreamManager.failoverHttpSubscribers();
			}
			// 这一行专门为「本地调试却看不到 HTTP 传输」这个反复出现的问题而加。
			// 常见情形是：老存档的 stations.json 是升级前生成的，没有 http_audio 小节，
			// 于是 enabled 取默认值 false——但界面上「使用更高质量音频服务」是客户端选项，
			// 玩家开了它却依然只走 S2C，日志里只有一句「已关闭」，看不出是配置缺了。
			// 用 SmileSRadio.debug 而不是 LOGGER.info：挂调试器（IDEA Debug 跑 runClient，
			// 正是这个问题唯一会被注意到的地方）时它升级成 INFO 直接打在控制台，
			// 平时仍然是安静的 DEBUG，不污染正式服务器的日志。
			// 措辞注意：SmileSRadio.debug 的「出声」条件不止调试器，还包括显式打开的
			// -Dradiosmile.debug / RADIOSMILE_DEBUG=1（见 DebugMode#verbose），所以不写死
			// 「调试器已连接」，而是把两种「诊断已开启」的原因一起说清楚。
			SmileSRadio.debug("诊断日志已开启（检测到调试器，或显式打开了 radiosmile.debug），"
					+ "但 HTTP 高质量音频服务未启用：服务端 stations.json 的 http_audio.enabled=false"
					+ "（老存档升级后缺该小节时会取默认值），本次仍走 S2C 通道；"
					+ "要验证 HTTP 链路就把它改成 true 再执行 /radio reload");
			return;
		}
		try {
			InetSocketAddress address = new InetSocketAddress(
					config.bind() == null || config.bind().isBlank() ? "0.0.0.0" : config.bind(),
					config.port());
			server = HttpServer.create(address, 0);
			server.createContext("/icon", new IconHandler());
			server.createContext("/statu", new StatusHandler());
			server.createContext("/events", new EventsHandler());
			server.createContext("/probe", new ProbeHandler());
			server.createContext("/ack", new AckHandler());
			server.createContext("/", new StreamHandler());
			int threads = Math.max(4, Math.min(64, config.maxSessions() + 4));
			ExecutorService old = executor;
			executor = Executors.newFixedThreadPool(threads, new ThreadFactory() {
				private final AtomicInteger seq = new AtomicInteger();

				@Override
				public Thread newThread(Runnable r) {
					Thread t = new Thread(r, "RadioSmile-Http-" + seq.incrementAndGet());
					t.setDaemon(true);
					return t;
				}
			});
			server.setExecutor(executor);
			server.start();
			boundPort = server.getAddress().getPort();
			HttpAudioRuntime.setEnabled(true);
			HttpAudioRuntime.setPort(boundPort);
			HttpAudioRuntime.setHost(config.advertiseHost());
			SmileSRadio.LOGGER.info("HTTP 高质量音频服务已启动（BETA）：{}",
					server.getAddress().getAddress().getHostAddress() + ":" + boundPort);
			if (old != null) {
				old.shutdownNow();
			}
		} catch (Throwable t) {
			SmileSRadio.LOGGER.error("HTTP 高质量音频服务启动失败，S2C 通道不受影响", t);
			stop();
		}
	}

	/**
	 * 配置重载时调用：不换端口，但让已建立的共享源按新配置重建。
	 *
	 * <p>重建意味着现有订阅必须断开（新源从头开、时间轴也换了基准）。
	 * 断开前先发 END 告诉客户端「这是服务端主动收尾」，客户端会重新握手重连；
	 * 不发的话客户端只能从 EOF 猜，而端口重启时连 EOF 都可能被 RST 顶掉，
	 * 那样它就按链路故障处理、直接回退 S2C 再也不回来了。
	 */
	public static void invalidateSources() {
		signalEndToAll();
		ChannelSourceRegistry.closeAll();
		for (ChannelSourceRegistry.TrackedSubscriber sub : LIVE.values()) {
			sub.close();
		}
	}

	/**
	 * 只让某一个频道的共享源重建（{@code /radio reload <频道>}）。
	 *
	 * <p>共享源关掉时它下面的订阅者会一起关闭，HTTP 输出循环随之退出，
	 * {@link #LIVE} 与活跃会话计数在处理线程的 finally 里自行清理。
	 */
	public static void invalidateStation(String stationId) {
		if (stationId == null) {
			return;
		}
		ChannelSourceRegistry.closeStation(stationId);
	}

	/**
	 * 给所有活着的 HTTP 流发一条 END，并短暂等待它写出去。
	 *
	 * <p>{@code Subscriber#close()} 会清空帧队列，所以 END 必须赶在关闭之前落地。
	 * 重载是低频操作，这几十毫秒的主线程停顿换的是「重载之后还有声音」。
	 */
	private static void signalEndToAll() {
		if (LIVE.isEmpty()) {
			return;
		}
		for (ChannelSourceRegistry.TrackedSubscriber sub : LIVE.values()) {
			try {
				sub.delegate().sendEnd();
			} catch (Throwable ignored) {
			}
		}
		try {
			Thread.sleep(80L);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	public static synchronized void stop() {
		HttpServer old = server;
		server = null;
		boundPort = 0;
		resetIconMissCount();
		HttpAudioRuntime.setEnabled(false);
		HttpAudioRuntime.setPort(0);
		// 换端口/关闭服务前同样先道个别：客户端会拿着新配置重连，而不是回退。
		signalEndToAll();
		for (ChannelSourceRegistry.TrackedSubscriber sub : LIVE.values()) {
			sub.close();
		}
		LIVE.clear();
		ACTIVE_SESSIONS.set(0);
		ChannelSourceRegistry.closeAll();
		if (old != null) {
			old.stop(0);
		}
		ExecutorService pool = executor;
		executor = null;
		if (pool != null) {
			pool.shutdownNow();
		}
	}

	public static boolean isRunning() {
		return server != null;
	}

	public static int port() {
		return boundPort;
	}

	private abstract static class BaseHandler implements HttpHandler {
		@Override
		public final void handle(HttpExchange exchange) throws IOException {
			try {
				handleExchange(exchange);
			} catch (Throwable t) {
				SmileSRadio.LOGGER.warn("HTTP 音频请求异常：{}", exchange.getRequestURI(), t);
				if (!exchange.getResponseHeaders().containsKey("Content-Type")) {
					sendJson(exchange, 500, "{\"error\":\"internal\"}");
				}
			}
		}

		abstract void handleExchange(HttpExchange exchange) throws IOException;
	}

	private static final class IconHandler extends BaseHandler {
		@Override
		void handleExchange(HttpExchange exchange) throws IOException {
			String method = exchange.getRequestMethod();
			if (!"GET".equals(method) && !"HEAD".equals(method)) {
				sendJson(exchange, 405, "{\"error\":\"method_not_allowed\"}");
				return;
			}
			String path = exchange.getRequestURI().getRawPath();
			IconRequest request = parseIconPath(path, exchange.getRequestURI().getRawQuery());
			if (request == null) {
				sendJson(exchange, 400, "{\"error\":\"bad_station\"}");
				return;
			}
			// 这种请求很小、且是「每开一次界面一次」，同样要计入限流：
			// 否则一个刷子可以用它绕开「每客户端一个连接」的限制。
			String client = clientKey(exchange);
			if (!IconGate.enter(client)) {
				exchange.getResponseHeaders().set("Retry-After", "1");
				sendJson(exchange, 429, "{\"error\":\"busy\"}");
				return;
			}
			try {
				serveIcon(exchange, request, method);
			} finally {
				IconGate.leave(client);
			}
		}

		private void serveIcon(HttpExchange exchange, IconRequest request, String method)
				throws IOException {
			RadioStation station = findStation(request.stationId());
			if (station == null) {
				sendJson(exchange, 404, "{\"error\":\"station_not_found\"}");
				return;
			}
			boolean hashOnly = request.hashOnly()
					|| hasHashOnlyQuery(exchange.getRequestURI().getRawQuery());
			// 图标不是敏感数据，也不依赖握手密钥：界面还没连上音频时也要能显示。
			// 内容版本同时是渲染缓存的键，所以这里先取它——顺带把「换了图」这件事定下来。
			String hash = radiosmile.radio.IconLibrary.hash(station);
			if (hashOnly) {
				// 只要 5 个字符：客户端用它判断「要不要重新拉整张图」
				if (hash.isEmpty()) {
					if (iconIsPermanentMiss(station)) {
						sendJson(exchange, 404, "{\"error\":\"icon_not_found\"}");
						return;
					}
					// 远程图标这会儿下载失败（源站抖动）不算没有图标：
					// 回 406 让客户端稍后再来，连续多次都取不到才承认 404。
					if (iconUnavailable(exchange, request.stationId(), "hash") < 0) {
						return;
					}
					sendJson(exchange, 404, "{\"error\":\"icon_not_found\"}");
					return;
				}
				iconAvailable(request.stationId(), "hash");
				byte[] body = hash.getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
				exchange.getResponseHeaders().set("Cache-Control", "no-store");
				exchange.getResponseHeaders().set("X-Radio-Icon-Hash", hash);
				if ("HEAD".equals(method)) {
					exchange.sendResponseHeaders(200, -1);
					exchange.close();
					return;
				}
				exchange.sendResponseHeaders(200, body.length);
				try (OutputStream out = exchange.getResponseBody()) {
					out.write(body);
				}
				return;
			}

			int size = radiosmile.radio.IconLibrary.snap(request.px());
			// <b>按内容版本的 304</b>：客户端存着上次那张图的内容版本（5 位 hash），
			// 带在请求头里；一致就说明服务端的图没换过，一个字节都不用重下。
			// 比 ETag 更有用：客户端自己就能算出这个头，重启后的第一次请求也能命中。
			String knownHash = header(exchange, "X-Radio-Icon-Hash");
			if (!hash.isEmpty() && hash.equals(knownHash == null ? "" : knownHash.trim())) {
				String etag304 = radiosmile.radio.IconLibrary.etag(station, size);
				exchange.getResponseHeaders().set("ETag", "\"" + etag304 + "\"");
				exchange.getResponseHeaders().set("X-Radio-Icon-Hash", hash);
				exchange.getResponseHeaders().set("Cache-Control", "public, max-age=300");
				exchange.sendResponseHeaders(304, -1);
				exchange.close();
				return;
			}
			String etag = radiosmile.radio.IconLibrary.etag(station, size);
			String quoted = "\"" + etag + "\"";
			if (matchesEtag(header(exchange, "If-None-Match"), quoted)) {
				exchange.getResponseHeaders().set("ETag", quoted);
				exchange.sendResponseHeaders(304, -1);
				exchange.close();
				return;
			}

			byte[] bytes = RadioStationRegistry.readIconBytes(station, size);
			if (bytes.length == 0) {
				if (iconIsPermanentMiss(station)
						|| iconUnavailable(exchange, request.stationId(), String.valueOf(size)) >= 0) {
					sendJson(exchange, 404, "{\"error\":\"icon_not_found\"}");
					return;
				}
				return;
			}
			iconAvailable(request.stationId(), String.valueOf(size));
			exchange.getResponseHeaders().set("Content-Type", "image/png");
			exchange.getResponseHeaders().set("ETag", quoted);
			exchange.getResponseHeaders().set("X-Radio-Icon-Size", Integer.toString(size));
			if (!hash.isEmpty()) {
				// 客户端存着它，下次只问 hashonly 就能知道图换没换
				exchange.getResponseHeaders().set("X-Radio-Icon-Hash", hash);
			}
			// 远程图标的地址不变、内容却可能变：给一个短 max-age，
			// 客户端重启后靠 ETag 重新校验一次就够。
			exchange.getResponseHeaders().set("Cache-Control", "public, max-age=300");
			if ("HEAD".equals(method)) {
				exchange.getResponseHeaders().set("Content-Length", Integer.toString(bytes.length));
				exchange.sendResponseHeaders(200, -1);
				exchange.close();
				return;
			}
			exchange.sendResponseHeaders(200, bytes.length);
			try (OutputStream out = exchange.getResponseBody()) {
				out.write(bytes);
			}
		}

		/**
		 * 图标「暂时取不到」的处置：连续失败在 {@value #ICON_MISS_LIMIT} 次以内回
		 * <b>406</b>（告诉客户端「稍后再来」，不要把它当没有图标），到次数就放行 404。
		 *
		 * <p>404 与 406 的区别对客户端是实质性的：404 会记「本会话没有图标」不再问，
		 * 406 只排一次重试。远程图标的源站抖一次网络不该让玩家一整个会话都看不到图标。
		 *
		 * @return {@code -1} 表示已经发出 406、请求结束；{@code >= 0} 表示
		 *         失败已到上限，调用方继续发 404
		 */
		private int iconUnavailable(HttpExchange exchange, String stationId, String tag)
				throws IOException {
			String key = stationId + "@" + tag;
			int misses = ICON_MISS_COUNT.merge(key, 1, Integer::sum);
			if (misses < ICON_MISS_LIMIT) {
				exchange.getResponseHeaders().set("Retry-After", "30");
				sendJson(exchange, 406, "{\"error\":\"icon_not_ready\"}");
				return -1;
			}
			return misses;
		}

		/** 取到图标后清掉失败计数：一次成功就翻篇。 */
		private void iconAvailable(String stationId, String tag) {
			ICON_MISS_COUNT.remove(stationId + "@" + tag);
		}

		/**
		 * 是否「结构性缺失」——重试多少次也不会有图标：
		 * 配置里没写 {@code icon}，或写的是本地文件但文件不存在。
		 * 远程地址配了但内容暂时拿不到不算（那是 406 的领地）。
		 */
		private static boolean iconIsPermanentMiss(RadioStation station) {
			String icon = station.icon();
			if (icon == null || icon.isBlank()) {
				return true;
			}
			if (radiosmile.radio.IconLibrary.isRemote(icon)) {
				return false;
			}
			java.nio.file.Path local = radiosmile.radio.IconLibrary.resolveLocal(icon);
			return local == null || !java.nio.file.Files.isRegularFile(local);
		}
	}

	/** 图标连续取不到的容忍次数：到次数才承认「真的没有图标」回 404。 */
	private static final int ICON_MISS_LIMIT = 5;
	/** 频道+档位 -> 连续取不到的次数（取到即清零）。 */
	private static final java.util.concurrent.ConcurrentHashMap<String, Integer> ICON_MISS_COUNT =
			new java.util.concurrent.ConcurrentHashMap<>();

	/** 服务器停掉时清空图标失败计数：新一轮配置从零开始算。 */
	private static void resetIconMissCount() {
		ICON_MISS_COUNT.clear();
	}

	/**
	 * 图标连接的闸门：<b>每个客户端 1 个、整服 5 个</b>。
	 *
	 * <p>图标端点是公开的（不校验握手密钥），所以不能只靠客户端自觉；
	 * 而它与音频流共用同一个线程池，一旦被灌满，正在推的音频也会跟着排队——
	 * 表现就是「有人打开界面，所有人卡一下」。
	 *
	 * <p>超限直接回 429 + {@code Retry-After}，让客户端下一帧再试，
	 * 而不是让它挂在服务端的等待队列里。
	 */
	private static final class IconGate {
		private static final int MAX_TOTAL = 5;
		private static final AtomicInteger TOTAL = new AtomicInteger();
		private static final Map<String, AtomicInteger> PER_CLIENT = new ConcurrentHashMap<>();

		static boolean enter(String client) {
			AtomicInteger mine = PER_CLIENT.computeIfAbsent(client, key -> new AtomicInteger());
			if (!mine.compareAndSet(0, 1)) {
				return false;
			}
			if (TOTAL.incrementAndGet() > MAX_TOTAL) {
				TOTAL.decrementAndGet();
				mine.set(0);
				return false;
			}
			return true;
		}

		static void leave(String client) {
			TOTAL.updateAndGet(value -> Math.max(0, value - 1));
			AtomicInteger mine = PER_CLIENT.get(client);
			if (mine != null) {
				mine.set(0);
			}
		}
	}

	private static final class StatusHandler extends BaseHandler {
		@Override
		void handleExchange(HttpExchange exchange) throws IOException {
			if (!"GET".equals(exchange.getRequestMethod()) && !"POST".equals(exchange.getRequestMethod())) {
				sendJson(exchange, 405, "{\"api\":1}");
				return;
			}
			byte[] presented = HttpKeys.parseHex16(header(exchange, "X-Radio-Handshake"));
			UUID playerId = HandshakeRegistry.playerForHandshakeKey(presented);
			if (playerId == null) {
				// 密钥无效时对外仍是 200 + api，避免暴露「这个密钥存在与否」。
				handshakeFailure(exchange);
				return;
			}
			// 每次访问都刷新握手密钥有效期；POST 明确轮换握手码与代际。
			HandshakeRegistry.refreshHandshakeKey(playerId);
			HandshakeRegistry.Handshake handshake = "POST".equals(exchange.getRequestMethod())
					? HandshakeRegistry.rotateAndCurrent(playerId) : HandshakeRegistry.current(playerId);
			HttpAudioConfig config = RadioStationRegistry.httpAudio();
			JsonObject json = new JsonObject();
			json.addProperty("api", 1);
			json.addProperty("code", HttpKeys.hex(handshake.code()));
			json.addProperty("key_generation", HttpKeys.hex(handshake.generation()));
			json.addProperty("probe_until", System.currentTimeMillis()
					+ TimeUnit.SECONDS.toMillis(config.ttlSeconds()));
			JsonArrayBuilder.writeBitrates(json, config.bitrates());
			json.addProperty("max_probe_ms", config.probeWindowMs());
			// 唯一保留的一条握手日志：code 是订阅密钥的种子只留前 6 位，代际可完整打印。
			// 用 SmileSRadio.debug：调试器下升级成 INFO，直接打在控制台。
			SmileSRadio.debug("HTTP 握手：签发 {} 玩家={} 代际={} code={} 档位={}",
					exchange.getRequestMethod(), playerId, HttpKeys.hex(handshake.generation()),
					HttpKeys.shortHex(handshake.code(), 6), config.bitrates());
			sendJson(exchange, 200, json.toString());
		}
	}

	/**
	 * {@code GET /events}：领取「曲目下载中止」事件（低21 的 HTTP 适配）。
	 *
	 * <p>HTTP 听众的音频是一条连续 MP3 字节流，服务端无法往里面插控制事件；
	 * S2C 那边有实时的 {@code S2C_TRACK_ABORT} 包，HTTP 这边改成
	 * 客户端低频轮询（每几秒一次、几十字节的 JSON，开销可忽略）。
	 * 领走即清空；超过 {@link #ABORT_EVENT_TTL_MS} 没人领的事件直接丢弃。
	 * 鉴权与 {@code /statu} 相同（握手头），顺带刷新握手有效期。
	 */
	private static final class EventsHandler extends BaseHandler {
		@Override
		void handleExchange(HttpExchange exchange) throws IOException {
			if (!"GET".equals(exchange.getRequestMethod())) {
				sendJson(exchange, 405, "{\"error\":\"forbidden\"}");
				return;
			}
			byte[] presented = HttpKeys.parseHex16(header(exchange, "X-Radio-Handshake"));
			UUID playerId = HandshakeRegistry.playerForHandshakeKey(presented);
			if (playerId == null) {
				// 与 /statu 同一策略：密钥无效对外仍是 200 + api，不暴露密钥存在与否
				handshakeFailure(exchange);
				return;
			}
			HandshakeRegistry.refreshHandshakeKey(playerId);
			java.util.Queue<AbortEvent> queue = ABORT_EVENTS.remove(playerId);
			JsonArray out = new JsonArray();
			long now = System.currentTimeMillis();
			if (queue != null) {
				for (AbortEvent event : queue) {
					if (now - event.at() > ABORT_EVENT_TTL_MS) {
						continue;
					}
					JsonObject item = new JsonObject();
					item.addProperty("station", event.stationId());
					item.addProperty("ts", event.at());
					out.add(item);
				}
			}
			JsonObject json = new JsonObject();
			json.addProperty("api", 1);
			json.add("aborts", out);
			sendJson(exchange, 200, json.toString());
		}
	}

	private static final class ProbeHandler extends BaseHandler {
		@Override
		void handleExchange(HttpExchange exchange) throws IOException {
			if (!"GET".equals(exchange.getRequestMethod())) {
				sendJson(exchange, 405, "{\"error\":\"forbidden\"}");
				return;
			}
			if (!authenticate(exchange, "_probe", null)) {
				forbidden(exchange);
				return;
			}
			String raw = query(exchange, "bytes");
			int bytes = 64 * 1024;
			try {
				if (raw != null) {
					bytes = Integer.parseInt(raw);
				}
			} catch (NumberFormatException ignored) {
			}
			bytes = Math.max(1, Math.min(1024 * 1024, bytes));
			exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
			exchange.getResponseHeaders().set("Cache-Control", "no-store");
			exchange.sendResponseHeaders(200, bytes);
			try (OutputStream out = exchange.getResponseBody()) {
				byte[] buf = new byte[8192];
				java.util.Random random = new java.util.Random();
				int left = bytes;
				while (left > 0) {
					int n = Math.min(left, buf.length);
					random.nextBytes(buf);
					out.write(buf, 0, n);
					left -= n;
				}
			}
		}
	}

	private static final class AckHandler extends BaseHandler {
		@Override
		void handleExchange(HttpExchange exchange) throws IOException {
			if (!"POST".equals(exchange.getRequestMethod())) {
				sendJson(exchange, 405, "{\"error\":\"forbidden\"}");
				return;
			}
			String station = header(exchange, "X-Radio-Station");
			if (station == null || !authenticate(exchange, station, null)) {
				forbidden(exchange);
				return;
			}
			// ACK 同时承担两件事：确认迁移完成、撤销上一代握手码。
			byte[] generation = HttpKeys.parseHex16(header(exchange, "X-Radio-Key-Generation"));
			UUID playerId = HandshakeRegistry.playerForGeneration(generation);
			byte[] rawBody = readExchangeBody(exchange, 1024);
			JsonObject body = rawBody.length == 0 ? new JsonObject()
					: JsonParser.parseString(new String(rawBody, StandardCharsets.UTF_8)).getAsJsonObject();
			if (body.has("migrationId")) {
				int migrationId = body.get("migrationId").getAsInt();
				// result=abort：低码率新流没起来（或位置对不上），旧流继续用。
				// 不能走 ack：ack 会摘掉旧订阅，那等于「迁移失败还赔上原来那条」。
				boolean abort = body.has("result")
						&& "abort".equalsIgnoreCase(body.get("result").getAsString());
				boolean ok = abort
						? ChannelSourceRegistry.abortMigration(migrationId, playerId)
						: ChannelSourceRegistry.ackMigration(migrationId, playerId);
				if (!ok) {
					sendJson(exchange, 409, "{\"error\":\"unknown_migration\"}");
					return;
				}
				SmileSRadio.LOGGER.debug("收到迁移{}：migrationId={} @{}",
						abort ? "放弃" : "确认", migrationId, station);
			}
			HandshakeRegistry.retirePrevious(playerId, generation);
			exchange.sendResponseHeaders(204, -1);
			exchange.close();
		}
	}

	private static final class StreamHandler extends BaseHandler {
		@Override
		void handleExchange(HttpExchange exchange) throws IOException {
			if (!"GET".equals(exchange.getRequestMethod())) {
				sendJson(exchange, 405, "{\"error\":\"forbidden\"}");
				return;
			}
			String path = exchange.getRequestURI().getRawPath();
			String stationId;
			try {
				stationId = URLDecoder.decode(path.substring(1), StandardCharsets.UTF_8);
			} catch (Exception e) {
				sendJson(exchange, 400, "{\"error\":\"bad_station\"}");
				return;
			}
			if (stationId.isEmpty() || !stationExists(stationId)) {
				sendJson(exchange, 404, "{\"error\":\"station_not_found\"}");
				return;
			}
			if (!headerEquals(exchange, "X-Radio-Station", stationId)
					|| !authenticate(exchange, stationId, stationId)) {
				forbidden(exchange);
				return;
			}
			HttpAudioConfig config = RadioStationRegistry.httpAudio();
			String bitrateText = header(exchange, "X-Radio-Bitrate");
			if (bitrateText == null || bitrateText.isBlank()) {
				bitrateText = config.defaultBitrate();
			}
			bitrateText = bitrateText.toLowerCase(Locale.ROOT);
			int bitrate = HttpAudioConfig.bitrateKbps(bitrateText);
			if (bitrate <= 0 || !config.bitrates().contains(bitrateText)) {
				sendJson(exchange, 409, "{\"error\":\"unsupported_bitrate\"}");
				return;
			}
			// 客户端测速成功时才带这个头；缺省视为「明确要求当前档，不许降档」。
			int flexible = HttpAudioConfig.bitrateKbps(header(exchange, "X-Radio-Flexible-Bitrate"));
			if (flexible <= 0 || !config.bitrates().contains(bitrateText(flexible))) {
				flexible = bitrate;
			}
			if (ACTIVE_SESSIONS.get() >= config.maxSessions()) {
				sendJson(exchange, 503, "{\"error\":\"busy\"}");
				return;
			}
			byte[] generation = HttpKeys.parseHex16(header(exchange, "X-Radio-Key-Generation"));
			UUID playerId = HandshakeRegistry.playerForGeneration(generation);
			byte[] code = HandshakeRegistry.codeForGeneration(playerId, generation);
			byte[] subscriptionKey = HttpKeys.subscriptionKey(code == null ? new byte[16] : code, stationId);

			ChannelSourceRegistry.TrackedSubscriber subscriber;
			try {
				subscriber = ChannelSourceRegistry.subscribe(stationId, bitrate, subscriptionKey,
						playerId, flexible);
			} catch (IOException e) {
				sendJson(exchange, 404, "{\"error\":\"no_audio\"}");
				return;
			}
			ACTIVE_SESSIONS.incrementAndGet();
			LIVE.put(exchange, subscriber);
			int ticket = ACTIVE_SESSIONS.get();
			try {
				exchange.getResponseHeaders().set("Content-Type", "application/x-radio-stream;version=1");
				exchange.getResponseHeaders().set("Transfer-Encoding", "chunked");
				exchange.getResponseHeaders().set("Cache-Control", "no-store");
				// <b>如实上报实际档，而不是回显请求档</b>：
				// 直读低档产物时两者不同（请求 128k、磁盘上只有 64k），
				// 早期回显请求值等于对客户端说谎，日志里也看不出这一路到底降没降级。
				int actualKbps = subscriber.actualKbps();
				exchange.getResponseHeaders().set("X-Radio-Bitrate",
						(actualKbps > 0 ? actualKbps : bitrate) + "k");
				exchange.getResponseHeaders().set("X-Radio-Requested-Bitrate", bitrateText);
				if (actualKbps > 0 && actualKbps != bitrate) {
					SmileSRadio.LOGGER.debug("HTTP 音频 {} 请求 {}k，实际 {}k（直读已有产物）",
							stationId, bitrate, actualKbps);
				}
				String sessionHex = HttpKeys.hex(subscriber.delegate().sessionId());
				exchange.getResponseHeaders().set("X-Radio-Session", sessionHex);
				exchange.sendResponseHeaders(200, 0);
				try (OutputStream out = exchange.getResponseBody()) {
					while (!subscriber.delegate().isClosed()) {
						byte[] frame;
						try {
							frame = subscriber.delegate().poll(1000L);
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							break;
						}
						if (frame == null) {
							out.flush();
							continue;
						}
						out.write(frame);
						out.flush();
					}
				}
			} catch (IOException e) {
				SmileSRadio.LOGGER.debug("HTTP 音频连接已断开：{} @{}", stationId, ticket);
			} finally {
				LIVE.remove(exchange);
				ACTIVE_SESSIONS.decrementAndGet();
				subscriber.close();
			}
		}
	}

	/** 图标端点解析结果：频道 id + 期望像素（0 = 默认档）+ 是不是只问内容版本。 */
	record IconRequest(String stationId, int px, boolean hashOnly) {
	}

	/**
	 * 解析 {@code /icon/<频道 id>[?px=<像素>][&hashonly]}。
	 *
	 * <p><b>px 与 hashonly 现在都是查询参数（低22）</b>：老形式是把尺寸写在路径末段，
	 * 但频道 id 里允许出现斜杠、还可能以数字结尾——{@code /icon/91.2/128} 里
	 * 到底哪个是 id 哪个是尺寸说不清，最后一段纯数字的猜测会把 {@code 91.2/128}
	 * 这种 id 吃掉尾巴。查询串跟在 {@code ?} 后面，id 无论长什么样都无歧义。
	 *
	 * <p>老客户端的路径形式仍然兼容：最后一段是 {@code hashonly} 当作只问版本；
	 * 再往前一段是 {@code 1-3} 位纯数字才当作尺寸（此时 id 以数字结尾的老问题依旧，
	 * 但新客户端不会再构造这种 URL，只影响没升级的老客户端）。
	 *
	 * @return 解析失败（空 id、编码异常）返回 {@code null}
	 */
	static IconRequest parseIconPath(String rawPath, String rawQuery) {
		// 必须正好是 /icon 或 /icon/...；否则 /iconfoo 会被当成 /icon/foo
		if (rawPath == null || (!rawPath.equals("/icon") && !rawPath.startsWith("/icon/"))) {
			return null;
		}
		String rest = stripTrailingSlashes(rawPath.length() > 5 ? rawPath.substring(6) : "");
		int px = 0;
		boolean hashOnly = false;
		// 查询参数优先：?px=128&hashonly。老形式的歧义根源就是「从路径里猜」，
		// 查询串没有这个问题，所以一旦出现就以它为准。
		for (String part : rawQuery == null ? new String[0] : rawQuery.split("&")) {
			if (part.equalsIgnoreCase("hashonly")) {
				hashOnly = true;
			} else if (part.startsWith("px=")) {
				String value = part.substring(3);
				if (value.matches("\\d{1,3}")) {
					px = Integer.parseInt(value);
				}
			}
		}
		// 老路径形式兜底（未升级的客户端）
		int slash = rest.lastIndexOf('/');
		if (slash >= 0 && rest.substring(slash + 1).equalsIgnoreCase("hashonly")) {
			hashOnly = true;
			rest = stripTrailingSlashes(rest.substring(0, slash));
		}
		if (px <= 0) {
			slash = rest.lastIndexOf('/');
			if (slash >= 0) {
				String tail = rest.substring(slash + 1);
				if (tail.matches("\\d{1,3}")) {
					px = Integer.parseInt(tail);
					rest = rest.substring(0, slash);
				}
			}
		}
		if (rest.isEmpty()) {
			return null;
		}
		try {
			return new IconRequest(URLDecoder.decode(rest, StandardCharsets.UTF_8), px, hashOnly);
		} catch (Exception e) {
			return null;
		}
	}

	private static String stripTrailingSlashes(String value) {
		String out = value == null ? "" : value;
		while (out.endsWith("/")) {
			out = out.substring(0, out.length() - 1);
		}
		return out;
	}

	/** 查询串里有没有 {@code hashonly}（不管写没写值）。 */
	private static boolean hasHashOnlyQuery(String rawQuery) {
		if (rawQuery == null || rawQuery.isEmpty()) {
			return false;
		}
		for (String part : rawQuery.split("&")) {
			if (part.equals("hashonly") || part.startsWith("hashonly=")) {
				return true;
			}
		}
		return false;
	}

	/** 限流的「客户端」标识：同一个源地址算一个客户端。 */
	private static String clientKey(HttpExchange exchange) {
		try {
			java.net.InetSocketAddress address = exchange.getRemoteAddress();
			if (address == null) {
				return "?";
			}
			return address.getAddress() != null
					? address.getAddress().getHostAddress() : address.getHostString();
		} catch (Throwable t) {
			return "?";
		}
	}

	private static RadioStation findStation(String stationId) {
		for (RadioStation station : RadioStationRegistry.stations()) {
			if (station.id().equals(stationId)) {
				return station;
			}
		}
		return null;
	}

	private static boolean stationExists(String stationId) {
		return findStation(stationId) != null;
	}

	/** 处理 {@code If-None-Match}：兼容弱校验前缀与逗号分隔的多个值。 */
	private static boolean matchesEtag(String header, String quoted) {
		if (header == null || header.isBlank()) {
			return false;
		}
		for (String part : header.split(",")) {
			String value = part.trim();
			if (value.startsWith("W/")) {
				value = value.substring(2).trim();
			}
			if ("*".equals(value) || quoted.equals(value)) {
				return true;
			}
		}
		return false;
	}

	private static boolean authenticate(HttpExchange exchange, String stationId, String pathStation) {
		byte[] generation = HttpKeys.parseHex16(header(exchange, "X-Radio-Key-Generation"));
		UUID playerId = HandshakeRegistry.playerForGeneration(generation);
		if (playerId == null) {
			// 代际无效：多半是客户端拿着旧代际，或服务端重启后登记表已清空。
			return false;
		}
		byte[] code = HandshakeRegistry.codeForGeneration(playerId, generation);
		if (code == null) {
			// 代际认得玩家，但对应握手码已过期（超出宽限期）。
			return false;
		}
		byte[] presented = HttpKeys.parseHex16(header(exchange, "X-Radio-Key"));
		if (!HttpKeys.constantTimeEquals(HttpKeys.subscriptionKey(code, stationId), presented)) {
			// 订阅密钥不符：站名与派生参数对不上，或客户端仍在用上一代的码。
			return false;
		}
		return true;
	}

	private static void handshakeFailure(HttpExchange exchange) throws IOException {
		// 用户要求：握手失败仍返回 200，且只返回 API 版本。
		sendJson(exchange, 200, "{\"api\":1}");
	}

	private static void forbidden(HttpExchange exchange) throws IOException {
		sendJson(exchange, 403, "{\"error\":\"forbidden\"}");
	}

	private static void sendJson(HttpExchange exchange, int code, String json) throws IOException {
		byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
		exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
		exchange.getResponseHeaders().set("Cache-Control", "no-store");
		exchange.sendResponseHeaders(code, bytes.length);
		try (OutputStream out = exchange.getResponseBody()) {
			out.write(bytes);
		}
	}

	private static String bitrateText(int kbps) {
		return kbps + "k";
	}

	private static byte[] readExchangeBody(HttpExchange exchange, int limit) throws IOException {
		try (InputStream in = exchange.getRequestBody()) {
			byte[] data = in.readNBytes(limit + 1);
			if (data.length > limit) {
				throw new IOException("ACK 正文过长");
			}
			return data;
		}
	}

	private static String header(HttpExchange exchange, String name) {
		return exchange.getRequestHeaders().getFirst(name);
	}

	private static boolean headerEquals(HttpExchange exchange, String name, String expected) {
		String value = header(exchange, name);
		return value != null && expected.equals(value);
	}

	private static String query(HttpExchange exchange, String key) {
		String raw = exchange.getRequestURI().getRawQuery();
		if (raw == null) {
			return null;
		}
		for (String part : raw.split("&")) {
			int i = part.indexOf('=');
			if (i > 0 && part.substring(0, i).equals(key)) {
				return part.substring(i + 1);
			}
		}
		return null;
	}

	/** 极小的 JSON 数组写入器，避免为几个字符串再包一层模型。 */
	private static final class JsonArrayBuilder {
		static void writeBitrates(JsonObject json, java.util.List<String> bitrates) {
			com.google.gson.JsonArray arr = new com.google.gson.JsonArray();
			for (String rate : bitrates) {
				arr.add(rate);
			}
			json.add("bitrates", arr);
		}
	}
}
