package radiosmile.net.http;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import radiosmile.SmileSRadio;
import radiosmile.radio.RadioStationRegistry;

/**
 * 频道共享源登记表。
 *
 * <p>key 是「电台 + 共享组锚点码率」。阈值 1.35 相对组内最高档判定；
 * 组内实际推流码率取最低请求档，从而避免链式漂移把高档听众一路拉低。
 */
public final class ChannelSourceRegistry {
	private static final double GROUP_RATIO = 1.35;
	private static final Map<String, ChannelSource> SOURCES = new ConcurrentHashMap<>();
	private static final Map<String, Integer> COUNTS = new ConcurrentHashMap<>();
	private static final AtomicInteger MIGRATION_IDS = new AtomicInteger();
	/**
	 * 迁移确认登记表；只保留 5 秒，ACK 丢失时客户端可以重发。
	 *
	 * <p>登记里带着<b>旧订阅本身</b>（源 + 订阅者）：ACK 到达时客户端已经切到新档，
	 * 这条旧订阅必须由服务端主动摘掉。早期只记 {@code playerId}，ACK 来了只清表项，
	 * 旧订阅会一直挂在旧共享源上——旧码率源因此永远等不到「订阅归零」，
	 * 转码进程与高码率推流白跑，直到玩家退订为止。
	 */
	private static final Map<Integer, Migration> MIGRATIONS = new ConcurrentHashMap<>();

	private record Migration(UUID playerId, ChannelSource source,
			ChannelSource.Subscriber subscriber, long expiresAt) {
	}

	private ChannelSourceRegistry() {
	}

	/**
	 * 把「曲目下载中止」事件通知到 <b>HTTP 听众</b>（低21 的 HTTP 适配）。
	 *
	 * <p>S2C 订阅者由 {@code AudioStreamManager} 逐个发包；走 HTTP 的听众
	 * 挂在 {@link #SOURCES} 的各共享源上，服务端没有第二条实时通道可达他们，
	 * 所以把事件按玩家落进 {@link HttpAudioServer} 的待取队列，
	 * 客户端轮询 {@code GET /events} 领走、起调台噪掩盖。
	 *
	 * <p>匹配规则与 S2C 侧一致（{@code AudioStreamManager#isSameDownloadedTrack}）：
	 * 只有「共享源此刻正在播的文件就是被中止的那首」的频道才算命中。
	 * 每个订阅者只记一次（同一玩家可能挂在同一频道的不同码率共享组上，
	 * 按 playerId 去重）。
	 *
	 * @param target 被中止的下载文件（{@code cache/remote/<id>.tmp}）
	 */
	public static void notifyTrackAborted(java.nio.file.Path target) {
		if (target == null) {
			return;
		}
		java.util.Set<UUID> notified = new java.util.HashSet<>();
		for (ChannelSource channel : SOURCES.values()) {
			if (channel.isClosed()) {
				continue;
			}
			java.nio.file.Path playing = channel.currentPlaylistFile();
			if (playing == null || !radiosmile.net.AudioStreamManager
					.isSameDownloadedTrack(target, playing)) {
				continue;
			}
			for (ChannelSource.Subscriber sub : channel.subscribersSnapshot()) {
				UUID playerId = sub.playerId();
				if (sub.isClosed() || playerId == null || !notified.add(playerId)) {
					continue;
				}
				HttpAudioServer.recordTrackAbort(playerId, channel.stationId());
			}
		}
	}

	public static TrackedSubscriber subscribe(String stationId, int requestedKbps,
			byte[] subscriptionKey, UUID playerId, int minAcceptableKbps) throws IOException {
		int anchor = anchorFor(stationId, requestedKbps);
		String key = stationId + "\0" + anchor;
		ChannelSource channel = SOURCES.computeIfAbsent(key, ignored -> {
			try {
				return new ChannelSource(stationId, requestedKbps, anchor);
			} catch (IOException e) {
				SmileSRadio.LOGGER.warn("建立 HTTP 共享音源失败：{} / {}k —— {}",
						stationId, requestedKbps, e.getMessage());
				return null;
			}
		});
		if (channel == null || channel.isClosed()) {
			SOURCES.remove(key);
			throw new IOException("电台没有可用音源：" + stationId);
		}
		ChannelSource.Subscriber sub = channel.subscribe(subscriptionKey, requestedKbps,
				playerId, minAcceptableKbps);
		COUNTS.merge(key, 1, Integer::sum);
		// 新档位建立后，检查是否有更高档的宽松订阅可以降下来；高码率旧流在 ACK 前不动。
		maybeMigrate(stationId, anchor, playerId);
		return new TrackedSubscriber(channel, key, sub);
	}

