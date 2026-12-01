package radiosmile.radio;

/** 当前服务端 HTTP 音频能力的运行时快照，供 S2C 握手包读取。 */
public final class HttpAudioRuntime {
	private static volatile boolean enabled;
	private static volatile int port;
	private static volatile String host = "";

	private HttpAudioRuntime() {
	}

	public static boolean enabled() {
		return enabled;
	}

	public static int port() {
		return port;
	}

	public static String host() {
		return host;
	}

	public static void setEnabled(boolean value) {
		enabled = value;
	}

	public static void setPort(int value) {
		port = value;
	}

	public static void setHost(String value) {
		host = value == null ? "" : value;
	}
}
