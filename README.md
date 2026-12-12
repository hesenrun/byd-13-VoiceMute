# BYD Voice Mute（LSPosed 模块）

只屏蔽比亚迪车机的一条语音提示：**「请勿在行驶中切换挡位」**。
其余所有提醒（安全带、开门、保养、胎压、超速…）保持原样，一行都不改。

| 项目 | 值 |
|---|---|
| 设备 | 比亚迪 DiLink 4.0（trinket / QCM6125 / Android 10） |
| 系统版本 | `eng.build.20260124.012802`（13.1.22.2601230.1） |
| 目标应用 | `com.android.voicereminder`（`/system/app/VoiceReminder`） |
| 运行环境 | Magisk + Zygisk + LSPosed |
| 模块版本 | **4.1**（versionCode 41） |
| 工程形态 | 标准 Android Studio / Gradle 工程（AGP 9.3.3，Gradle 9.5.0） |

> 只在这台车的这套固件上验证过。其它车型/固件请先看 [兼容性与失效排查](#七兼容性与失效排查)。

---

## 一、为什么只能 hook

这条提示是**系统级 TTS 播报**，不是通知，也不是播放音频文件：

```
倒挡 / 换挡事件
  → msg what=0x196                      (ReminderService 内部 Handler)
  → play(resId=0x7f03000c, text="请勿在行驶中切换挡位")
  → msg what=0x403 arg1=0x7f03000c
  → do_play(resId=0x7f03000c)
  → synth("请勿在行驶中切换挡位", "XiaoKun_")   ← 云知声 TTS
  → playPendlingList() → 实际发声
```

没有 MediaPlayer、没有通知、没有 Toast，文案来自字符串资源、由 TTS 合成。
所以只能从调用链上拦：在 `com.android.voicereminder` 进程里，把这条链的入口掐掉。

## 二、模块做了什么

在 `com.android.voicereminder` 进程内下 hook，**任一命中即返回**：

| Hook 点 | 拦截条件 |
|---|---|
| `ReminderService.play(int)` | 资源 id 命中，或解析出的文本匹配 |
| `ReminderService.do_play(int)` | 同上 |
| `ReminderService.checkPlay(int, String)` | 同上（int 参数或 String 参数任一命中） |
| `ReminderService.synth(String, String)` | 文本匹配 |
| `ReminderService` 内部的 `Handler.handleMessage` | `what == 0x196`，或 `what == 0x403 && arg1 == 0x7f03000c` |

匹配规则（**文本优先，抗资源重编号**）：

```
包含 "请勿在行驶中切换挡位" / "行驶中切换挡位" / "切换挡位"
或 resId == 0x7f03000c（已知固件上的快路径）
或英文 "shift gear" / "change gear" / "shift gears"
```

几个实现上的细节：

* `Handler` 不是写死 `ReminderService$4` / `$5`，而是用 `getDeclaredClasses()` 扫描出所有
  `Handler` 子类再 hook；固件重排匿名类编号也不会失效（名字只作为兜底）。
* 拦截时按被 hook 方法的**真实返回类型**给出结果（void → null、boolean → false、int → 0…），
  避免 `checkPlay` 之类的方法因为拿到 null 而抛 `NullPointerException`。
* 模块入口先判断包名，作用域勾错了也只会空转，不会碰别的应用。

## 三、安装

```bash
adb install -r BYD-VoiceMute-4.1.apk
```

然后在 LSPosed 管理器里：

```
1. 模块 → 启用 "BYD 语音静音" / "BYD Voice Mute"
2. 点进去 → 作用域：只勾 com.android.voicereminder
   （APK 里已用 xposedscope 预置了这个作用域，正常情况下不用手改）
3. 重启系统
```

⚠️ **作用域只勾 `com.android.voicereminder`**。不要勾 `com.byd.autovoice`（语音助手本体）
或系统框架，否则可能影响语音唤醒 —— 模块本身也只在这个包里工作。

重启后确认已注入（LSPosed → 日志）：

```
BYD-VoiceMute: loaded into com.android.voicereminder
BYD-VoiceMute: hooks installed (4 methods + 2 handler class(es))
```

## 四、验证证据

诊断模式（只记录、不拦截）抓到的原始调用链，2026-12-04 实测：

```
14:11:49.148  [VoiceMute] msg what=0x196 arg1=0 arg2=0 obj=null
14:11:49.149  [VoiceMute] play(resId=0x7f03000c, text=请勿在行驶中切换挡位)
14:11:49.152  [VoiceMute] msg what=0x403 arg1=2130903052
14:11:49.152  [VoiceMute] do_play(resId=0x7f03000c, text=请勿在行驶中切换挡位)
14:11:49.153  [VoiceMute] synth(arg0=请勿在行驶中切换挡位, arg1=XiaoKun_)
14:11:52.455  [VoiceMute] playPendlingList()
```

拦截版（3.0 / 4.0 / 4.1）同一动作：

```
14:17:10.789  [VoiceMute] BLOCK msg 0x196
（之后没有任何 play / do_play / synth）
```

> 上面两段是早期版本（日志前缀 `[VoiceMute]`）的原始记录。4.1 的前缀是
> `BYD-VoiceMute:`，并会把命中的参数一起打出来，例如
> `BYD-VoiceMute: BLOCK msg what=0x196 arg1=0x0`。

## 五、用 Android Studio 构建

直接用 Android Studio 打开仓库根目录（`BYD-VoiceMute/`），等一次 Gradle Sync 完成即可。
也可以纯命令行：

```bash
# macOS / Linux
./gradlew assembleRelease

# Windows
gradlew.bat assembleRelease
```

产物：

```
app/build/outputs/apk/release/BYD-VoiceMute-release.apk
```

环境要求：

| 组件 | 版本 |
|---|---|
| Android Gradle Plugin | 9.3.3 |
| Gradle | 9.5.0（`gradle/wrapper` 已提交，无需本机安装） |
| JDK | 21（AGP 9 要求 17+） |
| compileSdk | 36 |
| minSdk / targetSdk | 24 / 26 |

首次构建需要联网从 `google()` / `mavenCentral()` 下载 AGP 与 R8（约 100 MB 量级），
之后有本地缓存即可离线构建。国内网络慢时可把 `settings.gradle` 里的仓库换成阿里云镜像
（文件末尾有注释示例）。

工程本身很小，值得知道的几点：

* **没有 AndroidX、没有 Kotlin 运行时**：`app/build.gradle` 里显式排掉了 AGP 9 内置 Kotlin
  带进来的 `kotlin-stdlib`，否则 APK 会从 40 KB 涨到 2 MB。
* Xposed API 用 `compileOnly files('libs/api-82.jar')`：编译期可见，运行期由 LSPosed 提供，
  不会打进 dex。
* 签名配置在 `app/build.gradle` 的 `signingConfigs.release`，debug 复用同一套密钥，
  这样 `adb install -r` 在 debug/release 之间也能直接覆盖。
* 版本号只有一处：`app/build.gradle` 的 `versionCode` / `versionName`。

## 六、仓库结构

```
BYD-VoiceMute/
├─ app/
│  ├─ build.gradle                     # namespace / SDK / 签名 / 依赖
│  ├─ libs/api-82.jar                  # Xposed API（compileOnly）
│  └─ src/main/
│     ├─ AndroidManifest.xml           # xposedmodule / description / minversion / scope
│     ├─ assets/xposed_init            # com.bydtool.voicemute.Hook
│     ├─ java/com/bydtool/voicemute/Hook.java
│     └─ res/                          # 应用名、模块说明（中/英）、图标、默认作用域
├─ keystore/voicemute-debug.jks        # 公开测试签名，见「九、签名」
├─ gradle/wrapper/ · gradlew · gradlew.bat
├─ build.gradle · settings.gradle · gradle.properties
├─ local.properties                    # 本机 SDK 路径（git 忽略）
└─ .github/workflows/build.yml         # CI：Gradle 构建 + tag 自动发版
```

## 七、兼容性与失效排查

* 资源 id `0x7f03000c` 只对当前固件有效；**字符串匹配是主判据**，资源重编号后仍能工作。
* 消息 id `0x196` / `0x403` 是 `ReminderService` 内部常量，固件大改后可能变化。
* `what == 0x196` 是无条件拦截的（它就是“换挡了”这一条）。如果哪天发现别的提醒也被吞了，
  说明 id 被复用 —— 用下面的方法确认后改成文本匹配。

失效时用**诊断模式**重新抓一次调用链：把
`app/src/main/java/com/bydtool/voicemute/Hook.java` 里的

```java
private static boolean sDiagnostic = false;
```

改成 `true`，重新构建安装，照常触发一次换挡，然后看 LSPosed 日志。
诊断模式**只记录、不拦截**，日志形如：

```
BYD-VoiceMute: loaded into com.android.voicereminder
BYD-VoiceMute: msg what=0x196 arg1=0x0 arg2=0x0
BYD-VoiceMute: call play(0x7f03000c, "请勿在行驶中切换挡位")
BYD-VoiceMute: call do_play(0x7f03000c)
BYD-VoiceMute: call synth("请勿在行驶中切换挡位", "XiaoKun_")
```

拿到新的 id / 文案后更新 `Hook.java` 顶部的常量即可。

## 八、卸载 / 还原

```bash
# LSPosed 管理器 → 取消勾选模块 → 重启（或直接卸载 APK）
adb uninstall com.bydtool.voicemute
```

模块**不修改任何系统分区**、不写 `/system`、不常驻进程，卸载即完全还原。

## 九、签名

仓库里的 `keystore/voicemute-debug.jks` 是给这个模块专用的**公开测试签名**
（alias `voicemute`，口令 `voicemute`，PKCS12）。放在仓库里是为了：

* 任何人本地构建出来的 APK 签名一致，可以互相覆盖安装；
* CI 发版和本地构建的 APK 可以直接 `adb install -r` 升级，用户不用先卸载。

它只用于侧载，**不要拿它签任何要上架/涉及敏感权限的东西**。

换成自己的签名：改 `app/build.gradle` 里的 `signingConfigs.release`（或用
`-P` 属性/`keystore.properties`，随你）。换签名后，已装旧版必须先
`adb uninstall com.bydtool.voicemute` 再装。

## 十、许可与免责

* 本模块代码 MIT，见 [LICENSE](LICENSE)。
* Xposed API 版权归 rovo89 / LSPosed 团队；仓库内的 `api-82.jar` 仅用于编译。
* 不包含任何比亚迪代码、固件或音频资源，所有 id / 文案均来自运行期观察。
* 车机是安全相关设备：本模块只吞掉一条提示音，**不改变任何车辆控制逻辑**。
  是否屏蔽这条提示、以及由此产生的后果，由使用者自行判断和承担。

---

## English

An LSPosed module that mutes exactly one spoken reminder on BYD DiLink 4.0 head
units — “do not shift gears while driving” — and leaves every other reminder
untouched. It hooks `com.android.voicereminder` and blocks the reminder on the
TTS call chain (`play` / `do_play` / `checkPlay` / `synth`, plus the internal
`Handler` messages `0x196` and `0x403`), matching on the resolved string so a
resource renumbering does not break it.

This is a plain Android Studio project (AGP 9.3.3, Gradle 9.5.0, JDK 21,
compileSdk 36). Build with:

```bash
./gradlew assembleRelease        # gradlew.bat on Windows
```

The APK lands in `app/build/outputs/apk/release/`. Install with `adb install -r`,
enable the module in LSPosed, keep the scope limited to
`com.android.voicereminder`, then reboot. Licensed under MIT; no BYD code or
assets are included.
