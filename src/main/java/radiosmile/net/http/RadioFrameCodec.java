package radiosmile.net.http;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * {@code RSF1} 流内帧编解码器。
 *
 * <p>HTTP 与未来的 S2C v2 共用这一套帧：TCP/HTTP chunk 的拆包、合包不能改变帧边界，
 * 因此读取必须按「读满 16 字节头 → 校验 → 读满载荷」三步进行。
 *
 * <p>整数均为大端序。控制帧载荷上限 256 B，音频帧上限 64 KiB。
 */
public final class RadioFrameCodec {
	public static final byte[] MAGIC = "RSF1".getBytes(StandardCharsets.US_ASCII);
	public static final byte VERSION = 1;
	public static final int HEADER_BYTES = 16;
	public static final int MAX_PROGRAM_PAYLOAD = 64 * 1024;
	public static final int MAX_CONTROL_PAYLOAD = 256;
	/** 解析失败时最多向后扫描这么多字节寻找下一个 magic。 */
	private static final int MAX_RESYNC_SCAN = 64 * 1024;

	public static final int TYPE_PROGRAM = 0x01;
	public static final int TYPE_KEEPALIVE_SILENCE = 0x02;
	public static final int TYPE_SILENCE_WINDOW = 0x03;
	public static final int TYPE_OUTPUT_GAIN = 0x04;
	public static final int TYPE_SESSION = 0x05;
	public static final int TYPE_TRACK = 0x06;
	public static final int TYPE_KEY_ROTATED = 0x07;
	public static final int TYPE_MIGRATE = 0x08;
	public static final int TYPE_END = 0x09;

	private RadioFrameCodec() {
	}

	/** 一帧。{@code payload} 在构造时复制，调用方可以复用缓冲区。 */
	public record Frame(int type, int flags, byte[] payload, int sequence) {
		public Frame {
			payload = payload == null ? new byte[0] : payload.clone();
		}
	}

	public static byte[] encode(int type, int flags, byte[] payload, int sequence) {
		byte[] body = payload == null ? new byte[0] : payload;
		ByteBuffer out = ByteBuffer.allocate(HEADER_BYTES + body.length).order(ByteOrder.BIG_ENDIAN);
		out.put(MAGIC);
		out.put(VERSION);
		out.put((byte) type);
		out.putShort((short) flags);
		out.putInt(body.length);
		out.putInt(sequence);
		out.put(body);
		return out.array();
	}

	/** 增量解码器；{@link #feed(byte[])} 会把完整帧依次交给回调。 */
	public static final class Decoder {
		private final ByteArrayOutputStream pending = new ByteArrayOutputStream();

		public void feed(byte[] bytes, int off, int len) {
			if (bytes == null || len <= 0) {
				return;
			}
			pending.write(bytes, off, len);
		}

		public void feed(byte[] bytes) {
			feed(bytes, 0, bytes == null ? 0 : bytes.length);
		}

		/** 取出下一完整帧；没有完整帧时返回 {@code null}。 */
		public Frame next() {
			byte[] all = pending.toByteArray();
			if (all.length < HEADER_BYTES) {
				return null;
			}
			int start = findMagic(all);
			if (start < 0) {
				// 没有任何 magic：只保留最后 3 字节，供下次跨 feed 拼出完整头。
				int keep = Math.min(all.length, MAGIC.length - 1);
				resetWith(all, all.length - keep, keep);
				return null;
			}
			if (start > 0) {
				resetWith(all, start, all.length - start);
				all = pending.toByteArray();
			}
			if (all.length < HEADER_BYTES) {
				return null;
			}
			ByteBuffer head = ByteBuffer.wrap(all, 0, HEADER_BYTES).order(ByteOrder.BIG_ENDIAN);
			byte[] magic = new byte[MAGIC.length];
			head.get(magic);
			if (!Arrays.equals(magic, MAGIC) || head.get() != VERSION) {
				skip(1);
				return null;
			}
			int type = head.get() & 0xFF;
			int flags = head.getShort() & 0xFFFF;
			int length = head.getInt();
			int sequence = head.getInt();
			int limit = isControl(type) ? MAX_CONTROL_PAYLOAD : MAX_PROGRAM_PAYLOAD;
			if (length < 0 || length > limit) {
				skip(HEADER_BYTES);
				return null;
			}
			if (all.length < HEADER_BYTES + length) {
				return null;
			}
			byte[] payload = Arrays.copyOfRange(all, HEADER_BYTES, HEADER_BYTES + length);
			resetWith(all, HEADER_BYTES + length, all.length - HEADER_BYTES - length);
			return new Frame(type, flags, payload, sequence);
		}

		public int bufferedBytes() {
			return pending.size();
		}

		private void resetWith(byte[] src, int off, int len) {
			pending.reset();
			if (len > 0) {
				pending.write(src, off, len);
			}
		}

		private void skip(int bytes) {
			byte[] all = pending.toByteArray();
			int keep = Math.max(0, all.length - bytes);
			resetWith(all, bytes, keep);
		}

		private static int findMagic(byte[] all) {
			int max = Math.min(all.length - MAGIC.length, MAX_RESYNC_SCAN);
			for (int i = 0; i <= max; i++) {
				boolean hit = true;
				for (int j = 0; j < MAGIC.length; j++) {
					if (all[i + j] != MAGIC[j]) {
						hit = false;
						break;
					}
				}
				if (hit) {
					return i;
				}
			}
			return -1;
		}
	}

	public static boolean isControl(int type) {
		return type != TYPE_PROGRAM && type != TYPE_KEEPALIVE_SILENCE;
	}

	public static byte[] sessionPayload(byte[] sessionId16, int reason) {
		ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
		buf.put(Arrays.copyOf(sessionId16, 16));
		buf.put((byte) reason);
		buf.put(new byte[3]);
		return buf.array();
	}

	public static byte[] keyRotatedPayload(byte[] generation16) {
		return Arrays.copyOf(generation16, 16);
	}

	public static byte[] silenceWindowPayload(int millis) {
		return ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(millis).array();
	}

	public static byte[] gainPayload(float gain, int stationHash) {
		ByteBuffer buf = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN);
		buf.putFloat(gain);
		buf.putInt(stationHash);
		return buf.array();
	}

	public static byte[] trackPayload(int trackIndex, long positionMillis) {
		ByteBuffer buf = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN);
		buf.putInt(trackIndex);
		buf.putLong(positionMillis);
		return buf.array();
	}

	public static byte[] migratePayload(int migrationId, long sourcePos, long targetPos, int bitrateKbps) {
		ByteBuffer buf = ByteBuffer.allocate(20).order(ByteOrder.BIG_ENDIAN);
		buf.putInt(migrationId);
		buf.putLong(sourcePos);
		buf.putLong(targetPos);
		buf.putShort((short) bitrateKbps);
		buf.putShort((short) 0);
		return buf.array();
	}
}
