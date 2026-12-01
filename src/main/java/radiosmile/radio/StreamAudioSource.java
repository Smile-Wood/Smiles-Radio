package radiosmile.radio;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;

import radiosmile.SmileSRadio;

/**
 * 网络流媒体源：服务端代为拉取上游 HTTP 流并转发给客户端。
 *
 * <p><b>为什么由服务端代理</b>：让所有玩家听到同一时刻的内容。
 * 若每个客户端各自连上游，各自缓冲深度不同，就会错开好几秒。
 * 服务端只开一条连接，把所有字节按同一节奏分发。
 *
 * <h2>上游断线后<b>自动重连</b>（用户要求恢复）</h2>
 * 早期这里有一套指数退避重连状态机，后被整体删除——当时的理由是
 * 「服务端重连 + 客户端重订阅双重抖动」。现在客户端已不再因断流重订阅，
 * 抖动来源消失；而实测断网后收音机既不报 NOSIGNAL 也永远不恢复，
 * 玩家只能重连服务器，体验不可接受。所以恢复重连，职责收拢为：
 * <ul>
 *   <li><b>服务端</b>负责把管子接回去（指数退避 1s -> 8s，无限重试），
 *       重连成功 {@link #sessionId} 递增，客户端自动重建解码器、无缝续播；</li>
 *   <li><b>客户端</b>只负责显示故障（NOSIGNAL + 底噪），见 {@code AutoSubscriber}。</li>
 * </ul>
 *
 * <h2>读不到数据时怎么办</h2>
 * 返回<b>空数组</b>（= 暂时没有数据）而不是 {@code null}（= 流已结束）：
 * {@code null} 会让上层读线程直接退出、整条订阅作废。
 * 建连期间与上游卡顿都走空数组，让上层按自己的节奏继续轮询。
 *
 * <h2>ICY 元数据</h2>
 * 很多网络电台会启用 {@code icy-metadata}，在音频字节中每 {@code icy-metaint} 字节
 * 插入一段带长度前缀的元数据（如当前曲名）。这里用 {@link IcyInputStream} 把这些块剔掉，
 * 只把纯音频字节转发给客户端——否则客户端解码器会被垃圾数据打断。
 */
public final class StreamAudioSource implements AudioSource {
	private static final int CONNECT_TIMEOUT_MS = 8000;
	private static final int READ_TIMEOUT_MS = 8000;
	private static final int MAX_REDIRECTS = 5;

	private final String url;
	private HttpURLConnection connection;
	private volatile InputStream stream;
	/** 是否已被显式关闭（区别于「暂时读不到数据/正在重连」）。 */
	private volatile boolean closed;

	/**
	 * 「正在建连」令牌：保证一条实例同一时刻只有一次建连在进行。
	 *
	 * <h2>为什么必须有</h2>
	 * 建连有两个入口——构造器起的异步线程
	 * （{@code RadioSmile-StreamConnect}）与 {@link #read} 里的
	 * {@link #reconnectIfDue()}（跑在读线程上）。而 {@code nextReconnectAt}
	 * 初值为 0，意味着 {@code read()} 第一次进 {@code reconnectIfDue()} 就认为
	 * 「立刻该重连」，此时异步建连线程<b>通常还没连完</b>（上游握手约 1 秒）。
	 * 两个线程于是各连一次上游：日志里成对出现两条「已连接网络电台」
	 * （会话 1 / 会话 2，线程名分别是 StreamConnect 与调用 read 的线程），
	 * 并且后写 {@code this.stream} 的那条把先建好的连接覆盖掉，
	 * 旧连接再也没人 disconnect——上游那边看到两条并发的 TCP 连接，
	 * 而我们只读其中一条。
	 *
	 * <p>拿到令牌的线程负责「连成功」或「安排重连」，没拿到令牌的线程直接返回：
	 * 它下一次 {@code read()} 会先看到 {@code stream != null}（连上了）或
	 * 看到被推后的 {@code nextReconnectAt}（失败了），不会空转。
	 */
	private final java.util.concurrent.atomic.AtomicBoolean connecting =
			new java.util.concurrent.atomic.AtomicBoolean();

	// ---------------- 自动重连（指数退避） ----------------

