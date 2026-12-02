package radiosmile.client.gui;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;

import radiosmile.client.audio.PcmSink;

/**
 * 电台调试栏：屏幕底部的一条横向工具条。
 *
 * <p>给调参用的小工具，不进正式界面入口：按 {@code key.radiosmile.debug_bar}
 * （默认 K）开关。目前只有一条按钮：点一下播一声合成换碟音——
 * 调 {@link radiosmile.client.audio.DiscChangeNoise} 的波形参数时，
 * 不用真的等一首歌下载中断。
 *
 * <h2>为什么是 Screen 而不是 HUD overlay</h2>
 * 原版 HUD 不接收鼠标点击，收点击就得挂底层鼠标钩子、还要处理与其它界面的
 * 命中冲突；而 Screen 天然有鼠标命中、按钮悬停与按键路由。代价只是
 * 「背景被挡住」——这里不画全屏变暗（不调 {@code renderBackground}），
 * 只画底部一条，世界仍然看得见；点条外区域直接关闭，用起来接近 HUD。
 *
 * <h2>为什么点按钮要先 start() 混音器</h2>
 * 混音线程只在真的有电台在播时才会被拉起。调试栏恰恰要在「什么都没播」时
 * 试听，而 {@code playDiscChange} 只是把噪声挂进下一轮混音——混音器没跑
 * 就没有下一轮。{@code start()} 是幂等的：在跑就什么都不做，没跑才起线程。
 *
 * <p>无锚点（{@code pos = null}）时换碟声从听者正前方、按电台总音量播出，
 * 正好对应「调试试听」的场景，不受任何方块距离衰减影响。
 */
public class DebugBarScreen extends Screen {
	/** 底部条的高度（像素）：标题一行 + 按钮一行 + 上下留白。 */
	private static final int BAR_HEIGHT = 44;
	/** 按钮统一宽度。 */
	private static final int BUTTON_WIDTH = 80;

	public DebugBarScreen() {
		super(Component.translatable("gui.radio-smile.debug.title"));
	}

	@Override
	protected void init() {
		int buttonY = this.height - BAR_HEIGHT + 18;
		this.addRenderableWidget(Button.builder(
						Component.translatable("gui.radio-smile.debug.disc_change"),
						button -> playDiscChange())
				.bounds(this.width / 2 - BUTTON_WIDTH / 2, buttonY, BUTTON_WIDTH, 20)
				.build());
	}

	/** 播一声合成换碟音（听者正前方、按电台总音量）。 */
	private void playDiscChange() {
		PcmSink.INSTANCE.start();
		PcmSink.INSTANCE.playDiscChange(null);
	}

	@Override
	public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
		// 只画底部一条半透明底板，不做全屏变暗（见类注释：尽量接近 HUD 的观感）
		graphics.fill(0, this.height - BAR_HEIGHT, this.width, this.height, 0xB0181818);
		graphics.drawCenteredString(this.font, this.title,
				this.width / 2, this.height - BAR_HEIGHT + 4, 0xFFA0A0A0);
		super.render(graphics, mouseX, mouseY, partialTick);
	}

	@Override
	public boolean mouseClicked(double mouseX, double mouseY, int button) {
		// 点条外区域 = 关闭。HUD 式工具条不该逼玩家按 ESC。
		if (mouseY < this.height - BAR_HEIGHT) {
			this.onClose();
			return true;
		}
		return super.mouseClicked(mouseX, mouseY, button);
	}

	@Override
	public boolean isPauseScreen() {
		// 调试工具条不该暂停单机游戏：调音效参数时希望世界保持运转。
		return false;
	}
}
