package radiosmile.registry;

import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.world.item.ArmorItem;
import net.minecraft.world.item.ArmorMaterial;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Ingredient;

/**
 * 自定义护甲材质：两种耳机。
 *
 * <h2>为什么是<b>两个</b>材质，而不是一个</h2>
 * 1.20.1 的 {@link ArmorMaterial} 是个接口，只有 {@link #getName()} 会
 * 影响渲染——它拼出 {@code textures/models/armor/<name>_layer_1.png}
 * （染色款再加一张 {@code <name>_layer_1_overlay.png}）。
 * 也就是说<b>贴图文件名完全由材质名决定</b>：两款耳机要各用各的贴图，
 * 就必须各有一个材质；共用一个材质只会永远共用同一张图。
 *
 * <h2>贴图怎么分工</h2>
 * 原版 {@code HumanoidArmorLayer} 对 {@code DyeableArmorItem} 的渲染是：
 * <ol>
 *   <li>{@code _layer_1.png} 乘上 {@code display.color}（灰度 → 彩色）；</li>
 *   <li>{@code _layer_1_overlay.png} 按白色原样叠在上面（永不染色）。</li>
 * </ol>
 * 所以降噪款的底图必须是<b>纯灰度</b>：颜色只提供色相与饱和度，明暗全由灰度决定
 * ——这正是皮革装备的做法（原版 {@code leather_layer_1.png} 也是纯灰度）。
 * 金属扣件、头梁软垫这类不该跟着变色的部分放 overlay 层。
 *
 * <p>普通款不可染色，走的是 {@code ArmorItem} 分支（白色乘算 = 原样显示），
 * 所以它的贴图直接画成最终颜色即可。
 *
 * <p>数值按「皮革头盔略强」给：护甲 2、耐久 165、附魔性 12。
 * 耳机是电子设备，修理由皮革（耳罩）负责。
 */
public final class ModArmorMaterials {
	/** 头戴式耳机：不可染色，贴图 {@code headphones_layer_1.png}。 */
	public static final ArmorMaterial HEADPHONES = material("headphones");

	/** 头戴式降噪耳机：可染色，贴图 {@code headphones_nc_layer_1.png} + {@code _overlay.png}。 */
	public static final ArmorMaterial HEADPHONES_NC = material("headphones_nc");

	private static ArmorMaterial material(String name) {
		return new ArmorMaterial() {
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
				return name;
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
	}

	private ModArmorMaterials() {
	}
}
