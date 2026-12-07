package radiosmile.client.gui;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;

import radiosmile.client.radio.ClientRadioData;
import radiosmile.client.radio.ClientRadioNetwork;
import radiosmile.client.radio.ClientRadioPlayback;
import radiosmile.radio.RadioStation;

/**
 * 收音机界面。
 *
 * <pre>
 *   ┌──────────────────────────────────────────────┐
 *   │              [ 搜索框 ]                       │
 *   │  ┌────────────────────────────────┐   ┌──┐   │
 *   │  │ 电台列表（可滚动）              │   │音│   │
 *   │  │  · 频道 A                      │   │量│   │
 *   │  │  · 频道 B                      │   │  │   │
 *   │  └────────────────────────────────┘   └──┘   │
 *   │   [退出]        [扫描]        [确认]          │
 *   └──────────────────────────────────────────────┘
 * </pre>
 */
public class RadioScreen extends Screen {
	private static final int ROW_HEIGHT = 20;
	private static final int ROW_STEP = ROW_HEIGHT + 2;

	/**
	 * 滚动缓动速度（指数衰减的时间常数倒数）。越大越跟手。
	 *
	 * <p>14 是「明显有动画」的档位：滚一格大约 200ms 才停稳，连续滚起来会觉得拖沓。
	 * 26 大约是它的一倍速 —— 大约 80ms 落位，仍然看得出是滑过去而不是瞬移。与库的
	 * 配置界面共用这一个值，两边手感才一致。</p>
	 */
	private static final double EASE_SPEED = 26.0;
	private static final int SCROLLBAR_WIDTH = 6;
	/** 列表请求节流：避免界面重建时反复打网络。 */
	private static long lastRequestMillis;
	/** 音量同步节流间隔（毫秒）。 */
	private static final long VOLUME_SYNC_INTERVAL_MS = 100L;
	/**
	 * 音量<b>每动一次</b>的步进（百分比）。
	 *
	 * <p>用户要求：音量条动一次 = <b>5%</b>，即 20 档（0%、5%、10% … 100%）。
	 *
	 * <p>注意这里和之前那次「改成 5 档」不是一回事，别搞混：
	 * <ul>
	 *   <li>旧值 {@code VOLUME_STEPS = 5} 表示「整条行程分 5 格」= 每格 20%；</li>
	 *   <li>现在要的是「每格 5%」= 整条行程分 20 格。</li>
	 * </ul>
	 * 因此常量改成「步进百分比」，再由它反推行程格数，语义更直接、不易再误会。
	 */
	private static final int VOLUME_STEP_PERCENT = 5;

	/** 整条音量行程的格数（由步进百分比推出：5% -> 20 格）。 */
	private static final int VOLUME_STEPS = 100 / VOLUME_STEP_PERCENT;
	/** 上次音量同步时间。 */
	private long lastVolumeSyncAt;
	/** 是否有因节流而未发出的音量变更。 */
	private boolean pendingVolumeSync;
	/** 待发送音量的 activate 标记（从待机拖回有声时为 true）。 */
	private boolean pendingVolumeSyncActivate;
	/** 打开界面时方块的实际音量（用于 ESC 取消回滚）。 */
	private float originalVolume;
	/** 打开界面时方块是否处于待机（音量=0）。 */
	private boolean wasStandbyAtOpen;
	/** 本次界面会话中是否拖动过音量导致过唤醒。 */
	private boolean volumeChangedAndWoke;
	/** ESC 关闭时为 true：不 flush 待发音量、若曾唤醒则回滚。 */
	private boolean cancelOnClose;

	/**
	 * 本地刚动过音量后的「宽限期」。
	 *
	 * <p>拖动结束后到服务端回写方块 NBT 之间有一小段延迟；这期间若用方块实体
	 * 里的旧值覆盖界面，滑块会先跳回原位、收到同步包再跳回来（肉眼可见的抖动）。
	 * 宽限期内不反同步，让界面保持玩家刚拖到的位置。
	 */
	private long volumeGraceUntil;

	/**
	 * 关闭界面时<b>不要</b>把界面里的音量回写服务端。
	 *
	 * <p>给 Magiclink 用：那一下服务端刚把方块音量归零（待机），
	 * 而 {@link #onClose()} 的兜底同步会把界面里的旧值（比如 100%）再发回去，
	 * 正好把刚做出来的静音覆盖掉——实测就是「点一下不静音」。
	 */
	private boolean suppressVolumeSyncOnClose;

	/**
	 * 玩家这次打开界面后<b>动过</b>滑块吗。
	 *
	 * <p>滑块现在显示的是「真实响度」（{@code RealVolume}），而实际增益
	 * 在待机时是 0。若关界面时无条件回写滑块值，就会把「只是打开看了一眼」
	 * 变成一次「恢复播放」——机器自己又响起来。所以只在真的拖过时才发。
	 */
	private boolean volumeDirty;

	/**
	 * 这次打开界面已经向服务端报过「界面打开了」吗。
	 *
	 * <p>{@code init()} 不只在打开时跑一次（窗口尺寸变化、切换全屏都会重跑），
	 * 而 {@code LastVolume} 只该在<b>打开那一刻</b>记——重跑时滑块可能已被
	 * 玩家拖到别处，再记一次就把「待机前的音量」改掉了。
	 */
	private boolean openReported;

	/**
	 * 本界面当前显示的音量（0~1）。
	 *
	 * <p><b>这是这份 UI 的权威值</b>，不由 {@code PcmSink.volumeFor()} 逐帧反查。
	 * 因为混音器的音量缓存会被 {@code stop()} 清掉（点扫描会 stop 再重连），
	 * 逐帧反查会导致音量条在无关操作时自己跳变。
	 *
	 * <p>维护点：{@link #init()} 读方块 NBT 初始化；拖动时更新；确认时兜底同步。
	 */
	private float currentVolume = 1.0F;

	private final List<RadioStation> shown = new ArrayList<>();
	private EditBox searchBox;
	private Button exitButton;
	private Button scanButton;
	private Button confirmButton;
	/** 左上角「配对随身听」按钮；无方块界面（随身听）为 {@code null}。 */
	private Button pairButton;
	/** 搜索框右侧的「Magiclink」按钮；只有收音机界面（有方块）才有。 */
	private Button magicLinkButton;
	/** 左上角「断开连接」按钮；只有随身听界面（无方块）才有，其余为 {@code null}。 */
	private Button unpairButton;

	private String selectedId = "";
	/** 当前渲染用的滚动位置（像素）。由 {@link #easedScroll} 四舍五入而来。 */
	private int scroll;
	/**
	 * 缓动的<b>小数</b>位置（像素）。
	 *
	 * <p>为什么必须是 double：早期直接在 int 的 {@code scroll} 上累加
	 * {@code round(diff * alpha)}，当剩余距离 × 系数 < 0.5 时四舍五入成 0，
	 * 滚动会在离目标几像素处<b>永久卡死</b>（残差还会随每次滚轮累积）——
	 * 表现就是「滚轮滚不动」「滑块不跟手」。小数位置不受舍入影响，
	 * 渲染时再取整给 {@link #scroll}。
	 */
	private double easedScroll;
	/**
	 * 滚动目标位置（像素，double）。
	 *
	 * <p>滚轮/触控板的小数增量在这里累积（触控板一帧往往只给 ±0.x 行，
	 * int 会全部丢掉），渲染时再缓动到 {@link #scroll}。
	 */
	private double targetScroll;
	/** 正在拖拽滚动条滑块（按下发生在轨道上，之后鼠标移出轨道也继续跟手）。 */
	private boolean draggingScrollbar;
	/** 按下时的鼠标纵坐标：拖拽换算成与它的<b>差量</b>（相对拖动，不是绝对吸附）。 */
	private double dragPressMouseY;
	/** 按下那一刻滑块顶端的位置：拖拽始终从这里出发，按下瞬间列表不动。 */
	private double dragPressThumbTop;

	// 预计算的滚动条几何（渲染时更新，交互直接用，保证所见即所得）
	private int scrollbarTrackX;
	private int scrollbarTrackTop;
	private int scrollbarTrackBottom;
	private int scrollbarThumbTop;
	private int scrollbarThumbHeight;
	private int scrollbarContent;
	private int scrollbarView;
	private int scrollbarTravel;
	/** 上一帧渲染时间（纳秒）：缓动插值按真实帧间隔归一，帧率无关。 */
	private long lastEaseNano;
	private int listLeft;
	private int listRight;
	private int listTop;
	private int listBottom;
	private int volumeLeft;
	private int volumeRight;
	private int volumeTop;
	private int volumeBottom;
	private boolean draggingVolume;

