package radiosmile;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.SuggestionProvider;

import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import radiosmile.radio.PlaylistTimeline;
import radiosmile.radio.RadioStation;
import radiosmile.radio.RadioStationRegistry;

/**
 * {@code /radio reload}：重新加载电台配置并重置播放进度。
 * {@code /radio reload <频道>}：只刷新一个频道，其他频道不断流。
 * {@code /radio status}：报告频道数与计时基准。
 * {@code /radio play <频道> <序号>}：把某个频道跳到指定曲目的开头。
 *
 * <h2>为什么需要这条命令</h2>
 * 原版 {@code /reload} 只重载<b>数据包</b>（配方、战利品表、函数…）。
 * 本模组的配置放在存档的 {@code serverconfig/radio-smile/} 目录下，
 * 与数据包无关，因此 {@code /reload} 天然管不到它——
 * 服主改了 {@code stations.json} 之后只能重启服务器。
 *
 * <p>更隐蔽的一点是<b>播放进度</b>：进度由 {@code startEpochMillis} 决定
 * （{@code (now - epoch) % 时长}）。这个基准只在配置加载时重置，
 * 所以「重载后从头开始播」在早期版本里根本不成立，进度会一直延续旧的。
 *
 * <h2>命令形式</h2>
 * 用 {@code /radio <子命令>} 而不是几个平铺的顶层命令：
 * 后续要加 {@code /radio list}、{@code /radio stopall} 之类不会污染命令树。
 *
 * <h2>与 /reload 的关系</h2>
 * 两者都能触发配置重载（{@code /reload} 走资源重载监听器，见 {@link RadioReloadListener}），
 * 但这条命令是<b>显式、可确认</b>的：会回显频道数与新的计时基准，服主能立刻确认生效。
 */
public final class RadioCommand {
	private RadioCommand() {
	}

	public static void register() {
		CommandRegistrationCallback.EVENT.register((dispatcher, registryAccess, environment) ->
				register(dispatcher));
	}

	private static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
		LiteralArgumentBuilder<CommandSourceStack> root = Commands.literal("radio")
				// 权限等级 2：与 /reload 一致，普通玩家不能用
				.requires(source -> source.hasPermission(2));

		root.then(Commands.literal("reload")
				.executes(RadioCommand::reload)
				// 带频道名时只刷新那一个频道，其他频道不断流
				.then(Commands.argument("station", StringArgumentType.string())
						.suggests(STATION_SUGGESTIONS)
						.executes(RadioCommand::reloadStation)));
		root.then(Commands.literal("status").executes(RadioCommand::status));
		root.then(Commands.literal("play")
				.then(Commands.argument("station", StringArgumentType.string())
						.suggests(STATION_SUGGESTIONS)
						// <b>track 故意不给补全</b>。
						//
						// 曾经在这里按「1..N」逐条 suggest，带来两个问题：
						// <ul>
						//   <li>每敲一个字都要把该频道的曲目重算一遍
						//       （{@link RadioStationRegistry#resolveTracks}：目录扫描 +
						//       txt 列表解析 + 文件哈希；txt 里写的是网络地址时
						//       {@code parseCached} 首次还会同步下载）。补全是在
						//       服务端主线程上做的，等于「打字就卡服」；</li>
						//   <li>补全客户端按前缀过滤，输了 {@code 1} 之后列表只剩
						//       1/10/11/12/13/14，看上去像「序号显示成了一串数字」，
						//       比不给补全更让人困惑。</li>
						// </ul>
						// 序号范围由执行时的报错给出（{@code bad_track} 带 1..N），
						// 足够用，且不产生任何磁盘/网络访问。
						.then(Commands.argument("track", IntegerArgumentType.integer(1))
								.executes(RadioCommand::play))));

