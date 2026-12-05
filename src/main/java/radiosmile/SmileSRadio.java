package radiosmile;

import net.fabricmc.api.ModInitializer;

import net.minecraft.resources.ResourceLocation;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;

import radiosmile.net.RadioNetworking;
import radiosmile.net.http.HttpAudioServer;
import radiosmile.radio.RadioStationRegistry;
import radiosmile.registry.ModBlockEntities;
import radiosmile.registry.ModBlocks;
import radiosmile.registry.ModCauldronInteractions;
import radiosmile.registry.ModItemGroups;
import radiosmile.registry.ModItems;
import radiosmile.registry.ModRecipes;

public class SmileSRadio implements ModInitializer {
	public static final String MOD_ID = "radio-smile";

	// This logger is used to write text to the console and the log file.
	// It is considered best practice to use your mod id as the logger's name.
	// That way, it's clear which mod wrote info, warnings, and errors.
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	/**
	 * 诊断日志：<b>不在调试环境里时是 DEBUG，在调试环境里升级成 INFO</b>。
	 *
	 * <h2>为什么不是纯 {@code LOGGER.debug}</h2>
	 * 按约定诊断日志都写成 DEBUG（正常玩家看不到）。但排障往往就是在 IDEA 里用
	 * Debug 模式跑 {@code runClient}——那时控制台只显示 INFO 及以上，DEBUG 只落进
	 * {@code run/logs/debug.log}，还得改日志配置或去翻文件才能看到。
	 * 所以「要不要出声」交给运行环境判断（见 {@link DebugMode}）：
	 * 挂着调试器就直接打到控制台，没挂就仍然是安静的 DEBUG。
	 *
	 * <p>用 SLF4J 的占位符写法调用，例如
	 * {@code SmileSRadio.debug("HTTP 握手：成功 耗时={}ms", millis)}。
	 * <b>不要</b>拿它替代真正的 INFO/WARN——那些行是给玩家和服主看的，
	 * 数量不该随环境变化。
	 */
	public static void debug(String format, Object... arguments) {
		if (DebugMode.verbose()) {
			LOGGER.info(format, arguments);
		} else {
			LOGGER.debug(format, arguments);
		}
	}

	@Override
	public void onInitialize() {
		// 方块必须先于物品注册：方块物品的构造需要方块实例。
		ModBlocks.register();
		ModBlockEntities.register();
		ModItems.register();
		// 必须在物品注册之后：要拿 HEADPHONES_NC 实例往炼药锅的水交互表里塞
		ModCauldronInteractions.register();
		ModRecipes.register();
		ModItemGroups.register();
		RadioNetworking.registerServer();

		// 服务端启动完成时加载电台配置：
		// 内部会校验音频哈希、更新清单，并<b>顺手按哈希预热 MP3 转码缓存</b>
		// （两者共用同一趟遍历，见 RadioStationRegistry#rebuildCacheIfChanged）。
		// 预热完成后玩家订阅即可直接流式传输，首个听众无需等待转码。
		ServerLifecycleEvents.SERVER_STARTED.register(server -> {
			// 记录 server 供 /reload 与命令使用（见 RadioReloadListener / RadioCommand）
			RadioReloadListener.setServer(server);
			// 远程频道换成本地缓存后要重发频道列表，必须能在后台线程拿到 server
			radiosmile.radio.RemoteStationFiles.setServer(server);
			// 随身听巡检（推送线程）需要玩家列表
			radiosmile.net.WalkmanRegistry.setServer(server);
			RadioStationRegistry.load(server.getWorldPath(
					net.minecraft.world.level.storage.LevelResource.ROOT));
			// 时长缓存预热（后台）：metadata.cache 冷启动时没有内容，
			// 不预热的话第一次订阅构建时间轴要在主线程逐首扫盘（0.75~1.5s/50 首）。
			RadioStationRegistry.kickDurationPreheat();
			HttpAudioServer.reconfigure();
		});

		// /reload（数据包重载）也要重新加载电台配置并重置播放计时基准。
		// 早期只监听 SERVER_STARTED，导致 /reload 对电台配置完全无效，
		// 而且【播放进度不会重置】——服主以为重载了，实际时间轴还接着旧基准跑。
		RadioReloadListener.register();

		// /radio reload：显式重载配置并重置播放进度（/reload 的语义太泛，
		// 且不保证与我们这条配置相关；给服主一条可确认的命令）。
		RadioCommand.register();

		// 音频推送不再依赖服务端 tick：由独立推送线程按自己的时钟驱动。
		// 之前的实现挂在 END_SERVER_TICK 上，掉 tick 或后台暂停都会导致断流。
		// 线程在第一次有订阅时惰性启动（见 AudioStreamManager）。
		radiosmile.net.AudioStreamManager.startPusher();

		// ---------------------------------------------------------------- 连接生命周期
		//
		// <b>服务端只对"连接"负责</b>：
		//
		//   玩家掉线 / 退出游戏 / 断网被判定为下线  → DISCONNECT → 清空该玩家全部订阅
		//   玩家重新连回服务器（算重新上线）        → JOIN       → 一切从零，客户端重新订阅
		//
		// 这里"清空订阅"是<b>唯一</b>的重置入口。它同时带来一个重要性质：
		// 玩家只要还连着服务器，就不会因为偶尔收不到上游音频而被踢掉订阅——
		// 那种情况客户端显示底噪 + NOSIGNAL；上游断流由 StreamAudioSource
		// 自动重连（指数退避）恢复，恢复后故障显示自动熄灭。
		net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.DISCONNECT.register(
				(handler, server) -> {
					var player = handler.getPlayer();
					if (player == null) {
						return;
					}
					// 上来就全清：包括音频源（网络流会 close 掉那条 HTTP 连接）。
					radiosmile.net.AudioStreamManager.unsubscribeAll(player);
					// 随身听：下线 = 人带着设备走开 → <b>只断连接</b>，
					// 收音机复位成待机（空选 + 保留 owner），两端 NBT 都不动；
					// 玩家重新上线时 onPlayerJoin 会把它切回去。
					radiosmile.net.WalkmanRegistry.onPlayerQuit(player);
					LOGGER.info("玩家 {} 已下线，已清理其全部音频订阅", player.getName().getString());
				});

		// 玩家上线（含重连回来）：订阅表里不该有它的残留。
		//
		// DISCONNECT 已经清过一次，这里是<b>幂等的保险</b>：
		// 服务端崩溃恢复、或 DISCONNECT 因异常没跑到时，残留订阅会让
		// "订阅数超限"误判、并让 AudioStreamManager 继续往一个已失效的连接发包。
		net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents.JOIN.register(
				(handler, sender, server) -> {
					var player = handler.getPlayer();
					if (player == null) {
						return;
					}
					radiosmile.net.AudioStreamManager.unsubscribeAll(player);
					// 随身听：上次下线把配对的收音机停在了待机，这里重新接上
					// （在范围内立刻切回去，够不着就等巡检），并回一次自身状态。
					radiosmile.net.WalkmanRegistry.onPlayerJoin(player);
					LOGGER.info("玩家 {} 已上线，音频订阅从零开始", player.getName().getString());
				});

		// 服务端停止时统一关闭所有音频源
		ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
			radiosmile.radio.RemoteStationFiles.setServer(null);
			radiosmile.net.WalkmanRegistry.setServer(null);
			HttpAudioServer.stop();
			radiosmile.net.AudioStreamManager.shutdown();
		});

		LOGGER.info("Smile's Radio 已加载");
	}

	public static ResourceLocation id(String path) {
		return new ResourceLocation(MOD_ID, path);
	}
}