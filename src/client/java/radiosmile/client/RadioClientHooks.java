package radiosmile.client;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import com.mojang.blaze3d.platform.InputConstants;

import org.lwjgl.glfw.GLFW;

import radiosmile.RadioClientBridge;
import radiosmile.client.gui.RadioScreen;
import radiosmile.client.gui.WalkmanScreen;

/** 客户端侧把实现注册进桥接点。 */
public final class RadioClientHooks {

	/** 打开随身听界面的按键（默认 Insert）。原版仅在无界面打开时计按键，无需额外冲突上下文。 */
	private static final KeyMapping WALKMAN_KEY = KeyBindingHelper.registerKeyBinding(
			new KeyMapping("key.radiosmile.walkman",
					InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_INSERT,
					"key.categories.radiosmile"));

	private RadioClientHooks() {
	}

	public static void install() {
		RadioClientBridge.openScreen = (currentStationId, blockPos) -> {
			Minecraft client = Minecraft.getInstance();
			client.setScreen(new RadioScreen(currentStationId, blockPos));
		};
		RadioClientBridge.onSelectAck = radiosmile.client.radio.ClientRadioPlayback::onAck;

		// <b>进世界就请求随身听的选台与音量</b>：这两个值只存在玩家 NBT 里，
		// 客户端本身拿不到；后续的头戴耳机等功能不打开界面也要用。
		ClientPlayConnectionEvents.JOIN.register((handler, sender, client) ->
				radiosmile.client.radio.ClientRadioNetwork.requestWalkmanState());
		// 换服务器 / 存档：缓存属于上一个玩家的 NBT，必须清掉
		ClientPlayConnectionEvents.DISCONNECT.register((handler, client) ->
				radiosmile.client.radio.ClientRadioNetwork.resetWalkmanState());

		// Insert：打开随身听界面（无方块，选台/音量走随身听登记）
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			while (WALKMAN_KEY.consumeClick()) {
				if (client.player != null && client.screen == null) {
					client.setScreen(new WalkmanScreen());
				}
			}
		});

		// 耳机：戴着且随身听未配对时，随身听的频道在耳边播放。
		// 每 tick 只更新一个降噪开关，真正的订阅对齐每 0.5 秒一次（幂等）。
		ClientTickEvents.END_CLIENT_TICK.register(radiosmile.client.radio.HeadphoneAudio::tick);
	}
}
