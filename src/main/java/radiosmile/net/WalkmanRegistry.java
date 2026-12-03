package radiosmile.net;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;

import radiosmile.SmileSRadio;
import radiosmile.block.entity.RadioBlockEntity;
import radiosmile.radio.RadioStation;
import radiosmile.radio.RadioStationRegistry;

/**
 * 随身听登记（服务端）。
 *
 * <h2>存储模型：两端各记一半</h2>
 * 配对关系<b>不是内存表</b>，而是写进真正拥有它的一方：
 * <ul>
 *   <li><b>玩家 NBT</b>（根标签 {@value #TAG_ROOT}）保存随身听自己的状态：
 *       {@code Pos}（已配对的收音机坐标，<b>缺失 = 未绑定</b>）、
 *       {@code Station}（当前选台）、{@code Volume}；</li>
 *   <li><b>方块 NBT</b>（{@code walkman_owner}）保存占用者的玩家 UUID。</li>
 * </ul>
 * 这样配对关系跟着玩家存档走、跟着方块存档走，服务端重启与玩家重连都不会丢；
 * 方块实体本来就会把 NBT 同步给客户端，界面<b>不需要任何额外的状态推送包</b>
 * ——它直接读方块上的 owner 就知道这台机器归谁。
 *
 * <p>{@link #STATES} 只是玩家 NBT 的<b>运行时副本</b>（避免每次操作都去翻
 * 玩家存档），由 {@code ServerPlayerWalkmanMixin} 在存/读档时同步：
 * 读档填充、存档写回。
 *
 * <h2>断开规则</h2>
 * <p>配对（bond）与连接（connection）是两层：<b>断开连接不等于解除配对</b>。
 * 断开后收音机进入「等待连接」的待机状态（保持空选、owner 不动），
 * 玩家回到范围内会自动切回去。
 * <ul>
 *   <li><b>在收音机上换台</b> → 解除配对（设备被本地接管），<b>不空选</b>：
 *       那次操作本身就是玩家意图，清理会把它抹掉；</li>
 *   <li><b>在收音机上只调音量</b> → <b>不解配</b>：音量只是两端对齐，
 *       顺手把新音量同步回随身听（下次打开随身听看到的就是它）；</li>
 *   <li><b>超出 {@value #PAIR_RANGE_S} 格</b>（仿蓝牙）→ 只断连接，收音机<b>空选</b>；</li>
 *   <li><b>玩家下线</b> → 只断连接，收音机复位成<b>待机</b>（空选、owner 保留），
 *       玩家重新上线回到范围内自动重连并切回去；</li>
 *   <li><b>方块消失 / 被他人接管</b> → 解除配对，只清玩家绑定，不动世界。</li>
 * </ul>
 *
 * <h2>线程纪律</h2>
 * 除 {@link #sweep()} 以外的方法都在服务端主线程调用（网络处理器经
 * {@code server.execute} 进来）。{@code sweep()} 跑在推送线程，只做只读判定，
 * 任何写操作都 {@code server.execute} 回主线程，并在主线程<b>重新校验</b>
 * 一次状态——判定与执行之间玩家可能已经重新配对。
 */
public final class WalkmanRegistry {
	/** 连接距离（格）：仿蓝牙日常最大连接距离。 */
	public static final double PAIR_RANGE = 15.0;
	/** 仅用于文本展示的整数格数。 */
	public static final String PAIR_RANGE_S = "15";

	/** 玩家 NBT 上的随身听根标签。 */
	public static final String TAG_ROOT = "Walkman";
	private static final String TAG_POS = "Pos";
	/** 配对方块所在维度（{@code ResourceLocation} 字符串）。旧存档没有这个键。 */
	private static final String TAG_DIMENSION = "Dimension";
	private static final String TAG_STATION = "Station";
	private static final String TAG_VOLUME = "Volume";
	/**
	 * 随身听<b>最后一次非 0 的</b>设备音量（{@code Volume} 可能与它不同）。
	 *
	 * <p>手动待机会把 {@code Volume} 写成 0（滑块拖到底 = 耳机待机），
	 * 但玩家真正设定过的位置要留着：重新打开界面、或者换台 / 配对这类
	 * 「程序主动把电台激活起来」的动作，默认该回到待机之前的音量。
	 * 只在界面被打开且当时音量不为 0 时刷新。
	 */
	private static final String TAG_LAST_VOLUME = "LastVolume";
	/** 随身听是否为「玩家手动静音」（见 {@link State#userMuted}）。 */
	private static final String TAG_USER_MUTED = "Muted";

	/**
	 * 随身听的持久化状态（玩家 NBT 的内存副本）。
	 *
	 * <p>字段按蓝牙的两层语义分开：
	 * <ul>
	 *   <li>{@link #pos} = <b>配对（bond）</b>：写进两端 NBT，重启/重连都在；</li>
	 *   <li>{@link #connected} = <b>连接（connection）</b>：纯运行时，
	 *       超距断开、回来自动重连，不影响配对。</li>
	 * </ul>
	 * 字段被巡检线程读、主线程写，必须 {@code volatile}。
	 */
	private static final class State {
		/** 已配对的收音机坐标；{@code null} = 未绑定。 */
		volatile BlockPos pos;
		/**
		 * 配对方块所在维度（{@code "minecraft:overworld"} 这种 id）。
		 *
		 * <p><b>必须记</b>：方块坐标只在维度内唯一，而玩家会跨维度走动。
		 * 没有它就无法区分「方块被拆了」和「玩家正在别的维度」——前者要解除配对，
		 * 后者只该断开连接（待机），回到这个维度时还要自动接上。
		 * 空串 = 旧存档没记过，按玩家当前维度处理。
		 */
		volatile String dimension = "";
		/** 当前选台（空串 = 未选择）。 */
		volatile String station = "";
		/** 随身听自己的设备音量（真实响度）：未配对时就是耳机那条流的增益。 */
		volatile float volume = 1.0F;
		/** 最后一次非 0 的随身听音量（手动待机前的值，唤醒时回到它）。 */
		volatile float lastVolume = 1.0F;
		/**
		 * 玩家<b>手动</b>把随身听音量拧到了 0（手动待机）。
		 *
		 * <p>音量 0 有两种来源，含义完全相反：
		 * <ul>
		 *   <li><b>程序静音</b>（在收音机上换台时顺手让随身听闭嘴）——玩家只是
		 *       换了个台，接着在随身听里选台就是「我要听」，该自动恢复；</li>
		 *   <li><b>手动待机</b>（玩家自己把滑块拖到底）——他的意思就是「别响」，
		 *       选台也不该把它拉起来。<b>实测 bug：关掉声音再选一个台，耳机立刻又响。</b></li>
		 * </ul>
		 * 这个标记把两者分开，随玩家 NBT 存：重进世界后「我关过它」依然成立。
		 */
		volatile boolean userMuted;
		/** 连接是否建立（超距为 {@code false}，但配对仍保留）。 */
		volatile boolean connected = true;
	}

	private static final Map<UUID, State> STATES = new ConcurrentHashMap<>();

	/** 巡检需要玩家列表；由主类在服务端启动/停止时设置。 */
	private static volatile MinecraftServer server;

	private WalkmanRegistry() {
	}

	public static void setServer(MinecraftServer instance) {
		server = instance;
	}

	// ---------------------------------------------------------------- NBT 读写

