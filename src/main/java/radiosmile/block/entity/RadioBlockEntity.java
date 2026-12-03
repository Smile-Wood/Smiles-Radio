package radiosmile.block.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;

import radiosmile.registry.ModBlockEntities;

/**
 * 收音机方块实体。
 *
 * <p>按需求保存：
 * <ul>
 *   <li>{@code station} 当前频道 id</li>
 *   <li>{@code volume} 本方块独立音量（0.0 ~ 1.0，最终仍会再乘原版音量，不会突破原版上限）</li>
 *   <li>{@code RealVolume} 玩家设定的设备音量（滑块值，随身听断开后回落到它）</li>
 *   <li>{@code LastVolume} 最后一次非 0 的设备音量（手动待机后唤醒回到它）</li>
 * </ul>
 */
public class RadioBlockEntity extends BlockEntity {
	private static final String KEY_STATION = "station";
	private static final String KEY_VOLUME = "volume";
	/**
	 * 玩家在这台机器上「设定」的音量（设备音量），与 {@link #volume} 分开存。
	 *
	 * <p>{@code volume} 是<b>此刻实际参与混音的增益</b>，可以被别人临时改写
	 * （随身听配对期间由随身听控制）；{@code RealVolume} 是玩家自己拧出来的那个数，
	 * 相当于手机上的「设备音量」：蓝牙音箱连上来时音量被对方接管，
	 * 断开之后又回到连接前的那个位置。
	 *
	 * <p>名字照需求方给的写法（大写开头），不做驼峰改写。
	 */
	private static final String KEY_REAL_VOLUME = "RealVolume";
	/**
	 * 玩家<b>最后一次设定过的非 0 响度</b>（设备音量的历史值）。
	 *
	 * <p>为什么不能只用 {@link #KEY_REAL_VOLUME}：手动待机是「把滑块拖到底」，
	 * 那一下会把 {@code RealVolume} 也写成 0。可待机只是这台机器<b>此刻不出声</b>，
	 * 并不代表玩家把它调成了「永远 0 格」——下次打开界面、或者程序主动把电台
	 * 激活起来（配对借喇叭、重新选台）时，默认应该回到<b>待机之前</b>的那个位置。
	 * 所以另存一份，只在「界面被打开、且当时音量不为 0」时刷新，
	 * 不会被拖动过程里的 0 覆盖掉。
	 */
	private static final String KEY_LAST_VOLUME = "LastVolume";
	/**
	 * 占用这台收音机的随身听主人（玩家 UUID 字符串）；空串 = 未配对。
	 *
	 * <p>配对关系<b>两端各记一半</b>：玩家 NBT 记「配到哪台方块」，
	 * 方块 NBT 记「归哪个玩家」。方块实体本来就会把 NBT 同步给客户端，
	 * 因此界面直接读这个字段就能把「配对随身听」按钮置灰、给标题追加归属，
	 * 不需要额外的状态推送包。
	 */
	private static final String KEY_WALKMAN_OWNER = "walkman_owner";

	private String station = "";
	/** 实际混音增益。谁都可能改它（含随身听临时接管），不代表玩家的设定。 */
	private float volume = 1.0F;
	/** 玩家设定的设备音量（滑块值）。只有玩家自己动滑块时才改。 */
	private float realVolume = 1.0F;
	/**
	 * 最后一次「非 0」的设备音量，见 {@link #KEY_LAST_VOLUME}。
	 *
	 * <p>手动待机会把 {@code realVolume} 写成 0，唤醒时用这个值回到待机前的位置。
	 */
	private float lastVolume = 1.0F;
	/**
	 * 占用这台收音机的随身听主人（玩家 UUID 字符串）；空串 = 未配对。
	 *
	 * <p><b>{@code volatile} 不是可选项</b>：这个字段会被<b>推送线程</b>
	 * （{@code WalkmanRegistry.sweep} 的旧实现）读取，而写入发生在主线程。
	 * 没有 volatile 就没有 happens-before，推送线程可能一直读到旧值 {@code ""}，
	 * 把刚配对好的机器判成「不归自己」——实测就是这么解除配对的。
	 * 现在判定已全部搬回主线程，这个修饰符作为双保险保留。
	 */
	private volatile String walkmanOwner = "";

	/**
	 * 客户端专用的「故障」显示状态：非 0 表示当前放不出来，值就是
	 * {@link radiosmile.net.AudioStatus} 的状态码。
	 *
	 * <p><b>不入 NBT、不参与同步</b>：它是每个客户端各自观察到的结果
	 * （A 走远了听不到、B 还听得到），不是方块的客观属性；
	 * 由客户端收到 {@code S2C_AUDIO_STATUS} 后自行写入，
	 * 供 {@code RadioBlockEntityRenderer} 决定红灯与液晶屏。
	 */
	private int clientFaultStatus;

	public int getClientFaultStatus() {
		return this.clientFaultStatus;
	}

	/** 由客户端调用：记录/清除故障显示状态。 */
	public void setClientFaultStatus(int status) {
		if (this.clientFaultStatus == status) {
			return;
		}
		this.clientFaultStatus = status;
		// 只是视觉状态，不需要 setChanged（不写盘）也不需要 sync（不跨端同步）
	}

