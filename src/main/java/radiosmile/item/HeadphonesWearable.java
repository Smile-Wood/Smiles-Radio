package radiosmile.item;

/**
 * 「可以戴在头上当耳机」的标记。
 *
 * <h2>为什么需要这个接口</h2>
 * 两种耳机在 Java 里<b>不能共用一个父类</b>：降噪款必须是
 * {@link net.minecraft.world.item.DyeableArmorItem} 的子类
 * ——原版 {@code HumanoidArmorLayer} 判断"要不要给穿在身上的装备染色"用的是
 * {@code instanceof DyeableArmorItem}（具体类，不是接口），
 * 只实现 {@code DyeableLeatherItem} 的话模型会永远保持灰度原色。
 * 而普通款又想保持「不可染色」，两边就分叉了。
 *
 * <p>所以共性的部分抽成这个接口：判断"玩家头上是不是耳机"只认它，
 * 不认具体类。服务端与客户端都用它，两边判据一致。
 */
public interface HeadphonesWearable {
}
