package radiosmile.client.hud;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.ChatFormatting;

import org.joml.Matrix4f;
import com.mojang.blaze3d.platform.Window;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexSorting;
import com.mojang.blaze3d.vertex.PoseStack;

import radiosmile.client.radio.ClientRadioNetwork;
import radiosmile.net.HudIcon;

/**
 * 随身听 HUD：屏幕左下角的一行状态提示，<b>盖在所有界面之上</b>。
 *
 * <h2>两种行</h2>
 * <ul>
 *   <li><b>状态行</b>——「已连接到 收音机」「已连接到 收音机 信号弱！」。
 *       只要随身听与那台机器<b>连得上</b>就一直在，客户端每帧自己算，
 *       不需要服务端推送（走远走回来会立刻跟着变）。</li>
 *   <li><b>事件行</b>——服务端推来的临时提示（断开、Magiclink、配对失败……）。
 *       在 {@code durationMs} 内盖住状态行；到点自动消失，状态行重新露出来。</li>
 * </ul>
 *
 * <h2>为什么不用 actionbar</h2>
 * actionbar 画在屏幕中下方、且会被打开的界面挡住；这里要的是「在任何界面下都看得见」，
 * 所以由 {@code GameRendererMixin} 在 {@code GameRenderer#render} 的末尾直接画，
 * 并自己把投影矩阵与模型视图矩阵摆成 GUI 坐标系后还原。
 */
public final class WalkmanHud {
	/** 距屏幕左下角的边距（GUI 像素）。 */
	private static final int MARGIN = 4;
	/** 一行的高度（默认字体 8px + 1px 余量）。 */
	private static final int LINE_HEIGHT = 9;
	/** 信号图标宽度（五根 1px 竖条 + 1px 间隔）。 */
	private static final int BARS_WIDTH = 9;
	/** 图标与文字之间的间距。 */
	private static final int ICON_GAP = 4;
	/** 黑底（不透明度 82%）：既能压住亮色背景，又不至于像一块黑板。 */
	private static final int BG_COLOR = 0xD0000000;
	private static final int TEXT_COLOR = 0xFFFFFFFF;
	private static final int BAR_ON = 0xFFFFFFFF;
	private static final int BAR_OFF = 0xFF404040;

	/**
	 * 配对连接距离（格），必须与服务端 {@code WalkmanRegistry#PAIR_RANGE} 一致。
	 */
	private static final double LINK_RANGE = 15.0;
	/** 最外面这 5 格判「信号弱」（即 10~15 格），对应两格信号。 */
	private static final double WEAK_RANGE = 10.0;

	/** 当前展示的事件行；{@code null} = 没有。 */
	private static HudIcon toastIcon = HudIcon.NONE;
	private static Component toastText;
	private static long toastUntil;

	private WalkmanHud() {
	}

	/** 收到服务端的一条提示。{@code durationMs <= 0} 表示不自动消失。 */
	public static void show(HudIcon icon, Component text, int durationMs) {
		if (text == null) {
			return;
		}
		toastIcon = icon == null ? HudIcon.NONE : icon;
		toastText = text;
		toastUntil = durationMs <= 0 ? Long.MAX_VALUE : System.currentTimeMillis() + durationMs;
	}

	/** 退出世界时清空：下一次进服不该还挂着上一局的提示。 */
	public static void clear() {
		toastIcon = HudIcon.NONE;
		toastText = null;
		toastUntil = 0L;
	}

	private record Line(HudIcon icon, Component text) {
	}

