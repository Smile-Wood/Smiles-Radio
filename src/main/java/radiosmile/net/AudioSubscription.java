package radiosmile.net;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerPlayer;

import radiosmile.SmileSRadio;
import radiosmile.radio.AudioSource;
import radiosmile.radio.RadioStation;

/**
 * 一个玩家的音频订阅状态。
 *
 * <h2>为什么要有独立读线程</h2>
 * 网络流的 {@code read()} 会<b>阻塞</b>直到上游送来数据。若在服务端主线程里直接读，
 * 每推一块就冻住整个世界 tick —— 表现为服务器卡顿、后台网络异常。
 * 因此这里开一个守护线程专职读数据，主线程的 {@link #tick()} 只做两件不阻塞的事：
 * 从队列取块、发包。
 *
 * <h2>为什么要按音频时长配速</h2>
 * 上游是实时产出的（例如 64kbps ≈ 8KB/s）。若服务端按网络带宽猛灌，
 * 会「一次发一大块、然后长时间没数据」，客户端听起来就是一顿一顿。
 * 这里按每块承载的<b>音频时长</b>计算发送间隔，让下发速率与播放速率一致，
 * 客户端缓冲才能平稳填充。
 */
public final class AudioSubscription {
	/** 队列上限（字节）：约等于客户端缓冲时长对应的数据量，超出即反压上游读取。 */
	private static final int MAX_QUEUED_BYTES = 64 * 1024;

	/**
	 * 允许的落后容差（毫秒）。
	 *
	 * <p>发送线程每 5ms 轮询一次、块间隔约 250ms，正常情况下偏差在个位数毫秒。
	 * 超过这个值说明客户端缓冲已经被吃空，此时重新锚定即可，不补发。
	 */
	private static final long LATE_TOLERANCE_MILLIS = 200L;

	private final ServerPlayer player;
	private final BlockPos pos;
	private final RadioStation station;
	private final AudioSource source;
	private final int bandwidthKbps;
	private final int clientMaxChunk;

	/**
	 * 待发数据块。
	 *
	 * <p><b>必须把曲目序号与音频文件冻结在入队时刻</b>：队列最多积压
	 * {@link #MAX_QUEUED_BYTES}（64KB ≈ 4 秒），若发包时才去读音源「当前」值，
	 * 标签会比数据早约 4 秒——客户端据此提前 {@code trackChanged} 重建解码器
	 * 并 flush 声卡，换曲时会有约 1 秒静音，且上一首最后几秒的字节会被喂进新解码器。
	 *
	 * <p>{@code file} 是同一纪律的延伸：响度归一化按「这一块属于哪首」取增益。
	 * 若在发包时才问 {@code source.currentFile()}，换曲前最后 4 秒会套用
	 * <b>下一首</b>的增益（听感是换曲前音量先一台阶）。所以文件也随块冻结。
	 */
	// 包级可见：同包的 AudioStreamManager.pump() 要用它取冻结的曲目序号与文件。
	// 不加 public 是为了不把这个内部传输结构暴露到包外。
	record Chunk(byte[] data, int trackIndex, java.nio.file.Path file) {
	}

	private final Deque<Chunk> queue = new ArrayDeque<>();
	private int queuedBytes;
	private final Thread reader;
	private volatile boolean closed;

