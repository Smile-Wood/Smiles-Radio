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
 * <b>戴着耳机 且 随身听的音频没有归到某台方块收音机</b>：此时随身听是独立的播放器，
 * 频道在玩家自己耳边响（不衰减、不参与声像）。"没有归到方块" 包含两种情形：
 * <ul>
 *   <li><b>没配对</b>——随身听本来就是播放器；</li>
 *   <li><b>配对了但够不着</b>（走出 15 格 / 换了维度 / 那台机器在待机）——
 *       配对还在（蓝牙语义：掉的是链路不是绑定），但方块那边已经空选，
 *       耳机得<b>接管</b>接着放。</li>
 * </ul>
 * 只有「配对着且真的连得上」时耳机才停播，音频走那台收音机
 * （{@link #stop()} 会把耳机这条订阅退掉），玩家听到的是方块位置传来的声音
 * ——这正是「订阅转移到收音机上」。走得回来时服务端 {@code reconnect} 恢复方块，
 * 耳机这条订阅被服务端踢掉，音频又自然交还。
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

	/** 上一次是否已经报过「耳机音量 0」，用来把日志压成每次静音一条。 */
	private static boolean mutedLogged;

	/**
	 * 上一次记录过的「耳机通道状态」。
	 *
	 * <p>耳机不出声有五六种完全不同的原因（没戴、音频归方块、没选台、音量 0、
	 * 订阅被拒、解码卡死），现场全是「耳边没声音」，靠猜只能浪费一轮反馈。
	 * 这里在状态<b>变化时</b>打一行，一行就能定位到分支——每 0.5 秒的幂等刷新
	 * 不会刷屏。
	 */
	private static String lastReason = "";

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
			trace("流式播放已在设置里关闭，耳机不动");
			stop();
			return;
		}
		// 没戴耳机 / 音频归方块收音机 / 随身听没选台：三种情况都不该有耳机音频。
		//
		// 判的是「配对的那台机器<b>此刻连得上</b>」，不是「配过对」（isWalkmanLinkedToHere）。
		// 这是修用户实测反馈的那个 bug：走出 15 格后服务端只断<b>连接</b>、
		// 配对保留（蓝牙语义），早期这里拿 isWalkmanPaired 判，于是配对状态一直为真
		// → 耳机永远停播，而方块那边已经空选待机 → 走远了就彻底没声音。
		// 现在只有真的连得上才把音频让给方块：连不上（走远 / 跨维度 / 机器待机）就耳机接管。
		//
		// 边界与服务端 canUseHeadphones 用的是同一个 15 格判据（isWalkmanLinkedToHere
		// 与服务端 reachable 一致）。两边一旦不一致，服务端会一直回 STOPPED、
		// 客户端一直退避重试，表现为「怎么都不响」。
		//
		// <b>两种情况分开记日志</b>：它们都会让耳机安静，但原因完全相反，
		// 混在一句里会让人分不清「没戴耳机」和「音频交给方块了」。
		if (!HeadphonesItem.isWearing(client.player)) {
			trace("未佩戴耳机（头部槽里不是耳机），耳机通道静默");
			stop();
			return;
		}
		if (ClientRadioNetwork.isWalkmanLinkedToHere()) {
			trace("随身听与方块收音机连得上，音频归那台机器，耳机静默");
			stop();
			return;
		}
		String station = ClientRadioNetwork.walkmanSelection();
		if (station == null || station.isBlank()) {
			trace("随身听没有选台，耳机无内容可放（先在随身听界面选一个台）");
			stop();
			return;
		}
		long key = RadioNetworking.HEADPHONES_POS.asLong();
		// 音量跟随随身听：它在耳机里就是"这条流的音量"
		PcmSink.INSTANCE.setVolumeFor(key, ClientRadioNetwork.walkmanVolume());
		// <b>音量为 0 要把话说清楚</b>：这条流会正常订阅、正常解码，
		// 只是因为增益是 0 而听起来「完全没声」——现场极容易被误判成
		// 「耳机坏了 / 订阅没建起来」。真正的静音应当是玩家在随身听界面
		// 自己拧到底，若这里看到一个意料之外的 0，先怀疑音量被别的路径写脏了
		// （历史 bug：把配对的收音机拧到待机，会连带把随身听音量写成 0）。
		debugIfMuted(ClientRadioNetwork.walkmanVolume());
		boolean sameStation = station.equals(subscribedStation);
		if (sameStation && ClientAudioPlayer.isStreaming(RadioNetworking.HEADPHONES_POS)) {
			failures = 0;
			trace("耳机正在播放 " + station + "（音量 " + ClientRadioNetwork.walkmanVolume() + "）");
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
		if (!sameStation) {
			// 换了一条耳机流：留一行。三种起点（未配对 / 断连接管 / Magiclink 搬家）
			// 表现都是「耳边开始响」，日志里能直接看出是不是走到了耳机这条分支。
			// 属诊断：正常运行时是 DEBUG，调试器下才升到控制台。
			radiosmile.SmileSRadio.debug(
					"耳机开始接收 {}（{}，音量 {}）",
					station,
					ClientRadioNetwork.isWalkmanPaired() ? "已配对但够不着，耳机接管" : "未配对，耳机独立播放",
					ClientRadioNetwork.walkmanVolume());
		}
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
		mutedLogged = false;
	}

	/**
	 * 耳机音量是 0 时记一条（每次进入静音状态只打一次）。
	 *
	 * <p>这条只在「真的戴上了耳机、真的有频道、真的该出声」时才会走到，
	 * 而音量 0 的表现与「订阅没建起来」完全一样：都没声。没有这条，
	 * 排查只能靠猜——历史上它确实被误判成过链路问题。
	 *
	 * <p>属诊断信息，走 {@link radiosmile.SmileSRadio#debug}：正常玩家看不到，
	 * 调试器下（或 {@code -Dradiosmile.debug=true}）才升到控制台。
	 */
	private static void debugIfMuted(float volume) {
		boolean muted = volume <= 0.001F;
		if (muted == mutedLogged) {
			return;
		}
		mutedLogged = muted;
		if (muted) {
			radiosmile.SmileSRadio.debug(
					"耳机音量被设为 0：订阅与解码都正常，只是增益为 0（听不到声）。"
							+ "要恢复请在随身听界面把音量拧起来");
		}
	}

	/** 耳机通道的状态变化记一行（相同状态不重复打）。属诊断，默认是 DEBUG。 */
	private static void trace(String reason) {
		if (reason.equals(lastReason)) {
			return;
		}
		lastReason = reason;
		radiosmile.SmileSRadio.debug("[耳机] {}", reason);
	}
}