	private final net.minecraft.core.BlockPos blockPos;

	/**
	 * 打开界面时该方块原本的频道（会被「已配对时跟随方块」刷新）。
	 *
	 * <p>用于判断「用户到底有没有换台」：确认时如果选择与原频道一致，
	 * 就什么都不做，避免无谓地拆掉正在播的流重连（网络流重连要 1 秒）。
	 */
	private String originalStationId;

	/**
	 * 玩家是否在列表里动过选择（点选 / 滚轮 / 方向键）。
	 *
	 * <p>动过之后就不能再被「跟随方块频道」「服务端回填」拉回去——
	 * 那是他正在进行的换台操作；确认时也据此判断是否真的换了台。
	 */
	private boolean selectionDirty;

	public RadioScreen(String currentStationId, net.minecraft.core.BlockPos blockPos) {
		this(currentStationId, blockPos, Component.translatable("gui.radio-smile.radio.title"));
	}

	/**
	 * @param currentStationId 方块当前保存的频道 id；进入界面时默认高亮该行。
	 *                         为空则回退到客户端缓存的当前播放频道。
	 * @param blockPos         打开此界面的收音机方块坐标，确认时随包发回服务端写入 NBT。
	 *                         为 {@code null} 表示无方块界面（子类：随身听）。
	 * @param title            界面标题
	 */
	protected RadioScreen(String currentStationId, net.minecraft.core.BlockPos blockPos,
			Component title) {
		super(title);
		this.selectedId = currentStationId == null ? "" : currentStationId;
		this.originalStationId = this.selectedId;
		this.blockPos = blockPos;
	}

	@Override
	protected void init() {
		int centerX = this.width / 2;

		// 重新打开界面时给「上次没拿到图标」的频道一次重试机会：
		// 服务端补了图标、或者刚才是网络抖动，这一次就能拿到。
		// 同时给已经显示过图的频道登记一次「内容版本校验」：服主换了图时，
		// 客户端只需要问 5 个字节就知道，不必重下整张。
		radiosmile.client.radio.ClientIconLoader.onScreenOpened();

		// 打开界面 = 「看一眼这台这会儿多响」：服务端据此记下 LastVolume
		// （待机前的音量）。只在真正打开时报一次——resize 会重跑 init，
		// 那时滑块可能已经被拖动过，再记一次就把它改掉了。
		if (!this.openReported) {
			this.openReported = true;
			net.minecraft.core.BlockPos target = this.volumeTargetsBlock() ? this.volumeBlockPos() : null;
			ClientRadioNetwork.noteUiOpened(target);
			// 记录打开时的原始音量与待机状态（用于 ESC 取消回滚）
			if (this.volumeTargetsBlock() && target != null) {
				net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
				if (client.level != null && client.level.isLoaded(target)
						&& client.level.getBlockEntity(target) instanceof radiosmile.block.entity.RadioBlockEntity be) {
					this.originalVolume = be.getVolume();
					this.wasStandbyAtOpen = this.originalVolume <= 0.0F;
				}
			}
		}

		this.searchBox = new EditBox(this.font, centerX - 110, 26, 220, 18,
				Component.translatable("gui.radio-smile.search"));
		this.searchBox.setMaxLength(64);
		this.searchBox.setHint(Component.translatable("gui.radio-smile.search"));
		this.searchBox.setResponder(value -> {
			this.scroll = 0;
			this.easedScroll = 0;
			this.targetScroll = 0;
			this.rebuild();
		});
		this.addRenderableWidget(this.searchBox);

		this.volumeRight = centerX + 170;
		this.volumeLeft = this.volumeRight - 18;
		this.volumeTop = 52;
		// <b>底部必须给百分比文字留出空间</b>。
		//
		// 早期取 `height - 50`，而底部按钮从 `height - 30` 开始、高 20——
		// 于是滑条面板（含外扩 2px 背景）与按钮区重叠约 18px，
		// 百分比文字正好被按钮压住。用户反馈「滑条下段往上一点，有点遮挡」。
		//
		// 布局需求（自下而上）：
		//   按钮底边        = height - 30 + 20 = height - 10
		//   按钮顶边         = height - 30
		//   留 6px 间隙      -> 滑条面板底边上限 = height - 36
		//   面板背景再外扩 2px -> volumeBottom 上限 = height - 38
		//   百分比文字占 10px（底边对齐 volumeBottom）
		this.volumeBottom = Math.max(this.volumeTop + 60, this.height - 38);

		this.listLeft = centerX - 170;
		// 基础右边界（无滚动条时列表的最大宽度）。滚动条可用时内容区会向左收缩 SCROLLBAR_WIDTH。
		this.listRight = this.volumeLeft - 10;
		this.listTop = 52;
		this.listBottom = this.volumeBottom;

		int buttonY = this.height - 30;
		int gap = 6;
		int listWidth = this.listRight - this.listLeft;
		// 三个按钮：退出 / 扫描 / 确认
		// 「重连」已并入「扫描」——见 onScan()
		int each = (listWidth - gap * 2) / 3;

		this.exitButton = Button.builder(Component.translatable("gui.radio-smile.exit"),
				b -> this.onClose())
				.bounds(this.listLeft, buttonY, each, 20).build();
		this.scanButton = Button.builder(Component.translatable("gui.radio-smile.scan"),
				b -> this.onScan())
				.bounds(this.listLeft + (each + gap), buttonY, each, 20).build();
		this.confirmButton = Button.builder(Component.translatable("gui.radio-smile.confirm"),
				b -> this.onConfirm())
				.bounds(this.listLeft + (each + gap) * 2, buttonY, each, 20).build();

		this.addRenderableWidget(this.exitButton);
		this.addRenderableWidget(this.scanButton);
		this.addRenderableWidget(this.confirmButton);

		// 「配对随身听」：放在页面<b>左上角</b>（用户指定位置在左边），
		// 与搜索框同一行。只有收音机界面有它——随身听界面自己不需要配对自己。
		//
		// 配对状态<b>不经过网络包</b>：方块实体把 {@code walkman_owner} 随 NBT
		// 同步给客户端，这里直接读。已配对时按钮置灰、文字改为「已配对随身听」，
		// 标题也会追加「（@某人 的随身听）」（见 displayTitle）。
		if (this.blockPos != null) {
			int pairWidth = 80;
			int pairX = Math.max(4, this.listLeft - pairWidth - 4);
			this.pairButton = Button.builder(this.pairButtonLabel(),
					b -> radiosmile.client.radio.ClientRadioNetwork.pairWalkman(this.blockPos))
					.bounds(pairX, 25, pairWidth, 18).build();
			this.addRenderableWidget(this.pairButton);
			this.refreshPairButton();

			// 「Magiclink」：与左侧的「配对随身听」<b>镜像对称</b>。
			//
			// 两者是同一对相反动作（配对 = 让机器替随身听出声；
			// Magiclink = 把节目取走），所以放在同一行、同一水平距离的两侧，
			// 中间隔着搜索框——一眼就能看出它们是一对。
			int magicWidth = pairWidth;
			int magicX = this.width - pairX - magicWidth;
			this.magicLinkButton = Button.builder(
					Component.translatable("gui.radio-smile.magiclink"),
					b -> this.onMagicLink())
					.bounds(magicX, 25, magicWidth, 18).build();
			this.magicLinkButton.setTooltip(net.minecraft.client.gui.components.Tooltip.create(
					Component.translatable("gui.radio-smile.magiclink.tip")));
			this.addRenderableWidget(this.magicLinkButton);
			this.refreshMagicLinkButton();
		} else {
			// 随身听界面：同一个位置（左上角，与搜索框同一行）放「断开连接」。
			//
			// 位置是刻意的——收音机界面那里是「配对随身听」，两个界面共用同一套
			// 布局，同一个位置放「配对 / 断开」这对相反动作，玩家不用重新找。
			//
			// 未配对时置灰而不是隐藏：按钮消失会让人以为界面坏了；
			// 灰着的按钮本身就在说明「现在没有连接可断」。
			int unpairWidth = 80;
			int unpairX = Math.max(4, this.listLeft - unpairWidth - 4);
			this.unpairButton = Button.builder(
					Component.translatable("gui.radio-smile.walkman.disconnect"),
					b -> radiosmile.client.radio.ClientRadioNetwork.unpairWalkman())
					.bounds(unpairX, 25, unpairWidth, 18).build();
			this.addRenderableWidget(this.unpairButton);
			this.refreshUnpairButton();
		}

		// 频道完全取自本方块：方块没设频道就是空置。
		// 不能回退到「客户端正在播放的频道」——那会让新方块显示上一个方块的选择。
		if (this.selectedId == null) {
			this.selectedId = "";
		}

		// 音量优先取方块实体 NBT 里的权威值（跨客户端一致），
		// 其次取本机缓存，都没有则 100%。绝不回退到其它方块的值。
		//
		// <b>读的是 RealVolume（设备音量），不是 volume（此刻的混音增益）</b>：
		// 滑块绑的永远是「这台机器设成多响」，待机（volume 0）时也该显示玩家
		// 设定的那个数，否则一进界面就看到 0%，像是被谁偷偷关掉了。
		//
		// <b>无方块界面（随身听）不覆盖</b>：那里的音量由服务端随
		// {@code S2C_WALKMAN_STATE} 回填（玩家 NBT 里的值），init 再写 1.0
		// 会把刚回填的值抹掉。
		if (this.blockPos != null) {
			float uiVolume = 1.0F;
			float mixVolume = 1.0F;
			boolean fromBlock = false;
			var level = net.minecraft.client.Minecraft.getInstance().level;
			if (level != null
					&& level.getBlockEntity(this.blockPos)
					instanceof radiosmile.block.entity.RadioBlockEntity be) {
				// 界面读 RealVolume（真实响度），混音读 volume（实际增益）：
				// 待机时前者是 80% 而后者是 0，两者本来就该不一样。
				// <b>不拿 LastVolume 回填</b>：那是给「设备唤醒」用的，
				// 界面照实显示设备音量（拖到底就是 0）。
				uiVolume = be.getRealVolume();
				mixVolume = be.getVolume();
				fromBlock = true;
			}
			if (!fromBlock) {
				mixVolume = radiosmile.client.audio.PcmSink.INSTANCE.volumeFor(this.blockPos.asLong());
				uiVolume = mixVolume;
			}
			// 同步到本机缓存，供混音使用
			radiosmile.client.audio.PcmSink.INSTANCE.setVolumeFor(this.blockPos.asLong(), mixVolume);
			// 界面自己保存一份：之后音量条只认这个值，不再逐帧反查混音器缓存
			this.currentVolume = uiVolume;
			ClientRadioPlayback.setBlockVolume(mixVolume);
		}

		this.rebuild();
		this.requestStationsThrottled();
		this.ensureSelectedVisible(true);
		// 随身听界面：构造时填的是随身听自己的音量；若此刻配对连得上，
		// 立刻改成方块的 RealVolume（否则第一帧会闪一下旧值）。
		this.syncVolumeFromTarget();
	}