	public RadioBlockEntity(BlockPos pos, BlockState state) {
		this(ModBlockEntities.RADIO, pos, state);
	}

	public RadioBlockEntity(BlockEntityType<?> type, BlockPos pos, BlockState state) {
		super(type, pos, state);
	}

	public String getStation() {
		return this.station;
	}

	public void setStation(String station) {
		this.station = station == null ? "" : station;
		this.setChanged();
		this.sync();
	}

	public float getVolume() {
		return this.volume;
	}

	/** 改实际混音增益。<b>不动 RealVolume</b>：这是「此刻多响」，不是玩家的设定。 */
	public void setVolume(float volume) {
		this.volume = Math.max(0.0F, Math.min(1.0F, volume));
		this.setChanged();
		this.sync();
	}

	/** 玩家设定的设备音量（滑块值）。 */
	public float getRealVolume() {
		return this.realVolume;
	}

	/** 改玩家的设备音量。<b>不连带改实际增益</b>，两者由调用方决定怎么对齐。 */
	public void setRealVolume(float realVolume) {
		this.realVolume = Math.max(0.0F, Math.min(1.0F, realVolume));
		this.setChanged();
		this.sync();
	}

	/**
	 * 最后一次非 0 的设备音量（待机前的音量）。
	 *
	 * <p>唤醒 / 恢复响度时优先用它：{@code RealVolume} 可能已经被「手动待机」
	 * 写成 0，而玩家真正设定的那个位置在这里。
	 */
	public float getLastVolume() {
		return this.lastVolume;
	}

	/** 记录待机前的音量。<b>只接受非 0 值</b>：0 是待机瞬态，不是设定。 */
	public void setLastVolume(float lastVolume) {
		float clamped = Math.max(0.0F, Math.min(1.0F, lastVolume));
		if (clamped <= 0.001F || Math.abs(clamped - this.lastVolume) < 0.001F) {
			return;
		}
		this.lastVolume = clamped;
		this.setChanged();
		this.sync();
	}

	/**
	 * 这台机器「该以多响开始放」：待机后唤醒时的目标音量。
	 *
	 * <p>优先级：待机前的音量 → 当前设备音量 → 满音量。
	 * 前两个都是 0 时只能给 1.0——否则「配对成功了却一声不响」。
	 */
	public float resumeVolume() {
		if (this.lastVolume > 0.001F) {
			return this.lastVolume;
		}
		if (this.realVolume > 0.001F) {
			return this.realVolume;
		}
		return 1.0F;
	}

	/** 占用这台收音机的玩家 UUID 字符串；空串 = 未配对。 */
	public String getWalkmanOwner() {
		return this.walkmanOwner;
	}

	/** 设置占用者；传空串表示解除配对。客户端也要能读到（NBT 随方块同步）。 */
	public void setWalkmanOwner(String owner) {
		String value = owner == null ? "" : owner;
		if (this.walkmanOwner.equals(value)) {
			return;
		}
		this.walkmanOwner = value;
		this.setChanged();
		this.sync();
	}

	private void sync() {
		if (this.level != null && !this.level.isClientSide) {
			this.level.sendBlockUpdated(this.worldPosition, this.getBlockState(), this.getBlockState(), 3);
		}
	}

	@Override
	protected void saveAdditional(CompoundTag tag) {
		super.saveAdditional(tag);
		tag.putString(KEY_STATION, this.station);
		tag.putFloat(KEY_VOLUME, this.volume);
		tag.putFloat(KEY_REAL_VOLUME, this.realVolume);
		tag.putFloat(KEY_LAST_VOLUME, this.lastVolume);
		if (!this.walkmanOwner.isBlank()) {
			tag.putString(KEY_WALKMAN_OWNER, this.walkmanOwner);
		}
	}

	@Override
	public void load(CompoundTag tag) {
		super.load(tag);
		this.station = tag.getString(KEY_STATION);
		this.volume = tag.contains(KEY_VOLUME) ? tag.getFloat(KEY_VOLUME) : 1.0F;
		// 旧存档没有这个字段：那时只有 volume，就把它当成玩家的设定值
		this.realVolume = tag.contains(KEY_REAL_VOLUME) ? tag.getFloat(KEY_REAL_VOLUME) : this.volume;
		// 没有 LastVolume（旧存档）：设备音量非 0 就直接沿用它，否则回落到满音量
		this.lastVolume = tag.contains(KEY_LAST_VOLUME) ? tag.getFloat(KEY_LAST_VOLUME)
				: (this.realVolume > 0.001F ? this.realVolume : 1.0F);
		this.walkmanOwner = tag.contains(KEY_WALKMAN_OWNER) ? tag.getString(KEY_WALKMAN_OWNER) : "";
	}

	@Override
	public CompoundTag getUpdateTag() {
		CompoundTag tag = new CompoundTag();
		this.saveAdditional(tag);
		return tag;
	}

	@Override
	public ClientboundBlockEntityDataPacket getUpdatePacket() {
		return ClientboundBlockEntityDataPacket.create(this);
	}
}
