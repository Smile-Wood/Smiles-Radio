package radiosmile.client.config;

import radiosmile.SmileSRadio;
import radiosmile.client.audio.PcmSink;
import radiosmile.client.radio.ClientRadioNetwork;
import smile_libbox.api.ui.ConfigSpec;
import smile_libbox.api.ui.Ui;

/**
 * 构造配置界面的描述。
 *
 * <p>只填数据，渲染交给前置库的 {@code ConfigScreen}：行高、滚动、重置键等
 * 都由库实现，和原版控件一致。
 *
 * <p><b>数值项一律用 {@code number(...)}（boxOnly）</b>：这些值范围都很大
 * （带宽 8~1024、分块 512~65536、缓冲 200~5000），用滑条根本拖不准，
 * 所以只留数字输入框——没有滑条、也没有右侧的 T/≡ 切换键，控件列整条给输入框。
 * 键入时实时校验、非法标红，回车或关界面时写回。
 *
 * <p>每个控件都要给「当前值」和「默认值」两份：默认值用于右侧的重置键。
 */
public final class RadioConfigScreenFactory {
	private RadioConfigScreenFactory() {
	}

	public static Object create(Object parent) {
		RadioClientConfig config = RadioClientConfig.get();
		RadioClientConfig defaults = RadioClientConfig.defaults();

		ConfigSpec spec = new ConfigSpec(
				Ui.tr("config.radio-smile.title"),
				parent,
				() -> {
					config.save();
					// 开启 BETA 时立刻取一次握手密钥；关闭后清掉正在运行的 HTTP 流。
					radiosmile.client.audio.HttpAudioClient.onConfigChanged();
					ClientRadioNetwork.requestStations();
				});

		// ---- 流设置 ----
		ConfigSpec.Page stream = spec.page(Ui.tr("config.radio-smile.tab.stream"));

		stream.toggle("enableStreaming",
				Ui.tr("config.radio-smile.enableStreaming"),
				"",
				config.enableStreaming,
				defaults.enableStreaming,
				value -> config.enableStreaming = value);

		stream.number("maxBandwidthKbps",
				Ui.tr("config.radio-smile.maxBandwidth"),
				"",
				config.maxBandwidthKbps, 8, 1024,
				defaults.maxBandwidthKbps,
				value -> config.maxBandwidthKbps = value);

		stream.number("maxChunkBytes",
				Ui.tr("config.radio-smile.maxChunk"),
				"",
				config.maxChunkBytes, 512, 65536,
				defaults.maxChunkBytes,
				value -> config.maxChunkBytes = value);

		stream.number("bufferMillis",
				Ui.tr("config.radio-smile.buffer"),
				"",
				config.bufferMillis, 200, 5000,
				defaults.bufferMillis,
				value -> config.bufferMillis = value);

		// ---- Beta ----
		// 实验性/非常规路径集中放这里：默认全关，出问题只要「关掉这一页」。
		ConfigSpec.Page beta = spec.page(Ui.tr("config.radio-smile.tab.beta"));

		beta.toggle("useHttpAudio",
				Ui.tr("config.radio-smile.useHttpAudio"),
				"",
				config.useHttpAudio,
				defaults.useHttpAudio,
				value -> config.useHttpAudio = value);

		beta.toggle("fastIcon",
				Ui.tr("config.radio-smile.fastIcon"),
				Ui.tr("config.radio-smile.fastIcon.tip"),
				config.fastIcon,
				defaults.fastIcon,
				value -> config.fastIcon = value);

		// 调参试听：调 DiscChangeNoise 波形参数时不用真的等一首歌下载中断。
		// 配置页从 Mod Menu 也能开，主菜单里就能点——playDiscChange 走的是
		// 本模组自己的 PCM 声卡（听者正前方、电台总音量），不依赖玩家/世界。
		beta.footer(Ui.tr("config.radio-smile.discChange"), () -> {
			PcmSink.INSTANCE.start();
			PcmSink.INSTANCE.playDiscChange(null);
		});

		SmileSRadio.LOGGER.debug("配置界面已构建");
		return Ui.config(parent, spec);
	}
}
