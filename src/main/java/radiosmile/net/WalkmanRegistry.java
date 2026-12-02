package radiosmile.net;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import radiosmile.SmileSRadio;
import radiosmile.block.entity.RadioBlockEntity;
import radiosmile.radio.RadioStation;
import radiosmile.radio.RadioStationRegistry;

/**
 * 随身听登记表（服务端）。
 *
 * <p>随身听是<b>玩家身上</b>的选台器：它自己不出声（为后续功能预留），
 * 但可以与一台收音机<b>配对</b>——配对后收音机镜像随身听的选台与音量，
 * 就像手机连上蓝牙音箱。
 *
 * <h2>两条登记</h2>
 * <ul>
 *   <li>{@link #SELECTIONS}：每个玩家随身听当前选的频道（配对与否都保存，
 *       先选台后配对的顺序也能成立）；</li>
 *   <li>{@link #PAIRINGS}：配对关系（玩家 -> 收音机方块）。</li>
 * </ul>
 *
 * <h2>距离规则（仿蓝牙）</h2>
 * 连接距离 {@value #PAIR_RANGE_S} 格：配对动作要求在范围内；建立配对后由
 * {@link #sweep()} 巡检，超出范围自动断开，<b>收音机随之空选</b>（镜像源没了，
 * 继续播旧频道反而与「已断开」的体感矛盾）。断开后重新走进范围需要再按一次配对。
 *
 * <h2>线程纪律</h2>
 * {@code setSelection / setVolume / pair} 由网络处理器经 {@code server.execute}
 * 调到主线程；{@link #sweep()} 在推送线程跑，需要碰世界的动作全部
 * {@code server.execute} 回主线程——与 {@code AudioStreamManager#sweepStreamingSubs}
 * 同一套纪律。
 */
public final class WalkmanRegistry {
	/** 连接距离（格）：仿蓝牙日常最大连接距离。 */
	public static final double PAIR_RANGE = 15.0;
	/** 仅用于文本展示的整数格数。 */
	public static final String PAIR_RANGE_S = "15";

	/** 每个玩家随身听当前选择的频道（空白 = 未选择/已清空）。 */
	private static final Map<UUID, String> SELECTIONS = new ConcurrentHashMap<>();

	/** 一条配对：玩家 + 收音机方块。玩家引用同时用于距离巡检与下线判定。 */
	private record Pairing(ServerPlayer player, BlockPos pos) {
	}

	/** 配对关系：玩家 -> 收音机方块。 */
	private static final Map<UUID, Pairing> PAIRINGS = new ConcurrentHashMap<>();

	private WalkmanRegistry() {
	}

	/** 更新随身听选择的频道，并即时同步给已配对的收音机。主线程调用。 */
	public static void setSelection(ServerPlayer player, String stationId) {
		String selection = stationId == null ? "" : stationId;
		String previous = SELECTIONS.put(player.getUUID(), selection);
		if (selection.equals(previous)) {
			return;
		}
		applyToPaired(player);
	}

	/** 更新随身听音量：只作用于配对的收音机（随身听自己不出声）。主线程调用。 */
	public static void setVolume(ServerPlayer player, float volume) {
		Pairing pairing = PAIRINGS.get(player.getUUID());
		if (pairing == null) {
			return;
		}
		float clamped = Math.max(0.0F, Math.min(1.0F, volume));
		applyVolume(player, pairing.pos(), clamped);
	}

	/**
	 * 与某台收音机配对，并立即把随身听的频道同步过去。主线程调用。
	 *
	 * <p>校验顺序刻意是「先方块、后距离」：两种失败给不同的提示，
	 * 玩家一眼分清是走远了还是点错了方块。
	 *
	 * @return 是否配对成功
	 */
	public static boolean pair(ServerPlayer player, BlockPos pos) {
		if (pos == null) {
			return false;
		}
		if (!(player.level().getBlockEntity(pos) instanceof RadioBlockEntity)) {
			message(player, "msg.radio-smile.walkman.no_radio");
			return false;
		}
		double distSq = player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
		if (distSq > PAIR_RANGE * PAIR_RANGE) {
			message(player, "msg.radio-smile.walkman.far");
			return false;
		}
		PAIRINGS.put(player.getUUID(), new Pairing(player, pos.immutable()));
		SmileSRadio.LOGGER.info("玩家 {} 的随身听已配对收音机 @{}",
				player.getName().getString(), pos);
		message(player, "msg.radio-smile.walkman.paired");
		applyToPaired(player);
		return true;
	}

	/**
	 * 玩家下线：清掉两条登记，配对的收音机随之<b>空选</b>。
	 *
	 * <p>下线 = 彻底离开连接范围（比超距更远），蓝牙音箱此时也会停止播放。
	 * 必须在清表<b>之前</b>读出配对方块——清完就找不到了。
	 * 主线程调用（DISCONNECT 事件在服务端线程触发）。
	 */
	public static void onPlayerQuit(ServerPlayer player) {
		Pairing pairing = PAIRINGS.remove(player.getUUID());
		SELECTIONS.remove(player.getUUID());
		if (pairing == null) {
			return;
		}
		clearRadio(player, pairing.pos());
	}

	/** 玩家上线兜底清登记（正常情况下 DISCONNECT 已清过，幂等）。 */
	public static void clear(UUID playerId) {
		SELECTIONS.remove(playerId);
		PAIRINGS.remove(playerId);
	}

