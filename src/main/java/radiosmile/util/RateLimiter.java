package radiosmile.util;

import java.util.concurrent.ConcurrentHashMap;

/**
 * 日志限流的统一入口。
 *
 * <h2>为什么收口到这里</h2>
 * 项目里散落着多处「同一告警每 N 秒最多一条」的节流，各自维护一个
 * {@code lastXxxLogAt} 时间戳字段。逻辑完全相同，却要每处手写一遍
 * 「取当前时间 - 比较 - 回写」，还会漏（握手元数据那条 debug 就一直没限流，
 * 每次订阅都打）。统一之后调用点只剩一行，新增限流也无需再声明字段。
 *
 * <h2>适用范围</h2>
 * 只服务<b>时间窗</b>语义：同一 key 在 {@code intervalMs} 内只放行一次。
 * 「故障代际」语义（同一方块一次故障只报一次、恢复后允许再报）不适合
 * 塞进时间窗——那种场景调用方需要自己定义「代际何时变化/重置」，
 * 现有的 {@code retryLogged}（AutoSubscriber）与 {@code logFaultOnce}
 * （ClientAudioPlayer）机制各自语义清晰，保持原样。
 *
 * <h2>线程与开销</h2>
 * 表是 {@link ConcurrentHashMap}，key 为常量字符串（数量 = 限流点数，个位数），
 * 不需要淘汰。{@code replace(key, prev, now)} 做 CAS 式推进，
 * 多线程同时竞争同一 key 时只有一个线程放行。
 */
public final class RateLimiter {
	private static final ConcurrentHashMap<String, Long> LAST = new ConcurrentHashMap<>();

	private RateLimiter() {
	}

	/**
	 * 时间窗限流：同一 key 在 {@code intervalMs} 内只放行一次。
	 *
	 * <p>首次调用（key 不存在）直接放行——故障场景下<b>第一条告警必须立刻出来</b>，
	 * 被节流掉的只是紧随其后的重复。
	 *
	 * @param key        限流键，约定 {@code "类名.事件"} 格式（如 {@code "PcmSink.overflow"}）
	 * @param intervalMs 最小间隔毫秒
	 * @return {@code true} 表示该打日志；{@code false} 表示窗口内已被打过了
	 */
	public static boolean shouldLog(String key, long intervalMs) {
		long now = System.currentTimeMillis();
		Long prev = LAST.putIfAbsent(key, now);
		if (prev == null) {
			return true;
		}
		long elapsed = now - prev;
		if (elapsed < intervalMs) {
			return false;
		}
		// CAS 式推进：只有值仍是 prev 时才写成 now。
		// 若另一线程抢先推进，replace 失败，本线程按被节流处理（重试反而会放宽节流）。
		return LAST.replace(key, prev, now);
	}
}
