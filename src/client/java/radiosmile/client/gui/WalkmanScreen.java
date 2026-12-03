package radiosmile.client.gui;

import net.minecraft.network.chat.Component;

import radiosmile.client.radio.ClientRadioNetwork;

/**
 * 随身听界面。
 *
 * <p>标题是 {@code <玩家名>的随身听}。它与收音机界面共用同一套列表/音量布局
 * （继承 {@link RadioScreen}），但<b>没有方块</b>——选择只登记到服务端的
 * 随身听条目，不订阅、不发声（随身听不在玩家方位播放，为后续功能预留）。
 *
 * <p>已配对收音机时，这里的调整会同步到那台收音机：
 * <ul>
 *   <li>选台 → 服务端把配对收音机的频道改成随身听的选择（调台噪掩盖跳变）；</li>
 *   <li>音量 → 服务端转写为配对收音机的音量。</li>
 * </ul>
 * 配对入口在收音机界面的「配对随身听」按钮；连接距离 15 格，超距自动断开。
 */
public class WalkmanScreen extends RadioScreen {
	public WalkmanScreen() {
		super(ClientRadioNetwork.walkmanSelection(), null,
				Component.translatable("gui.radio-smile.walkman.title", playerName()));
		// 进世界时已经请求过状态（见 RadioClientHooks），先用缓存把音量条填上，
		// 避免打开界面先闪一下 100% 再跳回真实值。
		this.applyVolumeValue(ClientRadioNetwork.walkmanVolume());
		// 再对齐一次：缓存可能是「断开前」的值，或进世界请求还没回来。
		// 不请求的话，界面显示「未选择」时点确认会把服务端记录清空。
		ClientRadioNetwork.requestWalkmanState();
	}

	/** 服务端返回的随身听自身状态：回填选台与音量（构造时缓存可能尚未加载）。 */
	public void applyServerState(String stationId, float volume) {
		this.applySelectedStation(stationId);
		this.applyVolumeValue(volume);
	}

	/** 当前玩家名；进世界前不会打开本界面，取不到时给空串兜底。 */
	private static String playerName() {
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		return client.player != null ? client.player.getName().getString() : "";
	}

	/** 选择登记到服务端的随身听条目（服务端再同步给配对的收音机）。 */
	@Override
	protected void onConfirmNoBlock(String selectionId) {
		ClientRadioNetwork.setWalkmanStation(selectionId);
	}

	/** 音量同步给服务端的随身听条目（服务端转写给配对的收音机）。 */
	@Override
	protected void sendVolumeToServer(float volume) {
		ClientRadioNetwork.setWalkmanVolume(volume);
	}
}
