# Smile's Radio

[English](README.md) | **简体中文**

Minecraft 1.20.1（Fabric）的**真正能播放广播的收音机**模组。放下收音机方块、右键选台，就能听到服务端配置的电台——本地歌单、网络电台、多人同步播放、空间化音效，以及信号中断时液晶屏上的 `NOSIGNAL` 提示。还能随身携带**随身听**、把它配对到收音机当遥控音箱，戴上**耳机**独自聆听。

## 功能

| 功能 | 说明 |
| --- | --- |
| 收音机方块 | 薄片机型，放置时朝向玩家，下方需有实心支撑 |
| 选台界面 | 搜索、滚动列表、音量滑块（5% 一档）、扫描、确认 |
| 音频来源 | 单曲循环 / 文件夹歌单 / txt 播放列表（本地 + 网络地址）/ MP3 直播流 |
| 多人同步 | 所有玩家听到同一时刻的同一内容 |
| 空间化 | 距离衰减（48 格）+ 恒功率左右声像 |
| 故障显示 | 红灯闪烁 + 液晶屏 `NOSIGNAL`；正常时显示频道频率 |
| 音频处理 | 逐曲响度归一化、网络音频下载 / 转 MP3 / 自动管理缓存 |
| 随身听 | 每个玩家自带的个人播放器（默认 Insert 键）；可配对到收音机当遥控音箱，状态随存档保存 |
| 耳机 | 头盔槽头戴耳机；降噪款会压低其余游戏音量；两款均支持 16 种颜色染色 |
| 频道图标 | 本地文件或图片 URL，服务端按需缩小后下发 |

## 安装

