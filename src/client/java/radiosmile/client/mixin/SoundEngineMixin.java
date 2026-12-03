package radiosmile.client.mixin;

import net.minecraft.client.sounds.SoundEngine;
import net.minecraft.sounds.SoundSource;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import radiosmile.client.radio.HeadphoneAudio;

/**
 * 降噪：戴着<b>头戴式降噪耳机</b>时，把其他游戏声音压到 30%。
 *
 * <h2>为什么挂在 {@code SoundEngine#calculateVolume(float, SoundSource)}</h2>
 * 一开始挂的是 {@code calculateVolume(SoundInstance)}，结果<b>完全没效果</b>——
 * 反编译 1.20.1 的 {@code SoundEngine#play} 才看清：播放一首新声音时走的是
 * <pre>
 *   float f = sound.getVolume();
 *   float g = this.calculateVolume(f, sound.getSource());   // ← 真正的出口
 *   ...channel.play(...)
 * </pre>
 * 而 {@code calculateVolume(SoundInstance)} 只在
 * {@code tickNonPaused}（可 tick 的长音）和它自己内部调用。
 * 也就是说：挂在 SoundInstance 那个重载上，只有唱片、蜜蜂这类 TickableSound
 * 才会变轻，脚步、怪物、破坏方块这些一次性音效<b>一个都不经过它</b>。
 *
 * <p>改挂 <b>{@code calculateVolume(float, SoundSource)}</b> 才覆盖全部：
 * 它是「原始音量 × 分类音量」的共同出口，一次性音效与长音都要过。
 * 乘在这里等于对所有原版声音统一降噪，且不污染玩家的音量设置
 * ——设置里的值一个字都不动。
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
			method = "calculateVolume(FLnet/minecraft/sounds/SoundSource;)F",
			at = @At("RETURN"),
			cancellable = true)
	private void radiosmile$noiseCancelling(float volume, SoundSource source,
			CallbackInfoReturnable<Float> cir) {
		if (HeadphoneAudio.noiseCancelling()) {
			cir.setReturnValue(cir.getReturnValueF() * NOISE_CANCELLING_FACTOR);
		}
	}
}
