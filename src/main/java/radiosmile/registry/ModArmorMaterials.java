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
 * 全部内容都画在底图这一张里，<b>不用</b> overlay 层。
 *
 * <p>但那个 overlay <b>文件必须留着，而且必须是全透明的</b>。原版对
 * {@code DyeableArmorItem} 是无条件画两次的（第二次带 {@code "overlay"} 后缀），
 * 中间没有任何「贴图存在吗」的判断，走的是
 * {@code RenderType.armorCutoutNoCull(拼出来的 ResourceLocation)}。
 * 文件不存在时 {@code TextureManager} 会回落到 missingno——玩家头上就叠一层紫黑格。
 * 它现在是 64×32 全透明（0 个不透明像素），不占视觉、不影响任何东西。
 *
 * <p>普通款不可染色，走的是 {@code ArmorItem} 分支（白色乘算 = 原样显示），
 * 所以它的贴图直接画成最终颜色即可。
 *
 * <h2>64×32 贴图的<b>左半边才有用</b></h2>
 * 头盔的 UV 全部落在 {@code x = 0..31, y = 0..15}（{@code HumanoidModel} 的
 * head 部件以 {@code (0,0)} 为原点）：头顶 {@code 8,0}、头底 {@code 16,0}、
 * 右脸 {@code 0,8}、脸 {@code 8,8}、左脸 {@code 16,8}、后脑 {@code 24,8}，
 * 各 8×8。<b>右半边 x=32..63 是空的</b>，画在那里不会被任何面取到，
 * 游戏里就是"戴上去什么都没有"。
 *
 * <p>这个坑不好察觉：图和文件都在、尺寸也对、不报任何错，只是不显示。
 * 所以画完务必确认所有不透明像素都落在 x &lt; 32。
 *
 * <h2>{@code getName()} 不能带命名空间——这是 1.20.1 的坑</h2>
 * {@code HumanoidArmorLayer#getArmorLocation} 的拼法是：
 * <pre>
 * "textures/models/armor/" + getName() + "_layer_" + (1|2) + suffix + ".png"
 *     → new ResourceLocation(那个字符串)
 * </pre>
 * 字符串里没有冒号时，{@link net.minecraft.resources.ResourceLocation}
 * 把整串当成 {@code minecraft} 命名空间下的路径。也就是说材质名写
 * {@code "headphones"}，游戏实际去找的是：
 * <pre>
 * assets/minecraft/textures/models/armor/headphones_layer_1.png
 * </pre>
 * 放在 {@code assets/radio-smile/} 下的贴图<b>永远读不到</b>，表现就是玩家头上
 * 顶着紫黑格子的 missingno。
 *
 * <p>那写成 {@code "radio-smile:headphones"} 行不行？也不行：拼接结果是
 * {@code textures/models/armor/radio-smile:headphones_layer_1.png}，
 * {@code ResourceLocation} 在<b>第一个</b>冒号处切开，命名空间变成
 * {@code textures/models/armor/radio-smile}，路径整个错位。
 *
 * <p>结论：1.20.1 的护甲贴图<b>只能</b>放 {@code assets/minecraft/textures/models/armor/}，
 * 并且文件名要自己加模组前缀避免和其他模组撞车——所以这里是
 * {@code radio_smile_headphones*}。
 *
 * <p>顺带一提：网上很多教程（包括 Fabric 官方文档的当前版本）写的是
 * {@code assets/<modid>/textures/entity/equipment/humanoid/<asset>.png}
 * 配一个 {@code equipment/*.json}。那是 1.20.2 之后换了
 * {@code ArmorMaterial.Layer} + {@code EquipmentAsset} 才有的一套东西，
 * 1.20.1 里不存在，照抄会得到同样的紫黑格。
 *
 * <p>数值按「皮革头盔略强」给：护甲 2、耐久 165、附魔性 12。
 * 耳机是电子设备，修理由皮革（耳罩）负责。
 */
public final class ModArmorMaterials {
	/** 头戴式耳机：不可染色，贴图 {@code radio_smile_headphones_layer_1.png}。 */
	public static final ArmorMaterial HEADPHONES = material("radio_smile_headphones");

	/**
	 * 头戴式降噪耳机：可染色，贴图全在 {@code radio_smile_headphones_nc_layer_1.png}；
	 * 同名 {@code _overlay.png} 只是原版染色分支要求的透明占位，别删也别往上画东西。
	 */
	public static final ArmorMaterial HEADPHONES_NC = material("radio_smile_headphones_nc");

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