	/**
	 * 画这一帧的 HUD。由 {@code GameRendererMixin} 在整帧渲染结束后调用。
	 *
	 * <p>此处矩阵状态可能已经被别的渲染改过（GUI 投影 / 3D 视图），
	 * 所以先把投影摆成 GUI 正交、模型视图置单位阵，画完再<b>原样还原</b>。
	 */
	public static void render() {
		Minecraft client = Minecraft.getInstance();
		if (client.player == null || client.level == null || client.options.hideGui) {
			return;
		}
		Line line = currentLine(client);
		if (line == null) {
			return;
		}

		Font font = client.font;
		int iconWidth = line.icon() == HudIcon.NONE ? 0 : BARS_WIDTH + ICON_GAP;
		int width = iconWidth + font.width(line.text());
		int screenHeight = client.getWindow().getGuiScaledHeight();
		int x = MARGIN;
		int y = screenHeight - MARGIN - LINE_HEIGHT;

		Window window = client.getWindow();
		Matrix4f savedProjection = RenderSystem.getProjectionMatrix();
		PoseStack modelView = RenderSystem.getModelViewStack();
		modelView.pushPose();
		try {
			Matrix4f ortho = new Matrix4f().setOrtho(0.0F,
					(float) window.getGuiScaledWidth(), (float) window.getGuiScaledHeight(), 0.0F,
					1000.0F, 21000.0F);
			RenderSystem.setProjectionMatrix(ortho, VertexSorting.ORTHOGRAPHIC_Z);
			modelView.setIdentity();
			RenderSystem.applyModelViewMatrix();
			RenderSystem.enableBlend();
			RenderSystem.defaultBlendFunc();
			RenderSystem.disableDepthTest();

			GuiGraphics graphics = new GuiGraphics(client, client.renderBuffers().bufferSource());
			graphics.fill(x - 2, y - 2, x + width + 2, y + LINE_HEIGHT, BG_COLOR);
			if (line.icon() != HudIcon.NONE) {
				drawBars(graphics, x, y, line.icon());
			}
			graphics.drawString(font, line.text(), x + iconWidth, y, TEXT_COLOR, false);
			graphics.flush();
		} finally {
			RenderSystem.enableDepthTest();
			modelView.popPose();
			RenderSystem.applyModelViewMatrix();
			RenderSystem.setProjectionMatrix(savedProjection, VertexSorting.ORTHOGRAPHIC_Z);
		}
	}

	/** 事件行优先；没有就取状态行；都没有返回 {@code null}。 */
	private static Line currentLine(Minecraft client) {
		if (toastText != null) {
			if (System.currentTimeMillis() < toastUntil) {
				return new Line(toastIcon, toastText);
			}
			clear();
		}
		return statusLine(client);
	}

	/**
	 * 配对状态行：连得上就显示，走远 / 跨维度 / 没配对就消失。
	 *
	 * <p>弱信号判据（10~15 格）与服务端 15 格断开用的是同一把尺子，
	 * 分开记两个常数只是为了「最外面 5 格」这个提示，不影响断连判定。
	 */
	private static Line statusLine(Minecraft client) {
		BlockPos pos = ClientRadioNetwork.walkmanPairedPosHere();
		if (pos == null || !ClientRadioNetwork.isWalkmanLinkedToHere()) {
			return null;
		}
		double distance = Math.sqrt(client.player.distanceToSqr(
				pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5));
		Component text = Component.translatable("hud.radio-smile.connected", blockName(client, pos));
		if (distance > WEAK_RANGE && distance <= LINK_RANGE) {
			text = text.copy()
					.append(Component.literal(" "))
					.append(Component.translatable("hud.radio-smile.weak")
							.withStyle(ChatFormatting.RED));
			return new Line(HudIcon.WEAK, text);
		}
		return new Line(HudIcon.FULL, text);
	}

	/** 方块名；区块没加载时退回通用名（不是「未知」，玩家知道自己在连什么）。 */
	private static Component blockName(Minecraft client, BlockPos pos) {
		if (client.level != null && client.level.isLoaded(pos)
				&& client.level.getBlockEntity(pos)
						instanceof radiosmile.block.entity.RadioBlockEntity be) {
			return be.getBlockState().getBlock().getName();
		}
		return Component.translatable("block.radio-smile.radio");
	}

	/** 五根竖条：满格 5 根亮，弱信号 2 根亮，断联一根不亮（靠红字说明）。 */
	private static void drawBars(GuiGraphics graphics, int x, int y, HudIcon icon) {
		int lit = switch (icon) {
			case FULL -> 5;
			case WEAK -> 2;
			default -> 0;
		};
		int[] heights = {2, 3, 5, 6, 8};
		int bottom = y + 8;
		for (int i = 0; i < heights.length; i++) {
			int barX = x + i * 2;
			graphics.fill(barX, bottom - heights[i], barX + 1, bottom,
					i < lit ? BAR_ON : BAR_OFF);
		}
	}
}