	/** 读档（由 mixin 在 {@code ServerPlayer#readAdditionalSaveData} 尾部调用）。 */
	public static void readPlayerTag(ServerPlayer player, CompoundTag tag) {
		if (player == null) {
			return;
		}
		if (!tag.contains(TAG_ROOT)) {
			STATES.remove(player.getUUID());
			return;
		}
		CompoundTag root = tag.getCompound(TAG_ROOT);
		State state = new State();
		state.station = root.getString(TAG_STATION);
		state.volume = root.contains(TAG_VOLUME) ? root.getFloat(TAG_VOLUME) : 1.0F;
		state.lastVolume = root.contains(TAG_LAST_VOLUME) ? root.getFloat(TAG_LAST_VOLUME)
				: (state.volume > 0.001F ? state.volume : 1.0F);
		state.userMuted = root.getBoolean(TAG_USER_MUTED);
		if (root.contains(TAG_POS)) {
			int[] xyz = root.getIntArray(TAG_POS);
			if (xyz.length == 3) {
				state.pos = new BlockPos(xyz[0], xyz[1], xyz[2]);
				state.dimension = root.contains(TAG_DIMENSION) ? root.getString(TAG_DIMENSION) : "";
				// 刚读档 = 连接还没建立：上次下线已经把收音机复位成待机了，
				// 必须由上线后的重连把它切回去，不能默认「已连接」跳过同步。
				state.connected = false;
			}
		}
		// <b>旧存档里「已配对却音量为 0」是脏数据</b>：早前「把配对的收音机拧到待机」
		// 会顺手把随身听的音量也写成 0，而那个值是耳机那条流的增益——读回来就是
		// 「耳机永远没声，怎么配对/走远/拆方块都不响」。待机是方块的瞬时状态，
		// 不该跟着存档走，所以复原成满音量。
		//
		// <b>未配对时的 0 要留着</b>：那是「在收音机上换台」时的自动静音
		// （见 {@link #onManualStation}），是玩家上一次操作的正常结果。
		// 无差别复原会让换台之后的耳机在重启时又响起来。
		//
		// <b>玩家手动静音（{@code userMuted}）的 0 更不能复原</b>：那是他明确关掉的。
		if (state.volume <= 0.001F && state.pos != null && !state.userMuted) {
			SmileSRadio.debug("玩家 {} 的随身听音量存档为 0 且仍在配对（旧版待机连带写入），已复原为 {}",
					player.getName().getString(), state.lastVolume);
			state.volume = state.lastVolume > 0.001F ? state.lastVolume : 1.0F;
		}
		STATES.put(player.getUUID(), state);
	}

	/** 存档（由 mixin 在 {@code ServerPlayer#addAdditionalSaveData} 尾部调用）。 */
	public static void writePlayerTag(ServerPlayer player, CompoundTag tag) {
		if (player == null) {
			return;
		}
		State state = STATES.get(player.getUUID());
		if (state == null || (state.pos == null && state.station.isBlank())) {
			// 什么都没选、也没配对：不写这个标签，避免存档里堆空壳
			tag.remove(TAG_ROOT);
			return;
		}
		CompoundTag root = new CompoundTag();
		if (state.pos != null) {
			root.putIntArray(TAG_POS,
					new int[]{state.pos.getX(), state.pos.getY(), state.pos.getZ()});
			if (state.dimension != null && !state.dimension.isBlank()) {
				root.putString(TAG_DIMENSION, state.dimension);
			}
		}
		if (!state.station.isBlank()) {
			root.putString(TAG_STATION, state.station);
		}
		root.putFloat(TAG_VOLUME, state.volume);
		root.putFloat(TAG_LAST_VOLUME, state.lastVolume);
		if (state.userMuted) {
			root.putBoolean(TAG_USER_MUTED, true);
		}
		tag.put(TAG_ROOT, root);
	}

	// ---------------------------------------------------------------- 操作入口

	/**
	 * 回随身听自身状态（选台 + 音量 + <b>配对方块</b>）。主线程调用。
	 *
	 * <p>随身听的选择存在玩家 NBT 里，客户端进世界时一无所知：
	 * <b>进世界时就响应客户端的查询</b>（头戴耳机等「不需要打开界面」的
	 * 功能也依赖这两个值），打开界面时再对齐一次。
	 *
	 * <p><b>配对关系也在这里下发</b>（末尾追加的 {@code pos + dimension}）：
	 * 界面据此判断「这台机器是不是我的随身听配对的」。早期它直接读方块的
	 * {@code walkman_owner}，一旦方块上留下一条孤儿 owner（服务端曾经误判
	 * 「方块已失效」而未清方块标记），按钮就会永久灰掉、点不动——
	 * 走服务端权威状态就不会被方块上的脏数据困住。
	 * 追加在既有字段之后、客户端按「还有没有可读字节」判断，
	 * 因此新客户端连旧服务端仍然正常（退化为读 owner）。
	 */
	public static void queryState(ServerPlayer player) {
		if (player == null || player.hasDisconnected()) {
			return;
		}
		if (!net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
				.canSend(player, RadioNetworking.S2C_WALKMAN_STATE)) {
			return;
		}
		State state = stateOf(player);
		net.minecraft.network.FriendlyByteBuf buf =
				new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeUtf(state.station);
		buf.writeFloat(state.volume);
		BlockPos pos = state.pos;
		buf.writeBlockPos(pos == null ? BlockPos.ZERO : pos);
		buf.writeUtf(state.dimension == null ? "" : state.dimension);
		// <b>{@code lastVolume} 不下发</b>：它是服务端「唤醒手动待机的设备」时
		// 自己用的，界面看到的是真实设备音量（0 就是 0）。
		net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
				.send(player, RadioNetworking.S2C_WALKMAN_STATE, buf);
	}

	/**
	 * 随身听界面被打开：把<b>此刻的音量</b>记成随身听的 {@code LastVolume}。主线程调用。
	 *
	 * <p>这是 {@code LastVolume} 唯一的刷新点，并且<b>只在当前音量不为 0 时记</b>：
	 * 0 是待机瞬态（玩家刚把滑块拖到底、换台时自动闭嘴），把它当成
	 * 「玩家设定的响度」会让下次唤醒彻底没声。
	 *
	 * <p>不在每次拖动时记：拖动过程必然经过 0，而玩家要的语义是
	 * 「我打开界面时它是多响」——那才是待机之前的音量。
	 */
	public static void noteUiOpened(ServerPlayer player) {
		if (player == null) {
			return;
		}
		State state = STATES.get(player.getUUID());
		if (state == null || state.volume <= 0.001F) {
			return;
		}
		if (Math.abs(state.lastVolume - state.volume) < 0.001F) {
			return;
		}
		state.lastVolume = state.volume;
		SmileSRadio.debug("玩家 {} 打开随身听界面，待机前的音量记为 {}",
				player.getName().getString(), state.lastVolume);
	}

	/**
	 * 该玩家的随身听是否<b>已配对</b>某台收音机（不论此刻连不连得上）。
	 *
	 * <p>这是「配对（bond）」那一层：走远了、换了维度、下线过，绑定的坐标都还在。
	 * 想知道「音频这会儿该归谁」，用 {@link #isLinkActive}。
	 */
	public static boolean isPaired(ServerPlayer player) {
		if (player == null) {
			return false;
		}
		State state = STATES.get(player.getUUID());
		return state != null && state.pos != null;
	}