	private int lastChunkSize;
	private long totalBytesSent;
	private long nextSendAt = System.currentTimeMillis();
	/**
	 * 配速时间轴起点。
	 *
	 * <p>不在构造时固定下来：只有首包发出那一刻才知道「这包之前究竟推了多少音频」，
	 * 起点要据此回推（见 {@link #markSent}）。若直接拿构造时刻当起点，首包之后就会空转一段；
	 * 若拿读线程的预读位置当起点，时间轴会被推到未来 4 秒（见 markSent 的说明）。
	 */
	private long streamStartAt;
	/** 首包是否已发出。首包负责确定 {@link #streamStartAt}。 */
	private boolean streamStarted;
	/** 已发送音频累计时长（毫秒），由 {@link #sentBytesFromStart} 换算而来，是闭环配速的锚点。 */
	private long audioSentMillis;
	/**
	 * 已发送字节数（相对订阅起点，只累加不重置）。
	 *
	 * <p>换算成毫秒就是「真正推给客户端的音频量」。用它而不是 {@code source.positionMillis()}：
	 * 后者是读线程的<b>预读</b>位置，领先发放位置整整一个队列（{@link #MAX_QUEUED_BYTES}）。
	 */
	private long sentBytesFromStart;
	/** 需要跳过的时长（毫秒）：预热阶段全速补发这些内容，客户端解码后丢弃。 */
	private long primeRemainingMillis;
	/** 是否处于预热阶段。 */
	private boolean priming;

	/**
	 * 设置预热时长。
	 *
	 * <p>为了让中途加入的玩家立刻听到「当前该播的内容」，需要先把目标位置之前的
	 * 音频快速补发过去（客户端丢弃不播）。否则玩家要干等几十秒甚至几分钟。
	 *
	 * <p>预热阶段不限速，以网络能承受的最快速度发送。
	 */
	public void setPrimeMillis(long millis) {
		this.primeRemainingMillis = Math.max(0L, millis);
		this.priming = this.primeRemainingMillis > 0;
	}

	public boolean isPriming() {
		return this.priming;
	}

	/** 扣除已预热的时长。 */
	public void consumePrime(long millis) {
		if (!this.priming) {
			return;
		}
		this.primeRemainingMillis -= millis;
		if (this.primeRemainingMillis <= 0) {
			this.priming = false;
			SmileSRadio.LOGGER.info("预热完成，转入正常配速播放");
		}
	}
	/**
	 * 估算的音频码率（字节/秒），用于配速与读块大小。
	 *
	 * <p>初始值按 64kbps（8KB/s）估算；本地文件可直接从时长与体积算出准确值，
	 * 网络流则随数据量自适应修正。
	 */
	private volatile int bytesPerSecond = 8192;
	/**
	 * 码率是否已由文件体积与时长精确算出。
	 *
	 * <p>本地文件无需也不该再自适应估算：读线程是<b>全速预读</b>进队列的，
	 * 它测出来的是磁盘读取速度而不是播放速度，早期实测会把 16000 B/s 的文件
	 * 估成 106666 B/s。码率是配速锚点的换算基数，一旦被放大 6 倍，
	 * 每个包承载的 250ms 音频就只被记成约 40ms，发包节奏随之失控。
	 * 因此精确值一旦算出就固定下来。
	 */
	private boolean bitrateFixed;

	public AudioSubscription(ServerPlayer player, BlockPos pos, RadioStation station,
			AudioSource source, int bandwidthKbps, int clientMaxChunk) {
		this.player = player;
		this.pos = pos;
		this.station = station;
		this.source = source;
		this.bandwidthKbps = bandwidthKbps;
		this.clientMaxChunk = clientMaxChunk;
		// 码率优先取音源给出的精确值（本地文件由体积/时长算出）。
		//
		// 这个值同时决定 readLoop 的读块大小与 markSent 的毫秒换算，
		// 若让读线程的「全速预读速度」去估，会被放大约 6 倍（预读 80KB/s vs 实播 16KB/s），
		// 于是每包 250ms 只被记成 ~40ms，配速会失控成 60ms/包。
		// 播放列表同样走这里：bytesPerSecond() 会转发当前曲目的精确值。
		// 网络流返回 0，仍由 updateBitrateEstimate 自适应估算（直播流无体积/时长可用）。
		int exactBps = source.bytesPerSecond();
		if (exactBps > 512) {
			this.bytesPerSecond = exactBps;
			this.bitrateFixed = true;
		} else {
			long duration = source.durationMillis();
			if (duration > 0 && source instanceof radiosmile.radio.FileAudioSource fileSource) {
				try {
					long size = java.nio.file.Files.size(fileSource.file());
					int bps = (int) (size * 1000L / duration);
					if (bps > 512) {
						this.bytesPerSecond = bps;
						this.bitrateFixed = true;
					}
				} catch (java.io.IOException ignored) {
					// 用默认值
				}
			}
		}

		this.reader = new Thread(this::readLoop, "RadioSmile-AudioRead");
		this.reader.setDaemon(true);
		this.reader.start();
	}

