package radiosmile.net;

import java.nio.charset.StandardCharsets;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import net.fabricmc.fabric.api.networking.v1.PacketSender;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;

import radiosmile.SmileSRadio;
import radiosmile.net.http.HandshakeRegistry;
import radiosmile.net.http.HttpAudioServer;
import radiosmile.net.http.HttpKeys;
import radiosmile.radio.HttpAudioRuntime;
import radiosmile.radio.RadioStation;
import radiosmile.radio.RadioStationRegistry;

/** 服务端网络处理：响应列表请求、选择频道、图标请求。 */
public final class RadioServerNetwork {
	private RadioServerNetwork() {
	}

	public static void register() {
		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_REQUEST_STATIONS,
				(server, player, handler, buf, sender) -> sendStations(server, player));

		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_SELECT_STATION,
				(server, player, handler, buf, sender) -> {
					String stationId = buf.readUtf();
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					server.execute(() -> {
						// 在收音机上换台 = 接管这台机器：断开随身听配对，
						// 否则配对关系还在，随身听的下一次改动会把刚选的频道覆盖掉。
						// （只调音量不走这条通道，那里不同步断开，见 C2S_SET_VOLUME）
						WalkmanRegistry.onManualStation(player, pos, stationId);
						persistSelection(player, pos, stationId);
						sendSelectAck(player, stationId, pos);
					});
				});

		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_REQUEST_ICON,
				(server, player, handler, buf, sender) -> {
					String stationId = buf.readUtf();
					// 客户端按自己的 GUI 缩放报需求；旧客户端不带这个字段，按默认档。
					int px = buf.isReadable() ? buf.readVarInt() : 0;
					// 图标可能是服务器上的文件，也可能是任意网络地址：
					// 网络下载最长要等 8 秒，绝不能放在服务端主线程里做
					// （主线程一停，所有玩家的音频与逻辑都跟着停）。
					ICON_EXECUTOR.execute(() -> {
						RadioStation station = findStation(stationId);
						byte[] bytes = RadioStationRegistry.readIconBytes(station, px);
						String hash = radiosmile.radio.IconLibrary.hash(station);
						// 发包必须回主线程：Fabric 的网络发送要在服务端线程执行。
						server.execute(() -> sendIcon(player, stationId, px, hash, bytes));
					});
				});

		// 音频订阅：客户端声明带宽期望与单块上限，服务端按自适应块大小推送
		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_AUDIO_SUBSCRIBE,
				(server, player, handler, buf, sender) -> {
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					String stationId = buf.readUtf();
					int bandwidthKbps = buf.readVarInt();
					int maxChunk = buf.readVarInt();
					// 追加字段：旧服务端读到前 4 项即可，尾随字节不影响解析。
					boolean useHttpAudio = buf.isReadable() && buf.readBoolean();
					server.execute(() -> AudioStreamManager.subscribe(
							player, pos, stationId, bandwidthKbps, maxChunk, useHttpAudio));
				});

		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_AUDIO_UNSUBSCRIBE,
				(server, player, handler, buf, sender) -> {
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					server.execute(() -> AudioStreamManager.unsubscribe(player, pos));
				});

		// 音量写回方块 NBT（否则关掉界面 / 重进世界就丢失）
		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_SET_VOLUME,
				(server, player, handler, buf, sender) -> {
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					float volume = buf.readFloat();
					// 尾随的 activate 是新版客户端加的：旧包读不到时按 true 处理，
					// 保持旧客户端「拖一下就响」的行为（见 persistVolume）。
					boolean activate = !buf.isReadable() || buf.readBoolean();
					server.execute(() -> {
						// 拧音量<b>不算接管</b>，配对保留（换台才断开，见 C2S_SELECT_STATION）。
						//
						// 这里不再把音量同步给随身听：滑块绑的永远是「谁的真实响度」，
						// 方块界面永远绑方块，随身听界面配对时也绑方块、未配对才绑自己
						// （见 `RadioScreen#volumeTargetsBlock`）。两端各存各的设备音量，
						// 断开之后随身听自然回到连接前那个数——不需要再互相覆盖。
						persistVolume(player, pos, volume, activate);
					});
				});

		// ---------------------------------------------------------------- 随身听
		// 三个入口都只做「读包 + 回主线程」，真正的逻辑在 WalkmanRegistry。
		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_WALKMAN_SELECT,
				(server, player, handler, buf, sender) -> {
					String stationId = buf.readUtf(256);
					server.execute(() -> WalkmanRegistry.setSelection(player, stationId));
				});

		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_WALKMAN_VOLUME,
				(server, player, handler, buf, sender) -> {
					float volume = buf.readFloat();
					server.execute(() -> WalkmanRegistry.setVolume(player, volume));
				});

		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_WALKMAN_PAIR,
				(server, player, handler, buf, sender) -> {
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					server.execute(() -> WalkmanRegistry.pair(player, pos));
				});

		// 收音机界面上的「Magiclink」：把界面里选好的频道搬进随身听，机器静音。
		// 频道由客户端给（玩家可能只点了列表还没按确定），坐标仍用于归属判断。
		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_WALKMAN_MAGICLINK,
				(server, player, handler, buf, sender) -> {
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					String station = buf.isReadable() ? buf.readUtf(256) : "";
					server.execute(() -> WalkmanRegistry.magicLink(player, pos, station));
				});

		// 随身听界面上的「断开连接」：不认方块，只清自己这条配对
		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_WALKMAN_UNPAIR,
				(server, player, handler, buf, sender) ->
						server.execute(() -> WalkmanRegistry.disconnect(player)));

		// 打开随身听界面时回一次自身状态（选台 + 音量来自玩家 NBT）
		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_WALKMAN_QUERY,
				(server, player, handler, buf, sender) ->
						server.execute(() -> WalkmanRegistry.queryState(player)));

		// 音量界面被打开：刷新「待机前的音量」（见 WalkmanRegistry#noteUiOpened）
		ServerPlayNetworking.registerGlobalReceiver(RadioNetworking.C2S_UI_OPENED,
				(server, player, handler, buf, sender) -> {
					boolean walkman = buf.readBoolean();
					net.minecraft.core.BlockPos pos = buf.readBlockPos();
					server.execute(() -> {
						if (walkman || pos == null || pos.equals(net.minecraft.core.BlockPos.ZERO)) {
							WalkmanRegistry.noteUiOpened(player);
						} else {
							noteBlockUiOpened(player, pos);
						}
					});
				});
	}

	/**
	 * 收音机界面被打开：把当前的<b>设备音量</b>记成 {@code LastVolume}。
	 *
	 * <p>只在音量不为 0 时记。0 是待机瞬态——玩家刚把滑块拖到底，或者
	 * Magiclink / 换台让机器临时闭嘴；拿它当「玩家设定的响度」会让下次
	 * 唤醒（配对借喇叭、重新选台）彻底没声。
	 *
	 * <p>距离校验与 {@link #persistVolume} 同一条线：普通界面 8 格，
	 * 配对中的玩家放宽到蓝牙半径。
	 */
	private static void noteBlockUiOpened(ServerPlayer player, net.minecraft.core.BlockPos pos) {
		var level = player.level();
		if (!level.isLoaded(pos)) {
			return;
		}
		double limitSqr = 64.0;
		if (WalkmanRegistry.isPairedTo(player, pos)) {
			double range = WalkmanRegistry.PAIR_RANGE + 1.0;
			limitSqr = range * range;
		}
		if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > limitSqr) {
			return;
		}
		if (level.getBlockEntity(pos) instanceof radiosmile.block.entity.RadioBlockEntity be
				&& be.getRealVolume() > 0.001F) {
			be.setLastVolume(be.getRealVolume());
		}
	}

	/**
	 * 把音量写回方块 NBT，同样做距离校验。
	 *
	 * @param activate 是否允许把待机中的机器唤醒。
	 *                 <b>拖动滑块时为 false</b>：只改设备音量（RealVolume），
	 *                 实际增益继续留 0——否则 Magiclink 之后随手拧一下旋钮，
	 *                 那台机器就会开始播自己留着的旧频道，和耳机里刚搬走的台
	 *                 对不上（用户看到的「随身听和收音机播放错位」）。
	 *                 按「确定」才是明确的「我要听」，那时传 true 唤醒。
	 */
	private static void persistVolume(ServerPlayer player, net.minecraft.core.BlockPos pos,
			float volume, boolean activate) {
		if (pos == null) {
			return;
		}
		var level = player.level();
		if (!level.isLoaded(pos)) {
			return;
		}
		// 距离上限：普通界面要求站在机器旁（8 格）。
		// <b>但随身听配对时滑块绑的就是这台方块</b>，而蓝牙连接半径是 15 格——
		// 若仍按 8 格拒收，玩家站在 10 格处拖随身听滑块会「拖了没反应」。
		double limitSqr = 64.0;
		if (WalkmanRegistry.isPairedTo(player, pos)) {
			double range = WalkmanRegistry.PAIR_RANGE + 1.0;
			limitSqr = range * range;
		}
		if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > limitSqr) {
			return;
		}
		if (level.getBlockEntity(pos) instanceof radiosmile.block.entity.RadioBlockEntity be) {
			// <b>滑块 = 真实响度</b>：设备音量总是跟着写。
			// 实际增益分两种情况：
			//   - 已经在播（volume > 0）→ 跟着调，听感实时响应；
			//   - 待机（volume = 0）→ 只有明确「确定」才唤醒；单纯拖动保持待机。
			// 拖到 0 永远是「手动待机」，不受 activate 影响。
			be.setRealVolume(volume);
			boolean wasStandby = be.getVolume() <= 0.0F;
			if (!activate && wasStandby && volume > 0.0F) {
				AudioStreamManager.muteBlock(pos);
			} else {
				be.setVolume(volume);
			}
			// 音量归零 = 待机：立刻停推送（客户端那边 scan 到 0 会主动退订）。
			// 音量回升时不用在这里重建——客户端下一轮扫描（≤0.5 秒）会重新订阅。
			if (be.getVolume() <= 0.0F) {
				AudioStreamManager.muteBlock(pos);
			}
		}
	}

	/** 下发电台列表 + 播放计时基准（所有人共用同一基准，从而保证听到的一致）。 */
	public static void sendStations(MinecraftServer server, ServerPlayer player) {
		if (!ServerPlayNetworking.canSend(player, RadioNetworking.S2C_STATIONS)) {
			return;
		}
		JsonArray arr = new JsonArray();
		for (RadioStation station : RadioStationRegistry.stations()) {
			JsonObject obj = station.toJson();
			obj.addProperty("hash", RadioStationRegistry.fileHash(station.id()));
			arr.add(obj);
		}
		String json = arr.toString();

		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeLong(RadioStationRegistry.startEpochMillis());
		buf.writeUtf(json);
		// HTTP 握手凭证只在服务端确实启用该 BETA 功能时下发。
		// 追加在既有字段之后：旧客户端只读前两个字段，尾随字节不会破坏解析。
		buf.writeBoolean(HttpAudioRuntime.enabled());
		buf.writeInt(HttpAudioRuntime.port());
		buf.writeUtf(HttpAudioRuntime.host() == null ? "" : HttpAudioRuntime.host());
		String handshakeKey = HttpAudioRuntime.enabled()
				? HttpKeys.hex(HandshakeRegistry.handshakeKey(player.getUUID())) : "";
		buf.writeUtf(handshakeKey);
		if (HttpAudioRuntime.enabled()) {
			buf.writeUtf(String.join(",", RadioStationRegistry.httpAudio().bitrates()));
			buf.writeUtf(RadioStationRegistry.httpAudio().defaultBitrate());
			buf.writeVarInt(RadioStationRegistry.httpAudio().probeWindowMs());
		} else {
			buf.writeUtf("");
			buf.writeUtf("");
			buf.writeVarInt(5000);
		}
		ServerPlayNetworking.send(player, RadioNetworking.S2C_STATIONS, buf);
	}

	/**
	 * 把选中的频道写回方块 NBT，并限定距离防止远程篡改。
	 *
	 * <p>这一步是「再次打开界面默认高亮当前频道」能成立的前提：
	 * 没有持久化，方块就记不住上次选了什么。
	 */
	private static void persistSelection(ServerPlayer player, net.minecraft.core.BlockPos pos,
			String stationId) {
		if (pos == null) {
			return;
		}
		var level = player.level();
		if (!level.isLoaded(pos)) {
			return;
		}
		// 只允许操作 8 格范围内的收音机，避免任意方块被远程改写
		if (player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5) > 64.0) {
			SmileSRadio.LOGGER.warn("玩家 {} 尝试修改距离过远的收音机 {}", player.getName().getString(), pos);
			return;
		}
		if (level.getBlockEntity(pos) instanceof radiosmile.block.entity.RadioBlockEntity be) {
			be.setStation(stationId);
		}
	}

	/** 回执里带上该方块的音量，客户端据此显示本机独立的音量值。 */
	private static void sendSelectAck(ServerPlayer player, String stationId, net.minecraft.core.BlockPos pos) {
		float volume = 1.0F;
		if (pos != null && player.level().getBlockEntity(pos)
				instanceof radiosmile.block.entity.RadioBlockEntity be) {
			volume = be.getVolume();
		}
		if (!ServerPlayNetworking.canSend(player, RadioNetworking.S2C_SELECT_ACK)) {
			return;
		}
		String hash = RadioStationRegistry.fileHash(stationId);
		long epoch = RadioStationRegistry.startEpochMillis();

		// 握手包一次性下发所有「客户端解码/同步所需」的元数据，避免每块重复发送：
		// 采样格式、应跳过的时长、计时基准。
		radiosmile.radio.RadioStation station = findByid(stationId);
		radiosmile.radio.AudioFormat format = radiosmile.radio.AudioFormat.UNKNOWN;
		long skipMillis = 0L;
		if (station != null) {
			format = radiosmile.radio.AudioFormat.ofFile(station.file());
			skipMillis = computeSkipMillis(station);
		}

		FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeUtf(stationId);
		buf.writeUtf(hash);
		buf.writeLong(epoch);
		buf.writeFloat(volume);
		buf.writeVarInt(format.id());
		buf.writeVarLong(skipMillis);
		// <b>带上方块坐标</b>：客户端收到回执时就要开始播调台噪，
		// 而那时【还没有任何音频块到达】（网络流建连要 1 秒）。
		// 没有坐标，噪声无法确定方位与音量归属，只能等首块数据才响——
		// 听感就是「等到 HTTP 载入完成才出声」。
		buf.writeBlockPos(pos == null ? net.minecraft.core.BlockPos.ZERO : pos);
		ServerPlayNetworking.send(player, RadioNetworking.S2C_SELECT_ACK, buf);
		SmileSRadio.LOGGER.info("玩家 {} 选择频道 {}（hash={}）", player.getName().getString(), stationId, hash);
	}

	private static radiosmile.radio.RadioStation findByid(String stationId) {
		for (radiosmile.radio.RadioStation s : RadioStationRegistry.stations()) {
			if (s.id().equals(stationId)) {
				return s;
			}
		}
		return null;
	}

	/**
	 * 计算应跳过的播放时长（毫秒）。
	 *
	 * <p>本地音频一律推 MP3，订阅时已按字节偏移精确定位，正常情况下这个值<b>不会被用到</b>
	 * （{@code FileAudioSource} 的 skipMillis 为 0）。这里仍按计时基准算出它，
	 * 是为了守住「协议字段永远有确定值」这条线：客户端拿到的一定是服务端的真实结论，
	 * 而不是一个「待会再说」的空位。
	 *
	 * <p>曾经这个字段承载的是「OGG 从头推流、客户端解码后丢弃前 N 毫秒」的降级语义。
	 * 那条链路已彻底移除——它既做不到多人同步，丢了块也永远追不回来。
	 */
	private static long computeSkipMillis(radiosmile.radio.RadioStation station) {
		if (station == null || station.isStreaming()) {
			return 0L;
		}
		long epoch = RadioStationRegistry.startEpochMillis();
		if (epoch <= 0) {
			return 0L;
		}
		return Math.max(0L, System.currentTimeMillis() - epoch);
	}

	/**
	 * 图标准备线程：下载 + 解码 + 多档缩放 + ICO 组装。
	 *
	 * <p>只有 2 条线程：图标是低频请求，而且同一个频道的图会被缓存住，
	 * 真正并发的情况只有「一群人同时打开界面、频道各不相同」。
	 * 线程多反而会让同一时刻的上行全被图标吃掉，影响正在推的音频。
	 */
	private static final java.util.concurrent.ExecutorService ICON_EXECUTOR =
			java.util.concurrent.Executors.newFixedThreadPool(2, runnable -> {
				Thread thread = new Thread(runnable, "RadioSmile-Icon");
				thread.setDaemon(true);
				return thread;
			});

	private static RadioStation findStation(String stationId) {
		for (RadioStation station : RadioStationRegistry.stations()) {
			if (station.id().equals(stationId)) {
				return station;
			}
		}
		return null;
	}

	/**
	 * 回图标。
	 *
	 * <p>布局：{@code stationId}、{@code byteArray(bytes)}，之后追加
	 * {@code varInt(px)} 与 {@code utf(hash)}。
	 *
	 * <p><b>为什么追加而不是插在前面</b>：旧客户端只读前两个字段，尾随字节不影响解析；
	 * 新客户端靠「还有没有可读字节」判断对方给没给。这样 1.0.1 的客户端连新服务端、
	 * 或新客户端连旧服务端都能正常工作。
	 *
	 * <p>{@code px} 回显是必须的：客户端靠它推进「已显示档位」。以前没有这个字段，
	 * 只能靠发出请求时的占位 + 8 秒超时，超时后响应晚到就找不到档位，
	 * 于是同一档每隔 8 秒重发一次——高延迟玩家会看到图标反复闪、流量还高。
	 * {@code hash} 是原图内容版本，客户端据此判断「图换没换」。
	 */
	/**
	 * 回图标（低24：<b>大图分片</b>）。
	 *
	 * <p>分片规则（等分）：≤8KB 一包；8–32KB 分 4 片；更大分 8 片（末片可短）。
	 * 8KB 是「16px 小图」的量级，一包发完没有意义拆；256 档约 42KB 的图
	 * 一包塞进主线程序列化压力不小，多人同时要图标时会把推送线程卡出尖峰，
	 * 分片后每包只有几 KB，与音频块同量级、可以穿插发送。
	 *
	 * <p>布局：<b>≤8KB 走老布局</b>（{@code stationId, byteArray, varInt(px), utf(hash)}），
	 * 旧客户端照常解析；更大的图在老布局后面追加
	 * {@code varInt(partIndex), varInt(partTotal), varInt(totalSize)}，
	 * 当前包的字节数组只是<b>其中一片</b>。旧客户端拿到半张 PNG 会解码失败、
	 * 当成没有图标——可接受：新旧版本同一 jar 发布，混合版本本就是边缘场景，
	 * 而且新客户端连老服务端（单包小图）完全正常。
	 */
	private static void sendIcon(ServerPlayer player, String stationId, int px, String hash, byte[] bytes) {
		if (player.hasDisconnected() || !ServerPlayNetworking.canSend(player, RadioNetworking.S2C_ICON)) {
			return;
		}
		int total = bytes.length;
		int pieces = total <= SINGLE_PACKET_MAX ? 1 : (total <= FOUR_PART_MAX ? 4 : 8);
		if (pieces == 1) {
			FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
			buf.writeUtf(stationId);
			buf.writeByteArray(bytes);
			buf.writeVarInt(Math.max(0, px));
			buf.writeUtf(hash == null ? "" : hash);
			ServerPlayNetworking.send(player, RadioNetworking.S2C_ICON, buf);
			return;
		}
		int chunk = (total + pieces - 1) / pieces;
		for (int index = 0; index < pieces; index++) {
			int from = index * chunk;
			int to = Math.min(total, from + chunk);
			byte[] part = java.util.Arrays.copyOfRange(bytes, from, to);
			FriendlyByteBuf buf = new FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
			buf.writeUtf(stationId);
			buf.writeByteArray(part);
			buf.writeVarInt(Math.max(0, px));
			buf.writeUtf(hash == null ? "" : hash);
			buf.writeVarInt(index);
			buf.writeVarInt(pieces);
			buf.writeVarInt(total);
			ServerPlayNetworking.send(player, RadioNetworking.S2C_ICON, buf);
		}
	}

	/** ≤ 8KB 的图标一包发完（老布局兼容线）。 */
	private static final int SINGLE_PACKET_MAX = 8 * 1024;
	/** 8–32KB 分 4 片，超过分 8 片。 */
	private static final int FOUR_PART_MAX = 32 * 1024;
}