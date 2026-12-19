# HyperStatus 项目文档

> 随进度实时更新。**每次改动完成后必须同步改写本文件的「当前进度」「进度记录」两节。**
> 最后更新：2026-12-19

---

## 一、这个项目在做什么

**HyperStatus** 是一个 LSPosed 模块，面向 **HyperOS 4（Android 17）**，把 HyperOS 3 上存在的
状态栏相关能力补回来，并附加一些状态栏界面美化能力。作用域：`system`（系统框架）+ `com.android.systemui`。

### 核心方向（按重要性）

1. **状态栏跟随应用动画**（主线，实验可用）
   打开/关闭应用时，状态栏跟着应用窗口的卡片动画一起缩放/位移/收尾。
   - HyperOS 3.0.x 系统自带；
   - HyperOS 4 只保留了代码、没有创建第二块状态栏窗口，所以功能失效；
   - 目标：在 4.0 上**和 3.0 一模一样**地跑起来。
2. **状态栏图标隐藏**（已完成）
   电池、信号、Wi-Fi、蓝牙、静音/振动、闹钟、勿扰、定位、耳机、飞行模式、VPN、NFC，逐项开关；
   另可设为「仅在控制中心显示」。
3. **桌面隐藏小横条**（已完成）
   隐藏桌面底部手势小横条，进入应用后自动恢复；透明度渐变时长可调。
4. **小横条跟随应用动画**（已完成，独立开关）
   小横条跟随应用卡片移动，收尾还原。

### 明确不做

- 自绘假状态栏、假动画（必须是系统真实窗口/真实 Surface）；
- 修改 SystemUI 的 APK 本体（只做运行时 hook）。

---

## 二、当前进度（实时改写）

| 功能 | 状态 | 说明 |
|---|---|---|
| 状态栏图标隐藏 | ✅ 可用 | SystemUI 侧 hook 生效，含控制中心联动 |
| 桌面隐藏小横条 | ✅ 可用 | 进入应用自动恢复，渐变时长可调 |
| 状态栏跟随应用动画（实验） | 🧪 可用（实验） | 真实第二块 `StatusBarWindowControllerImpl` + `StatusBarInitializerImpl` 内容栈；原生双栏跟随；已知极快速连续打断仍可能偶发失效 |
| 小横条跟随 | ✅ 可用 | 照 3.0 自建「每任务导航栏容器」，镜像跟着卡片走；开关独立于状态栏跟随（`hidepill_nav_follow_enabled`） |
| 状态栏跟随·图标明暗 | ✅ 已修 | 应用 appearance 被 3.0 区域守卫拦掉；已放行守卫并去掉镜像层手工染色，由 SystemUI LightBarController 决定真栏图标明暗 |
| 状态栏跟随状态机还原 | 🧪 实验 | 按 3.0.4.0 还原 `resetBarState` / `shouldHandleStatusBarAnimation` / `shouldNeedReparentToTopAppTask` / `onTaskAppearedForCaptionBar`，保留 Android 17 的 `homeTaskonTop` 修正；最近任务状态 13/14/15 → 7/3/0 |
| 页面系统栏外观（App 内） | ✅ 可用 | 状态栏/导航栏统一透明、edge-to-edge；图标明暗跟随 App 主题 |
| Root 权限入口 | ✅ 已改 | 首页「获取 Root 权限」，明确请求 Root 授权及用途 |
| 关于页赞助 | ✅ 已加 | 赞助页展示微信赞赏码和支付宝收款码 |
| 诊断入口/功能 | ✅ 已移除 | 关于页导出入口、App 自动导出、SystemUI/WM 的 Settings.Global 诊断写入与诊断轮询全部删掉 |
| 调试遗留清理 | ✅ 已清理 | 删掉 `hidepill_appbar_probe`、`hidepill_follow_hold`、`hidepill_route_fix` 等旧调试键读取 |

> **当前发布基线**：经过 rc01 后的多轮验证，0.1.1-rc02 采用 vc170 逻辑作为稳定基线
> （真实第二栏内容栈 / 窗口状态同步 / 最近任务 13/14/15 映射 / `homeTaskonTop` 修正）；
> vc171/vc172 的 3.0 全量替换与补发 state7 已回退。

### 状态栏跟随：最终方案（第二块状态栏窗口 + 原生双栏）

