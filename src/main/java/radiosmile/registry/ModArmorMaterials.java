package radiosmile.registry;

import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterial;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;

/**
 * 自定义护甲材质：耳机。
 *
 * <p>1.20.1 的 {@link ArmorMaterial} 是个接口，只有 {@link #getName()} 会
 * 影响渲染——它拼出 {@code textures/models/armor/<name>_layer_1.png}
 * （以及染色款的 {@code _overlay}）。所以贴图文件名必须是
 * {@code headphones_layer_1.png} / {@code headphones_layer_1_overlay.png}。
 *
 * <p>数值按「皮革头盔略强」给：护甲 2、耐久 165、附魔性 12。
 * 耳机是电子设备，修理由皮革（耳罩）负责。
 */
public final class ModArmorMaterials {
	public static final ArmorMaterial HEADPHONES = new ArmorMaterial() {
		@Override
		public int getDurabilityForType(ArmorItem.Type type) {
			return type == ArmorItem.Type.HELMET ? 165 : 0;
		}

		@Override
		public int getDefenseForType(ArmorItem.Type type) {
			return type == ArmorItem.Type.HELMET ? 2 : 0;
		}

		@Override
		public int getEnchantmentValue() {
			return 12;
		}

		@Override
		public SoundEvent getEquipSound() {
			return SoundEvents.ARMOR_EQUIP_LEATHER;
		}

		@Override
		public Ingredient getRepairIngredient() {
			return Ingredient.of(Items.LEATHER);
		}

		@Override
		public String getName() {
			return "headphones";
		}

		@Override
		public float getToughness() {
			return 0.0F;
		}

		@Override
		public float getKnockbackResistance() {
			return 0.0F;
		}
	};

	private ModArmorMaterials() {
	}
}
