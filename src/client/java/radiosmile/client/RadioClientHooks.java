package radiosmile.client;

import com.mojang.blaze3d.platform.InputConstants;

import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.keybinding.v1.KeyBindingHelper;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;

import org.lwjgl.glfw.GLFW;

import radiosmile.RadioClientBridge;
import radiosmile.client.gui.DebugBarScreen;
import radiosmile.client.gui.RadioScreen;

/** 客户端侧把实现注册进桥接点。 */
public final class RadioClientHooks {
	/** 电台调试栏的开关键（默认 K，可在按键设置里改）。 */
	private static KeyMapping debugBarKey;

	private RadioClientHooks() {
	}

	public static void install() {
		RadioClientBridge.openScreen = (currentStationId, blockPos) -> {
			Minecraft client = Minecraft.getInstance();
			client.setScreen(new RadioScreen(currentStationId, blockPos));
		};
		RadioClientBridge.onSelectAck = radiosmile.client.radio.ClientRadioPlayback::onAck;
		registerDebugBarKey();
	}

	/**
	 * 注册调试栏的开关按键。
	 *
	 * <p>K 再按一次也可以关（但只在游戏内有效——打开了 Screen 之后按键
	 * 都被 Screen 吃掉，所以开着调试栏时用 ESC 或点条外关闭更顺手）。
	 */
	private static void registerDebugBarKey() {
		debugBarKey = KeyBindingHelper.registerKeyBinding(new KeyMapping(
				"key.radiosmile.debug_bar",
				InputConstants.Type.KEYSYM,
				GLFW.GLFW_KEY_K,
				"key.categories.radiosmile"));
		ClientTickEvents.END_CLIENT_TICK.register(client -> {
			while (debugBarKey.consumeClick()) {
				// 只在世界里用：调试栏的试听走「听者正前方」，
				// 主菜单没有听者方位，声卡挂在主菜单上毫无意义还占设备。
				if (client.player == null) {
					continue;
				}
				if (client.screen instanceof DebugBarScreen) {
					client.setScreen(null);
				} else {
					client.setScreen(new DebugBarScreen());
				}
			}
		});
	}
}
