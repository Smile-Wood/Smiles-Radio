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

	/**
	 * 滑块绑谁：未配对 / 配对着但够不着 = 随身听自己的真实响度；
	 * 配对且连得上 = 那台方块的真实响度（音频此刻由它出声）。
	 *
	 * <p>判据是「连得上」而不是「配过对」——走远断开后音频回到耳机，
	 * 滑块必须跟着回到随身听，否则拖动只会改一台你听不到的机器。
	 */
	@Override
	protected boolean volumeTargetsBlock() {
		return ClientRadioNetwork.isWalkmanLinkedToHere();
	}

	/** 服务端返回的随身听自身状态：回填选台与音量（构造时缓存可能尚未加载）。 */
	public void applyServerState(String stationId, float volume) {
		this.applySelectedStation(stationId);
		// <b>配对连得上时不回填随身听的音量</b>：此刻滑块显示的是方块的
		// 真实响度，拿随身听的数覆盖会出现「刚配对，滑块却跳回耳机那个值」。
		if (!this.volumeTargetsBlock()) {
			this.applyVolumeValue(volume);
		} else {
			// 配对状态刚在这一包里建立：滑块要立刻改成方块的设备音量
			this.syncVolumeFromTarget();
		}
		// 配对关系可能在这一包里变了（自己点了断开 / 被别的机器接管 / 走远断连），
		// 按钮的可用状态要跟着走——否则断开成功了按钮还亮着，会让人以为没生效。
		this.refreshUnpairButton();
	}

	/** 当前玩家名；进世界前不会打开本界面，取不到时给空串兜底。 */
	private static String playerName() {
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		return client.player != null ? client.player.getName().getString() : "";
	}

	/**
	 * 选择登记到服务端的随身听条目（服务端再同步给配对的收音机）。
	 *
	 * <p>除了发给服务端，这里还要<b>立刻让本机的音频跟上</b>：
	 * <ul>
	 *   <li>已配对<b>且此刻连得上</b>：换台后马上订阅那台收音机，不等
	 *       {@code AutoSubscriber} 的 0.5 秒扫描；</li>
	 *   <li>没配对 / 配对着但够不着（走出 15 格、换了维度）：耳机戴着的话，
	 *       耳机那条个人音源要换成新频道（见 {@code HeadphoneAudio#refresh}）。</li>
	 * </ul>
	 * 「够不着」时不去订阅方块：服务端反正会回 {@code TOO_FAR} 并把本条订阅停掉，
	 * 发了只是白跑一趟、还多一条故障状态。
	 *
	 * <p>服务端 {@code subscribe()} 是幂等的：即便它已经随
	 * {@code rebuildBlock} 重建过这条订阅，这里再发一次也只是回一个 OK，
	 * 不会把正在建连的流拆掉。
	 */
	@Override
	protected void onConfirmNoBlock(String selectionId) {
		String next = selectionId == null ? "" : selectionId;
		boolean changed = !next.equals(ClientRadioNetwork.walkmanSelection());
		ClientRadioNetwork.setWalkmanStation(next);
		net.minecraft.core.BlockPos pos = ClientRadioNetwork.walkmanPairedPosHere();
		if (pos != null && ClientRadioNetwork.isWalkmanLinkedToHere()) {
			if (next.isBlank()) {
				// 空选：本机立刻停掉这条流，不等扫描把方块看空
				ClientRadioNetwork.unsubscribeAudio(pos);
				radiosmile.client.audio.ClientAudioPlayer.stop(pos);
			} else if (changed) {
				ClientRadioNetwork.subscribeAudio(pos, next);
			}
		}
		// 音频在耳机里时（没配对，或配对着但断连）：换台要立刻生效
		radiosmile.client.radio.HeadphoneAudio.refresh();
	}

	/**
	 * 音量同步：按滑块此刻绑定的对象分流。
	 *
	 * <ul>
	 *   <li><b>配对且连得上</b>：滑块=那台方块的 RealVolume，发 C2S_SET_VOLUME
	 *       （服务端对配对玩家放宽到蓝牙 15 格，见 {@code persistVolume}）；</li>
	 *   <li><b>其余</b>：滑块=随身听自己的 RealVolume，写玩家 NBT，
	 *       并立刻刷新耳机那条流的增益。</li>
	 * </ul>
	 */
	@Override
	protected void sendVolumeToServer(float volume, boolean activate) {
		if (this.volumeTargetsBlock()) {
			net.minecraft.core.BlockPos pos = this.volumeBlockPos();
			if (pos != null) {
				ClientRadioNetwork.setVolume(pos, volume, activate);
			}
			return;
		}
		ClientRadioNetwork.setWalkmanVolume(volume);
		// 耳机里放的就是随身听这条流：音量要立刻跟着走
		radiosmile.client.radio.HeadphoneAudio.refresh();
	}
}
