# HyperStatus

一个 LSPosed 模块，用来美化与精简 **HyperOS 的状态栏**：

- 隐藏状态栏上的图标（电池、信号、Wi-Fi、蓝牙、静音/振动、闹钟、勿扰、定位、耳机、飞行模式、VPN、NFC），每个图标单独开关，也可以设成「仅在控制中心显示」；
- 状态栏跟随应用卡片动画：开/关应用时，状态栏跟着应用卡片一起缩进、位移、再归位；
- 隐藏桌面底部的手势小横条，进入应用后自动恢复，淡入淡出时长可调。

只改绘制，不动触摸区、手势和返回键逻辑。

---

## 功能

| 功能 | 说明 |
|---|---|
| 状态栏图标隐藏 | 总开关 + 逐个控制图标显示/隐藏 |
| 仅控制中心显示 | 被关闭的图标在状态栏隐藏，下拉控制中心仍能看到 |
| 状态栏跟随动画 | 开/关应用时把状态栏 surface 挂到 `Task.getStatusBarParent()`，随应用卡片一起动，结束自动挂回 |
| 最近任务不跟随 | 进/出最近任务时不动状态栏，避免卡片上带出状态栏图标 |
| 隐藏手势小横条 | 桌面跳过横条绘制，进入应用正常显示 |
| 渐变时长 | 横条淡入淡出时长可调（0–600ms，默认 300ms） |
| 主题 | 跟随系统 / 浅色 / 深色，可选悬浮导航栏与背景模糊 |

---

## 版本规则

测试阶段用语义化 rc 命名，**不随每次改动跳号**：

- 对外版本号：`0.1.x-rcNN`（当前 `0.1.1-rc01`）。功能未真正可用前，同一个 `0.1.x` 内只递增 `rcNN`；
  某一项功能做完并能用了，才把 `0.1.x` 推到下一个数字。
- `versionCode`：只作「安装序号」，Android 要求覆盖安装时递增，与对外版本号解耦；
  需要出包安装时才 +1，不必每次改代码都动。

## 环境

- HyperOS / MIUI（Android 15+）
- root + LSPosed，作用域勾选「系统界面」（`com.android.systemui`）

状态栏图标隐藏依赖小米自己的图标屏蔽表；AOSP 系 ROM 有兜底实现，但不保证生效。

---

## 安装

1. 安装 APK
2. 在 LSPosed 里启用模块，作用域勾选「系统界面」
3. 重启系统界面（或重启手机）
4. 首次启动会尝试自动授予 `WRITE_SECURE_SETTINGS`；失败时手动执行：

```bash
adb shell pm grant btm.m.hyperstatus android.permission.WRITE_SECURE_SETTINGS
```

---

## 构建

需要 JDK 17+、Android SDK Platform 37。

```bash
mkdir -p keystore
cp /path/to/debug.keystore keystore/debug.keystore
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleRelease
```

产物在 `app/build/outputs/apk/release/app-release.apk`。签名读 `keystore/debug.keystore`（不入库）。

---

## 许可证

[MIT](LICENSE)

## 反馈

酷安：<https://www.coolapk.com/u/35129774>
