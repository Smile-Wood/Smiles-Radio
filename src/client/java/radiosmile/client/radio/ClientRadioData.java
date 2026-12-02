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
	 */
	public static void acceptIcon(String stationId, byte[] bytes) {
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
			ICONS.put(stationId, id);
			ICON_SIZES.put(stationId, new IconSize(width, height));
			ClientIconLoader.onIconReceived(stationId);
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
		ClientIconLoader.resetAll();
	}
}
