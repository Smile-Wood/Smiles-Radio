package radiosmile.client.hud;

import java.util.HashMap;
import java.util.Map;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;

import radiosmile.client.radio.ClientRadioNetwork;
import radiosmile.net.HudIcon;

/**
 * 随身听通知的产生层：决定<b>什么时候该说一句话</b>，然后把原版文本组件交给
 * {@link HudBridge}。渲染、动画、堆叠全部由 Smile's Lib Box 的通用通知栈负责；
 * 没装库时 {@code HudBridge} 自动退回 actionbar。
 *
 * <h2>两条来源</h2>
 * <ul>
 *   <li><b>服务端推来的提示</b>（Magiclink / 配对失败 / 找不到信号源……）：原样转给库。</li>
 *   <li><b>连接状态差分</b>：每 tick 对比一次，连上 / 走进弱信号区时才各说一句。
 *       断连不在这里报——刻意解绑和真掉线客户端分不出来，交给服务端判。</li>
 * </ul>
 *
 * <p><b>同文字的状态通知不重复弹</b>（一次配对只该有一句「已连接到 X」）；
 * 普通消息全部叠成一列，不折叠——用户可以一眼看出「刚才来了好几条」。
 */
public final class WalkmanHud {
	/** 一条通知的默认停留时长（毫秒），与其它消息统一。 */
	private static final long DWELL_MS = 4000L;

	/**
	 * 最外面这 5 格判「信号弱」（即 10~15 格）。连不上的 15 格上限不在这里重复，
	 * 取 {@link ClientRadioNetwork#isWalkmanLinkedToHere()} 的判定（与服务端同源）。
	 */
	private static final double WEAK_RANGE = 10.0;

	/** 「找不到信号源！」的冷却：故障扫描每 0.5 秒会重报一次，不能连成常驻横幅。 */
	private static final long SIGNAL_LOST_COOLDOWN_MS = 8000L;
	private static long signalLostAt;

	/** 连接状态：没配对着 / 连得上 / 连得上但只剩最后 5 格。 */
	private static final int LINK_NONE = 0;
	private static final int LINK_FULL = 1;
	private static final int LINK_WEAK = 2;
	private static int linkState;
	/** 上一 tick 连着的那台机器：换台机器也算状态变化。 */
	private static BlockPos linkPos;

	/** 状态通知的文字 → 最近一次推送后的到期时刻；只用它做状态去重。 */
	private static final Map<String, Long> STATUS_UNTIL = new HashMap<>();

	private WalkmanHud() {
	}

	/** 收到服务端的一条提示。{@code icon} 不再画（用户要求去掉所有图标）。 */
	public static void show(HudIcon icon, Component text, int durationMs) {
		HudBridge.show(text, durationMs);
	}

	/** 网络电台收不到上游：红色「找不到信号源！」。本地文件不该报这个。 */
	public static void showSignalLost() {
		long now = System.currentTimeMillis();
		if (now - signalLostAt < SIGNAL_LOST_COOLDOWN_MS) {
			return;
		}
		signalLostAt = now;
		show(HudIcon.NONE,
				Component.translatable("hud.radio-smile.no_signal").withStyle(ChatFormatting.RED),
				(int) DWELL_MS);
	}

	/** 退出世界时清空：下一次进服不该还挂着上一局的提示。 */
	public static void clear() {
		STATUS_UNTIL.clear();
		signalLostAt = 0L;
		// 连接状态归零：下次进服若仍配对，会重新报一次「已连接到 X」。
		linkState = LINK_NONE;
		linkPos = null;
		HudBridge.clear();
	}

	/** 每 tick 调一次：只在连接状态发生变化的那一刻推通知。 */
	public static void tick(Minecraft client) {
		if (client.player == null || client.level == null) {
			return;
		}
		BlockPos pos = ClientRadioNetwork.walkmanPairedPosHere();
		int next = LINK_NONE;
		if (pos != null && ClientRadioNetwork.isWalkmanLinkedToHere()) {
			double distance = Math.sqrt(client.player.distanceToSqr(
					pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5));
			next = distance > WEAK_RANGE ? LINK_WEAK : LINK_FULL;
		}
		boolean samePos = linkPos == null ? pos == null : linkPos.equals(pos);
		if (next == linkState && samePos) {
			return;
		}
		linkState = next;
		linkPos = pos;
		if (next == LINK_NONE) {
			// 刻意解绑（Magiclink / 主动断开）与真掉线在这里长得一样，
			// 断连提示只由服务端按实际情况发。
			return;
		}
		Component text = Component.translatable("hud.radio-smile.connected", blockName(client, pos));
		if (next == LINK_WEAK) {
			text = text.copy()
					.append(Component.literal(" "))
					.append(Component.translatable("hud.radio-smile.weak")
							.withStyle(ChatFormatting.RED));
		}
		showStatus(text);
	}

	/** 状态通知：同文字且在 4 秒内已经说过就跳过，避免一次点击弹两行。 */
	private static void showStatus(Component text) {
		long now = System.currentTimeMillis();
		String key = text.getString();
		Long until = STATUS_UNTIL.get(key);
		if (until != null && until > now) {
			return;
		}
		STATUS_UNTIL.put(key, now + DWELL_MS);
		HudBridge.show(text, (int) DWELL_MS);
	}

	/** 方块名；区块没加载时退回通用名。 */
	private static Component blockName(Minecraft client, BlockPos pos) {
		if (client.level != null && client.level.isLoaded(pos)
				&& client.level.getBlockEntity(pos)
						instanceof radiosmile.block.entity.RadioBlockEntity be) {
			return be.getBlockState().getBlock().getName();
		}
		return Component.translatable("block.radio-smile.radio");
	}
}