	/**
	 * <b>当前这一首曲目</b>的码率（字节/秒），是读块大小与时长兜底换算的唯一依据。
	 *
	 * <h2>为什么不能只在构造时算一次</h2>
	 * 早期把码率固定在 {@link #bytesPerSecond}（构造时取一次、{@code bitrateFixed = true}
	 * 之后再不更新），理由是「换算基数不能在换曲时跳变」。这个担心本身成立，
	 * 但做法错了——它把<b>整个订阅</b>的码率钉死成<b>第一首曲目</b>的码率。
	 *
	 * <p>播放列表里各首码率可以差几倍（{@link CacheBudget} 会在磁盘吃紧时把转码产物
	 * 从 128k 降到 96k/64k，而远程曲目可能仍是 320k），于是：
	 * <ul>
	 *   <li>读块大小按第一首算 → 低码率曲目每块承载的时长被拉长到 1 秒以上；</li>
	 *   <li>{@link AudioDurationEstimator} 解析不出帧时（MPEG2/2.5）
	 *       兜底换算用的是第一首的码率 → 时长误差正好等于两首的码率比。</li>
	 * </ul>
	 * 现在时长锚点已经改为「逐块累加本块真实时长」（见 {@link #markSent}），
	 * 换算基数不再决定配速，因此这个值可以也<b>应该</b>如实跟随当前曲目。
	 *
	 * <p>网络流返回 0，仍退回本订阅自适应估算的 {@link #bytesPerSecond}
	 * （直播流没有体积/时长可用，只能估）。
	 */
	private int liveBytesPerSecond() {
		int live = this.source.bytesPerSecond();
		return live > 512 ? live : this.bytesPerSecond;
	}

	/**
	 * 后台读取循环：把音频灌进有界队列。
	 *
	 * <p>队列满时 {@code wait()} 阻塞，形成对上游的反压——
	 * 不会把整段流缓存进内存，也不会阻塞主线程。
	 */
	private void readLoop() {
		try {
			while (!this.closed) {
				// 读块大小固定为约 250ms 音频量（按估算码率），
				// 之前用 lastChunkSize*2，而 lastChunkSize 从未被赋值导致恒为 0，
				// 每块只有 1024 字节（约 0.1 秒），配合发包节流把节奏彻底打乱。
				int want = Math.max(MIN_READ, liveBytesPerSecond() / 4);
				byte[] data = this.source.read(want);
				if (data != null && data.length == 0) {
					// 「暂时没有数据」与「流已结束」必须区分开：
					// 网络流是异步建连的（见 StreamAudioSource），建连期间 read() 返回空数组。
					// 若把空数组也当成 EOF，订阅会在连上之前就被判死——正是「切到网络电台
					// 要等很久 / 有时干脆没声」的一个原因。
					//
					// <b>「源已彻底结束」= 订阅被拆除（closed）</b>：
					// 网络电台断线现在走 StreamAudioSource 的自动重连（指数退避），
					// read() 断线期间返回空数组、读线程保持轮询，不再退出循环。
					// 所以这里只有真正的拆除才退出；空数组一律 wait 后继续。
					if (this.source.isFinished()) {
						SmileSRadio.LOGGER.info("音频源已结束，停止读取：{}", this.station.id());
						synchronized (this.queue) {
							this.queue.notifyAll();
						}
						return;
					}
					synchronized (this.queue) {
						this.queue.wait(50);
					}
					continue;
				}
				if (data == null) {
					// 换曲/回绕的两条路径必须分开，早期这里混为一谈，导致播放列表
					// 永远停在第一首（详见 HANDOVER 与 PlaylistAudioSource 的说明）：
					//
					// - 播放列表：PlaylistAudioSource.read() 内部已经「读到 EOF 就接下一首、
					//   末尾回到第 0 首」，它返回 null 只表示整条列表都不可用。
					//   此时绝不能调 reopen()——那会按时间轴在同一首内重新定位，反复重播。
					// - 单文件 / 网络流：本地文件读到末尾调 reopen() 回绕，即单曲循环
					//   （reopen 按服务端计时基准定位，保证多人仍对齐）；
					//   网络流读到 EOF 就是真的断了，直接结束。
					if (this.source instanceof radiosmile.radio.PlaylistAudioSource) {
						synchronized (this.queue) {
							this.queue.notifyAll();
						}
						return;
					}
					if (!this.station.isStreaming()) {
						this.source.reopen();
						continue;
					}
					synchronized (this.queue) {
						this.queue.notifyAll();
					}
					return;
				}
				// 曲目序号与音频文件在「读到这块数据的那一刻」就冻结下来，随数据一起入队。
				// 换曲后读到的第一块新数据才带新序号/新文件，与字节流严格对应。
				int chunkTrackIndex = this.source.trackIndex();
				java.nio.file.Path chunkFile = this.source.currentFile();
				synchronized (this.queue) {
					while (this.queuedBytes + data.length > MAX_QUEUED_BYTES && !this.closed) {
						this.queue.wait(200);
					}
					if (this.closed) {
						return;
					}
					this.queue.addLast(new Chunk(data, chunkTrackIndex, chunkFile));
					this.queuedBytes += data.length;
					this.queue.notifyAll();
				}
				// 用首批数据估算码率，供配速使用
				this.updateBitrateEstimate(data.length);
			}
		} catch (IOException e) {
			if (!this.closed) {
				SmileSRadio.LOGGER.warn("读取音频流失败：{}", this.station.id(), e);
			}
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
		}
	}

