# 更新说明

## 0.1.1-rc02（当前）

> 预发布版本，versionCode 177。本版本以已验证的 vc170 行为为基线整理发布。

### 状态栏跟随应用动画（实验）

- 在 HyperOS 4 上重建 HyperOS 3.0 的双状态栏机制：SystemUI 侧创建真正的第二块
  `StatusBarWindowControllerImpl`（`type=2041`、`title="StatusBar1"`）和第二块
  `StatusBarInitializerImpl` 系统 Compose 状态栏内容。
- 第二块窗口控制器与 Home 控制器同步 `apply`、旋转/高度计算和当前状态；放开
  `BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED()`，由原生
  `MiuiStatusBarController` / `animateStatusBarTo()` 驱动双栏动画。
- 还原 3.0 的控制器语义：包含 `resetBarState`、`shouldHandleStatusBarAnimation`、
  `shouldNeedReparentToTopAppTask`、`onTaskAppearedForCaptionBar`，以及 4.0 在
  Android 17 上 home task 可见但不在顶层时的 `homeTaskonTop` 修正。
- 对齐最近任务手势状态：4.0 新增的 `13/14/15` 分别映射回 3.0 的
  `noStartActivityAppOpen(7)`、`crossSafeArea(3)`、`toRecents(0)`。
- 第二块窗口与原生内容创建成功时使用真实内容；失败时保留旧镜像回退。

### 状态栏图标隐藏

- 逐项隐藏电池、信号、Wi-Fi、蓝牙、静音/振动、闹钟、勿扰、定位、耳机、飞行模式、
  VPN、NFC 状态栏图标。
- 支持「仅在控制中心显示」：状态栏隐藏的图标在下拉控制中心仍然保留。
- 通过小米图标屏蔽表实现，保留系统原有布局与交互。

### 小横条功能

- 桌面隐藏手势小横条，进入应用自动恢复。
- 小横条跟随应用卡片动画：按 3.0 的做法自建每任务导航栏容器，把导航栏表面挂到
  应用卡片上跟随移动，收尾时还原。
- 小横条淡入淡出时长 0–600ms 可调。
- 关闭应用时不再读取旧调试键，修复第二块状态栏在关闭动画期间闪红的问题。

### 权限与界面

- 首页未授权项改为「获取 Root 权限」，明确说明点击后会请求 Root 授权；没有 Root
  权限无法写入系统设置、保存开关或检测模块状态。
- 关于页新增「赞助」入口，赞助页展示微信赞赏码与支付宝收款码。
- 应用内状态栏/导航栏统一透明并支持主题明暗切换。

### 移除

- 关于页「导出诊断」入口、App 启动时自动导出诊断、SystemUI/WM 的
  `Settings.Global` 诊断写入与诊断轮询全部移除；模块不再生成诊断文件。

---

## 0.1.1-rc01

- 首个状态栏跟随 / 小横条跟随预发布版本。
