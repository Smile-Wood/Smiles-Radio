package radiosmile.item;

import java.util.EnumMap;
import java.util.Map;

import net.minecraft.network.chat.Component;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/**
 * 耳机的颜色：与羊毛/染料互转，以及「高级感」配色命名。
 *
 * <h2>存储方式</h2>
 * 颜色存进物品的 {@code display.color}（与皮革装备同一套，见
 * {@link net.minecraft.world.item.DyeableLeatherItem}），
 * 贴图是一张<b>灰度</b>图，靠 tint 上色——所以玩家自己画的贴图只需要
 * 画明暗层次，不需要画 16 套。
 *
 * <h2>颜色值取哪一套</h2>
 * 取 {@link DyeColor#getTextureDiffuseColors()}（原版染色装备用的那套柔和的
 * 贴图色），而不是 {@link DyeColor#getFireworkColor()}（烟花色偏艳，
 * 染到灰度贴图上会发荧光）。羊毛与染料都用这一套，两者混染时颜色才一致。
 */
public final class HeadphonesColors {
	/**
	 * 原版 16 色的「产品命名」。
	 *
	 * <p>用户要求配色听起来高级：白色叫银白、灰色叫深空灰。
	 * 命名只影响显示文本（{@code 头戴式降噪耳机（深空灰款）}），
	 * 不参与任何颜色计算——颜色永远是玩家真正染上去的那个。
	 */
	private static final Map<DyeColor, String> NAMES = new EnumMap<>(DyeColor.class);

	/** 16 种羊毛对应的染料色（原版羊毛没有颜色属性，只能自己列表）。 */
	private static final Map<DyeColor, Item> WOOL = new EnumMap<>(DyeColor.class);

	static {
		NAMES.put(DyeColor.WHITE, "color.radio-smile.white");
		NAMES.put(DyeColor.ORANGE, "color.radio-smile.orange");
		NAMES.put(DyeColor.MAGENTA, "color.radio-smile.magenta");
		NAMES.put(DyeColor.LIGHT_BLUE, "color.radio-smile.light_blue");
		NAMES.put(DyeColor.YELLOW, "color.radio-smile.yellow");
		NAMES.put(DyeColor.LIME, "color.radio-smile.lime");
		NAMES.put(DyeColor.PINK, "color.radio-smile.pink");
		NAMES.put(DyeColor.GRAY, "color.radio-smile.gray");
		NAMES.put(DyeColor.LIGHT_GRAY, "color.radio-smile.light_gray");
		NAMES.put(DyeColor.CYAN, "color.radio-smile.cyan");
		NAMES.put(DyeColor.PURPLE, "color.radio-smile.purple");
		NAMES.put(DyeColor.BLUE, "color.radio-smile.blue");
		NAMES.put(DyeColor.BROWN, "color.radio-smile.brown");
		NAMES.put(DyeColor.GREEN, "color.radio-smile.green");
		NAMES.put(DyeColor.RED, "color.radio-smile.red");
		NAMES.put(DyeColor.BLACK, "color.radio-smile.black");

		WOOL.put(DyeColor.WHITE, Items.WHITE_WOOL);
		WOOL.put(DyeColor.ORANGE, Items.ORANGE_WOOL);
		WOOL.put(DyeColor.MAGENTA, Items.MAGENTA_WOOL);
		WOOL.put(DyeColor.LIGHT_BLUE, Items.LIGHT_BLUE_WOOL);
		WOOL.put(DyeColor.YELLOW, Items.YELLOW_WOOL);
		WOOL.put(DyeColor.LIME, Items.LIME_WOOL);
		WOOL.put(DyeColor.PINK, Items.PINK_WOOL);
		WOOL.put(DyeColor.GRAY, Items.GRAY_WOOL);
		WOOL.put(DyeColor.LIGHT_GRAY, Items.LIGHT_GRAY_WOOL);
		WOOL.put(DyeColor.CYAN, Items.CYAN_WOOL);
		WOOL.put(DyeColor.PURPLE, Items.PURPLE_WOOL);
		WOOL.put(DyeColor.BLUE, Items.BLUE_WOOL);
		WOOL.put(DyeColor.BROWN, Items.BROWN_WOOL);
		WOOL.put(DyeColor.GREEN, Items.GREEN_WOOL);
		WOOL.put(DyeColor.RED, Items.RED_WOOL);
		WOOL.put(DyeColor.BLACK, Items.BLACK_WOOL);
	}

	private HeadphonesColors() {
	}

	/** 该染料色对应的颜色值（0xRRGGBB）。 */
	public static int rgbOf(DyeColor color) {
		float[] diffuse = color.getTextureDiffuseColors();
		int r = Math.round(diffuse[0] * 255.0F);
		int g = Math.round(diffuse[1] * 255.0F);
		int b = Math.round(diffuse[2] * 255.0F);
		return (clamp(r) << 16) | (clamp(g) << 8) | clamp(b);
	}

	/** 某块羊毛对应的染料色；不是羊毛返回 {@code null}。 */
	public static DyeColor woolColor(ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return null;
		}
		for (Map.Entry<DyeColor, Item> entry : WOOL.entrySet()) {
			if (stack.is(entry.getValue())) {
				return entry.getKey();
			}
		}
		return null;
	}

	/**
	 * 物品当前颜色对应的染料色。
	 *
	 * <p>颜色是自由整数（染过多次、被命令改过），所以这里做<b>最近色匹配</b>：
	 * 取 RGB 距离最小的那一种。玩家自己乱填的颜色也能落到一个名字上，
	 * 不会出现「（款式）」这种空名。
	 */
	public static DyeColor colorOf(ItemStack stack) {
		if (stack == null || stack.isEmpty()
				|| !(stack.getItem() instanceof net.minecraft.world.item.DyeableLeatherItem dyeable)
				|| !dyeable.hasCustomColor(stack)) {
			return null;
		}
		return nearest(dyeable.getColor(stack));
	}

	/** 离给定颜色最近的染料色。 */
	public static DyeColor nearest(int rgb) {
		int r = (rgb >> 16) & 0xFF;
		int g = (rgb >> 8) & 0xFF;
		int b = rgb & 0xFF;
		DyeColor best = DyeColor.WHITE;
		long bestDistance = Long.MAX_VALUE;
		for (DyeColor color : DyeColor.values()) {
			int candidate = rgbOf(color);
			long dr = r - ((candidate >> 16) & 0xFF);
			long dg = g - ((candidate >> 8) & 0xFF);
			long db = b - (candidate & 0xFF);
			// 人眼对绿色更敏感：加权后深色之间（灰/黑/褐）不容易认错
			long distance = 2 * dr * dr + 4 * dg * dg + 3 * db * db;
			if (distance < bestDistance) {
				bestDistance = distance;
				best = color;
			}
		}
		return best;
	}

	/** 配色的显示名（翻译键；语言文件里是「银白」「深空灰」这类产品名）。 */
	public static Component displayName(DyeColor color) {
		String key = NAMES.get(color);
		return key == null ? Component.translatable("color.radio-smile.unknown") : Component.translatable(key);
	}

	/** 把颜色写进物品（覆盖旧色）。 */
	public static void apply(ItemStack stack, DyeColor color) {
		if (stack != null && !stack.isEmpty()
				&& stack.getItem() instanceof net.minecraft.world.item.DyeableLeatherItem dyeable) {
			dyeable.setColor(stack, rgbOf(color));
		}
	}

	private static int clamp(int value) {
		return Math.max(0, Math.min(255, value));
	}
}
