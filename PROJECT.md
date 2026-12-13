# HyperStatus 项目文档

> 随进度实时更新。**每次改动完成后必须同步改写本文件的「当前进度」「进度记录」两节。**
> 最后更新：2026-12-13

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
| 状态栏跟随应用动画（实验） | ✅ 可用（实验） | 已用「第二块状态栏窗口 + 原生双栏」实现，开合两个方向都跟手 |
| 小横条跟随 | ✅ 可用 | 照 3.0 自建「每任务导航栏容器」，镜像跟着卡片走 |

> **2026-12-13 晚回退说明**：应用户要求，`main` 已回退到 `95873bc`
> （即用户手上的 `E:\下载\base(1).apk` 对应版本）。之后做的「把隐藏小横条挪进跟随子开关、
> 应用内小横条常驻、拖拽门、配色反相、删除旧 PillController」等改动**全部撤销**，
> 代码库当前 = 该提交，工作区干净。

### 状态栏跟随：最终方案（第二块状态栏窗口 + 原生双栏）

**结论已落地**：绕过「镜像复制条」的过渡方案，直接在 SystemUI 里重造 3.0 的第二块状态栏窗口：

1. `FollowAppBar` 从 `StatusBarWindowControllerImpl.getBarLayoutParamsForRotation()` 取成品 LP，
   改 `type=2041`、`title="StatusBar1"`，四个旋转各一份独立拷贝（避开 `paramsForRotation` 自引用），
   用 2041 的 WindowContext `addView`；先 `alpha=0` 上线，2s 后 promote 到 1。
2. `FollowNative#hookNativeFollow` 把 `BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED()` 放开为 true。
3. `WM DisplayPolicy.addWindowLw` 抓到 type=2041 后做「可见性三连」：
   `MiuiStatusBarController.updateStatusBar()` → `enableStatusBarVisibility(1)` →
   `WindowState.show(false,true)` → `DisplayPolicy.updateSystemBarAttributes()`。
4. 第二块栏的像素由 Home 栏「窗口表面」镜像提供（`mirrorSurface` 挂进 2041 窗口表面）。

实测：`fnAB=1`、`isAppTaskBarReady` / `appBarParentIsValid` 全部通过、`animateStatusBarTo` 每帧驱动
`updateHomeBarAlpha`，开合应用状态栏跟随卡片。

**历史背景（曾经的错误路线，留作记录）**：

- 3.0 依赖**两块**状态栏窗口（`mStatusBar[0]` 桌面 / `mStatusBar[1]` 应用任务）。
  本机 `BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED() = false`
  （`disableMultiBars=true`、`isBeyondNormalLevel=true`、`computilityLevel=6`），
  且 OS4 的 SystemUI 只创建一块状态栏窗口 → `mStatusBar[1]` 永远 null，
  `startStatusBarAnimation` 的 `isTaskBarReady()` 与 `animateStatusBarTo` 的门控直接 return。
  **要 1:1 复刻必须补出 SystemUI 侧第二块栏窗口**（工作量大，暂缓）。
- 反编译 onyx 3.0 SystemUI 的路子也确认过：ROM 里 `system.img` / `system_ext.img` 是 **EROFS**，
  Windows 下 7-Zip 25.01 不支持（`-text4` 也不认），要读得自带 EROFS 解析器；已写出
  `work/ext4tool.py`（ext4）但 EROFS 解析未写。结论不影响主线：HBF 的调研文档已给出同一结论。

所以采用 **SurfaceControl 镜像跟随**（HBF 4.x 验证过的方案，本机已实测可用）：

```
mirror = SurfaceControl.mirrorSurface(状态栏表面)   // 复制一份状态栏内容
tx.reparent(mirror, 应用窗口的 SurfaceControl)       // 成为应用窗口的子层
tx.show / setAlpha(1) / setLayer(0x7fffffff) / setPosition(...)
tx.setPosition(状态栏表面, -10000, -10000)           // 真栏同帧移出屏幕
```

要点（都是踩出来的）：

