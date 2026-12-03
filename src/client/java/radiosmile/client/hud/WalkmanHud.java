package radiosmile.client.hud;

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
 *   <li><b>连接状态差分</b>：每 tick 对比一次，只在关键跳变处说一句话（见 {@link #tick}）。
 *       断连不在这里报——刻意解绑和真掉线客户端分不出来，交给服务端判。</li>
 * </ul>
 *
 * <h2>信号边界只报去程</h2>
 * 弱信号判定（10 格）两侧来回走会反复触发差分，若每次穿越都说话，
 * 在边界附近晃两下就是一串消息。因此：<b>「信号较弱」只在从高信号走向低信号时报</b>
 * （红色，内置 5 秒冷却）；<b>低→高恢复不说话</b>——恢复是常态不是事件。
 *
 * <h2>自动重连与新配对分开说</h2>
 * 超出信号距离（配对还在、只是连不上）后回到距离内，是<b>自动重连</b>，
 * 文案是「已自动连接配对的收音机」；真正的首次配对连接才是「已连接到 X」。
 * 区分依据：超距时配对关系还在（{@code pos} 非 null，{@code linkPos} 记着它），
 * 而解绑会把 {@code pos} 清空——所以 NONE 状态下 {@code linkPos} 还等于当前机器，
 * 就说明是「走丢了又走回来」，不是新配对。
 *
 * <p>状态通知每次连接都弹一条，不按文字去重——快速重复配对时用户能看到
 * 每一次连接；消息全部叠成一列，不折叠。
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

	/** 「信号较弱」的冷却：边界抖动时即便满足去程条件也不连发。 */
	private static final long WEAK_NOTIFY_COOLDOWN_MS = 5000L;
	private static long weakNotifiedAt;

	/** 连接状态：没配对着 / 连得上 / 连得上但只剩最后 5 格。 */
	private static final int LINK_NONE = 0;
	private static final int LINK_FULL = 1;
	private static final int LINK_WEAK = 2;
	private static int linkState;
	/** 上一 tick 连着的那台机器：换台机器也算状态变化。 */
	private static BlockPos linkPos;

	private WalkmanHud() {
	}

	/** 收到服务端的一条提示。{@code icon} 不再画（用户要求去掉所有图标）。 */
	public static void show(HudIcon icon, Component text, int durationMs) {
		HudBridge.show(text, durationMs);
	}

	/** 网络电台收不到上游：红色「与电台的信号丢失」。本地文件不该报这个。 */
	public static void showSignalLost() {
		long now = System.currentTimeMillis();
		if (now - signalLostAt < SIGNAL_LOST_COOLDOWN_MS) {
			return;
		}
		signalLostAt = now;
		show(HudIcon.NONE,
				Component.translatable("hud.radio-smile.signal_lost").withStyle(ChatFormatting.RED),
				(int) DWELL_MS);
	}

	/** 退出世界时清空：下一次进服不该还挂着上一局的提示。 */
	public static void clear() {
		signalLostAt = 0L;
		weakNotifiedAt = 0L;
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
		int prev = linkState;
		BlockPos prevPos = linkPos;
		linkState = next;
		linkPos = pos;
		if (next == LINK_NONE) {
			// 刻意解绑（Magiclink / 主动断开）与真掉线在这里长得一样，
			// 断连提示只由服务端按实际情况发。
			// 注意 pos 不清空（超距时配对还在），linkPos 记着它供自动重连判定。
			return;
		}
		if (prev == LINK_WEAK && next == LINK_FULL) {
			// 低→高恢复不说话：恢复是常态不是事件，否则边界抖动会连发。
			return;
		}
		if (prev == LINK_FULL && next == LINK_WEAK) {
			// <b>仅高信号走向低信号才报</b>：红色「与收音机的信号连接较弱」，
			// 内置 5 秒冷却——边界两侧反复横跳时不会连成串。
			long now = System.currentTimeMillis();
			if (now - weakNotifiedAt < WEAK_NOTIFY_COOLDOWN_MS) {
				return;
			}
			weakNotifiedAt = now;
			show(HudIcon.NONE,
					Component.translatable("hud.radio-smile.weak").withStyle(ChatFormatting.RED),
					(int) DWELL_MS);
			return;
		}
		if (prev == LINK_NONE && pos != null && pos.equals(prevPos)) {
			// <b>自动重连</b>：NONE 期间配对关系还在（超距，不是解绑），
			// 回到距离内不算新连接。
			show(HudIcon.NONE,
					Component.translatable("hud.radio-smile.reconnected"), (int) DWELL_MS);
			return;
		}
		// 首次配对连接 / 换了台机器：报机器名。
		show(HudIcon.NONE,
				Component.translatable("hud.radio-smile.connected", blockName(client, pos)),
				(int) DWELL_MS);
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