	/**
	 * 让当前选中项在滚动区域内可见（进入界面时默认高亮并滚动到它）。
	 *
	 * @param snap {@code true} 时直接落到目标位置（进入界面无开场滑动）；
	 *             {@code false} 走缓动动画（键盘选台/点击选中）。
	 */
	private void ensureSelectedVisible(boolean snap) {
		if (this.listBottom <= this.listTop) {
			// 尚未布局（init 之前）：只记选择，init 末尾会重新对齐
			return;
		}
		int index = indexOf(this.selectedId);
		if (index < 0) {
			return;
		}
		int rowTop = index * ROW_STEP;
		int view = this.listBottom - this.listTop;
		if (rowTop < this.targetScroll) {
			this.targetScroll = rowTop;
		} else if (rowTop + ROW_HEIGHT > this.targetScroll + view) {
			this.targetScroll = rowTop + ROW_HEIGHT - view;
		}
		this.targetScroll = clampScroll(this.targetScroll);
		if (snap) {
			this.easedScroll = this.targetScroll;
			this.scroll = (int) Math.round(this.targetScroll);
		}
	}

	private int indexOf(String id) {
		if (id == null || id.isBlank()) {
			return -1;
		}
		for (int i = 0; i < this.shown.size(); i++) {
			if (id.equals(this.shown.get(i).id())) {
				return i;
			}
		}
		return -1;
	}

	/** 节流请求：短时间内重复重建界面时不重复打网络。 */
	private void requestStationsThrottled() {
		long now = System.currentTimeMillis();
		if (now - lastRequestMillis < 500L) {
			return;
		}
		lastRequestMillis = now;
		ClientRadioNetwork.requestStations();
	}

	// ---------------------------------------------------------------- 随身听配对

	/**
	 * 这台收音机是否已被<b>本玩家</b>的随身听占用。
	 *
	 * <p>判据直接读方块实体的 {@code walkman_owner}：方块实体本来就会把 NBT
	 * 同步给客户端，所以配对状态是「世界数据」而不是需要额外通道维持的会话状态。
	 * 读不到方块（区块未加载）时保守返回 {@code false}。
	 */
	protected boolean isPairedWithMe() {
		if (this.blockPos == null) {
			return false;
		}
		// <b>服务端权威状态优先</b>：界面的「已配对」严格等于
		// 「服务端认为我的随身听配对的就是这台」。
		//
		// 早期直接读方块的 walkman_owner：一旦方块上残留一条孤儿 owner
		// （服务端曾把刚配好的机器误判成「已失效」而解除配对，却没清方块标记），
		// 按钮就会永久变灰、连点都点不了，退出重进也一样。
		if (radiosmile.client.radio.ClientRadioNetwork.walkmanPairStateKnown()) {
			return radiosmile.client.radio.ClientRadioNetwork.isWalkmanPairedTo(this.blockPos);
		}
		// 旧服务端（没有下发配对状态）：退化为读方块上的 owner 标记
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		if (client.player == null || client.level == null) {
			return false;
		}
		if (!client.level.isLoaded(this.blockPos)
				|| !(client.level.getBlockEntity(this.blockPos)
						instanceof radiosmile.block.entity.RadioBlockEntity be)) {
			return false;
		}
		return client.player.getUUID().toString().equals(be.getWalkmanOwner());
	}

	/** 「配对随身听」按钮的文字：已配对时改为状态说明。 */
	private Component pairButtonLabel() {
		return Component.translatable(isPairedWithMe()
				? "gui.radio-smile.pair_walkman.paired"
				: "gui.radio-smile.pair_walkman");
	}

	/** 按当前配对状态刷新按钮（置灰 + 换文案）。幂等，可每 tick 调用。 */
	private void refreshPairButton() {
		if (this.pairButton == null) {
			return;
		}
		boolean paired = this.isPairedWithMe();
		this.pairButton.active = !paired;
		this.pairButton.setMessage(this.pairButtonLabel());
	}

	/**
	 * 这台机器现在能不能把节目交出去。
	 *
	 * <p><b>任何人都能做</b>——Magiclink 是「把这个台的内容取走」，
	 * 不该因为这台机器配着谁的随身听就被锁住（用户明确要求）。
	 *
	 * <p>「配对的人点了才静音」这条差异由服务端决定，不在按钮上体现：
	 * 机器归我 → 搬走内容并静音；无人配对 → 同样静音（默认点一下就是静音）；
	 * 归别人的随身听 → 照样能取内容，但不去动别人的机器。
	 *
	 * <p>「有没有可搬的东西」按<b>界面里选中的那一项</b>判断，不按方块 NBT：
	 * 点一下列表就算选好了，不必先按确定。这样「机器还是空台，但我已经点了
	 * 一个台」时按钮也是亮的，不会让人以为 Magiclink 只能搬「已保存」的内容。
	 */
	private boolean canMagicLink() {
		if (this.blockPos == null) {
			return false;
		}
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		if (client.level == null || !client.level.isLoaded(this.blockPos)) {
			return false;
		}
		if (!(client.level.getBlockEntity(this.blockPos)
				instanceof radiosmile.block.entity.RadioBlockEntity)) {
			return false;
		}
		return !this.selectedId.isBlank();
	}

	/** 按「界面里有没有选中一个台」刷新 Magiclink 的可用状态。幂等。 */
	private void refreshMagicLinkButton() {
		if (this.magicLinkButton == null) {
			return;
		}
		this.magicLinkButton.active = this.canMagicLink();
	}

	/**
	 * Magiclink：把<b>界面里选好的那个台</b>交给随身听，机器静音。
	 *
	 * <p>传的是 {@link #selectedId}（列表里高亮的那一项），<b>不是方块 NBT</b>：
	 * 玩家点了台就算数，不需要先按确定——确定是「把这台机器换成那个台」，
	 * Magiclink 是「把那个台塞给随身听」。否则「切到 B 没确定，Magiclink 搬走 A」
	 * 就成了界面与听感各说一套。
	 *
	 * <p>点完就关界面：台已经搬走了，留在这台空机器上只会看到一个
	 * 不再播放的频道名，容易误以为还在放。
	 * 服务端处理完会回推随身听状态，耳机那边随即起播（见
	 * {@code HeadphoneAudio#refresh}）。
	 */
	private void onMagicLink() {
		if (this.blockPos == null) {
			return;
		}
		// <b>关界面前把音量回写关掉</b>：服务端紧接着会把方块音量归零，
		// 而 onClose 的兜底同步会把界面里的旧值（100%）发回去，正好抹掉这次静音。
		this.suppressVolumeSyncOnClose = true;
		this.pendingVolumeSync = false;
		ClientRadioNetwork.magicLink(this.blockPos, this.selectedId);
		this.onClose();
	}