	/**
	 * 该玩家的随身听<b>此刻连得上</b>那台配对的收音机吗（配对 + 同维度 + {@value #PAIR_RANGE_S} 格内）。
	 *
	 * <p>这是「连接（connection）」那一层，与 {@link #isPaired} 一起构成蓝牙的两层语义：
	 * 走远 / 跨维度只断连接、不解配对，所以会出现「配对着、但连不上」的中间态。
	 *
	 * <p>耳机（{@code AudioStreamManager#canUseHeadphones}）用它决定音频归谁：
	 * <ul>
	 *   <li>未配对 → 耳机播（随身听就是播放器）；</li>
	 *   <li>配对着且连得上 → 耳机停，音频走那台收音机；</li>
	 *   <li><b>配对着但连不上</b> → 耳机<b>接管</b>（方块那边已空选待机，
	 *       耳机不接过来玩家就彻底没声音了）。</li>
	 * </ul>
	 *
	 * <p><b>为什么不直接读 {@link State#connected}</b>：那个字段由 {@link #sweep()}
	 * 维护（约 2 秒一轮），读它会滞后最多 2 秒。而耳机每 0.5 秒就要判一次，
	 * 滞后会表现成「已经走出老远了耳机还没接上」。这里改成用当前位置<b>现算</b>
	 * ——{@link #reachable} 只读玩家坐标和登记的维度，不碰世界，主线程与推送线程都能调。
	 */
	public static boolean isLinkActive(ServerPlayer player) {
		if (player == null) {
			return false;
		}
		State state = STATES.get(player.getUUID());
		return state != null && state.pos != null && reachable(player, state);
	}

	/** 更新随身听选择的频道，并即时同步给已配对的收音机。主线程调用。 */
	public static void setSelection(ServerPlayer player, String stationId) {
		State state = stateOf(player);
		String selection = stationId == null ? "" : stationId;
		// <b>选台 = 我要听</b>：静音（0）只该是「换台时自动闭嘴」的临时状态，
		// 选完台还留着 0 会变成「选了但没声音」，玩家又得去找旋钮。
		// 有配对时声音归方块，这里不动；只有耳机接管（未配对）时才补回音量。
		// <b>但玩家手动静音的（{@link State#userMuted}）不在此列</b>：
		// 他刚刚把滑块拖到底，选个台就把声音拉起来 = 「我关了它自己又响」。
		boolean unmute = !selection.isBlank() && state.volume <= 0.001F
				&& !isLinkActive(player) && !state.userMuted;
		if (unmute) {
			// 回到<b>待机之前</b>的音量，而不是无脑 1.0：
			// 「我上次拖到的位置」比「满音量炸一下」更符合预期。
			state.volume = state.lastVolume > 0.001F ? state.lastVolume : 1.0F;
			queryState(player);
		}
		if (selection.equals(state.station)) {
			return;
		}
		state.station = selection;
		applyStation(player, state);
	}

	/**
	 * 随身听界面拖滑块。主线程调用。
	 *
	 * <p><b>滑块绑的是「谁的真实响度」</b>（与界面上的判据
	 * {@code RadioScreen#volumeTargetsBlock} 一一对应）：
	 * <ul>
	 *   <li><b>配对且连得上</b>：声音由那台方块出，滑块就是那台机器的<b>设备音量</b>
	 *       （{@code RealVolume}），这里写给它，玩家听到的立刻跟着变；
	 *       随身听自己的设备音量<b>不动</b>——断开之后要回到连接前那个位置；</li>
	 *   <li><b>没配对 / 配对着但够不着</b>：音频归耳机，滑块就是随身听自己的设备音量
	 *       （耳机那条流的增益）。</li>
	 * </ul>
	 */
	public static void setVolume(ServerPlayer player, float volume) {
		State state = stateOf(player);
		float clamped = Math.max(0.0F, Math.min(1.0F, volume));
		if (state.pos != null && reachable(player, state)) {
			// 配对连得上时滑块写的是<b>方块</b>的音量（耳机不出声），
			// 随身听自己的音量与「是否手动静音」都不动：断开后耳机回到连接前的值。
			applyVolumeToBlock(player, state, clamped);
			return;
		}
		// 耳机这条流自己的增益：0 = 玩家手动待机
		state.volume = clamped;
		state.userMuted = clamped <= 0.001F;
	}

	/**
	 * 与某台收音机配对：写两端 NBT，并立即把随身听的选台同步过去。主线程调用。
	 *
	 * <p>校验顺序刻意是「先方块、后距离」：两种失败给不同提示，
	 * 玩家一眼分清是走远了还是点错了方块。
	 *
	 * @return 是否配对成功
	 */
	public static boolean pair(ServerPlayer player, BlockPos pos) {
		if (player == null || pos == null) {
			return false;
		}
		if (!(player.level().getBlockEntity(pos) instanceof RadioBlockEntity)) {
			hud(player, HudIcon.NONE, red("msg.radio-smile.walkman.no_radio"));
			return false;
		}
		if (!withinRange(player, pos)) {
			hud(player, HudIcon.NONE, red("msg.radio-smile.walkman.far"));
			return false;
		}
		State state = stateOf(player);
		String myId = player.getUUID().toString();
		// 换绑：先把旧方块上的 owner 清掉，否则旧机器会一直显示"已配对"
		if (state.pos != null && !state.pos.equals(pos)) {
			releaseBlock(player, state, state.pos, true);
		}
		// 接管：这台机器如果被别人的随身听占着，把对方的玩家侧绑定清掉
		if (player.level().getBlockEntity(pos) instanceof RadioBlockEntity be) {
			String owner = be.getWalkmanOwner();
			if (!owner.isBlank() && !owner.equals(myId)) {
				releasePlayerByOwner(player.getServer(), owner, pos, player.level().dimension());
			}
			be.setWalkmanOwner(myId);
		}
		state.pos = pos.immutable();
		state.dimension = dimensionOf(player);
		state.connected = true;
		SmileSRadio.LOGGER.info("玩家 {} 的随身听已配对收音机 @{}",
				player.getName().getString(), pos);
		// 「已连接到 X」由客户端的连接状态差分产生（WalkmanHud），
		// 服务端不再发一份——否则同一句话会弹两遍。
		// <b>随身听还没有选台时，配对要「接手」机器正在放的那一档。</b>
		//
		// 配对动作的直觉是「把这台机器交给我」，而不是「把我这台（空的）机器
		// 写上去」。早前无条件把随身听的选择同步过去，于是：
		//   - 随身听没选台 → 刚配上的机器被清成空选，反而停播；
		//   - 玩家接着走远 / 拆掉方块，耳机要接管时手里一个台都没有 → 彻底没声
		//     （用户实测：「耳机没有声音，必须配对收音机才有声音」，超距离、
		//     打掉方块也一样——那三条路径全都依赖随身听自己记着频道）。
		// 现在只在随身听为空时单向接过来；玩家在随身听界面选了别的台，仍以它为准。
		if (state.station.isBlank()
				&& player.level().getBlockEntity(pos) instanceof RadioBlockEntity be
				&& be.getStation() != null && !be.getStation().isBlank()) {
			String inherited = be.getStation();
			if (findStation(inherited) != null) {
				state.station = inherited;
				SmileSRadio.debug("配对时随身听没有选台，接手收音机 @{} 正在放的频道 {}",
						pos, inherited);
			}
		}
		// <b>机器在待机（volume 0）就先唤醒到「待机前的音量」。</b>
		// 待机是瞬态（手动把滑块拖到底 / Magiclink / 换台后会临时闭嘴），
		// 玩家真正设定的位置在 {@code LastVolume} 里；配对 = 借这台机器的喇叭，
		// 不该借到一台一声不响的机器上。
		//
		// 这里是「程序主动激活电台」的典型场景，所以取 {@link RadioBlockEntity#resumeVolume()}
		// 而不是 {@code RealVolume}——后者已经被那次手动待机写成 0 了。
		// 醒来时把 RealVolume 一起落回去，界面上的滑块才不会「显示 0% 却在响」。
		//
		// 顺序放在 {@code applyStation} 之前：那一步会重建订阅，而「静音方块」
		// 会被 {@code subscribe()} 直接拒收。先唤醒才能让频道一写进去就有流可推。
		if (player.level().getBlockEntity(pos) instanceof RadioBlockEntity be
				&& be.getVolume() <= 0.001F) {
			float resume = be.resumeVolume();
			be.setRealVolume(resume);
			be.setVolume(resume);
			SmileSRadio.debug("配对时收音机 @{} 处于待机，已唤醒到待机前的音量 {}", pos, resume);
		}
		// 配对即同步一次频道：之后音量归方块，滑块绑的也是方块自己的设备音量，
		// 随身听的设备音量原地保留（断开后耳机回到它）。
		applyStation(player, state);
		// 回推配对状态：界面据此把按钮置灰、标题加上归属
		queryState(player);
		return true;
	}

