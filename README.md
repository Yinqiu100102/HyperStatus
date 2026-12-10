# HyperStatus

LSPosed 模块：**桌面隐藏底部手势小横条，进入应用自动恢复**。

当前版本 `0.1.0-rc02`，包名 `btm.m.hyperstatus`，作用域 `com.android.systemui`。

---

## 功能

| 功能 | 说明 |
|---|---|
| 桌面隐藏小横条 | 桌面时跳过手势横条的绘制，进入应用正常显示 |
| 透明度渐变 | 横条出现/消失的淡入淡出时长可调，0 为立即切换 |
| 白名单 | 指定哪些应用下也要隐藏（当前版本固定为 `com.miui.home`） |

**不改变**触摸区、手势操作和返回键逻辑——只影响绘制。

---

## 界面

基于 [Miuix](https://github.com/compose-miuix-ui/miuix) 0.9.5-rc05（Compose Multiplatform）构建。

底栏四页：

```
[首页]  [功能]  [主题]  [关于]
```

| 页面 | 内容 |
|---|---|
| **首页** | 状态大卡片（深绿/淡绿随深浅色切换）、启用模块开关、重启系统界面 |
| **功能** | 「小横条功能」入口 → 桌面隐藏小横条 + 渐变时长 |
| **主题** | 主题模式（跟随系统 / 浅色 / 深色）、悬浮导航栏、背景模糊 |
| **关于** | 应用图标、模块信息、反馈与建议、致谢 |

细节：

- 底栏翻页用 `HorizontalPager` + spring（`PagerNavigationSpringSpec`），距离决定速度而非时长
- 顶栏是 `miuix-blur` 的渐进模糊（`progressiveTextureBlur`），非半透明模拟
- 白名单页骨架取自 KernelSU v3.3.1 的超级用户页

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
3. 重启系统界面（首页有按钮）或重启手机
4. 首次使用会尝试通过 `su` 自动授予 `WRITE_SECURE_SETTINGS`
   - 没 root 授权时手动执行：`adb shell pm grant btm.m.hyperstatus android.permission.WRITE_SECURE_SETTINGS`

---

## 激活状态检测

首页那张卡片显示的是「模块有没有真的被 LSPosed 注入进 SystemUI」，**不是**功能开关。

应用进程里既没有 `XposedBridge`，也问不到 LSPosed 的启用状态，所以不能靠读配置判断。
现在的做法是一次握手，通道借用 `Settings.Global`（两边都能碰，SystemUI 又是 system uid）：

1. 应用侧写一个随机 token 到 `hidepill_probe`，并监听 `hidepill_ack`
2. 只有真的活着的 SystemUI 侧（`Hook` 里注册的 `ContentObserver`）会把 token 原样写回 `hidepill_ack`
3. 应用侧等到回写才显示「模块已激活」，1.5 秒内没等到就是「模块未激活」

好处是状态可证伪：模块在 LSPosed 里被关掉、或者作用域没勾选，握手就没回应；
反过来只要还能握手，就说明钩子确实在跑。页面在 `onResume` 时重测，也可以点「重新检测激活状态」手动复查。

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

- [Miuix](https://github.com/compose-miuix-ui/miuix) — 整套 UI 框架
- [KernelSU](https://github.com/tiann/KernelSU) — 白名单页骨架与气泡菜单参考（v3.3.1）
- [HyperMusicCover-Enhanced](https://github.com/Lewewe/HyperMusicCover-Enhanced) — 顶栏模糊与分页动画参考

---

## 反馈

酷安：<https://www.coolapk.com/u/35129774>
