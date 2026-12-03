package radiosmile.client.mixin;

import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import radiosmile.client.radio.HeadphoneAudio;

/**
 * 降噪：戴着<b>头戴式降噪耳机</b>时，把其他游戏声音压到 30%。
 *
 * <h2>为什么挂在 {@code SoundEngine#calculateVolume}</h2>
 * 那是原版算出「这一声最终以多大音量播放」的唯一出口：主音量 × 分类音量 ×
 * 距离衰减都在里面，出来的就是最终增益。在这里乘一次 0.3，等于对
 * <b>所有</b>原版声音（脚步、怪物、音乐、唱片……）统一降噪，不需要逐个分类
 * 去改音量、也不会污染玩家的音量设置——设置里的值一个字都不动。
 *
 * <p><b>收音机自己的声音不受影响</b>：它走独立的混音器（{@code PcmSink}
 * 直接写声卡），根本不经过原版声音引擎。这正是「降噪耳机」该有的表现：
 * 外面的世界安静了，耳机里的节目照旧。
 *
 * <p>代价是新声音在<b>开始播放的那一刻</b>取音量，已经在响的长音（例如
 * 正在放的唱片）要等它下一次重算才会变小。这是原版声音引擎的刷新粒度，
 * 为此去遍历所有通道反而容易把声音弄哑，所以接受。
 */
@Mixin(SoundEngine.class)
public class SoundEngineMixin {
	/** 降噪后的残余比例：降低 70% 即乘 0.3。 */
	private static final float NOISE_CANCELLING_FACTOR = 0.3F;

	@Inject(
			method = "calculateVolume(Lnet/minecraft/client/resources/sounds/SoundInstance;)F",
			at = @At("RETURN"),
			cancellable = true)
	private void radiosmile$noiseCancelling(SoundInstance sound, CallbackInfoReturnable<Float> cir) {
		if (HeadphoneAudio.noiseCancelling()) {
			cir.setReturnValue(cir.getReturnValueF() * NOISE_CANCELLING_FACTOR);
		}
	}
}
