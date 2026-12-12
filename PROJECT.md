# HyperStatus 项目文档

> 随进度实时更新。**每次改动完成后必须同步改写本文件的「当前进度」「进度记录」两节。**
> 最后更新：2026-12-12

---

## 一、这个项目在做什么

**HyperStatus** 是一个 LSPosed 模块，面向 **HyperOS 4（Android 17）**，把 HyperOS 3 上存在的
状态栏相关能力补回来，并附加一些状态栏界面美化能力。作用域：`system`（系统框架）+ `com.android.systemui`。

### 核心方向（按重要性）

1. **状态栏跟随应用动画**（主线，未完成）
   打开/关闭应用时，状态栏跟着应用窗口的卡片动画一起缩放/位移/收尾。
   - HyperOS 3.0.x 系统自带；
   - HyperOS 4 只保留了代码、没有创建第二块状态栏窗口，所以功能失效；
   - 目标：在 4.0 上**和 3.0 一模一样**地跑起来。
2. **状态栏图标隐藏**（已完成）
   电池、信号、Wi-Fi、蓝牙、静音/振动、闹钟、勿扰、定位、耳机、飞行模式、VPN、NFC，逐项开关；
   另可设为「仅在控制中心显示」。
3. **桌面隐藏小横条**（已完成）
   隐藏桌面底部手势小横条，进入应用后自动恢复；透明度渐变时长可调。

### 明确不做

- 自绘假状态栏、假动画（必须是系统真实窗口/真实 Surface）；
- 修改 SystemUI 的 APK 本体（只做运行时 hook）。

---

## 二、当前进度（实时改写）

| 功能 | 状态 | 说明 |
|---|---|---|
| 状态栏图标隐藏 | ✅ 可用 | SystemUI 侧 hook 生效，含控制中心联动 |
| 桌面隐藏小横条 | ✅ 可用 | 进入应用自动恢复，渐变时长可调 |
| 状态栏跟随应用动画 | 🚧 **不可用** | 已接 3.0 原生调用，但受限于「单状态栏」架构 |

### 状态栏跟随的阻塞点（关键结论）

- 反编译 `miui-services.jar` 得到 3.0 的实现本体：
  `BarFollowAnimationImpl` → `MiuiStatusBarController`
  - `reparentStausBarToAppTask(Task)`：把状态栏挂到 `Task.getStatusBarParent()`，由 WM 窗口动画带着走
  - `animateStatusBarTo(homeAlpha, appAlpha, …)`：在**两块**状态栏之间做 alpha/位移插值
  - `startStatusBarAnimation(info, callback)`：总入口
- 本机（MIX 2S / OS4.0.9.0）实测门控：

  ```
  BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED() = false
  disableMultiBars = true    isBeyondNormalLevel = true    computilityLevel = 6
  ```

  `animateStatusBarTo` 的第一条指令就是 `if (!MULTIS_STATUSBAR_ENABLED()) return;`，
  所以单状态栏机型上插值永远不执行。
- 4.0 的 `DisplayPolicy.mStatusBar[0..2]` 恒为 null、`WMS.mWindowMap` 扫不到 `type==2000`；
  状态栏窗口唯一可靠的获取方式是 hook `DisplayPolicy.addWindowLw` 当场抓引用。
- 结论：**要 1:1 复刻 3.0，必须把缺失的第二块状态栏窗口（`StatusBar1`，type 2041）补出来**，
  这不是服务端 hook 能单独完成的，需要 SystemUI 侧配合。

### 下一步（进行中）

- [ ] 下载并解包 `onyx`（Redmi Turbo 4 Pro）HyperOS 3.0.302.0 ROM（7.3 GB，进行中）
- [ ] 从 `SystemUI.apk` 扒出 `StatusBar1` 窗口的创建方式（LayoutParams / title / content 绑定）
- [ ] 扒出 `IBarFollowExecuteCallBack` 的注册与生命周期衔接
- [ ] 在 4.0 上补出该窗口，让原生 `startStatusBarAnimation` 走通

---

## 三、界面设计规范

统一采用 **MiuiX 风格 + HyperOS 4 原生观感**（`compose-miuix-ui`，classic Compose 自绘，无 Material 组件）。

### 视觉

| 项 | 规范 |
|---|---|
| 背景 | 浅色 `#F2F3F5` / 深色纯黑 |
| 卡片 | 浅色纯白 / 深色 `#242424`，16dp 圆角，无描边 |
| 页面标题 | 32sp |
| 行标题 | 17sp |
| 说明文字 | 13sp，次级灰 |
| 开关 | 49×28dp，圆点 20dp，主色 `#3482FF` |
| 底部导航 | 悬浮白色胶囊 + 灰色选中底 + 高光环 |
| 页面遮罩 | 上下渐进白色遮罩 |
| 二级菜单 | 宽 200~288dp、右对齐锚点、行高 44dp、弹性展开 |

