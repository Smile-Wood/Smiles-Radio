package radiosmile.net;

/**
 * 随身听 HUD 左侧的信号格图标。
 *
 * <p>画的是原版服务器列表那一套「几格信号」的形状：五根竖条，
 * 满格 = 五根全亮，弱信号 = 两根亮，断联 = 一根不亮。
 *
 * <p>两端共用同一个枚举，线上按 {@link #id()} 传字节——
 * 加新图标只能<b>往后追加</b>，顺序一改旧客户端就会画错。
 */
public enum HudIcon {
	/** 不画图标，只有文字。 */
	NONE(0),
	/** 满信号：配对且连得上。 */
	FULL(1),
	/** 两格信号：连得上但快要掉线（配对范围最外面 5 格）。 */
	WEAK(2),
	/** 无信号：连接丢失。 */
	LOST(3);

	private final byte id;

	HudIcon(int id) {
		this.id = (byte) id;
	}

	public byte id() {
		return this.id;
	}

	/** 按字节取枚举；未知值退化成 {@link #NONE}（新服务端 + 旧客户端时不至于崩）。 */
	public static HudIcon byId(byte id) {
		for (HudIcon icon : values()) {
			if (icon.id == id) {
				return icon;
			}
		}
		return NONE;
	}
}
