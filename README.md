# HyperStatus

HyperOS 4（Android 17）状态栏与小横条增强 **LSPosed 模块**：按 HyperOS 3.0 的机制重建状态栏跟随应用动画，并提供隐藏状态栏图标、隐藏桌面手势小横条、小横条跟随等功能。

需要 **Root**（用于授予 `WRITE_SECURE_SETTINGS` 与管理模块作用域），不修改 SystemUI 的 APK 本体；全部运行时 hook，卸载即还原。

---

## 功能

| 功能 | 状态 | 说明 |
|---|---|---|
| 状态栏跟随应用动画 | 🧪 实验可用 | 重建 3.0 的双状态栏窗口与内容栈，开/关应用时状态栏跟着应用卡片动画走，主要由系统原生跟随逻辑驱动 |
| 状态栏图标隐藏 | ✅ | 电池、信号、Wi-Fi、蓝牙、静音/振动、闹钟、勿扰、定位、耳机、飞行模式、VPN、NFC，逐项开关 |
| 仅在控制中心显示 | ✅ | 被关掉的图标在状态栏不画，下拉控制中心仍然可见 |
| 桌面隐藏小横条 | ✅ | 桌面不画手势横条，进入应用自动恢复 |
| 小横条跟随卡片 | ✅ | 小横条挂在应用卡片上，开/关应用时跟卡片一起走，回桌面自动交还 |
| 透明度渐变时长 | ✅ | 横条淡入淡出 0–600ms，默认 300ms，0 = 立即切换 |
| 恢复默认 | ✅ | 在状态栏/小横条页一键清空本模块写入的设置项 |
| 关于页赞助 | ✅ | 展示微信赞赏码与支付宝收款码 |

功能开关默认关闭，模块总开关默认启用。

---

## 原理（简版）

**状态栏跟随**：HyperOS 3.0 靠「两块状态栏窗口」实现跟随——`mStatusBar[0]` 给桌面、`mStatusBar[1]`（`type=2041`，`title=StatusBar1`）给应用任务，再由系统自己的 `MiuiStatusBarController` / `animateStatusBarTo()` 逐帧驱动 alpha 与位置。HyperOS 4 只保留了代码，没有创建第二块状态栏窗口。

本模块按 3.0 的结构在 SystemUI 侧补出第二块状态栏：

1. 从 `StatusBarWindowControllerStore` 创建真正的 `StatusBarWindowControllerImpl`（2041 窗口、`StatusBar1`），并从 `StatusBarInitializerStore` 启动第二块系统 Compose 状态栏内容；
2. 让第二块窗口与 Home 控制器同步 `apply`、旋转/高度计算和当前状态；
3. 放开 WM 的 `BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED()` 门控；
4. 还原 3.0 的窗口/控制器状态语义与最近任务状态映射（4.0 的 13/14/15 → 3.0 的 7/3/0）。

**小横条跟随**：照 3.0 的 `BarFollowAnimationImpl` 给每个任务自建导航栏容器，把导航栏表面镜像挂进去，跟着卡片动画走，收尾时再还原。

---

## 环境

- HyperOS 4（Android 17）；主要开发和实测在 HyperOS 4 设备上，3.0 逻辑对照 HyperOS 3.0.4.0
- **Root** + LSPosed（API 102 及以上）
- 作用域：**系统界面**（`com.android.systemui`）+ **系统**（`android`）

状态栏跟随必须同时勾选 `android` 作用域——它需要 WindowManager 侧配合；图标隐藏和小横条功能也建议保留双作用域。只勾选「系统界面」时无法完整还原状态栏跟随。

---

## 安装

1. 安装 APK；
2. 在 LSPosed 里启用模块，作用域同时勾选「系统界面」和「系统」；
3. 重启手机（状态栏跟随在系统服务里生效，必须整机重启，只重启 SystemUI 不够）；
4. 打开模块：首次启动会尝试请求 **Root 权限**，用于授予 `WRITE_SECURE_SETTINGS`；
   - 如果首页显示「获取 Root 权限」，点它并允许 Root 授权；
   - 没有 Root 权限时无法写入系统设置、保存开关或检测模块状态；
   - 也可以手动执行：

```bash
adb shell pm grant btm.m.hyperstatus android.permission.WRITE_SECURE_SETTINGS
```

5. 先打开顶部「启用模块」，再按需打开「状态栏跟随应用动画（实验）」「状态栏图标隐藏」「桌面隐藏小横条」「小横条跟随应用动画（实验）」（后两个都在「小横条功能」页）。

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

- 预发布：`0.x.x-rcxx`，正式版：`0.x.x`。当前预发布 `0.1.1-rc02`。
- `versionCode` 只作安装序号，Android 要求覆盖安装时递增，与对外版本号解耦；当前 `versionCode` 为 177。
- 发布新版本时递增 `versionName`；开发过程中出测试包只递增 `versionCode`。

---

## 已知限制

- 状态栏跟随仍是实验功能，只在部分 HyperOS 4 设备上验证；不同机型 / ROM 版本的双栏窗口结构可能不同。
- 极快速连续打断应用开合时，状态栏跟随可能偶发失效，正常再次切换应用可恢复。
- 进出最近任务时状态栏不跟随（避免卡片上带出状态栏图标）。
- 桌面隐藏小横条开启时，个别场景下横条可能残留极淡的影，属已知观感问题。

---

## 许可证

[MIT](LICENSE)

## 反馈与赞助

酷安：<https://www.coolapk.com/u/35129774>

关于页内的「赞助」入口可打开微信赞赏码和支付宝收款码。
