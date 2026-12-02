package radiosmile.client.radio;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;

import net.minecraft.client.Minecraft;
import net.minecraft.resources.ResourceLocation;

import radiosmile.radio.RadioStation;

/**
 * 客户端电台数据缓存：服务端下发的频道列表、计时基准、图标。
 */
public final class ClientRadioData {
	private static volatile List<RadioStation> stations = List.of();
	private static volatile long startEpochMillis = System.currentTimeMillis();
	private static volatile boolean loaded;
	private static final Map<String, ResourceLocation> ICONS = new HashMap<>();
	/** 已注册图标的实际像素尺寸：绘制时要按它传纹理宽高（图可能不是正方形）。 */
	private static final Map<String, IconSize> ICON_SIZES = new HashMap<>();
	/**
	 * 纹理对象本身。
	 *
	 * <p>同一个频道换档（GUI 缩放变大、渐进式加载爬一档）会往<b>同一个</b>
	 * {@link ResourceLocation} 上重复 register；1.20.1 的 TextureManager 只是把
	 * map 里的旧值覆盖掉，不会关掉旧纹理，于是每换一档就漏一张图的显存。
	 * 这里自己留一份引用，替换时主动 close。
	 */
	private static final Map<String, net.minecraft.client.renderer.texture.DynamicTexture> ICON_TEXTURES = new HashMap<>();

	/** 图标纹理尺寸（像素）。 */
	public record IconSize(int width, int height) {
	}

	private ClientRadioData() {
	}

	public static List<RadioStation> stations() {
		return stations;
	}

	/**
	 * 按 id 找频道；找不到返回 {@code null}。
	 *
	 * <p>用于区分「配置里没有这个频道」与「有但暂时放不出来」——
	 * 前者要显示 NOSIGNAL 并持续报噪音（见 {@code ClientRadioNetwork}）。
	 */
	public static RadioStation findStation(String stationId) {
		if (stationId == null || stationId.isBlank()) {
			return null;
		}
		for (RadioStation station : stations) {
			if (station.id().equals(stationId)) {
				return station;
			}
		}
		return null;
	}

	public static long startEpochMillis() {
		return startEpochMillis;
	}

	public static boolean isLoaded() {
		return loaded;
	}

	/** 接收服务端下发的列表。 */
	public static void acceptStations(long startEpoch, String json) {
		try {
			JsonArray arr = JsonParser.parseString(json).getAsJsonArray();
			List<RadioStation> parsed = new ArrayList<>();
			for (JsonElement el : arr) {
				if (el.isJsonObject()) {
					parsed.add(RadioStation.fromJson(el.getAsJsonObject()));
				}
			}
			// 服务端换了某个频道的图标地址：作废客户端已缓存的那份，
			// 下次画到这一行就会重新拉。地址没变则什么都不做（省流量）。
			java.util.Map<String, String> previous = new HashMap<>();
			for (RadioStation station : stations) {
				previous.put(station.id(), station.icon());
			}
			java.util.Set<String> current = new java.util.HashSet<>();
			for (RadioStation station : parsed) {
				current.add(station.id());
				if (!java.util.Objects.equals(previous.get(station.id()), station.icon())) {
					ClientIconLoader.invalidate(station.id());
				}
			}
			for (String oldId : previous.keySet()) {
				if (!current.contains(oldId)) {
					ClientIconLoader.invalidate(oldId);
				}
			}
			stations = List.copyOf(parsed);
			startEpochMillis = startEpoch;
			loaded = true;
		} catch (Exception e) {
			radiosmile.SmileSRadio.LOGGER.error("解析电台列表失败", e);
		}
	}

