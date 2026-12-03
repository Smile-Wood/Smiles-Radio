package radiosmile.item;

import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import radiosmile.registry.ModArmorMaterials;

/**
 * 头戴式耳机（头盔槽物品）。
 *
 * <p>它本身不发声，也不做任何特殊计算——只是「随身听的耳机形态」：
 * 戴着它、且随身听<b>没有配对</b>时，客户端会把随身听选择的频道当作
 * 个人音源播放（在玩家自己耳边，不衰减）；随身听一旦配对，耳机就停播，
 * 音频回到那台收音机上。
 *
 * <p>降噪款见 {@link NoiseCancellingHeadphonesItem}。两者没有共同父类
 * （原因见 {@link HeadphonesWearable}），共性靠那个接口表达。
 */
public class HeadphonesItem extends ArmorItem implements HeadphonesWearable {
	public HeadphonesItem(Item.Properties properties) {
		super(ModArmorMaterials.HEADPHONES, ArmorItem.Type.HELMET, properties);
	}

	/** 玩家头上戴的是不是耳机（含降噪款）。 */
	public static boolean isWearing(Player player) {
		if (player == null) {
			return false;
		}
		ItemStack head = player.getItemBySlot(EquipmentSlot.HEAD);
		return head.getItem() instanceof HeadphonesWearable;
	}

	/** 玩家头上戴的是不是<b>降噪款</b>。 */
	public static boolean isWearingNoiseCancelling(Player player) {
		if (player == null) {
			return false;
		}
		ItemStack head = player.getItemBySlot(EquipmentSlot.HEAD);
		return head.getItem() instanceof NoiseCancellingHeadphonesItem;
	}
}
