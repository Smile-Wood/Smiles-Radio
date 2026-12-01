package radiosmile.net.http;

import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 每玩家的握手码/密钥代际登记处。
 *
 * <p>代际是 128 bit 随机值，不是递增序号：客户端只按不透明字符串比较，
 * 不暴露「第几次握手」。密钥轮换时最多保留当前与上一代；上一代只给
 * 已经开始或宽限期内排队的请求用，新流确认后撤销。
 */
public final class HandshakeRegistry {
	private static final long OLD_GENERATION_GRACE_MS = TimeUnit.SECONDS.toMillis(10);

	private record Code(byte[] bytes, byte[] generation, long expiresAt) {
	}

	private static final class PlayerState {
		volatile byte[] handshakeKey = HttpKeys.random16();
		volatile long keyExpiresAt = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(120);
		volatile Code current;
		volatile Code previous;
	}

	private static final ConcurrentHashMap<UUID, PlayerState> STATES = new ConcurrentHashMap<>();
	/** 随机代际 -> 玩家；代际全局唯一，碰撞时重摇。 */
	private static final ConcurrentHashMap<String, UUID> GENERATIONS = new ConcurrentHashMap<>();
	/** 握手密钥 -> 玩家；HTTP 请求用它定位玩家，不需要客户端上报 UUID。 */
	private static final ConcurrentHashMap<String, UUID> HANDSHAKE_KEYS = new ConcurrentHashMap<>();

	private HandshakeRegistry() {
	}

	/** 取得（必要时新建）玩家的握手密钥。握手密钥不是订阅密钥。 */
	public static byte[] handshakeKey(UUID playerId) {
		PlayerState state = STATES.computeIfAbsent(playerId, id -> new PlayerState());
		long now = System.currentTimeMillis();
		if (now >= state.keyExpiresAt) {
			String old = HttpKeys.hex(state.handshakeKey);
			if (HANDSHAKE_KEYS.get(old) == playerId) {
				HANDSHAKE_KEYS.remove(old);
			}
			state.handshakeKey = HttpKeys.random16();
			state.keyExpiresAt = now + TimeUnit.SECONDS.toMillis(120);
		}
		HANDSHAKE_KEYS.put(HttpKeys.hex(state.handshakeKey), playerId);
		return state.handshakeKey.clone();
	}

	/** 已通过的握手请求可以续期同一把密钥，避免长连接播放 2 分钟后无法重新握手。 */
	public static void refreshHandshakeKey(UUID playerId) {
		PlayerState state = playerId == null ? null : STATES.get(playerId);
		if (state != null) {
			state.keyExpiresAt = System.currentTimeMillis() + TimeUnit.SECONDS.toMillis(120);
			HANDSHAKE_KEYS.put(HttpKeys.hex(state.handshakeKey), playerId);
		}
	}

	public static UUID playerForHandshakeKey(byte[] presented) {
		if (presented == null) {
			return null;
		}
		return HANDSHAKE_KEYS.get(HttpKeys.hex(presented));
	}

	public static boolean verifyHandshakeKey(UUID playerId, byte[] presented) {
		if (playerId == null || presented == null) {
			return false;
		}
		UUID owner = playerForHandshakeKey(presented);
		return playerId.equals(owner) && HttpKeys.constantTimeEquals(handshakeKey(playerId), presented);
	}

	/**
	 * 建立/刷新握手码。POST {@code /statu} 会调用它；旧代保留 10 秒宽限。
	 *
	 * @return 对外发布的代际 hex
	 */
	public static synchronized byte[] rotate(UUID playerId) {
		PlayerState state = STATES.computeIfAbsent(playerId, id -> new PlayerState());
		long now = System.currentTimeMillis();
		if (state.current != null && now < state.current.expiresAt()) {
			state.previous = state.current;
		} else {
			state.previous = null;
		}
		byte[] code = HttpKeys.random16();
		byte[] generation = uniqueGeneration(playerId);
		state.current = new Code(code, generation, now + TimeUnit.SECONDS.toMillis(120));
		return generation.clone();
	}