	private static final int MIN_READ = 1024;
	private long estimateSamples;
	private long estimateBytes;

	private void updateBitrateEstimate(int bytes) {
		if (this.bitrateFixed) {
			return;
		}
		this.estimateSamples++;
		this.estimateBytes += bytes;
		if (this.estimateSamples == 20) {
			// 前 20 次读取通常已覆盖流首部，估算一下平均码率
			long elapsed = Math.max(1, System.currentTimeMillis() - this.createdAt);
			int estimate = (int) Math.min(256 * 1024, (this.estimateBytes * 1000L) / elapsed);
			if (estimate > 2048) {
				this.bytesPerSecond = estimate;
			}
		}
	}

	private final long createdAt = System.currentTimeMillis();

	/**
	 * 取一块待发数据（不阻塞）；无数据返回 null。
	 *
	 * <p>返回的 {@link Chunk} 里带着<b>入队时</b>冻结的曲目序号，
	 * 发送方必须用它而不是重新读音源当前序号（见 {@link Chunk} 的说明）。
	 */
	public synchronized Chunk pollChunk() {
		synchronized (this.queue) {
			Chunk chunk = this.queue.pollFirst();
			if (chunk != null) {
				this.queuedBytes -= chunk.data().length;
				this.queue.notifyAll();
			}
			return chunk;
		}
	}

	/**
	 * 计算并推进下一块的大小。
	 *
	 * <p>块大小以「约 250ms 音频」为目标：太碎则每块都带网络头开销，
	 * 太大则客户端缓冲增长过快、音量与暂停反应变钝。
	 */
	public int nextChunkSize() {
		int byTime = Math.max(MIN_READ, liveBytesPerSecond() / 4);
		int size = AdaptiveChunkSizer.nextChunkSize(
				this.bandwidthKbps, this.clientMaxChunk, 0, this.lastChunkSize);
		// 取二者较小值：既受带宽约束，又不超过约 250ms 的音频量
		size = Math.min(size, byTime);
		size = Math.max(MIN_READ, size);
		this.lastChunkSize = size;
		return size;
	}