	/**
	 * 刷新「断开连接」的可用状态：<b>有配对才可点</b>。
	 *
	 * <p>判的是「配过对没有」（{@code isWalkmanPaired}，不看维度、不看距离）：
	 * 走出 15 格只是连接断了，配对还在——那种状态下按一下照样该能解绑，
	 * 否则玩家得先走回去才能断开，正是这个按钮要解决的问题。
	 *
	 * <p>服务端每次回推 {@code S2C_WALKMAN_STATE} 后都会走到这里
	 * （见 {@code WalkmanScreen#applyServerState}），所以断开成功后按钮会立刻变灰。
	 */
	protected void refreshUnpairButton() {
		if (this.unpairButton == null) {
			return;
		}
		this.unpairButton.active = radiosmile.client.radio.ClientRadioNetwork.isWalkmanPaired();
	}

	/**
	 * 滑块此刻代表<b>谁</b>的真实响度。
	 *
	 * <p>这是整块音量语义的判据，子类与基类都必须走它：
	 * <ul>
	 *   <li><b>收音机界面</b>（有方块）：永远是这台方块——「方块的 UI 绑的
	 *       永远是方块的真实响度」（用户明确要求）；</li>
	 *   <li><b>随身听界面</b>（无方块）：默认绑随身听自己；<b>配对且连得上</b>
	 *       时改绑那台方块（音频此刻由它出声），走远断开后又回到随身听自己
	 *       ——就是「类似手机上的设备音量」。</li>
	 * </ul>
	 *
	 * <p>判「连得上」而不是「配过对」：配对但走远时耳机接管，
	 * 滑块必须回到随身听自己的音量，否则拖了没反应。
	 */
	protected boolean volumeTargetsBlock() {
		return this.blockPos != null;
	}

	/** 滑块要写的方块坐标；随身听界面在配对连得上时返回那台机器。 */
	protected net.minecraft.core.BlockPos volumeBlockPos() {
		return this.blockPos != null ? this.blockPos : ClientRadioNetwork.walkmanPairedPosHere();
	}

	/**
	 * 跟随方块的真实响度：滑块绑的是它，别人（另一台界面 / 随身听）改了也要跟上。
	 *
	 * <p>拖动中除外——那时界面是权威值，跟着服务端回写会把滑块拽回去。
	 */
	protected void syncVolumeFromTarget() {
		if (this.draggingVolume || !this.volumeTargetsBlock()) {
			return;
		}
		if (System.currentTimeMillis() < this.volumeGraceUntil) {
			return;
		}
		net.minecraft.core.BlockPos pos = this.volumeBlockPos();
		if (pos == null) {
			return;
		}
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		if (client.level == null || !client.level.isLoaded(pos)
				|| !(client.level.getBlockEntity(pos)
						instanceof radiosmile.block.entity.RadioBlockEntity be)) {
			return;
		}
		float volume = be.getRealVolume();
		if (Math.abs(volume - this.currentVolume) < 0.001F) {
			return;
		}
		this.currentVolume = volume;
		// 只改这一路的混音增益：全局 {@code blockVolume} 是"不知道归属时的兜底"，
		// 随身听界面不该顺手把它改成某台方块的音量。
		radiosmile.client.audio.PcmSink.INSTANCE.setVolumeFor(pos.asLong(), volume);
	}

	/**
	 * 已配对时跟随方块的频道。
	 *
	 * <p>配对会把随身听选中的台写进方块；界面必须跟着变，否则会出现两个毛病：
	 * <ol>
	 *   <li>配对完成后界面还显示旧的台，看不到随身听到底选了哪个；</li>
	 *   <li>更糟的是点确认时客户端用「selectedId vs originalStationId」判断，
	 *       两者不一致就被当成换台发出去，服务端随即解除配对——
	 *       玩家只是点了个确认，配对就没了。</li>
	 * </ol>
	 *
	 * <p>玩家一旦在列表里点选（{@link #selectionDirty}），就不再拉回：
	 * 那正是他准备换台的操作。
	 */
	private void syncStationFromPairedBlock() {
		if (this.blockPos == null || this.selectionDirty || !this.isPairedWithMe()) {
			return;
		}
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		if (client.level == null || !client.level.isLoaded(this.blockPos)
				|| !(client.level.getBlockEntity(this.blockPos)
						instanceof radiosmile.block.entity.RadioBlockEntity be)) {
			return;
		}
		String station = be.getStation();
		if (station.equals(this.selectedId)) {
			// 始终让基准追上真相：确认时的「有没有换台」以它为准
			this.originalStationId = station;
			return;
		}
		this.selectedId = station;
		this.originalStationId = station;
		this.ensureSelectedVisible(true);
	}

	/**
	 * 界面标题。
	 *
	 * <p>收音机被自己的随身听配对后，标题追加「（@玩家名 的随身听）」，
	 * 让玩家一眼看出这台机器当前归谁控制；随身听界面覆写前由基类返回原名。
	 */
	protected Component displayTitle() {
		if (this.blockPos != null && this.isPairedWithMe()) {
			net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
			String name = client.player != null ? client.player.getName().getString() : "";
			return Component.translatable("gui.radio-smile.radio.title.paired", name);
		}
		return this.title;
	}

	@Override
	public void tick() {
		super.tick();
		if (this.searchBox != null) {
			this.searchBox.tick();
		}
		if (this.shown.size() != ClientRadioData.stations().size()
				|| (this.shown.isEmpty() && ClientRadioData.isLoaded())) {
			this.rebuild();
		}
		// 方块同步包随时可能到达（手动操作断开配对、随身听调音量/换台）
		this.refreshPairButton();
		this.refreshMagicLinkButton();
		this.syncVolumeFromTarget();
		this.syncStationFromPairedBlock();
	}

	/**
	 * 「扫描」按钮：只刷新电台列表，<b>正常播放时绝不重订阅</b>。
	 *
	 * <h2>为什么不在扫描里重连</h2>
	 * 曾经把重连并进扫描，想当然地认为「刷新 = 重新问一遍状态」。
	 * 但重订阅对<b>正在正常播放</b>的流是纯粹的伤害：
	 *
	 * <ol>
	 *   <li><b>网络直播流会拿到上游缓存</b>：每次重连都是全新 HTTP 连接，
	 *       上游从它自己的编码缓冲处开始发，于是重连后播放的是几秒前的旧内容，
	 *       与刚刚断开的位置对不上，听感是明显的<b>割裂</b>。</li>
	 *   <li><b>必然卡顿</b>：旧连接的抖动缓冲被清空，新连接又要重新攒到起播门槛，
	 *       中间那段空窗就是可听见的停顿。</li>
	 *   <li><b>本地文件也会跳</b>：重新 openSource() 会按时间轴重新定位，
	 *       虽然能对上，但仍然是一次无谓的播放中断。</li>
	 * </ol>
	 *
	 * 所以这里只做「刷新列表」这一件名正言顺的事。
	 * 真正需要重连的情况——播放失败、有错误码/超时——由
	 * {@code AutoSubscriber} 的失败检测负责，那里会判断确认失败后才重订阅。
	 */
	private void onScan() {
		// 刷新列表与计时基准（无节流：用户主动要求刷新）
		lastRequestMillis = 0L;
		ClientRadioNetwork.requestStations();
	}