**结论已落地**：在 SystemUI 里重建 3.0 的第二块状态栏窗口和内容栈，不再只靠静态镜像：

1. `FollowAppBar` 通过 Dagger 组件 / `StatusBarWindowControllerStore` 取得控制器工厂，
   用 2041 WindowContext 创建第二块真实 `StatusBarWindowControllerImpl` 与 `StatusBarWindowView`；
   通过 `StatusBarInitializerStore` 创建第二个 `StatusBarInitializerImpl`，启动系统 Compose
   状态栏内容后挂入窗口。
2. 第二块控制器与 Home 控制器同步 `apply`、旋转/高度计算和 `mCurrentState`；
   真实内容创建失败时才回退旧的 raw View + 镜像方案。
3. `FollowNative#hookNativeFollow` 放开 `BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED()`，
   负责 type=2041 的可见性、system bar attributes 与内容挂载。
4. 动画由原生 `MiuiStatusBarController` / `BarFollowAnimationImpl` 双栏通路驱动。

实测状态栏跟随由第二块状态栏窗口和原生 `animateStatusBarTo` 驱动；状态机与最近任务状态映射见上表。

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

**早期 SurfaceControl 镜像跟随方案（现保留为真实内容创建失败时的回退）**：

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

1. **功能开关默认全部关闭**：`hidepill_pill_enabled` / `hidepill_sb_enabled` / `hidepill_follow_enabled` / `hidepill_nav_follow_enabled` 缺省均为 `0`
2. **总开关与功能开关严格分离**
   - 首页「启用模块」= `hidepill_enabled`（总开关）
   - 功能页开关各自独立，**不得复用同一个键**
3. **置灰规则（所有功能页一致）**
   - 模块未激活（LSPosed 未注入）或总开关关闭 → 页内开关置灰不可点
   - 未激活 → 页面顶部显示「模块未激活」卡片
   - 总开关关闭 → 不弹额外卡片，仅靠开关置灰 + 副标题「模块总开关已关闭，设置暂不生效」
4. **子页入口始终可点**：即使总开关关闭也能进入子页，便于查看/预配置
5. **入口副标题是常驻描述**，不显示启用状态
   - 小横条功能 → `隐藏桌面底部的手势小横条、小横条跟随应用动画`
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
功能   小横条功能 → 桌面隐藏小横条 + 渐变时长 + 小横条跟随应用动画 / 恢复默认
       状态栏功能 → 状态栏跟随应用动画 / 状态栏图标隐藏 / 仅在控制中心显示 / 恢复默认
主题   跟随系统 / 浅色 / 深色 / 悬浮导航栏 / 背景模糊
关于   版本 / 开发者 / 反馈 / 致谢
```

---

## 四、版本命名规范

预发布用**语义化 rc 命名**，正式版就是纯 `0.x.x`；开发期间**只动 versionCode，不动 versionName**，**要发布时才把 versionName +1**。

```
对外版本号   预发布  0.x.x-rcxx    例：0.1.1-rc01、0.1.1-rc02 … 0.1.1-rc10
             正式版  0.x.x        例：0.1.1、0.1.2、0.2.0
             · x 是数字占位，写小写 x，不写成 X / NN / *
             · 当前：0.1.1-rc01（预发布）—— 开发期间保持不变
             · **只在正式发布时 +1**（对外发版、出正式版前），只递增最后一位，不回退、不跳号：
               预发布进 rcxx（rc01→rc02…rc10），正式版进第三位（0.1.1→0.1.2）
             · rc 系列测稳、某项功能真正可用 → 摘掉 rc 出正式版，并照常 +1（如 rc02 → 0.1.2）
             · 下一个功能块开始 → 从 0.x.x-rc01 起步
             · 状态栏跟随没做完之前，一直停在 0.1.1-rcxx，不出 0.1.1 正式版

versionCode  纯「安装序号」，与对外版本号解耦
             · Android 要求覆盖安装时递增
             · **每一次出包都 +1**（147 → 148 → …），不管 versionName 有没有变、发不发布
             · 当前：147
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
| `hidepill_nav_follow_enabled` | 小横条跟随应用动画（独立开关） | 0 |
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

### 状态栏图标明暗：3.0 的做法与本模块对应（2026-12-19 修正）

