package radiosmile.recipe;

import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CustomRecipe;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.level.Level;

import radiosmile.item.HeadphonesColors;
import radiosmile.registry.ModItems;
import radiosmile.registry.ModRecipes;

/**
 * 「耳机 + 羊毛 → 头戴式降噪耳机」的无序配方，颜色取自那块羊毛。
 *
 * <h2>为什么必须写成自定义配方</h2>
 * 原版 {@code crafting_shapeless} 只能产出固定物品，<b>写不了 NBT</b>，
 * 而「羊毛什么颜色 → 耳机就是什么颜色」完全落在 NBT 上。所以只能像原版
 * 「皮革装备染色」那样走 {@link CustomRecipe}：在 {@link #assemble} 里
 * 读格子内容、把颜色写进结果。
 *
 * <p>代价是它属于「特殊配方」——合成书里不显示。可以接受：玩家把羊毛摆上去就行。
 *
 * <h2>为什么染色（降噪款 + 染料）不写在这里</h2>
 * 降噪款实现了 {@link net.minecraft.world.item.DyeableLeatherItem}，
 * 原版的「皮革装备染色」配方（{@code minecraft:armor_dye}）本来就会匹配它，
 * 而且行为与皮革装备完全一致（未染色 → 直接用染料色；已染色 → 两色混合）。
 * 再写一份自己的染料配方会出现<b>同一个格子被两个配方同时匹配</b>：
 * 谁先被 {@code RecipeManager} 取到取决于哈希顺序，结果会在「替换」与
 * 「混合」之间跳——这正是要避免的不确定行为。所以染色交给原版。
 */
public class HeadphonesColorRecipe extends CustomRecipe {
	public HeadphonesColorRecipe(ResourceLocation id, CraftingBookCategory category) {
		super(id, category);
	}

	@Override
	public boolean matches(CraftingContainer container, Level level) {
		return match(container) != null;
	}

	@Override
	public ItemStack assemble(CraftingContainer container, RegistryAccess registryAccess) {
		DyeColor color = match(container);
		if (color == null) {
			return ItemStack.EMPTY;
		}
		ItemStack result = new ItemStack(ModItems.HEADPHONES_NC);
		HeadphonesColors.apply(result, color);
		return result;
	}

	@Override
	public ItemStack getResultItem(RegistryAccess registryAccess) {
		return new ItemStack(ModItems.HEADPHONES_NC);
	}

	@Override
	public boolean canCraftInDimensions(int width, int height) {
		return width * height >= 2;
	}

	@Override
	public RecipeSerializer<?> getSerializer() {
		return ModRecipes.HEADPHONES_COLOR;
	}

	/**
	 * 找出格子里的「普通耳机 + 羊毛」。
	 *
	 * <p>不匹配降噪款：它已经是可以染色的成品，再套一层羊毛没有意义
	 * （改色走原版染料配方）。
	 *
	 * @return 羊毛对应的染料色；不匹配返回 {@code null}
	 */
	private static DyeColor match(CraftingContainer container) {
		ItemStack base = ItemStack.EMPTY;
		ItemStack wool = ItemStack.EMPTY;
		for (int i = 0; i < container.getContainerSize(); i++) {
			ItemStack stack = container.getItem(i);
			if (stack.isEmpty()) {
				continue;
			}
			if (stack.is(ModItems.HEADPHONES)) {
				if (!base.isEmpty()) {
					// 两副耳机：不是这个配方
					return null;
				}
				base = stack;
				continue;
			}
			if (!wool.isEmpty() || HeadphonesColors.woolColor(stack) == null) {
				// 第二样必须是羊毛，且只能有一块
				return null;
			}
			wool = stack;
		}
		if (base.isEmpty() || wool.isEmpty()) {
			return null;
		}
		return HeadphonesColors.woolColor(wool);
	}
}
