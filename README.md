# 会议记录 App（Android）

> **English TL;DR** — An offline-first Android meeting transcriber. On-device streaming
> Chinese ASR (sherpa-onnx Zipformer, int8) or the phone's built-in recognizer,
> Room-backed local transcript with an editable timeline, three export formats, and
> optional DeepSeek polishing into meeting minutes. Kotlin, no analytics, no cloud audio
> upload: the bundled engine transcribes fully on-device (the system recognizer may use the
> vendor's speech service). Only transcript text is sent to DeepSeek, and only when you press
> "生成纪要". The APK is ~183MB because the 154MB ASR model is bundled.

把手机变成一个会议转写工具：**开会时实时把说的话变成文字，散会后一键整理成会议纪要。**

这是一个完整可编译的 Android 工程原型，不是伪代码。

**v1.1 新增**：

- 🔋 **前台服务**：息屏、切后台、误划掉最近任务，转写都不会断
- 💾 **Room 自动保存**：每个定稿片段立即落库，进程被系统杀掉也不丢字
- ♻️ **异常恢复**：重新打开 App 会提示"发现未结束的会议"，文字都还在

**v1.2 新增**：

- 🔌 **省电白名单引导**：检测到系统会冻结应用时主动提示，一键跳系统设置 + 厂商后台管理页
- ✅ **静态校验器** `tools/verify_project.py`：不依赖 JDK/SDK 就能查出资源引用、ViewBinding、
  清单声明、括号平衡等一类错误（做过故障注入验证）

**v1.3 新增**：

- ✏️ **时间轴可编辑**：点时间戳可编辑/删除/复制任意一条转写。渲染层因此从
  "LinearLayout 逐条 addView" 换成了 **RecyclerView + DiffUtil**（删掉中间一条后，
  原来的 seq 水位线方案会整体错位）
- ⏱️ **断流提示**：状态栏显示"最后一条 14:32"，超过 45 秒没有新内容会变红提示
  "已 N 秒没有新内容" —— 厂商省电策略冻结应用时，这是唯一能看出转写断了的信号

**v1.4 新增**：

- 🎙️ **会后转写录音**（右上角菜单 →「转写录音」）：开会时点了「同时存录音」的 WAV 文件，
  现在**不用拷到电脑**，在手机里就能直接转成文字，落进时间轴，可继续导出 / 生成纪要。
  实现：Android 13+ 的系统识别接口 `EXTRA_AUDIO_SOURCE`，60 秒一分块顺序转写，
  每块有真实起止时间（SRT / 回听定位都准）。零配置、免 Key，和实时转写共用同一套
  时间轴、导出和 DeepSeek 纪要流程。
  ⚠️ 兼容性说明：该接口由厂商识别服务决定，部分机型不支持，会给出明确提示，
  录音文件本身不受影响（仍可走第 3 节的电脑端转写）。

**v1.5 新增（教室远场优化）**：

- 🧠 **内置 sherpa-onnx 离线识别引擎**（设置 →「识别引擎」可选，默认仍为系统引擎）：
  把 k2-fsa 开源的**纯中文流式模型**（2025 Zipformer Transducer，int8 量化，encoder 约 154MB）直接打进 APK。
  教室、会议室等大空间里，识别不再依赖手机厂商的语音服务 —— **全离线、免费、无次数限制**，
  实时转写和录音文件转写都走这个模型（录音文件转写也因此不再要求 Android 13）。
  ⚠️ 注意：App 体积从约 7MB 增加到约 183MB；首次切到离线引擎需要几秒钟解压内置模型。

**v1.6 新增（稳定性收尾）**：

- 🛑 **点"停止"不再没反应**：系统识别引擎停止时不再主动 `cancel()` / `destroy()` ——
  华为/荣耀机型上这两个调用会把厂商识别服务卡住，表现为点了停止毫无反应。现在只停监听，
  实例交给系统回收。
- 🧵 **离线引擎停止不再闪退**：修掉原生对象被提前释放的 use-after-free ——
  `stop()` 先把 `running` 置 false → `join()` 识别线程（≤1.5s）→ 最后才 `release()`。
- 🎚️ **远场增益 2.2×**：改为 `VOICE_RECOGNITION` 音源 + 软件增益，教室后排说话也能触发识别。
- ⏱️ **秒表独立刷新**：录音计时与转写渲染解耦，每秒刷新，不再随识别结果跳。
- 🔁 **离线模型升级**：换成 2025 纯中文 Zipformer（`sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30`，int8），替代旧 2023 中英双语模型，普通话识别更准。

---

## 1. 先明确一件事：谁负责"听"，谁负责"整理"

这是整个方案最关键的设计决策，也是很多人踩坑的地方：

| 步骤 | 由谁完成 | 是否收费 | 能否离线 |
|---|---|---|---|
| 会议语音 → 文字 | **系统语音识别引擎**（默认）或 **sherpa-onnx 离线引擎**（设置里切换） | 免费 | 系统引擎看厂商；离线引擎可以 |
| 文字 → 会议纪要 | **DeepSeek 对话模型**（deepseek-chat） | 按 token 计费 | 不能 |

**DeepSeek 的开放 API 只有文本对话模型，没有语音识别接口。** 网上很多"用 DeepSeek 做语音转文字"的教程其实是偷偷接了第三方的 ASR 服务。所以本工程把这两步彻底分开：

- 语音识别走 `android.speech.SpeechRecognizer`，调用手机厂商/Google 提供的识别服务，**零配置、零成本**。
- DeepSeek 只负责它真正擅长的事：修正识别错字、去掉口水话、按议题分段、提炼待办和决议。

这样做的好处是：**不填任何 API Key 也能完整使用转写和导出功能**，只有"生成纪要"这一步需要 DeepSeek。

---

## 2. 它是怎么做到"连续转写一整场会议"的

系统语音识别引擎的设计目标是"说一句 → 出结果 → 结束"，它在静音几秒后会自己停下来。直接用它转写会议，你会发现它说两句就不动了。

工程里用 `SpeechEngine` 解决了这个问题：

```
识别引擎出结果 ──► 立即重启引擎 ──► 继续听
       │
       └──► 把这一句按 [mm:ss] 记进时间轴
```

具体处理了四个现实问题：

1. **静音断句自动重启**：一收到 final 结果就立刻重新 `startListening()`，间隔 150~250ms（设成 0 会触发 `ERROR_RECOGNIZER_BUSY`）。
2. **接缝去重**：重启时麦克风缓冲会把上一句的尾巴再听一遍，导致时间轴上出现"……下周三之前提交。下周三之前提交"。`TextCleaner.trimOverlap()` 会对比上一段结尾和新段开头，砍掉重叠部分。
3. **错误自愈**：`ERROR_NO_MATCH`、`ERROR_SPEECH_TIMEOUT`、`ERROR_RECOGNIZER_BUSY` 都只是"这一轮没听到"，属于正常现象，退避一小会儿继续；只有缺权限、连续 5 次网络失败才真正停止。
4. **收尾不丢字**：点停止时，把还在"预览中"的那半句话落地成正式片段（`commitPartialOnStop()`）。

另外还做了自适应重启静音阈值和最终结果的兜底逻辑——`onResults` 有时只返回最后半句，所以代码会对比 `onPartialResults` 累积的内容，取更完整的那个。

---

## 3. 两种模式怎么实现的

你要求"实时转写"和"会后批量转写"都要，工程里的做法是：

### 模式一：实时转写（主流程）
点「开始转写」→ 屏幕上逐句滚动出现文字，正在说的那句用灰色实时刷新，说完了变黑定稿。

### 模式二：会后高质量重转

**v1.4 起，分两种情况：**

**① 手机内直接转**：开会时勾选了「同时存录音」的话，
散会后在右上角菜单点「转写录音」，选录音文件，App 会一块接一块地
把录音转成文字，直接落进时间轴。转完可以继续「生成纪要」和导出。
- 默认（系统引擎）：Android 13+ 系统识别接口 `EXTRA_AUDIO_SOURCE`，60 秒分块，准确率通常比实时高一档；
- 选了 sherpa 离线引擎后：**任何 Android 7+ 设备**都能转，用的是内置离线模型，全离线。

**② 电脑端精转（所有机型都可用）**：系统接口毕竟只支持 Android 13+，
且识别质量取决于厂商服务。想要更高准确率，录音文件在
`Android/data/com.dsh.meetingnotes/files/recordings/` 里，用数据线拷到电脑，
拿这个 WAV 去接**讯飞 / 阿里云 / 腾讯云**的长音频转写接口，或者丢给电脑上的
**Whisper**，就能得到比手机端准确得多的二次转写结果。

> 技术说明：`SpeechRecognizer` 原本不能把已录好的音频文件拿来识别。
> Android 13 起 Google 识别服务支持 `EXTRA_AUDIO_SOURCE`（把文件句柄喂给识别器），
> v1.4 的 `FileTranscriber` 就是包这个接口：解析 WAV → 60 秒分块 → 逐块转写 →
> 每块带真实起止时间落库。分块是为了长录音不一次塞爆、单块失败只跳一块、进度可显示。

这样"实时"给你当场看内容，"存档"给你事后精修，两不耽误。

---

## 4. 编译和安装

### 环境要求
- Android Studio（Ladybug 或更新版本），或命令行 Gradle 8.7
- JDK 17
- Android SDK 34（compileSdk 34，minSdk 24）
- 手机 Android 7.0（API 24）及以上

### 步骤

```bash
# 1. 用 Android Studio 打开这个目录
MeetingNotesAndroid/

# 2. 等 Gradle 同步完成（第一次会下载依赖，需要网络）

# 3. 手机开 USB 调试，连上电脑，点 Run ▶
```

或者用命令行打包 APK（本机 Gradle 8.7）：

```bash
cd MeetingNotesAndroid
gradle assembleDebug            # Windows 也可写 gradle.bat
# 产物：app/build/outputs/apk/debug/app-debug.apk（约 183MB，模型已内嵌）
```

把这个 APK 传到手机上安装即可（需要允许"安装未知来源应用"）。

不想自己编译：到 [Releases](https://github.com/9mzcdtpv2s-code/MeetingNotesAndroid/releases) 直接下载现成的 APK（v1.6.0，183MB，debug 签名，仅供侧载测试）。

### 关于 gradle wrapper

仓库只带了 `gradle/wrapper/gradle-wrapper.properties`，没有 `gradle-wrapper.jar` 和
`gradlew` 脚本（不把一个不透明的二进制放进源码树）。两种用法：

1. **命令行**：直接用本机 Gradle 8.7 的 `gradle assembleDebug`。
2. **Android Studio**：`File → Open` 打开目录，IDE 会提示补全 wrapper；或手动执行一次
   `gradle wrapper --gradle-version 8.7`，生成 `gradlew` / `gradlew.bat` / `gradle-wrapper.jar`。

构建环境已验证：Windows + JDK 17 + Gradle 8.7 + Android SDK 34，`assembleDebug` 产出
`app-debug.apk` 183.3MB（versionCode 15 / v1.6.0）。你的环境若编译报错，把错误贴到 Issues。

### 离线模型（约 154MB，Release 附件）

离线引擎依赖 `app/src/main/assets/sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30/` 下的
`encoder.int8.onnx`（153.7MB）、`decoder.onnx`、`joiner.int8.onnx`、`tokens.txt`。

模型单文件超过 GitHub 的 100MB 上限，所以不进 git 仓库，而是作为
[Release v1.6.0](https://github.com/9mzcdtpv2s-code/MeetingNotesAndroid/releases/tag/v1.6.0)
的附件 `sherpa-onnx-streaming-zipformer-zh-int8-2025-06-30.zip` 分发。
克隆后在工程根目录执行一次：

```powershell
# Windows（PowerShell 5+）
powershell -ExecutionPolicy Bypass -File tools\fetch-model.ps1
```

```bash
# macOS / Linux
bash tools/fetch-model.sh
```

脚本会下载 ~154MB 的 zip、解压到 `app/src/main/assets/…`，并校验 SHA-256 与 4 个模型文件。

模型来源：k2-fsa/sherpa-onnx 的 `asr-models` 发布（icefall 训练，Apache-2.0，详见 NOTICE）。
目录缺失时 App 仍可正常编译，实时转写继续用系统引擎，只是离线引擎不可用。

### 配置 DeepSeek（可选）

App 内点右上角 ⚙ → 填入 API Key → 点「测试连接」。

Key 在 https://platform.deepseek.com 创建。**Key 只存在手机本机的 SharedPreferences 里**，除了直连 `api.deepseek.com` 之外不会发往任何地方（明文存储，未额外加密 —— 公用设备用完建议清空）。

### 每次改动后跑一遍静态自查

工程自带一个不依赖 JDK / Android SDK 的静态校验器：

```bash
python tools/verify_project.py
```

它会检查这些"盲写代码最容易错"的地方：

| 检查项 | 能抓到什么 |
|---|---|
| 资源引用 | `@string/xxx`、`R.drawable.xxx` 等引用了不存在的资源（拼错、改名漏改） |
| ViewBinding | `binding.xxx` 和布局里的 `@+id/xxx` 对不上 |
| R.id | 代码里 `R.id.xxx` 没有对应的 `@+id/xxx`（菜单项写错最常见） |
| 项目内 import | `import com.dsh.meetingnotes.xxx.Yyy` 指向的类不存在（重构改名后最容易漏） |
| 清单 | 组件类不存在、前台服务缺权限、`foregroundServiceType` 与权限不匹配、启动 Activity 没导出 |
| 语法平衡 | Kotlin 括号/花括号不平衡、三引号未闭合 |
| 构建配置 | KSP 与 Kotlin 版本不匹配、material 版本过低、没开 viewBinding |
| Room | 同一实体内两个属性映射到同一列名 |
| Room SQL | DAO 里 `FROM`/`JOIN` 的表名在实体中没有定义 |

它是**用文本分析实现的**，明确不等于编译，但能覆盖上表这些编译器一秒就能发现、
盲写却完全看不见的错误。校验器本身做过故障注入测试：

| 注入的错误 | 是否报出 |
|---|---|
| `@string/` 引用不存在的资源 | ✅ |
| `binding.xxx` 与布局 id 不符 | ✅ |
| Kotlin 花括号不平衡 | ✅ |
| 清单缺 `FOREGROUND_SERVICE_MICROPHONE` | ✅ |
| Room 同一实体列名重复 | ✅ |
| `R.id.xxx` 不存在 | ✅ |
| 项目内 import 类名写错 | ✅ |

⚠️ 两个已知的检查盲区：

1. 只校验**本工程自己定义**的资源。库自带的（`Widget.Material3.*`、`android.R.layout.*`）
   静态无从得知，会跳过 —— 所以自定义样式请统一用 `MeetingNotes` 前缀。
   （我第一版把自定义样式命名为 `Widget.Material3.Toolbar`，和 Material 库重名，
   编译器报 style not found，但校验器抓不到。）
2. 编译期生成的符号（`R`、`databinding.*`）在源码里不存在，已加白名单跳过。

---

## 5. 让它别被系统掐断（重要）

前台服务能防住"系统回收进程"，但**防不住厂商的省电策略**。小米、华为、OPPO、vivo
在息屏后可能冻结应用 —— 麦克风不再回调，转写静默中断，界面上完全看不出异常，
你以为还在录，其实早就断了。

App 检测到没进白名单时，会在时间轴上方显示一条橙色提示，点开有完整的引导：

1. **忽略电池优化** —— 走系统标准对话框（`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`）
2. **厂商后台管理** —— 尝试打开小米/华为/OPPO/vivo/三星各自的自启动管理页

第 2 项的组件名是各家私有的，没有官方 API，系统升级就可能失效。代码里对每个都做了
`try/catch`，全部失败会退回通用的电池优化设置页并给出提示，不会崩。

> 设置页里也有一个「电池优化设置」入口，可以随时重新引导。

---


## 6. 怎么用

| 操作 | 说明 |
|---|---|
| 「开始转写」 | 开始实时转写。把手机放在会议桌中间，离说话人 1~2 米 |
| 「同时存录音」 | 附带保存 WAV 原始录音，供会后转写/精转 |
| 「生成纪要」 | 把转写发给 DeepSeek，整理成分段纪要 + 待办 + 决议 |
| 右上角「转写录音」 | 把录好的 WAV 在手机里直接转成文字 |
| **点某条的时间戳** | 编辑 / 删除 / 复制这一条转写 |
| 右上角「历史会议」 | 浏览/查看/导出以前任何一次会议 |
| 右上角「导出」 | 导出为纯文本 / Markdown / SRT 字幕 |
| 右上角 🗑 | 清空当前时间轴（同时删库） |
| 设置 →「识别引擎」 | 切换「系统引擎 / sherpa-onnx 离线引擎」；教室等大空间建议离线引擎 |

> 为什么编辑入口放在**时间戳**上而不是整条：正文需要能长按选中复制，
> 整条做成可点会和文本选择手势打架。点时间戳进菜单，正文留给选择。

**转写过程中可以直接锁屏、切到微信、甚至从最近任务里划掉 App**，转写都会继续。
下拉通知栏会看到一条常驻通知「正在记录会议」，上面有计时和一个「停止」按钮，
不解锁就能结束会议。

> 第一次启动会请求通知权限。**即使你拒绝了，转写功能也照常工作**，
> 只是那条常驻通知不可见（前台服务本身仍在运行）。

### 提高识别率的实操建议

- **教室/大空间优先切「sherpa-onnx 离线引擎」**（设置里选）：不依赖厂商语音服务，
  远场表现更稳定，且完全离线。首次切换需等几秒加载内置模型。
- **安静环境差距极大**。咖啡馆里系统识别基本没法用，会议室里效果还行。
- **手机别放桌上远离人**，也别用手捂着——麦克风在底部。
- **支持蓝牙麦克风/领夹麦**。系统识别走的是默认输入设备，连上蓝牙麦后识别和录音都会用蓝牙麦，远距离会议效果明显更好。
- **语言设置要对**。设置里选了"普通话（简体）"就别说英文术语，混说会掉字。
  （sherpa 离线引擎是纯中文模型，普通话识别更稳；夹杂英文术语时建议改用系统引擎。）

---

## 7. 导出格式

导出文件在 `Android/data/com.dsh.meetingnotes/files/exports/`：

- **纯文本**：`[02:15] 那我们看一下下个季度的排期` —— 带时间戳，方便回听定位
- **Markdown**：纪要在前、原始转写在附录的完整文档，可以直接发群
- **SRT 字幕**：配着录音文件回放用（已处理字幕时间不重叠）

---

## 8. 代码结构

```
app/src/main/java/com/dsh/meetingnotes/
├── MainActivity.kt              纯 UI 层：绑定服务、渲染时间轴、导出、纪要
├── SettingsActivity.kt          设置：API Key、模型、语言、电池优化入口
├── ui/
│   └── SegmentAdapter.kt        时间轴列表（ListAdapter + DiffUtil）
├── service/
│   ├── RecorderService.kt       ★ 前台服务：转写 + 录音 + 落库的真正执行者
│   └── Notifications.kt         常驻通知（带"停止"按钮）
├── db/
│   ├── Entities.kt              Room 实体：会话 + 片段
│   ├── MeetingDao.kt            查询，含界面增量渲染用的 listSegmentsFrom
│   ├── MeetingDatabase.kt       数据库单例
│   └── Mappers.kt               数据库行 <-> 领域模型（时间基准换算在这里）
├── audio/
│   └── AudioRecorder.kt         AudioRecord → WAV（16k/mono），含电平回调
├── speech/
│   ├── SpeechEngine.kt          ★ 系统引擎：连续识别、自动重启、接缝去重、时间轴
│   ├── SherpaEngine.kt          ★ sherpa-onnx 离线引擎：实时 + 录音文件转写（v1.5）
│   └── FileTranscriber.kt       ★ 录音文件转写：WAV 解析、60s 分块、EXTRA_AUDIO_SOURCE
├── net/
│   └── DeepSeekClient.kt        DeepSeek Chat API，含错误信息本地化
├── data/
│   ├── TranscriptSegment.kt     时间轴数据模型 + 时间戳格式化
│   ├── AppPrefs.kt              偏好设置（含识别引擎选项）
│   └── Exporter.kt              三种导出格式（纯函数）
└── util/
    ├── TextCleaner.kt           ★ 文本清洗：去空格、去重复标点、接缝去重
    ├── BatteryOptimization.kt   省电白名单检测 + 厂商后台管理页跳转
    └── FileStore.kt             文件路径管理

# sherpa-onnx（v1.13.8，第三方，位于 app/src/main/java/com/k2fsa/）
com/k2fsa/sherpa/onnx/          官方 Kotlin API 22 个源文件（纯 JNI 封装，无三方依赖）
app/src/main/jniLibs/           arm64-v8a + armeabi-v7a 的 libonnxruntime.so / libsherpa-onnx-jni.so
app/src/main/assets/…/           纯中文流式模型（encoder/decoder/joiner int8 + tokens，约 154MB）

tools/
├── verify_project.py            静态校验器（不依赖 JDK/SDK，见第 4 节）
└── gen_icons.py                 生成启动图标 PNG
```

三个带 ★ 的文件是整个工程的技术核心，想改造的话重点看这三个。

---

## 9. 为什么转写要放在前台服务里

这是 1.1 版本最大的架构变化。原先转写跑在 Activity 里，问题是：

> **Activity 一旦不可见，系统随时可以回收它。** 会议一开就是一小时，用户中途看消息、
> 锁屏、切到别的 App 都很正常。Activity 挂掉，转写就断了 —— 这是最致命的坑。

现在的结构：

```
MainActivity（纯 UI）  ──绑定──►  RecorderService（前台服务）
       ▲                              │
       │ 订阅 StateFlow                ├─► SpeechEngine   连续识别
       │                              ├─► AudioRecorder  录音存档
   Room（唯一数据源）◄──每个片段立即写入─┘
```

几个关键设计：

- **转写、录音、持久化全在服务里**。Activity 只订阅 `StateFlow<State>` 并把状态画到屏幕上。
- **Room 是唯一数据源**。界面渲染不是靠内存里的列表，而是问数据库要"序号 ≥ N 的片段"。
  所以 Activity 被回收再重建后，只要重新绑定服务、重新查一次数据库，画面就完整恢复。
- **每个定稿片段立即落库**，不经过 UI。进程真被系统杀掉，文字也已经安全了。
- **`stopWithTask="false"`**：用户从最近任务里误划掉 App，正在进行的会议不会跟着死。
- **Android 14 兼容**：声明了 `foregroundServiceType="microphone"`，否则 `startForeground`
  会直接抛异常；Android 12+ 禁止后台启动前台服务，代码里捕获了
  `ForegroundServiceStartNotAllowedException` 并给出可读提示，而不是崩溃。

### 数据恢复

App 启动时会查 `endedAt IS NULL` 的会话。如果找到，说明上次是异常退出（被系统杀、
强制停止等），会弹窗提示："发现未结束的会议 —— 已识别的文字都还在，可以打开继续查看和导出。"

另外菜单里加了「历史会议」，可以浏览、查看、导出任何一次以前的会议。

---

## 10. 已知限制（说实话，不粉饰）

| 限制 | 原因 | 能不能解决 |
|---|---|---|
| 系统引擎准确率取决于手机厂商 | 系统 `SpeechRecognizer` 调的是厂商服务，各家水平差异明显 | ✅ v1.5 已内置 sherpa-onnx 离线引擎，设置里可切换（纯中文，全离线） |
| App 体积大（约 183MB） | 内置了 154MB 离线模型，离线能力与体积不可兼得 | 不需要离线引擎可不装本版本；模型已 int8 量化到最小 |
| 录音和识别同时开，部分机型会失败 | 两个组件同时占用麦克风 | 已在代码里做了检测和降级（录音失败不影响转写） |
| 无法区分说话人 | 引擎不提供声纹信息 | 需接讯飞/阿里的"说话人分离"接口 |
| 手机内转写录音文件依赖厂商服务 | `EXTRA_AUDIO_SOURCE` 由厂商决定支持程度 | ✅ v1.5 起选 sherpa 引擎后任何 Android 7+ 都能转 |
| 无法导入外部音频文件转写 | 系统识别不支持任意来源的文件输入 | 需接云 ASR 的文件转写接口 |
| 数据库没有迁移策略 | 用了 `fallbackToDestructiveMigration()` | 正式发布前要写 `addMigrations()`，否则升级会清库 |
| 息屏后仍可能被厂商冻结 | 部分国产 ROM 的省电策略无视前台服务 | 已做引导 + 断流提示，但**无法百分百保证，只能让用户及时发现** |
| 厂商后台管理页可能打不开 | 那些页面的组件名是各家私有的，无官方 API，系统升级就会变 | 已做 try/catch 兜底并退回通用设置页；无法根治 |
| `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` 有上架审核风险 | Google Play 对该权限有额外审核要求 | 侧载/企业内部分发不受影响；上架需说明用途或改用手动引导 |
| 删除的片段无法恢复 | 直接 `DELETE`，没有回收站 | 需要加软删除标记（`deletedAt`）+ 撤销提示 |

**下一步值得做的两件事**：

1. **离线模型升级**：sherpa-onnx 生态还有更大的 SenseVoice / Paraformer 模型（准确率更高，
   但体积更大、且部分需换离线接口），以及热词表（`createStream(hotwords)` 已支持），
   可按需把专业术语塞进热词提升准确率。
2. **删除加撤销**：现在删了就没了。做法是软删除（加 `deletedAt` 字段，查询过滤掉），
   删完弹一个 Snackbar「已删除 · 撤销」，8 秒内可恢复。

---

## 11. 隐私说明

- 音频在**不勾选**「同时存录音」时，只通过系统识别服务处理，行为等同于你平时用语音输入法。
- 勾选「同时存录音」后，WAV 文件存在 App 私有目录，不会自动上传。
- 点「生成纪要」时，**转写文字**会发送到 `api.deepseek.com`。音频本身不会上传。
- **转写文字存在手机本地的 SQLite 数据库里**（`Android/data/com.dsh.meetingnotes/files/` 之外，
  位于 App 私有数据库目录），不会同步到任何服务器。卸载 App 即删除。
- 如果会议内容涉密，建议不勾选存录音、不使用纪要功能，只用本地转写。

---

## 12. 开源许可与致谢

本工程以 **MIT** 许可证发布（全文见 [LICENSE](LICENSE)）。第三方组件、离线模型和预编译
`.so` 的来源与许可见 [NOTICE](NOTICE)。

| 组件 | 许可证 |
|---|---|
| 本工程源码 | MIT |
| sherpa-onnx（Kotlin API + 预编译 .so，v1.13.8） | Apache-2.0 |
| ONNX Runtime | MIT |
| 离线 ASR 模型（zipformer-zh int8，2025-06-30） | Apache-2.0 |
| AndroidX / Material / Room / OkHttp / Gson / Kotlin | Apache-2.0 |

sherpa-onnx 是 k2-fsa 的开源项目，离线模型由 icefall 训练；没有它们这个 App 的离线能力
无从谈起。欢迎提 Issue / PR —— 改代码前后建议各跑一次 `python tools/verify_project.py`
（见第 4 节）。如果你基于本工程做了别的产品，不必在界面上署名，但请保留 LICENSE 与 NOTICE。