	/**
	 * 「确定」时把<b>实际增益</b>对齐到滑块显示的音量。
	 *
	 * <p>滑块显示的是设备音量（{@code RealVolume}），正常情况下它与
	 * 实际增益 {@code volume} 相等。会分叉的全是<b>待机</b>：
	 * Magiclink / 换台之后，机器被临时关到 0，而玩家设定的设备音量还留着。
	 * 这时界面上看到的是「80%」而机器一声不响——按确定就把增益拉回 80%，
	 * 也就是玩家理解的「我设多少就该多响」。
	 *
	 * <p>不做的情况只有一种：<b>界面显示的就是 0</b>。那是玩家明确关掉的
	 * （手动待机）或者从没设过，「恢复」无事可做。
	 * <b>{@code LastVolume} 不参与这里</b>：它只负责「手动 0 音量的设备被程序
	 * 唤醒」——玩家在界面上看到 0 就是 0。
	 *
	 * <p>随身听界面在配对时同样走这里：那时滑块绑的就是那台方块。
	 */
	private void restoreRealVolumeOnConfirm() {
		if (!this.volumeTargetsBlock()) {
			return;
		}
		net.minecraft.core.BlockPos pos = this.volumeBlockPos();
		if (pos == null) {
			return;
		}
		net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
		if (client.level == null || !client.level.isLoaded(pos)
				|| !(client.level.getBlockEntity(pos)
						instanceof radiosmile.block.entity.RadioBlockEntity be)) {
			return;
		}
		float target = this.currentVolume;
		float actual = be.getVolume();
		// 界面显示 0：玩家明确关掉的，不恢复。
		if (target <= 0.001F || Math.abs(target - actual) < 0.001F) {
			return;
		}
		// 目标就是界面显示的音量（= 设备音量 RealVolume）：玩家设了多少就该多响。
		this.currentVolume = target;
		this.volumeGraceUntil = System.currentTimeMillis() + 600L;
		radiosmile.client.audio.ClientAudioPlayer.setVolume(pos, target);
		// 唯一允许把待机机器唤醒的地方：按「确定」= 明确的「我要听」。
		ClientRadioNetwork.setVolume(pos, target, true);
	}

	/**
	 * 确认。
	 *
	 * <p>选中了频道就同步给服务端并开始拉流；若选择被清空（再次点击已选中的项），
	 * 则视为「不播任何台」：停掉该方块的播放并清空 NBT 里的频道。
	 */
	private void onConfirm() {
		// 先把「实际音量」拉回玩家设定的设备音量（RealVolume），再处理换台。
		// 顺序无关，但放在最前面：下面有「频道没变就直接关界面」的早退分支。
		this.restoreRealVolumeOnConfirm();
		boolean hasSelection = this.selectedId != null && !this.selectedId.isBlank();
		if (this.blockPos != null) {
			if (hasSelection) {
				// 频道没变就【什么都不做】，尤其不要重新订阅。
				//
				// 早期无论是否换台都无条件 subscribeAudio：服务端会先 unsubscribe()
				// 再重新 openSource()，等于把正在播的流整条拆掉重建——
				// 本地文件是重新 seek（听感是跳一下），网络流则要【重新连接上游】，
				// 实测建连约 1 秒，这段空隙还会触发调台噪。
				// 用户只是点了下确认、什么都没改，就被中断一次，完全是多余的。
				boolean stationChanged = !this.selectedId.equals(this.originalStationId);
				if (!stationChanged) {
					// 选择与原频道一致：直接关界面，不打扰播放
					this.onClose();
					return;
				}
				ClientRadioNetwork.selectStation(this.selectedId, this.blockPos);
				radiosmile.client.radio.ClientIconLoader.request(this.selectedId);
				// 换台了才立即开始拉流，不必等再次右键
				ClientRadioNetwork.subscribeAudio(this.blockPos, this.selectedId);
			} else {
				// 空置：停止播放并清空方块记录的频道
				ClientRadioNetwork.unsubscribeAudio(this.blockPos);
				ClientRadioNetwork.clearStation(this.blockPos);
				radiosmile.client.audio.ClientAudioPlayer.stop(this.blockPos);
			}
		} else {
			// 无方块界面（随身听等子类）：选择只登记到服务端，不订阅、不播放
			this.onConfirmNoBlock(this.selectedId == null ? "" : this.selectedId);
		}
		// 确认完成：本次会话的自动唤醒已生效，后续 onClose 不再回滚
		this.volumeChangedAndWoke = false;
		this.onClose();
	}

	/**
	 * 无方块界面（{@code blockPos == null}）确认时的出口。
	 *
	 * <p>基类的无方块界面没有任何可确认的东西，默认空实现；
	 * 随身听界面覆写它，把选择登记到服务端的随身听条目。
	 *
	 * @param selectionId 选中的频道 id；空串 = 清空选择
	 */
	protected void onConfirmNoBlock(String selectionId) {
	}

	/**
	 * 用服务端返回的值刷新当前高亮的频道（随身听界面回填玩家 NBT 里的选择）。
	 *
	 * <p>玩家已经在列表里动过选择时不覆盖：服务端会因为「收音机侧的调音量」
	 * 回推状态，那不应该把用户正在挑选的项打回去。
	 */
	protected void applySelectedStation(String stationId) {
		if (this.selectionDirty) {
			return;
		}
		this.selectedId = stationId == null ? "" : stationId;
		this.originalStationId = this.selectedId;
		this.ensureSelectedVisible(true);
	}

	/**
	 * 用服务端返回的值刷新音量条（随身听界面回填玩家 NBT 里的真实响度）。
	 *
	 * <p><b>不写全局 {@code blockVolume}</b>：那是方块混音「不知道归属哪台机器」
	 * 时的兜底值，属于世界里的收音机；随身听的音量只该作用于耳机那条流
	 * （由 {@code HeadphoneAudio} 按自己的 key 设置）。
	 */
	protected void applyVolumeValue(float volume) {
		this.currentVolume = Math.max(0.0F, Math.min(1.0F, volume));
	}

	private void rebuild() {
		String query = this.searchBox == null ? "" : this.searchBox.getValue().trim().toLowerCase(Locale.ROOT);
		List<RadioStation> result = new ArrayList<>();
		for (RadioStation station : ClientRadioData.stations()) {
			if (query.isEmpty() || contains(station.name(), query) || contains(station.id(), query)) {
				result.add(station);
			}
		}
		this.shown.clear();
		this.shown.addAll(result);
		// 列表变短后位置要三处同步：渲染值、小数缓动值、目标值。
		// 只同步前两个会留下一个过大的 targetScroll，下一次滚轮会被拉回去跳变。
		this.scroll = clampScroll(this.scroll);
		this.easedScroll = clampScroll(this.easedScroll);
		this.targetScroll = this.scroll;
	}

	private static boolean contains(String value, String query) {
		return value != null && value.toLowerCase(Locale.ROOT).contains(query);
	}

	@Override
	public void render(GuiGraphics graphics, int mouseX, int mouseY, float partialTick) {
		this.renderBackground(graphics);
		graphics.drawCenteredString(this.font, this.displayTitle(), this.width / 2, 10, 0xFFFFFF);

		this.easeScroll();
		this.renderList(graphics, mouseX, mouseY);
		this.renderVolume(graphics);

		super.render(graphics, mouseX, mouseY, partialTick);
	}

	/**
	 * 把 {@link #scroll} 向 {@link #targetScroll} 缓动一帧。
	 *
	 * <p>插值按<b>真实帧间隔</b>归一（{@code 1 - e^(-speed*dt)}），帧率无关：
	 * 60 FPS 和 144 FPS 收到同样手感。不用 {@code partialTick}——那是游戏
	 * tick 内的插值系数，与渲染帧间隔无关。dt 设上限防切后台回来后一步跳到底。
	 */
	private void easeScroll() {
		long now = System.nanoTime();
		double dt = this.lastEaseNano == 0L ? 0.0 : (now - this.lastEaseNano) / 1.0E9;
		this.lastEaseNano = now;
		double diff = this.targetScroll - this.easedScroll;
		// 拖拽滚动条期间不缓动：滑块必须与鼠标 1:1（目标值由拖拽即时落到 easedScroll）。
		if (this.draggingScrollbar || Math.abs(diff) < 0.5) {
			this.easedScroll = this.targetScroll;
		} else if (dt > 0.0) {
			double alpha = 1.0 - Math.exp(-EASE_SPEED * Math.min(dt, 0.1));
			// 小数累积：剩余 1px 也照样逼近，不会像 int 累加那样卡死在中途。
			this.easedScroll += diff * alpha;
		}
		this.easedScroll = clampScroll(this.easedScroll);
		this.scroll = (int) Math.round(this.easedScroll);
	}