### 结构

页面统一为「区块标题（`SmallTitle`）→ 卡片（`Card`）→ 更多区块 → 其他」：

```
[可选的提示卡片]     仅在异常态出现（如「模块未激活」）
区块标题
  卡片
    开关 / 滑块 / 可点行
区块标题
  卡片
其他
  卡片（恢复默认等）
[提示卡片]           仅在有错误信息时出现在页尾
```

- **卡片内边距统一**：`padding(horizontal = 12.dp).padding(bottom = 12.dp)`
- **顶部提示卡片**：`padding(horizontal = 12.dp).padding(top = 12.dp)`
- **提示卡（err）**：独立 `item`，放在页面最末
- **区块标题用功能名**（如「桌面小横条」「状态栏跟随」「状态栏图标隐藏」「其他」）

### 动画规范（硬性）

**动画一律调用 MiuiX 提供的实现，禁止手写系数/曲线。**

| 场景 | 用什么 |
|---|---|
| 分页切换（点击底部导航） | `top.yukonga.miuix.kmp.anim.folmeSpring(damping = 0.8f, response = 0.3f, visibilityThreshold = 0.5f)` |
| 需要缓动的 tween | `top.yukonga.miuix.kmp.anim.SinOutEasing` / `AccelerateEasing` / `DecelerateEasing` |
| 顶栏滚动收起 | `MiuixScrollBehavior` + `TopAppBar`（组件自带） |
| 底部导航指示器 | `NavigationBar` / `FloatingNavigationBar`（组件自带） |
| 导航栏样式 | 标准栏 `mode = NavigationBarDisplayMode.IconWithSelectedLabel`、`showDivider = false`；悬浮栏 `shadowElevation = FloatingNavigationBarDefaults.ShadowElevation`、`horizontalOutSidePadding = FloatingNavigationBarDefaults.HorizontalOutSidePadding` |
| 开关、复选框、滑块 | MiuiX 对应组件（自带 folme 动画） |
| 顶栏渐进模糊 | `BlurredBar` + `layerBackdrop`（组件自带） |

说明：`folmeSpring` 的参数取自 MiuiX 自身弹窗进入动画（`DialogMotion#enterSpec`：damping 0.8 / response 0.3），
属于库里最接近页面级转场的一组值；**不要自己再凑 stiffness / dampingRatio**。

**依赖版本**：`top.yukonga.miuix.kmp:miuix-* = 0.9.5-rc06`（2026-12-10）。

**已引入的 MiuiX 模块**：`miuix-ui`、`miuix-preference`、`miuix-blur`、`miuix-icons-symbol`、
`miuix-squircle`、**`miuix-nav`**（页面转场/手势）、**`miuix-glass`**（玻璃材质/弹窗视觉）。

对照参考包 `com.aritxonly.bdfun`（bdFun 1.1.3）的用法：它引用了
`miuix/kmp/nav/transition`(35 类) + `nav/core`(12) + `nav/gesture`(9) + `nav/runtime`(6) + `nav/state`(2)
以及 `glass`/`material.GlassStyle`/`effect.bg`。**页面转场那套（NavDisplay）我们还没接**，是下一步。

这一版带来的关键变化是 **Popup Safe-Area & Anchor Reveal**（#500）：
弹窗/Tooltip 约束在窗口安全区内、**从锚点展开**。0.9.5-rc05 及以前没有这个行为，
气泡弹出仍是旧的弹性展开方式——这就是「气泡看着像 3.0 动画」的原因。
弹窗相关组件（`OverlayDropdownPreference` → `OverlayDropdownPopup` → `OverlayListPopup` → `ListPopup`）
全部由库负责动画，升级依赖即可，**不需要也不应该自己写**。

### 已知坑：导航栏参数与命中区

- `NavigationBar(mode = IconWithSelectedLabel)` 与 `FloatingNavigationBar(shadowElevation / horizontalOutSidePadding)`
  实测会让**导航项点不动**（图标画出来了，但点击不触发）。已回退到最简调用
  `NavigationBar { }` / `FloatingNavigationBar { }`，点击恢复正常。
  想用这些参数时必须先在真机上验证每一项都能点。
- 底部导航栏放进 `NavDisplay` 的 entry 里同样点不动（滑动与页内开关正常），
  所以页面转场迁移尚未启用，见下条。

### 已移植的库控件动画

| 控件 | 用途 | 来源 |
|---|---|---|
| `PullToRefresh` | 首页下拉重新检测激活状态（指示器展开/旋转/完成回落） | MiuiX，中文文案「下拉刷新/松开刷新/正在刷新/刷新完成」 |

### 已知坑：玻璃顶栏