	/**
	 * 玩家在<b>随身听界面</b>上主动点「断开连接」。
	 *
	 * <p>与 {@link #onManualStation} 的分工：那一个是「在收音机上换台」带来的
	 * <b>副作用</b>（换台 = 接管这台机器，所以配对必须断），必须先有换台动作；
	 * 这里则是玩家<b>就是要断开</b>，不需要任何别的理由。
	 *
	 * <p><b>收音机同时进入待机（空选静音）</b>——与走远自动断开、下线是同一个收尾。
	 * 早期这里刻意不清频道（「这台不归我管了，不是把它关掉」），在当时是对的：
	 * 那时随身听自己不出声，清了频道玩家身边就彻底静了。但现在耳机接手了：
	 * 断开后音频本来就该回到耳机里，方块再继续放就变成「耳边和机器各响一遍」，
	 * 而且玩家刚把随身听从这台机器上摘下来，机器却还替他放着同一首歌，很怪。
	 *
	 * <p>幂等：本来就没配对时只回推一次状态（让界面按钮置灰），不做任何事。
	 */
	public static void disconnect(ServerPlayer player) {
		if (player == null) {
			return;
		}
		State state = STATES.get(player.getUUID());
		if (state == null || state.pos == null) {
			queryState(player);
			return;
		}
		BlockPos pos = state.pos;
		// alsoEmptyChannel = true：机器回到待机，与自动断开一致
		releaseBlock(player, state, pos, true);
		state.pos = null;
		state.connected = true;
		state.dimension = "";
		SmileSRadio.LOGGER.info("玩家 {} 主动断开了随身听与收音机 @{} 的配对（机器回到待机）",
				player.getName().getString(), pos);
		hud(player, HudIcon.NONE, Component.translatable("msg.radio-smile.walkman.unpaired_by_player"));
		queryState(player);
	}

	/**
	 * 收音机界面上的「Magiclink」：把<b>界面里选好的那个频道</b>
	 * 复制进随身听；要不要顺手让机器静音，看这台机器归谁。
	 *
	 * <p>与 {@link #pair} 的区别：配对是「随身听借用这台机器的喇叭」，
	 * 机器替随身听出声；Magiclink 是「把节目复制一份带走」。
	 *
	 * <p><b>频道以玩家在界面上选的那一项为准</b>（{@code stationId}）：
	 * 点列表里的台就已经算选好了，不必先按确定——按确定是「把这台机器换成那个台」，
	 * Magiclink 是「把那个台塞给随身听」。早前这里读方块 NBT，于是
	 * 「切到 B 台没按确定，Magiclink 搬走的却是 A 台」，界面与听感对不上。
	 * {@code stationId} 为空时回落到方块自己记着的频道（旧客户端 / 无选择）。
	 *
	 * <p><b>音量取随身听自己的「最后一次非零」，不抄方块的</b>：滑块绑的永远是
	 * 「谁在真实出声」。早期这里把方块的设备音量写给随身听，于是「我明明把随身听
	 * 关了，Magiclink 一下它又按机器的音量响起来」。现在的行为是：
	 * 复制频道 → 若随身听正处于关闭状态，用 {@code LastVolume}（关掉之前的音量）
	 * 激活起来；正在播则原样不动。
	 *
	 * <h2>三种归属，三种收尾</h2>
	 * <ul>
	 *   <li><b>无人配对</b> → 复制频道，<b>机器静音待机</b>。
	 *       这既是「默认点一下就是静音」，也避免同一档节目在机器和耳机各响一遍；</li>
	 *   <li><b>配对的是我</b> → 复制频道，<b>机器静音待机并解绑</b>。
	 *       解绑是必须的：耳机判定「配对且连得上就把音频让给方块」
	 *       （{@link #isLinkActive}），留着配对会让耳机继续哑着，等于白搬；</li>
	 *   <li><b>配对的是别人</b> → <b>只复制，不动那台机器</b>（不静音、不解绑）。
	 *       那是别人的播放，任何人都不该因为自己按了一下按钮就把别人掐掉。</li>
	 * </ul>
	 *
	 * <p>取值的时机在解绑<b>之前</b>。
	 *
	 * @param stationId 界面当前高亮的频道；空串 = 没有可搬的节目
	 * @return 是否执行成功（失败时已经给玩家发了提示）
	 */
	public static boolean magicLink(ServerPlayer player, BlockPos pos, String stationId) {
		if (player == null || pos == null) {
			return false;
		}
		if (!(player.level().getBlockEntity(pos) instanceof RadioBlockEntity be)) {
			hud(player, HudIcon.NONE, red("msg.radio-smile.walkman.no_radio"));
			return false;
		}
		if (!withinRange(player, pos)) {
			hud(player, HudIcon.NONE, red("msg.radio-smile.walkman.far"));
			return false;
		}
		// 界面选的那一项优先；没给（旧客户端）才看机器存着的。
		String station = stationId == null ? "" : stationId;
		if (station.isBlank()) {
			station = be.getStation();
		}
		if (station == null || station.isBlank()) {
			// 界面没选中、机器也空着：没有可搬的东西
			hud(player, HudIcon.NONE, red("msg.radio-smile.walkman.magiclink_empty"));
			return false;
		}
		String owner = be.getWalkmanOwner();
		String myId = player.getUUID().toString();
		boolean ownedByMe = !owner.isBlank() && owner.equals(myId);
		// 无人配对 → 复制完顺手静音；配对的是我 → 同样静音（机器该让位给耳机）；
		// 配对的是别人 → 只复制。
		boolean shouldSilence = owner.isBlank() || ownedByMe;

		State state = stateOf(player);
		if (state.pos != null) {
			// 先把旧的绑定解掉（可能正是这台，也可能是别的机器）：
			// 音频要跟着人走，配对留着会让耳机继续哑着。
			// <b>不空选</b>：频道留在机器上——那台机器接下来是「待机」不是「清台」，
			// 玩家回来把旋钮拧起来就能接着听同一档节目。
			BlockPos previous = state.pos;
			RadioBlockEntity previousBe = blockEntityAt(player, state, previous);
			releaseBlock(player, state, previous, false);
			// 旧机器（通常是另一台）也要停下来，否则就是「耳边和机器各响一遍」。
			// 停的方式与新语义一致：只关音量，频道留着待机。
			if (previousBe != null && previousBe.getVolume() > 0.0F) {
				previousBe.setVolume(0.0F);
				AudioStreamManager.muteBlock(previous);
			}
		}
		state.pos = null;
		state.connected = true;
		state.dimension = "";
		state.station = station;
		// <b>复制完就激活</b>：只在它当前是关闭状态（音量 0）时把音量拉起来，
		// 取「最后一次非零」（{@code lastVolume}）——也就是被关掉之前的那个位置；
		// 正在播的话不动，别把玩家刚调好的音量又改一遍。
		//
		// <b>不取这台方块的 {@code RealVolume}</b>：滑块绑的永远是「谁在出声」，
		// 机器的响度属于那台机器。早期照搬，于是「我明明把随身听关了，
		// magiclink 一下它又按机器的音量响起来」。
		//
		// 手动关掉的（{@code userMuted}）也一并激活：Magiclink 是「把这个台带走
		// 并开始听」，是玩家的明确动作，不是选台时的自动恢复。
		if (state.volume <= 0.001F) {
			state.volume = state.lastVolume > 0.001F ? state.lastVolume : 1.0F;
			state.userMuted = false;
		}

		// 静音 = 只把音量关到 0。
		//
		// 音量 0 在新语义下就等于待机：服务端拆掉这台机器的全部订阅
		// （{@link AudioStreamManager#muteBlock}），不再读流发包；
		// 客户端扫描到 0 会主动退订，外显屏也直接熄掉
		// （见 RadioBlockEntityRenderer）。频道与配对记录一概保留——
		// 它既不需要「清台」来静音，也不该因为复制走一份节目就丢掉自己的频道。
		if (shouldSilence) {
			be.setVolume(0.0F);
			AudioStreamManager.muteBlock(pos);
		}
		if (ownedByMe) {
			// 机器归我的随身听：解绑，音频交回耳机。
			// （上面的 state.pos 分支通常已经摘过，这里覆盖 state 与方块不一致的情况。）
			be.setWalkmanOwner("");
		}
		SmileSRadio.LOGGER.info("玩家 {} 对收音机 @{} 执行 Magiclink：频道 {} 复制到随身听（音量保持 {}），{}",
				player.getName().getString(), pos, station, state.volume,
				shouldSilence ? (owner.isBlank() ? "机器无人配对，已静音待机" : "机器归本人，已静音待机并解绑")
						: "机器归他人随身听，只复制不打扰");
		// 复制了几份「配置」：现在一次只搬这台机器自己的那一份，
		// 文案里仍带计数——以后支持多份（多台机器 / 多套预置）时不用再改格式。
		// 不再带方块名（用户要求）：一条通道只搬这一台，名字反而是噪音。
		int copied = 1;
		hud(player, HudIcon.NONE,
				Component.translatable("hud.radio-smile.magiclink", copied));
		// 回推：界面据此把配对按钮恢复、耳机那边拿到新频道立刻起播
		queryState(player);
		return true;
	}

