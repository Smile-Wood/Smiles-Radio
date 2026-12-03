package radiosmile.client.radio;

import net.minecraft.client.Minecraft;

import radiosmile.client.audio.ClientAudioPlayer;
import radiosmile.client.audio.PcmSink;
import radiosmile.item.HeadphonesItem;
import radiosmile.net.RadioNetworking;

/**
 * 耳机音频：把「随身听选的频道」当作<b>个人音源</b>播放。
 *
 * <h2>什么时候响</h2>
 * <b>戴着耳机 且 随身听没有配对</b>：此时随身听是独立的播放器，
 * 频道在玩家自己耳边响（不衰减、不参与声像）。
 * 一旦配对，音频归那台收音机（{@link #stop()} 会把耳机这条订阅退掉），
 * 玩家听到的是方块位置传来的声音——这正是「订阅转移到收音机上」。
 *
 * <h2>为什么复用收音机的订阅通道</h2>
 * 服务端/客户端整条链路（带宽协商、分包、解码器、抖动缓冲、故障显示）
 * 都是按一个坐标索引的。与其为耳机造第二套平行链路，不如给它一个
 * <b>永远不会有方块的虚拟坐标</b>（{@link RadioNetworking#HEADPHONES_POS}），
 * 让它在同一条通道上走——服务端只在这一个坐标上把「方块还在不在 / 距离够不够」
 * 换成「耳机还戴着吗 / 随身听配对了吗」，其余逻辑一行都不用改。
 *
 * <h2>刷新时机</h2>
 * {@link #refresh()} 是<b>幂等</b>的（该订就订、该停就停），所以在这些地方都调：
 * 客户端 tick（每 0.5 秒兜底，覆盖戴/摘耳机、走近走远）、
 * 收到随身听状态包（配对关系变了）、随身听界面点确认（换台要立刻响）。
 */
public final class HeadphoneAudio {
	/** 兜底检查间隔（tick）：0.5 秒，与自动订阅同一档。 */
	private static final int TICK_INTERVAL = 10;

	/**
	 * 同一频道两次订阅之间的最小间隔（毫秒）。
	 *
	 * <p>订阅可能因为服务端还没建好音源而失败，失败后要有重试；
	 * 但每 0.5 秒重发一次会形成「请求永远赶不上建连」的死循环
	 * （与 {@code AutoSubscriber} 的退避是同一个理由）。
	 */
	private static final long RETRY_INTERVAL_MS = 1500L;

	/** 当前为耳机订阅着的频道；空串 = 没有耳机订阅。 */
	private static String subscribedStation = "";

	/** 上次对耳机通道发起订阅的时刻（退避用）。 */
	private static long lastRequestAt;

	/** 同一频道连续订阅失败的次数（决定退避档位）。 */
	private static int failures;

	private static int tickCounter;

	/** 当前是否戴着降噪款（声音引擎的 mixin 会读它，必须 volatile）。 */
	private static volatile boolean noiseCancelling;

	private HeadphoneAudio() {
	}

	/** 是否戴着降噪款耳机（原版声音乘 0.3 的开关）。 */
	public static boolean noiseCancelling() {
		return noiseCancelling;
	}

	/** 每 tick 调用一次：更新降噪状态，并定期兜底刷新订阅。 */
	public static void tick(Minecraft client) {
		if (client.player == null || client.level == null) {
			noiseCancelling = false;
			// 离开世界：服务端已经清空该玩家全部订阅，这里只清本地状态
			subscribedStation = "";
			tickCounter = 0;
			return;
		}
		noiseCancelling = HeadphonesItem.isWearingNoiseCancelling(client.player);
		if (++tickCounter < TICK_INTERVAL) {
			return;
		}
		tickCounter = 0;
		refresh();
	}

	/**
	 * 按当前状态对齐耳机订阅。<b>幂等</b>，可以在任意主线程时机调用。
	 */
	public static void refresh() {
		Minecraft client = Minecraft.getInstance();
		if (client.player == null || client.level == null) {
			stop();
			return;
		}
		// 玩家在设置里关了「流式播放」：整条音频链路都不该动，耳机也一样
		if (!radiosmile.client.config.RadioClientConfig.get().enableStreaming) {
			stop();
			return;
		}
		// 没戴耳机 / 已配对 / 随身听没选台：三种情况都不该有耳机音频。
		//
		// 「已配对」判的是<b>是否存在配对关系</b>，不看那台机器在不在当前维度：
		// 配对就是「音频归那台收音机」，跨维度只是连接断了（机器待机），
		// 耳机这边也不该抢先开一份。服务端的判据与此完全一致，
		// 两边不一致会让服务端一直回 STOPPED、客户端一直重试。
		if (!HeadphonesItem.isWearing(client.player)
				|| ClientRadioNetwork.isWalkmanPaired()) {
			stop();
			return;
		}
		String station = ClientRadioNetwork.walkmanSelection();
		if (station == null || station.isBlank()) {
			stop();
			return;
		}
		long key = RadioNetworking.HEADPHONES_POS.asLong();
		// 音量跟随随身听：它在耳机里就是"这条流的音量"
		PcmSink.INSTANCE.setVolumeFor(key, ClientRadioNetwork.walkmanVolume());
		boolean sameStation = station.equals(subscribedStation);
		if (sameStation && ClientAudioPlayer.isStreaming(RadioNetworking.HEADPHONES_POS)) {
			failures = 0;
			return;
		}
		long now = System.currentTimeMillis();
		// 连不上时的退避：前两次快（0.5~1.5 秒内起播），之后放慢到 6 秒，
		// 免得一个坏掉的频道让客户端每 1.5 秒发一次订阅、服务端反复开源。
		long interval = sameStation && failures >= 2 ? RETRY_INTERVAL_MS * 4 : RETRY_INTERVAL_MS;
		if (sameStation && now - lastRequestAt < interval) {
			return;
		}
		failures = sameStation ? failures + 1 : 0;
		subscribedStation = station;
		lastRequestAt = now;
		// 固定走 S2C：耳机只有一个听众，走包通道最直接；HTTP 那条路是给
		// 「多个听众共享一路编码」设计的，为它引入虚拟坐标反而要改状态机。
		ClientRadioNetwork.subscribeAudioS2C(RadioNetworking.HEADPHONES_POS, station);
	}

	/** 停掉耳机音频并退订。没有订阅时是空操作（不会每 0.5 秒发一次退订包）。 */
	public static void stop() {
		boolean hadSubscription = !subscribedStation.isEmpty();
		subscribedStation = "";
		boolean live = ClientAudioPlayer.isStreaming(RadioNetworking.HEADPHONES_POS)
				|| ClientAudioPlayer.wantsStream(RadioNetworking.HEADPHONES_POS);
		if (!hadSubscription && !live) {
			return;
		}
		ClientRadioNetwork.unsubscribeAudio(RadioNetworking.HEADPHONES_POS);
		ClientAudioPlayer.stop(RadioNetworking.HEADPHONES_POS);
		ClientAudioPlayer.stopStreamFeed(RadioNetworking.HEADPHONES_POS);
		PcmSink.INSTANCE.clearVolumeFor(RadioNetworking.HEADPHONES_POS.asLong());
	}
}