`GlassTopAppBar(title, backdrop, scrollBehavior, navigationIcon, actions)` 在本项目 PageScaffold 的
Scaffold 布局里**标题与背景带都不渲染**（整页顶部空白）。已回退为 `BlurredBar + TopAppBar`。
要用玻璃顶栏需要单独验证 backdrop 采样链路（列表必须 `layerBackdrop(backdrop)` 且顶栏在采样区域内）。

### 交互规范

1. **功能开关默认全部关闭**：`hidepill_pill_enabled` / `hidepill_sb_enabled` / `hidepill_follow_enabled` 缺省均为 `0`
2. **总开关与功能开关严格分离**
   - 首页「启用模块」= `hidepill_enabled`（总开关）
   - 功能页开关各自独立，**不得复用同一个键**
3. **置灰规则（所有功能页一致）**
   - 模块未激活（LSPosed 未注入）或总开关关闭 → 页内开关置灰不可点
   - 未激活 → 页面顶部显示「模块未激活」卡片
   - 总开关关闭 → 不弹额外卡片，仅靠开关置灰 + 副标题「模块总开关已关闭，设置暂不生效」
4. **子页入口始终可点**：即使总开关关闭也能进入子页，便于查看/预配置
5. **入口副标题是常驻描述**，不显示启用状态
   - 小横条功能 → `隐藏桌面底部的手势小横条`
   - 状态栏功能 → `状态栏图标隐藏、状态栏跟随应用动画`
6. **副标题文案句式统一**
   ```
   模块总开关已关闭，设置暂不生效
   模块未激活，开关不可用 / 设置不可用
   已启用，<具体效果>
   已关闭，<具体效果>
   ```

### 页面清单

```
首页   模块激活状态卡片 / 启用模块（总开关）/ 打开 LSPosed / 重新检测 / 重启系统界面
功能   小横条功能 → 桌面隐藏小横条 + 渐变时长 + 恢复默认
       状态栏功能 → 状态栏跟随应用动画 / 状态栏图标隐藏 / 仅在控制中心显示 / 恢复默认
主题   跟随系统 / 浅色 / 深色 / 悬浮导航栏 / 背景模糊
关于   版本 / 开发者 / 反馈 / 致谢
```

---

## 四、版本命名规范

测试阶段使用**语义化 rc 命名**，不随每次改动跳号。

```
对外版本号   0.1.x-rcNN
             · 当前：0.1.1-rc01
             · 同一 0.1.x 内只递增 rcNN（rc02、rc03…）
             · 某项功能真正可用后才推进 0.1.x
             · 状态栏跟随没做完之前，一直停在 0.1.1-rcNN

versionCode  纯「安装序号」，与对外版本号解耦
             · Android 要求覆盖安装时递增
             · 只在需要出包安装时 +1，改代码不必每次都动
             · 当前：145
```

对应代码位置：`app/build.gradle.kts` 的 `versionCode` / `versionName`，均已加注释说明分工。

---

## 五、配置键一览（Settings.Global）

| 键 | 含义 | 默认 |
|---|---|---|
| `hidepill_enabled` | 模块总开关 | 1 |
| `hidepill_pill_enabled` | 桌面隐藏小横条 | 0 |
| `hidepill_fade_ms` | 小横条渐变时长 | 300 |
| `hidepill_sb_enabled` | 状态栏图标隐藏 | 0 |
| `hidepill_sb_hidden` | 被隐藏的图标 slot（逗号分隔） | 空 |
| `hidepill_sb_qs_only` | 仅在控制中心显示 | 0 |
| `hidepill_sb_reset` | 恢复默认信号（时间戳） | — |
| `hidepill_follow_enabled` | 状态栏跟随应用动画 | 0 |
| `hidepill_follow_diag` | 跟随功能自检串 | — |
| `hidepill_pkgs` | 小横条目标包名 | `com.miui.home` |
| `hidepill_sb_diag` | 状态栏自检串 | — |

---

## 六、技术要点与踩坑记录

### 注入

- 模块运行在 `system_server` 与 `SystemUI` 两个进程；作用域必须包含 `system` 与 `com.android.systemui`
- **绝不能调用 `ActivityThread.systemMain()`**：会让 `startOtherServices → installSystemProviders` 失败，
  `system_server` 无限崩溃重启（已踩）
- system_server 侧的初始化必须放在 `Application.onCreate`，此时启动序列已完成、Context 可用

### 状态栏窗口获取（本机唯一可用路径）

```
hook DisplayPolicy.addWindowLw(WindowState, LayoutParams)
  → mAttrs.type == 2000 时静态保存该 WindowState
hook DisplayPolicy.removeWindowLw → 同一对象时清空
```