1. Minecraft **1.20.1** + Fabric Loader（≥ 0.20.1）+ [Fabric API](https://modrinth.com/mod/fabric-api)（≥ 0.92.12+1.20.1）。
2. 把 `radio-smile-1.1.1.jar` 放进客户端与服务端的 `mods/`。
3. 可选，仅客户端：装 **[Smile's Lib Box](https://github.com/Smile-Wood/Smiles-Lib-Box)** 获得游戏内配置界面，再装 [ModMenu](https://modrinth.com/mod/modmenu) 打开它。没装则直接改 `config/radio-smile-client.json`。
4. 非 MP3 音频（ogg / flac / wav …）需要 **ffmpeg** 在 `PATH` 中，或在 `stations.json` 的 `ffmpeg` 字段里指定绝对路径。

## 服务端配置：`config/radio-smile/stations.json`

位置在游戏根目录（全局唯一，不随存档变化）；旧版存档内 `serverconfig/radio-smile/` 的配置会自动迁移。首次启动会生成带保留 id `example` 的示例条目，改掉 `id` 即正式生效。每次启动会自动补齐缺失的顶层键，已有的键一个都不会被覆盖。

```json
{
  "ffmpeg": "",
  "targetLoudness": -19,
  "cache_limit_mb": 0,
  "max_concurrent_downloads": 5,
  "fast_download": false,
  "stations": [
    {
      "id": "fm907",
      "name": "杭州潮流音乐电台",
      "icon": "fm907.png",
      "file": "https://lhttp-hw.qtfm.cn/live/15318146/64k.mp3",
      "mode": "block",
      "rate": "FM90.7"
    },
    {
      "id": "mixlist",
      "name": "混合播放列表",
      "file": "mylist.txt",
      "mode": "sequence",
      "rate": "FM101.7"
    }
  ]
}
```

| 顶层字段 | 说明 |
| --- | --- |
| `ffmpeg` | 可执行文件路径；留空 = 使用 `PATH` 里的 |
| `targetLoudness` | 逐曲响度目标（LUFS，默认 `-19`，`0` 关闭）；本地曲目对齐网络电台，只衰减不放大 |
| `cache_limit_mb` | 缓存总量上限（MB）；`0`（推荐）= 按磁盘剩余空间自动决定 |
| `max_concurrent_downloads` | 同时下载数（默认 `5`），范围 `1`~`32` |
| `fast_download` | 下载前跳过逐条源的预校验（更快，但更不"礼貌"） |
| `http_audio` | 可选的 HTTP 高质量音频服务（BETA）——见 [`docs/HTTP_STREAMING.md`](docs/HTTP_STREAMING.md) |

| 频道字段 | 说明 |
| --- | --- |
| `id` / `name` / `file` | 唯一标识（`example` 保留）、显示名、文件 / 文件夹 / `.txt` 列表 / `http(s)` 流 |
| `icon` | `icons/` 下的文件名或图片 URL |
| `mode` | `block`/`single` 单曲循环、`sequence`/`order` 列表循环、`random`/`shuffle` 打乱；默认单曲循环 |
| `rate` | 液晶屏显示的频率；留空显示 `NETWORK` |
| `seed` | 打乱种子，不填按 id 派生，保证多人一致 |

目录结构：`stations.json`、`audio/`（音频与 txt 列表）、`icons/`、`cache/`（派生数据，可安全删除——转码产物在 `cache/baked/`，下载的音频与 txt 缓存在 `cache/remote/`）。

### txt 播放列表

把 `file` 指向 `.txt`（也支持 `.list` / `.m3u` / `.m3u8`），本地文件或**网络地址**（`https://…/list.txt`）皆可。首行是打乱开关（`false` / `true`），之后每行一个来源：

```text
false
song_a.mp3
folder/song_b.ogg
https://example.com/song.mp3
```

空行与 `#` 注释忽略；本地路径依次按 txt 所在目录 → `audio/` → 配置根目录查找。网络音频条目会下载、转码并缓存；直播流（没有 `Content-Length`）不能写进列表。网络 txt 列表在每次 `/radio reload` 时用 ETag/Last-Modified 做条件请求复检（304 = 直接复用本地副本），缓存格式与音频完全一致。启动检查发现放不出来的条目会自动注释掉并写明原因。

## 游戏内使用

| 操作 | 效果 |
| --- | --- |
| 放置收音机 | 自动朝向玩家 |
| **右键**收音机 | 打开选台界面（不会误放置方块） |
| 单击频道 / 滚轮 / ↑↓ | 选中；再次点击已选中项取消选择 |
| Enter / 音量滑块 / 扫描 | 确认 / 5% 一档 / 重新拉取电台列表 |
| **配对随身听**按钮 | 把自己的随身听绑到这台收音机（15 格内），收音机改为播放随身听的频道 |
| **Insert** 键（默认） | 打开个人随身听界面（选台 + 音量，不依赖任何方块） |
| MagicLink 按钮 | 把这台收音机的频道与音量复制到随身听 |

随身听**未配对**时戴着耳机，随身听的频道会在玩家自己耳边播放（不衰减）；一旦配对，声音回到收音机方块上。收音机方块的聆听范围为 **48 格**。故障时液晶屏显示 `NOSIGNAL`、红灯闪烁（仅网络电台）；本地文件缺失只记日志。

| 命令 | 权限 | 说明 |
| --- | --- | --- |
| `/radio reload` | 2 | 重载配置并重建所有订阅 |
| `/radio reload <频道>` | 2 | 只刷新一个频道，其他不断流 |
| `/radio play <频道> <序号>` | 2 | 跳到当前这一轮的第 n 首 |
| `/radio status` | 2 | 查看频道数、epoch 与 HTTP 音频服务状态 |
| `/reload` | 2 | 同样会重载电台配置 |

## 已知限制

- 网络直播流必须是 MP3、无法精确定位；不支持 HLS / HE-AAC。
- 非 MP3 本地音频依赖 ffmpeg；首次启动需等转码完成。
- 歌单换曲不是无缝的（解码器重建，有极短空隙）。

## 从源码构建

```bash
./gradlew build
# 产物：build/libs/radio-smile-1.1.1.jar
```

需要 JDK 17+。前置库 Smile's Lib Box 需本地可用（自行构建并发布到 mavenLocal，或像 CI 那样检出）。

## License

MIT，见 [LICENSE](LICENSE)。