	private void renderList(GuiGraphics graphics, int mouseX, int mouseY) {
		int contentRight = effectiveListRight();
		graphics.fill(this.listLeft - 2, this.listTop - 2, contentRight + 2, this.listBottom + 2, 0x66000000);

		if (this.shown.isEmpty()) {
			Component empty = ClientRadioData.isLoaded()
					? Component.translatable("gui.radio-smile.empty")
					: Component.translatable("gui.radio-smile.loading");
			graphics.drawCenteredString(this.font, empty,
					(this.listLeft + contentRight) / 2, (this.listTop + this.listBottom) / 2 - 4, 0xA0A0A0);
			this.renderScrollbar(graphics);
			return;
		}

		graphics.enableScissor(this.listLeft, this.listTop, contentRight, this.listBottom);
		int rowTop = this.listTop - this.scroll;
		for (int i = 0; i < this.shown.size(); i++) {
			int top = rowTop + i * ROW_STEP;
			if (top + ROW_HEIGHT < this.listTop || top > this.listBottom) {
				continue;
			}
			RadioStation station = this.shown.get(i);
			// 只拉「即将画出来」的那几行：一屏十几行，滚动到哪拉到哪。
			// 幂等，且已有足够大的图会直接返回，所以每帧调用没有代价。
			radiosmile.client.radio.ClientIconLoader.request(station.id());
			boolean selected = station.id().equals(this.selectedId);
			// 悬停高亮避开滚动条轨道：轨道不算行的一部分
			boolean hoveredRow = mouseX >= this.listLeft && mouseX <= contentRight
					&& mouseY >= top && mouseY < top + ROW_HEIGHT;
			if (selected) {
				graphics.fill(this.listLeft, top, contentRight, top + ROW_HEIGHT, 0x884C8F4C);
				graphics.fill(this.listLeft, top, this.listLeft + 2, top + ROW_HEIGHT, 0xFF9BE09B);
			} else if (hoveredRow) {
				graphics.fill(this.listLeft, top, contentRight, top + ROW_HEIGHT, 0x33FFFFFF);
			}

			int textY = top + (ROW_HEIGHT - 8) / 2;
			int nameX = this.listLeft + 8;
			ResourceLocation icon = ClientRadioData.iconOf(station.id());
			ClientRadioData.IconSize iconSize = ClientRadioData.iconSize(station.id());
			if (icon != null && iconSize != null) {
				// 纹理是 32/64/128 档，要画成 16×16：
				// 用「目标宽高 + 源矩形 + 纹理总尺寸」这组参数，
				// 否则 uWidth 会被同时当成源宽度，64px 图只显示左上 1/4。
				graphics.blit(icon, nameX, top + 2, 16, 16, 0.0f, 0.0f,
						iconSize.width(), iconSize.height(),
						iconSize.width(), iconSize.height());
				nameX += 20;
			}

			// <b>右侧的频率/档位</b>（{@code rate}，未配置时显示 NETWORK）。
			//
			// 布局要点：给 rate 一个<b>固定右边界</b>，并且必须让开滚动条。
			// 早期写成 listRight - 8，而滚动条区间是 [listRight-5, listRight]，
			// 于是短文案（如 NETWORK）的右端正好压在滚动条下面，看起来像"没显示"。
			String rate = station.displayRate();
			int rateWidth = this.font.width(rate);
			// 右边界 = 当前有效内容区右边界 - 内边距
			int rateRight = contentRight - 4;
			int rateX = rateRight - rateWidth;

			String name = station.name() == null || station.name().isBlank() ? station.id() : station.name();
			// 名字区右边界要留出 rate 的空间（再留 8px 间隙）
			int nameMaxRight = rateX - 8;
			int nameBudget = Math.max(0, nameMaxRight - nameX);
			graphics.drawString(this.font, this.font.plainSubstrByWidth(name, nameBudget),
					nameX, textY, selected ? 0xFFFFFFFF : 0xFFE6E6E6, false);

			// rate 用稍暗的颜色：它是辅助信息，不该和频道名抢注意力。
			// 若名字预算被压到 0（行太窄），说明列表本身容不下两栏，
			// 此时仍然画 rate——它比名字更重要（用户明确要求看到它）。
			graphics.drawString(this.font, rate, rateX, textY,
					selected ? 0xFFC8F0C8 : 0xFF9FB8A8, false);
		}
		graphics.disableScissor();
		this.renderScrollbar(graphics);
	}

	/**
	 * 右侧滚动条：右侧 6px 宽的轨道。
	 *
	 * <ul>
	 *   <li>内容不可滚动：轨道灰色、滑块不画，不响应点击；</li>
	 *   <li>内容可滚动：滑块白色，轨道灰色，两者皆可交互（类浏览器滚动条）。</li>
	 * </ul>
	 *
	 * <p>渲染时预计算滑块几何，存入字段供点击/拖拽判定直接使用，避免重复计算
	 * 且保证「看到的」就是「能点的」。
	 */
	private void renderScrollbar(GuiGraphics graphics) {
		int content = this.shown.size() * ROW_STEP;
		int view = this.listBottom - this.listTop;
		// 不可滚动：完全不画滚动条，内容区保持满宽（effectiveListRight = listRight）
		if (view <= 0 || content <= view) {
			this.scrollbarThumbTop = -1;
			this.scrollbarThumbHeight = 0;
			this.scrollbarTrackX = this.listRight; // 占位，不会被点中
			this.scrollbarTrackTop = this.listTop;
			this.scrollbarTrackBottom = this.listBottom;
			return;
		}
		// 可滚动：灰色轨道 + 白色滑块，轨道位于内容区右侧（effectiveListRight 到 listRight 之间）
		int trackX = effectiveListRight();
		graphics.fill(trackX, this.listTop, this.listRight, this.listBottom, 0x33FFFFFF);
		int thumbHeight = Math.max(12, view * view / content);
		int travel = view - thumbHeight;
		int thumbTop;
		if (travel <= 0) {
			thumbTop = this.listTop;
		} else {
			double ratio = clampScroll(this.easedScroll) / (content - view);
			thumbTop = this.listTop + (int) Math.round(ratio * travel);
		}
		graphics.fill(trackX, thumbTop, this.listRight, thumbTop + thumbHeight, 0xFFFFFFFF);

		// 预计算几何存字段，供交互直接用
		this.scrollbarTrackX = trackX;
		this.scrollbarTrackTop = this.listTop;
		this.scrollbarTrackBottom = this.listBottom;
		this.scrollbarThumbTop = thumbTop;
		this.scrollbarThumbHeight = thumbHeight;
		this.scrollbarContent = content;
		this.scrollbarView = view;
		this.scrollbarTravel = travel;
	}

	private void renderVolume(GuiGraphics graphics) {
		graphics.fill(this.volumeLeft - 2, this.volumeTop - 2,
				this.volumeRight + 2, this.volumeBottom + 2, 0x66000000);

		int trackTop = this.volumeTop + 12;
		int trackBottom = this.volumeBottom - 12;
		int trackX = (this.volumeLeft + this.volumeRight) / 2 - 2;
		graphics.fill(trackX, trackTop, trackX + 4, trackBottom, 0x55FFFFFF);

		// <b>用界面自己保存的音量值</b>，不要每次渲染都去混音器（PcmSink）查。
		//
		// 混音器那张表是"混音当下用的值"，会被握手包、方块实体同步、
		// 自动订阅扫描轮流刷新；拖动过程中它有一小段时间落后于手指。
		// 每帧都去查它，音量条就会在拖动/扫描的瞬间抖或跳。
		// （历史上更糟：stop() 里的 clearVolumeFor() 会把记录删掉，
		// 于是点一次「扫描」音量条就跳到 100%。那个删除动作已经去掉，
		// 但"界面自持一份权威值"这个做法仍然是对的。）
		//
		// 界面里的 {@link #currentVolume} 才是这份 UI 的权威值：
		// 它在 init() 时从方块 NBT 读一次，之后由拖动/确认维护。
		float volume = this.currentVolume;
		int trackHeight = trackBottom - trackTop;
		// 与 {@link #VOLUME_STEPS} 档行程对齐：滑块只停在档位上，
		// 而不是显示任意中间值——否则"拖到 62%"这种位置会让人以为还能更细。
		int filled = Math.round(trackHeight * volume);
		graphics.fill(trackX, trackBottom - filled, trackX + 4, trackBottom, 0xFF7ED97E);

		int knobY = trackBottom - filled;
		graphics.fill(this.volumeLeft + 2, knobY - 2, this.volumeRight - 2, knobY + 2, 0xFFE0E0E0);

		int centerX = (this.volumeLeft + this.volumeRight) / 2;
		graphics.drawCenteredString(this.font, Component.translatable("gui.radio-smile.volume"),
				centerX, this.volumeTop + 1, 0xFFFFFF);
		// 百分比文字：<b>底边对齐 volumeBottom 而不越界</b>。
		// 字体高度 8px，再留 2px 内边距 => 起始 y = volumeBottom - 10，
		// 这样"100%"的底边正好落在 volumeBottom 上方 2px 处，不会贴到面板边框。
		graphics.drawCenteredString(this.font, Math.round(volume * 100) + "%",
				centerX, this.volumeBottom - 10, 0xC0C0C0);
	}

