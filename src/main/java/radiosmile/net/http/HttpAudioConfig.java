package radiosmile.net.http;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/** {@code stations.json} 顶层的 {@code http_audio} 小节。 */
public record HttpAudioConfig(boolean enabled, int port, String bind, String advertiseHost,
		int maxSessions, int ttlSeconds, int probeWindowMs,
		List<String> bitrates, String defaultBitrate) {

	/**
	 * 顶层小节的键名。
	 *
	 * <p>提成常量不只是为了避免字面量重复：这个键现在同时是
	 * {@code RadioStationRegistry#prepareConfig} 那张「代码里的键表」中的一项，
	 * 补齐逻辑按它做 diff。键名散在读取、写入、补齐三处各写一遍字面量，
	 * 改名字时漏一处就会变成「补了但读不到」——最难查的那种半生效。
	 */
	public static final String KEY = "http_audio";
	public static final int DEFAULT_PORT = 25575;
	/**
	 * 调试环境自动开启时使用的监听地址：<b>只有本机</b>。
	 *
	 * <p>开发机上「能跑通」不等于「该对外开端口」：{@code 127.0.0.1} 只允许本机进程
	 * （客户端和游戏服务端在同一台机器上，走 loopback 完全够用），
	 * 不会把开发机的音频流暴露给同一间办公室里别人的网段扫描。
	 */
	public static final String DEV_BIND = "127.0.0.1";
	public static final List<String> DEFAULT_BITRATES =
			List.of("192k", "160k", "128k", "96k", "64k");
	public static final HttpAudioConfig DEFAULT = new HttpAudioConfig(
			false, DEFAULT_PORT, "0.0.0.0", "", 32, 120, 5000, DEFAULT_BITRATES, "128k");

	/**
	 * 从 {@code stations.json} 根对象读取 {@code http_audio} 小节。
	 *
	 * <p>小节缺失 / 为 null / 不是对象时<b>整体回退 {@link #DEFAULT}</b>
	 * （即 {@code enabled=false}）。注意这条回退<b>本身是安静的</b>：
	 * 早期版本正因为老配置里根本没有这一节，于是服务一直没启动，
	 * 而日志里只有一句「已关闭」。
	 *
	 * <p>现在「缺失」只是<b>加载过程中的一个瞬间状态</b>：
	 * {@code RadioStationRegistry#prepareConfig} 会在读取本方法之前，
	 * 按代码里的键表把缺失的键补齐，并用同一份内存 root 继续加载——
	 * 所以补齐之后这次加载立刻就能读到新补的小节，不需要重启第二次。
	 *
	 * <p>而「存在但不是对象」这种情况<b>不会</b>被自动修（那里面可能有用户
	 * 写过的东西，改成什么形状该由人决定），由补齐逻辑打一条 WARN 指明实际类型，
	 * 本方法照旧回退 {@link #DEFAULT}。
	 */
	public static HttpAudioConfig fromJson(JsonObject root) {
		if (root == null || !root.has(KEY) || root.get(KEY).isJsonNull()
				|| !root.get(KEY).isJsonObject()) {
			return DEFAULT;
		}
		JsonObject obj = root.getAsJsonObject(KEY);
		boolean enabled = bool(obj, "enabled", DEFAULT.enabled);
		int port = intInRange(obj, "port", DEFAULT.port, 0, 65535);
		String bind = string(obj, "bind", DEFAULT.bind);
		String advertiseHost = string(obj, "advertise_host", DEFAULT.advertiseHost);
		int maxSessions = intInRange(obj, "max_sessions", DEFAULT.maxSessions, 1, 512);
		int ttlSeconds = intInRange(obj, "session_ttl_seconds", DEFAULT.ttlSeconds, 30, 3600);
		int probeWindowMs = intInRange(obj, "probe_window_ms", DEFAULT.probeWindowMs, 1000, 5000);

		List<String> rates = new ArrayList<>();
		if (obj.has("bitrates") && obj.get("bitrates").isJsonArray()) {
			JsonArray arr = obj.getAsJsonArray("bitrates");
			for (JsonElement el : arr) {
				try {
					String rate = el.getAsString().trim().toLowerCase(Locale.ROOT);
					if (bitrateKbps(rate) > 0 && !rates.contains(rate)) {
						rates.add(rate);
					}
				} catch (RuntimeException ignored) {
					// 非法档位直接忽略，不影响其它档
				}
			}
		}
		if (rates.isEmpty()) {
			rates.addAll(DEFAULT_BITRATES);
		}
		rates.sort((a, b) -> Integer.compare(bitrateKbps(b), bitrateKbps(a)));
		String fallback = string(obj, "default_bitrate", DEFAULT.defaultBitrate)
				.toLowerCase(Locale.ROOT);
		if (!rates.contains(fallback)) {
			fallback = rates.stream()
					.filter(r -> bitrateKbps(r) == 128)
					.findFirst().orElse(rates.get(rates.size() - 1));
		}
		return new HttpAudioConfig(enabled, port, bind, advertiseHost, maxSessions,
				ttlSeconds, probeWindowMs, List.copyOf(rates), fallback);
	}

	/**
	 * 写入默认的 {@code http_audio} 小节（<b>生产默认</b>：关闭，不监听端口）。
	 *
	 * <p>等价于 {@code addDefaultJson(root, false)}，保留这个单参重载是因为
	 * 「新建默认配置」这条路径不需要关心开发环境。
	 */
	public static void addDefaultJson(JsonObject root) {
		addDefaultJson(root, false);
	}

	/**
	 * 把默认的 {@code http_audio} 小节写进 {@code stations.json} 的根对象。
	 *
	 * <h2>为什么 {@code enabled} 的默认值是 false</h2>
	 * 开启它会<b>监听一个 TCP 端口并对局域网/公网提供音频流</b>——那是一个新增的
	 * 对外暴露面，必须由服主明确决定，模组不替人做这个决定。
	 * 所以生产默认写的是「开关」而不是「服务」：小节补齐了，功能仍然关着。
	 *
	 * <h2>为什么允许在开发环境下写成 enabled=true</h2>
	 * 现实问题是：模组给老配置补上这一节时，如果永远是 {@code enabled=false}，
	 * 那么「用 IDEA 的 Debug 模式跑本地调试」的人补完配置、重启一次，看到的
	 * 仍然是「HTTP 高质量音频服务已关闭」——小节补了，问题却一点没变，
	 * 本地调试永远走 S2C。开发机和正式服的风险完全不同：
	 * <ul>
	 *   <li>开发机上跑的是自己的客户端+服务端，两个进程同一台机器，
	 *       走 loopback 就够，<b>没有理由监听 0.0.0.0</b>；</li>
	 *   <li>正式服上没人开调试器，这个分支<b>根本走不到</b>；</li>
	 *   <li>即便有人在正式服挂调试器，这里也只绑 {@link #DEV_BIND}（127.0.0.1），
	 *       局域网里的玩家依然连不上——<b>暴露面的边界是监听地址，不是开关</b>。</li>
	 * </ul>
	 * 所以这里给的是一个「只对本机、只对新补的小节、只在调试环境」的例外，
	 * 三者缺一不可；用户文件里已有 {@code http_audio} 时，调用方根本不会进来。
	 *
	 * <h2>为什么这个方法只能用于「小节整个缺失」的场景</h2>
	 * 它是<b>无条件</b> {@code root.add("http_audio", ...)}：调用前必须由调用方
	 * 确认 {@code root} 里没有 {@code http_audio}。否则用户改过的端口、开关、
	 * 码率档位会被这一行整体覆盖。首次生成配置
	 * （{@code RadioStationRegistry#writeDefaultIndex}）与加载时补齐缺失键
	 * （{@code RadioStationRegistry#prepareConfig}）都满足这个前提；
	 * 后者的判断条件是「{@code http_audio} 键不存在或为 null」——
	 * <b>是调用方自己判空之后才进来，本方法不做幂等保护</b>。
	 *
	 * @param root       写入目标（{@code stations.json} 根对象）
	 * @param devEnabled 是否按开发环境默认值写：{@code true} 时
	 *                   {@code enabled=true} 且 {@code bind=127.0.0.1}，
	 *                   其它字段同样沿用 {@link #DEFAULT}
	 */
	public static void addDefaultJson(JsonObject root, boolean devEnabled) {
		JsonObject obj = new JsonObject();
		obj.addProperty("enabled", devEnabled || DEFAULT.enabled);
		obj.addProperty("port", DEFAULT.port);
		// 开发默认只绑回环地址：详见方法注释里「暴露面的边界是监听地址」那段。
		obj.addProperty("bind", devEnabled ? DEV_BIND : DEFAULT.bind);
		obj.addProperty("advertise_host", DEFAULT.advertiseHost);
		obj.addProperty("max_sessions", DEFAULT.maxSessions);
		obj.addProperty("session_ttl_seconds", DEFAULT.ttlSeconds);
		obj.addProperty("probe_window_ms", DEFAULT.probeWindowMs);
		JsonArray rates = new JsonArray();
		DEFAULT_BITRATES.forEach(rates::add);
		obj.add("bitrates", rates);
		obj.addProperty("default_bitrate", DEFAULT.defaultBitrate);
		obj.addProperty("_说明_enabled", devEnabled
				? "是否启用 HTTP 高质量音频服务（BETA）。本字段当前为 true，"
						+ "是因为这一节是模组在<b>调试环境</b>（检测到 JDWP 调试器，"
						+ "或 -Dradiosmile.debug=true / RADIOSMILE_DEBUG=1）下补写的，"
						+ "方便本地直接调试 HTTP 传输；同时 bind 已设为 " + DEV_BIND
						+ "，只有本机能连，不会暴露到局域网。不需要 HTTP 调试就把它改成 false"
				: "是否启用 HTTP 高质量音频服务（BETA），默认 false（关闭）。"
						+ "开启后服务端会监听本小节的 port 端口，客户端可走 HTTP 拉取高质量音频；"
						+ "开启前请确认防火墙只放行可信客户端。"
						+ "这一节如果原本不存在，模组加载配置时会自动补上（只补缺失，已填的值一个都不改），"
						+ "但不会替你打开——要用就把本字段改成 true 并重载配置");
		if (devEnabled) {
			// 单独一条说明，避免用户以为「模组擅自对外开端口」。
			obj.addProperty("_说明_dev", "本小节由模组在调试环境下自动补写：enabled=true、bind=" + DEV_BIND
					+ "（仅本机可连）。它只在「原文件没有 http_audio 小节」时补一次，"
					+ "之后完全按你的意愿走——把 enabled 改成 false 即可关闭，"
					+ "本字段不会被再次改写");
		}
		obj.addProperty("_说明_port", "监听端口；0 表示由系统分配，实际端口会写入启动日志");
		obj.addProperty("_说明_advertise_host", "下发给客户端的主机名；留空则使用玩家连接服务器时填写的地址");
		root.add("http_audio", obj);
	}

	public static int bitrateKbps(String bitrate) {
		if (bitrate == null || !bitrate.toLowerCase(Locale.ROOT).endsWith("k")) {
			return 0;
		}
		try {
			int value = Integer.parseInt(bitrate.substring(0, bitrate.length() - 1).trim());
			return value > 0 ? value : 0;
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	private static boolean bool(JsonObject obj, String key, boolean fallback) {
		if (!obj.has(key) || obj.get(key).isJsonNull()) {
			return fallback;
		}
		try {
			return obj.get(key).getAsBoolean();
		} catch (RuntimeException e) {
			return fallback;
		}
	}

	private static int intInRange(JsonObject obj, String key, int fallback, int min, int max) {
		if (!obj.has(key) || obj.get(key).isJsonNull()) {
			return fallback;
		}
		try {
			int value = obj.get(key).getAsInt();
			return Math.max(min, Math.min(max, value));
		} catch (RuntimeException e) {
			return fallback;
		}
	}

	private static String string(JsonObject obj, String key, String fallback) {
		if (!obj.has(key) || obj.get(key).isJsonNull()) {
			return fallback;
		}
		try {
			String value = obj.get(key).getAsString();
			return value == null || value.isBlank() ? fallback : value.trim();
		} catch (RuntimeException e) {
			return fallback;
		}
	}
}