	/**
	 * 巡检配对距离（推送线程周期调用，约 2 秒一次）。
	 *
	 * <p>超距 / 玩家下线：断开配对，并让收音机<b>空选</b>（世界操作回主线程）。
	 * 方块被拆掉只断配对，不去动其它方块。
	 */
	public static void sweep() {
		if (PAIRINGS.isEmpty()) {
			return;
		}
		List<Pairing> outOfRange = new ArrayList<>();
		Iterator<Map.Entry<UUID, Pairing>> it = PAIRINGS.entrySet().iterator();
		while (it.hasNext()) {
			Map.Entry<UUID, Pairing> entry = it.next();
			Pairing pairing = entry.getValue();
			ServerPlayer player = pairing.player();
			// 下线（与 STREAMING_SUBS 的巡检同判据，推送线程可直接读）
			if (player.hasDisconnected()) {
				it.remove();
				outOfRange.add(pairing);
				continue;
			}
			if (!player.level().isLoaded(pairing.pos())) {
				continue;
			}
			double distSq = player.distanceToSqr(pairing.pos().getX() + 0.5,
					pairing.pos().getY() + 0.5, pairing.pos().getZ() + 0.5);
			if (distSq > PAIR_RANGE * PAIR_RANGE) {
				it.remove();
				outOfRange.add(pairing);
				continue;
			}
			// 方块不再是收音机（被拆/被替换）：只断配对
			if (!(player.level().getBlockEntity(pairing.pos()) instanceof RadioBlockEntity)) {
				it.remove();
			}
		}
		for (Pairing pairing : outOfRange) {
			ServerPlayer player = pairing.player();
			if (player.hasDisconnected()) {
				continue;
			}
			UUID playerId = player.getUUID();
			BlockPos pos = pairing.pos();
			SmileSRadio.LOGGER.info("玩家 {} 超出 {} 格范围，随身听配对断开 @{}",
					player.getName().getString(), PAIR_RANGE_S, pos);
			var server = player.getServer();
			if (server == null) {
				continue;
			}
			server.execute(() -> {
				// 巡检间隙玩家可能已经走回来重新配对（PAIRINGS 里有新登记）：
				// 那是「活着」的配对，绝不能把它对应的方块清掉。
				Pairing current = PAIRINGS.get(playerId);
				if (current != null && current.pos().equals(pos)) {
					return;
				}
				message(player, "msg.radio-smile.walkman.dropped");
				clearRadio(player, pos);
			});
		}
	}

	/**
	 * 把随身听当前的选台同步给配对的收音机。主线程调用。
	 *
	 * <p>频道无效（不在服务端电台清单里）时按空选处理：无效频道如果写进 NBT，
	 * 收音机会亮「未知频道」故障音——随身听选了一个不存在的台，等效于没选。
	 */
	private static void applyToPaired(ServerPlayer player) {
		Pairing pairing = PAIRINGS.get(player.getUUID());
		if (pairing == null) {
			return;
		}
		BlockPos pos = pairing.pos();
		double distSq = player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
		if (distSq > PAIR_RANGE * PAIR_RANGE) {
			return;
		}
		if (!(player.level().getBlockEntity(pos) instanceof RadioBlockEntity be)) {
			return;
		}
		String selection = SELECTIONS.getOrDefault(player.getUUID(), "");
		if (!selection.isBlank() && findStation(selection) == null) {
			selection = "";
		}
		if (selection.equals(be.getStation())) {
			return;
		}
		be.setStation(selection);
		// 收音机的订阅必须跟着频道走：留着旧频道的订阅会持续推旧音频，
		// 而且推送线程「以订阅频道为准写回 NBT」的纠偏会把刚写的新频道又改回去。
		AudioStreamManager.rebuildBlock(pos, selection);
		SmileSRadio.LOGGER.info("随身听同步 {} -> 收音机 @{}（配对玩家 {}）",
				selection.isBlank() ? "（空选）" : selection, pos, player.getName().getString());
	}

	/** 把音量写进配对收音机的 NBT（客户端经方块同步与扫描自动应用）。主线程调用。 */
	private static void applyVolume(ServerPlayer player, BlockPos pos, float volume) {
		double distSq = player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5);
		if (distSq > PAIR_RANGE * PAIR_RANGE) {
			return;
		}
		if (player.level().getBlockEntity(pos) instanceof RadioBlockEntity be) {
			be.setVolume(volume);
		}
	}

	/** 让一台收音机空选：先拆订阅（防止推送线程把旧频道写回 NBT），再清 NBT。主线程调用。 */
	private static void clearRadio(ServerPlayer player, BlockPos pos) {
		if (!player.level().isLoaded(pos)) {
			return;
		}
		if (!(player.level().getBlockEntity(pos) instanceof RadioBlockEntity be)) {
			return;
		}
		AudioStreamManager.rebuildBlock(pos, "");
		if (!be.getStation().isBlank()) {
			be.setStation("");
		}
	}

	private static RadioStation findStation(String stationId) {
		for (RadioStation station : RadioStationRegistry.stations()) {
			if (station.id().equals(stationId)) {
				return station;
			}
		}
		return null;
	}

	private static void message(ServerPlayer player, String key) {
		player.displayClientMessage(Component.translatable(key), true);
	}
}
