package radiosmile.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.Level;

import radiosmile.registry.ModItems;
import radiosmile.registry.ModRecipes;

/**
 * 「剪刀 + 头戴式降噪耳机 → 头戴式耳机」：把降噪耳罩拆下来，剪刀磨掉 1 点耐久。
 *
 * <h2>为什么是特殊配方</h2>
 * 这里没有「固定产物」的概念可写——产物虽然是普通耳机，但<b>要把剪刀还回去</b>
 * 而不是消耗它，还要扣耐久。原版 JSON 配方只有「全部消耗」和「工具类返回复制品」
 * 两种能力：{@code Recipe#getRemainingItems} 的默认实现按
 * {@code Item#getCraftingRemainingItem} 走，那是<b>物品级</b>的（所有用到剪刀的
 * 配方都会还剪刀），不符合「只在这个配方里还、而且要磨损」。
 * 所以只能覆写 {@link #getRemainingItems}，也就只能写成 {@link CustomRecipe}。
 *
 * <h2>耐久怎么扣</h2>
 * 合成时 {@code ResultSlot} 会先把每个格子的物品各减 1，再放进我们返回的剩余物。
 * 剪刀不可堆叠（max stack 1），所以那一步等于「整把被吃掉」，
 * 我们返回一把 {@code damage + 1} 的剪刀塞回原格，净效果就是耐久 −1。
 *
 * <p>剩最后 1 点时按原版工具损坏的语义处理：<b>剪刀没了</b>，什么都不返回。
 *
 * <h2>颜色会丢</h2>
 * 配色是降噪款独有的（普通款不可染色），拆掉降噪就没有承载它的东西了。
 * 但<b>附魔与玩家改过的名字保留</b>——那些是玩家投入，不该因为拆个耳罩蒸发。
 */
public class DeNoiseCancellingRecipe extends CustomRecipe {
	public DeNoiseCancellingRecipe(ResourceLocation id, CraftingBookCategory category) {
		super(id, category);
	}

	@Override
	public boolean matches(CraftingContainer container, Level level) {
		return analyse(container) != null;
	}

	@Override
	public ItemStack assemble(CraftingContainer container, RegistryAccess registryAccess) {
		Analysis analysis = analyse(container);
		if (analysis == null) {
			return ItemStack.EMPTY;
		}
		ItemStack result = new ItemStack(ModItems.HEADPHONES);
		copyExtras(analysis.headphones, result);
		return result;
	}

	@Override
	public NonNullList<ItemStack> getRemainingItems(CraftingContainer container) {
		NonNullList<ItemStack> remaining =
				NonNullList.withSize(container.getContainerSize(), ItemStack.EMPTY);
		Analysis analysis = analyse(container);
		if (analysis == null) {
			return remaining;
		}
		ItemStack shears = analysis.shears.copy();
		shears.setCount(1);
		int next = shears.getDamageValue() + 1;
		if (next >= shears.getMaxDamage()) {
			// 最后一点耐久：剪刀用坏，这一格留空
			return remaining;
		}
		shears.setDamageValue(next);
		remaining.set(analysis.shearsSlot, shears);
		return remaining;
	}

	@Override
	public boolean canCraftInDimensions(int width, int height) {
		return width * height >= 2;
	}

	@Override
	public RecipeSerializer<?> getSerializer() {
		return ModRecipes.DE_NOISE_CANCELLING;
	}

	/**
	 * 格子内容是否符合配方：恰好一副降噪耳机 + 一把剪刀。
	 *
	 * @return 解析结果；不匹配返回 {@code null}
	 */
	private static Analysis analyse(CraftingContainer container) {
		int shearsSlot = -1;
		ItemStack headphones = ItemStack.EMPTY;
		for (int i = 0; i < container.getContainerSize(); i++) {
			ItemStack stack = container.getItem(i);
			if (stack.isEmpty()) {
				continue;
			}
			if (stack.is(ModItems.HEADPHONES_NC)) {
				if (!headphones.isEmpty()) {
					// 两副耳机：不知道该拆哪副
					return null;
				}
				headphones = stack;
			} else if (stack.is(Items.SHEARS)) {
				if (shearsSlot >= 0) {
					return null;
				}
				shearsSlot = i;
			} else {
				// 混进别的东西就不是这个配方
				return null;
			}
		}
		if (headphones.isEmpty() || shearsSlot < 0) {
			return null;
		}
		return new Analysis(headphones, container.getItem(shearsSlot), shearsSlot);
	}

	/**
	 * 把附魔、名字这些「玩家投入」搬到新物品上，但<b>丢掉配色</b>。
	 *
	 * <p>{@code display.color} 是降噪款的颜色载体，普通款不读它；
	 * 留着不但没用，还会因为 {@code DyeableLeatherItem} 的判定让某些模组或
	 * 命令把它当成染过色的东西。所以整个 {@code display} 里只摘掉 color。
	 */
	private static void copyExtras(ItemStack from, ItemStack to) {
		if (from == null || !from.hasTag()) {
			return;
		}
		CompoundTag tag = from.getTag().copy();
		if (tag.contains("display", Tag.TAG_COMPOUND)) {
			CompoundTag display = tag.getCompound("display").copy();
			display.remove("color");
			if (display.isEmpty()) {
				tag.remove("display");
			} else {
				tag.put("display", display);
			}
		}
		// 头盔没有耐久消耗，Damage 留着只会让新物品凭空带伤
		tag.remove("Damage");
		if (tag.isEmpty()) {
			return;
		}
		to.setTag(tag);
	}

	/** 匹配结果：哪一格是剪刀、哪副耳机被拆。 */
	private record Analysis(ItemStack headphones, ItemStack shears, int shearsSlot) {
	}
}
