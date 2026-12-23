# 整体架构

## 端到端数据流

两端（Android、Windows）共用同一套分句、识别与翻译流水线，只有最前端的**系统声音采集**与最末端的**悬浮窗渲染**按平台分别实现：

```text
系统 / 应用播放的声音（16 kHz 单声道 PCM）
  ├─ Android : AudioPlaybackCapture（录制其他 App 的媒体/游戏音频）
  └─ Windows : sysaudio.exe（WASAPI Loopback；默认播放设备，或 --pid 指定的应用进程树）
        │
        ▼
  Silero VAD（每 32 ms 一帧，输出“正在说话”的概率）
        │
        ▼
  Segmenter（将连续语音切分为句子）
    • 边听边出：说话期间每 0.7 s 输出一次草稿（当前句累积音频）
    • 停顿定稿：静音满 0.35 s 定稿；已说满 3 s 的长句，静音满 0.19 s 就定稿；单句最长 6 s，超长时在该句最长停顿处切分（停顿与单句上限都能在设置里改，未开 Jev 时用这两个值）
    • 短句等待：不足 0.4 s 的短语音先等最多 1.5 s，若继续开口则合并为同一句
    • Jev 断句（可选，独立开关）：满 5 s 或停顿 0.22 s 时先问 Jev 是否说完；未说完则继续蓄音，最长 10 s 强制切分。关掉只按停顿切，被限流时自动临时退回按停顿切
    • 暂停 / 继续：暂停先把说到一半的句子定稿，此后的音频帧在进入 VAD 前丢弃；继续时不重载模型，仍是同一个会话、同一段会议记录（只有「停止字幕」才结束会话并收尾这段记录）
        │
        ▼
  ASR 工作线程：ReazonSpeech zipformer（sherpa-onnx，int8 离线模型）
        │
        ▼
  MT 工作线程：用户自备的 OpenAI 兼容翻译接口（BYOK，流式请求）
    • 可选译文检查（独立开关）：发现明显误译时附带修正提示重译一次；检查可以走 Jev（免 key 的 OpenCode Zen），也可以走用户自己的 OpenAI 兼容接口（校验模型/地址/Key）
    • 可选 Hybrid 精修（独立开关）：定稿先把快速译文作为正式字幕显示；final-pass 线程再把「原文 + 初译」交给精修模型，改好就用同一句的新 revision 替换。精修失败或没有变化时保留快速译文
        │
        ▼
  悬浮字幕窗：灰色 = 草稿（随说话实时刷新），白色 = 定稿
```

---

## 模块与代码结构

仓库分为三个 Gradle 模块：跨平台核心 `:core`、Android 客户端 `:app`、桌面客户端 `:desktop`（Windows）。

### 1. 跨平台核心（`core/src/main/java/io/github/korenkrita/simulsub/`）

不依赖 Android SDK，由手机端与桌面端直接共用：

| 文件 | 职责 |
|---|---|
| `Segmenter.kt` | 语音分句状态机：周期草稿、停顿定稿、超长切分、短句合并等待、Jev / 本地标点断句协同 |
| `Pipeline.kt` | ASR 与 MT 双工作线程调度、过时草稿折叠、长句开头吞字补齐、滑动上文窗口、相同文本译文复用、过载保护；可选 final-pass 线程完成译文检查与 Hybrid 精修 |
| `TextNormalize.kt` | 识别与译文共用的文本归一化：汉字间空格、英文词两侧空格（中文保留/日语去掉）、汉字后半角标点转全角、东亚标点前后空格清理；缩写、小数和纯英文不动 |
| `SentenceEnds.kt` | 本地标点断句的句尾规则：句末标点算说完，逗号/顿号/省略号或日语句尾助词、中文连接词算没说完；免 key |
| `Translation.kt` | 翻译提示词构建（面向前缀缓存排布）、场景与术语表管理、支持语言列表、BYOK 流式客户端与关闭思考参数自动探测 |
| `Jev.kt` | TypeSafe Jev 客户端及「句尾是否说完」「译文是否译错」两个结构化判断定义，含按服务共享的 429 暂停状态 |
| `JudgeByok.kt` | 用用户自己的 OpenAI 兼容接口实现「译文是否译错」判断（断句仍只有 Jev 一条路） |
| `SessionLog.kt` | 会话使用记录（JSONL）后台异步写入，采用 `.part` 临时文件并在正常结束时原子转正 |
| `ServiceStatus.kt` | 运行时状态与错误提示定义 |
| `SetupOrder.kt` | 首次启动与配置引导顺序判定 |
| `CaptionColors.kt` | 自定义字幕配色的共用规则：HEX 解析与回显、草稿色与统计色按译文色推导、深色字不描阴影 |
| `Meeting.kt` | 持久化会议记录模型与 `MeetingStore`（每场 `<id>.json` + 可选 `<id>.wav`，历史列表/加载/删除）；可选 `recutLines` 保存精切版转写，`speaker/refined` 保存说话人与 Whisper 精修结果 |
| `Wav.kt` | 16 kHz 单声道 WAV 流式写入、PCM 8/16/24/32-bit 与 float 读取、混单声道/重采样、非 WAV 的 ffmpeg 解码入口 |
| `AudioTranscribe.kt` | 离线转写：复用 Segmenter/VAD/ASR/标点/归一化/同语种直出/逐句翻译；用于导入录音和从已存 WAV 重新转写（精切） |
| `Diarization.kt` | 说话人时间线对齐规则：严格多数归属、置信度阈值、按首次出现编号 |
| `Refine.kt` | Whisper 精修结果挂接：幻觉过滤、CJK 归一化、长度比例保护 |
| `Voiceprints.kt` | 本机声纹档案模型、256 维向量归一化/加权质心/余弦阈值+边际匹配、JSON 持久化 |
| `Minutes.kt` | 结构化纪要提示词、JSON 解析、证据 `id + quote` 确定性校验、可选的第二遍 LLM 复核、Markdown 渲染与 BYOK 生成调用 |