	/**
	 * 玩家在<b>收音机界面</b>上换台。
	 *
	 * <p>换台意味着「玩家接管了这台收音机」，与蓝牙音箱被直接拧旋钮
	 * 会断开手机连接是同一件事：随身听<b>解除配对</b>，此后在随身听里的
	 * 改动不再同步到这台机器。
	 *
	 * <p><b>不空选</b>：刚刚这次换台本身就是玩家的意图，任何清理都会把它抹掉。
	 * 频道没变（同一台的确认、或本来就是空选再清一次）什么都不做。
	 *
	 * @param stationId 玩家新选的频道；空串 = 空选
	 */
	public static void onManualStation(ServerPlayer player, BlockPos pos, String stationId) {
		if (player == null || pos == null) {
			return;
		}
		State state = STATES.get(player.getUUID());
		if (state == null || state.pos == null || !state.pos.equals(pos)) {
			// 没配对，或者配的是另一台：这次操作与随身听无关
			return;
		}
		RadioBlockEntity be = blockEntityAt(player, state, pos);
		if (be == null) {
			return;
		}
		String next = stationId == null ? "" : stationId;
		if (next.equals(be.getStation())) {
			// 没换台：不动配对（否则点开界面确认一下就把配对弄丢了）
			return;
		}
		releaseBlock(player, state, pos, false);
		state.pos = null;
		state.connected = true;
		state.dimension = "";
		// <b>解绑同时把随身听音量归零。</b>
		// 换台之后这台机器归玩家手动接管，声音由它出；而随身听里还记着
		// 上一档频道，解绑会让耳机判定「连不上」而立刻接管那一档——
		// 于是耳边响旧台、方块放新台，两个声音叠在一起（用户实测：
		// 「收音机换台，随身听也该跟着闭嘴」）。
		// 归零而不是清空频道：随身听自己的内容留着，玩家想听就把音量拧起来。
		// <b>先把「被自动关掉之前」的音量记下来</b>：Magiclink 激活它、
		// 或者读档复位时，要回到的是这个位置，而不是某个更早的值。
		// <b>这不是「玩家手动静音」</b>：只是换台的附带效果，所以清掉标记——
		// 之后在随身听里选台，仍然按「我要听」自动恢复音量。
		if (state.volume > 0.001F) {
			state.lastVolume = state.volume;
		}
		state.volume = 0.0F;
		state.userMuted = false;
		SmileSRadio.LOGGER.info("玩家 {} 在收音机 @{} 上换台，随身听配对已断开且音量归零",
				player.getName().getString(), pos);
		hud(player, HudIcon.NONE, Component.translatable("msg.radio-smile.walkman.unpaired_manual"));
		// 回推：界面把按钮恢复成「配对随身听」、去掉标题后缀
		queryState(player);
	}

	/**
	 * 玩家在<b>收音机界面</b>上只调了音量——<b>故意什么都不做</b>。
	 *
	 * <p>滑块现在绑的是「各自主人的真实响度」（{@code RealVolume}）：
	 * 方块界面永远绑方块，随身听界面配对时也绑方块、未配对才绑自己。
	 * 因此这里再去改随身听的设备音量就是错的——那会把「断开后回到连接前
	 * 的音量」覆盖成当前这台机器的值，正是双字段拆分要解决的问题。
	 *
	 * <p>方法保留为空实现：想让旧客户端（仍会发这条包）也安全，
	 * 只是不再产生任何副作用。
	 */
	public static void onManualVolume(ServerPlayer player, BlockPos pos, float volume) {
		// 无副作用（见方法注释）
	}

	/**
	 * 玩家下线：<b>断开连接，收音机复位成待机</b>，配对保留。
	 *
	 * <p>这正是蓝牙的「人带着手机走开了」：链路断了，绑定还在。
	 * 所以两端 NBT 都<b>不动</b>（{@code Walkman.Pos} 与 {@code walkman_owner}），
	 * 只把收音机复位成待机：
	 * <ul>
	 *   <li>停掉订阅并空选——没人在控制的机器不该继续放；</li>
	 *   <li>owner 保留——它要等着主人回来；</li>
	 * </ul>
	 * 玩家重新上线时 {@link #onPlayerJoin} 会把它切回去。
	 *
	 * <p><b>时机</b>：Fabric 的 DISCONNECT 在 {@code PlayerList.remove} 保存玩家数据
	 * <b>之前</b>触发，所以这里改的内存副本会被写进存档（虽然本方法已不改 NBT）。
	 */
	public static void onPlayerQuit(ServerPlayer player) {
		if (player == null) {
			return;
		}
		State state = STATES.get(player.getUUID());
		if (state == null || state.pos == null) {
			return;
		}
		BlockPos pos = state.pos;
		state.connected = false;
		// 只让收音机空选（先拆订阅再清 NBT），owner 留给主人回来时认领。
		// 用<b>记录维度</b>找方块：玩家可能是在别的维度下线/上线的。
		clearChannel(player, state, pos);
		SmileSRadio.LOGGER.info("玩家 {} 下线，收音机 @{}（{}）进入待机（配对保留）",
				player.getName().getString(), pos, state.dimension);
	}