- **真栏只挪位置、绝不改 alpha**：真栏 alpha 由 WM/SystemUI 每帧写，我们去写必然打架 → 顶部闪。
- 真栏移出屏幕后 WM 每帧还会写回位置，所以隐藏期间要**每 16ms 用自建事务重写一遍**。
- 复制体是应用窗口的子表面，WM 每帧写动画矩阵时它自然跟着走，不用自己算插值。
- 收尾：`SurfaceAnimator` 动画结束回调（`onAnimationFinished` / `cancel` / `cancelAnimation`）、
  `Transition.finishTransition`、`legacyRestoreNavigationBarFromApp`，再加 600ms 定时器与
  2.5s 看门狗兜底，保证真栏绝不会留在屏幕外。

### 本机过渡入口实测（关键，别再踩）

| 入口 | 本机实况 |
|---|---|
| `Transition#handleLegacyRecentsStartBehavior` | 只在开机调 1 次，应用开合**不走这条** |
| `Transition#play` / `TransitionController#startTransition` | **从不调用** |
| `Transition#onTransactionReady(int, Transaction)` | ✅ 每次都调，但**不传 TransitionInfo** |

`Transition` 自己的字段才是数据源（已 dump 确认，见 `work/follow_dump.txt`）：

- `mChanges` → `android.util.ArrayMap`，值是 `com.android.server.wm.Transition$ChangeInfo`
  - `mReadyMode` = 过渡模式（1/3 打开方向，2/4 关闭方向，实测常出现 0）
  - `mContainer` = 变化的窗口容器（Task / DisplayArea）
  - `mWindowingMode` = 1 全屏 / 2 PINNED / 3 分屏 / 4 FREEFORM
  - 另有 `mFlags`、`mMiuiFlags`、`mAbsoluteBounds`、`mDisplayId`
- `mOnTopDisplayAtReady` / `mOnTopDisplayStart` → `DisplayContent`
- `mRecentsDisplayId` → `int`（>=0 表示最近任务）
- `mController.mNavigationBarAttachedToApp` → 方向判定（和 3.0/HBF 一致：true = 关闭方向）

兜底入口：`SurfaceAnimator#startAnimation`，`mAnimatable` 在本机是 **WindowState**（窗口级动画，
不是 Task 级）。只认 `mAttrs.type == 1`（应用主窗口），状态栏 2000 / 输入法 2011 / 导航栏 2019
一律跳过。

### 小横条（手势 pill）跟随：3.0 真机实现（已从 3.0 镜像扒出）

3.0 的 `miui-services.jar` 里有 `com.android.server.wm.MiuiNavigationBarController`
（smali 208KB，方法：`init` / `initNavigationBarState` / `calculateAppSurface` /
`animateNavBarTo` / `animateNavBarSetTo` / `updateNavBarAlpha` / `hideCurNavBar` /
`showAllNavBar` / `resetNavBarState` / `getRealBar` / `getFakeBar` / `getAppTaskId`）。

核心（`calculateAppSurface`）：

```java
Task t = (focusWindow != null && focusWindow.getWindowingMode() == FULLSCREEN)
        ? focusWindow.getActivityRecord().getTask()
        : BarFollowAnimationUtils.getTopFullScreenTask(mDisplayContent);
SurfaceControl appSurface = t.mNavBarParent;   // ← 每任务的导航栏容器
```

然后：
- `mHomeSurface`（真实导航栏表面）与 `mAppSurface`（上面那个任务容器）两块表面，
- 用 `mNavBarT`（SurfaceControl.Transaction）+ `animateNavBarTo(homeAlpha, appAlpha, …)`
  / `updateNavBarAlpha()` 做 **alpha 交叉淡入淡出**（folme EaseStyle），
- 也就是说：**小横条和状态栏是同一套设计——两块栏 + alpha 交叉**，不是"把真栏搬过去"。
- 全文没有 `reparent` / `setRelativeLayer` 调用，搬运完全靠 WM 自己动画任务容器。

本机（OS4）对比（`work/svc_dev.jar` vs `work/ref3/miui-services.jar`）：

| 符号 | 3.0 | OS4 |
|---|---|---|
| `MiuiNavigationBarController` | 16 处 | **不存在** |
| `Task.mNavBarParent` / `getNavBarParent` | 有 | **还在**（说明任务级导航栏容器没被删） |
| `NavBarFadeAnimationController` | — | 有 |

结论：OS4 只是把控制器删了，容器还在。要 1:1 复刻小横条跟随，需要在模块里重建这条链路：
给应用任务造一块导航栏窗口（和 `StatusBar1` 同思路）→ 放进 `Task.mNavBarParent` →
home/app 两块 bar 表面做 alpha 交叉。这与状态栏已经跑通的那条路径完全对称。

