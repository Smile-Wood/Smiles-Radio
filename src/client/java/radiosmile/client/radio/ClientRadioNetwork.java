package radiosmile.client.radio;

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.FriendlyByteBuf;

import radiosmile.net.RadioNetworking;

/** 客户端网络处理。 */
public final class ClientRadioNetwork {
	/** 已收到的音频块计数，用于诊断。 */
	private static final java.util.concurrent.atomic.AtomicLong AUDIO_CHUNK_COUNT =
			new java.util.concurrent.atomic.AtomicLong();

	private ClientRadioNetwork() {
	}

	public static void register() {
		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_STATIONS,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					long epoch = buf.readLong();
					String json = buf.readUtf(1 << 20);
					// HTTP BETA 握手信息追加在既有字段之后；旧服务端不会发这些字段。
					boolean httpEnabled = buf.isReadable() && buf.readBoolean();
					int httpPort = httpEnabled && buf.isReadable() ? buf.readInt() : 0;
					String httpHost = httpEnabled && buf.isReadable() ? buf.readUtf(1024) : "";
					String httpKey = httpEnabled && buf.isReadable() ? buf.readUtf(1024) : "";
					String httpRates = httpEnabled && buf.isReadable() ? buf.readUtf(1024) : "";
					String httpDefault = httpEnabled && buf.isReadable() ? buf.readUtf(64) : "";
					int httpProbeMs = httpEnabled && buf.isReadable() ? buf.readVarInt() : 5000;
					radiosmile.client.audio.HttpAudioClient.configure(httpEnabled, httpPort,
							httpHost, httpKey, httpRates, httpDefault, httpProbeMs);
					client.execute(() -> ClientRadioData.acceptStations(epoch, json));
				});

		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_SELECT_ACK,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					String stationId = buf.readUtf();
					String hash = buf.readUtf();
					long epoch = buf.readLong();
					float volume = buf.readFloat();
					int formatId = buf.readVarInt();
					long skipMillis = buf.readVarLong();
					net.minecraft.core.BlockPos ackPos = buf.readBlockPos();
					client.execute(() -> {
						ClientRadioPlayback.onAck(stationId, hash, epoch);
						// 握手包里的解码元数据：客户端只需要「跳过的时长」。
						// formatId 仍然要读出来（协议字段还在，跳过不读会让后续字节错位），
						// 但<b>不再往下传</b>：客户端只解 MP3，没有第二条解码路径可分流。
						radiosmile.radio.AudioFormat announced = radiosmile.radio.AudioFormat.byId(formatId);
						if (announced != radiosmile.radio.AudioFormat.MP3
								&& announced != radiosmile.radio.AudioFormat.UNKNOWN) {
							// 只提示不拦截：最终以实到数据块为准（握手值理论上不会和实到数据不一致，
							// 但拦截点放在唯一解码的地方更好维护）。
							radiosmile.SmileSRadio.LOGGER.warn(
									"握手告知的音频格式 {} 不是 MP3，客户端只接受 MP3", announced);
						}
						radiosmile.client.audio.ClientAudioPlayer.setPendingMetadata(skipMillis);
						// <b>应用该方块自己的音量</b>（各收音机独立）。
						//
						// 混音时读的是<b>按方块坐标存的那张表</b>（{@code PcmSink#volumeFor}），
						// 早期这里只写了全局字段 {@code blockVolume}，而它<b>从不参与增益计算</b>——
						// 于是服务端下发的音量被静默丢弃，该方块永远按 1.0（满增益）播放。
						// 表现正是「音量不受混音控制」：节目与底噪都按满幅出声。
						// 必须按 ackPos 写进 per-block 表，全局字段只作为「最近一次设置」留档。
						radiosmile.client.audio.PcmSink.INSTANCE.setVolumeFor(ackPos.asLong(), volume);
						radiosmile.client.audio.PcmSink.INSTANCE.setBlockVolume(volume);

						// <b>顺序很重要</b>：先让调台噪淡入，再让旧音频淡出。
						//
						// 之前是「先 stop 再播噪声」，听感是旧音频戛然而止、
						// 然后才冒出沙沙声——两件事被硬生生分成两步。
						// 正确的电台手感是「一边沙沙响着，一边旧台淡出」，
						// 所以噪声必须提前到旧音频真正停止【之前】开始。
						//
						// 回执带方块坐标，噪声立刻知道该按哪台收音机的
						// 音量/距离/声像播放，与节目完全一致。
						radiosmile.client.audio.PcmSink.INSTANCE.playTuningNoise(ackPos);

						// 紧接着旧音频会被淡出并移除，新订阅的数据要等建连 + 预热，
						// 这中间同样是一段「没有任何音源供数」的空窗——一并声明掉，
						// 免得换台时也响一段弱网底噪。
						radiosmile.client.audio.PcmSink.INSTANCE.beginTransitionSilence();

						// 然后让旧音频淡出（不是硬切），与噪声重叠约 120ms，
						// 这样交界处没有断点。服务端此刻已开始为新频道建连
						// （网络流约 1 秒），旧内容不再是「当前节目」。
						if (ackPos != null && !ackPos.equals(net.minecraft.core.BlockPos.ZERO)) {
							radiosmile.client.audio.ClientAudioPlayer.fadeOutAndStop(ackPos, 120);
						}
					});
				});

		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_ICON,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					String stationId = buf.readUtf();
					byte[] bytes = buf.readByteArray(1 << 20);
					// 追加字段：服务端回显请求的档位 + 这张原图的内容版本。
					// 旧服务端不发这两个字段，读不到就按「默认档 + 无版本」处理，
					// 客户端会退化成「靠发出时的占位推档位」的老行为。
					int px = buf.isReadable() ? buf.readVarInt() : 0;
					String hash = buf.isReadable() ? buf.readUtf(64) : "";
					// 低24：大图分片。partTotal > 1 时本包只是一片，
					// 攒齐才上屏；老服务端/单包小图没有这三个字段，直接处理。
					int partIndex = buf.isReadable() ? buf.readVarInt() : 0;
					int partTotal = buf.isReadable() ? buf.readVarInt() : 1;
					int totalSize = buf.isReadable() ? buf.readVarInt() : bytes.length;
					if (partTotal <= 1) {
						client.execute(() -> ClientRadioData.acceptIcon(stationId, bytes, px, hash));
						return;
					}
					byte[] full = assembleIconPart(stationId, px, hash, totalSize,
							partIndex, partTotal, bytes);
					if (full != null) {
						client.execute(() -> ClientRadioData.acceptIcon(stationId, full, px, hash));
					}
				});

		// 音频数据块
		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_AUDIO_CHUNK,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					String stationId = buf.readUtf();
					int trackIndex = buf.readVarInt();
					int sessionId = buf.readVarInt();
					int formatId = buf.readVarInt();
					byte[] data = buf.readByteArray(1 << 20);
					AUDIO_CHUNK_COUNT.incrementAndGet();
					// HTTP 通道启用后 S2C 不再推音频字节；即便迟到的旧块也不能喂进同一条解码器。
					if (radiosmile.client.audio.HttpAudioClient.isActive(pos)) {
						return;
					}
					// 不能在渲染线程喂音频：管道满时 feed() 会阻塞，直接卡住画面。
					// 这里交给专用的音频摄入线程。
					radiosmile.client.audio.ClientAudioPlayer.enqueue(
							pos, stationId, trackIndex, sessionId,
							radiosmile.radio.AudioFormat.byId(formatId), data);
				});

		// 「推流增益」：把该音源的混音电平乘上一个系数。
		//
		// 本地曲目按**逐曲实测响度**归一化到配置的目标电平（-30 LUFS）：
		// 服务端在预热阶段实测每首曲子的电平，播放时换算成这个系数下发。
		// 网络电台是原样透传的上游流，恒为 1.0。
		//
		// <b>由服务端主动下发、值变才发</b>，所以改配置不需要重新预热缓存。
		// 这条通道是新开的：旧客户端没注册它，服务端 canSend 为 false 会直接跳过，
		// 不会污染音频字节流。
		//
		// <b>载荷带 stationId</b>（本轮新增）：增益属于「某一台节目」，不是方块的
		// 固有属性。客户端据此判断该增益包是否仍然适用于当前播放的频道——
		// 换台时旧台滞后的增益包会被自动作废，不再需要「把增益重置为 1.0」
		// 那种把业务值当清理信号的危险手段（见 PcmSink#setStreamGain）。
		// 不 hop 主线程：只写一个并发 map，值必须在本块混音前就位。
		//
		// 载荷带 stationId：增益属于「某一台节目」，不是方块的固有属性。
		// 客户端据此判断该增益包是否仍适用于当前播放的频道——换台时旧台滞后的
		// 增益包会被自动作废，不再需要「把增益重置为 1.0」那种把业务值当清理
		// 信号的危险手段（见 PcmSink#setStreamGain）。
		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_OUTPUT_GAIN,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					String stationId = buf.readUtf();
					float gain = buf.readFloat();
					radiosmile.client.audio.PcmSink.INSTANCE
							.setStreamGain(pos.asLong(), stationId, gain);
				});

		// 「空音量包」：服务端声明「接下来这段是换曲预载/重载，请输出数字静音」。
		//
		// <b>它不带任何音频字节</b>，绝不能被喂给解码器；作用只有一个——
		// 把混音器的过渡静音窗往后铺，让它在预载期间不把「没有任何音源供数」
		// 当成弱网去响底噪（见 PcmSink#beginTransitionSilence）。
		//
		// <b>不 hop 到主线程</b>：窗口是时间敏感的（覆盖范围只有几百毫秒），
		// 再等一个客户端 tick（最多 50ms）会让开头露在窗外。
		// 这个方法只写 volatile 时间戳与混音线程独占的计数器，可以在网络线程直接调。
		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_AUDIO_SILENCE,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					buf.readBlockPos();          // 方块坐标：目前不参与判定，读掉以免字节错位
					buf.readUtf();               // 频道 id：同上，为日志对齐预留
					buf.readVarInt();            // 曲目序号：换曲仍以数据块为准
					int millis = buf.readVarInt();
					// <b>这里绝不触发调台噪</b>：本包的职责就是「声明静音、防止客户端
					// 把预载空窗误判成服务器故障而去响底噪」。换曲是台内正常衔接，
					// 不是调台跳变，不该有噪声盖在上面；调台噪只在真正的换台
					// （S2C_SELECT_ACK / handleChunk 换台路径）触发。
					radiosmile.client.audio.PcmSink.INSTANCE.beginTransitionSilence(millis);
				});

		// 服务端重载了电台配置：包体里带着「哪些频道被重建了」。
		//
		// <b>只给真正发生跳变的频道做掩护</b>：早期无论听什么台，收到这个包就播调台噪 +
		// 开 2 秒静音窗。但重载只重建本地台订阅，网络电台（客户端直连上游）一次都没断，
		// 却被同一段噪声糊了一遍——用户反馈「网络电台在重载的时候也会有底噪，
		// 但网络电台不归本地重载底噪管」。
		//
		// 现在按频道清单筛选：听网络台的玩家不在清单里，什么都不做（保持安静）。
		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_RELOADED,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					int count = buf.readVarInt();
					java.util.Set<String> rebuilt = new java.util.HashSet<>();
					for (int i = 0; i < count; i++) {
						rebuilt.add(buf.readUtf());
					}
					client.execute(() -> {
						if (rebuilt.isEmpty()) {
							// 没有任何频道被重建（例如全服都没人在听本地台）：
							// 没有跳变就没有掩护的理由，宁可安静。
							radiosmile.SmileSRadio.LOGGER.info("服务端重载完成，无频道跳变（保持安静）");
							return;
						}
						int covered = 0;
						for (long key : radiosmile.client.audio.PcmSink.INSTANCE.activeBlockKeys()) {
							String current = radiosmile.client.audio.PcmSink.INSTANCE.stationOf(key);
							if (current == null || !rebuilt.contains(current)) {
								// 这一台没被重建（网络电台 / 别的频道）：它的字节流是连续的，
								// 加噪声只会凭空制造一段"故障感"。
								continue;
							}
							radiosmile.client.audio.PcmSink.INSTANCE.playTuningNoise(
									net.minecraft.core.BlockPos.of(key));
							covered++;
						}
						if (covered == 0) {
							radiosmile.SmileSRadio.LOGGER.info(
									"服务端重载了 {} 个频道 {}，但本机没有在听（保持安静）",
									rebuilt.size(), rebuilt);
							return;
						}
						radiosmile.SmileSRadio.LOGGER.info(
								"服务端重载了 {} 个频道 {}，其中 {} 台在本机，播放跳变将由调台噪掩盖",
								rebuilt.size(), rebuilt, covered);
						// 重建订阅（含重新打开文件 / 按新基准定位）的空窗比普通换曲长，
						// 给一个更长的窗；上限由 PcmSink 自己钳住
						// （TRANSITION_SILENCE_MAX_MILLIS），真坏掉的台仍会按时响底噪。
						radiosmile.client.audio.PcmSink.INSTANCE.beginTransitionSilence(2000);
					});
				});

		// 曲目下载中断（低21）：服务端播放进程已释放文件并跳到下一首。
		// 客户端在对应收音机的方位起一段调台噪——盖住跳曲瞬间的音频突变。
		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_TRACK_ABORT,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					String stationId = buf.readUtf();
					client.execute(() -> {
						radiosmile.client.audio.PcmSink.INSTANCE.playTuningNoise(
								pos == null || pos.equals(net.minecraft.core.BlockPos.ZERO) ? null : pos);
						radiosmile.SmileSRadio.LOGGER.info(
								"{} 的曲目下载中断，播放已跳到下一首（调台噪已掩盖）", stationId);
					});
				});

		// 随身听自身状态（选台 + 音量 + 配对方块）：来自玩家 NBT。
		// 界面打开时会主动查询一次；这里负责回填缓存并刷新已打开的随身听界面。
		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_WALKMAN_STATE,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					String station = buf.readUtf(256);
					float volume = buf.readFloat();
					// 尾随字段（新服务端才有）：配对坐标 + 维度。旧服务端读到这就没了，
					// 缓存保持 null，界面回退到读方块的 walkman_owner。
					net.minecraft.core.BlockPos paired =
							buf.isReadable() ? buf.readBlockPos() : null;
					String pairedDimension = buf.isReadable() ? buf.readUtf(256) : "";
					client.execute(() -> {
						walkmanSelection = station;
						walkmanVolume = volume;
						walkmanPairedPos = paired;
						walkmanPairedDimension = pairedDimension;
						if (client.screen instanceof radiosmile.client.gui.WalkmanScreen screen) {
							screen.applyServerState(station, volume);
						}
						// 配对关系变了 → 耳机音频的归属跟着变：
						// 刚配对就该停掉耳边那条、改为听方块；刚解除则反过来。
						radiosmile.client.radio.HeadphoneAudio.refresh();
					});
				});

		// 随身听 HUD 提示（取代 actionbar）：左下角一层盖在所有界面之上。
		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_WALKMAN_HUD,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					byte icon = buf.readByte();
					net.minecraft.network.chat.Component text = buf.readComponent();
					int durationMs = buf.readInt();
					client.execute(() -> radiosmile.client.hud.WalkmanHud.show(
							radiosmile.net.HudIcon.byId(icon), text, durationMs));
				});

		// 订阅状态
		ClientPlayNetworking.registerGlobalReceiver(RadioNetworking.S2C_AUDIO_STATUS,
				(Minecraft client, ClientPacketListener handler, FriendlyByteBuf buf, PacketSender sender) -> {
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					int status = buf.readVarInt();
					client.execute(() -> {
						// 把状态记进方块实体的「客户端显示状态」：
						// 渲染层据此点亮红灯并在液晶屏上写出 NOSIGNAL。
						//
						// <b>只有"网络电台没信号"才点亮屏幕</b>（本轮收窄）。
						// 屏幕上的 NOSIGNAL 是给玩家的一句话："上游网络断了"。
						// 而下面这些状态<b>不是</b>信号问题，点亮会误导：
						//   - TOO_FAR    ：玩家自己走远了（走进范围就会自动恢复）
						//   - STOPPED    ：服务端主动停推（重载 / 服主操作）
						//   - UNKNOWN_STATION / NO_AUDIO / UNSUPPORTED_FORMAT：
						//                  服主配置或转码问题，与"信号"无关
						// 它们仍然要打日志（排查需要），只是不上屏幕。
						markFault(client, pos, displayStatusFor(client, pos, status));
						if (status != radiosmile.net.AudioStatus.OK) {
							// <b>同一方块的同一种故障只报一次</b>：重试期间服务端可能反复回同一个状态码，
							// 每次打 WARN 会把日志刷满。状态没变就不再重复（变化时仍会报）。
							radiosmile.client.audio.ClientAudioPlayer
									.logFaultOnce(pos, status);
							// <b>走哪条入口要按语义分流</b>——这里是 HANDOVER 第十二节
							// 「一个函数不要承担两种语义」的直接应用：
							//
							//   TOO_FAR：玩家走远了，是<b>位置</b>问题，不是链路故障。
							//     它等价于"暂时不要这个台"（走进 48 格 AutoSubscriber 会自动重订阅），
							//     所以走 stop()：撤销播放意图，安静。
							//     早期它和别的故障一样走 stopForFailure()，修好底噪之后会变成
							//     "底噪响在一台玩家根本听不到的收音机上"，而且意图卡在 true 不撤。
							//
							//   其它非 OK：玩家仍然想听，只是暂时失败——走 stopForFailure()，
							//     保留播放意图，让故障提示音与自动重连都有依据。
							// <b>UNKNOWN_STATION 也要"持续噪音"</b>（用户明确要求）：
							// 方块记着一个不存在的频道时，玩家听到的应该是底噪，
							// 而不是死寂——死寂分不清"设备坏了"和"台没了"。
							// stopForFailure 保留播放意图，底噪因此有依据持续响。
						if (radiosmile.net.RadioNetworking.isHeadphonesPos(pos)) {
							// 耳机订阅失败按原因分流（用户实测反馈：不存在的电台在耳机上
							// 既没有"无信号"提示、也没有底噪——死寂分不清设备坏了还是台没了）：
							//
							//   UNKNOWN_STATION / TIMEOUT：<b>持续性故障</b>——
							//     台不存在（永远不会有数据）或上游断了（短时间内回不来）。
							//     复用 AutoSubscriber 耳机看门狗的同一套动作：
							//     保留播放意图 + markFaultReported（打开混音器的
							//     faultSignalAllowed）+ 全局归属底噪 + 随身听 HUD 提示。
							//     显示必须走 WalkmanHud.showSignalLost()（自带 8 秒冷却），
							//     不能走 markFault——它的显示收窄依赖方块实体，
							//     虚拟坐标查不到区块会被收窄成 OK。
							//
							//   TOO_FAR / STOPPED：没戴耳机 / 没配对——这是"暂时不要"，
							//     保持安静地停（原行为）：设备没毛病，沙沙响反而误导。
							if ((status == radiosmile.net.AudioStatus.UNKNOWN_STATION
									|| status == radiosmile.net.AudioStatus.TIMEOUT)
									&& radiosmile.client.audio.ClientAudioPlayer.wantsStream(pos)) {
								radiosmile.client.audio.PcmSink.INSTANCE.setPlaybackWanted(true);
								radiosmile.client.audio.PcmSink.INSTANCE.markFaultReported();
								// 底噪归属与看门狗同一规则：没有方块归属时才登记全局
								// （归属是单一字段，见 PcmSink#hasNoiseBlockAnchor）。
								if (!radiosmile.client.audio.PcmSink.INSTANCE.hasNoiseBlockAnchor()) {
									radiosmile.client.audio.PcmSink.INSTANCE.setNetworkNoiseSource(null);
								}
								// 数据若真回来（台修好 / 重连成功），第一块音频让底噪自然淡出
								radiosmile.client.audio.ClientAudioPlayer.noteFaultNoise(pos);
								radiosmile.client.hud.WalkmanHud.showSignalLost();
							} else {
								radiosmile.client.audio.ClientAudioPlayer.stop(pos);
							}
						} else if (status == radiosmile.net.AudioStatus.TOO_FAR) {
							radiosmile.client.audio.ClientAudioPlayer.stop(pos);
						} else if (status == radiosmile.net.AudioStatus.TIMEOUT) {
							// <b>TIMEOUT 走「轻量故障路径」，不拆流、不重订阅。</b>
							//
							// 服务端在上游断流时主动宣告 TIMEOUT（见 AudioStreamManager#pump）。
							// 此时服务器仍然认为客户端在播放、订阅原样保留，
							// 上游的重连由服务端 StreamAudioSource 的自动退避重连负责；
							// 客户端这边只需要点亮故障表现（灯 + NOSIGNAL + 底噪），
							// 等 Stream 的流对象被真实音频块唤醒（handleChunk）后自动灭灯。
							//
							// 若这里也走 stopForFailure（拆流），AutoSubscriber 会在 6 秒后
							// 重订阅 → 服务端拆掉旧订阅重建新源 → 打断正在退避重连的旧源，
							// 形成「每 6 秒重来一次」的双重抖动。
							if (radiosmile.client.audio.ClientAudioPlayer.wantsStream(pos)) {
								radiosmile.client.audio.PcmSink.INSTANCE.setPlaybackWanted(true);
								radiosmile.client.audio.PcmSink.INSTANCE.markFaultReported();
								radiosmile.client.audio.PcmSink.INSTANCE.setNetworkNoiseSource(pos);
							}
						} else {
							// stopForFailure 内部已经处理了"保留播放意图 + 注册噪音归属方块"，
							// 这里不要再重复调一遍 PcmSink（会绕开 REQUESTED 判据）。
							radiosmile.client.audio.ClientAudioPlayer.stopForFailure(pos);
						}
						} else {
							// OK：链路恢复。让混音器按自己的落音速率淡出底噪，
							// 不要硬切（硬切听感是"沙"地一下断掉）。
							radiosmile.client.audio.PcmSink.INSTANCE.onLinkRecovered();
							// <b>网络电台：客户端自己从上游拉流</b>（架构约定：
							// 服务端只维护订阅状态机，音频不经服务端）。
							// 订阅 OK = 服务端认可播放，这里起拉流线程直连上游；
							// 本地电台则确保没有残留的拉流任务。
							if (radiosmile.net.RadioNetworking.isHeadphonesPos(pos)) {
								// <b>耳机订阅</b>：没有方块可读频道，频道取自随身听缓存。
								// 耳机固定走 S2C（服务端既然回了 OK，本地台的音频块会自己到）；
								// 只有网络电台需要本机直连上游——这条通道与收音机完全相同，
								// 只是键换成了耳机那个虚拟坐标。
								radiosmile.radio.RadioStation station =
										radiosmile.client.radio.ClientRadioData.findStation(walkmanSelection);
								if (station != null && station.isStreaming()) {
									radiosmile.client.audio.ClientAudioPlayer.startStreamFeed(
											pos, station.id(), station.file());
								} else {
									radiosmile.client.audio.ClientAudioPlayer.stopStreamFeed(pos);
								}
							} else if (client.level != null
									&& client.level.getBlockEntity(pos)
											instanceof radiosmile.block.entity.RadioBlockEntity be) {
								radiosmile.radio.RadioStation station =
										radiosmile.client.radio.ClientRadioData.findStation(be.getStation());
								if (station != null && radiosmile.client.audio.HttpAudioClient.canUse()
									&& !radiosmile.client.audio.HttpAudioClient.shouldFallback(pos)) {
								// HTTP 模式下服务端只保留订阅状态，音频从 HTTP 端口拉取。
								radiosmile.client.audio.ClientAudioPlayer.stopStreamFeed(pos);
								radiosmile.client.audio.HttpAudioClient.start(pos, station.id());
							} else if (station != null && station.isStreaming()) {
								radiosmile.client.audio.ClientAudioPlayer.startStreamFeed(
										pos, station.id(), station.file());
							} else {
								radiosmile.client.audio.ClientAudioPlayer.stopStreamFeed(pos);
							}
							}
						}
					});
				});
	}

	/**
	 * 把「服务端状态码」翻译成「屏幕上该显示什么」。
	 *
	 * <h2>为什么需要这一层</h2>
	 * 状态码是<b>传输层</b>的事实（订阅成功/失败及原因），
	 * 而屏幕上的 {@code NOSIGNAL} 是给玩家看的一句<b>话</b>：
	 * "上游网络断了"。两者<b>不是一一对应</b>的关系。
	 *
	 * <p>早期直接把所有非 OK 都显示成 NOSIGNAL，于是：
	 * <ul>
	 *   <li>玩家走远了（{@code TOO_FAR}）→ 屏幕显示"无信号"，
	 *       但其实是玩家自己的位置问题，走进范围就恢复；</li>
	 *   <li>服主把音频文件删了（{@code NO_AUDIO}）→ 也显示"无信号"，
	 *       这个提示会把人往"查网络"的方向带偏，而真因在文件。</li>
	 * </ul>
	 *
	 * <h2>规则</h2>
	 * <ul>
	 *   <li>{@code OK} → 清除显示（不点亮）。</li>
	 *   <li>{@code TIMEOUT} → 点亮 NOSIGNAL。<b>但仅当该方块当前频道是网络电台</b>：
	 *       本地文件不存在"信号"这回事，读不到是配置/转码问题，
	 *       显示 NOSIGNAL 属于误导。</li>
	 *   <li>其它 → <b>不点亮</b>（日志照打，屏幕保持干净）。</li>
	 * </ul>
	 *
	 * @return 要写入方块实体的状态；返回 {@code OK} 表示不显示故障
	 */
	private static int displayStatusFor(Minecraft client, net.minecraft.core.BlockPos pos, int status) {
		if (status == radiosmile.net.AudioStatus.OK) {
			return radiosmile.net.AudioStatus.OK;
		}

		// <b>未知频道 / 配置已失效的频道：一定要显示 NOSIGNAL</b>（用户明确要求）。
		//
		// 场景：方块上存着某个频道 id，但服主重载配置后那个条目没了或变无效。
		// 这时玩家面对的是一台"有频道、却什么都放不出来"的收音机——
		// 如果屏幕保持干净，他会以为设备坏了；显示 NOSIGNAL 才是对的。
		if (status == radiosmile.net.AudioStatus.UNKNOWN_STATION) {
			return status;
		}

		// 只有"数据超时/链路断了"才是信号问题
		if (status != radiosmile.net.AudioStatus.TIMEOUT) {
			return radiosmile.net.AudioStatus.OK;
		}
		// 再确认频道类型：本地/自定义电台不该出现"无信号"
		if (client == null || client.level == null || !client.level.isLoaded(pos)) {
			// 读不到方块就保守不显示，避免误报
			return radiosmile.net.AudioStatus.OK;
		}
		if (client.level.getBlockEntity(pos)
				instanceof radiosmile.block.entity.RadioBlockEntity be) {
			String stationId = be.getStation();
			// <b>方块记着的频道已经不在配置里了</b>（重载后失效 / 一直被写坏）：
			// 同样按"未知频道"报警。这条覆盖了"客户端没收到 UNKNOWN_STATION 状态包"
			// 的情况（例如重载时玩家正好不在线、或状态包在途丢失）。
			//
			// <b>但列表未加载时绝不能判"未知"</b>：那会把所有频道都误判成未知，
			// 于是每 0.5 秒点亮一次、收到音频又清掉 —— 表现正是"NOSIGNAL 一直闪"。
			// 进服时已主动请求列表（见 AudioLifecycleHooks），这里只做保守兜底。
			if (radiosmile.client.radio.ClientRadioData.isLoaded()
					&& !stationId.isBlank()
					&& radiosmile.client.radio.ClientRadioData.findStation(stationId) == null) {
				return radiosmile.net.AudioStatus.UNKNOWN_STATION;
			}
			for (radiosmile.radio.RadioStation station : radiosmile.client.radio.ClientRadioData.stations()) {
				if (station.id().equals(stationId)) {
					return station.isStreaming()
							? status
							: radiosmile.net.AudioStatus.OK;
				}
			}
		}
		// 读不到方块（区块没加载等）：保守不显示
		return radiosmile.net.AudioStatus.OK;
	}

	/**
	 * 记录/清除某个方块的故障显示状态。
	 *
	 * <p>只写客户端方块实体（不写盘、不跨端同步）：故障是<b>每个客户端各自观察到的结果</b>
	 * （A 走远了听不到、B 还听得到），不是方块的客观属性。
	 */
	private static void markFault(Minecraft client, net.minecraft.core.BlockPos pos, int status) {
		if (client.level == null) {
			return;
		}
		// <b>收音机方块断流不弹 HUD 消息</b>（用户明确）：方块有自己的故障表现
		// ——屏幕 NOSIGNAL + 底噪，玩家面对方块时看得见；HUD 红字
		// 「与电台的信号丢失」只给<b>随身听</b>弹（耳机断流时没有方块屏幕可看，
		// 由 AutoSubscriber 的耳机看门狗直接调 WalkmanHud.showSignalLost）。
		// 走到这里的 status 已是 {@link #displayStatusFor} 收窄后的「显示状态」，
		// 只负责点亮方块屏幕，不再附带任何消息。
		// 区块可能尚未加载：那时没有可显示的方块，忽略即可
		if (!client.level.isLoaded(pos)) {
			return;
		}
		if (client.level.getBlockEntity(pos)
				instanceof radiosmile.block.entity.RadioBlockEntity be) {
			be.setClientFaultStatus(status == radiosmile.net.AudioStatus.OK ? 0 : status);
			// 同步一份"屏幕上是否亮着 ERR"的影子标志给 ClientAudioPlayer，
			// 让它能在数据恢复时省掉一次主线程排队（见 clearClientFaultOnResume）。
			// 真值仍然只存在方块实体里，这里只是加速用的镜像。
			radiosmile.client.audio.ClientAudioPlayer.noteFaultShown(
					status != radiosmile.net.AudioStatus.OK);
		}
	}

	/** 标记某个方块为故障（供本地检测到的失败复用，例如解码失败）。 */
	public static void markLocalFault(net.minecraft.core.BlockPos pos, int status) {
		markFault(net.minecraft.client.Minecraft.getInstance(), pos, status);
	}

	/** 订阅某个方块的音频流。 */
	public static void subscribeAudio(net.minecraft.core.BlockPos pos, String stationId) {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_AUDIO_SUBSCRIBE)) {
			return;
		}
		// 这是"玩家想要这个台"的正式声明，先记下来：
		// 若服务端在第一个音频块到达之前就报失败（NO_AUDIO 等），
		// 故障入口要靠它才能知道"玩家还在等"，而不是"用户已经关台"。
		radiosmile.client.audio.ClientAudioPlayer.noteStreamRequested(pos);
		var config = radiosmile.client.config.RadioClientConfig.get();
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeBlockPos(pos == null ? net.minecraft.core.BlockPos.ZERO : pos);
		buf.writeUtf(stationId);
		buf.writeVarInt(config.maxBandwidthKbps);
		buf.writeVarInt(config.maxChunkBytes);
		boolean useHttp = config.useHttpAudio
				&& radiosmile.client.audio.HttpAudioClient.canUse()
				&& !radiosmile.client.audio.HttpAudioClient.shouldFallback(pos);
		buf.writeBoolean(useHttp);
		ClientPlayNetworking.send(RadioNetworking.C2S_AUDIO_SUBSCRIBE, buf);
	}

	/** 明确以旧 S2C 通道重新订阅（HTTP 失败后的回退）。 */
	public static void subscribeAudioS2C(net.minecraft.core.BlockPos pos, String stationId) {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_AUDIO_SUBSCRIBE)) {
			return;
		}
		var config = radiosmile.client.config.RadioClientConfig.get();
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeBlockPos(pos == null ? net.minecraft.core.BlockPos.ZERO : pos);
		buf.writeUtf(stationId);
		buf.writeVarInt(config.maxBandwidthKbps);
		buf.writeVarInt(config.maxChunkBytes);
		buf.writeBoolean(false);
		ClientPlayNetworking.send(RadioNetworking.C2S_AUDIO_SUBSCRIBE, buf);
	}

	/** 退订。 */
	public static void unsubscribeAudio(net.minecraft.core.BlockPos pos) {
		// 主动退订 = 不再想要这个台。先撤销意图，避免随后到达的状态包把它重新点亮。
		radiosmile.client.audio.ClientAudioPlayer.clearStreamRequested(pos);
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_AUDIO_UNSUBSCRIBE)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeBlockPos(pos == null ? net.minecraft.core.BlockPos.ZERO : pos);
		ClientPlayNetworking.send(RadioNetworking.C2S_AUDIO_UNSUBSCRIBE, buf);
	}

	/** 清空方块记录的频道（选择被取消时用）。 */
	public static void clearStation(net.minecraft.core.BlockPos pos) {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_SELECT_STATION)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeUtf("");
		buf.writeBlockPos(pos == null ? net.minecraft.core.BlockPos.ZERO : pos);
		ClientPlayNetworking.send(RadioNetworking.C2S_SELECT_STATION, buf);
	}

	/**
	 * 把音量写回服务端的方块 NBT。
	 *
	 * @param activate 是否允许把<b>待机</b>中的机器唤醒。拖滑块时传 {@code false}
	 *                 （只设设备音量，机器继续不出声）；按「确定」时传 {@code true}。
	 */
	public static void setVolume(net.minecraft.core.BlockPos pos, float volume, boolean activate) {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_SET_VOLUME)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeBlockPos(pos == null ? net.minecraft.core.BlockPos.ZERO : pos);
		buf.writeFloat(volume);
		buf.writeBoolean(activate);
		ClientPlayNetworking.send(RadioNetworking.C2S_SET_VOLUME, buf);
	}

	/** 旧调用点：按「确定」语义处理（允许唤醒）。 */
	public static void setVolume(net.minecraft.core.BlockPos pos, float volume) {
		setVolume(pos, volume, true);
	}

	/** 请求列表（打开界面或点击扫描时调用）。 */
	public static void requestStations() {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_REQUEST_STATIONS)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		ClientPlayNetworking.send(RadioNetworking.C2S_REQUEST_STATIONS, buf);
	}

	// ---------------------------------------------------------------- 随身听

	/**
	 * 服务端告知的「我的随身听配对了哪台机器」。
	 *
	 * <p>{@code null} = 还不知道（旧服务端没下发这个字段，或者包还没到）；
	 * {@link net.minecraft.core.BlockPos#ZERO} = 未配对；其它 = 配对的坐标。
	 *
	 * <p>为什么不读方块上的 {@code walkman_owner}：那是服务端内部标记，
	 * 一旦方块上残留一条孤儿 owner（例如服务端曾经误判「方块已失效」而
	 * 解除配对、却没清方块标记），按钮就会永久变灰且点不动。走服务端权威
	 * 状态后，界面的「已配对」严格等于「服务端认为我配对的就是这台」。
	 */
	private static volatile net.minecraft.core.BlockPos walkmanPairedPos = null;

	/** 配对坐标所在维度（仅用于展示/排查，界面判定仍按坐标）。 */
	private static volatile String walkmanPairedDimension = "";

	/** 是否已拿到过服务端下发的配对状态（旧服务端为 {@code false}）。 */
	public static boolean walkmanPairStateKnown() {
		return walkmanPairedPos != null;
	}

	/** 本玩家的随身听是否与<b>任何</b>一台收音机处于配对状态（不论在哪个维度、连不连得上）。 */
	public static boolean isWalkmanPaired() {
		net.minecraft.core.BlockPos paired = walkmanPairedPos;
		return paired != null && !paired.equals(net.minecraft.core.BlockPos.ZERO);
	}

	/**
	 * 与随身听配对的连接距离（格），必须与服务端 {@code WalkmanRegistry#PAIR_RANGE} 一致。
	 *
	 * <p>两边算的是同一件事，判据一定要同源：客户端判早了会白发一次订阅
	 * （服务端回 STOPPED、白等一轮退避），判晚了耳机就不接管、出现空窗。
	 */
	private static final double WALKMAN_LINK_RANGE = 15.0;

	/**
	 * 配对的收音机<b>此刻连得上</b>吗（同维度且在 {@value #WALKMAN_LINK_RANGE} 格内）。
	 *
	 * <p>与 {@link #isWalkmanPaired()} 的区别就是蓝牙的两层语义：
	 * 走远 / 跨维度掉的是连接，配对还在。耳机要靠这个值决定音频归谁——
	 * 连得上就听方块，连不上就自己接过来放。
	 *
	 * <p>为什么在客户端现算，不等服务端下发：服务端的连接状态由巡检
	 * （约 2 秒一轮）维护，等它下发会让耳机在「已经走远」时还哑着最多 2 秒。
	 * 客户端每 0.5 秒有一轮兜底刷新，用自己脚下的坐标算，一走出 15 格就能接上。
	 * 若恰好与服务端判定差一拍，服务端会回 STOPPED（{@code canUseHeadphones}），
	 * 权威结果永远以服务端为准。
	 */
	public static boolean isWalkmanLinkedToHere() {
		net.minecraft.core.BlockPos paired = walkmanPairedPosHere();
		if (paired == null) {
			return false;
		}
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		if (client.player == null) {
			return false;
		}
		return client.player.distanceToSqr(paired.getX() + 0.5, paired.getY() + 0.5, paired.getZ() + 0.5)
				<= WALKMAN_LINK_RANGE * WALKMAN_LINK_RANGE;
	}

	/** 本玩家的随身听是否正配对着这台收音机。 */
	public static boolean isWalkmanPairedTo(net.minecraft.core.BlockPos pos) {
		if (pos == null) {
			return false;
		}
		net.minecraft.core.BlockPos paired = walkmanPairedPos;
		return paired != null
				&& !paired.equals(net.minecraft.core.BlockPos.ZERO)
				&& paired.equals(pos);
	}

	/**
	 * 配对的那台收音机，且<b>就在当前维度</b>；没配对 / 不在本维度返回 {@code null}。
	 *
	 * <p>为什么必须校验维度：方块坐标只在维度内唯一，跨维度时 (0,64,0) 到处都是。
	 * 随身听界面的「确认」会用它<b>立刻订阅</b>（见 {@code WalkmanScreen}）——
	 * 不校验就会把别的维度里同坐标的某台收音机当成自己的那台去订阅。
	 */
	public static net.minecraft.core.BlockPos walkmanPairedPosHere() {
		net.minecraft.core.BlockPos paired = walkmanPairedPos;
		if (paired == null || paired.equals(net.minecraft.core.BlockPos.ZERO)) {
			return null;
		}
		var client = net.minecraft.client.Minecraft.getInstance();
		if (client.level == null) {
			return null;
		}
		String dimension = walkmanPairedDimension;
		if (dimension != null && !dimension.isBlank()
				&& !dimension.equals(client.level.dimension().location().toString())) {
			return null;
		}
		return paired;
	}

	/** 随身听音量（客户端缓存，供界面回显玩家 NBT 里的值）。 */
	private static volatile float walkmanVolume = 1.0F;

	/** 随身听音量（客户端缓存值）。 */
	public static float walkmanVolume() {
		return walkmanVolume;
	}

	/**
	 * 通知服务端「某个音量界面被打开了」。
	 *
	 * <p>服务端借此刷新 {@code LastVolume}（待机前的音量），且只在当时
	 * 音量不为 0 时记——0 是待机瞬态，不是玩家设定的响度。
	 *
	 * @param blockPos 方块界面（或随身听此刻绑定的那台方块）的坐标；
	 *                 {@code null} 表示随身听自己的音量界面
	 */
	public static void noteUiOpened(net.minecraft.core.BlockPos blockPos) {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_UI_OPENED)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeBoolean(blockPos == null);
		buf.writeBlockPos(blockPos == null ? net.minecraft.core.BlockPos.ZERO : blockPos);
		ClientPlayNetworking.send(RadioNetworking.C2S_UI_OPENED, buf);
	}

	/**
	 * 请求随身听自身状态（选台 + 音量）。
	 *
	 * <p><b>进世界时就请求一次</b>（{@code ClientPlayConnectionEvents.JOIN}）：
	 * 这两个值存在<b>玩家 NBT</b> 里，客户端进世界时是空的，而后续要做的是
	 * 头戴耳机这类「不用打开界面」的功能，不能等到玩家按 Insert 才拿到。
	 * 打开随身听界面时会再对齐一次。
	 * 配对关系不走这条通道——它从方块实体的 {@code walkman_owner} 直接读。
	 */
	public static void requestWalkmanState() {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_WALKMAN_QUERY)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		ClientPlayNetworking.send(RadioNetworking.C2S_WALKMAN_QUERY, buf);
	}

	/** 断开连接时清掉随身听缓存：下一个服务器 / 存档是另一份玩家 NBT。 */
	public static void resetWalkmanState() {
		walkmanSelection = "";
		walkmanVolume = 1.0F;
		// 回到「未知」：新服务器的首个 S2C_WALKMAN_STATE 会重新填上
		walkmanPairedPos = null;
		walkmanPairedDimension = "";
		// 上一局的提示不该挂到下一局（左下角那行是纯客户端状态）
		radiosmile.client.hud.WalkmanHud.clear();
	}

	/** 随身听当前选择的频道（纯客户端缓存，供界面回显上次选择）。 */
	private static volatile String walkmanSelection = "";

	/** 随身听当前选择的频道（客户端缓存值，与服务端登记可能有一包的延迟）。 */
	public static String walkmanSelection() {
		return walkmanSelection;
	}

	/** 更新随身听选择的频道：先记缓存（界面立即回显），再发服务端登记。 */
	public static void setWalkmanStation(String stationId) {
		walkmanSelection = stationId == null ? "" : stationId;
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_WALKMAN_SELECT)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeUtf(walkmanSelection);
		ClientPlayNetworking.send(RadioNetworking.C2S_WALKMAN_SELECT, buf);
	}

	/** 更新随身听音量（服务端转写给配对的收音机；未配对时服务端忽略）。 */
	public static void setWalkmanVolume(float volume) {
		// 本地缓存同步更新：耳机音量是即时生效的，等 S2C 回推会有半秒滞后
		walkmanVolume = Math.max(0.0F, Math.min(1.0F, volume));
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_WALKMAN_VOLUME)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeFloat(volume);
		ClientPlayNetworking.send(RadioNetworking.C2S_WALKMAN_VOLUME, buf);
	}

	/** 请求与某台收音机配对（服务端校验 15 格距离并把随身听频道同步过去）。 */
	public static void pairWalkman(net.minecraft.core.BlockPos pos) {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_WALKMAN_PAIR)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeBlockPos(pos == null ? net.minecraft.core.BlockPos.ZERO : pos);
		ClientPlayNetworking.send(RadioNetworking.C2S_WALKMAN_PAIR, buf);
	}

	/**
	 * Magiclink：把「界面里选好的频道」搬进随身听，并让机器静音。
	 *
	 * <p><b>带的是界面上高亮的那一项，不是方块 NBT 里存的那个</b>：
	 * 玩家点了列表里的台就算「选好了」，不需要先按确定——按确定是<b>把这台机器</b>
	 * 换成那个台，Magiclink 是<b>把那个台塞给随身听</b>，两件事互不依赖。
	 * 早前这里让服务端自己读方块 NBT，于是「切到 B 台但没确定，Magiclink 一下
	 * 搬走的却是 A 台」，看着列表里的 B 却听见 A，就是歧义本身。
	 *
	 * <p>空串表示界面上没有选中任何台（服务端会回一句「没有可搬的节目」）。
	 * 同时仍带坐标：搬运的目标是「你打开的这台机器」，服务端据此做范围校验、
	 * 该静音的静音、该解绑的解绑。
	 */
	public static void magicLink(net.minecraft.core.BlockPos pos, String stationId) {
		if (pos == null || !ClientPlayNetworking.canSend(RadioNetworking.C2S_WALKMAN_MAGICLINK)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeBlockPos(pos);
		buf.writeUtf(stationId == null ? "" : stationId, 256);
		ClientPlayNetworking.send(RadioNetworking.C2S_WALKMAN_MAGICLINK, buf);
	}

	/**
	 * 主动断开随身听与收音机的连接（随身听界面上的按钮）。
	 *
	 * <p>不带坐标：服务端只认「这个玩家自己那条配对」，
	 * 客户端不需要、也不该告诉它该断哪一台。
	 */
	public static void unpairWalkman() {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_WALKMAN_UNPAIR)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		ClientPlayNetworking.send(RadioNetworking.C2S_WALKMAN_UNPAIR, buf);
	}

	public static void selectStation(String stationId, net.minecraft.core.BlockPos pos) {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_SELECT_STATION)) {
			return;
		}
		// <b>调台噪在点台瞬间就起，不等服务端回执</b>（用户实测反馈：
		// 「声音没了噪音才起」「淡入的时机还是太晚了」）。
		//
		// 拧旋钮的那一刻，喇叭里就该是沙沙声——旧台此刻还在放，
		// 噪声与它重叠，正是真实收音机的手感（一边沙沙响着一边旧台淡出）。
		// 若等 S2C_SELECT_ACK 才触发，旧节目已经放到了最后一刻，
		// 噪声起音时节目正好消失，听感是「声音没了噪音才冒出来」。
		//
		// 坐标此时就是本方块的坐标（换台不改方块位置）；
		// 回执到达后的那次触发落在去重窗内，只会「重新撑住」不重置增益。
		// 若选择失败（服务端不回执），旧音频继续供数，
		// 「连续稳定」判定会把噪声自然淡出——不会卡在沙沙声里。
		radiosmile.client.audio.PcmSink.INSTANCE.playTuningNoise(pos);
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeUtf(stationId);
		buf.writeBlockPos(pos == null ? net.minecraft.core.BlockPos.ZERO : pos);
		ClientPlayNetworking.send(RadioNetworking.C2S_SELECT_STATION, buf);
	}

	/**
	 * 请求图标。
	 *
	 * @param px 当前界面需要的长边像素；服务端会吸附到档位后出图
	 */
	public static void requestIcon(String stationId, int px) {
		if (!ClientPlayNetworking.canSend(RadioNetworking.C2S_REQUEST_ICON)) {
			return;
		}
		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeUtf(stationId);
		buf.writeVarInt(Math.max(0, px));
		ClientPlayNetworking.send(RadioNetworking.C2S_REQUEST_ICON, buf);
	}

	// ------------------------------------------------------------------
	// S2C_ICON 分片组装（低24）
	// ------------------------------------------------------------------

	/** 进行中的图标组包：键 = {@code stationId|px}。 */
	private static final java.util.concurrent.ConcurrentHashMap<String, IconAssembly> ICON_PARTS =
			new java.util.concurrent.ConcurrentHashMap<>();

	/** 一张图的组包状态。 */
	private static final class IconAssembly {
		final byte[] data;
		final String hash;
		final java.util.BitSet received;
		final long createdAt = System.currentTimeMillis();

		IconAssembly(int totalSize, String hash) {
			this.data = new byte[totalSize];
			this.hash = hash;
			this.received = new java.util.BitSet();
		}
	}

	/**
	 * 收到一片：写入组包缓冲，齐了返回完整字节，否则返回 {@code null}。
	 *
	 * <p>键用 {@code stationId|px}：同一频道的同一档不会并发两份（客户端
	 * {@code IN_FLIGHT} 保证同时只有一个请求在飞），重发/新内容会用
	 * 新的 {@code totalSize/hash} 覆盖旧缓冲，不会拼错。
	 */
	private static byte[] assembleIconPart(String stationId, int px, String hash,
			int totalSize, int partIndex, int partTotal, byte[] chunk) {
		// 先清掉过期组包：某一片丢了（丢包/断线）缓冲会永远等不齐，10 秒后作废
		long now = System.currentTimeMillis();
		ICON_PARTS.values().removeIf(a -> now - a.createdAt > 10_000L);
		String key = stationId + "|" + px;
		IconAssembly assembly = ICON_PARTS.compute(key, (k, existing) -> {
			if (existing != null && existing.hash.equals(hash)
					&& existing.data.length == totalSize) {
				return existing;
			}
			// 内容变了 / 上次的没拼完就换了内容：从头来
			return new IconAssembly(totalSize, hash);
		});
		if (partIndex < 0 || partIndex >= partTotal) {
			ICON_PARTS.remove(key);
			return null;
		}
		// 服务端是「等分」：每片长度 = ceil(total/pieces)，末片可短。
		// 用 totalSize 与 partTotal 反推本片应在的偏移，不依赖片长。
		int pieceSize = (totalSize + partTotal - 1) / partTotal;
		int offset = Math.min(partIndex * pieceSize, totalSize);
		int copy = Math.min(chunk.length, totalSize - offset);
		if (copy <= 0) {
			return null;
		}
		System.arraycopy(chunk, 0, assembly.data, offset, copy);
		assembly.received.set(partIndex);
		if (assembly.received.cardinality() < partTotal) {
			return null;
		}
		ICON_PARTS.remove(key);
		return assembly.data;
	}
}