	/**
	 * 玩家上线：把上次下线时停在待机的收音机<b>切回去</b>。
	 *
	 * <p>下线只断连接不解除配对，所以这里要主动补上「重新连接」这一步：
	 * <ol>
	 *   <li>方块已经不归自己（被拆 / 被接管）→ 解除配对；</li>
	 *   <li>在 {@value #PAIR_RANGE_S} 格内 → 立即重连，把随身听当前选台与音量写回；</li>
	 *   <li>够不着（在别处上线、方块区块还没加载）→ 继续待机，
	 *       由 {@link #sweep()} 在走近 / 区块加载后自动接上。</li>
	 * </ol>
	 * 最后回一次自身状态，客户端进世界时就能拿到选台与音量（头戴耳机要用）。
	 */
	public static void onPlayerJoin(ServerPlayer player) {
		if (player == null) {
			return;
		}
		State state = STATES.get(player.getUUID());
		if (state != null && state.pos != null) {
			BlockPos pos = state.pos;
			// 新会话：先按「未连接」算，由下面的判定决定立刻接上还是继续待机
			state.connected = false;
			ServerLevel level = levelOf(player, state);
			// 只有「维度存在且区块已加载」才是确定信息；否则一律保持待机，
			// 等玩家走近 / 区块加载后由巡检接上（绝不能把"看不到"当成"被拆了"）。
			if (level != null && level.isLoaded(pos)) {
				boolean stillOwner = level.getBlockEntity(pos) instanceof RadioBlockEntity be
						&& isOwner(be, player);
				if (!stillOwner) {
					unpairLost(player, pos);
				} else if (reachable(player, state)) {
					reconnect(player, pos);
				}
			}
		}
		queryState(player);
	}

	// ---------------------------------------------------------------- 巡检

	/**
	 * 巡检连接状态（推送线程周期调用，约 2 秒一次）。
	 *
	 * <p><b>只做一件只读的事：把「需要检查的玩家 + 坐标」丢回主线程。</b>
	 * 世界读取（区块、方块实体）一律在主线程做——这里曾经直接在推送线程
	 * 调 {@code level.getBlockEntity(pos)} 并读 {@code walkman_owner}，
	 * 结果是<b>刚配对好的机器在 1 秒内被判成「方块已失效」并解除配对</b>
	 * （日志实锤：配对与「配对已失效」是同一秒的两行）。原因有两层：
	 * <ul>
	 *   <li>{@code LevelChunk} 的方块实体表不是并发结构，跨线程读不可靠；</li>
	 *   <li>{@code walkman_owner} 当时不是 {@code volatile}，没有 happens-before，
	 *       推送线程可能一直看到旧值 {@code ""}。</li>
	 * </ul>
	 * 每 2 秒每位在线玩家一次 {@code execute}，开销可以忽略。
	 */
	public static void sweep() {
		MinecraftServer current = server;
		if (current == null) {
			return;
		}
		List<ServerPlayer> players;
		try {
			players = List.copyOf(current.getPlayerList().getPlayers());
		} catch (Throwable t) {
			// 玩家列表正在变动：下一轮再说
			return;
		}
		for (ServerPlayer player : players) {
			State state = STATES.get(player.getUUID());
			if (state == null || state.pos == null) {
				continue;
			}
			BlockPos pos = state.pos;
			try {
				current.execute(() -> checkConnection(player, pos));
			} catch (Throwable t) {
				// 服务端正在关闭：下一轮也没了，忽略
				return;
			}
		}
	}

	/**
	 * 检查一条配对是否仍然成立，并按需重连 / 断开 / 解绑。<b>主线程调用。</b>
	 *
	 * <p>判定顺序：
	 * <ol>
	 *   <li>维度取不到、或方块所在区块没加载 → <b>状态未知，保持现状</b>
	 *       （绝不能把「看不到」当成「被拆了」——那会白白解除配对）；</li>
	 *   <li>方块已不是收音机 / 已归别人 → 解除配对（玩家侧）；</li>
	 *   <li>够得着（同维度且 15 格内）↔ {@code connected} 不一致 → 重连或断开。</li>
	 * </ol>
	 */
	private static void checkConnection(ServerPlayer player, BlockPos pos) {
		State state = STATES.get(player.getUUID());
		if (state == null || state.pos == null || !state.pos.equals(pos)) {
			return;
		}
		if (player.hasDisconnected()) {
			return;
		}
		ServerLevel level = levelOf(player, state);
		if (level == null || !level.isLoaded(pos)) {
			return;
		}
		if (!(level.getBlockEntity(pos) instanceof RadioBlockEntity be) || !isOwner(be, player)) {
			unpairLost(player, pos);
			return;
		}
		boolean reachable = reachable(player, state);
		if (reachable == state.connected) {
			return;
		}
		if (reachable) {
			reconnect(player, pos);
		} else {
			disconnect(player, pos);
		}
	}

	/**
	 * 这台方块此刻是否<b>归这个玩家的随身听</b>（配对且就是它）。
	 *
	 * <p>界面上的音量滑块靠它判断「这一下是在拧机器自己的音量，还是在替随身听
	 * 拧那台的音量」：前者要同时写进 {@code RealVolume}（设备音量），
	 * 后者不能——否则断开之后机器就回不到连接前的音量了。
	 *
	 * <p>只看绑定关系，不看距离：走远的时候绑定还在，滑块仍然算「路由到这台」。
	 */
	public static boolean isPairedTo(ServerPlayer player, BlockPos pos) {
		if (player == null || pos == null) {
			return false;
		}
		State state = STATES.get(player.getUUID());
		return state != null && state.pos != null && state.pos.equals(pos);
	}

	/** 方块侧已不再指向自己（被拆 / 被接管）：解除配对（玩家侧）。主线程调用。 */
	private static void unpairLost(ServerPlayer player, BlockPos pos) {
		State state = STATES.get(player.getUUID());
		if (state == null || state.pos == null || !state.pos.equals(pos)) {
			return;
		}
		state.pos = null;
		state.connected = true;
		state.dimension = "";
		SmileSRadio.LOGGER.info("玩家 {} 的随身听与收音机 @{} 的配对已失效（方块变更或已被接管）",
				player.getName().getString(), pos);
		hud(player, HudIcon.LOST, red("msg.radio-smile.walkman.lost"));
		queryState(player);
	}

