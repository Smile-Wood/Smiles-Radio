package radiosmile.registry;

import com.google.gson.JsonObject;

import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.crafting.RecipeSerializer;
import net.minecraft.world.item.crafting.SimpleCraftingRecipeSerializer;

import radiosmile.SmileSRadio;
import radiosmile.recipe.DeNoiseCancellingRecipe;
import radiosmile.recipe.HeadphonesColorRecipe;
import radiosmile.recipe.NoiseCancellingHeadphonesRecipe;

/** 模组配方序列化器。 */
public final class ModRecipes {
	/**
	 * 旧着色/升级配方：普通耳机 + 羊毛（无序）→ 同色降噪款。
	 *
	 * <p>与 {@link #NOISE_CANCELLING_HEADPHONES}（铁 + 红石 + 羊毛）并存：
	 * 那条是「从零做一副降噪耳机」，这条是「手里已经有一副耳机，加块羊毛升级」。
	 * 两条产出同一个物品不冲突——无序的这条是 {@code CustomRecipe}，
	 * 不参与配方书展示，也不会去抢有序那条的摆法（格子内容本来就不一样）。
	 */
	public static final RecipeSerializer<HeadphonesColorRecipe> HEADPHONES_COLOR =
			Registry.register(BuiltInRegistries.RECIPE_SERIALIZER,
					SmileSRadio.id("headphones_color"),
					new SimpleCraftingRecipeSerializer<>(HeadphonesColorRecipe::new));

	/**
	 * 降噪耳机（铁 + 红石 + 羊毛，有序），颜色取自中间那块羊毛。
	 *
	 * <h2>序列化为什么全部转给原版 SHAPED_RECIPE</h2>
	 * 配方文件与普通有序配方<b>写法完全一致</b>，只换 {@code type}；
	 * 网络同步也沿用原版格式。自定义的只有「出结果时读羊毛上色」这一步，
	 * 所以解析与同步没必要自己再实现一遍——多写一份就是多一处能写错的地方。
	 */
	public static final RecipeSerializer<NoiseCancellingHeadphonesRecipe> NOISE_CANCELLING_HEADPHONES =
			Registry.register(BuiltInRegistries.RECIPE_SERIALIZER,
					SmileSRadio.id("headphones_nc"),
					new RecipeSerializer<NoiseCancellingHeadphonesRecipe>() {
						@Override
						public NoiseCancellingHeadphonesRecipe fromJson(ResourceLocation id, JsonObject json) {
							return new NoiseCancellingHeadphonesRecipe(id,
									RecipeSerializer.SHAPED_RECIPE.fromJson(id, json));
						}

						@Override
						public NoiseCancellingHeadphonesRecipe fromNetwork(ResourceLocation id, FriendlyByteBuf buf) {
							return new NoiseCancellingHeadphonesRecipe(id,
									RecipeSerializer.SHAPED_RECIPE.fromNetwork(id, buf));
						}

						@Override
						public void toNetwork(FriendlyByteBuf buf, NoiseCancellingHeadphonesRecipe recipe) {
							RecipeSerializer.SHAPED_RECIPE.toNetwork(buf, recipe.pattern());
						}
					});

	/**
	 * 剪刀拆降噪（特殊配方，配方书里不显示）。
	 *
	 * <p>数据文件只写 {@code "type": "radio-smile:headphones_de_noise_cancelling"}，
	 * 规则全在 {@link DeNoiseCancellingRecipe} 里。
	 */
	public static final RecipeSerializer<DeNoiseCancellingRecipe> DE_NOISE_CANCELLING =
			Registry.register(BuiltInRegistries.RECIPE_SERIALIZER,
					SmileSRadio.id("headphones_de_noise_cancelling"),
					new SimpleCraftingRecipeSerializer<>(DeNoiseCancellingRecipe::new));

	private ModRecipes() {
	}

	/** 触发静态初始化完成注册。 */
	public static void register() {
	}
}