- **3.0**：图标深浅由 `WindowState.mAttrs.insetsFlags.appearance` 的
  `APPEARANCE_LIGHT_STATUS_BARS (0x8)` 位决定（浅色背景要深色图标）；WM 通过
  `getDisplayIdWithStatusIdBit` 把外观按 statusId 0/1 路由给对应的状态栏，
  SystemUI 的 AOSP `LightBarController` 按 appearance 去改图标，**WM 层没有手工改颜色**。
  DisplayPolicy 里还有一道 3.0 的「区域归属守卫」
  `checkTaskBarAppearanceChangedByStatusId(statusId, regions)`：保存的区域 map
  把应用任务标成 key=1、桌面/最近任务标成 key=0，key 与 statusId 不一致就直接 return，
  防止一块栏的外观去刷另一块栏。
- **本模块（OS4）真正的问题**：OS4 的 SystemUI 只有一块真正的状态栏视图，
  `StatusBarModePerDisplayRepository` 只接受 `displayId == 0` 的 appearance。
  我们为了让应用外观落到这块真栏上，把 `getDisplayIdWithStatusIdBit` 强制成 0；
  但区域 map 里应用任务仍标记为 key=1，于是守卫按 `key=1 != 0` 把每次应用内
  appearance 更新都拦掉了（`mLastAppearance` 不更新、SystemUI 也收不到新 appearance）。
  这就是「进二级页面再返回后状态栏图标还是和背景同色」的根因，和配色矩阵无关。
  - 修复：同时 hook `BarFollowAnimationImpl.checkTaskBarAppearanceChangedByStatusId`
    让它返回 false（相当于把应用区域的归属改判给 display 0），应用 appearance 才能真正
    更新 `DisplayPolicy.mLastAppearance` 并下发到 SystemUI 的 LightBarController。
  - 删掉镜像层手工 `setColor(INVERT/IDENTITY)`：图标颜色完全交给 SystemUI 的
    LightBarController 按 appearance 画在真栏上，第二块栏只是实时镜像（对齐 3.0 的
    「外观由 LightBarController 处理」）。诊断字段 `fnRt=` 后新增 `/g` 表示守卫放行次数，
    `fnAp=` 显示最后收到的 appearance 值。