	/**
	 * 接收图标字节并注册为动态贴图。
	 *
	 * <p>服务端已按客户端报的尺寸缩好、并统一转成 PNG；
	 * 这里只负责解码上屏，不再做缩放。
	 *
	 * @param px   服务端回显的档位（客户端据此推进「已显示档位」）
	 * @param hash 这张原图的内容版本（5 位）；旧服务端不给时是空串
	 */
	public static void acceptIcon(String stationId, byte[] bytes, int px, String hash) {
		if (bytes == null || bytes.length == 0) {
			// 服务端明确说「没有」：本次会话别再问了（否则每帧一次请求）
			ClientIconLoader.onIconMissing(stationId);
			return;
		}
		try {
			java.awt.image.BufferedImage picked = ClientIconLoader.decode(bytes);
			if (picked == null) {
				ClientIconLoader.onIconMissing(stationId);
				return;
			}
			int width = picked.getWidth();
			int height = picked.getHeight();

			// 服务端不会放大：要的档比回来的图大，说明这张原图没有更大的贴图。
			// 记下来后本会话不再对它发起更大档的请求（换了图标内容时解除）。
			if (Math.max(width, height) < px) {
				ClientIconLoader.markNoBigger(stationId);
			}

			// <b>只升不降</b>：GUI 缩放刚变大时，上一档（更小更糊）的请求可能还在路上，
			// 回来得比新目标早，把它贴上去就是「先糊一下再清楚」。除非图标内容本身
			// 换了（invalidate 会打强制替换标记，内容版本变了也算），否则小于当前显示的
			// 档一律不用，旧图继续拉伸显示，等更大的档到达再换。
			boolean forced = ClientIconLoader.consumeForcedReplace(stationId)
					|| ClientIconLoader.isNewContent(stationId, hash);
			IconSize displayed = ICON_SIZES.get(stationId);
			if (!forced && displayed != null
					&& (long) width * height < (long) displayed.width() * displayed.height()) {
				// 仍要回调：放开 in-flight 占位并推进「已显示档位」，否则阶梯停在这一档。
				ClientIconLoader.onIconReceived(stationId, px, hash);
				return;
			}

			com.mojang.blaze3d.platform.NativeImage nativeImage =
					new com.mojang.blaze3d.platform.NativeImage(width, height, false);
			for (int y = 0; y < height; y++) {
				for (int x = 0; x < width; x++) {
					// ImageIO 给的是 ARGB，NativeImage 的像素是 <b>ABGR</b>（小端 RGBA）。
					// 直接塞过去等于把红蓝对调：紫色图标会发青、暖色图标会发蓝。
					// 绿色通道不受影响，所以「绿底黑字」的图标看起来是正常的，
					// 只有品红/紫/橙这类颜色会明显不对。
					int argb = picked.getRGB(x, y);
					int abgr = (argb & 0xFF00FF00) | ((argb & 0xFF) << 16) | ((argb >>> 16) & 0xFF);
					nativeImage.setPixelRGBA(x, y, abgr);
				}
			}

			ResourceLocation id = new ResourceLocation("radio-smile",
					"dynamic/icon_" + sanitize(stationId));
			net.minecraft.client.renderer.texture.DynamicTexture dynamic =
					new net.minecraft.client.renderer.texture.DynamicTexture(nativeImage);
			// 图标是 64/128 档、画到 16 个 GUI 单位：缩小走线性能过滤，
			// 最近邻会出锯齿（看起来"脏"）。不生成 mipmap——缩略图用不上，
			// 反而会在反复注册时留下额外显存。
			dynamic.setFilter(true, false);
			Minecraft.getInstance().getTextureManager().register(id, dynamic);
			// 同一 id 重复注册：管理器只覆盖 map 值，旧纹理不会被关掉，这里自己收尾。
			net.minecraft.client.renderer.texture.DynamicTexture previous =
					ICON_TEXTURES.put(stationId, dynamic);
			if (previous != null && previous != dynamic) {
				previous.close();
			}
			ICONS.put(stationId, id);
			ICON_SIZES.put(stationId, new IconSize(width, height));
			ClientIconLoader.onIconReceived(stationId, px, hash);
		} catch (Exception e) {
			radiosmile.SmileSRadio.LOGGER.warn("载入频道图标失败 {}", stationId, e);
			ClientIconLoader.onIconMissing(stationId);
		}
	}

	private static String sanitize(String value) {
		return value.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_/.-]", "_");
	}

	public static ResourceLocation iconOf(String stationId) {
		return ICONS.get(stationId);
	}

	/** 已经拿到的图标像素尺寸；没有图标返回 {@code null}。 */
	public static IconSize iconSize(String stationId) {
		return ICON_SIZES.get(stationId);
	}

	public static void clear() {
		stations = List.of();
		loaded = false;
		ICONS.clear();
		ICON_SIZES.clear();
		for (net.minecraft.client.renderer.texture.DynamicTexture texture : ICON_TEXTURES.values()) {
			texture.close();
		}
		ICON_TEXTURES.clear();
		ClientIconLoader.resetAll();
	}
}