	/**
	 * 给更高共享组里「请求档位不高于新档」的订阅发迁移指令。
	 *
	 * <p>请求档位就是客户端的明确需求，只有它本身 ≤ 新档时才允许迁；
	 * 明确要高档的订阅永远不被动降档。迁移指令只发一次，重复调用幂等。
	 */
	private static void maybeMigrate(String stationId, int targetKbps, UUID ignoredPlayerId) {
		String prefix = stationId + "\0";
		// <b>目标档的真实节目位置</b>：两个共享组各自持有一个 AudioSource，
		// 位置由各自读到的字节决定，并不天然相等。早期这里把源位置直接当目标位置
		// 发出去（两个字段同一个值），客户端据此对齐必然是错的——那正是
		// 「切档后跳一段/缺一段」的测量基础。拿不到（返回 -1）时如实发 -1，
		// 让客户端知道「这一版无法对齐」，而不是把一个编出来的数字当对齐依据。
		ChannelSource target = SOURCES.get(prefix + targetKbps);
		long targetPos = target == null ? -1L : target.positionMillis();
		for (Map.Entry<String, ChannelSource> entry : new ArrayList<>(SOURCES.entrySet())) {
			if (!entry.getKey().startsWith(prefix)) {
				continue;
			}
			int highKbps = anchorOf(entry.getKey(), prefix.length());
			if (highKbps <= targetKbps) {
				continue;
			}
			ChannelSource high = entry.getValue();
			long position = high.positionMillis();
			for (ChannelSource.Subscriber sub : high.subscribersSnapshot()) {
				if (sub.isClosed() || sub.minAcceptableKbps() > targetKbps) {
					continue;
				}
				int migrationId = MIGRATION_IDS.incrementAndGet();
				MIGRATIONS.put(migrationId, new Migration(sub.playerId(), high, sub,
						System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(5)));
				high.sendMigrate(sub, migrationId, position, targetPos, targetKbps);
				SmileSRadio.LOGGER.info("HTTP 音频降档迁移：{} {}k -> {}k（migrationId={}，位置 {} / {} ms）",
						stationId, highKbps, targetKbps, migrationId, position, targetPos);
			}
		}
	}

