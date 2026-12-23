# 会议记录、录音与纪要

Windows 端的「记录」页集成了持久化会议记录、录音、后处理、说话人分离/声纹、Whisper 精修和结构化纪要；安卓端目前仍只有使用记录，核心存储/解码/纪要/对齐算法已放在 `core` 里，后续可复用。

## 文件位置与格式

会议保存在便携程序旁边的 `data\meetings\`（源码运行时为项目根的 `data\meetings\`；旧版的 `%APPDATA%\SimulSub` 数据会在首次启动时整体移过来）：

| 文件 | 内容 |
|---|---|
| `<id>.json` | `MeetingRecord`：标题、开始时间、时长、源/目标语言、场景、引擎、逐句 `lines`、录音文件名、是否导入、纪要 Markdown 与生成时间、可选精切版 `recutLines`、说话人标签 `speaker` / `speakerNames`、Whisper 精修 `refined` 与时间/引擎 |
| `<id>.wav` | 16 kHz 单声道 16-bit PCM 录音（可选；1 小时约 115 MB） |

- 每次开始字幕默认创建一条会议记录（可在「记录」页关闭）；停止字幕时写入 `lines` 和 `wav`。
- 录音按捕获循环实时写入，暂停期间不写；切换音频来源会继续写入同一条会议，只留切换空档。
- 历史列表按开始时间倒序；删除会议会一并删除其录音文件。
- 转写时间轴以该次会话第一帧为 0；导入录音以文件开头为 0。

每条 `MeetingLine` 除 `id/startMs/endMs/source/target` 外还有可选的 `speaker`（1 开始的说话人编号，`null` 表示未归属/歧义）和 `refined`（Whisper 精修原文，原始 `source` 始终保留）。

## 导入录音

「记录 → 导入录音…」支持：

- **WAV**（8/16/24/32-bit PCM 或 32-bit float，单/多声道，任意采样率）直接在本机解码、混单声道并重采样到 16 kHz；
- **MP3** 直接在本机用 JLayer 解码（支持 ID3/VBR、单/双声道，自动混单声道并重采样到 16 kHz），不需要 ffmpeg；
- **M4A / FLAC / OGG** 需要 `ffmpeg` 在 `PATH` 中，用它解码为 16 kHz 单声道 `f32le`。

导入流程：

1. 用当前设置里的识别引擎（SenseVoice 或 Qwen3-ASR）、标点模型、场景与术语表离线转写；
2. 按语音停顿切段（与实时字幕相同的 Segmenter），补标点、归一化、同语种直出、逐句翻译；
3. 写入新的 `<id>.json`，按设置写入 `<id>.wav`（转写用的 16 kHz 单声道版）；
4. 标题默认取文件名，可在记录列表里导出转写或生成纪要。

导入和「重新转写（精切）」在「记录」页显示进度：解码录音 → 加载识别模型 → 识别与翻译（按已处理音频时长更新百分比）→ 写入会议记录；长录音会占用与音频长度相应的内存。

## 录制后处理（原版 / 精切）

一条会议记录保存了 WAV 时，可以在详情区做后处理，而不必重新开始字幕：

- **重新转写（精切）**：读取这条会议的 `<id>.wav`，用当前的识别引擎、标点、场景术语、上文和翻译设置完整重跑一遍。旧转写保留在 `lines`，新结果写入 `recutLines` / `recutAt` / `recutEngine`；原版不丢。
- **原版 / 精切切换**：有了精切版后，详情区出现切换；转写列表、导出转写、说话人分离、Whisper 精修和生成纪要都使用当前选中的版本。
- **重新翻译**：用当前 LLM 设置、场景和术语表重新翻译当前选中的版本（`lines` 或 `recutLines`）；原文和时间轴不变，旧纪要会清空。
- 重新转写和重新翻译都会清空这条会议已有的纪要，以免旧纪要描述旧措辞。

## 可选模型下载（不随安装包）

「记录 → 可选模型」里按需下载到**应用旁边的 `optional-models` 目录**（便携版解压目录内，源码运行时是项目根目录；可在界面「保存位置 → 更改位置」改成其他盘目录，**不允许选 C 盘**），默认 zip 不包含这些运行库和模型；下载后可离线使用：

| 组件 | 大小 | 内容 |
|---|---|---|
| 说话人分离 + 声纹 | 约 180 MB | 便携 Node 24、diarization-js、onnxruntime-node 1.31.1（含 onnxruntime-common）、pyannote community-1：`segmentation-3.0.onnx`、WeSpeaker `embedding-resnet34.onnx`、PLDA/VBx 参数。ONNX Runtime 走 CPU（DirectML 实测更慢，不启用） |
| Whisper 精修（CPU） | 约 600 MB | whisper.cpp CPU/BLAS 侧车（`whisper-cli.exe`）与 `ggml-large-v3-turbo-q5_0.bin` |
| Whisper 精修（NVIDIA CUDA） | 约 1.3 GB | whisper.cpp CUDA 12.4 侧车（含 `ggml-cuda.dll`、cuBLAS/cuDART 等 CUDA 12 运行库，下载 701 MB，解压后约 1.3 GB）与同一模型；安装后自动优先使用 |

模型文件下载后按 SHA-256 校验（Whisper 模型校验大小），解压后的运行库位于 `optional-models/diarization/node_modules/`、`optional-models/whisper/Release/`（CPU）和 `optional-models/whisper/cuda/Release/`（CUDA）。

## 说话人分离与声纹

保存了 WAV 的会议在「记录」详情点「区分说话人」：

- 使用 pyannote community-1 管线（`diarization-js` + `onnxruntime-node`）：10 秒滑窗 segmentation，WeSpeaker ResNet34 声纹（排除重叠帧），PLDA + AHC + VBx 聚类，输出整段录音的帧级说话人时间线；
- 每条字幕取覆盖它已检测语音中占比**严格大于 50%** 的说话人；置信度 = 多数占比 × 字幕被语音覆盖比例，低于 0.25 或 50/50、三方均分都留空，不按前后邻居猜；
- 编号按首次出现重排为 `说话人1..N`，显示在每句字幕前；点击说话人名字可改名，保存到 `speakerNames`；
- 详情里有「存声纹」：从该说话人的字幕时间段提取声纹（至少 3 秒），写入便携目录的 `data\voiceprints.json`；
- 已保存声纹时，下次分离会自动比对，余弦相似度需 ≥ 0.55 且比第二名高至少 0.08 才会自动套用名字；
- 「本机声纹」区可查看、删除单个档案或清空全部。声纹和试听片段只在本机，不上传。

## Whisper 精修

安装 Whisper 组件后，会议详情点「Whisper 精修」：

- CPU 版与 NVIDIA CUDA 版共用同一模型，CUDA 版安装后自动优先使用，`refineEngine` 会标注 `(CUDA)` 或 `(CPU)`；
- 实测（i5-12400 CPU / RTX 3060 Ti）：9.5 分钟录音 CPU 约 3 分钟（RTF 0.32，1 小时约 19 分钟），CUDA 约 12 秒（RTF 0.022，1 小时约 1.3 分钟）；没有 NVIDIA 显卡时用 CPU 版即可；
- 按转写文本的书写系统（中文/日语/英语/韩语）分组成同语言连续段，分别调用 `whisper-cli.exe`，避免多语种会议被整段强制成一种语言；
- 结果按时间重叠挂到已有的字幕行 `refined` 字段，不替换 `source/target`、不重切时间轴；
- 丢弃常见字幕组/广告/纯标点幻觉、Whitespace 归一化，并按原文长度过滤（合并后 0.25～3 倍之外丢弃）；
- 字幕列表在原文下方显示 `Whisper：…`，导出转写和生成纪要优先使用精修原文。

## 会议纪要

点击「生成纪要」或打开「停止后自动生成纪要」后，用当前 LLM API 生成结构化 JSON 并渲染 Markdown：

- 结构：标题、简述（段落 + 主题）、摘要、决定、行动项（任务/负责人/截止）、待确认问题；
- 每个结论/行动项要求给出 `evidence: [{id, quote}]`；程序只接受**转写里真实存在的 id 且 quote 是原文/译文连续片段**的证据；
- 没有有效证据的结论会标成 `〔未核实〕`，模型编造的引用不会显示为支持；
- 打开「纪要生成后自动复核」（默认开启）时，会再发一次独立提示，让模型逐条判断每个结论是 `supported`、`partial` 还是 `unsupported`；复核结果会渲染为 `〔复核：部分支持〕` / `〔复核：不支持〕`，不改变确定性引用校验的结果；
- 纪要转写锚点会带说话人名字；原文列在译文为空时回退到 `refined`；
- 纪要里保留带 `[sNNNN mm:ss]` 锚点的转写，方便回到具体句子；
- 生成结果保存在会议 JSON 的 `minutes` 字段，可导出 `.md`。

与 dsh-meeting 的差异：本项目在桌面端复用了 dsh 的 pyannote community-1 管线参数、对齐规则和 Whisper 精修思路；当前是单路系统音频，不是 dsh 的麦克风/远程双轨；声纹只做保存/自动匹配/删除，不含 dsh 的试听和手动合并模板；没有单独的 `minutes.audit.json` 文件。纪要是辅助整理，引用校验与复核只降低幻觉概率，不代表事实已独立确认。
