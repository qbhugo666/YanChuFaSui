<p align="center">
  <picture>
    <source media="(max-width: 640px) and (prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/hero-mobile-dark.webp">
    <source media="(max-width: 640px) and (prefers-reduced-motion: reduce)" srcset="docs/readme/hero-mobile.webp">
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/hero-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/hero.webp">
    <source media="(max-width: 640px) and (prefers-color-scheme: dark)" srcset="docs/readme/motion/hero-mobile-dark.webp">
    <source media="(max-width: 640px)" srcset="docs/readme/motion/hero-mobile.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/hero-dark.webp">
    <img src="docs/readme/motion/hero.webp" width="100%" alt="YanChuFaSui controls Android with spoken Chinese. Say “点击设置” to open Settings and “返回” to go back.">
  </picture>
</p>

<p align="center">
  <a href="https://github.com/qbhugo666/YanChuFaSui/releases/latest"><img src="docs/readme/download.png" height="38" alt="Download the Android release"></a>&nbsp;
  <a href="https://yanchufasui.pages.dev/"><img src="docs/readme/website.png" height="38" alt="Project website"></a>
</p>

<p align="center">
  <a href="#get-started">Get started</a> · <a href="#common-commands">Commands</a> · <a href="#labs">Labs</a> · <a href="https://github.com/qbhugo666/YanChuFaSui/issues">Feedback</a> · <a href="https://x.com/qb2003qb" title="Read the developer’s notes on X">Dev log</a> · <a href="README.md">简体中文</a>
</p>

**YanChuFaSui (言出法随)** is an open-source Android app for hands-free voice control in Chinese. You can scroll, reply to messages, switch apps and dictate text offline.

[Download the 29-second demo (MP4)](docs/readme/motion/overview.mp4?raw=true) · The animations illustrate the controls. See **Get started** for recordings from a real phone.

## Get started

