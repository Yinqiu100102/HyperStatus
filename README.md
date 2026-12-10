# HyperStatus

LSPosed 模块，用于**状态栏与小横条的美化与修改**：隐藏桌面底部的手势小横条、进入应用自动恢复，并提供过渡动画与生效范围等定制项。

当前版本 `0.1.0-rc04`，包名 `btm.m.hyperstatus`，作用域 `com.android.systemui`。

---

## 功能

| 功能 | 说明 |
|---|---|
| 桌面隐藏小横条 | 桌面时跳过手势横条的绘制，进入应用正常显示 |
| 透明度渐变 | 横条出现/消失的淡入淡出时长可调（默认 300ms），0 为立即切换 |
| 白名单 | 指定哪些应用下也要隐藏（当前版本固定为 `com.miui.home`） |
| 状态栏图标隐藏 | 总开关 + 逐个控制电池、信号、Wi-Fi、蓝牙、静音等图标的显示/隐藏 |
| 仅控制中心显示 | 被关闭的图标不在状态栏显示，下拉控制中心后仍能看到 |

**不改变**触摸区、手势操作和返回键逻辑——只影响绘制。

配套的应用界面提供主题模式（跟随系统 / 浅色 / 深色）、悬浮导航栏与背景模糊等外观选项，用于统一模块设置页的观感。

---

## 构建

需要 JDK 17+、Android SDK Platform 37。

```bash
# 1. 放签名密钥（不进仓库）
mkdir -p keystore
cp /path/to/debug.keystore keystore/debug.keystore

# 2. 写 SDK 路径
echo "sdk.dir=/path/to/android-sdk" > local.properties

# 3. 构建
./gradlew assembleRelease
```

产物：`app/build/outputs/apk/release/app-release.apk`

签名可通过环境变量覆盖，详见 [keystore/README.md](keystore/README.md)。

### 关于 R8

release 开启了 `isMinifyEnabled` + `isShrinkResources`，dex 从 24 MB 压到 2.5 MB。

`app/proguard-rules.pro` 里对 Xposed 入口做了 keep——`assets/xposed_init` 是**字符串反射加载**，类名一旦被混淆模块就废了：

```proguard
-keep class btm.m.hyperstatus.MainHook { *; }
-keep class btm.m.hyperstatus.Hook { *; }
-keep class de.robv.android.xposed.** { *; }
```

---

## 安装

1. 装 APK
2. LSPosed 里启用模块，作用域勾选 **系统界面**
3. 重启系统界面（应用内有按钮）或重启手机
4. 首次使用会尝试通过 `su` 自动授予 `WRITE_SECURE_SETTINGS`
   - 没 root 授权时手动执行：`adb shell pm grant btm.m.hyperstatus android.permission.WRITE_SECURE_SETTINGS`

---

## 激活状态检测

应用里显示的激活状态，表示「模块有没有真的被 LSPosed 注入进 SystemUI」，**不是**功能开关。

应用进程里既没有 `XposedBridge`，也问不到 LSPosed 的启用状态，所以不能靠读配置判断。
现在的做法是一次握手，通道借用 `Settings.Global`（两边都能碰，SystemUI 又是 system uid）：

1. 应用侧写一个随机 token 到 `hidepill_probe`，并监听 `hidepill_ack`
2. 只有真的活着的 SystemUI 侧（`Hook` 里注册的 `ContentObserver`）会把 token 原样写回 `hidepill_ack`
3. 应用侧等到回写才显示「模块已激活」，1.5 秒内没等到就是「模块未激活」

好处是状态可证伪：模块在 LSPosed 里被关掉、或者作用域没勾选，握手就没回应；
反过来只要还能握手，就说明钩子确实在跑。页面在 `onResume` 时重测，也可以手动点「重新检测激活状态」复查。

握手用的键都只是内部状态，和用户配置分开：

| 键 | 含义 |
|---|---|
| `hidepill_probe` | 应用侧写入的探测 token |
| `hidepill_ack` | SystemUI 侧回写的 token |
| `hidepill_hook_seen` | SystemUI 最后一次被确认活着的时间戳（用于显示「上次生效」） |
| `hidepill_hook_count` | 上次加载时挂上的钩子数量，`0` 表示注入了但一个钩子都没挂上 |

---

## 配置存储

设置写在 `Settings.Global`，键名保持 `hidepill_*` 前缀（历史原因，改名会丢配置）：

| 键 | 含义 | 默认 |
|---|---|---|
| `hidepill_enabled` | 是否启用隐藏 | `1` |
| `hidepill_pkgs` | 白名单包名（空格分隔） | `com.miui.home` |
| `hidepill_fade_ms` | 渐变时长（毫秒） | `220` |

---

## 致谢

- [Miuix](https://github.com/compose-miuix-ui/miuix) — 设置页 UI 框架
- [KernelSU](https://github.com/tiann/KernelSU) — 页面骨架与交互参考
- [HyperMusicCover-Enhanced](https://github.com/Lewewe/HyperMusicCover-Enhanced) — 顶栏模糊与分页动画参考

---

## 反馈

酷安：<https://www.coolapk.com/u/35129774>