	public boolean isDue(long now) {
		// 预热阶段不限速：全速补发历史内容，让客户端尽快到达当前播放位置
		return this.priming || now >= this.nextSendAt;
	}

	/**
	 * 「空音量包」的发送间隔（毫秒）。
	 *
	 * <p>取 <b>200ms</b>：它要<b>比重载/换曲的空窗更密</b>，否则两头都盖不住——
	 * 客户端的过渡静音窗是按「本包声明的时长」铺开的，包与包之间只要有缝，
	 * 缝里就会重新走回「没数据 = 掉线」的判定。
	 *
	 * <p>同时远大于推送线程的 5ms 轮询粒度，不会变成刷屏。
	 */
	public static final long SILENCE_INTERVAL_MILLIS = 200L;

	/** 上次发空音量包的时刻。 */
	private volatile long lastSilenceAt;

	/** 是否该发空音量包了（与心跳各自独立计时）。 */
	public boolean isSilenceDue(long now) {
		return now - this.lastSilenceAt >= SILENCE_INTERVAL_MILLIS;
	}

	/**
	 * 记录一次空音量包。
	 */
	public void markSilenceSent(long now) {
		this.lastSilenceAt = now;
	}

	/**
	 * 上次真正发出的音频块的曲目序号；{@code -1} 表示还没发过。
	 *
	 * <p>只用来判断「本块是不是换曲后的第一块」——换曲那一刻客户端会重建解码器
	 * 并 flush 声卡，服务端要提前发一个空音量包把这段空窗声明出去。
	 */
	private int lastSentTrackIndex = -1;

	/**
	 * 记录本块的曲目序号，并回答「这是不是换曲后的第一块」。
	 *
	 * <p><b>必须在真正发包之前调用</b>，且用块里冻结的序号
	 * （见 {@link Chunk}）——用音源当前序号会让判定提前约一个队列（4 秒）。
	 *
	 * @param trackIndex 本块的曲目序号
	 * @return 是否发生了换曲（首次发包恒为 {@code false}）
	 */
	public synchronized boolean noteSentTrackIndex(int trackIndex) {
		boolean switched = this.lastSentTrackIndex >= 0 && this.lastSentTrackIndex != trackIndex;
		this.lastSentTrackIndex = trackIndex;
		return switched;
	}

	/** 上一次下发给客户端的推流增益（-1 = 还一包都没发过）。 */
	private float lastSentGain = -1.0F;

	/**
	 * 记录推流增益，并回答「要不要补发一包」。
	 *
	 * <p>增益是运行时参数（按曲实测 + 配置的 {@code targetLoudness} 换算而来），
	 * 改完不需要重烤缓存：这里发现值变了就补发，客户端下一块音频就按新值混音。
	 * 没变时只是一次浮点比较，放在每块之前调用也不会成为负担。
	 *
	 * @param gain 本块应使用的增益（0.00~1.00）
	 * @return 是否需要下发
	 */
	public synchronized boolean noteSentGain(float gain) {
		if (this.lastSentGain >= 0.0F && Math.abs(this.lastSentGain - gain) < 0.0005F) {
			return false;
		}
		this.lastSentGain = gain;
		return true;
	}


