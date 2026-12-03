package radiosmile.registry;

import net.minecraft.core.cauldron.CauldronInteraction;

/**
 * 让降噪耳机能像皮革装备一样，用<b>炼药锅洗掉颜色</b>。
 *
 * <h2>原版不是「自动」的</h2>
 * 洗色的动作本身来自 {@link CauldronInteraction#DYED_ITEM}：它判的是
 * {@code instanceof DyeableLeatherItem}（接口，不是具体类），所以我们的
 * {@link radiosmile.item.NoiseCancellingHeadphonesItem} 天然满足。
 *
 * <p>缺的是<b>登记</b>。原版在 {@code CauldronInteraction.bootStrap()} 里逐个
 * {@code WATER.put(Items.LEATHER_HELMET, DYED_ITEM)} 手工列了 5 个皮革制品，
 * 没有走标签、也没有「凡是 DyeableLeatherItem 都行」的兜底。所以自定义的可染色
 * 装备如果不自己往这张表里塞一条，对着装满水的炼药锅右键就是没反应。
 *
 * <p>洗完的效果是 {@code clearColor}——NBT 里的 {@code display.color} 被删掉，
 * 物品回到未染色态。对耳机来说未染色就是<b>乘白色</b>（见
 * {@code NoiseCancellingHeadphonesItem#getColor}），所以视觉上正是「洗成白色」。
 *
 * <h2>为什么放 common 而不是客户端</h2>
 * 这张 map 是服务端判定 + 客户端预测共用的静态表，两边都要有同一条，
 * 否则会出现「客户端手一动水少了、服务端却说没这回事」的错位。
 * {@code onInitialize} 在客户端与服务端都会跑，放这里一次搞定。
 */
public final class ModCauldronInteractions {
	/** 必须在 {@link ModItems#register()} 之后调用（要拿物品实例）。 */
	public static void register() {
		CauldronInteraction.WATER.put(ModItems.HEADPHONES_NC, CauldronInteraction.DYED_ITEM);
	}

	private ModCauldronInteractions() {
	}
}
