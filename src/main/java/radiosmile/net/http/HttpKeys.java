package radiosmile.net.http;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** HTTP 音频服务的随机标识与 HMAC 派生。 */
public final class HttpKeys {
	public static final String DOMAIN_SESSION = "radio-session-v1";
	public static final String DOMAIN_SUBSCRIPTION = "radio-subscription-v1";

	private static final SecureRandom RANDOM = new SecureRandom();

	private HttpKeys() {
	}

	public static byte[] random16() {
		byte[] bytes = new byte[16];
		RANDOM.nextBytes(bytes);
		return bytes;
	}

	public static String hex(byte[] bytes) {
		StringBuilder sb = new StringBuilder(bytes.length * 2);
		for (byte b : bytes) {
			sb.append(Character.forDigit((b >> 4) & 0xF, 16));
			sb.append(Character.forDigit(b & 0xF, 16));
		}
		return sb.toString();
	}

	/**
	 * 十六进制前缀：只取前 {@code chars} 个字符，超长时补省略号。
	 *
	 * <p>给 DEBUG 日志用——密钥原文不能进日志，截断到几位仍足够和别的日志行对照。
	 * 不足 {@code chars} 位时原样返回，不做补零。
	 */
	public static String shortHex(byte[] bytes, int chars) {
		if (bytes == null) {
			return "<null>";
		}
		String full = hex(bytes);
		if (chars <= 0 || full.length() <= chars) {
			return full;
		}
		return full.substring(0, chars) + "…";
	}

	/** 解析 32 位 hex；格式错误返回 {@code null}。 */
	public static byte[] parseHex16(String text) {
		if (text == null || text.length() != 32) {
			return null;
		}
		byte[] out = new byte[16];
		for (int i = 0; i < 16; i++) {
			int hi = Character.digit(text.charAt(i * 2), 16);
			int lo = Character.digit(text.charAt(i * 2 + 1), 16);
			if (hi < 0 || lo < 0) {
				return null;
			}
			out[i] = (byte) ((hi << 4) | lo);
		}
		return out;
	}

	public static byte[] hmac16(byte[] key, byte[] message) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(key, "HmacSHA256"));
			return Arrays.copyOf(mac.doFinal(message), 16);
		} catch (Exception e) {
			throw new IllegalStateException("HMAC-SHA256 不可用", e);
		}
	}

	/** 订阅密钥：HMAC(handshakeCode, domain + "\0" + stationId)。 */
	public static byte[] subscriptionKey(byte[] handshakeCode, String stationId) {
		byte[] domain = DOMAIN_SUBSCRIPTION.getBytes(StandardCharsets.UTF_8);
		byte[] id = stationId == null ? new byte[0] : stationId.getBytes(StandardCharsets.UTF_8);
		ByteBuffer msg = ByteBuffer.allocate(domain.length + 1 + id.length);
		msg.put(domain).put((byte) 0).put(id);
		return hmac16(handshakeCode, msg.array());
	}

	/**
	 * 会话号：HMAC(subscriptionKey, domain + "\0" + stationId + "\0" + nonce)。
	 *
	 * <p>同一订阅密钥、同一 nonce 得到相同会话；换流必须换 nonce。
	 */
	public static byte[] sessionId(byte[] subscriptionKey, String stationId, byte[] nonce) {
		byte[] domain = DOMAIN_SESSION.getBytes(StandardCharsets.UTF_8);
		byte[] id = stationId == null ? new byte[0] : stationId.getBytes(StandardCharsets.UTF_8);
		byte[] salt = nonce == null ? new byte[0] : nonce;
		ByteBuffer msg = ByteBuffer.allocate(domain.length + id.length + salt.length + 2);
		msg.put(domain).put((byte) 0).put(id).put((byte) 0).put(salt);
		return hmac16(subscriptionKey, msg.array());
	}

	/** 常量时间比较，长度不同也走完整比较。 */
	public static boolean constantTimeEquals(byte[] a, byte[] b) {
		byte[] left = a == null ? new byte[16] : a;
		byte[] right = b == null ? new byte[16] : b;
		int diff = left.length ^ right.length;
		int n = Math.max(left.length, right.length);
		for (int i = 0; i < n; i++) {
			byte x = i < left.length ? left[i] : 0;
			byte y = i < right.length ? right[i] : 0;
			diff |= x ^ y;
		}
		return diff == 0;
	}

	/** 用于 {@code OUTPUT_GAIN} 的 32 位频道校验值。 */
	public static int stationHash(String stationId) {
		try {
			MessageDigest digest = MessageDigest.getInstance("SHA-256");
			byte[] hash = digest.digest((stationId == null ? "" : stationId)
					.getBytes(StandardCharsets.UTF_8));
			return ByteBuffer.wrap(hash).getInt();
		} catch (Exception e) {
			return stationId == null ? 0 : stationId.hashCode();
		}
	}
}
