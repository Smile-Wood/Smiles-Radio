package radiosmile.client.hud;

import java.lang.reflect.Method;

import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.Component;

/**
 * 通知出口：优先用 Smile's Lib Box 的通用通知栈，没装库（或库版本太旧）时
 * 自动退回原版 actionbar。
 *
 * <p>调用方只看到 {@code Component}——颜色和样式用原版文本组件表达，
 * 库的通用通知栈会原样画出来；actionbar 兜底也认同一套组件。
 *
 * <p>这里<b>不直接 import 库的类</b>：{@code fabric.mod.json} 里 libbox 是
 * recommends（可选），硬引用会在缺库时 NoClassDefFoundError。反射探测一次即可，
 * 之后调用开销可以忽略。
 */
public final class HudBridge {
	private static final Method SHOW;
	private static final Method CLEAR;

	static {
		Method show = null;
		Method clear = null;
		try {
			Class<?> api = Class.forName("smile_libbox.api.notify.Notifications");
			show = api.getMethod("show", Component.class, int.class);
			clear = api.getMethod("clear");
		} catch (Throwable ignored) {
			// 缺库 / 旧版库：下面走 actionbar
		}
		SHOW = show;
		CLEAR = clear;
	}

	private HudBridge() {
	}

	/** 当前是否走库的通用通知栈（调试用）。 */
	public static boolean usingLib() {
		return SHOW != null;
	}

	/** 推一条提示：有库进左下角通知栈，没库进 actionbar。 */
	public static void show(Component text, int durationMs) {
		if (text == null) {
			return;
		}
		if (SHOW != null) {
			try {
				SHOW.invoke(null, text, durationMs);
				return;
			} catch (Throwable ignored) {
				// 反射失败也退回 actionbar，不让提示凭空消失
			}
		}
		Minecraft client = Minecraft.getInstance();
		if (client.player != null) {
			client.player.displayClientMessage(text, true);
		}
	}

	/** 清空通知；actionbar 本来就没有可清的状态。 */
	public static void clear() {
		if (CLEAR == null) {
			return;
		}
		try {
			CLEAR.invoke(null);
		} catch (Throwable ignored) {
		}
	}
}
