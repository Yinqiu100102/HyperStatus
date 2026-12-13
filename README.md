# HyperStatus

HyperOS 状态栏与小横条增强 **LSPosed 模块**：隐藏状态栏图标、让状态栏跟随应用卡片动画、隐藏并跟随桌面手势小横条。

只改绘制和 Surface 层级，**不接管触摸区、手势和返回键逻辑**；**不修改 SystemUI 的 APK 本体**，全部运行时 hook，卸载即还原。

---

## 功能

| 功能 | 状态 | 说明 |
|---|---|---|
| 状态栏跟随应用卡片动画 | 🧪 实验可用 | 开/关应用时状态栏跟着应用卡片一起缩进、位移、归位，和 HyperOS 3.0.306 的逻辑对齐 |
| 状态栏图标隐藏 | ✅ | 电池、信号、Wi-Fi、蓝牙、静音/振动、闹钟、勿扰、定位、耳机、飞行模式、VPN、NFC，逐项开关 |
| 仅在控制中心显示 | ✅ | 被关掉的图标在状态栏不画，下拉控制中心仍然可见 |
| 桌面隐藏小横条 | ✅ | 桌面不画手势横条，进入应用自动恢复 |
| 小横条跟随卡片 | ✅ | 小横条挂在应用卡片上，开/关应用时跟卡片一起走，回桌面自动交还 |
| 透明度渐变时长 | ✅ | 横条淡入淡出 0–600ms，默认 300ms，0 = 立即切换 |
| 恢复默认 | ✅ | 一键清掉本模块写入的所有设置项 |

所有功能开关**默认关闭**，主开关（启用模块）和各功能开关互相独立。

---

## 原理（简版）

**状态栏跟随**：HyperOS 3.0 靠「两块状态栏窗口」实现跟随——`mStatusBar[0]` 给桌面、`mStatusBar[1]`（`type=2041`，`title=StatusBar1`）给应用任务，再由系统自己的 `animateStatusBarTo()` 逐帧驱动 alpha 与位置。HyperOS 4 只保留了代码、没创建第二块窗口，功能整段变成死代码。

本模块做的事：

1. 在 SystemUI 侧补出第二块状态栏窗口（复用 `StatusBarWindowControllerImpl` 的布局参数，`type=2041`，四个旋转各一份独立 LP）；
2. 放开 `BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED()` 这个门控；
3. 让 WindowManager 把这块窗口真正纳入系统栏流程（可见性、`WindowState.show`、system bar attributes）；
4. 之后完全交给系统原生的双栏跟随动画，本模块不手写任何插值参数。

**小横条跟随**：HyperOS 3.0 的 `MiuiNavigationBarController` 会给每个应用任务挂一块导航栏容器（`Task.mNavBarParent`），home/app 两块 bar 表面做 alpha 交叉淡入淡出，全程没有 reparent。HyperOS 4 把这个控制器删了，容器字段还在。

本模块照 3.0 的做法自建「每任务导航栏容器」（`setContainerLayer` + 父层设为任务 SurfaceControl），把导航栏表面**镜像**挂进去，于是它自然跟着卡片动画走，收尾时再还原。

---

## 环境

- HyperOS 3 / HyperOS 4（Android 15+）；主力开发和实测在 **HyperOS 4（Android 17）**
- root + LSPosed（API 102 及以上）
- 作用域：**系统界面**（`com.android.systemui`）+ **系统**（`android`）

状态栏跟随必须同时勾选 `android` 作用域——它要在 WindowManager 侧拿 SurfaceControl，只在系统服务里生效。图标隐藏依赖小米自己的图标屏蔽表，AOSP 系 ROM 有兜底实现但不保证生效。

---

## 安装

1. 安装 APK；
2. 在 LSPosed 里启用模块，作用域同时勾选「系统界面」和「系统」；
3. 重启手机（状态栏跟随在系统服务里生效，必须整机重启，只重启 SystemUI 不够）；
4. 首次启动会尝试自动授予 `WRITE_SECURE_SETTINGS`，失败时手动执行：

```bash
adb shell pm grant btm.m.hyperstatus android.permission.WRITE_SECURE_SETTINGS
```

5. 打开模块，先开顶部「启用模块」，再按需打开「状态栏跟随应用动画（实验）」「状态栏图标隐藏」「桌面隐藏小横条」。

---

## 调试

模块把运行状态写进 `Settings.Global`，一行就能看全：

```bash
# 状态栏跟随：挂载次数 / 命中次数 / 抓到的栏 / 动画事件环
adb shell settings get global hidepill_follow_diag

# 第二块状态栏窗口（StatusBar1）状态
adb shell settings get global hidepill_appbar_diag

# 状态栏图标隐藏
adb shell settings get global hidepill_sb_diag

# 日志
adb logcat -s HidePill
```

看动画细节可以把动画放慢再复现（记得改回 1）：

```bash
adb shell settings put global window_animation_scale 10
adb shell settings put global transition_animation_scale 10
adb shell settings put global animator_duration_scale 10
```

---

## 构建

需要 JDK 21、Android SDK Platform 37。

```bash
mkdir -p keystore
cp /path/to/debug.keystore keystore/debug.keystore
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleRelease
```

产物在 `app/build/outputs/apk/release/app-release.apk`。签名读 `keystore/debug.keystore`（不入库），也可以用环境变量覆盖：`HYPERSTATUS_KEYSTORE` / `HYPERSTATUS_STORE_PASSWORD` / `HYPERSTATUS_KEY_ALIAS` / `HYPERSTATUS_KEY_PASSWORD`。

---

## 版本规则

测试阶段用语义化 rc 命名，**不随每次改动跳号**：

- 对外版本号 `0.1.x-rcNN`（当前 `0.1.1-rc01`）。功能没真正可用之前，同一个 `0.1.x` 内只递增 `rcNN`；某一项功能做完并能用了，才把 `0.1.x` 推向下一个数字。
- `versionCode` 只作「安装序号」：Android 要求覆盖安装时递增，与对外版本号解耦，需要出包安装时才 +1。

---

## 已知限制

- 状态栏跟随是实验功能，只在 HyperOS 4 的真机上验证过；不同机型 / ROM 版本的系统栏窗口结构可能不同，遇到问题请附上上面三条 diag 的内容。
- 进出最近任务时状态栏不跟随（避免卡片上带出状态栏图标）。
- 桌面隐藏小横条开启时，个别场景下横条可能残留极淡的影，属已知观感问题。

---

## 许可证

[MIT](LICENSE)

## 反馈

酷安：<https://www.coolapk.com/u/35129774>