		dispatcher.register(root);
	}

	/** 重新加载配置（含计时基准重置）。 */
	private static int reload(CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		MinecraftServer server = source.getServer();

		// <b>扫描异步、reload 延后</b>：先在后台做 hash 对比与网络校验预热，
		// 扫完才回主线程执行正式 reload——命令线程不再被
		// 「每条网络地址一次 Range 请求」卡住好几秒。
		source.sendSuccess(() -> Component.translatable("command.radio-smile.reloading"), false);
		RadioStationRegistry.beginReloadScan(
				server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT),
				changed -> server.execute(() -> finishReload(source, changed)));
		return 0;
	}

	/**
	 * 异步扫描完成后的正式 reload（主线程执行；{@code changed}=配置相对上次加载有变化）。
	 *
	 * <p><b>无论有无变化都执行完整 reload</b>：计时基准一重置，正在听的订阅就必须
	 * 重建才能对齐新基准——只重置基准不重建，老听众停在原地、新加入的听众从头开始，
	 * 同一频道直接失步。扫描早已异步化，重建（重新打开文件）只是毫秒级操作，
	 * 没有值得为它引入「半套 reload」的理由。
	 * {@code changed} 只影响提示语：「无变化」时告诉服主这次纯粹是重置进度。
	 */
	private static void finishReload(CommandSourceStack source, boolean changed) {
		MinecraftServer server = source.getServer();

		RadioStationRegistry.load(server.getWorldPath(
				net.minecraft.world.level.storage.LevelResource.ROOT));

		// 关键：只改计时基准是不够的——已建立的订阅持有固定的文件指针，
		// 必须重建才能让所有人真正从新位置开始播（详见 AudioStreamManager#rebuildAll）。
		java.util.List<String> rebuilt = radiosmile.net.AudioStreamManager.rebuildAll();
		radiosmile.net.http.HttpAudioServer.reconfigure();
		radiosmile.net.http.HttpAudioServer.invalidateSources();

		// 通知客户端「哪些频道发生了跳变」：只有听这些频道的玩家才播调台噪。
		// 网络电台不在这份清单里（重载不动它的订阅），所以听网络台的玩家保持安静。
		notifyClientsReloaded(server, rebuilt);

		int count = RadioStationRegistry.stations().size();
		long epoch = RadioStationRegistry.startEpochMillis();
		String key = changed
				? "command.radio-smile.reloaded"
				: "command.radio-smile.reloaded_unchanged";
		source.sendSuccess(() -> Component.translatable(key, count, epoch), true);
	}

	/**
	 * {@code /radio reload <频道>}：只刷新一个频道。
	 *
	 * <p>不重载全局配置、不动计时基准，因此其他频道正在播的内容不受影响；
	 * 只有目标频道的时间轴会被重建，听它的玩家跳到新一轮的开头
	 * （首曲避开刚才那首，见 {@link PlaylistTimeline#of}）。
	 */
	private static int reloadStation(CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		String query = StringArgumentType.getString(context, "station");
		RadioStation station = findStation(query);
		if (station == null) {
			source.sendFailure(Component.translatable("command.radio-smile.play.unknown", query));
			return 0;
		}
		if (!RadioStationRegistry.reloadStation(station.id())) {
			source.sendFailure(Component.translatable("command.radio-smile.play.unknown", query));
			return 0;
		}
		int listeners = radiosmile.net.AudioStreamManager.rebuildStation(station.id());
		// 只重建 S2C 那边的订阅不够：走 HTTP 的听众拿到的是共享源里那条 ffmpeg 管道，
		// 不关掉的话它还会按旧时间轴继续推，这个台的重载等于没生效。
		// 关掉后客户端读到 EOF 会自己重连，拿到的就是按新配置建的源。
		radiosmile.net.http.HttpAudioServer.invalidateStation(station.id());
		source.sendSuccess(() -> Component.translatable(
				"command.radio-smile.reloaded_station", station.id(), listeners), true);
		return Math.max(1, listeners);
	}

	/**
	 * 通知在线客户端「服务端重载了哪些频道」。
	 *
	 * <p>客户端据此<b>只对真正被重建的频道</b>播一段调台噪、开一个静音窗，
	 * 把重建订阅造成的跳变盖住——否则听感就是「音乐突然跳到别的位置」，
	 * 比有噪声更难理解。
	 *
	 * <p><b>为什么要带频道清单</b>：重载从不动网络电台的订阅
	 * （{@code STREAMING_SUBS} 只是登记簿，音频由客户端直连上游），
	 * 那条链路一次跳变都没有。早期这里无条件广播空包，客户端一律响噪 + 静音窗，
	 * 于是网络台玩家在重载时会平白听到一段噪声
	 * （用户反馈：「网络电台不归本地重载底噪管」）。
	 *
	 * @param stationIds 本次被重建的频道；空集合表示"没有任何频道跳变"
	 */
	static void notifyClientsReloaded(MinecraftServer server,
			java.util.Collection<String> stationIds) {
		for (net.minecraft.server.level.ServerPlayer player : server.getPlayerList().getPlayers()) {
			radiosmile.net.AudioStreamManager.sendReloaded(player, stationIds);
		}
	}

	/** 频道名候选：按 id 补全（列表里的名字可能带空格，用引号亦可）。 */
	private static final SuggestionProvider<CommandSourceStack> STATION_SUGGESTIONS =
			(context, builder) -> {
				List<String> ids = new ArrayList<>();
				for (RadioStation station : RadioStationRegistry.stations()) {
					ids.add(station.id());
				}
				return SharedSuggestionProvider.suggest(ids, builder);
			};

	/*
	 * 曲目序号<b>不做补全</b>，这里只留一条注释说明为什么不提供——
	 * 免得以后有人「顺手加回来」，又把主线程上的目录扫描/列表解析带回来。
	 *
	 * 详见 register() 里 track 参数处的说明。
	 */

	/**
	 * {@code /radio play <频道> <序号>}：把这个频道跳到指定曲目的开头。
	 *
	 * <h2>怎么跳</h2>
	 * 播放位置是 {@code (now - 基准) + 频道偏移}，因此「跳曲」等价于给这个频道
	 * 算一个新的偏移，使位置正好落在目标曲目的起点（见
	 * {@link RadioStationRegistry#setStationShiftMillis}）。
	 * 偏移对全服生效，所有听这个频道的人会同时跳过去；
	 * 其他频道偏移为 0，不受影响。
	 *
	 * <p>目标取「最近的一次播放时机」：本轮还没播到就从本轮开始，已经过了就等下一轮，
	 * 保证按下去立刻能听到这首歌，而不是跳到它已经播完一半的位置。
	 */
	private static int play(CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		String query = StringArgumentType.getString(context, "station");
		int track = IntegerArgumentType.getInteger(context, "track");

		RadioStation station = findStation(query);
		if (station == null) {
			source.sendFailure(Component.translatable("command.radio-smile.play.unknown", query));
			return 0;
		}
		if (!RadioStationRegistry.isPlaylistStation(station)) {
			source.sendFailure(Component.translatable("command.radio-smile.play.not_playlist", station.id()));
			return 0;
		}

		List<Path> tracks = RadioStationRegistry.resolveTracks(station);
		PlaylistTimeline timeline = PlaylistTimeline.of(
				station.id(), tracks, radiosmile.radio.RadioStationRegistry.isRandomEffective(station),
				station.seed(), null);
		if (timeline == null || timeline.size() <= 0) {
			source.sendFailure(Component.translatable("command.radio-smile.play.no_audio", station.id()));
			return 0;
		}
		// <b>序号语义是刻意为之</b>：这里的 track-1 直接索引「本轮打乱后的顺序」，
		// 随机模式下与 txt 行序不一致。这是刻意设计——本功能面向顺序播放的频道
		// （按列表点歌），随机模式下序号没有稳定的对应关系，不做映射。
		if (track < 1 || track > timeline.size()) {
			source.sendFailure(Component.translatable(
					"command.radio-smile.play.bad_track", timeline.size()));
			return 0;
		}

		long epoch = RadioStationRegistry.startEpochMillis();
		long base = Math.max(0L, System.currentTimeMillis() - epoch);
		long roundTotal = Math.max(1L, timeline.roundTotalMillis());
		int roundNow = timeline.roundOf(base);
		long roundStartAbs = base - timeline.positionInRound(base);
		int target = track - 1;

		// 选「最近一次」目标曲目开头：本轮还没到就用本轮，过了就等下一轮。
		long targetAbs = roundStartAbs + roundTotal + timeline.trackStartMillis(roundNow + 1, target);
		for (int r = roundNow; r <= roundNow + 1; r++) {
			long candidate = roundStartAbs + (long) (r - roundNow) * roundTotal
					+ timeline.trackStartMillis(r, target);
			if (candidate >= base) {
				targetAbs = candidate;
				break;
			}
		}

		RadioStationRegistry.setStationShiftMillis(station.id(), targetAbs - base);
		int listeners = radiosmile.net.AudioStreamManager.rebuildStation(station.id());
		Path file = timeline.fileAt(timeline.roundOf(targetAbs), target);
		String fileName = file == null ? "?" : file.getFileName().toString();
		source.sendSuccess(() -> Component.translatable("command.radio-smile.play.started",
				station.id(), track, timeline.size(), fileName, listeners), true);
		return track;
	}

	/** 按 id（优先）或显示名找频道，大小写不敏感。 */
	private static RadioStation findStation(String query) {
		if (query == null || query.isBlank()) {
			return null;
		}
		String q = query.trim();
		for (RadioStation station : RadioStationRegistry.stations()) {
			if (station.id().equalsIgnoreCase(q)) {
				return station;
			}
		}
		for (RadioStation station : RadioStationRegistry.stations()) {
			if (station.name() != null && station.name().equalsIgnoreCase(q)) {
				return station;
			}
		}
		return null;
	}

	/**
	 * 只报告当前状态，不重载。
	 *
	 * <p>第二条回显专门报 HTTP 高质量音频服务（BETA）的状态。之所以值得单列一条：
	 * 「听不到 HTTP 音质」这个问题在实际排障里几乎都是配置问题而不是代码问题，
	 * 而 HTTP 链路是<b>可选</b>的——关掉它时服务端只打一句 INFO 就静默退回 S2C，
	 * 玩家侧完全看不出区别（听起来正常，只是音质不是高质量那档）。
	 * 让服主能用一条命令确认「现在是真没开，还是开了但没起来」，就不用去翻日志猜。
	 *
	 * <h2>三态为什么必须分开</h2>
	 * <ul>
	 *   <li><b>运行中</b>：给出实际监听端口。配置里写的端口是 0 时由系统分配，
	 *       只有报真实端口才能和客户端/防火墙对得上。</li>
	 *   <li><b>配置开了却没运行</b>：这是最常见、也最难自己想明白的一种——
	 *       {@code reconfigure()} 里启动失败只打一条 ERROR 然后 {@code stop()}，
	 *       服务端照常跑，只是悄悄退回 S2C。所以这里要明确说「去看日志」，
	 *       而不是笼统地报「未启用」，否则服主会去改配置，越改越糊涂。</li>
	 *   <li><b>配置也没开</b>：直接给出下一步动作（改 enabled 再 reload），
	 *       这是老存档升级后缺 {@code http_audio} 小节时的默认状态。</li>
	 * </ul>
	 *
	 * <p>返回值语义保持不变（仍是频道数）：命令返回值只影响红石/函数里的执行结果统计，
	 * HTTP 状态不该改变「这条命令成功与否」。
	 */
	private static int status(CommandContext<CommandSourceStack> context) {
		CommandSourceStack source = context.getSource();
		int count = RadioStationRegistry.stations().size();
		long epoch = RadioStationRegistry.startEpochMillis();
		source.sendSuccess(() -> Component.translatable(
				"command.radio-smile.status", count, epoch), false);

		// 三个键都带「HTTP 高质量音频服务：」前缀，是一条独立、自解释的状态行。
		if (radiosmile.net.http.HttpAudioServer.isRunning()) {
			int port = radiosmile.net.http.HttpAudioServer.port();
			source.sendSuccess(() -> Component.translatable(
					"command.radio-smile.status.http_on", port), false);
		} else if (RadioStationRegistry.httpAudio().enabled()) {
			// 配置说开、进程里却没有 server：启动阶段抛异常被 catch 掉了（端口占用、绑定地址非法等）。
			source.sendSuccess(() -> Component.translatable(
					"command.radio-smile.status.http_failed"), false);
		} else {
			source.sendSuccess(() -> Component.translatable(
					"command.radio-smile.status.http_off"), false);
		}
		return count;
	}
}