1. **Install** the [Android APK](https://github.com/qbhugo666/YanChuFaSui/releases/latest) on a phone running Android 7.0 or later.
2. **Enable voice control.** Allow microphone access and turn on 言出法随 in Android’s Accessibility settings. Return to the app. If you don’t see 「正在聆听」 (listening), tap 「开始控制」 (start control).
3. **Try a tap.** Speak the Chinese phrases. The English translations explain what each command does. Say 「显示编号」 (show numbers). If your target is labeled **3**, say **「点击三」** (tap three).

<p>
  <picture>
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/controls-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/controls.webp">
    <source media="(max-width: 640px) and (prefers-color-scheme: dark)" srcset="docs/readme/motion/controls-mobile-dark.webp">
    <source media="(max-width: 640px)" srcset="docs/readme/motion/controls-mobile.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/controls-dark.webp">
    <img src="docs/readme/motion/controls.webp" width="100%" alt="Say “点击三” to open app 3, “网格密一点” to switch from 12 cells to 40, or “降低五” to lower slider 5. “重复两次” lowers it two more steps.">
  </picture>
</p>

- **No number?** Say 「显示网格」 (show grid), choose progressively smaller cells and say 「轻点」 to tap the center.
- **Adjust brightness.** If the brightness slider is labeled 5, say 「降低五」 to lower it by one step.
- **Finish.** Say 「隐藏」 to hide the numbers or grid. Say 「退出」 to stop listening.

<details>
<summary><strong>Phone recordings · Numbered taps, grid, dictation and sensitivity</strong></summary>

These recordings show an earlier version. Some screens look different today.

<table>
<tr><td align="center" width="50%"><strong>Tap by number</strong><br><br><picture><source media="(prefers-reduced-motion: reduce)" srcset="website/publish-ready/assets/hero-home-demo-poster.jpg"><img src="website/publish-ready/assets/hero-home-demo.webp" width="230" alt="Show numbers on the home screen and open YanChuFaSui by saying tap three"></picture></td>
<td align="center" width="50%"><strong>Narrow the grid</strong><br><br><picture><source media="(prefers-reduced-motion: reduce)" srcset="website/publish-ready/assets/grid-targeting-poster.jpg"><img src="website/publish-ready/assets/grid-targeting.webp" width="230" alt="Choose smaller grid cells and tap the target"></picture></td></tr>
<tr><td align="center"><strong>Dictate and edit</strong><br><br><picture><source media="(prefers-reduced-motion: reduce)" srcset="website/publish-ready/assets/voice-input-demo-poster.jpg"><img src="website/publish-ready/assets/voice-input-demo.webp" width="230" alt="Dictate a message and replace a phrase with a synonym"></picture></td>
<td align="center"><strong>Adjust sensitivity</strong><br><br><picture><source media="(prefers-reduced-motion: reduce)" srcset="website/publish-ready/assets/sensitivity-demo-poster.jpg"><img src="website/publish-ready/assets/sensitivity-demo.webp" width="290" alt="Adjust speech recognition sensitivity in Settings"></picture></td></tr>
</table>

</details>

<details>
<summary><strong>Installation, upgrades and background permissions</strong></summary>

- **[Download the v0.59.22 APK](https://github.com/qbhugo666/YanChuFaSui/releases/download/v0.59.22/VoiceControl-v0.59.22.apk)** (about 263 MB) for ARM64 or ARMv7. The APK includes the offline speech model. Everyday commands and dictation work without an account, a connection or voice enrollment.
- You can install an official release over an older version signed with the same certificate. Debug and release builds use different signatures, so you can’t install one over the other. Back up your settings before switching builds.
- If listening stops when you switch apps, check your phone’s autostart and battery optimization settings. Everyday control works without a computer. On some devices, automatic recovery of the accessibility service requires one-time ADB authorization from a computer. You can also follow the prompts to restore it manually.
- Taps, text editing and slider adjustments depend on the controls each app exposes to Android accessibility services. Screenshots require Android 9 or later. Voice control during calls depends on whether your device and the calling app allow the microphone to be shared. The APK supports devices with 16 KB memory pages.
- A listening session lasts up to 25 minutes. You can adjust when the app checks in during a session. Voice commands can raise media volume to a maximum of 80%.
- Background conversations can trigger commands. Accents, similar sounds and missed syllables can affect recognition. Say 「退出」 when you finish.

</details>

<details>
<summary><strong>v0.59.21 · Playback tests for quiet speech, timing and false matches</strong></summary>

At the default sensitivity of 5, the phone can recheck the beginning of a quiet command such as 「双击」 (double tap) using audio it just heard. At levels 1–8, it can start recognizing a short offline command during a pause. If you continue speaking in the same utterance, it uses the full phrase.

| Desktop playback test | Before | After |
| --- | ---: | ---: |
| Correct matches at the original volume | 81 / 121 | 88 / 121 |
| Correct matches with simulated quiet speech and nighttime background noise | 11 / 100 | 39 / 100 |
| Average wait to detect the end of speech | 489 ms | 381 ms |
| False command matches in unrelated speech | 39 | 6 |

The first two tests used recordings from one speaker at sensitivity 5, before and after the changes in v0.59.21. The last two compared v0.59.3 with v0.59.21 using synthesized speech. The timing covers only the delay between the end of speech and the app detecting it. It excludes transcription and screen response. Results vary by voice, device and surroundings.

</details>

## Open WeChat Moments with one shortcut

Go to Settings → Personalization → Shortcuts (设置 → 个性化 → 快捷操作). Record the three steps below and save them as 「看朋友圈」. Next time, say **「执行看朋友圈」** to open Moments.

<p>
  <picture>
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/shortcut-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/shortcut.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/shortcut-dark.webp">
    <img src="docs/readme/motion/shortcut.webp" width="100%" alt="Say “执行看朋友圈” to run a saved shortcut that opens WeChat, taps Discover and opens Moments.">
  </picture>
</p>

A **shortcut** can connect steps across apps. To give a single action another name, record a **custom command**. For example, you can say 「退一步」 instead of 「返回」 to go back.

## Common commands

Tap a text field and say **「输入」** to start dictating. To change Saturday to Sunday in a message, say **「把周六改成周日」**.

<p>
  <picture>
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/dictation-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/dictation.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/dictation-dark.webp">
    <img src="docs/readme/motion/dictation.webp" width="100%" alt="Dictate “周六下午见” (See you Saturday afternoon). Say “把周六改成周日” (change Saturday to Sunday). The rest of the message stays the same.">
  </picture>
</p>

<table>
  <thead><tr><th align="left" width="172">Action</th><th align="left" width="720">What to say in Chinese</th></tr></thead>
  <tbody>
    <tr><td>Tap by text</td><td>「点击评论」 to tap Comment on the current screen</td></tr>
    <tr><td>Use the grid</td><td>「显示网格」 → 「第八格」 → 「轻点」 to tap the center of cell 8</td></tr>
    <tr><td>Long press</td><td>「长按」 → 「三」 to hold target 3</td></tr>
    <tr><td>Swipe</td><td>「向上滑动」 to swipe up or 「向左滑动」 to swipe left</td></tr>
    <tr><td>Dictate</td><td>Select a text field, say 「输入」 and speak your message</td></tr>
    <tr><td>Correct a character</td><td>「把工厂的工改成公园的公」 to replace 工 with the homophone 公</td></tr>
    <tr><td>Delete text</td><td>「删除五个」 to delete five characters before the cursor</td></tr>
    <tr><td>Navigate</td><td>「返回」 to go back or 「回桌面」 to go home</td></tr>
    <tr><td>Repeat</td><td>「重复两次」 to repeat the last action twice</td></tr>
  </tbody>
</table>

<details>
<summary><strong>More commands and tips</strong></summary>

- **Grid size.** 「显示网格」 starts with 12 cells. 「显示密集网格」 shows 40, then 「网格密一点」 increases the count to 60. Specify columns and rows with a phrase like 「显示四列六行网格」 (four columns and six rows), up to 90 cells.
- **Grid selection.** 「第八格」 followed by 「第二格」 narrows the selection twice. 「点击二」 taps the center of cell 2 in the current grid. 「轻点」 taps the center of the current selection. The grid stays visible after a tap. Say 「退回」 to go up one level or 「隐藏网格」 to close it.
- **Browsing.** Swipe in any of four directions or use 「向上摇移」 to make a smaller movement. Try 「双击」 (double tap), 「双指放大」 (zoom in) and 「双指缩小」 (zoom out). In WeChat Moments, you can select Like and Comment separately by number.
- **Text.** Move the cursor, replace words with 「把不错替换成很好」 or delete 1 to 50 characters before the cursor. If there are too few characters, the text stays intact. Add common words to your personal vocabulary. You can export and import your vocabulary and custom commands, which also support similar-sounding phrases.
- **System controls.** Try 「最近任务」 (recent apps), 「控制中心」 (quick settings), 「通知中心」 (notifications), 「增加音量」 or 「降低音量」 (volume up or down), 「截图」 or 「截屏」 (screenshot) and 「锁屏」 (lock screen).
- **Feedback.** The five bars in the listening indicator expand to nine as you speak louder. A short command replaces the bars with its name. The indicator temporarily disappears for voice-triggered screenshots. Numbers and grids stay visible.
- **Repeat.** You can repeat an action up to ten times. 「已全部派发」 in the usage log means the app sent all the requests. Check the screen to see the result.

[Browse the built-in commands](app/src/main/assets/commands.json)

</details>

## Labs

<p>
  <picture>
    <source media="(prefers-color-scheme: dark) and (prefers-reduced-motion: reduce)" srcset="docs/readme/lab-dark.webp">
    <source media="(prefers-reduced-motion: reduce)" srcset="docs/readme/lab.webp">
    <source media="(max-width: 640px) and (prefers-color-scheme: dark)" srcset="docs/readme/motion/lab-mobile-dark.webp">
    <source media="(max-width: 640px)" srcset="docs/readme/motion/lab-mobile.webp">
    <source media="(prefers-color-scheme: dark)" srcset="docs/readme/motion/lab-dark.webp">
    <img src="docs/readme/motion/lab.webp" width="100%" alt="Ask the AI assistant to find the font size setting. It opens Settings, selects Display and brightness, and stops at the font size page.">
  </picture>
</p>

Ask **「帮我找到调字号的地方」** (find the font size setting). The assistant looks for the right page and stops there, leaving your font size unchanged. You can also teach it a phrase such as 「以后我说开短视频，就打开抖音」 (when I say “open short videos,” open Douyin).

With **AI actions**, you can choose DeepSeek, Kimi, Zhipu or a compatible model. **Cloud speech** provides streaming speech recognition and works independently.

**Both services are off by default.** Enable either one in Settings → Labs (设置 → 实验室) with your own API key. Your provider may charge for usage.

<details>
<summary><strong>Assistant commands, screen access and memory</strong></summary>

Grant microphone access and enable the accessibility service. In AI actions → Model and key (AI 操作 → 模型与密钥), choose DeepSeek, Zhipu or Kimi, or enter an HTTPS endpoint compatible with Chat Completions and a model name. Enter the corresponding API key. You can leave Cloud speech off.

Read the notice and tap 「同意并开启」 to start listening. To return later, say 「小助手」 during a regular listening session or tap 「进入助手」 in Labs. You can chat, ask follow-up questions and give tasks without repeating the wake phrase. To change the goal, say 「改成打开微信朋友圈」.

The assistant can use number labels, the grid, sliders, volume controls, text editing and saved shortcuts. When it asks which menu to open, **say the option or tap it within 15 seconds**. Say 「取消」 to cancel. If you see 「可用编号打开」 near the end of a search, you have 10 seconds to open the destination yourself. You can say 「显示数字」 and then 「点击」 followed by the number.

| Try saying | What happens |
|---|---|
| 「给我讲个笑话」, then 「再短一点」 | The assistant tells a joke, then shortens it. Ordinary chat sends only text. |
| 「打开微信看朋友圈」 | The assistant looks for Moments under Discover. If WeChat opens in a chat, it looks for the Back button first. If there’s a draft, it asks before leaving. Say 「返回上页」 to go back or 「取消」 to cancel. |
| 「帮我找到调字号的地方」 | The assistant looks for the font size page without adjusting the setting. If a save prompt appears, say 「保存为调字号」 within 20 seconds. Next time, say 「执行调字号」 to replay the route offline. |
| 「这是什么页面？」 or 「这个游戏怎么玩？」 | If needed, the assistant sends one image of the current app. It displays a short answer without tapping anything. You can still say 「看屏幕，这一步该怎么做？」. |
| 「看屏幕，指出蓝色方块」 | The assistant highlights the blue tile without tapping it. To move it, say 「看屏幕，把蓝色方块拖到空位」. Each task is limited to 4 actions or 35 seconds. |
| 「点开绿色瓶子的洗发水」 | The assistant looks for the green shampoo bottle on the current screen and tries to tap its product image. |
| 「实时操作，看到蓝色方块就点它」 | The assistant watches the current app and tries to tap the blue tile when it appears. Each live task stops after 45 seconds, 16 images or 12 actions, whichever comes first. |
| 「帮我录一下屏」 | The assistant looks for the screen recorder in Quick Settings. Follow any confirmation prompt from Android. |
| 「以后我说开短视频，就打开抖音」 | Teach the assistant to open Douyin when you say 「开短视频」. This saves the phrase without opening the app. If only one app matches, 「我想刷一会儿短视频」 also works. |
| 「记住这个操作，叫开始演示」 | Name the last reusable action. Temporary numbers, tap positions and typed text are excluded. |
| 「记住我喜欢简短的回答」 | Ask for short replies across sessions. |
| 「查看记忆」「忘掉开始演示」 | Review memories or forget a specific one. |

**Fewer confirmation prompts.** When you clearly ask for the font size or display settings, the assistant recognizes equivalent menu names. It can open 「字体样式和大小」 for 「找字体」 without asking you to confirm the wording. It still asks when the target is unclear. Actions the model proposes, such as locking the screen or clearing a text field, still require confirmation. Say 「确认执行」 or 「取消」 within 15 seconds.

**Menu memory.** After reaching the requested page, the assistant remembers verified menu entries on your phone. Next time it can continue from the current page, checking each visible button again even if it has moved. It stops when it reaches the destination. It saves only the app identifier and verified menu names, with no screenshots, coordinates, temporary numbers or typed text. Completing a search manually doesn’t create a shortcut.

**Chat and navigation.** The assistant keeps up to three recent exchanges that pass its privacy checks in memory. It may send them to the selected model with your question. This temporary context stays off disk and clears when you leave the assistant. Navigation starts only when you ask to open an app or find a page. The assistant looks for menus locally first. If it asks the model for help, the model may receive the task, steps taken, page title and candidate button names and numbers.

**Memory and usage.** The app keeps up to 64 verified menu entries separately from the 100 actions and preferences you can teach it. Both stay on your phone when you leave the assistant or switch models. The app uses menu memories only on the device. Relevant preferences, names you’ve taught the assistant and shortcut names may accompany your request. The assistant can also reuse some verified phrases, such as volume adjustments, for the current session only.

Say 「忘掉字号」 to forget the font size route. In Settings → Labs → AI actions → Memory and usage (记忆与用量), you can remove individual entries and review the input, output and cache counts your model provider reports. These counts may be incomplete and exclude Cloud speech. Check the provider’s bill for actual charges. Manage saved shortcuts separately under 「快捷操作」.

**Screen features require Android 14 or later and a model that accepts images.** You can ask about the current screen without saying 「看屏幕」 first. The app shares images of the visible window and gesture positions with the selected model as needed. **Images may include web pages, WeChat conversations, home screen icons and personal information.** Only 「实时操作」 enables continuous observation. No images are sent between tasks or saved on the phone. The assistant can make mistakes, so avoid private screens and payments.

- **「停止操作」** stops the current task. When the assistant hears an unclear sound, it waits briefly to avoid mistaking background noise for a stop command.
- **「退出助手」** returns to regular listening. You can also tap 「退出助手」 in Labs.
- **「退出」** ends the listening session. The assistant also exits when the screen locks, a call starts or the listening session ends.

</details>

<details>
<summary><strong>Cloud speech, API keys and fees</strong></summary>

Subscribe to the hourly plan for Doubao streaming speech recognition 2.0. In Cloud speech (云端语音), enter the API key from your Volcengine speech console, read the notice and tap 「同意并开启」. Say commands such as 「点击二」 or 「向上滑动」 as usual. To dictate, select a regular text field and say 「输入」. The phone uses the same rules to carry out your commands.

With cloud speech enabled, the phone **automatically streams each utterance it detects to Volcengine** during regular listening and dictation. Audio may include nearby conversations and background sounds. Your account is billed for usage. Turn it off in Labs before discussing private information.

On-device recognition takes over if the connection drops or cloud recognition fails. Cloud speech is inactive during calls, while sharing the microphone and when the screen is locked. When the app detects a password field, recognition stays on the phone. The phone still keeps usage records.

API keys for both services are encrypted on your device and excluded from configuration exports. You can disable either service or remove its key in Labs. Removing a key from your phone leaves it active with the provider.

</details>

## Privacy and permissions

- **Offline control.** The microphone picks up commands and dictation during a session. Say 「退出」 to release it. Android’s accessibility service reads the interface, locates controls, performs taps and swipes, edits text and invokes system actions.
- **AI actions.** The selected model may receive task text, page details and screen images as needed. Avoid private screens and payments when using screen features.
- **Cloud speech.** When enabled, the phone streams each utterance it detects during regular listening and dictation to Volcengine. This can include other people’s conversations.

The app requests the `INTERNET` permission. With both Labs services off, commands and dictation run entirely on the phone. Custom commands, personal vocabulary and usage logs stay on your device. Review any configuration or diagnostic files you export before sharing them.

## Contribute

If the app misses a command or can’t tap a button, please [open an issue](https://github.com/qbhugo666/YanChuFaSui/issues). Include the phone model, Android version, screen, command, expected action and actual result. Leave out private recordings, conversations and API keys.

If the app has made your phone easier to use, consider giving the project a **star** or sharing it with someone who might find it helpful. Contributions to the code and documentation are welcome.

[Changelog](CHANGELOG.md) · [Milestones](MILESTONES.md) · [Built-in commands](app/src/main/assets/commands.json)

<details>
<summary><strong>Developers · Architecture, models and build instructions</strong></summary>

### From speech to action

```mermaid
flowchart LR
    A["Your voice"] --> B["Silero VAD<br/>Speech segmentation"]
    B --> C["SenseVoice<br/>Local transcription"]
    C --> D["Command matching and parameters"]
    D --> E["Android accessibility service"]
    E --> F["Taps · Swipes · Text · System actions"]
```

This diagram shows the default offline path. The app links each execution record to the original utterance. It can check for screen changes after some actions. Dispatch alone cannot confirm the outcome in another app. The app never automatically retries a tap.

### Build from source

Use JDK 17, Gradle 8.5, Android SDK 34 and Python 3.11 or later. This repository does not include a Gradle Wrapper.

Run `python -m pip install numpy onnx` once on the build machine. Gradle checks the original model and vocabulary locally and exports one model with command candidates. Offline control on the phone requires no Python, network connection or voice enrollment.

```powershell
git clone https://github.com/qbhugo666/YanChuFaSui.git
cd YanChuFaSui
```

Models are not included in the source repository. Follow the official [SenseVoice download instructions](https://k2-fsa.github.io/sherpa/onnx/sense-voice/pretrained.html) for the int8 model and the [Silero VAD instructions](https://k2-fsa.github.io/sherpa/onnx/vad/silero-vad.html) for the 16 kHz model.

| File in app/src/main/assets/ | Source |
|---|---|
| `sensevoice.int8.onnx` | Rename `model.int8.onnx` from the official int8 model archive |
| `silero_vad.onnx` | The 16 kHz Silero VAD model maintained by k2-fsa |
| `tokens.txt` | Matching SenseVoice token table included in this repository |
| `commands.json` | Project command table included in this repository |

Configure your Android SDK path, then run the tests and verify the debug package.

```powershell
gradle :app:testDebugUnitTest :app:verifySpeechPackage --max-workers=1
```

The Debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`. Release builds use `assembleRelease` and `verifySpeechReleasePackage`, with your own signing configuration. Signing keys are not included. Some experimental tests use private fixtures. Only those tests are skipped if the fixtures are missing.

</details>

### Credits and license

Built with [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx), [SenseVoice](https://github.com/FunAudioLLM/SenseVoice), [Silero VAD](https://github.com/snakers4/silero-vad) and [pinyin4j](https://github.com/belerweb/pinyin4j).

Thanks to Cx330 for early testing and feedback.

[Apache-2.0](LICENSE) © 2026 黄信豪 (Hugo)
