package radiosmile;

import java.util.Locale;

/**
 * 「这次运行是不是在调试」的环境检测。
 *
 * <h2>为什么需要它</h2>
 * 诊断日志（例如 {@code HTTP 握手：}）按约定写成 DEBUG：正常玩家看不到，排障时才看。
 * 但在 IDEA 里用 <b>Debug 模式</b>跑 {@code runClient} 时，控制台只显示 INFO 及以上，
 * DEBUG 只会落进 {@code run/logs/debug.log}——想看握手还得先改日志配置，或者去翻文件。
 * 所以这里把「要不要出声」交给<b>运行环境</b>判断，而不是交给日志配置：
 * 调试器在就升级成 INFO，不在就仍然是 DEBUG。
 *
 * <h2>怎么判断</h2>
 * <ul>
 *   <li><b>启动参数里的 JDWP</b>：IDEA 的 Debug 会给子 JVM 加
 *       {@code -agentlib:jdwp=...}，这也是 Gradle 的 {@code --debug-jvm} 走的路。</li>
 *   <li><b>运行中的 JDWP 线程</b>：先启动、后 attach 的场景里启动参数没有痕迹，
 *       但 HotSpot 会起名为 {@code JDWP Command Reader} /
 *       {@code JDWP Event Helper Thread} / {@code JDWP Transport Listener} 的线程。
 *       这里只取线程名（{@link ThreadGroup#enumerate}，不抓栈），开销很小。</li>
 * </ul>
 *
 * <p>也可以不依赖调试器、显式打开：{@code -Dradiosmile.debug=true} 或环境变量
 * {@code RADIOSMILE_DEBUG=1}（给「没挂调试器但要看诊断日志」的场合留的后门）。
 *
 * <p>判断结果是<b>只增不减</b>的：一旦确认有调试器就缓存住，
 * 避免每次握手都去扫线程列表。
 */
public final class DebugMode {
	/** 显式开关（系统属性）。 */
	private static final String PROPERTY = "radiosmile.debug";
	/** 显式开关（环境变量）。 */
	private static final String ENV = "RADIOSMILE_DEBUG";
	/** 启动参数里就带着 JDWP 的情况：类加载时就能定下来。 */
	private static final boolean LAUNCHED_WITH_DEBUGGER = detectFromArguments();
	/** 缓存「已确认在调试」；{@code null} 表示还没确认过（见类注释：只增不减）。 */
	private static volatile Boolean attached;

	private DebugMode() {
	}

	/** 本次 JVM 是否运行在调试器下（启动参数或运行中的 JDWP 线程任一命中）。 */
	public static boolean underDebugger() {
		if (LAUNCHED_WITH_DEBUGGER) {
			return true;
		}
		Boolean cached = attached;
		if (cached != null) {
			return cached;
		}
		if (detectFromThreads()) {
			attached = Boolean.TRUE;
			return true;
		}
		return false;
	}

	/**
	 * 诊断日志是否应该「出声」：调试器下，或显式开关打开。
	 *
	 * <p>主要用于 {@link SmileSRadio#debug(String, Object...)}, 不要随手拿它判断业务行为——
	 * 正式环境里它必须是 {@code false}，否则玩家日志会多出调试行。
	 *
	 * <h2>唯一一个被批准的例外：给老配置补 {@code http_audio} 小节时</h2>
	 * 见 {@code RadioStationRegistry#prepareConfig} 与 {@code writeDefaultIndex}：
	 * 那一节由模组补出来时（用户没写过），调试环境写 {@code enabled=true} + 只绑回环，
	 * 其余环境写 {@code enabled=false}。理由是「本地调试到底走不走 HTTP」本身是开发者
	 * 才需要验证的东西，而补一个 {@code enabled=false} 对开发者等于什么都没做；
	 * 安全边界不变——只绑 {@code 127.0.0.1}，不新开对外端口。
	 * 除这一处外，判断业务行为一律不要用 {@code verbose()}。
	 */
	public static boolean verbose() {
		return underDebugger() || requested();
	}

	private static boolean requested() {
		try {
			if (Boolean.getBoolean(PROPERTY)) {
				return true;
			}
			return "1".equals(System.getenv(ENV));
		} catch (Throwable ignored) {
			// SecurityManager / 受限运行时：当作没打开
			return false;
		}
	}

	private static boolean detectFromArguments() {
		try {
			for (String argument : java.lang.management.ManagementFactory.getRuntimeMXBean()
					.getInputArguments()) {
				if (looksLikeJdwp(argument)) {
					return true;
				}
			}
		} catch (Throwable ignored) {
			// 精简运行时不带 java.lang.management：当作「没在调试」
		}
		return false;
	}

	private static boolean looksLikeJdwp(String argument) {
		if (argument == null) {
			return false;
		}
		String lower = argument.toLowerCase(Locale.ROOT);
		return lower.contains("-agentlib:jdwp") || lower.contains("-xrunjdwp");
	}

	private static boolean detectFromThreads() {
		try {
			ThreadGroup root = Thread.currentThread().getThreadGroup();
			while (root != null && root.getParent() != null) {
				root = root.getParent();
			}
			ThreadGroup group = root == null ? Thread.currentThread().getThreadGroup() : root;
			Thread[] threads = new Thread[group.activeCount() + 8];
			int count = group.enumerate(threads, true);
			for (int i = 0; i < count; i++) {
				Thread thread = threads[i];
				// HotSpot 的 JDWP 线程固定以 "JDWP" 开头，且只有调试器连上来才会存在。
				if (thread != null && thread.getName().startsWith("JDWP")) {
					return true;
				}
			}
		} catch (Throwable ignored) {
			// 枚举失败（受限运行时）不影响其它判断
		}
		return false;
	}
}