- **App 内页面**：三个 Activity 统一走 `ApplySystemBars`，状态栏/导航栏透明、edge-to-edge，
  图标明暗只看 Miuix 主题亮度（深色主题用浅色图标），不再依赖 style 里写死的
  `windowLightStatusBar=true` 或 `enableEdgeToEdge` 的“跟随系统”判断；
  从二级页面返回主页面时外观保持一致。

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
| 2026-12-14 | 0.1.1-rc01 | **版本命名规范改为：预发布 `0.x.x-rcxx`、正式版纯 `0.x.x`**（小写 x 占位），versionName 不动（仍 `0.1.1-rc01`），只按版递增 versionCode（145 → 147），正式发布前再让 name +1；本机已用 vc147 编出 release 验证通过；同步了 `app/build.gradle.kts` 注释、`README.md`、`CHANGELOG.md` 的写法；项目落到本机 `/sdcard/HyperStatus`（仓库 `e987de8`），本机 JDK 21 + Gradle 9.6.0 + SDK 37.2 已能编出 debug/release APK |
| 2026-12-19 | 0.1.1-rc01 | **删除诊断入口与诊断功能**：关于页移除「导出诊断」；MainActivity 移除自动导出与 exportDiagnostics；FollowNative 移除诊断写入/快照历史/summary 与启动诊断轮询（维护轮询保留 attachBarContent/forceNavVisible），移除 appearance 诊断 hook 与探针计数；StatusBarController 移除 sb_diag 写入/apiDump；FollowAppBar 移除 appbar_diag 发布和 appearance receiver 诊断；Config 删除 KEY_SB_DIAG/KEY_FOLLOW_DIAG/KEY_FOLLOW_HIST；保留 HookStatus 激活检测与 hidepill_appbar_real 功能标记；versionCode 175 → 176 |
| 2026-12-19 | 0.1.1-rc01 | **关于页新增赞助入口**：关于页「反馈与建议」后增加「赞助」；新增 SponsorActivity（PageScaffold，标题「赞助」），页内展示用户提供的微信赞赏码与支付宝收款码（drawable-nodpi/sponsor_wechat.webp、sponsor_alipay.jpg），顶部感谢说明；逻辑仍基于 vc170；versionCode 174 → 175 |
| 2026-12-19 | 0.1.1-rc01 | **基于 vc170 逻辑改首页权限文案**：首页未授权项标题改为「获取 Root 权限」，说明明确写出需要 Root 授权、否则无法写入系统设置/保存开关/检测模块状态；未授权激活提示也改为「尚未获取 Root 权限…」；授权成功提示改为「已获取 Root 权限」。代码其余逻辑保持 vc170 回退状态，versionCode 173 → 174 |
| 2026-12-19 | **0.1.1-rc02** | **整理并发布 0.1.1-rc02 预发布**：versionName 0.1.1-rc01 → 0.1.1-rc02，versionCode 176 → 177；移除诊断入口/自动导出/Settings.Global 诊断写入并清理相关代码；README、CHANGELOG、PROJECT 整理为发布状态；基于 vc170 状态栏逻辑，保留 Root 权限文案与关于页赞助入口 |
| 2026-12-19 | 0.1.1-rc01 | **回退到 vc170 功能（用户要求）**：撤销 vc171 的 3.0 updateBarState/checkBarAlpha/mCurrentTaskIsTop 覆盖（恢复 4.0 homeTaskonTop 门控与 FollowState 的 isVisible&&isOnTop 收紧），撤销 vc172 的补发 state7；源码行为回到 vc170（含 13/14/15→7/3/0 映射、second StatusBarWindowController/Initializer 真实栈、per-token 窗口状态转发、四个 3.0 WM 方法）。为满足版本号只增不减并允许直接覆盖 vc172，重新出包为 vc173，功能等同 vc170；原版 vc170 APK 仍在；versionCode 172 → 173 |
| 2026-12-19 | 0.1.1-rc01 | **补发 3.0 桌面缺失的 noStartActivityAppOpen(7) 状态**：vc171 日志失败现场是 `fta1`（应用焦点）、current/assoc task 111、home task 000、`st-1`、`la0,lh1`——应用已聚焦且 home 不可见，栏却停在家；说明 4.0 Flutter 最近任务/桌面在「home/recents 图标打开应用」时不再发 3.0 的状态 7（3.0 StateManager.onIconClick→animToFullScreen 会发），状态机停在旧 home 帧。现 FollowNative.onReady 识别 home/recents→app 的打开过渡（changes 含 activityType 2/3 + app open），补调用 native `BarFollowAnimationImpl.updateBarState(info,7)`，即 3.0 桌面原本会发的状态；诊断加 `fnS7`；versionCode 171 → 172 |
| 2026-12-19 | 0.1.1-rc01 | **继续彻底还原 3.0 WM 逻辑**：恢复 Follow3 的 updateBarState 3.0 行为（4.0 用 homeTaskonTop 跳过 0/1 时按 3.0 补发 home/recents）；新增 hookCheckBarAlpha 直接用 3.0 checkBarAlpha 替换 4.0（含 homeBarParent/appBarParent/特殊状态/stopFolme/alpha 全部）；hook updateTopTaskVisible 把 4.0 新增 mCurrentTaskIsTop 清回 false，使 4.0 startStatusBarAnimation 结尾逻辑与 3.0 等价。去掉 FollowState 对 homeTaskonTop 的收紧，回到 3.0 的 isVisible 语义（依赖已还原的 13/14/15→7/3/0 状态映射）；versionCode 170 → 171 |
| 2026-12-19 | 0.1.1-rc01 | **补全最近任务-状态栏跟随的状态映射**：3.0 最近任务手势状态由 MiuiHome 的 BarFollowAnimationRunnerImpl → IBarFollowAnimationRunner → Transitions → WM updateBarState 驱动：taskSnapshot(6) 手势开始、crossSafeArea(3) 越过安全区、toRecents(0) 进入最近任务、noStartActivityAppOpen(7) 点卡片回应用。4.0 Flutter 桌面新增 13/14/15 并都出现在日志；vc169 映射 13→7、15→0，vc170 再把 14(WALLPAPER_BLUR_READY) 映射回 3(crossSafeArea)，至此 4.0 新增的 13/14/15 全部有 3.0 对应；versionCode 169 → 170 |
| 2026-12-19 | 0.1.1-rc01 | **还原最近任务页的 3.0 状态契约**：检查 3.0 MiuiHome（Java）StateManager/NavStubView：点击最近任务卡片 animToFullScreen 发 noStartActivityAppOpen(7)，进入最近任务发 toRecents(0)；4.0 BarFollowAnimationImpl 新增 STATE_RECENTS_CARD_TO_APP=13、WALLPAPER_BLUR_READY=14、TO_RECENTS_STACKED=15。现把 13 映射回 7、15 映射回 0，14 保持丢弃；4.0 Shell 的 MultipleSplit UI 逻辑不动。最近任务页面本体在 4.0 是 Flutter MiuiHome，不在 com.android.systemui 作用域；可还原的是手势状态契约和已还原的 per-token 窗口控制器；versionCode 168 → 169 |
| 2026-12-19 | 0.1.1-rc01 | **继续还原 per-token 窗口状态**：3.0 每块状态栏有自己的 StatusBarWindowController，Home 控制器的 force/visibility、旋转/高度计算、旋转回调会作用到它自己；4.0 只剩 Home 控制器。现 hook `StatusBarWindowControllerImpl` 的 apply/calculateStatusBarLocationsForAllRotations/refreshStatusBarHeight，Home 调用后同步转发给真正的第二块控制器，并共享 mCurrentState；真实创建完成后补算第二块位置；versionCode 167 → 168 |
| 2026-12-19 | 0.1.1-rc01 | **开始还原 3.0 被 4.0 删除的第二块状态栏窗口/内容栈**：FollowAppBar 不再只加空 View：从 4.0 的 `StatusBarWindowControllerStore.controllerFactory`（SwitchingProvider$29）用 2041 WindowContext 造第二块真正的 `StatusBarWindowControllerImpl` + `StatusBarWindowView`；从 Dagger 组件的 `multiDisplayStatusBarInitializerStoreProvider`/`factory`（$233）建第二个 `StatusBarInitializerImpl`（共享 home 的 repo/rootFactory/componentFactory），启动系统 Compose 状态栏内容后 addView；失败则回退旧的 raw View+镜像。成功时 Settings `hidepill_appbar_real=1`，FollowNative 不再挂镜像；诊断 appbar 增 real= 状态；versionCode 166 → 167 |
| 2026-12-19 | 0.1.1-rc01 | **继续还原 3.0 的 WM 方法**：保留 FollowState 的 13/14/15 过滤与 homeTaskonTop 收紧；重新引入精简 Follow3（只还原 resetBarState、shouldHandleStatusBarAnimation、shouldNeedReparentToTopAppTask、onTaskAppearedForCaptionBar 四个 3.0 实现），刻意不恢复 3.0 updateBarState 的无条件 home 更新（Android17 上 home task 会 visible-but-not-top，4.0 的 homeTaskonTop 门控必须保留）；versionCode 165 → 166 |
| 2026-12-19 | 0.1.1-rc01 | **修正 4.0 added homeTaskonTop 的 Android17 语义**：vc164 仅过滤 13/14/15 仍失效，说明状态集合不是主因。历史病态现场里 `mHomeTask` 的 isVisible=1 但 isOnTop=0（home task 仍可见但已不在顶层），而 4.0 在 updateBarState/checkBarAlpha 新增的 homeTaskonTop 门控使用 `isVisible()`，导致 app 焦点下仍把栏切回 home；3.0 的 updateBarState 并没有这个门控。现 hook `MiuiStatusBarController.homeTaskonTop()`，改为 `isVisible && isOnTop`，恢复“home 在顶层”的语义；其余保持 4.0 原生 + 过滤 new states；诊断加 `fzT`（命中次数）；versionCode 164 → 165 |
| 2026-12-19 | 0.1.1-rc01 | **继续按 3.0 对照：3.0 桌面也没有 13/14/15 状态；移除 Follow3 旧覆盖，只保留状态过滤**：从 3.0.4.0 的 MiuiHome（Java 版，`StateNotifyUtils.sendStateToShell`）确认 3.0 状态字符串→数字只有 toRecents=0、toHome=1、toAnotherApp=2、crossSafeArea=3、quickSwitchAnimEnd=4、closeWindow=5、taskSnapshot=6、noStartActivityAppOpen=7、toCurrentApp=9、finishRecentDirectly=10、toStatusBar=11、startControlAppWindow=12，根本没有 13/14/15；4.0 桌面是 Flutter 版且 Shell 新增处理 13/14/15。vc163 把 Follow3 的 3.0 旧覆盖重新打开后又回到失效；vc164 只保留 FollowState 丢弃 13/14/15，其余全用 4.0 原生逻辑（不再安装 Follow3，删除 Follow3.java）；versionCode 163 → 164 |
| 2026-12-19 | 0.1.1-rc01 | **按 3.0 的状态集合过滤 4.0 新增手势状态，移除自己写的 FollowSync**：对照确认 3.0 SystemUI 内含 WS Shell（3418 个 com.android.wm.shell 类），`RecentsTransitionHandler` 没有 gesture wrapper；4.0 把 Shell 拆成 `Miui-WindowManager-Shell.jar` 并新增 MultipleSplit（262 类、3.0 无），其 `RecentsTransitionHandler$1.onGestureStateUpdated` 会处理并转发新状态 13/14/15；而 3.0/4.0 的 `BarFollowAnimationImpl$8` switch 都只定义 0..12，4.0 `shouldHandleStatusBarAnimation` 却把 13/14/15 当成正常状态。日志里失败正是从 st13/14/15 开始。故新增 FollowState：在 WM bar follow 入口吞掉 state>12（不写 mStatusState，不改 fg/last）；删除 FollowSync 及其 home 压制/状态清理逻辑；恢复 Follow3 的 3.0 原方法实现（含 3.0 shouldHandle 公式）。第二块栏内容仍是镜像（3.0 的 MultiStatusBar* 整套被 4.0 删除），待后续按 3.0 栈移植；versionCode 162 → 163 |
| 2026-12-19 | 0.1.1-rc01 | **压住 state0/1 的 home/recents 栏更新**：161 日志显示 `fta1`（焦点仍是应用任务）、`st1/fg1`、home task 仍 visible，应用栏却被 updateBarState 的 state1 一次次切回 home；`fsY=24` 证明补状态有跑，`fsK=304` 大部分是 home 正常跳过。现 FollowSync 在焦点是可见全屏应用时：hook `updateStatusBarToHome/ToRecents` 阻止其把栏切回 home，清掉 state 0/1 与 mFullGestureProcessing；焦点变成 home 任务时再调用原生 updateStatusBarToHome 恢复 home 栏；`apply` 也清 state 0/1，诊断加 `fsH/fsHo/frq`；versionCode 161 → 162 |
| 2026-12-19 | 0.1.1-rc01 | **去掉 FollowSync 的过渡门控**：160 日志 `fsY=56` 说明补状态在生效，但失效历史长期是 `tr1,ftk=111,la0/lh1`、final 是 `tr1, st-1, as10, ct11, la0/lh1`。同步只在「打开过渡且 sOpeningTask 匹配、2.5s 内」动作；该机 topRoot.inTransition 会长时间为 true，反复打断后 2.5s 外/任务不匹配就不再补状态。现改为只要焦点是 visible、请求状态栏的全屏应用窗口就补，不再看 inTransition/isOnTop/sOpeningTask；诊断加 `fsK/fsL`（跳过计数与最近原因）及 `fta/ftid/ctid`；versionCode 160 → 161 |
| 2026-12-19 | 0.1.1-rc01 | **改为补齐失效的原生任务状态**：159 时间线显示失效时 `st15,rep1,as00,ct10`，当前任务变成不可见旧任务、应用栏被送回出生父层；旧版按 3.0 覆盖的 reset/update/shouldHandle/shouldNeedReparent/onTaskAppeared 反而会把尚未可见的任务写进 `mCurrentTopTask`。现停用 Follow3 全部旧覆盖（保存 4.0 自己的 shouldBeVisible / mCurrentTaskIsTop 判断），新增 `FollowSync`：在焦点变化、打开过渡、动画收尾和 1.5s 巡检时，用当前**可见焦点应用窗口**的 Task 补写 mCurrentTopTask/可见性/state>12 归一，再调用原生 `reparentStausBarToAppTask()` + `updateStatusBarAppOpen()`，不自己写 alpha；诊断加 `fs=`、`ftk=`、`fv=`；versionCode 159 → 160 |
| 2026-12-19 | 0.1.1-rc01 | **根据 158 时间线定位到 state 14/15 问题**：hist 里正常阶段 `st=-1,la1,lh0`，失效阶段出现 `st14→st1, ft1(应用焦点) 但 la0,lh1`。3.0 的 `BarFollowAnimationImpl$8` switch 只定义 state 0..12；本机手势回调会给出 14/15。4.0 `shouldHandleStatusBarAnimation` 只把 0/1/3/12 当特殊状态，14/15 会走 `updateStatusBarAppOpen` 快路径（只 animate alpha，不 reparent/不更新关联任务），所以一旦出现 14/15，后续开合就不再显示第二块栏；另外我们之前把 shouldHandle 覆盖成 3.0 公式会让 state 1 也走快路径，已回退为保留 4.0 对 0..12 的处理。现在对 state>12 强制返回 false → 走完整 `startStatusBarAnimation`；versionCode 158 → 159 |
| 2026-12-19 | 0.1.1-rc01 | **记录“重启后正常、过一会儿失效”的时间线**：诊断追加 `hidepill_follow_hist`（每 1.5s 一条、最近 16 条快照）；`fnNs` 增加屏幕/锁屏、powermanager、BarFollowAnimationImpl 的省电/强制黑/支持跟随/全手势/导航模式、任务 shouldBeVisible/isVisible/isOnTop、顶层是否 inTransition、焦点窗口类型、原生任务可见标志等；versionCode 157 → 158 |
| 2026-12-19 | 0.1.1-rc01 | **加现场诊断，定位快速开合时第二块栏的窗口状态**：`hidepill_follow_diag` 追加 `fnNs=`（原生控制器 reparent/associatedTask/currentTopTask/isVisible/mLastAppBarVisible/容器 surface/窗口 alpha/hidden 等）；`Follow3` 事件写入 fnEv（f3R/f3S/f3P/f3T）；模块 App 启动时自动把所有诊断键导出到 `Download/DSH-Go/hidepill_diag_<时间>.txt`（关于页也加「导出诊断」）；versionCode 156 → 157 |
| 2026-12-19 | 0.1.1-rc01 | **继续按 3.0.4.0 对照补差**：又确认两处 4.0 额外条件——① `MiuiStatusBarController.shouldNeedReparentToTopAppTask()` 4.0 多要求 `mCurrentTaskIsTop`，快速开合时该标志未更新就不 reparent 应用栏；按 3.0 去掉该要求；② `BarFollowAnimationImpl.onTaskAppearedForCaptionBar` 4.0 多要求 `task.shouldBeVisible(null)` 才写 `mCurrentTopTask`，快速开合时任务还不可见就不更新目标；按 3.0 在应用全屏任务出现时直接写（并在普通调用后补设 home task）；诊断新增 `f3Rp`/`f3Tk`；versionCode 155 → 156 |
| 2026-12-19 | 0.1.1-rc01 | **按 OS3.0.4.0 原生逻辑修快速开合掉状态栏**：下载红米 Turbo 4 Pro 的 `OS3.0.4.0.WOLCNXM` OTA（`onyx-ota_full-OS3.0.4.0.WOLCNXM-user-16.0-8390fb1aa7.zip`），从 payload 解出 `system_ext`（sha256 与 OTA 清单一致）并反编译对照 3.0/4.0 `BarFollowAnimationImpl`、`MiuiStatusBarController`：① 3.0 `resetBarState` 不因 `topRootTask.inTransition()` 跳过状态栏 reset（4.0 挪到最前面直接 return，快速开合时状态栏 reset 丢失）；② 3.0 `updateBarState` state 0/1 不要求 `homeTaskOnTop`（4.0 多此条件）；③ 3.0 `shouldHandleStatusBarAnimation` 没有 `mFullGestureProcessing` 门控。新增 `Follow3` 在 4.0 上补回这三处 3.0 行为；移除 `Follow4` 自写的状态栏 alpha 强拉/看门狗（仅保留小横条 alpha 纠正）；诊断新增 `f3=` 计数；versionCode 154 → 155 |
| 2026-12-19 | 0.1.1-rc01 | **继续修快速开合时应用上没有第二块状态栏**：核对 OS4 `MiuiStatusBarController` 字节码后确认真正控制显隐的是 `mTaskBarData.mAppBarContainerSurface`（`updateAppBarAlpha` 里 setAlpha 的就是它），之前 Follow4 写的是 `getAppSurface()` 且写的是已 apply 过的旧事务、根本不会生效；现在：① `updateAppBarAlpha` 改为 before hook，把原生 alpha 参数改为 1 并先确保容器已 reparent；② 新增 `ensureStatusAppBarVisible` 看门狗（过渡 finish 后 180ms + 每 1.5s 兜底）：应用在前台、不在过渡、且应用请求显示状态栏时，必要时调用 `reparentStausBarToAppTask` 并写 `mAppBarContainerSurface` alpha=1+show；沉浸式/全屏隐藏时不强拉；诊断 `f4Sb` 计数；versionCode 153 → 154 |
| 2026-12-19 | 0.1.1-rc01 | **修「快速打开/关闭应用时应用上没有状态栏」**：① `FollowAppBar` 第二块状态栏窗口创建即 `lp.alpha=1`（3.0 语义），不再先置 0 再等 2s `promote()`；② 移植 `Follow4`（晚些版本的 3.0 语义纠正）：hook `MiuiStatusBarController.updateAppBarAlpha` 及小横条高频 alpha 方法，应用在前台且不在过渡中时把应用侧状态栏/小横条 alpha 断言回 1；状态栏与小横条修复分别由 `hidepill_follow_enabled` / `hidepill_nav_follow_enabled` 控制；诊断串追加 `f4=...`；versionCode 152 → 153 |
| 2026-12-19 | 0.1.1-rc01 | **修第三方 App 二级页面返回后状态栏图标仍与背景同色**：根因是强制 `getDisplayIdWithStatusIdBit` 返回 0 后，`DisplayPolicy` 的 3.0 区域归属守卫 `checkTaskBarAppearanceChangedByStatusId` 仍把应用区域当 key=1，导致所有应用内 appearance 更新被 return，`mLastAppearance` 不更新、SystemUI 也收不到；已 hook 该守卫返回 false（放行），并删除镜像层手工 `setColor(INVERT/IDENTITY)`，图标明暗改回完全由 SystemUI LightBarController 按 appearance 原生处理（3.0 语义）；诊断 `fnRt` 增加 `/g` 放行计数；versionCode 151 → 152 |
| 2026-12-19 | 0.1.1-rc01 | **清掉遗留调试代码**：关闭应用时闪红来自 `FollowAppBar` 里的调试红底 `hidepill_appbar_probe`（旧实验遗留的 Settings.Global 键，手机上可能还残留为 1）；已删除红底 probe，顺带删掉 `hidepill_follow_hold`（不收尾/下移 200px）和 `hidepill_route_fix`（外观路由开关）两个调试键及其分支，行为固定为正常收尾 + 始终纠偏；versionCode 150 → 151 |
| 2026-12-19 | 0.1.1-rc01 | **修「关闭二级页面后状态栏变色、与背景看不清」**：① HyperOS 3.0 的外观是 `APPEARANCE_LIGHT_STATUS_BARS(0x8)` 驱动图标明暗（3.0 由 LightBarController/statusId 做），本模块镜像层之前只在浅色时 `setColor(INVERT)`、深色时从不还原，浅色二级页返回深色页后反相残留 → 改为深色显式写回单位矩阵、且内容已挂好也刷新配色；② App 内三个页面统一 `ApplySystemBars`（重新 enableEdgeToEdge + 按 Miuix 主题亮度设置 `isAppearanceLightStatusBars/NavigationBars` + 透明状态栏/导航栏），修掉主页面没开 edge-to-edge、theme 写死 `windowLightStatusBar=true` 导致的深色模式返回主页图标变深看不清；versionCode 148 → 150（最终出包） |
| 2026-12-19 | 0.1.1-rc01 | **把「状态栏跟随」和「小横条跟随」拆成两个独立开关**：状态栏跟随仍用 `hidepill_follow_enabled`（状态栏功能页），小横条跟随新增 `hidepill_nav_follow_enabled`（小横条功能页，标题「小横条跟随应用动画（实验）」）；`FollowNative` 的入口、状态栏/小横条挂载、看门狗与诊断都按两个开关分别判断（`fnNavOn`）；小横条页的「恢复默认」同时关闭小横条跟随；versionCode 147 → 148 |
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
