package radiosmile.net;

import net.minecraft.resources.ResourceLocation;

import radiosmile.SmileSRadio;

/**
 * 本模组自定义网络通道。
 *
 * <p>通道职责：
 * <ul>
 *   <li>{@link #C2S_REQUEST_STATIONS} 客户端请求电台列表（打开界面 / 点击扫描时）</li>
 *   <li>{@link #S2C_STATIONS} 服务端下发电台列表 + 播放计时基准</li>
 *   <li>{@link #C2S_SELECT_STATION} 客户端确认选择频道</li>
 *   <li>{@link #S2C_SELECT_ACK} 服务端回执（含该频道的音频哈希，用于后续拉流）</li>
 *   <li>{@link #C2S_REQUEST_ICON} 客户端请求某个频道的图标</li>
 *   <li>{@link #S2C_ICON} 服务端下发图标字节</li>
 * </ul>
 */
public final class RadioNetworking {
	public static final ResourceLocation C2S_REQUEST_STATIONS = SmileSRadio.id("c2s_request_stations");
	public static final ResourceLocation S2C_STATIONS = SmileSRadio.id("s2c_stations");
	/** 客户端确认选择频道；附带方块坐标，服务端据此写回该方块的 NBT。 */
	public static final ResourceLocation C2S_SELECT_STATION = SmileSRadio.id("c2s_select_station");
	public static final ResourceLocation S2C_SELECT_ACK = SmileSRadio.id("s2c_select_ack");
	public static final ResourceLocation C2S_REQUEST_ICON = SmileSRadio.id("c2s_request_icon");
	public static final ResourceLocation S2C_ICON = SmileSRadio.id("s2c_icon");

	/**
	 * 订阅音频流。
	 *
	 * <p>客户端带上：频道 id、方块坐标、自己声明的带宽期望（KB/s）与单块上限。
	 * 服务端据此建立订阅并按自适应块大小推送。
	 */
	public static final ResourceLocation C2S_AUDIO_SUBSCRIBE = SmileSRadio.id("c2s_audio_subscribe");
	/** 退订（关闭界面 / 离开方块 / 换台时）。只带方块坐标。 */
	public static final ResourceLocation C2S_AUDIO_UNSUBSCRIBE = SmileSRadio.id("c2s_audio_unsubscribe");
	/**
	 * 音频数据块。
	 *
	 * <p>载荷：方块坐标（定位是哪个收音机）+ 频道 id + 块内音频起始偏移（毫秒）
	 * + 是否关键帧（播放列表换曲时标记，客户端据此丢弃旧缓冲）+ 音频字节。
	 */
	public static final ResourceLocation S2C_AUDIO_CHUNK = SmileSRadio.id("s2c_audio_chunk");
	/**
	 * 订阅被拒绝 / 结束通知。
	 *
	 * <p>载荷：方块坐标 + 原因码。常见原因：频道不存在、音频缺失、超出距离、
	 * 不支持的格式。客户端据此停止等待并提示。
	 */
	public static final ResourceLocation S2C_AUDIO_STATUS = SmileSRadio.id("s2c_audio_status");
	/** 设置某个收音机方块的音量并写回 NBT。载荷：方块坐标 + 音量(0~1)。 */
	public static final ResourceLocation C2S_SET_VOLUME = SmileSRadio.id("c2s_set_volume");

	/**
	 * 服务端已重载电台配置（{@code /radio reload} 或 {@code /reload}）。
	 *
	 * <p>载荷为空。仅用于通知客户端「接下来会有一轮重建订阅带来的跳变」，
	 * 让客户端播一段调台噪把它盖住。客户端的实际重连由服务端重建订阅后
	 * 正常推送的数据块驱动，不依赖这个包。
	 */
	public static final ResourceLocation S2C_RELOADED = SmileSRadio.id("s2c_reloaded");