	/**
	 * 首次重连前的等待（毫秒）。
	 *
	 * <p>取 1 秒：网络闪断（几秒内恢复）是最常见的场景，
	 * 第一次重试就该赶在最前面；持续断网靠后面的指数升级兜底。
	 */
	private static final long RECONNECT_BASE_MS = 1000L;
	/**
	 * 重连间隔上限（毫秒）。
	 *
	 * <p>旧值 30 秒：网络恢复后最多要干等 30 秒才尝试重连——
	 * 用户实测「恢复后信号恢复得不够快」。压到 8 秒：加上建连超时 8s，
	 * 最坏一轮 ~16 秒内必有尝试；持续断网时对上游的请求频率仍可接受
	 * （失败日志另有 60 秒限频）。
	 */
	private static final long RECONNECT_MAX_MS = 8000L;
	/** 重连失败日志的最小间隔（毫秒）：断网几小时时避免刷满日志。 */
	private static final long FAILURE_LOG_INTERVAL_MS = 60000L;

	/** 下次重连的时刻（0 表示还没有失败记录）。 */
	private volatile long nextReconnectAt;
	/** 连续失败次数：决定退避时长，成功后清零。 */
	private volatile int reconnectAttempts;
	/** 上次打印「重连失败」日志的时刻，防止刷屏。 */
	private volatile long lastFailureLogAt;

	/** 连接断开后安排下次重连：指数退避 1s、2s、4s、8s、8s…… */
	private void scheduleReconnect() {
		if (this.closed) {
			return;
		}
		int attempts = this.reconnectAttempts++;
		long delay = Math.min(RECONNECT_BASE_MS << Math.min(attempts, 20), RECONNECT_MAX_MS);
		this.nextReconnectAt = System.currentTimeMillis() + delay;
	}

	/** 到点了就同步重连一次（在读线程上执行，阻塞的只是读线程自己）。 */
	private void reconnectIfDue() {
		if (this.closed || this.stream != null
				|| System.currentTimeMillis() < this.nextReconnectAt) {
			return;
		}
		// 建连令牌：首连的异步线程可能还在连（上游握手约 1 秒），
		// 谁先拿到令牌谁去连，另一个直接放弃这一轮，避免同一实例并发连两条上游。
		if (!this.connecting.compareAndSet(false, true)) {
			return;
		}
		try {
			// 拿到令牌后再检查一次：可能在等令牌期间别人已经连上了。
			if (this.closed || this.stream != null) {
				return;
			}
			this.connect();
			// connect() 成功时已递增 sessionId 并打日志，客户端会自动重建解码器
		} catch (IOException e) {
			if (this.closed) {
				return;
			}
			long now = System.currentTimeMillis();
			if (now - this.lastFailureLogAt >= FAILURE_LOG_INTERVAL_MS) {
				this.lastFailureLogAt = now;
				SmileSRadio.LOGGER.warn("网络电台重连失败（继续自动重试）：{} —— {}",
						this.url, e.toString());
			}
			scheduleReconnect();
		} finally {
			this.connecting.set(false);
		}
	}

	/**
	 * 流会话号。
	 *
	 * <p>重连成功（含首连）都会递增：重连后的字节与断线前不连续，
	 * 客户端按会话号变化重建解码器，不会把断线前后当成同一条流去解。
	 */
	private volatile int sessionId;
	private int icyMetaInt;

	/**
	 * <b>异步建连</b>：立即返回，真正连上游在后台线程做。
	 *
	 * <h2>为什么必须异步</h2>
	 * 上游握手实测要 <b>1 秒左右</b>（DNS + TLS + 等首包），
	 * 而 {@code StreamAudioSource} 的构造发生在 {@code AudioStreamManager.subscribe()} 里，
	 * 后者是通过 {@code server.execute()} 跑在<b>服务端主线程</b>的。
	 * 同步建连会把整个服务端 tick 冻住 1 秒——本地游戏表现为明显卡顿，
	 * 多人服务器上则是所有人一起卡。
	 *
	 * <p>异步化之后，订阅立即成功、状态立即回给客户端，数据在连上后由读线程自然取到。
	 * 代价是「刚开始订阅时 {@link #read} 可能因为还在建连而短暂返回空数组」，
	 * 这与「上游暂时没数据」是同一种情况，上层读线程本来就能正确等待。
	 */
	public StreamAudioSource(String url) {
		this.url = url;
		// 首连令牌由构造器先持有：否则读线程第一次 read() 时 nextReconnectAt 还是 0，
		// reconnectIfDue() 会认为「立刻该重连」，抢在异步建连线程之前再连一条上游。
		// 这就是日志里成对「已连接网络电台」（StreamConnect + 读线程）的根因。
		this.connecting.set(true);
		Thread connector = new Thread(this::connectQuietly, "RadioSmile-StreamConnect");
		connector.setDaemon(true);
		connector.start();
	}