	private static int anchorOf(String key, int from) {
		try {
			return Integer.parseInt(key.substring(from));
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	/** 迁移确认；只认 5 秒内登记的迁移，且必须是同一玩家。 */
	public static boolean ackMigration(int migrationId, UUID playerId) {
		sweepMigrations();
		Migration migration = MIGRATIONS.get(migrationId);
		if (migration == null || !migration.playerId().equals(playerId)) {
			return false;
		}
		MIGRATIONS.remove(migrationId);
		// ACK = 客户端已经在新档上出声了，旧订阅此刻才真正没人要。
		// 由服务端摘掉它（而不是等客户端断开）：旧码率共享源要靠
		// 「订阅归零」才会关掉转码进程，客户端这条连接不主动断，
		// 高码率源就会一直空转。
		try {
			migration.source().unsubscribe(migration.subscriber());
		} catch (Throwable t) {
			SmileSRadio.LOGGER.debug("迁移 ACK 后关闭旧订阅失败：{}", t.getMessage());
		}
		return true;
	}

	/**
	 * 客户端<b>放弃</b>这次迁移：低码率新流没起来，或者位置对不上。
	 *
	 * <p>与 {@link #ackMigration} 的区别是<b>什么都不关</b>——旧高码率订阅继续用，
	 * 只是把「已发过迁移」的占位清掉，让之后还有降档机会。
	 * 没有这个入口时，客户端一旦拒绝一次迁移，这条订阅就永久失去降档资格。
	 */
	public static boolean abortMigration(int migrationId, UUID playerId) {
		sweepMigrations();
		Migration migration = MIGRATIONS.get(migrationId);
		if (migration == null || !migration.playerId().equals(playerId)) {
			return false;
		}
		MIGRATIONS.remove(migrationId);
		try {
			migration.subscriber().clearMigration(migrationId);
		} catch (Throwable t) {
			SmileSRadio.LOGGER.debug("撤销迁移占位失败：{}", t.getMessage());
		}
		return true;
	}

	private static void sweepMigrations() {
		long now = System.currentTimeMillis();
		MIGRATIONS.entrySet().removeIf(entry -> entry.getValue().expiresAt() <= now);
	}

	public static void closeAll() {
		for (ChannelSource source : new ArrayList<>(SOURCES.values())) {
			source.close();
		}
		SOURCES.clear();
		COUNTS.clear();
		MIGRATIONS.clear();
	}

	/**
	 * 只释放某个频道的共享源（{@code /radio reload <频道>} 用）。
	 *
	 * <p>共享源一关，它下面的订阅者全部断开、HTTP 输出循环退出；
	 * 客户端的流读取线程读到 EOF 后会自己重新握手重连，拿到的就是按新配置建的源。
	 */
	public static void closeStation(String stationId) {
		String prefix = stationId + "\0";
		for (Map.Entry<String, ChannelSource> entry : new ArrayList<>(SOURCES.entrySet())) {
			if (!entry.getKey().startsWith(prefix)) {
				continue;
			}
			SOURCES.remove(entry.getKey());
			COUNTS.remove(entry.getKey());
			entry.getValue().close();
		}
	}

	/**
	 * 选共享组锚点：优先命中已有组；否则按默认档位做 1.35 分组，
	 * 取该组最低档作为锚点。
	 */
	private static int anchorFor(String stationId, int requestedKbps) {
		List<Integer> existing = new ArrayList<>();
		for (String key : SOURCES.keySet()) {
			if (key.startsWith(stationId + "\0")) {
				try {
					existing.add(Integer.parseInt(key.substring(stationId.length() + 1)));
				} catch (NumberFormatException ignored) {
				}
			}
		}
		existing.sort(Comparator.naturalOrder());
		for (int anchor : existing) {
			if (sameGroup(anchor, requestedKbps)) {
				return anchor;
			}
		}
		List<String> rates = RadioStationRegistry.httpAudio().bitrates();
		List<Integer> parsed = new ArrayList<>();
		for (String rate : rates) {
			int kbps = HttpAudioConfig.bitrateKbps(rate);
			if (kbps > 0) {
				parsed.add(kbps);
			}
		}
		parsed.sort(Comparator.reverseOrder());
		int groupHigh = 0;
		int groupLow = requestedKbps;
		for (int rate : parsed) {
			if (groupHigh == 0 || !sameGroup(groupHigh, rate)) {
				if (sameGroup(groupHigh, requestedKbps) && groupHigh != 0) {
					return groupLow;
				}
				groupHigh = rate;
				groupLow = rate;
			} else {
				groupLow = rate;
			}
			if (rate == requestedKbps) {
				return groupLow;
			}
		}
		return groupLow > 0 ? groupLow : requestedKbps;
	}

	private static boolean sameGroup(int a, int b) {
		int high = Math.max(a, b);
		int low = Math.min(a, b);
		return high <= low * GROUP_RATIO;
	}

	/** 包装订阅，关闭时减少计数并在归零时立即释放共享源。 */
	public static final class TrackedSubscriber {
		private final ChannelSource channel;
		private final String key;
		private final ChannelSource.Subscriber delegate;

		TrackedSubscriber(ChannelSource channel, String key, ChannelSource.Subscriber delegate) {
			this.channel = channel;
			this.key = key;
			this.delegate = delegate;
		}

		public ChannelSource.Subscriber delegate() {
			return delegate;
		}

		/**
		 * 这条订阅实际收到的码率。
		 *
		 * <p>与「请求档」不是一回事：共享组直读低档产物时，实际码率就是产物自身，
		 * 组锚点只是用来归组和配速的标签。响应头要用这个值，否则等于对客户端说谎。
		 */
		public int actualKbps() {
			return channel.actualKbps();
		}

		public void close() {
			try {
				delegate.close();
			} finally {
				Integer left = COUNTS.computeIfPresent(key, (k, n) -> n <= 1 ? null : n - 1);
				if (left == null) {
					SOURCES.remove(key, channel);
					channel.close();
				}
			}
		}
	}
}
