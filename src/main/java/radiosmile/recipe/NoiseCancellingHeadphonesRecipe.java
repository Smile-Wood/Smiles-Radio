package radiosmile.recipe;

import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.item.DyeColor;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.CraftingBookCategory;
import net.minecraft.world.item.crafting.CraftingRecipe;
import net.minecraft.world.item.crafting.Ingredient;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.ShapedRecipe;
import net.minecraft.world.level.Level;

import radiosmile.item.HeadphonesColors;
import radiosmile.registry.ModRecipes;

/**
 * 「铁 + 红石 + 羊毛 → 头戴式降噪耳机」的有序配方，颜色取自中间那块羊毛。
 *
 * <h2>为什么不直接写 {@code minecraft:crafting_shaped}</h2>
 * 原版有序配方只能产出<b>固定</b>物品：JSON 里的 {@code result} 原样复制，
 * 没有地方读输入格。而「羊毛什么颜色 → 耳机就是什么颜色」必须落在 NBT 上
 * （{@code display.color}），只能在 {@link #assemble} 里现场算。
 *
 * <h2>为什么是「包一层」而不是重写匹配</h2>
 * 图案匹配、镜像匹配、{@code shrink}（自动裁掉空行空列）、网络同步格式，
 * 原版 {@link ShapedRecipe} 全都写好了，这里没有理由再实现一遍——
 * 真正的差异只有「出结果时顺便上个色」。所以内部持有一个原版
 * {@link ShapedRecipe} 作为全部逻辑的委托对象，只覆写 {@link #assemble}。
 *
 * <p>序列化同理：{@code fromJson / fromNetwork / toNetwork} 全部转给
 * {@code RecipeSerializer.SHAPED_RECIPE}，所以配方文件的写法与普通有序配方
 * <b>完全一致</b>，只有 {@code type} 换成 {@code radio-smile:headphones_nc}。
 *
 * <h2>配方书</h2>
 * 因为不是 {@code CustomRecipe}（特殊配方），它在配方书里<b>正常显示</b>、
 * 可以一键自动摆料；{@link #getResultItem} 给出未染色的降噪款当作图标。
 */
public class NoiseCancellingHeadphonesRecipe implements CraftingRecipe {
	private final ResourceLocation id;
	/** 原版有序配方：匹配、裁边、网络格式全交给它。 */
	private final ShapedRecipe pattern;

	public NoiseCancellingHeadphonesRecipe(ResourceLocation id, ShapedRecipe pattern) {
		this.id = id;
		this.pattern = pattern;
	}

	/** 供序列化器转发网络读写用。 */
	public ShapedRecipe pattern() {
		return pattern;
	}

	@Override
	public boolean matches(CraftingContainer container, Level level) {
		return pattern.matches(container, level);
	}

	@Override
	public ItemStack assemble(CraftingContainer container, RegistryAccess registryAccess) {
		ItemStack result = pattern.assemble(container, registryAccess);
		if (result.isEmpty()) {
			return result;
		}
		// 图案里羊毛只有一个位置，但玩家可能把同色羊毛塞进别的格子吗？
		// 不会——其它格子被铁锭/红石占着，key 里也只有 W 接受羊毛。
		// 所以取第一块羊毛就够了。
		for (int i = 0; i < container.getContainerSize(); i++) {
			DyeColor color = HeadphonesColors.woolColor(container.getItem(i));
			if (color != null) {
				HeadphonesColors.apply(result, color);
				break;
			}
		}
		return result;
	}

	@Override
	public boolean canCraftInDimensions(int width, int height) {
		return pattern.canCraftInDimensions(width, height);
	}

	@Override
	public ItemStack getResultItem(RegistryAccess registryAccess) {
		return pattern.getResultItem(registryAccess);
	}

	@Override
	public NonNullList<Ingredient> getIngredients() {
		return pattern.getIngredients();
	}

	@Override
	public CraftingBookCategory category() {
		return pattern.category();
	}

	@Override
	public String getGroup() {
		return pattern.getGroup();
	}

	@Override
	public boolean showNotification() {
		return pattern.showNotification();
	}

	@Override
	public ResourceLocation getId() {
		return id;
	}

	@Override
	public RecipeSerializer<?> getSerializer() {
		return ModRecipes.NOISE_CANCELLING_HEADPHONES;
	}
}