	/**
	 * 记一次发送并安排下一次。
	 *
	 * <p><b>配速锚点必须是「已经推给客户端的音频毫秒数」</b>，即
	 * {@code sentBytesFromStart * 1000 / bytesPerSecond}。
	 * 曾经用 {@code source.positionMillis()} 当锚点，那是读线程的<b>预读</b>位置：
	 * 读线程在第一包发出之前就已经把队列灌到 {@link #MAX_QUEUED_BYTES}（64KB ≈ 4 秒），
	 * 于是首包一发出锚点就被推到 4263ms，下一包要等 4 秒——听感正是
	 * 「先响一下、沉寂一段、才进入稳定主推流」。
	 * 已发送量则精确等于客户端该播到的位置，从定义上不会领先。
	 *
	 * <p>每块时长由 {@link radiosmile.radio.AudioDurationEstimator} 实测得出：
	 * 逐帧解析帧头，按 {@code 每帧采样数 / 采样率} 累加（MPEG1 为 1152 采样、
	 * MPEG2/2.5 为 576 采样），最后只舍入一次，因此没有累积偏差。
	 */
	public void markSent(long now, int bytes, byte[] data) {
		long intervalMs = radiosmile.radio.AudioDurationEstimator.estimateMillis(data, liveBytesPerSecond());
		// <b>钳制只用来挡住「坏块算出天文数字」，不能用来"修正"正常的块</b>。
		//
		// 旧上限是 1000ms，而播放列表里低码率曲目的一块可以承载 1.2 秒以上音频
		// （读块大小按约 250ms 算，但码率突然降一档时实际时长会翻几倍）。
		// 一旦被钳到 1000ms，{@link #audioSentMillis} 就比真实推出去的量<b>少算</b>一截，
		// 闭环配速于是每块都快一点 → 客户端缓冲持续净增 → 撞上限后 dropFront 丢掉最旧音频。
		// 放大到 5 秒：正常块（含换曲瞬间最长的那一块）都不会被截，
		// 而真正损坏的块依然会被兜住。
		intervalMs = Math.max(1L, Math.min(5000L, intervalMs));

		this.totalBytesSent += bytes;
		this.sentBytesFromStart += bytes;

		// <b>锚点必须按「本块真实时长」累加，绝不能用「字节数 ÷ 码率」换算</b>。
		//
		// <h2>这曾经是播放列表「丢一半包 + 另一半变噪音」的根因</h2>
		// 旧写法是 {@code audioSentMillis = sentBytesFromStart * 1000 / bytesPerSecond}。
		// 对码率恒定的单曲没问题，但播放列表里
		// {@link radiosmile.radio.PlaylistAudioSource#bytesPerSecond()} 返回的是
		// <b>整条列表的平均码率</b>，而每首曲目的实际码率可能差一倍以上。
		//
		// <p>实测 realtest 列表：平均 <b>172.8 kbps</b>，但曲目分别是
		// <b>128 kbps</b>（本地转码）与 <b>320 kbps</b>（网易云）。
		// 于是：
		// <ul>
		//   <li>播 128kbps 曲目时，同样的字节被换算成 <b>1.74 倍</b>的毫秒数
		//       → {@code desired} 大幅提前 → 服务端以约 <b>1.35 倍实时</b>速度猛发；</li>
		//   <li>客户端缓冲持续净增长，撞上 3 秒上限后 {@code dropFront} 丢弃最旧数据
		//       → 听感「一长串音频有规律地少了一半」；</li>
		//   <li>播 320kbps 曲目时反向偏低到 <b>0.54 倍速</b>，缓冲被吃空、大片欠载
		//       → 那段时间只剩静音/底噪，听感「丢的那一半变成了噪音」。</li>
		// </ul>
		//
		// <p>现在改为<b>直接累加本块的真实音频时长</b>：MP3 帧头自带比特率与采样率，
		// {@link radiosmile.radio.AudioDurationEstimator} 逐帧累加得到的毫秒数，
		// 就是「这块音频本来要播多久」的<b>精确定义</b>，与 {@code bytesPerSecond}
		// 这个字段是否准确完全无关。因此即使列表里混着 128k/320k、
		// 甚至将来混入 VBR MP3，配速也不会失真。
		//
	// <p>{@code intervalMs} 只做「防坏块」的宽钳制（[1,5000]），
	// 正常块一律按真实值累加——任何收窄都会变成固定的配速偏差，
	// 见上面那段注释里关于 1000ms 上限的说明。
		this.audioSentMillis += intervalMs;

		// 预热阶段不限速：全速补发历史内容，发送完立刻继续下一块。
		// 此时不建立时间轴——预热包客户端是丢弃的，不该占配速；
		// 时间轴留给预热结束后的首包来锚定，否则起点会回推几十分钟。
		if (this.priming) {
			this.consumePrime(intervalMs);
			this.nextSendAt = now;
			return;
		}

		// 首包：把时间轴起点回推到「本包应开始播放的时刻」，即
		// now 减去本包<b>之前</b>已发送的音频时长（audioSentMillis 此时已含本包）。
		// 这样 nextSendAt = streamStartAt + audioSentMillis = now + intervalMs，
		// 首包立即发出、下一包在一个块时长后发出，中间不会空转。
		if (!this.streamStarted) {
			this.streamStarted = true;
			// 本包<b>之前</b>推出去的量：直接用累加值减去本块时长即可，
			// 不再走「字节 ÷ 码率」那条会失真的换算（原因见上面锚点处的说明）。
			long sentBeforeMillis = Math.max(0L, this.audioSentMillis - intervalMs);
			this.streamStartAt = now - sentBeforeMillis;
			this.nextSendAt = this.streamStartAt + this.audioSentMillis;
			return;
		}

		// <b>闭环配速</b>：不累加 now + interval。
		// 开环累加会把每次调度的误差逐次累积成漂移，表现为播放节奏逐渐脱节、
		// 周期性卡顿。这里按「已发送音频总时长」算出锚定时间轴的下一拍，
		// 某拍晚了下一拍会自然补上。
		long desired = this.streamStartAt + this.audioSentMillis;
		if (desired < now - LATE_TOLERANCE_MILLIS) {
			// 落后超过 200ms：客户端缓冲已被吃空。
			// 重新锚定，让后续按正常节拍继续，而不是突发补发一串块
			// （补发会让客户端缓冲一次涌入过多数据，听感更卡）。
			//
			// 新锚点要停在「本包彻底播完」的时刻（now + intervalMs），不能直接用 now：
			// 用 now 会让下一包在 5ms 后立刻发出，等于额外往客户端缓冲里多塞一块，
			// 之后又要靠丢弃纠正。锚到本包末尾则间隔仍是标准的一个块时长。
			this.streamStartAt = now - this.audioSentMillis + intervalMs;
			desired = now + intervalMs;
		}
		this.nextSendAt = desired;
	}