	@Override
	public boolean mouseClicked(double mouseX, double mouseY, int button) {
		if (button == 0) {
			if (mouseX >= this.volumeLeft - 2 && mouseX <= this.volumeRight + 2
					&& mouseY >= this.volumeTop && mouseY <= this.volumeBottom) {
				this.draggingVolume = true;
				this.updateVolumeFromMouse(mouseY);
				return true;
			}
			// 滚动条轨道必须先于行点击命中：轨道 [listRight-W, listRight] 落在
			// 列表区域之内，若先算行会把这次点击当成选台。
			if (this.dragScrollbarFrom(mouseX, mouseY)) {
				return true;
			}
			int contentRight = effectiveListRight();
			if (mouseX >= this.listLeft && mouseX <= contentRight
					&& mouseY >= this.listTop && mouseY <= this.listBottom
					&& !this.shown.isEmpty()) {
				int index = (int) ((mouseY - this.listTop + this.scroll) / ROW_STEP);
				if (index >= 0 && index < this.shown.size()) {
					String clicked = this.shown.get(index).id();
					// 再次点击已选中的项 = 取消选择（空置），便于「不选任何台」
					this.selectedId = clicked.equals(this.selectedId) ? "" : clicked;
					this.selectionDirty = true;
					return true;
				}
			}
		}
		return super.mouseClicked(mouseX, mouseY, button);
	}

	/**
	 * 点击落在可滚动滚动条的轨道上：
	 * <ul>
	 *   <li>点在<b>滑块（白）</b>上：无反应；但按住拖动 = 严格像素级跟随鼠标Y，
	 *       按下点即为计算原点（零延迟）。</li>
	 *   <li>点在<b>轨道空白（灰）</b>：单击 = 翻页一屏（有动画）；
	 *       长按 = 快速连续翻页（有动画）。</li>
	 * </ul>
	 *
	 * @return 本次点击被滚动条消费
	 */
	private boolean dragScrollbarFrom(double mouseX, double mouseY) {
		if (mouseX < this.scrollbarTrackX || mouseX > this.listRight
				|| mouseY < this.scrollbarTrackTop || mouseY > this.scrollbarTrackBottom) {
			return false;
		}
		if (!isScrollable()) {
			return false;
		}
		// 使用渲染时预计算的几何
		int thumbTop = this.scrollbarThumbTop;
		int thumbHeight = this.scrollbarThumbHeight;
		if (mouseY >= thumbTop && mouseY < thumbTop + thumbHeight) {
			// 点在滑块上：不跳变、不吸附，记录按下现场后进入自由拖拽
			// dragPressThumbTop 存「滑块顶端在轨道内的相对位置」(0~travel)，不是屏幕绝对坐标
			this.draggingScrollbar = true;
			this.dragPressMouseY = mouseY;
			this.dragPressThumbTop = thumbTop - this.scrollbarTrackTop;
			return true;
		}
		// 点在轨道空白处：翻页一屏（向鼠标方向），有动画
		this.pageScrollToward(mouseY);
		return true;
	}

	/** 内容高度超出可视区（滚动条处于可交互状态）。 */
	private boolean isScrollable() {
		return this.shown.size() * ROW_STEP > this.listBottom - this.listTop;
	}

	/** 当前列表内容区的有效右边界：可滚动时留出滚动条宽度，不可滚动时用最大宽度。 */
	private int effectiveListRight() {
		return isScrollable() ? this.listRight - SCROLLBAR_WIDTH : this.listRight;
	}

	/**
	 * 滑块<b>相对拖拽</b>：把「按下以来鼠标的移动量」按比例映射到滚动位置。
	 *
	 * <p>按下时记录鼠标位置与滑块位置，之后滑块只跟随<b>差量</b>移动——
	 * 按下瞬间位置不变（点在滑块上没有跳变），滑块到轨道两端即停（到头）。
	 * 整个滑块均可自由拖动，无方向限制。
	 */
	private void updateScrollFromRelativeDrag(double mouseY) {
		if (this.scrollbarTravel <= 0) {
			return;
		}
		double dy = mouseY - this.dragPressMouseY;
		double thumbTop = Math.max(0.0, Math.min(this.scrollbarTravel, this.dragPressThumbTop + dy));
		double ratio = thumbTop / this.scrollbarTravel;
		// 拖拽期间缓动被禁用（见 tickEase），三值同步落位保证滑块与鼠标 1:1
		this.targetScroll = ratio * (this.scrollbarContent - this.scrollbarView);
		this.easedScroll = this.targetScroll;
		this.scroll = (int) Math.round(this.targetScroll);
	}

	/**
	 * 轨道空白点击：向鼠标方向翻页一个可视区（有动画）。
	 * 长按时由 mouseDragged 重复调用，形成快速翻页。
	 */
	private void pageScrollToward(double mouseY) {
		if (this.scrollbarTravel <= 0) {
			return;
		}
		int view = this.scrollbarView;
		double thumbCenter = this.scrollbarThumbTop + this.scrollbarThumbHeight / 2.0;
		double newScroll = (mouseY < thumbCenter)
				? this.targetScroll - view
				: this.targetScroll + view;
		newScroll = Math.max(0.0, Math.min(this.scrollbarContent - view, newScroll));
		// 有动画：只改 targetScroll，由 easeScroll 缓动过去
		this.targetScroll = newScroll;
	}

	/**
	 * 键盘操作：上下方向键移动选择，Enter/小键盘 Enter 确认。
	 * 搜索框获得焦点时把按键让给输入框。
	 */
	@Override
	public boolean keyPressed(int keyCode, int scanCode, int modifiers) {
		if (this.searchBox != null && this.searchBox.isFocused()) {
			return super.keyPressed(keyCode, scanCode, modifiers);
		}
		// ESC = 取消：不保存未确认的音量，若本次拖动曾把待机机器唤醒则回滚回静音。
		if (keyCode == 256) { // ESC
			this.cancelOnClose = true;
			this.onClose();
			return true;
		}
		if (this.shown.isEmpty()) {
			return super.keyPressed(keyCode, scanCode, modifiers);
		}
		switch (keyCode) {
			case 265 -> { // UP
				this.moveSelection(-1);
				return true;
			}
			case 264 -> { // DOWN
				this.moveSelection(1);
				return true;
			}
			case 257, 335 -> { // ENTER, KP_ENTER
				this.onConfirm();
				return true;
			}
			default -> {
				return super.keyPressed(keyCode, scanCode, modifiers);
			}
		}
	}

	/** 在当前列表内上下移动选择，并保证可见。 */
	private void moveSelection(int delta) {
		if (this.shown.isEmpty()) {
			return;
		}
		int index = indexOf(this.selectedId);
		if (index < 0) {
			index = delta > 0 ? 0 : this.shown.size() - 1;
		} else {
			index = Math.floorMod(index + delta, this.shown.size());
		}
		this.selectedId = this.shown.get(index).id();
		this.selectionDirty = true;
		this.ensureSelectedVisible(false);
	}

	@Override
	public boolean mouseReleased(double mouseX, double mouseY, int button) {
		if (button == 0) {
			this.draggingScrollbar = false;
			if (this.draggingVolume) {
				this.draggingVolume = false;
				// 松手时补发最终音量，保证服务端拿到准确值
				this.flushVolumeSync();
			}
		}
		return super.mouseReleased(mouseX, mouseY, button);
	}

	@Override
	public boolean mouseDragged(double mouseX, double mouseY, int button, double dragX, double dragY) {
		// 拖拽滚动条后鼠标移出 6px 窄轨道仍然跟手：由 draggingScrollbar
		// 状态驱动，不再校验指针是否在轨道内；松手（mouseReleased）才结束。
		if (this.draggingScrollbar && button == 0) {
			this.updateScrollFromRelativeDrag(mouseY);
			return true;
		}
		if (this.draggingVolume && button == 0) {
			this.updateVolumeFromMouse(mouseY);
			return true;
		}
		return super.mouseDragged(mouseX, mouseY, button, dragX, dragY);
	}