其它路径全部失效：`getStatusBar()` 返回 null、`mStatusBar[0..2]` 全 null、
`WMS.mWindowMap` 扫不到 `type==2000`、`BarFollowAnimationImpl.getStatusBarSurfaceControl()` 返回 null。

### 已排除的状态栏跟随方案

| 方案 | 结果 |
|---|---|
| `setMatrix` / `setPosition` 直接变换状态栏 | 被 WindowManager 每帧布局覆盖，画面无变化 |
| reparent 真状态栏到 `Task.getStatusBarParent()` | 有事务效果但不可见 |
| reparent 到 `TransitionInfo.Change.getLeash()` | 同上 |
| 把副本挂到 `WindowState` 的 animation leash（用 WM 事务） | 同上 |
| `SurfaceControl.mirrorSurface` 复制体 + show + 高层级 | 事务全部 ok（`reparent=ok show=ok setAlpha=ok setLayer=ok`），但画面无跟随 |
| 直接调 `reparentStausBarToAppTask(task)` | 调用成功（`fnStart` 递增），受 `MULTIS_STATUSBAR_ENABLED=false` 限制无动画 |

### 唯一被验证有效的原语

- `setAlpha` 对状态栏 Surface **生效**（强设 0 时画面确实消失）→ 证明 surface 句柄与事务通道正确
- 位置/矩阵/父子关系会被 WM 收回 → 决定不能靠"搬真身"，必须走原生双栏架构

### 调试手段

- 自检串写入 `Settings.Global`：`hidepill_sb_diag`、`hidepill_follow_diag`，`adb shell settings get global <key>` 直接读
- Vector 框架配置用自带 CLI：`/data/adb/lspd/cli modules ls|enable|disable`、`cli scope add <pkg> system/0`
- **不要手改 `/data/adb/lspd/config/modules_config.db`**：会被框架缓存覆盖；用 CLI
- 转场帧抓不到（`screencap` 单帧约 40ms），视觉验证只能靠人工或录屏抽帧

---

## 七、进度记录

| 日期 | 版本 | 变更 |
|---|---|---|
| 2026-12-12 | 0.1.1-rc01 | 删除全部旧跟随实现（`HbfFollow`/`BarFollow`/`AnimFollowActivity`）；页面改名「状态栏功能」并新增唯一跟随开关；新增 `FollowNative` 接入 3.0 原生调用；修复三个开关联动 bug；两功能页结构统一；版本号改为 rc 规则 |
| 2026-12-13 | 0.1.1-rc01 | 移植 `PullToRefresh`（首页下拉重新检测激活状态）；试过 `GlassTopAppBar` 但标题不渲染，已回退并记录 |
| 2026-12-12 | 0.1.1-rc01 | 尝试把两个子页迁到 `NavDisplay`（新增 `ui/nav/{NavKeys,SettingsIO,PillFeaturePage,StatusBarPage}`，加 kotlinx-serialization 插件，JVM target 17→21）：编译通过，但**导航栏点击失效**，已回退 MainActivity/两个 Activity，保留新增文件作为后续基础 |
| 2026-12-12 | 0.1.1-rc01 | 导航栏参数化（IconWithSelectedLabel / 悬浮栏阴影与外侧留白）**导致导航项点不动**，已回退为最简调用；坑已记入「已知坑」 |
| 2026-12-12 | 0.1.1-rc01 | 引入 `miuix-nav` + `miuix-glass`；导航栏按参考包 bdFun 的样式改：标准栏 `IconWithSelectedLabel` + 无分隔线，悬浮栏显式使用 `ShadowElevation` / `HorizontalOutSidePadding` |
| 2026-12-12 | 0.1.1-rc01 | 依赖 MiuiX 0.9.5-rc05 → **0.9.5-rc06**：拿到 Popup Safe-Area & Anchor Reveal（#500），气泡从锚点展开，替换旧的弹性展开 |
| 2026-12-12 | 0.1.1-rc01 | 界面动画升级：分页弹簧从手写 `spring(322.2f, …)` 改为调用 MiuiX `folmeSpring(damping 0.8 / response 0.3)`；确认其余动画均来自 MiuiX 组件本身 |
| 2026-12-12 | （未发版） | 定位跟随阻塞点：`MULTIS_STATUSBAR_ENABLED=false`，确认需补第二块状态栏窗口；开始下载 onyx 3.0.302.0 ROM 用于对照 |

---

## 八、构建

```powershell
$env:JAVA_HOME = "D:\Java\Java21"
cd D:\Turbo4Pro\hidepill-v2
.\gradlew.bat assembleRelease
# 产物：app\build\outputs\apk\release\app-release.apk
```

签名固定用 `keystore/debug.keystore`（alias `androiddebugkey`，口令 `android`）。

安装到设备后，若模块在 Vector/LSPosed 里被禁用过，需要重新启用并重启；改的是 system_server 侧代码时**必须重启**才生效。
