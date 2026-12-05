# Smile's Radio

[English](README.md) | **简体中文**

Minecraft 1.20.1（Fabric）的**可播放广播的收音机方块**模组。放下收音机、右键选台，就能听到服务端配置的电台——本地歌单、网络电台、多人同步播放、空间化音效，以及故障时的液晶屏提示。

## 功能

| 功能 | 说明 |
| --- | --- |
| 收音机方块 | 薄片机型，放置时朝向玩家，下方需有实心支撑 |
| 选台界面 | 搜索、滚动列表、音量滑块（5% 一档）、扫描、确认 |
| 音频来源 | 单曲循环 / 文件夹歌单 / txt 重定向列表（本地 + 网络地址）/ MP3 直播流 |
| 多人同步 | 所有玩家听到同一时刻的同一内容 |
| 空间化 | 距离衰减（48 格）+ 恒功率左右声像 |
| 故障显示 | 红灯闪烁 + 液晶屏 `NOSIGNAL`；正常时显示频道频率 |
| 音频处理 | 逐曲响度归一化、网络音频下载 / 转 MP3 / 本地缓存 |

## 安装

1. Minecraft **1.20.1** + Fabric Loader（≥ 0.20.1）+ [Fabric API](https://modrinth.com/mod/fabric-api)（≥ 0.92.12+1.20.1）。
2. 把 `radio-smile-1.1.0.jar` 放进 `mods/`。
3. 可选，仅客户端：装 **smile_libbox** 获得游戏内配置界面，再装 [ModMenu](https://modrinth.com/mod/modmenu) 打开它。没装则直接改 `config/radio-smile-client.json`。
4. 非 MP3 音频（ogg / flac / wav …）需要 **ffmpeg** 在 `PATH` 中，或用配置里的 `ffmpeg` 字段指定绝对路径。

## 服务端配置：`config/radio-smile/stations.json`

位置在游戏根目录（全局唯一，不随存档变化）；旧版存档内 `serverconfig/radio-smile/` 的配置会自动迁移。

```json
{
  "ffmpeg": "",
  "targetLoudness": -19,
  "max_concurrent_downloads": 5,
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
| `max_concurrent_downloads` | 同时下载数（默认 `5`），范围 `1`~`32` |
| `cache_limit_mb` | 缓存总量上限；`0`（推荐）= 按磁盘剩余空间自动决定 |

| 频道字段 | 说明 |
| --- | --- |
| `id` / `name` / `file` | 唯一标识（`example` 保留）、显示名、文件 / 文件夹 / `.txt` / `http(s)` 流 |
| `icon` | `icons/` 下的文件名或图片 URL |
| `mode` | `block`/`single` 单曲循环、`sequence`/`order` 列表循环、`random`/`shuffle` 打乱；默认单曲循环 |
| `rate` | 液晶屏显示的频率；留空显示 `NETWORK` |
| `seed` | 打乱种子，不填按 id 派生，保证多人一致 |

目录结构：`stations.json`、`audio/`（音频与 txt 列表）、`icons/`、`cache/`（派生数据，可安全删除）。

### txt 播放列表

把 `file` 指向 `.txt`（也支持 `.list` / `.m3u` / `.m3u8`）：首行是打乱开关（`false` / `true`），之后每行一个来源。空行与 `#` 注释忽略；本地路径依次按 txt 所在目录 → `audio/` → 配置根目录查找。网络地址会下载、转码并缓存；直播流不能写进 txt。启动检查发现放不出来的条目会自动注释掉并写明原因。

## 游戏内使用

| 操作 | 效果 |
| --- | --- |
| 放置收音机 | 自动朝向玩家 |
| **右键** | 打开选台界面（不会误放置方块） |
| 单击频道 / 滚轮 / ↑↓ | 选中；再次点击已选中项取消选择 |
| Enter / 音量滑块 / 扫描 | 确认 / 5% 一档 / 重新拉取电台列表 |

聆听范围 **48 格**。故障时液晶屏显示 `NOSIGNAL`、红灯闪烁（仅网络电台）；本地文件缺失只记日志。

| 命令 | 权限 | 说明 |
| --- | --- | --- |
| `/radio reload` | 2 | 重载配置并重建所有订阅 |
| `/radio reload <频道>` | 2 | 只刷新一个频道，其他不断流 |
| `/radio play <频道> <序号>` | 2 | 跳到当前这一轮的第 n 首 |
| `/reload` | 2 | 同样会重载电台配置 |

## 已知限制

- 网络直播流必须是 MP3、无法精确定位；不支持 HLS / HE-AAC。
- 非 MP3 本地音频依赖 ffmpeg；首次启动需等转码完成。
- 歌单换曲不是无缝的（解码器重建，有极短空隙）。

## 从源码构建

```bash
./gradlew build
# 产物：build/libs/radio-smile-1.1.0.jar
```

需要 JDK 17+。更多说明见 [`docs/`](docs/)。

## License

MIT，见 [LICENSE](LICENSE)。