	/**
	 * 首次建连（异步，见构造器）。
	 *
	 * <p>失败<b>不再永久放弃</b>：安排重连，由读线程按退避节奏重试。
	 * 玩家在此期间看到底噪与 {@code NOSIGNAL}，连上后自动恢复。
	 */
	private void connectQuietly() {
		// 令牌已由构造器持有，这里只负责释放（见 finally）。
		try {
			this.connect();
		} catch (IOException e) {
			if (!this.closed) {
				SmileSRadio.LOGGER.warn("连接网络电台失败（将自动重试）：{}", this.url);
				this.lastFailureLogAt = System.currentTimeMillis();
				scheduleReconnect();
			}
		} finally {
			this.connecting.set(false);
		}
	}

	private void connect() throws IOException {
		String target = this.url;
		for (int i = 0; i <= MAX_REDIRECTS; i++) {
			// 已关闭（订阅拆除 / 换台）就不要再连了：异步首连线程可能在 close()
			// 之后才真正开始连上游，白连一条立刻要断的 TCP，
			// 还会在成功路径上打一条「已连接网络电台」的幽灵日志。
			if (this.closed) {
				throw new IOException("已关闭: " + this.url);
			}
			HttpURLConnection conn = (HttpURLConnection) URI.create(target).toURL().openConnection();
			conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
			conn.setReadTimeout(READ_TIMEOUT_MS);
			// 请求 ICY 元数据：拿到 metaint 才能在正确位置剔除元数据块
			conn.setRequestProperty("Icy-MetaData", "1");
			conn.setRequestProperty("User-Agent", "SmileRadio/1.0");
			conn.setInstanceFollowRedirects(false);

			int code = conn.getResponseCode();
			if (code >= 300 && code < 400) {
				String location = conn.getHeaderField("Location");
				conn.disconnect();
				if (location == null || location.isBlank()) {
					throw new IOException("重定向缺少 Location: " + target);
				}
				target = URI.create(target).resolve(location).toString();
				continue;
			}
			if (code != 200) {
				conn.disconnect();
				throw new IOException("上游返回 " + code + ": " + target);
			}

			// 防御：理论上令牌保证同一时刻只有一次建连，但若旧连接还在（重连路径），
			// 先把它关干净，避免"旧 socket 没人读也没人断"的隐性泄漏。
			if (this.connection != null) {
				closeConnectionQuietly();
			}
			this.connection = conn;
			this.icyMetaInt = parseInt(conn.getHeaderField("icy-metaint"), 0);
			InputStream raw = conn.getInputStream();
			this.stream = this.icyMetaInt > 0 ? new IcyInputStream(raw, this.icyMetaInt) : raw;
			// 建连期间可能已被 close()（订阅拆除 / 换台）：此时立刻回滚，
			// 否则这条连接既没人读（read() 见 closed 直接返回 null）也没人断，
			// 会在上游留一条永不关闭的 socket。
			if (this.closed) {
				closeConnectionQuietly();
				this.stream = null;
				throw new IOException("已关闭: " + target);
			}
			// 每成功连上（含重连）都递增会话号：
			// 重连后的字节与断线前不连续，下游必须据此重置解码状态。
			this.sessionId++;
			// 连上了：退避清零，下次断线从最短间隔重新开始
			this.reconnectAttempts = 0;
			SmileSRadio.LOGGER.info("已连接网络电台 {}（icy-metaint={}，会话 {}）",
					target, this.icyMetaInt, this.sessionId);
			return;
		}
		throw new IOException("重定向次数过多: " + this.url);
	}

	/** 安静地关闭当前连接。 */
	private void closeConnectionQuietly() {
		InputStream in = this.stream;
		if (in != null) {
			try {
				in.close();
			} catch (Exception ignored) {
				// 关闭失败无所谓，下面还要 disconnect
			}
		}
		HttpURLConnection conn = this.connection;
		if (conn != null) {
			try {
				conn.disconnect();
			} catch (Exception ignored) {
				// 连接可能已失效
			}
		}
		this.connection = null;
	}

	private static int parseInt(String value, int fallback) {
		if (value == null) {
			return fallback;
		}
		try {
			return Integer.parseInt(value.trim());
		} catch (NumberFormatException e) {
			return fallback;
		}
	}

