package radiosmile.registry;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;

import radiosmile.SmileSRadio;
import radiosmile.item.HeadphonesItem;
import radiosmile.item.NoiseCancellingHeadphonesItem;

/**
 * 模组物品注册表。
 *
 * <p>必须在 {@link ModBlocks#register()} 之后调用，因为方块物品引用了方块实例。
 */
public final class ModItems {
	public static final Item RADIO = register("radio", new BlockItem(ModBlocks.RADIO, new Item.Properties()));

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
