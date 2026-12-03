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
 * </ul>
 */
public class RadioBlockEntity extends BlockEntity {
	private static final String KEY_STATION = "station";
	private static final String KEY_VOLUME = "volume";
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
	private float volume = 1.0F;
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

	public void setVolume(float volume) {
		this.volume = Math.max(0.0F, Math.min(1.0F, volume));
		this.setChanged();
		this.sync();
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
		if (!this.walkmanOwner.isBlank()) {
			tag.putString(KEY_WALKMAN_OWNER, this.walkmanOwner);
		}
	}

	@Override
	public void load(CompoundTag tag) {
		super.load(tag);
		this.station = tag.getString(KEY_STATION);
		this.volume = tag.contains(KEY_VOLUME) ? tag.getFloat(KEY_VOLUME) : 1.0F;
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