### 2. Android 客户端（`app/src/main/java/io/github/korenkrita/simulsub/`）

| 文件 | 职责 |
|---|---|
| `CaptionService.kt` | 前台服务：采集 `AudioPlaybackCapture` 音频、从 APK `assets` 加载模型、驱动 `Pipeline`、管理悬浮窗生命周期 |
| `Engines.kt` | `sherpa-onnx` 离线识别与 Silero VAD 的 Android 封装（模型在 APK 内不压缩存放，直接读取） |
| `CaptionOverlayView.kt` | 悬浮字幕视图、四角拖拽缩放与工具栏交互；整块/每行/无背景、文字描边、译文缩放与对齐 |
| `MainActivity.kt` | 首页与设置页界面 |
| `Prefs.kt` | 设置持久化与 Android Keystore 密钥加密 |
| `AppUpdater.kt` | GitHub Release 自动检查更新、多代理源回退下载、SHA-256 与同签名证书校验 |

### 3. 桌面客户端（`desktop/` 与 `tools/`）

基于 Compose Desktop 的 Windows 客户端：

| 文件 | 职责 |
|---|---|
| `tools/win-capture/sysaudio.cpp` | Windows 原生采集程序 `sysaudio.exe`：`--list` 列出有音频会话的应用，`--pid` 用进程回环抓一个应用树，默认抓默认播放设备并跟随设备切换；输出格式同上 |
| `Session.kt` | 对应 Android 的 `CaptionService`：管理 `sysaudio` 子进程、从应用资源目录 `models/` 加载识别模型、驱动流水线并支持运行中热更新设置 |
| `Engines.kt` | `sherpa-onnx` 的桌面端 JNI 封装 |
| `MeetingDesktop.kt` | 会议导入、精切重转写、重翻译、纪要生成与验收入口 |
| `OptionalModels.kt` | 可选组件按需下载/校验/解压（Node + onnxruntime-node + pyannote/WeSpeaker 模型；whisper.cpp + large-v3-turbo） |
| `DiarizationDesktop.kt` | 调用 Node 分离/声纹 worker、执行对齐、自动匹配与登记本机声纹 |
| `WhisperRefine.kt` | 按语言分段调用 whisper-cli 并把结果挂到字幕行 |
| `Overlay.kt` | 透明、置顶、可跨屏拖动与缩放的悬浮字幕窗口及工具栏；整块/每行/无背景、文字描边、译文缩放与对齐 |
| `App.kt` / `Ui.kt` | 主窗口（首页与设置）、「记录」页会议/可选模型/声纹界面、菜单栏 / 系统托盘图标、版本更新检查 |
| `Prefs.kt` | 桌面端设置持久化；API Key 经 DPAPI 加密存入 `keys.json` |
| `Main.kt` | 平台差异适配（`isWindows`）、系统代理与直连回退路由、Windows Skiko 软件渲染与系统证书库加载 |

---

## 草稿与定稿策略

- **过时草稿自动折叠**：识别队列中若积压了多份草稿，旧草稿会被直接合并丢弃，只识别最新一份。若在工具栏选择「说完再出」，则完全跳过草稿的识别与翻译，节省电量与 Token。
- **定稿绝不静默丢弃**：每一句定稿都会按顺序完成识别与翻译并显示。
- **长句开头吞字自动补齐**：语音较长时，离线识别模型偶发吞掉定稿开头的词。若检测到草稿已识别出的前半句在定稿中丢失，流水线会自动用草稿前半句补齐再拼接定稿后半句；接缝处若出现重复字词，可通过设置中的「去掉重复的字」开关消重（默认关闭）。
- **相同原文译文复用**：同一句话的草稿与定稿（或相邻草稿）识别出的文本与提示词完全相同时，直接复用上一次译文，不重复发起翻译请求。

---

## 过载保护

当识别或翻译速度持续跟不上语速时，流水线不会无限积压队列，而是按明确的三步策略停机排空：

1. **停止新采集**：当等待翻译的定稿累计音频时长超过 **30 秒** 时，立即停止采集新音频，并在悬浮窗提示过载。
2. **排空已收队列**：继续翻译已进入队列的定稿，最长等待 **60 秒**（用户手动点击停止则会立即结束）。
3. **清理与收尾**：超时或排空后，取消剩余未处理的句子与进行中的网络请求，释放模型资源，并在悬浮窗明确报告「全部翻译完」或「已放弃 N 句」；报告后不再有新字幕弹出。

---

## 延迟统计

每条字幕从采集到上屏的各阶段耗时都会记录在日志中（详见 [logs.md](logs.md)）。Android 端采集时间优先采用 `AudioRecord` 硬件时间戳；设备不支持硬件时间戳时回退为读取时间，并在耗时数字前标注 `~`。