	/**
	 * 「空音量包」：服务端在<b>换曲预载 / 重载重建</b>期间下发的<b>无音频</b>包。
	 *
	 * <h2>为什么需要它</h2>
	 * 换曲那一刻客户端会关掉旧解码器并 {@code flush()} 声卡，然后重新攒抖动缓冲，
	 * 中间必然有几百毫秒「没有任何音源供上数据」。这段时间与「丢包」在客户端
	 * 的判据里<b>无法区分</b>，于是会被当成弱网：响一段本该只在断网时出现的底噪。
	 *
	 * <p>服务端是<b>知道</b>这次空窗的（它正卡在打开下一首里），所以由它显式声明
	 * 「接下来这段是预载，请输出数字静音、别当故障」是最准确的做法——
	 * 客户端不必靠猜时限，也不必为一个客户端侧的常量去赌各种预载耗时。
	 *
	 * <h2>载荷</h2>
	 * 方块坐标 + 频道 id + 曲目序号（便于日志对齐）+ 本次声明掩护的毫秒数。
	 * <b>没有音频字节</b>：它不参与解码，只影响混音器的故障判定。
	 *
	 * <h2>为什么单开通道而不是复用数据块</h2>
	 * 复用 {@code S2C_AUDIO_CHUNK} 只能靠「载荷为空」表达，而那已经是心跳的语义；
	 * 再叠一层就得分长度、分格式 id，任何一处错位都会被当成 MP3 字节喂给解码器。
	 * 单开通道最坏情况只是「旧客户端不认识这个通道、按原样响底噪」，不会污染音频。
	 */
	public static final ResourceLocation S2C_AUDIO_SILENCE = SmileSRadio.id("s2c_audio_silence");

	/**
	 * 服务端 -> 客户端：推流增益（0.00~1.00），载荷 {@code BlockPos + String + float}。
	 *
	 * <p>第二项是该增益<b>所属的频道 id</b>。增益是「某一台节目的电平系数」，
	 * 不是方块的固有属性——客户端据此判断某个增益包是否仍适用于当前频道，
	 * 换台后迟到的旧台增益因此自动作废，不需要「把增益重置为 1.0」那种
	 * 拿业务值当清理信号的手段。
	 *
	 * <p>独立成通道而不是塞进音频块：不会让旧协议把字段读错、污染音频字节流
	 * （音频块错位会被当成 MP3 字节喂给解码器）。
	 *
	 * <p><b>关于版本兼容</b>：本模组的客户端与服务端必须同版本（Fabric 的
	 * 通道/registry 握手会挡掉混用），所以载荷格式可以直接演进，
	 * 不需要保留旧布局的降级分支。
	 */
	public static final ResourceLocation S2C_OUTPUT_GAIN = SmileSRadio.id("s2c_output_gain");

	/**
	 * 「曲目下载中断」通知（低21）。
	 *
	 * <p>服务端下载一首网络音频中途失败（已发布的半截用完了）时，播放进程
	 * 释放该文件并跳到下一首。载荷：方块坐标 + 频道 id。
	 * 客户端据此在对应收音机方位起一段调台噪——盖住跳曲的音频突变，告诉玩家
	 * 刚才是<b>非预期的跳曲</b>（那首没放完），不是设备故障。
	 */
	public static final ResourceLocation S2C_TRACK_ABORT = SmileSRadio.id("s2c_track_abort");

	// ---------------------------------------------------------------- 随身听
	//
	// 随身听是玩家身上的「选台器」：它自己不发声（为后续功能预留），
	// 但可以与 15 格内的一台收音机配对，配对后收音机镜像随身听的选台与音量。
	// 超出 15 格（仿蓝牙连接距离）自动断开配对，收音机随之空选。

