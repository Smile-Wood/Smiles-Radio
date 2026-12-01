package radiosmile.net.http;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import radiosmile.SmileSRadio;
import radiosmile.radio.AudioTranscoder;

/**
 * 服务端静音 MP3 模板生成器。
 *
 * <p>模板只存在内存，不落盘——适配 10 GB / 99% 占用的服务器。
 * 输出无 ID3、无 Xing，可直接接在节目帧之后送进 JLayer。
 */
public final class SilenceMp3 {
	private static final ConcurrentHashMap<Integer, byte[]> CACHE = new ConcurrentHashMap<>();
	private static final int TEMPLATE_MILLIS = 500;

	private SilenceMp3() {
	}

	/** 取指定码率的 500 ms 静音 MP3；ffmpeg 不可用时返回 {@code null}。 */
	public static byte[] template(int bitrateKbps) {
		byte[] cached = CACHE.get(bitrateKbps);
		if (cached != null) {
			return cached.clone();
		}
		if (bitrateKbps <= 0) {
			return null;
		}
		byte[] generated = generate(bitrateKbps);
		if (generated == null || generated.length == 0) {
			return null;
		}
		CACHE.putIfAbsent(bitrateKbps, generated.clone());
		return generated;
	}

	private static byte[] generate(int bitrateKbps) {
		Process process = null;
		try {
			ProcessBuilder pb = new ProcessBuilder(
					AudioTranscoder.currentFfmpegPath(),
					"-hide_banner", "-loglevel", "error",
					"-f", "lavfi", "-i", "anullsrc=r=44100:cl=stereo",
					"-t", String.format(java.util.Locale.ROOT, "%.3f", TEMPLATE_MILLIS / 1000.0),
					"-c:a", "libmp3lame", "-b:a", bitrateKbps + "k",
					"-map_metadata", "-1", "-write_xing", "0", "-id3v2_version", "0",
					"-f", "mp3", "pipe:1");
			pb.redirectErrorStream(false);
			process = pb.start();
			byte[] bytes = readBounded(process.getInputStream());
			boolean finished = process.waitFor(10, TimeUnit.SECONDS);
			if (!finished) {
				process.destroyForcibly();
				return null;
			}
			if (process.exitValue() != 0) {
				return null;
			}
			return bytes;
		} catch (IOException e) {
			SmileSRadio.LOGGER.warn("生成 {}k 静音 MP3 失败：{}", bitrateKbps, e.getMessage());
			return null;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return null;
		} finally {
			if (process != null && process.isAlive()) {
				process.destroyForcibly();
			}
		}
	}

	private static byte[] readBounded(InputStream in) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		byte[] buf = new byte[8192];
		int total = 0;
		int n;
		while ((n = in.read(buf)) > 0) {
			total += n;
			if (total > 256 * 1024) {
				throw new IOException("静音模板超过 256 KiB");
			}
			out.write(buf, 0, n);
		}
		return out.toByteArray();
	}
}