	@Override
	public byte[] read(int maxBytes) throws IOException {
		if (this.closed) {
			return null;
		}
		// 还没连上（首连进行中 / 断线重连中）：到点就重试，其余时间给上层一个等待节奏。
		//
		// <b>断线不再判死</b>（用户要求恢复重连）：读失败后这里会一直轮询重连，
		// 返回空数组让读线程保持运转；订阅也保持 active，连上后自动续播。
		InputStream in = this.stream;
		if (in == null) {
			reconnectIfDue();
			sleepQuietly(50L);
			return new byte[0];
		}
		byte[] buffer = new byte[maxBytes];
		int read;
		try {
			read = in.read(buffer);
		} catch (IOException e) {
			// 读失败（对端断开 / 读超时）：关掉这条连接，安排退避重连。
			// 不再永久放弃——上游可能几秒后就恢复，服务端负责把管子接回去。
			if (this.closed) {
				return null;
			}
			SmileSRadio.LOGGER.info("网络电台连接断开，将自动重连：{}", this.url);
			closeConnectionQuietly();
			this.stream = null;
			scheduleReconnect();
			return new byte[0];
		}
		if (read <= 0) {
			// 对端正常关闭（直播流被切断）：同样走退避重连。
			if (this.closed) {
				return null;
			}
			SmileSRadio.LOGGER.info("上游关闭连接，将自动重连：{}", this.url);
			closeConnectionQuietly();
			this.stream = null;
			scheduleReconnect();
			return new byte[0];
		}
		if (read == buffer.length) {
			return buffer;
		}
		byte[] trimmed = new byte[read];
		System.arraycopy(buffer, 0, trimmed, 0, read);
		return trimmed;
	}

	private static void sleepQuietly(long millis) {
		try {
			Thread.sleep(millis);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	/** 网络直播流总长未知。 */
	@Override
	public long durationMillis() {
		return -1L;
	}

	/**
	 * 当前的流会话号。
	 *
	 * <p><b>每成功连上一次就 +1</b>（首连算第 1 次）：上游断线后本类会自己重连，
	 * 断线前后的字节不连续，下游必须靠会话号变化重建解码器。
	 */
	@Override
	public int sessionId() {
		return this.sessionId;
	}

	@Override
	public radiosmile.radio.AudioFormat format() {
		return radiosmile.radio.AudioFormat.ofFile(this.url);
	}

	/**
	 * 流是否已彻底结束。
	 *
	 * <p><b>只有被主动关闭（订阅拆除）才为 true</b>：断线走自动重连，
	 * 读线程保持轮询，上层（{@code AudioSubscription.readLoop}）不应退出。
	 */
	@Override
	public boolean isFinished() {
		return this.closed;
	}

	@Override
	public void close() {
		// closed = 被主动关掉（订阅拆除）。此后 read() 立即返回 null、
		// isFinished() 为 true，读线程与重连轮询一并终止。
		this.closed = true;
		closeConnectionQuietly();
	}

	/**
	 * 剔除 ICY 元数据块的输入流。
	 *
	 * <p>协议：每 {@code metaInt} 字节音频之后，紧跟 1 字节长度 N（单位 16 字节），
	 * 再跟 N*16 字节元数据；N 为 0 表示本次没有元数据。
	 * 该流的 {@code read} 只返回纯音频字节，调用方无需感知。
	 */
	static final class IcyInputStream extends FilterInputStream {
		private final int metaInt;
		private int audioRemaining;
		private int metaRemaining;

		IcyInputStream(InputStream in, int metaInt) {
			super(in);
			this.metaInt = metaInt;
			this.audioRemaining = metaInt;
		}

		@Override
		public int read(byte[] b, int off, int len) throws IOException {
			if (len <= 0) {
				return 0;
			}
			// 先把待跳过的元数据吃掉
			while (this.metaRemaining > 0) {
				int skipped = (int) this.in.skip(this.metaRemaining);
				if (skipped <= 0) {
					int one = this.in.read();
					if (one < 0) {
						return -1;
					}
					skipped = 1;
				}
				this.metaRemaining -= skipped;
			}

			if (this.audioRemaining <= 0) {
				// 到了元数据边界：读长度字节
				int lengthByte = this.in.read();
				if (lengthByte < 0) {
					return -1;
				}
				this.metaRemaining = lengthByte * 16;
				this.audioRemaining = this.metaInt;
				return this.read(b, off, len);
			}

			int toRead = Math.min(len, this.audioRemaining);
			int read = this.in.read(b, off, toRead);
			if (read > 0) {
				this.audioRemaining -= read;
			}
			return read;
		}

		@Override
		public int read() throws IOException {
			byte[] one = new byte[1];
			int read = this.read(one, 0, 1);
			return read <= 0 ? -1 : (one[0] & 0xFF);
		}
	}
}
