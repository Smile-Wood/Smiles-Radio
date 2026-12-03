package radiosmile.registry;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;

import radiosmile.SmileSRadio;
import radiosmile.recipe.HeadphonesColorRecipe;

/** 模组配方序列化器。 */
public final class ModRecipes {
	/**
	 * 耳机着色（耳机 + 羊毛 / 降噪款 + 染料）。
	 *
	 * <p>数据包里的配方文件只需要写 {@code "type": "radio-smile:headphones_color"}，
	 * 其余规则全在 {@link HeadphonesColorRecipe} 里。
	 */
	public static final RecipeSerializer<HeadphonesColorRecipe> HEADPHONES_COLOR =
			Registry.register(BuiltInRegistries.RECIPE_SERIALIZER,
					SmileSRadio.id("headphones_color"),
					new SimpleCraftingRecipeSerializer<>(HeadphonesColorRecipe::new));

	private ModRecipes() {
	}

	/** 触发静态初始化完成注册。 */
	public static void register() {
	}
}
