package radiosmile.registry;

import java.util.List;

import net.minecraft.ChatFormatting;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.TooltipFlag;
import net.minecraft.world.level.Level;

import radiosmile.SmileSRadio;
import radiosmile.item.HeadphonesItem;
import radiosmile.item.NoiseCancellingHeadphonesItem;

/**
 * 模组物品注册表。
 *
 * <p>必须在 {@link ModBlocks#register()} 之后调用，因为方块物品引用了方块实例。
 */
public final class ModItems {
	/**
	 * 收音机方块物品。附加一行亮灰色 tooltip 标明样式，用来在一堆同名 /
	 * 作用相近的方块里区分出这台（《明日方舟：终末地》宏山科学院款）。
	 */
	public static final Item RADIO = register("radio", new BlockItem(ModBlocks.RADIO, new Item.Properties()) {
		@Override
		public void appendHoverText(ItemStack stack, Level level, List<Component> tooltip,
				TooltipFlag flag) {
			tooltip.add(Component.translatable("tooltip.radio-smile.radio.style")
					.withStyle(ChatFormatting.GRAY));
		}
	});

	/**
	 * 头戴式耳机。
	 *
	 * <p>不堆叠、有耐久（数值见 {@link ModArmorMaterials}）：它是一件装备，
	 * 不是耗材。戴着它、且随身听没配对时，随身听的频道在玩家自己身上播放。
	 */
	public static final Item HEADPHONES = register("headphones",
			new HeadphonesItem(new Item.Properties().stacksTo(1)));

	/** 头戴式降噪耳机（可染色）：佩戴时其他游戏声音 ×0.3。 */
	public static final Item HEADPHONES_NC = register("headphones_nc",
			new NoiseCancellingHeadphonesItem(new Item.Properties().stacksTo(1)));

	private ModItems() {
	}

	/** 触发本类的静态初始化，从而完成上方所有物品的注册。 */
	public static void register() {
	}

	private static Item register(String name, Item item) {
		return Registry.register(BuiltInRegistries.ITEM, SmileSRadio.id(name), item);
	}
}