	/**
	 * 够不着（超距 / <b>跨维度</b>）：断开连接，收音机空选，<b>配对保留</b>。主线程调用。
	 *
	 * <p>与蓝牙一致：掉的是链路，不是绑定。玩家走回来（或回到这个维度）时
	 * {@link #reconnect} 会把频道与音量重新同步过去。
	 */
	private static void disconnect(ServerPlayer player, BlockPos pos) {
		State state = STATES.get(player.getUUID());
		if (state == null || state.pos == null || !state.pos.equals(pos) || !state.connected) {
			return;
		}
		if (reachable(player, state)) {
			// 判定与执行之间走回来了：保持连接
			return;
		}
		state.connected = false;
		// 玩家侧已有聊天提示，日志只是诊断：玩家在 15 格边界来回走会反复触发，
		// 写成 DEBUG 才不至于把控制台刷满。
		SmileSRadio.debug("玩家 {} 离配对收音机 @{} 过远（或不在同一维度），随身听连接断开（配对保留）",
				player.getName().getString(), pos);
		// <b>耳机接手之前先确认它手里有内容</b>：随身听若从没在界面上选过台
		// （只配对过，没有主动选），这里空选之后耳机就没有任何频道可放，
		// 表现正是「走出 15 格彻底没声」。把机器正在放的这一档接过来，
		// 让「音频交接」真的交得出去。
		if (state.station.isBlank()) {
			ServerLevel level = levelOf(player, state);
			if (level != null && level.getBlockEntity(pos) instanceof RadioBlockEntity be
					&& be.getStation() != null && !be.getStation().isBlank()
					&& findStation(be.getStation()) != null) {
				state.station = be.getStation();
				SmileSRadio.debug("断开时随身听没有选台，接手收音机 @{} 正在放的频道 {}",
						pos, state.station);
			}
		}
		// 镜像源已经不在身边：收音机空选，但不动 walkman_owner
		clearChannel(player, state, pos);
		// 回推一次自身状态：界面此时要把滑块从「方块的真实响度」切回
		// 「随身听自己的真实响度」（走远 = 音频归耳机，滑块跟着回家）。
		queryState(player);
		// 断联：无信号图标 + 红色「连接丢失！」（配对仍保留，走回来会自动重连）
		hudLost(player);
	}

	/** 回到连接距离：自动重连，把随身听的选台与音量重新写回方块。主线程调用。 */
	private static void reconnect(ServerPlayer player, BlockPos pos) {
		State state = STATES.get(player.getUUID());
		if (state == null || state.pos == null || !state.pos.equals(pos) || state.connected) {
			return;
		}
		if (!reachable(player, state)) {
			return;
		}
		state.connected = true;
		SmileSRadio.debug("玩家 {} 回到配对收音机 @{} 的连接范围，随身听自动重连",
				player.getName().getString(), pos);
		applyStation(player, state);
		// <b>不再把随身听的设备音量写进方块</b>：玩家走远时方块只是断链，
		// 自己的音量（RealVolume）一直留着；回来恢复频道就该按原样接着放。
		// 强行同步会覆盖玩家在机器旁手动拧过的音量。
		// 「已连接到 X」同样交给客户端状态差分：重连时会自己弹一次。
	}

	// ---------------------------------------------------------------- 同步实现

	/**
	 * 把随身听的选台同步给配对的收音机。主线程调用。
	 *
	 * <p>方块按<b>配对时的维度</b>取：只要这个维度还在、区块已加载就能写，
	 * 不需要玩家正站在那里（配对动作本身已经校验过距离）。
	 */
	private static void applyStation(ServerPlayer player, State state) {
		BlockPos pos = state.pos;
		if (pos == null) {
			return;
		}
		RadioBlockEntity be = blockEntityAt(player, state, pos);
		if (be == null || !isOwner(be, player)) {
			return;
		}
		String selection = state.station;
		// 频道无效（不在服务端电台清单里）按空选处理：写进 NBT 会亮「未知频道」故障音
		if (!selection.isBlank() && findStation(selection) == null) {
			selection = "";
			// 随身听侧也一起清掉：否则它记着一个永远放不出来的频道，
			// 下次打开界面回显的还是它，玩家会以为"选了但没声音"。
			state.station = "";
		}
		if (selection.equals(be.getStation())) {
			return;
		}
		be.setStation(selection);
		// 收音机的订阅必须跟着频道走：留着旧频道的订阅会持续推旧音频，
		// 而且推送线程「以订阅频道为准写回 NBT」的纠偏会把刚写的新频道又改回去。
		AudioStreamManager.rebuildBlock(pos, selection);
		SmileSRadio.LOGGER.info("随身听同步 {} -> 收音机 @{}（玩家 {}）",
				selection.isBlank() ? "（空选）" : selection, pos, player.getName().getString());
	}

	/**
	 * 把随身听滑块的值写进配对收音机（滑块此刻绑的就是<b>方块的设备音量</b>）。
	 * 主线程调用。
	 */
	private static void applyVolumeToBlock(ServerPlayer player, State state, float volume) {
		RadioBlockEntity be = blockEntityAt(player, state, state.pos);
		if (be == null || !isOwner(be, player)) {
			return;
		}
		// 两个字段一起写：界面读 RealVolume，混音读 volume（见 persistVolume 的说明）。
		be.setRealVolume(volume);
		be.setVolume(volume);
		// 随身听把旋钮拧到底 = 那台机器待机：拆订阅、熄屏（见 AudioStreamManager#muteBlock）
		if (be.getVolume() <= 0.0F) {
			AudioStreamManager.muteBlock(state.pos);
		}
	}

	/**
	 * 只让收音机空选（先拆订阅再清 NBT 频道），<b>不动占用标记</b>。
	 *
	 * <p>断开（超距 / 跨维度）与下线待机专用：链路断了要停播，但配对还在，
	 * owner 必须保留才能在回去时自动重连。
	 * 方块按<b>配对维度</b>取，因此玩家在别的维度下线也能把机器停掉。主线程调用。
	 */
	private static void clearChannel(ServerPlayer player, State state, BlockPos pos) {
		RadioBlockEntity be = blockEntityAt(player, state, pos);
		if (be == null || !isOwner(be, player)) {
			return;
		}
		// 先拆订阅（防止推送线程把旧频道写回 NBT），再清 NBT
		AudioStreamManager.rebuildBlock(pos, "");
		if (!be.getStation().isBlank()) {
			be.setStation("");
		}
	}

	/**
	 * 清掉方块上的占用标记；{@code alsoEmptyChannel} 为真时同时让收音机空选。
	 *
	 * <p><b>只动自己占用的机器</b>：方块已经归别人时直接返回——
	 * 否则超距判断的滞后窗口会把别人刚接管的收音机空选掉。
	 * 主线程调用。
	 */
	private static void releaseBlock(ServerPlayer player, State state, BlockPos pos,
			boolean alsoEmptyChannel) {
		RadioBlockEntity be = blockEntityAt(player, state, pos);
		if (be == null || !isOwner(be, player)) {
			return;
		}
		// <b>顺序不能反</b>：{@link #clearChannel} 自己也要校验归属，
		// 先摘 owner 会让它立刻返回、频道永远清不掉。
		// 这正是「主动断开随身听，收音机却还在放」的根因——那时候
		// alsoEmptyChannel 传了 true 却一直是空操作（换绑那处也一样）。
		if (alsoEmptyChannel) {
			clearChannel(player, state, pos);
		}
		be.setWalkmanOwner("");
		// <b>音量回到「连接前玩家自己设的那个」</b>（RealVolume）。
		//
		// 配对期间滑块绑的是方块、实际增益由随身听接管（{@code volume}），
		// 玩家自己拧出来的设备音量一直留在 {@code RealVolume} 里没动；
		// 这里把实际增益落回去，就是「蓝牙耳机拔掉，手机音量回到原来的位置」。
		// 注意顺序：只在摘掉 owner 之后做，且不与 {@code clearChannel} 抢——
		// 待机（volume 0）是调用方随后显式设置的结果，不会被这里救活。
		be.setVolume(be.getRealVolume());
	}

