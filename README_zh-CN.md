<p align="center">
  <picture>
    <source media="(max-width: 640px) and (prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/hero-mobile-dark.webp">
    <source media="(max-width: 640px) and (prefers-reduced-motion: reduce)" srcset="docs/readme/hero-mobile.webp">
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/hero-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/hero.webp">
    <source media="(max-width: 640px) and (prefers-color-scheme: dark)" srcset="docs/readme/motion/hero-mobile-dark.webp">
    <source media="(max-width: 640px)" srcset="docs/readme/motion/hero-mobile.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/hero-dark.webp">
    <img src="docs/readme/motion/hero.webp" width="100%" alt="言出法随 · 用声音操作手机。说「点击设置」打开设置页，再说「返回」回到首页。">
  </picture>
</p>

<p align="center">
  <a href="https://github.com/qbhugo666/YanChuFaSui/releases/latest"><img src="docs/readme/download.png" height="38" alt="下载 Android 正式版"></a>&nbsp;
  <a href="https://yanchufasui.pages.dev/"><img src="docs/readme/website.png" height="38" alt="项目官网"></a>
</p>

<p align="center">
  <a href="#开始使用">上手</a> · <a href="#常用口令">常用口令</a> · <a href="#实验室">实验室</a> · <a href="https://github.com/qbhugo666/YanChuFaSui/issues">反馈</a> · <a href="https://x.com/qb2003qb" title="在 X 上查看开发手记">开发手记</a> · <a href="README_en.md">English</a>
</p>

**言出法随** 是一款开源的安卓语音控制工具。手部操作不便时，你可以用中文口令翻页、回消息、切换应用。日常操作和听写都能离线完成。

[下载演示短片（MP4，约半分钟）](docs/readme/motion/overview.mp4?raw=true) · 动图为操作示意，实机录屏见「开始使用」。

## 开始使用