	/**
	 * 从鼠标位置换算音量并<b>立即生效</b>。
	 *
	 * <p>拖动时不等「确认」：
	 * <ol>
	 *   <li>先本地即时应用（改声卡增益），听感无延迟</li>
	 *   <li>再发给服务端写回方块 NBT，但做节流——拖动一次会产生几十个事件，
	 *       全发会白占带宽；这里限制为每 {@value #VOLUME_SYNC_INTERVAL_MS} 毫秒最多一次，
	 *       并始终在松手时补发最终值（见 {@link #mouseReleased}）</li>
	 * </ol>
	 */
	private void updateVolumeFromMouse(double mouseY) {
		int trackTop = this.volumeTop + 12;
		int trackBottom = this.volumeBottom - 12;
		int trackHeight = trackBottom - trackTop;
		if (trackHeight <= 0) {
			return;
		}
		float raw = (float) ((trackBottom - mouseY) / trackHeight);
		raw = Math.max(0.0F, Math.min(1.0F, raw));

		// 按 {@link #VOLUME_STEP_PERCENT} 量化（5% 一格），避免连续值在拖动时抖动
		float volume = Math.round(raw * VOLUME_STEPS) / (float) VOLUME_STEPS;

		// 0) 界面自己的权威值先更新（音量条读它，不再反查混音器缓存）
		this.currentVolume = volume;
		this.volumeDirty = true;
		// 给「服务端回写 → 方块同步」留出时间，期间别用旧值反覆盖
		this.volumeGraceUntil = System.currentTimeMillis() + 600L;

		// 1) 本地立即生效（只作用于滑块绑定的那一路）
		net.minecraft.core.BlockPos target = this.volumeBlockPos();
		if (this.volumeTargetsBlock() && target != null) {
			// 方块的真实响度：同时驱动混音增益，听感无延迟。
			// <b>走唯一入口，不要只写 per-block 表</b>：
			// 混音里的节目按 {@code volumeFor(blockPos)} 取音量，而效果音在
			// 「不知道归属哪台机器」时会退到 {@code blockVolume}（最近一次设定的音量）。
			// 早期这里只写 per-block 表，{@code blockVolume} 就一直停在 1.0，
			// 于是静音之后节目没了、底噪照样按 60% 响（用户实测）。
			ClientRadioPlayback.setBlockVolume(volume);
			radiosmile.client.audio.ClientAudioPlayer.setVolume(target, volume);
		}
		// 随身听自己（未配对 / 断连）的音量不在这里处理：
		// 它走 {@link #sendVolumeToServer} → {@code HeadphoneAudio.refresh()}，
		// 由耳机那条流自己的 per-key 增益生效，不能污染方块混音的全局兜底值。

		// 2) 同步到服务端（节流 + 自动唤醒）
		// <b>拖动音量条从 0 拖到 >0 时，直接唤醒待机机器并开始订阅</b>（不用点确定）。
		// 判据：目标音量 > 0 且方块当前实际音量 = 0（待机）。
		boolean activate = false;
		if (this.volumeTargetsBlock() && target != null) {
			net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
			if (client.level != null && client.level.isLoaded(target)
					&& client.level.getBlockEntity(target) instanceof radiosmile.block.entity.RadioBlockEntity be) {
				if (volume > 0.0F && be.getVolume() <= 0.0F) {
					activate = true; // 从待机拖回有声 → 自动唤醒并订阅
					this.volumeChangedAndWoke = true;
				}
			}
		}
		this.syncVolumeThrottled(volume, activate);
	}

	/** 音量同步节流：拖动时每秒最多 10 次，松手时强制补发最终值。 */
	private void syncVolumeThrottled(float volume, boolean activate) {
		long now = System.currentTimeMillis();
		if (now - this.lastVolumeSyncAt < VOLUME_SYNC_INTERVAL_MS) {
			this.pendingVolumeSync = true;
			this.pendingVolumeSyncActivate = activate;
			return;
		}
		this.lastVolumeSyncAt = now;
		this.pendingVolumeSync = false;
		// 拖动中：设设备音量；如果 activate=true（从待机拖回有声）则允许唤醒。
		this.sendVolumeToServer(volume, activate);
	}

	/**
	 * 音量的服务端出口。
	 *
	 * <p>普通收音机界面把音量写回方块 NBT；随身听界面（无方块）覆写为
	 * 按「滑块此刻绑谁」写方块或随身听（见 {@code WalkmanScreen}）。
	 *
	 * @param activate 是否允许唤醒待机中的方块（拖动 / 关界面兜底为 false，
	 *                 按「确定」为 true）
	 */
	protected void sendVolumeToServer(float volume, boolean activate) {
		ClientRadioNetwork.setVolume(this.volumeBlockPos(), volume, activate);
	}

	/** 把尚未发出的最终音量立刻同步出去。 */
	private void flushVolumeSync() {
		if (!this.pendingVolumeSync) {
			return;
		}
		this.pendingVolumeSync = false;
		this.lastVolumeSyncAt = System.currentTimeMillis();
		// <b>必须发这份界面的权威值，不能发全局 {@code blockVolume}</b>。
		//
		// 那个全局字段的含义是「最后一次在<b>某台方块</b>界面上设定的音量」，
		// 而随身听界面（无方块）也会走到这里：早前它把自己当成方块，
		// 把「上一台收音机拖到的音量」当成随身听的音量发出去。
		// 于是「把某台机器拧到 0（待机）之后再开关一次随身听界面」＝
		// 把随身听自己的音量写成 0 —— 耳机那条流的增益随之变成 0，
		// 走远、拆方块、Magiclink 全都听不到声（用户实测）。
		// 关界面兜底同样是「只设音量」，不能把待机机器唤醒（activate=false）。
		boolean activate = this.pendingVolumeSyncActivate;
		this.pendingVolumeSyncActivate = false;
		this.sendVolumeToServer(this.currentVolume, activate);
	}

	/**
	 * 鼠标滚轮：在列表区域内<b>纯滚动</b>，不改变选中项。
	 *
	 * <p>选台走点击/方向键/回车。增量是 double 累积到 {@link #targetScroll}：
	 * 触控板一次给的小数行增量不会被 int 截掉，手感是连续的平滑滚动。
	 */
	@Override
	public boolean mouseScrolled(double mouseX, double mouseY, double delta) {
		if (mouseX < this.listLeft || mouseX > this.listRight
				|| mouseY < this.listTop || mouseY > this.listBottom) {
			return false;
		}
		if (this.shown.isEmpty()) {
			return false;
		}
		this.targetScroll = clampScroll(this.targetScroll - delta * ROW_STEP);
		return true;
	}

	private int clampScroll(int value) {
		int content = this.shown.size() * ROW_STEP;
		int view = this.listBottom - this.listTop;
		int max = Math.max(0, content - view);
		return Math.max(0, Math.min(value, max));
	}

	/** 滚动目标的像素级边界：与 int 版同一算式，保留小数（触控板累积增量）。 */
	private double clampScroll(double value) {
		int content = this.shown.size() * ROW_STEP;
		int view = this.listBottom - this.listTop;
		double max = Math.max(0, content - view);
		return Math.max(0.0, Math.min(value, max));
	}

	@Override
	public void onClose() {
		// ESC 取消：不发送待发音量、若曾唤醒则回滚回静音。
		if (this.cancelOnClose) {
			this.cancelOnClose = false;
			if (this.volumeChangedAndWoke && this.volumeTargetsBlock()) {
				net.minecraft.core.BlockPos pos = this.volumeBlockPos();
				if (pos != null) {
					net.minecraft.client.Minecraft client = net.minecraft.client.Minecraft.getInstance();
					if (client.level != null && client.level.isLoaded(pos)
							&& client.level.getBlockEntity(pos) instanceof radiosmile.block.entity.RadioBlockEntity be) {
						// 回滚到打开时的待机状态（音量=0）
						ClientRadioNetwork.setVolume(pos, 0.0F, false);
						radiosmile.client.audio.ClientAudioPlayer.setVolume(pos, 0.0F);
					}
				}
			}
			// 清理待发状态，不 flush
			this.pendingVolumeSync = false;
			this.pendingVolumeSyncActivate = false;
			this.volumeChangedAndWoke = false;
			super.onClose();
			return;
		}

		// 关闭界面时兜底再同步一次音量，避免有未发出的变更。
		//
		// <b>但只在真的拖过滑块时发</b>：滑块显示的是真实响度，而待机时实际增益是 0；
		// 打开界面看一眼就关，若照旧回写一次，就等于把待机中的机器重新唤醒
		// （用户会看到「我什么都没动，它自己响了」）。
		//
		// <b>Magiclink 例外</b>：那一下的静音是服务端刚设的，
		// 这里再按界面里的旧值回写一次，会把「点一下静音」变成「点一下没反应」。
		if (!this.suppressVolumeSyncOnClose && this.volumeDirty) {
			this.pendingVolumeSync = true;
			this.flushVolumeSync();
		}
		super.onClose();
	}

	@Override
	public boolean isPauseScreen() {
		return false;
	}
}