	/** 接管配对时，把原 owner 玩家侧的绑定清掉。主线程调用。 */
	private static void releasePlayerByOwner(MinecraftServer current, String ownerId, BlockPos pos,
			ResourceKey<Level> dimension) {
		UUID ownerUuid;
		try {
			ownerUuid = UUID.fromString(ownerId);
		} catch (IllegalArgumentException e) {
			// 脏数据：方块上的 owner 不是合法 UUID，直接当作无人占用
			return;
		}
		State ownerState = STATES.get(ownerUuid);
		if (ownerState == null || ownerState.pos == null || !ownerState.pos.equals(pos)) {
			return;
		}
		// 同坐标不同维度是另一台机器：别把别人的配对清掉
		String dimId = dimension == null ? "" : dimension.location().toString();
		if (ownerState.dimension != null && !ownerState.dimension.isBlank()
				&& !ownerState.dimension.equals(dimId)) {
			return;
		}
		ownerState.pos = null;
		ownerState.dimension = "";
		SmileSRadio.LOGGER.info("收音机 @{}（{}）被接管，已断开原配对玩家 {}",
				pos, dimId, ownerId);
		if (current == null) {
			return;
		}
		ServerPlayer other = current.getPlayerList().getPlayer(ownerUuid);
		if (other != null) {
			hud(other, HudIcon.LOST, red("msg.radio-smile.walkman.taken"));
			// 他的配对已被顶掉：回推一次，界面按钮立刻恢复可点
			queryState(other);
		}
	}

	// ---------------------------------------------------------------- 维度与位置

	/** 玩家当前所在维度的 id（{@code "minecraft:overworld"} 这种形式）。 */
	private static String dimensionOf(ServerPlayer player) {
		return player.level().dimension().location().toString();
	}

	/**
	 * 配对坐标所在的维度。
	 *
	 * <p>{@link State#dimension} 为空（旧存档没记过）时退回玩家当前维度——
	 * 那正是旧版本唯一可能的语义，行为保持不变。
	 *
	 * @return 维度 id；解析不出来时返回 {@code null}
	 */
	private static ResourceKey<Level> dimensionKey(State state) {
		if (state.dimension == null || state.dimension.isBlank()) {
			return null;
		}
		try {
			return ResourceKey.create(Registries.DIMENSION,
					new ResourceLocation(state.dimension));
		} catch (RuntimeException e) {
			// 脏数据（存档被手改过）：当作没记，退回玩家当前维度
			return null;
		}
	}

	/** 配对坐标所在的 {@link ServerLevel}；取不到返回 {@code null}。 */
	private static ServerLevel levelOf(ServerPlayer player, State state) {
		ResourceKey<Level> key = dimensionKey(state);
		if (key == null) {
			return player.serverLevel();
		}
		MinecraftServer current = player.getServer();
		return current == null ? null : current.getLevel(key);
	}

	/**
	 * 取出配对坐标上的方块实体。
	 *
	 * <p><b>只认配对维度里的方块</b>：坐标跨维度会撞车（各维度都有 (0,64,0)），
	 * 用玩家当前维度去找会找到别人家的收音机。维度不可用或区块没加载时返回
	 * {@code null}——调用方必须把它当「暂时看不到」，不能当「已被拆掉」。
	 */
	private static RadioBlockEntity blockEntityAt(ServerPlayer player, State state, BlockPos pos) {
		if (pos == null) {
			return null;
		}
		ServerLevel level = levelOf(player, state);
		if (level == null || !level.isLoaded(pos)) {
			return null;
		}
		return level.getBlockEntity(pos) instanceof RadioBlockEntity be ? be : null;
	}

	/**
	 * 是否「够得着」配对的那台机器：<b>同一维度 且</b> 在 15 格内。
	 *
	 * <p>跨维度时距离没有意义（不同维度的坐标系互相独立），一律按够不着处理：
	 * 连接断开、机器进入待机，配对保留。
	 */
	private static boolean reachable(ServerPlayer player, State state) {
		if (state.pos == null) {
			return false;
		}
		if (state.dimension != null && !state.dimension.isBlank()
				&& !state.dimension.equals(dimensionOf(player))) {
			return false;
		}
		return withinRange(player, state.pos);
	}

	// ---------------------------------------------------------------- 工具

	private static State stateOf(ServerPlayer player) {
		return STATES.computeIfAbsent(player.getUUID(), id -> new State());
	}

	private static boolean isOwner(RadioBlockEntity be, ServerPlayer player) {
		return be.getWalkmanOwner().equals(player.getUUID().toString());
	}

	private static boolean withinRange(ServerPlayer player, BlockPos pos) {
		return player.distanceToSqr(pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5)
				<= PAIR_RANGE * PAIR_RANGE;
	}

	private static RadioStation findStation(String stationId) {
		for (RadioStation station : RadioStationRegistry.stations()) {
			if (station.id().equals(stationId)) {
				return station;
			}
		}
		return null;
	}

	// ---------------------------------------------------------------- HUD 提示

	/** 普通提示的显示时长（毫秒）。用户要求：所有消息统一停留 4 秒。 */
	private static final int HUD_MS = 4000;

	/**
	 * 给玩家发一条随身听 HUD 提示。
	 *
	 * <p>取代原来的 actionbar：actionbar 在屏幕中下方、会被打开的界面挡住，
	 * 而且只能纯文本。新的 HUD 由客户端画在左下角、盖在所有界面之上
	 * （见 {@code radiosmile.client.hud.WalkmanHud}）。
	 *
	 * <p>颜色直接写在 {@link Component} 的样式里（红色 = {@code ChatFormatting.RED}），
	 * 不再单独传标志位——同一行里可以既普通又红色，比如「已连接到 X 信号弱！」。
	 *
	 * <p>多条提示会在左下角<b>往上叠</b>（新的在下面，最多 5 条），
	 * 到点、或者被挤到第六行的会向左滑出——动画全在客户端做。
	 */
	private static void hud(ServerPlayer player, HudIcon icon, Component text) {
		hud(player, icon, text, HUD_MS);
	}

	/** 持续显示（{@code durationMs <= 0} 表示不自动消失，由下一条覆盖）。 */
	private static void hud(ServerPlayer player, HudIcon icon, Component text, int durationMs) {
		if (player == null) {
			return;
		}
		if (!net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
				.canSend(player, RadioNetworking.S2C_WALKMAN_HUD)) {
			return;
		}
		net.minecraft.network.FriendlyByteBuf buf =
				new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
		buf.writeByte(icon.id());
		buf.writeComponent(text);
		buf.writeInt(durationMs);
		net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
				.send(player, RadioNetworking.S2C_WALKMAN_HUD, buf);
	}

	/** 红字提示（失败、警告）。 */
	private static Component red(String key, Object... args) {
		return Component.translatable(key, args).withStyle(net.minecraft.ChatFormatting.RED);
	}

	/**
	 * 掉线：无信号 + 红色「连接丢失！」。停留时长与其他消息一致（4 秒）。
	 *
	 * <p><b>只有服务端发这一条</b>：客户端状态差分不报断连，因为「配对消失」
	 * 既可能是真掉线，也可能是 Magiclink / 主动解绑这类刻意的动作。
	 * 那些动作不该在通知里说「连接丢失！」。
	 */
	private static void hudLost(ServerPlayer player) {
		hud(player, HudIcon.LOST, red("hud.radio-smile.lost"), HUD_MS);
	}
}