1. **安装**　下载并安装 [APK](https://github.com/qbhugo666/YanChuFaSui/releases/latest)，需要 Android 7.0 或更高版本。
2. **开启**　允许使用麦克风，在系统「无障碍」设置里开启「言出法随」。回到首页，若尚未开始聆听，点「开始控制」。
3. **点选**　说「显示编号」。要点的图标旁边是 **3**，就说 **「点击三」**。

<p>
  <picture>
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/controls-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/controls.webp">
    <source media="(max-width: 640px) and (prefers-color-scheme: dark)" srcset="docs/readme/motion/controls-mobile-dark.webp">
    <source media="(max-width: 640px)" srcset="docs/readme/motion/controls-mobile.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/controls-dark.webp">
    <img src="docs/readme/motion/controls.webp" width="100%" alt="说「点击三」打开 3 号应用。「网格密一点」让网格从 12 格变为 40 格。「降低五」把 5 号滑块调低一格，说「重复两次」再调低两格。">
  </picture>
</p>

- **没有编号**　说「显示网格」，逐格缩小范围，再说「轻点」。
- **调节亮度**　假如亮度条是 5 号，说「降低五」就能调低一格。
- **结束控制**　「隐藏」收起编号或网格。「退出」结束聆听。

<details>
<summary><strong>看实机录屏 · 编号、网格、听写与灵敏度</strong></summary>

以下录屏来自早期版本，界面和当前版本略有不同。

<table>
<tr><td align="center" width="50%"><strong>显示编号，再点选</strong><br><br><picture><source media="(prefers-reduced-motion: reduce)" srcset="website/publish-ready/assets/hero-home-demo-poster.jpg"><img src="website/publish-ready/assets/hero-home-demo.webp" width="230" alt="在桌面显示编号，说点击三打开言出法随"></picture></td>
<td align="center" width="50%"><strong>逐级选择网格</strong><br><br><picture><source media="(prefers-reduced-motion: reduce)" srcset="website/publish-ready/assets/grid-targeting-poster.jpg"><img src="website/publish-ready/assets/grid-targeting.webp" width="230" alt="用网格缩小范围并点击目标"></picture></td></tr>
<tr><td align="center"><strong>听写和改字</strong><br><br><picture><source media="(prefers-reduced-motion: reduce)" srcset="website/publish-ready/assets/voice-input-demo-poster.jpg"><img src="website/publish-ready/assets/voice-input-demo.webp" width="230" alt="把很开心改成很高兴"></picture></td>
<td align="center"><strong>调节识别灵敏度</strong><br><br><picture><source media="(prefers-reduced-motion: reduce)" srcset="website/publish-ready/assets/sensitivity-demo-poster.jpg"><img src="website/publish-ready/assets/sensitivity-demo.webp" width="290" alt="在设置里调整识别灵敏度"></picture></td></tr>
</table>

</details>

<details>
<summary><strong>安装、升级与后台设置</strong></summary>

- [下载 v0.59.22 正式版](https://github.com/qbhugo666/YanChuFaSui/releases/download/v0.59.22/VoiceControl-v0.59.22.apk)（约 263 MB），支持 ARM64 和 ARMv7 设备。安装包内含离线语音模型，日常使用无需注册或提前录入个人发音。
- 旧正式版可用相同签名的新版覆盖升级。调试版和正式版签名不同，不能直接覆盖。更换安装包前请先备份个人配置。
- 如果切换应用后聆听中断，按机型提示检查自启动和电池优化。普通控制无需电脑，部分设备的无障碍自动恢复需要首次用电脑授权。
- 能否直接点选、编辑或调节滑块，取决于应用提供的无障碍信息。截屏需要 Android 9 及以上。通话中能否同时声控，取决于设备和应用是否支持共享收音。
- 单次聆听最长 25 分钟，可调整中途提醒间隔。媒体音量有 80% 的保护上限。

</details>

<details>
<summary><strong>v0.59.21 · 轻声、响应与误判的回放测试</strong></summary>

默认灵敏度下，手机会保留轻声短口令里容易漏掉的开头，必要时在本机复核。说到一半稍作停顿，后面还有声音，会按完整的一句判断。

| 电脑回放 | 优化前 | 优化后 |
| --- | ---: | ---: |
| 原声口令匹配正确 | 81 / 121 | 88 / 121 |
| 模拟夜间轻声匹配正确 | 11 / 100 | 39 / 100 |
| 平均断句等待 | 489 毫秒 | 381 毫秒 |
| 干扰语音误判 | 39 次 | 6 次 |

前两项来自同一人的开发样本，对比 v0.59.21 优化前后，灵敏度为 5 档。后两项用合成语音对比 v0.59.3 和 v0.59.21。断句等待只计从声音结束到判定说完的时间，不含识别和页面响应。不同人的声音、设备和环境会影响实际表现。

</details>

## 快捷操作，一句话打开朋友圈

在「设置 → 个性化 → 快捷操作」里录下这三步，保存为「看朋友圈」。下次说 **「执行看朋友圈」** 即可。

<p>
  <picture>
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/shortcut-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/shortcut.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/shortcut-dark.webp">
    <img src="docs/readme/motion/shortcut.webp" width="100%" alt="录好快捷操作后说「执行看朋友圈」，手机依次打开微信、点选发现、进入朋友圈。">
  </picture>
</p>

**快捷操作**可以串起多个应用里的步骤。若只想把「返回」说成「退一步」，在**自定义指令**里设置即可。

## 常用口令

选中输入框，说 **「输入」** 开始听写。想把约定时间从周六改到周日，直接说 **「把周六改成周日」**。

<p>
  <picture>
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/dictation-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/dictation.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/dictation-dark.webp">
    <img src="docs/readme/motion/dictation.webp" width="100%" alt="先听写「周六下午见」，再说「把周六改成周日」。输入框里的文字变为「周日下午见」。">
  </picture>
</p>

<table>
  <thead><tr><th align="left" width="172">动作</th><th align="left" width="720">可以这样说</th></tr></thead>
  <tbody>
    <tr><td>点按</td><td>「点击评论」</td></tr>
    <tr><td>定位</td><td>「显示网格」→「第八格」→「轻点」</td></tr>
    <tr><td>长按</td><td>「长按」→「三」</td></tr>
    <tr><td>翻页</td><td>「向上滑动」「向左滑动」</td></tr>
    <tr><td>听写</td><td>选中输入框，说「输入」</td></tr>
    <tr><td>改字</td><td>「把工厂的工改成公园的公」</td></tr>
    <tr><td>删除</td><td>「删除五个」</td></tr>
    <tr><td>返回</td><td>「返回」「回桌面」</td></tr>
    <tr><td>重复</td><td>「重复两次」</td></tr>
  </tbody>
</table>

<details>
<summary><strong>更多口令与使用技巧</strong></summary>

- **网格**　「显示网格」从 12 格开始。「显示密集网格」直接显示 40 格，再说「网格密一点」增加到 60 格。可说「显示四列六行网格」自定义行列，最多 90 格。说「退回」回到上一层，「隐藏网格」收起。
- **选择与点击**　先说「第八格」，再说「第二格」，只会在第八格里继续细分。「点击二」会直接点击当前的 2 号格。「轻点」点击当前选区中心。
- **浏览**　说「向上摇移」可小幅调整位置。还可以说「双击」「双指放大」「双指缩小」。
- **文字**　一次可删除光标前的 1 到 50 个字。字数不足时保留原文。常用词可以加入个人词典，词典和自定义指令可导出备份。
- **系统**　「最近任务」「控制中心」「通知中心」「增加音量」「降低音量」「截图」或「截屏」「锁屏」。
- **聆听反馈**　声波随音量从 5 条展开至 9 条。说「截图」时，顶部胶囊会暂时隐去，画面中的编号和网格会保留。
- **重复**　最多重复十次。使用记录中的「已全部派发」表示动作请求已发出，实际结果请看页面。

[查看内置命令词表](app/src/main/assets/commands.json)

</details>

## 实验室

<p>
  <picture>
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/lab-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/lab.webp">
    <source media="(max-width: 640px) and (prefers-color-scheme: dark)" srcset="docs/readme/motion/lab-mobile-dark.webp">
    <source media="(max-width: 640px)" srcset="docs/readme/motion/lab-mobile.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/lab-dark.webp">
    <img src="docs/readme/motion/lab.webp" width="100%" alt="对小助手说「帮我找到调字号的地方」。它打开系统设置，进入显示与亮度，停在字体样式和大小页面。">
  </picture>
</p>

进入小助手，说 **「帮我找到调字号的地方」**，它会找到对应的设置页，把字号留给你调。下次再找，它会先核对当前页面，沿用走通过的入口。也可以教它「以后我说开短视频，就打开抖音」。

**AI 操作**支持 DeepSeek、Kimi、智谱等模型，也支持自定义兼容接口。**云端语音**可单独接入流式语音识别。

两项服务**默认关闭**，可在「设置 → 实验室」分别开启。需自备 API 密钥，费用由服务商按用量收取。

<details>
<summary><strong>小助手口令、看屏条件与记忆管理</strong></summary>

先允许使用麦克风并开启无障碍服务。在「AI 操作 → 模型与密钥」选择 DeepSeek、智谱、Kimi，或填写兼容 Chat Completions 的 HTTPS 地址、模型名和对应密钥。看屏需要支持图片的模型。云端语音可以保持关闭。两项服务都关闭时，仍可以离线控制和听写。

阅读提示并选择「同意并开启」后，助手会开始聆听。以后说「小助手」或点「进入助手」即可再次进入。聊天、追问或交代任务时，无需重复唤醒。要换目标，可以说「改成打开微信朋友圈」。顶部胶囊列出两个入口时，15 秒内说出其中一个名称或点选对应入口即可继续。说「取消」或换页会取消这次选择。小助手也可以调用编号、网格、滑块、音量、文字编辑和已有快捷操作。目标不明确时会追问，看到确认提示后可在 15 秒内说「确认执行」或「取消」。

| 试着对小助手说 | 手机会怎么做 |
|---|---|
| 「给我讲个笑话」，再说「再短一点」 | 接着上一句回答。普通聊天只发文字，不发图。 |
| 「打开微信看朋友圈」 | 从「发现」找「朋友圈」。如果微信停在聊天页，助手会先找返回按钮。有草稿时会先询问，可以说「返回上页」或「取消」。 |
| 「帮我找到调字号的地方」 | 查找字体大小设置。看到保存提示后，20 秒内说「保存为调字号」，下次说「执行调字号」就能离线重走这条路线。 |
| 「这是什么页面？」或「这个游戏怎么玩？」 | 需要看图时，只发一张当前应用的画面。答案显示在顶部胶囊里，不会点击。也可以说「看屏幕，这一步该怎么做？」 |
| 「看屏幕，指出蓝色方块」 | 标出位置，不点击。也可以说「看屏幕，把蓝色方块拖到空位」。每次操作最多 4 步、35 秒。 |
| 「点开绿色瓶子的洗发水」 | 根据当前画面里的外观查找商品，尝试点开对应的商品图片。 |
| 「实时操作，看到蓝色方块就点它」 | 在当前应用里持续观察，看到目标后尝试点击。每次最多 45 秒、16 张图或 12 步，达到任一上限就停。 |
| 「帮我录一下屏」 | 打开控制中心，查找录屏开关。手机若要求确认，请按系统提示操作。 |
| 「以后我说开短视频，就打开抖音」 | 只学做法。以后进入助手说「开短视频」即可。 |
| 「记住这个操作，叫开始演示」 | 保存刚才可复用的动作。临时编号、点击位置和输入内容不会作为动作记住。 |
| 「记住我喜欢简短的回答」 | 以后提问时带上这条偏好。 |
| 「查看记忆」「忘掉开始演示」 | 查看已保存的内容，或移除指定记忆。 |

**对话与导航。** 手机最多暂存最近 3 轮通过隐私检查的对话文字，按需随问题发给所选模型。这段记忆不写入本机文件，退出助手时清除。明确说出要打开的应用或页面，助手才会导航。找菜单时优先在本机查找，需要协助时会发送任务文字、已走过的步骤、页面和候选按钮的名称与编号。

**菜单记忆。** 成功到达目标页后，小助手会在手机上记住应用和已核实的菜单名称，最多保存 64 条。下次会重新核对屏幕上的按钮，已在目标页就停下。可以说「忘掉字号」，也可以在「记忆与用量」中移除。

**记忆与用量。** 手机能在本次会话里复用已核实生效的部分说法，例如音量调节。退出后自动清除。主动教过的操作和偏好最多保留 100 条，退出或换模型后仍可用。每次提问只捎带相关的偏好和操作名称。打开「设置 → 实验室 → AI 操作 → 记忆与用量」可逐条删除记忆，查看模型返回的输入、输出和缓存用量。统计可能不完整，费用以服务商账单为准。另存的快捷操作可在「快捷操作」里管理。

**看屏需要 Android 14 或更高版本。** 问当前界面时无需先说「看屏幕」。手机会按需将当前可见窗口的画面和手势位置发给所选模型。**画面可能包含网页、微信聊天内容、桌面图标和个人信息。** 只有「实时操作」会连续看屏。任务之间不传图，截图不保存在手机上。助手可能看错或点错，请避开隐私和支付页面。

- **「停止操作」** 只停止当前任务。听到不明确的声音时，助手会先等一等，避免把杂音当成停止口令。
- **「退出助手」** 回到普通聆听，也可以点实验室里的「退出助手」。
- **「退出」** 结束整次聆听。锁屏、通话或聆听结束时，助手也会自动退出。

</details>

<details>
<summary><strong>云端语音、密钥与费用</strong></summary>

使用火山引擎语音控制台的 API Key，需开通豆包流式语音识别模型 2.0 小时版。开启后照常说「点击二」「向上滑动」，或在普通输入框说「输入」后开始听写。手机仍按原来的规则执行指令。

启用「云端语音」后，手机会在普通聆听和听写期间**自动把检测到的每句话实时发给火山引擎**，可能包含旁人的谈话和环境声。费用计入你的账户。谈及私密内容前，请先在实验室关闭「云端语音」。

断网或云端识别失败时由本机接手。通话、共享收音和锁屏时不使用云端语音。检测到密码框时只在本机识别。手机仍会保留使用记录。

两项服务的密钥都加密保存在本机，不随配置导出。服务商可能按用量收费。可在实验室关闭服务或移除本机密钥。移除后，服务商账户中的密钥仍然有效。

</details>

## 隐私与权限

- **离线控制**　麦克风用于控制和听写。无障碍服务用于读取界面、点击、滑动和编辑文字。退出后释放麦克风。
- **AI 操作**　按需向所选模型发送任务文字、页面信息或画面。看屏时请避开隐私和支付页面。
- **云端语音**　开启后，普通聆听和听写期间检测到的每句话都会发给语音服务商，可能包含旁人的谈话。

应用申请了联网权限。关闭两项实验室服务后，日常控制与听写均在本机完成。个人词典、指令和使用记录保存在本机。

## 参与项目

遇到听不懂的口令或点不到的按钮，欢迎在 [Issues](https://github.com/qbhugo666/YanChuFaSui/issues) 写下手机型号、Android 版本、所在页面、口令和实际结果。请勿公开私人录音、聊天或密钥。

如果它让你少费了一点力气，欢迎点个 **Star**，或分享给同样需要它的人。也欢迎提交代码和文档改进。

[版本记录](CHANGELOG.md)　·　[项目里程碑](MILESTONES.md)　·　[内置命令词表](app/src/main/assets/commands.json)

<details>
<summary><strong>开发者 · 架构、模型与构建</strong></summary>

### 从声音到动作

Silero VAD 切分语音 → SenseVoice 本机转写 → 匹配口令和参数 → Android 无障碍服务执行。

命令执行结果与使用记录相关联。部分入口能观察页面变化，但派发成功不等于页面业务操作一定完成，也不会自动补点。

### 从源码构建

构建需要 JDK 17、Gradle 8.5、Android SDK 34 和 Python 3.11 或更高版本。本仓库没有 Gradle Wrapper，需自行准备 Gradle。

构建机首次运行前请执行 `python -m pip install numpy onnx`。Gradle 会在本地检查原始模型和词表，再生成带口令候选的单份模型。手机端无需 Python、网络或个人录音。

```powershell
git clone https://github.com/qbhugo666/YanChuFaSui.git
cd YanChuFaSui
```

模型文件不进入源码仓库。请按 [SenseVoice 官方下载说明](https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html) 准备 int8 模型，以及 [Silero VAD 官方下载说明](https://k2-fsa.github.io/sherpa/onnx/vad/silero-vad.html) 的 16 kHz 模型：

| 放入 app/src/main/assets/ 的文件 | 来源 |
|---|---|
| `sensevoice.int8.onnx` | 官方 int8 模型包的 `model.int8.onnx`，重命名后放入 |
| `silero_vad.onnx` | k2-fsa 维护的 16 kHz Silero VAD 模型 |
| `tokens.txt` | 与 SenseVoice 模型配套，仓库已包含 |
| `commands.json` | 项目命令词表，仓库已包含 |

配置 Android SDK 路径后：

```powershell
gradle :app:testDebugUnitTest :app:verifySpeechPackage --max-workers=1
```

Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。正式构建使用 `assembleRelease` 与 `verifySpeechReleasePackage`，签名密钥由发布者自行提供，仓库不包含密钥。部分本机实验测试需要未公开的夹具，缺失时只跳过对应实验。

</details>

### 致谢与许可

感谢 [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx)、[SenseVoice](https://github.com/FunAudioLLM/SenseVoice)、[Silero VAD](https://github.com/snakers4/silero-vad) 和 [pinyin4j](https://github.com/belerweb/pinyin4j)，为离线识别和中文匹配提供基础。

感谢 Cx330 的早期试用与反馈。

[Apache-2.0](LICENSE) © 2026 黄信豪 (Hugo)
