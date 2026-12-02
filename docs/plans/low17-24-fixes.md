# 低优先级清单（低17–24）修法与状态

> 本文件是低17–24 的规划与实施记录，改一项更新一项。上轮已完成：高1–6、中7–16。

## 低17 `ensureHeadless()` 死代码 — 已修
- 文件：`IconLibrary`（原 566-575）。
- 修法：直接删除方法与调用。运行时设 `java.awt.headless` 不会改变已初始化的 GraphicsEnvironment，纯死代码。

## 低18 非正方形图标被拉伸 — 已修
- 原问题：`RadioScreen` 把非方形图标拉伸成 16×16。
- 修法（按用户指定）：
  1. **默认裁剪正中央、不缩放**：非方形图先取中心方形（`min(w,h)` 边长）；
  2. **非 2 的次幂**：将裁好的方形放大到最近的 2 的次幂，用双三次插值（高质量、允许模糊）；
  3. 落点：客户端 `ClientRadioData.acceptIcon` 解码后统一处理（HTTP 与 S2C 两条路都覆盖）；
     服务端 `IconLibrary.render` 同步改成「先中心裁剪再缩放」，省字节且保细节。
- `markNoBigger`（原图没有更大贴图的判定）用裁剪前的原始尺寸，不受裁剪影响。

## 低19 `sanitize` 纹理 id 冲突 — 已修
- 原问题：`ClientRadioData:184` 把 `a b` 与 `a_b` 都换成 `a_b`，图标互相覆盖。
- 修法：改百分号编码——`[a-z0-9_/.-]` 之外的字符替换为 `%hh`；`%` 自身也会被编码，故不可能碰撞。

## 低20 `previous.close()` 二次关闭 — 已修
- 原问题：`TextureManager.register` 内部已 safeClose 旧纹理，`ClientRadioData` 的手动 close 是第二次关（无害但注释理由错误）。
- 修法：删掉手动 `previous.close()`，改正 28-36 与 178-183 两处注释。

## 低21 下载中途失败删 target — 已修
- 原问题：released 后 `written != declared` 时直接 `Files.deleteIfExists(target)`，播放端可能正持有该文件（Windows 删不掉留半截）。
- 修法（按用户指定，实施细节）：
  1. **不删 target**：新增 `GrowingDownload.abortPublished()`——先把文件**截断到有效字节数**（关键：预分配让文件长度恒等于整首大小，任务移出 `GROWING` 后读端按文件长度判 EOF，不截的话零填充会被当音频推出杂音），再 `published=null + notifyAll` 让等待方看到失败；
  2. 播放端读到 EOF → `PlaylistAudioSource.advance()` → `swapTo()` 关闭旧源（释放文件句柄）→ 播下一首；
  3. 新增 `RemoteAudioCache.addAbortListener(Consumer<Path>)`；`AudioStreamManager` 注册监听，找出正在播该文件的订阅者（按文件名主干匹配下载产物/转码兄弟档），发新包 **`S2C_TRACK_ABORT`**（方块坐标 + 频道 id）；
  4. **客户端换碟声**：新类 `VinylStop`（把最近 1 秒播放的节目音频按指数衰减转速重放——黑胶搓停效果，音调随重采样下滑；无真实尾巴时用内置试听旋律），接入 `PcmSink`（`playDiscChange(BlockPos)`），正常路径与静音分支都渲染（跳曲常落在换曲过渡静音窗内）；文件本体无 `.proof`，启动清扫与缓存预算回收；
  5. 两处失败路径（长度校验不一致 + IOException）都走 `abortPublished()`。

## 低22 `/icon/<id>/<px>` 歧义 — 已修
- 原问题：px 只看路径最后一段纯数字，频道 id 以数字结尾（`x/128`）会被吃掉。
- 修法（按用户指定）：px 改为**传入参数** `?px=128`；hashonly 也统一走 `?hashonly`。
  旧路径形式继续兼容（老客户端），客户端新请求全部用 query 参数。

## 低23 `retain` 主线程遍历 `.remote` — 暂不修
- 用户指示先不修。作为交换，整理「`.remote` 目录与 mod 会遍历的全部文件类型及其作用」清单，见下方附录。

## 低24 S2C 图标无大小保护 — 已修
- 原问题：256 档 42KB 一包发完，多人同时请求是主线程序列化压力。
- 修法（按用户指定）：**分批传**——≤8KB 一包；8–32KB 分 4 片；>32KB 分 8 片（等分、末片可短）。
  包内加 `partIndex/partTotal`，客户端按 `stationId+px+hash` 组包，齐了才上屏；
  组包带时间戳，10 秒没凑齐丢弃，防漏包堆积。

---

## 附录：`.remote` 与 mod 遍历的文件类型清单（低23 交换项）

### `cache/remote/`（`.remote` 目录，`RemoteAudioCache`）
| 文件 | 作用 |
| --- | --- |
| `<id>.<ext>`（如 `a1b2.mp3`） | 下载完成的网络音频，`<id>` 是 URL 内容 hash。**有 `.proof` 才算完整缓存** |
| `<id>.tmp` | 下载中的临时文件（中12 预分配，声明大小；顺序/分片往里填）。发布时改名/复制成正式文件 |
| `<id>.proof` | 校验包：源 URL + 头部若干 KB hash + 总大小。在 = 完整可信；无 = 半截/崩溃残留，启动清扫直接删 |
| `ttf.tmp` | 分片下载的临时分片（同 `.tmp` 语义，任务取消时清理） |

**遍历时机**：启动清扫（首次解析 txt/resolveAll 触发）、`CacheBudget.enforceRemote`（每首下载完成后按预算压缩）、`retain()`（reload 时主线程，低23 不修的就是它）。

### 频道音频目录（`file` 指向的目录 / txt 同目录）
| 文件 | 作用 |
| --- | --- |
| `.mp3` | 唯一推流格式：本地曲目会被 `AudioTranscoder` 转码成 MP3（多个码率档），`PlaylistTimeline.fileAt` 只挑 MP3 |
| `.m4s/.flac/.ogg/.wav/.m4a/...` | 原始音频：只作为**转码输入**，下载完成后立即转 MP3；转码前不会出现在时间轴 |
| `<名>.txt` | 播放列表（`TxtPlaylist`）：`#` 注释、每行一个 URL 或相对路径；解析结果按「txt hash + 音频目录」缓存 |
| `/*` 任意其余扩展名 | `PlaylistTimeline`/`resolveTracks` 直接忽略 |

### 转码产物（与原文件同目录）
| 文件 | 作用 |
| --- | --- |
| `<名>.<128|192|256|320>.mp3` | 按码率档的 MP3 产物，`retier`/`mp3For` 按目标档挑；全部高于目标档才触发重编码 |
| `<名>.mp3.pending` / `.bak` | 转码原子替换的暂存与备份，启动时清理 |

### 图标（`IconLibrary`）
| 文件 | 作用 |
| --- | --- |
| `station.icon` 指向的本地 png/jpg | 图标源；本地键 = 路径+mtime+内容 hash，内容变缓存自然失效 |
| `cache/remote/icons/` 远程图标缓存 | 远程 URL 图标的落盘副本，带内容 hash |

### 配置
| 文件 | 作用 |
| --- | --- |
| `config/radio-smile.json`（服务端） | 频道定义：id/file/icon/rate/mode 等 |
| `config/...`（客户端） | `useHttpAudio`、`fastIcon` 等 |

## 状态总览
- 已修：低17/18/19/20/21/22/24
- 暂不修：低23（已用本附录交换）