	/**
	 * 轮换后返回同一时刻的代际与握手码。
	 *
	 * <p>早期服务端先 {@code rotate()} 再 {@code current()}，两次调用之间若被另一个
	 * POST 插入，返回的代际与握手码会来自不同代，客户端随后所有订阅都 403。
	 */
	public static synchronized Handshake rotateAndCurrent(UUID playerId) {
		rotate(playerId);
		PlayerState state = STATES.get(playerId);
		return new Handshake(state.current.generation().clone(), state.current.bytes().clone());
	}

	/** 返回当前代际及握手码；尚未握手时自动建立。 */
	public static synchronized Handshake current(UUID playerId) {
		PlayerState state = STATES.computeIfAbsent(playerId, id -> new PlayerState());
		long now = System.currentTimeMillis();
		if (state.current == null || now >= state.current.expiresAt()) {
			rotate(playerId);
			state = STATES.get(playerId);
		}
		return new Handshake(state.current.generation().clone(), state.current.bytes().clone());
	}

	/**
	 * 用代际和订阅密钥校验请求。代际不在表中一律失败；
	 * 上一代在宽限期内仍可用于已经开始/排队中的请求。
	 */
	public static synchronized boolean verify(UUID playerId, byte[] generation, String stationId,
			byte[] presentedKey) {
		PlayerState state = STATES.get(playerId);
		if (state == null || generation == null) {
			return false;
		}
		long now = System.currentTimeMillis();
		Code current = state.current;
		Code previous = state.previous;
		boolean currentMatch = current != null && Arrays.equals(current.generation(), generation)
				&& now < current.expiresAt();
		boolean previousMatch = previous != null && Arrays.equals(previous.generation(), generation)
				&& now < previous.expiresAt() + OLD_GENERATION_GRACE_MS;
		if (!currentMatch && !previousMatch) {
			return false;
		}
		Code matched = currentMatch ? current : previous;
		return HttpKeys.constantTimeEquals(
				HttpKeys.subscriptionKey(matched.bytes(), stationId), presentedKey);
	}

	/** 新流已确认可用：撤销上一代，避免旧密钥长期有效。 */
	public static synchronized void retirePrevious(UUID playerId, byte[] generation) {
		PlayerState state = STATES.get(playerId);
		if (state == null || state.current == null
				|| !Arrays.equals(state.current.generation(), generation)) {
			return;
		}
		if (state.previous != null) {
			GENERATIONS.remove(HttpKeys.hex(state.previous.generation()), playerId);
			state.previous = null;
		}
	}

	public static void remove(UUID playerId) {
		PlayerState state = STATES.remove(playerId);
		if (state == null) {
			return;
		}
		HANDSHAKE_KEYS.remove(HttpKeys.hex(state.handshakeKey), playerId);
		if (state.current != null) {
			GENERATIONS.remove(HttpKeys.hex(state.current.generation()), playerId);
		}
		if (state.previous != null) {
			GENERATIONS.remove(HttpKeys.hex(state.previous.generation()), playerId);
		}
	}

	/** 代际归属玩家；鉴权时用代际定位玩家，避免客户端上报可伪造的 UUID。 */
	public static UUID playerForGeneration(byte[] generation) {
		if (generation == null) {
			return null;
		}
		return GENERATIONS.get(HttpKeys.hex(generation));
	}

	/** 取某代际的握手码，供订阅密钥派生；过期/不存在返回 null。 */
	public static synchronized byte[] codeForGeneration(UUID playerId, byte[] generation) {
		PlayerState state = playerId == null ? null : STATES.get(playerId);
		if (state == null || generation == null) {
			return null;
		}
		long now = System.currentTimeMillis();
		Code current = state.current;
		Code previous = state.previous;
		if (current != null && Arrays.equals(current.generation(), generation)
				&& now < current.expiresAt() + OLD_GENERATION_GRACE_MS) {
			return current.bytes().clone();
		}
		if (previous != null && Arrays.equals(previous.generation(), generation)
				&& now < previous.expiresAt() + OLD_GENERATION_GRACE_MS) {
			return previous.bytes().clone();
		}
		return null;
	}

	private static byte[] uniqueGeneration(UUID playerId) {
		while (true) {
			byte[] generation = HttpKeys.random16();
			String key = HttpKeys.hex(generation);
			UUID absent = GENERATIONS.putIfAbsent(key, playerId);
			if (absent == null || absent.equals(playerId)) {
				return generation;
			}
		}
	}

	/** 握手返回给客户端的一对值。 */
	public record Handshake(byte[] generation, byte[] code) {
	}
}
