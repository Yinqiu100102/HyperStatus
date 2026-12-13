# 更新说明

## 0.1.1-rc01（当前）

> versionCode 仅作安装序号（145），对外版本号与 versionCode 解耦。

### 新增：状态栏跟随应用动画（实验）

- 在 OS4 上重建了澎湃 3.0 的「第二块状态栏窗口」：SystemUI 侧用
  `StatusBarWindowControllerImpl.getBarLayoutParamsForRotation()` 的成品布局参数，
  改 `type=2041`、`title="StatusBar1"`，放进 2041 的 WindowContext 挂载，
  WM 的 `DisplayPolicy` 会把它收进 `mStatusBar[1]`。
- 同时放开 `BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED()`，让 MIUI 原生的
  `MiuiStatusBarController` 双栏通路（`reparentStausBarToAppTask` / `animateStatusBarTo`）真正跑起来。
- 第二块栏的像素由 Home 栏镜像提供，几何与 alpha 交给原生，开合应用时状态栏跟随窗口动画。
- 开关位于「状态栏功能 → 状态栏跟随应用动画（实验）」，默认关闭。

### 新增：小横条跟随

- 照 3.0 的 `BarFollowAnimationImpl$CreateBarRunnable`，给每个任务自建一个
  `NavigationBar Container of Task`（`setContainerParent(task.getSurfaceControl())`、
  layer `0x7ffffff5`），把导航栏镜像挂进去，跟着应用卡片一起缩放位移。
- 收尾按过渡对象与代际回收，避免快速连续开合时互相撤掉。

### 状态栏图标隐藏

- 保留原有能力：逐个图标隐藏、可选「仅在控制中心显示」、一键恢复默认。

### 界面

- MiuiX 升级到 `0.9.5-rc06`，导航栏 / 气泡 / 分页动画全部改为调用系统控件 API，不再手写动画参数。
- 首页入口副标题改为固定描述；模块总开关与各功能开关解耦；所有功能默认关闭。
- 「状态栏功能」页里的跟随开关标题标注「（实验）」。

### 已知问题

- 状态栏跟随标注为实验：第二块栏由模块自建，个别 ROM 上可能与通知/超级岛存在一帧级差异。
- 小横条跟随依赖每任务容器，快速连续开合时偶尔需要等下一次过渡才恢复。
