package radiosmile.item;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.DyeableArmorItem;
import net.minecraft.world.item.DyeableLeatherItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;

import radiosmile.registry.ModArmorMaterials;

/**
 * 头戴式降噪耳机（可染色）。
 *
 * <h2>继承的是 DyeableArmorItem，不是 HeadphonesItem</h2>
 * 原版 {@code HumanoidArmorLayer} 用 {@code instanceof DyeableArmorItem}
 * 决定「这身装备要不要按颜色染色」——判的是<b>具体类</b>，不是
 * {@code DyeableLeatherItem} 接口。因此降噪款必须直接继承它，
 * 否则染色只在物品栏图标生效、穿在身上还是灰度。
 *
 * <p>与普通款的共性因此走 {@link HeadphonesWearable} 标记接口。
 *
 * <h2>降噪</h2>
 * 戴着它时其他游戏声音乘 0.3（见客户端 {@code SoundEngineMixin}）。
 * 收音机自己的声音走独立混音器（{@code PcmSink}），不经过原版声音引擎，
 * 所以<b>不会被一起压掉</b>——这正是「降噪」该有的表现。
 */
public class NoiseCancellingHeadphonesItem extends DyeableArmorItem implements HeadphonesWearable {
	/** 与皮革装备同一套 NBT 位置：{@code display.color}。 */
	private static final String TAG_DISPLAY = "display";
	private static final String TAG_COLOR = "color";

	public NoiseCancellingHeadphonesItem(Item.Properties properties) {
		super(ModArmorMaterials.HEADPHONES_NC, net.minecraft.world.item.ArmorItem.Type.HELMET, properties);
	}

	/**
	 * 名字里带上配色：{@code 头戴式降噪耳机（深空灰款）}。
	 *
	 * <p>不用「染色时写一次自定义名」的做法：那样玩家用铁砧改名后就再也
	 * 回不到配色名，而且染第二次还得记得同步改。这里由颜色实时算出来，
	 * 颜色变名字就变。
	 *
	 * <p><b>未染色也算「银白款」</b>：没有 {@code display.color} 时
	 * {@link #getColor} 返回白色，贴图原样显示灰度底图，看起来就是银白。
	 * 刚合成出来和在炼药锅里洗掉颜色都是这个状态，名字若退回不带款名的
	 * 裸「头戴式降噪耳机」，会和「银白」对不上号。
	 */
	@Override
	public Component getName(ItemStack stack) {
		net.minecraft.world.item.DyeColor color = HeadphonesColors.colorOf(stack);
		if (color == null) {
			color = net.minecraft.world.item.DyeColor.WHITE;
		}
		return Component.translatable("item.radio-smile.headphones_nc.named",
				HeadphonesColors.displayName(color));
	}

	/**
	 * 未染色时按<b>白色</b>（即不压暗）渲染。
	 *
	 * <p>{@link DyeableLeatherItem} 的默认值是一种棕黄色，那是皮革的默认色。
	 * 耳机是金属+织物的灰度贴图，默认压成棕黄会显得脏；给白色等于
	 * 「原样显示灰度贴图」。
	 */
	@Override
	public int getColor(ItemStack stack) {
		if (!this.hasCustomColor(stack)) {
			return 0xFFFFFF;
		}
		CompoundTag display = stack.getTagElement(TAG_DISPLAY);
		return display == null ? 0xFFFFFF : display.getInt(TAG_COLOR);
	}
}