EROFS 提取方法（关键经验）：Windows 上不用自己写解压器，
把 `system_ext.img` push 到手机 `/data/local/tmp`，`mount -t erofs -o loop,ro` 后直接 `adb pull`。
3.0 产物已拉到 `work/ref3/`（`miui-services.jar` / `MiuiSystemUI.apk`），
jar 已用 apktool 反编译到 `work/ref3/svc3/`。

### 已验证 / 未验证

已验证（真机）：

- ✅ 状态栏窗口捕获：`DisplayPolicy.addWindowLw` 抓 `type==2000`，`getStatusBar()`/`mStatusBar[]` 全 null
- ✅ `mirrorSurface` 能复制并渲染（探针：挂到状态栏父层、下移 400px，截图里能看到第二块状态栏）
- ✅ 复制体挂到**应用主窗口表面**能正常显示
- ✅ 真栏移出屏幕后顶部干净、收尾后真栏回到原位（`fnBr=restore(animEnd) pos=0,0`）
- ✅ 打开应用：`fnEv=A:open|R:animEnd`（挂上 → 动画结束还原）

未解决：

- 🚧 **关闭方向（回桌面）**：本机 HOME 那次过渡里没有 mode=2/4 且带表面的 change，
  `mNavigationBarAttachedToApp` 也是 false，于是回落到「前台那个全屏 change」＝桌面，
  状态栏跟的是桌面而不是正在缩小的应用卡片。需要真机看一次实际观感再定判据
  （可能要用 `mAbsoluteBounds` 几何判据，像 HBF 4.6.x 那样）。

### 调试手段（本机专用）

- `settings get global hidepill_follow_diag` 一行看完：挂钩/开关/抓栏/挂载次数/还原次数/失败/事件环
- 事件环字段：`A:tag` 挂上、`R:why` 还原、`S:方向 open/close n/m nav0|1`、`C:change 类型 mode 容器 表面`
- `BLAST` 级 dump：`/data/system/follow_dump.txt`（Transition 字段）、
  `/data/system/follow_change.txt`（ChangeInfo 字段）
- 慢放动画：`settings put global {window,transition,animator_duration}_scale 10`，验完记得改回 1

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
| 2026-12-13 | 0.1.1-rc01 | **第二块状态栏窗口落地**：`FollowAppBar` 造 `StatusBar1`(type 2041) + 放开 `MULTIS_STATUSBAR_ENABLED` + 可见性三连；实测原生双栏跑通（`animateStatusBarTo` 逐帧生效）|
| 2026-12-13 | 0.1.1-rc01 | **小横条跟随落地**：照 3.0 `CreateBarRunnable` 自建 `NavigationBar Container of Task`（layer `0x7ffffff5`），导航栏镜像挂进去跟卡片走；SF 层树已验证 `NavigationBar0(MirrorRoot) → NavBar Container of Task → Task` |
| 2026-12-13 | 0.1.1-rc01 | 3.0 逆向资料归档：把 `system_ext.img` push 到手机 `mount -t erofs -o loop,ro` 后 `adb pull`，拿到 3.0 的 `miui-services.jar` / `MiuiSystemUI.apk`，定位到 `MiuiNavigationBarController` 全貌（详见 `work/ref3/`）|
| 2026-12-13 | 0.1.1-rc01 | 多次实验后**全部回退**：小横条常驻/拖拽门/配色反相/删除旧 PillController/隐藏开关挪进跟随子页 —— 应用户要求 `main` 回到 `95873bc`（= 用户的 `base(1).apk`）|
| 2026-12-13 | 0.1.1-rc01 | 发布准备：`CHANGELOG.md` 撰写更新说明；跟随开关标题标注「（实验）」；推送 `main`（47 提交）并创建 **预发布** `v0.1.1-rc01` + 上传 APK |
| 2026-12-13 | 0.1.1-rc01 | 仓库门面更新：`README.md` 重写（功能表加入状态栏跟随/小横条跟随、原理简版、双作用域安装、diag 调试、JDK 21 + SDK 37 构建、已知限制）；GitHub description 换成带三项能力的版本，homepage 指向酷安，topics 补 `lsposed/xposed/hyperos/miui/statusbar/systemui/android/module` |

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