	/** 客户端 -> 服务端：更新随身听选择的频道。载荷：utf(stationId)。 */
	public static final ResourceLocation C2S_WALKMAN_SELECT = SmileSRadio.id("c2s_walkman_select");
	/** 客户端 -> 服务端：更新随身听音量（同步给配对的收音机）。载荷：float(0~1)。 */
	public static final ResourceLocation C2S_WALKMAN_VOLUME = SmileSRadio.id("c2s_walkman_volume");
	/** 客户端 -> 服务端：请求与某台收音机配对。载荷：BlockPos。 */
	public static final ResourceLocation C2S_WALKMAN_PAIR = SmileSRadio.id("c2s_walkman_pair");
	/**
	 * 客户端 -> 服务端：Magiclink——把那台收音机的频道与音量搬进随身听，机器静音。
	 * 载荷：BlockPos。
	 */
	public static final ResourceLocation C2S_WALKMAN_MAGICLINK = SmileSRadio.id("c2s_walkman_magiclink");
	/** 客户端 -> 服务端：主动断开与已配对收音机的连接（随身听界面上的按钮）。载荷为空。 */
	public static final ResourceLocation C2S_WALKMAN_UNPAIR = SmileSRadio.id("c2s_walkman_unpair");
	/**
	 * 客户端 -> 服务端：查询随身听自身状态（打开随身听界面时）。载荷为空。
	 *
	 * <p>随身听的选择与音量存在<b>玩家 NBT</b> 里，客户端每次进世界都是空的；
	 * 界面打开时问一次，拿回上次的选择回显——否则界面显示"未选择"，
	 * 玩家点一下确认就把服务端的记录清空了。
	 */
	public static final ResourceLocation C2S_WALKMAN_QUERY = SmileSRadio.id("c2s_walkman_query");
	/**
	 * 客户端 -> 服务端：<b>某个音量界面被打开了</b>（收音机界面 / 随身听界面）。
	 *
	 * <p>载荷：boolean(是否随身听界面) + BlockPos(收音机界面时的方块坐标)。
	 *
	 * <p>唯一的用途是刷新「待机前的音量」（{@code LastVolume}）：玩家手动把滑块
	 * 拖到底 = 待机，那一下会把设备音量写成 0；重新打开界面时不该看到一个
	 * 被自己关掉的 0，而应该看到待机之前的位置。所以在这个时刻记一次
	 * ——而且只在当时音量不为 0 时记（0 是瞬态，不是设定）。
	 */
	public static final ResourceLocation C2S_UI_OPENED = SmileSRadio.id("c2s_ui_opened");
	/** 服务端 -> 客户端：随身听自身状态。载荷：utf(stationId) + float(volume)。 */
	public static final ResourceLocation S2C_WALKMAN_STATE = SmileSRadio.id("s2c_walkman_state");
	/**
	 * 服务端 -> 客户端：一条随身听 HUD 提示（取代原来的 actionbar）。
	 *
	 * <p>载荷：byte(icon，见 {@link HudIcon}) + boolean(红色) + Component(文本)
	 * + int(显示时长 ms)。
	 *
	 * <p>用自定义包而不是 actionbar，是因为需求要的是「左下角一层盖在所有 UI 上的
	 * HUD」：actionbar 在屏幕中下方、会被打开的界面挡住，而且格式只有纯文本。
	 */
	public static final ResourceLocation S2C_WALKMAN_HUD = SmileSRadio.id("s2c_walkman_hud");

	/**
	 * 耳机（随身听）订阅使用的<b>虚拟音源坐标</b>。
	 *
	 * <p>耳机的音频不挂在任何方块上，但整条订阅/推送链路（带宽协商、分包、
	 * 解码器、抖动缓冲、故障显示）都是「按坐标索引」的——为它单独造一套
	 * 平行链路既重复又容易漏掉某处的清理逻辑。所以这里给耳机一个
	 * <b>永远不会存在真实方块</b>的坐标（y = -1000，远低于世界下限），
	 * 让它<b>原样复用收音机的那条订阅通道</b>：服务端只在这一个坐标上
	 * 跳过「方块是否还是收音机 / 距离是否够」的校验，换成「耳机还戴着吗 /
	 * 随身听没配对吗」。
	 *
	 * <p>客户端复用同一个键做播放实例（{@code PcmSink}），但<b>不注册世界坐标</b>：
	 * 没有坐标就不会做距离衰减与声像，声音直接在耳边（这正是耳机的听感）。
	 */
	public static final net.minecraft.core.BlockPos HEADPHONES_POS =
			new net.minecraft.core.BlockPos(0, -1000, 0);

	/** 这个坐标是不是耳机的虚拟音源坐标。 */
	public static boolean isHeadphonesPos(net.minecraft.core.BlockPos pos) {
		return HEADPHONES_POS.equals(pos);
	}

	private RadioNetworking() {
	}

	public static void registerServer() {
		RadioServerNetwork.register();
	}
}
