package radiosmile.mixin;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import radiosmile.net.WalkmanRegistry;

/**
 * 把随身听状态挂到玩家存档上。
 *
 * <p>随身听是<b>玩家自己的物品</b>，它「配到哪台收音机、选了什么台、音量多少」
 * 都该跟着玩家存档走，而不是活在服务端内存里——否则重启即丢、重连即丢。
 * 玩家的自定义数据没有官方的持久化入口，所以在这里注入两个存档钩子：
 * {@code addAdditionalSaveData}（写）与 {@code readAdditionalSaveData}（读）。
 *
 * <p>数据本身由 {@link WalkmanRegistry} 维护（它以内存副本为热路径，
 * 这里只负责在存档边界同步一次）。
 */
@Mixin(ServerPlayer.class)
public abstract class ServerPlayerWalkmanMixin {
	@Inject(method = "addAdditionalSaveData", at = @At("TAIL"))
	private void radiosmile$writeWalkman(CompoundTag tag, CallbackInfo ci) {
		WalkmanRegistry.writePlayerTag((ServerPlayer) (Object) this, tag);
	}

	@Inject(method = "readAdditionalSaveData", at = @At("TAIL"))
	private void radiosmile$readWalkman(CompoundTag tag, CallbackInfo ci) {
		WalkmanRegistry.readPlayerTag((ServerPlayer) (Object) this, tag);
	}
}
