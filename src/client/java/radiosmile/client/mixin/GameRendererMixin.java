package radiosmile.client.mixin;

import net.minecraft.client.renderer.GameRenderer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import radiosmile.client.hud.WalkmanHud;

/**
 * 把随身听 HUD 画在<b>整帧的最后</b>。
 *
 * <h2>为什么是 {@code GameRenderer#render} 的 TAIL</h2>
 * 这条方法自己负责世界 → 手 → HUD（{@code Gui}）→ 当前界面（{@code Screen}）的
 * 全部绘制，所以返回时任何界面都已经画完；在这里补一层就等于「盖在所有 UI 之上」。
 * 换成 Fabric 的 {@code HudRenderCallback} 只能画在 {@code Gui} 里——
 * 打开背包/收音机界面时会被界面盖住，那正是需求要避免的情况。
 *
 * <p>矩阵由 {@link WalkmanHud#render()} 自己摆成 GUI 正交、画完还原：
 * 到 TAIL 时这里可能是 3D 视图矩阵，直接画会全部跑到屏幕外。
 */
@Mixin(GameRenderer.class)
public class GameRendererMixin {
	@Inject(method = "render(FJZ)V", at = @At("TAIL"))
	private void radiosmile$walkmanHud(float partialTick, long nanoTime, boolean renderLevel,
			CallbackInfo ci) {
		WalkmanHud.render();
	}
}