	public ServerPlayer player() {
		return this.player;
	}

	public BlockPos pos() {
		return this.pos;
	}

	public RadioStation station() {
		return this.station;
	}

	public AudioSource source() {
		return this.source;
	}

	/**
	 * 当前曲目序号（播放列表换曲后随之变化）。
	 *
	 * <p>随每个音频块下发，客户端据此识别「换曲」并重建解码器；
	 * 若恒为 0，换曲后客户端会把新曲的 MP3 帧继续喂给旧解码器，
	 * 听感是两首歌糊在一起。
	 */
	public int trackIndex() {
		return this.source.trackIndex();
	}

	/**
	 * 当前流会话号（随块下发）。
	 *
	 * <p>网络流重连后递增。客户端据此重建解码器——
	 * 重连后的字节与断线前不连续，若当成同一条流继续解，
	 * 听感就是声音突然「卡回」到断线前的位置附近。
	 */
	public int sessionId() {
		return this.source.sessionId();
	}

	public long totalBytesSent() {
		return this.totalBytesSent;
	}

	public boolean isActive() {
		return !this.closed;
	}

	/** 该订阅创建时客户端声明的带宽期望（重建订阅时要沿用）。 */
	public int bandwidthKbps() {
		return this.bandwidthKbps;
	}

	/** 该订阅创建时客户端声明的单块上限（重建订阅时要沿用）。 */
	public int clientMaxChunk() {
		return this.clientMaxChunk;
	}

	public int queuedBytes() {
		synchronized (this.queue) {
			return this.queuedBytes;
		}
	}

	public void deactivate() {
		closeSource();
	}

	public void closeSource() {
		if (this.closed) {
			return;
		}
		this.closed = true;
		synchronized (this.queue) {
			this.queue.clear();
			this.queuedBytes = 0;
			this.queue.notifyAll();
		}
		this.reader.interrupt();
		this.source.close();
	}
}