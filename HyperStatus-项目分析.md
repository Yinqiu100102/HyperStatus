# HyperStatus 项目分析报告

> 分析对象：https://github.com/Yinqiu100102/HyperStatus （`main`，最新提交 `dcb32e5`，2026-12-10T06:29Z）
> 分析时间：2026-12-10 · 工作目录：`C:\Users\Administrator\Desktop\HS`
> 代码规模：Java + Kotlin 约 3010 行（不含空行），其中 Kotlin ~1675 行、Java ~1335 行；54 个文件

---

## 0. 仓库获取说明（与常规 `git clone` 的差异）

本机未安装 git，且网络对 `codeload.github.com` / `raw.githubusercontent.com` 的连接会被重置（`curl: (35) Recv failure: Connection was reset`），只有 `api.github.com` 可达。因此仓库**不是用 git 克隆的**，而是通过 GitHub 的 Git Data API 按 blob SHA 逐文件还原（`git/trees/main?recursive=1` + `git/blobs/{sha}`，base64 解码后按原路径落盘），**54 个 blob 全部成功、字节数与原 tree 一致**（含 `api-82.jar`、`gradle-wrapper.jar`、全部 PNG 图标）。

由此带来的两点限制，请在阅读下文时知悉：

1. 目录内**没有 `.git`**，本地无法 `git log/diff/blame`；提交历史是通过 `GET /repos/.../commits` 拿到的（见 §1.3）。
2. 本机无 JDK / Android SDK / adb，**构建与安装未实测**；凡涉及"能否编译通过"的判断均标注为推断。

---

## 1. 项目概览

### 1.1 它是什么

一个 **LSPosed（Xposed）模块**，作用域只有一个：`com.android.systemui`。它做两件事：

| 功能组 | 具体行为 | 实现位置 |
|---|---|---|
| 手势小横条 | 在桌面（`com.miui.home`）不画底部手势横条，进应用恢复；带可调淡入淡出 | `Hook.java` + `PillController.java` |
| 状态栏图标 | 逐个隐藏电池/信号/Wi-Fi/蓝牙等图标，可选"仅在控制中心显示" | `StatusBarController.java` |

配套一个 MIUI 风格（Miuix + Compose）的设置 App：首页显示**模块是否真的被注入**、功能分类页、主题页、关于页。

### 1.2 基本信息

| 项 | 值 |
|---|---|
| 包名 / 模块入口 | `btm.m.hyperstatus` / `btm.m.hyperstatus.MainHook`（`assets/xposed_init`） |
| 版本 | `0.1.0-rc04`，versionCode 26 |
| 构建 | AGP 9.5.3、Kotlin Compose 插件 2.4.20、Gradle 9.6.0、compileSdk `android-37.2`、minSdk 35、targetSdk 37 |
| UI | Miuix 0.9.5-rc05（`miuix-ui/preference/blur/icons-symbol/squircle`）+ Compose BOM 2026.08.00 |
| Xposed API | `compileOnly` 引入 `app/libs/api-82.jar`，manifest 声明 `xposedminversion=93` |
| 签名 | 复用 debug keystore（`keystore/debug.keystore`，不入库），可用环境变量覆盖 |
| 混淆 | release 开 R8 + shrinkResources，dex 24MB 级 → 2.4MB APK |
| 分发 | 3 个预发布 Release（rc1 / rc02 / rc04，各带 2.4MB APK） |
| 元数据 | 0 star / 0 fork / 无 LICENSE / 无 CI / 无测试 |

### 1.3 提交历史（跨约 12 小时，单人项目）

```
dcb32e5  2026-12-10 06:29  feat(statusbar): 状态栏图标隐藏（总开关 / 单项开关 / 仅控制中心显示）
38a3a32  2026-12-10 02:01  docs: README 改为功能介绍为主
16cf452  2026-12-10 01:53  feat(ui): 激活状态握手检测、Miuix 0.9.5-rc05 全局迁移
0445f38  2026-12-09 18:18  build: 发布脚本补充仓库创建失败时的指引
8d55122  2026-12-09 18:07  build: 一键发布脚本
9f060b8  2026-12-09 18:07  feat: HyperStatus 0.1.0-rc1
```

---

## 2. 架构

### 2.1 模块侧运行结构（SystemUI 进程内）

```
LSPosed
  └─ assets/xposed_init → MainHook.handleLoadPackage()          [仅 com.android.systemui]
        └─ Hook.handleLoadPackage()
             ├─ hookOnDraw(NavigationHandle)              ← 主路径：HyperOS 胶囊
             ├─ hookOnDraw(QuickswitchOrientedNavHandle)  ← 备用：QuickSwitch 变体
             ├─ hookTaskStackListener(TaskStackChangeListener#onTaskMovedToFront)  ← 快路径
             └─ hook Application#onCreate
                  ├─ PillController.start()        ← 小横条状态机（500ms 轮询兜底）
                  ├─ StatusBarController.start()   ← 图标屏蔽表 + 动态兜底 hook（800ms 轮询）
                  └─ HookStatus.install()          ← 激活握手通道（ContentObserver）
```

三条设计主线很清晰：**优先 hook 精确回调（快路径）→ 轮询兜底（慢路径、容错）→ 失败可诊断（自检串）**。

### 2.2 双端通信通道

模块 App 与 SystemUI 之间没有 ContentProvider/Binder/AIDL，全部靠 **`Settings.Global`** 当信箱：

```
App 进程                                     SystemUI 进程
─────────                                    ──────────────
写 hidepill_enabled/pkgs/fade_ms  ──┐
写 hidepill_sb_enabled/hidden/qs_only ─┴→ 500/800ms 轮询读取
写 hidepill_probe (随机 token)  ────────→ ContentObserver 回写 hidepill_ack
等 hidepill_ack == token（最多 1.5s） ←──   同时刷 hidepill_hook_seen / hidepill_hook_count
读 hidepill_sb_diag（类名扫描/自检串） ←──   每 800ms 变更时写入
```

这个选择是合理的：SystemUI 以 system uid 运行、原生持有 `WRITE_SECURE_SETTINGS`，两端都能读写；轮询而非广播，省掉了跨进程注册的复杂度。

### 2.3 设置 App 结构

`MainActivity`（4 页 `HorizontalPager`：首页/功能/主题/关于，底部导航栏可切悬浮样式）+ `PillFeatureActivity` + `StatusBarActivity`，三者共用 `PageScaffold`（Miuix `Scaffold` + `TopAppBar` + 渐进模糊 `layerBackdrop`）与 `UiPrefs`（`SharedPreferences`，只存 UI 偏好；业务配置全部在 `Settings.Global`）。

分层是干净的：UI 偏好（`UiPrefs`）与业务配置（`Config` / `Settings.Global`）严格分离，没有混用。

---

## 3. 核心实现剖析

### 3.1 小横条：拦截 `onDraw` 而不是改 View 属性

HyperOS 的手势横条是 `NavigationHandle`（胶囊），由 `onDraw` 里 `drawRoundRect` 用字段 `mPaint` 绘制。模块的做法：

```java
// Hook.hookOnDraw → beforeHookedMethod
if (PillController.shouldSkipDraw(v)) { param.setResult(null); return; }  // alpha≈0 直接跳过整帧绘制
float a = PillController.alphaFactor();
if (a < 0.999f) applyPaintAlpha(v, a);   // 改 mPaint.setAlpha(base * a)
else restorePaint(v);                    // 恢复原始 alpha，避免污染 SystemUI 状态
```

值得肯定的细节：

- **不改布局、不碰触摸**，只影响绘制 → 手势、返回、上滑全不受影响，这是这类需求里最安全的切法；
- 用 `WeakHashMap<View, Integer>` 记住每个 View 的**基准 alpha**，`mPaint` 颜色 RGB 不变、只动 alpha，淡出后 `restorePaint` 复原，避免 SystemUI 内部逻辑读到被改过的 paint；
- `setResult(null)` 跳过 `onDraw` 而不是设 alpha=0，省掉整帧开销（作者在注释里明确写了这个取舍）；
- 动画用 `ValueAnimator` + 每帧 `invalidateAll()`，`DecelerateInterpolator(1.4)`，`fadeMs<=0` 时直接跳变。

### 3.2 顶层包判定：三层兜底

```java
onTaskMovedToFront 回调（快，主线程）        ← 首选
  ↓ 兜底
每 500ms 轮询 topPackage()
  ├─ ActivityManagerWrapper#getRunningTask （SystemUI 自带 REAL_GET_TASKS，反射单例 sInstance）
  └─ ActivityManager#getRunningTasks(1)    （deprecated，最后兜底）
```

`pkgOf()` 还考虑了 `topActivity` 为空时反射 `topActivityInfo` 的情况——这是对 AOSP 字段改名的现实主义处理。轮询里加了 `PowerManager.isInteractive()` 门控，灭屏不轮询，省电意识不错。

### 3.3 状态栏图标：小米静态屏蔽表 + AOSP 动态兜底

这部分是全项目最复杂、也最能体现"跨 ROM 适配"的部分（`StatusBarController.java`，733 行）：

1. **小米通道**（主路径）：HyperOS 的 SystemUI 不认 AOSP 的 `setIconVisibility`，而是自己维护两张静态表
   - `MiuiIconManagerUtils.RIGHT_BLOCK_LIST` — 状态栏
   - `MiuiIconManagerUtils.CONTROL_CENTER_BLOCK_LIST` — 控制中心

   模块反射拿到这两个 `List` 并做**增删对账**（`applyBlockList()` 可重入）：

   | 用户选择 | RIGHT_BLOCK_LIST | CONTROL_CENTER_BLOCK_LIST | 效果 |
   |---|---|---|---|
   | 关闭隐藏 | 不加 | 不加 | 都显示 |
   | 隐藏（全局） | 加 | 加 | 状态栏、控制中心都不显示 |
   | 隐藏 + 仅控制中心显示 | 加 | **不加** | 状态栏看不到，下拉仍可见 |

   还做了 `mobile` 家族的别名展开（`mobile`/`stacked_mobile`/`demo_mobile`/`no_sim`、`wifi`/`demo_wifi`），因为双卡/无卡/Wi-Fi 演示模式会换 slot 名——这是踩过坑才会写的代码。

2. **AOSP 兜底通道**：hook 各版本 `StatusBarIconControllerImpl#setIcon` / `#setIconVisibility`，在 `before` 里把 `visible` 改写；同时把 `StatusBarIconHolder`、原始 `Method`、系统期望可见性记进 map，供 `replay()` 重放。

3. **类名漂移对抗**：直接 hook `ClassLoader#loadClass`，在 `after` 里按包名前缀（`com.android.systemui` / `com.miui.systemui`）+ 名字特征（`IconController`/`StatusBarIcon`/`IconManager`/`Panel`/`Shade`/`ControlCenter`/`QS`）发现新类，扫描结果进 `SCANNED`（上限 24），主轮询再补挂 `hookNewlyScanned()`。

4. **控制中心展开态**：类名不可靠，就按方法名兜底——`onPanelExpansionChanged` / `onPanelExpandedChanged` / `setQsExpansion` / `onQsExpansionChanged`，从参数里猜 `Boolean`/`Float>0.5` 当展开态（`expandedFrom()`）。

5. **自检串**（`writeDiag()`）：把 `miui=类名|bl=右表大小/CC表大小|ctl=控制器|hook=挂了谁|panel=n|scan=扫到的类|cfg=配置|exp=nx0:75|api=反射字段方法名` 写进 `hidepill_sb_diag`，UI 上可一键复制。**这是这个项目最聪明的一处工程决策**：HyperOS 版本碎片化严重，用户报 bug 时把这一行贴过来就能定位到底是"类没找到"还是"表没写进去"。

### 3.4 激活状态握手：可证伪的存在性证明

这是我认为全项目最有价值的设计，README 里也专门写了。

问题：App 进程里既没有 `XposedBridge`，也问不到 LSPosed 的启用状态，旧做法只能读 `hidepill_enabled`——于是"模块没注入"的用户也永远看到"已激活"。

解法（`HookStatus`）：

```
App: token = "hs-" + nanoTime + "-" + rand
     注册 hidepill_ack 的 ContentObserver
     写 hidepill_probe = token
     等 ack == token，最多 1500ms（两次尝试，间隔 700ms）
SystemUI: onApplicationCreate 注册 hidepill_probe 的 ContentObserver
     读到 token → 回写 hidepill_ack = token，并刷 hidepill_hook_seen
```

三个状态码区分得很清楚：`ACTIVE` / `INACTIVE` / **`NO_PERMISSION`**（没拿到 `WRITE_SECURE_SETTINGS` 时不会谎报未激活，而是在 UI 上如实说"测不了"）。同一个机制还顺手解决了"上次生效时间"（`hidepill_hook_seen`）与"挂了几个钩子"（`hidepill_hook_count`，0 表示注入了但一个都没挂上）。

先挂监听再写 token、token 用纳秒+随机数避免与上次回写撞车、`finally` 里注销 observer——细节都是对的。

---

## 4. 工程质量评估

### 4.1 做得好的地方

1. **切点克制**：只动绘制，不动布局/触摸；状态栏只动屏蔽表/可见性，不改图标资源与逻辑。
2. **防御式编程到位**：几乎每个 hook 回调都包 `try/catch`，单个钩子挂不上不影响其他功能（`Hook` 里 `start` 三个控制器各自独立 `try`，注释明确写了"状态通道不能因为控制器出问题而一起挂掉"）。
3. **失败可观测**：`XLog` 双写 `XposedBridge.log` + `Log.i`（`adb logcat -s HidePill`），配合 `hidepill_sb_diag` 自检串，线上排障成本低。
4. **可证伪的状态判定**（§3.4），比"读自己写的开关"高一个层次。
5. **R8 keep 规则完整**：`xposed_init` 是字符串反射加载，`MainHook`/`Hook`/`HookStatus` 都 keep 了，注释解释了原因——很多同类模块恰恰死在这一步。
6. **UI 与业务分离干净**，`Config` 集中键名，README 有配置表。
7. **构建/发布脚本齐全**：`build.ps1`（构建并归档带版本号的 APK）、`deploy.ps1`（装+授权+重启 SystemUI）、`tools/publish.py`（建库/推送/Release/上传 APK，甚至处理了 fine-grained PAT 缺 Administration 的 403 并给出两种解法）。

### 4.2 问题清单（按影响排序）

#### P2 — 逻辑缺陷：配置变了但顶层包没变时，横条状态不刷新

`PillController.apply()` 第一行：

```java
if (pkg.equals(sTopPkg)) return;      // pkg 与上次相同就直接返回
```

- **复现 A**：桌面（`com.miui.home`）上关掉总开关 → `tick()` 走 `!sCfgEnabled` 分支，alpha 动画回 1，但 `sTopPkg`/`sHide` 保持"隐藏"的旧值；再打开总开关，此时 `tick()` → `topPackage()` 仍是桌面 → `apply()` 因 `pkg == sTopPkg` 立即返回，**横条不会重新隐藏**，必须切一次应用才恢复。
- **复现 B**：白名单从 `com.miui.home` 改成别的包（当前只能靠 adb 改 `hidepill_pkgs`），停留在原应用时不生效。

修法很简单：把"是否需要 `apply`"的判据从 `pkg != sTopPkg` 改成 `pkg != sTopPkg || cfgChanged`，让 `tick()` 在 `loadConfig` 返回变更时强制重算一次。

#### P2 — 无 LICENSE

GitHub API 返回 `license: null`。README 大段介绍功能、致谢三个上游项目，却没有许可证，法律上属于"保留所有权利"，与"开源仓库 + 公开分发 APK"的意图矛盾。

#### P2 — 无 CI / 无任何测试

没有 `.github/workflows`，没有 `app/src/test`。对 Xposed 模块来说纯单测价值有限，但至少 `PillController` 的白名单解析、`StatusBarController` 的别名/家族映射、`PkgRules.split` 都是纯函数，可以测；更实用的是加一个"tag 推送即构建并产出 APK"的 workflow（现在发布靠本地 `build.ps1` + `publish.py`，可复现性依赖开发者机器）。

#### P2 — `ClassLoader#loadClass` 全局 hook 的代价与兼容风险

`hookClassScan()` 用 `XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", ...)`，意味着 **SystemUI 进程内每一次类加载**（含启动阶段上千次、第三方库懒加载）都要过一次 Xposed 回调 + 字符串判断。虽然 `n.length()>120` 提前退出、只做 `startsWith/contains`，但这是常驻热路径，且对启动耗时敏感。更稳的做法：只在第一分钟内开启扫描，或增加一个"开发者诊断模式"开关，默认关闭。

#### P2 — 直接改 SystemUI 静态 `List` 的线程安全

`applyBlockList()` 对 `RIGHT_BLOCK_LIST` / `CONTROL_CENTER_BLOCK_LIST` 直接 `add/remove`，而这两个表大概率被 SystemUI 主线程在渲染路径上遍历。当前调用点都在主线程（`POLL` 跑在主 Looper、hook 回调也在主线程），所以大概率安全，但没有 `synchronized` 或注释说明这个前提；一旦有人把 `applyBlockList()` 挪到后台线程（比如为了省主线程开销）就会变成偶发 `ConcurrentModificationException`。

#### P3 — 注释编码损坏（`Hook.java`）

`Hook.java` 里所有中文注释都是**乱码**，例如：

```
* LSPosed 閸忋儱褰涢妴鍌欑稊閻劌鐓欓崣顏堟付鐟?com.android.systemui閵?
```

已验证：文件本身是**合法 UTF-8**，内容就是"UTF-8 字节被按 GBK 解码后再存成 UTF-8"的双重编码（`contains "桌面" == false`，`contains "閸" == true`）。其余文件（README、`PillController`、`HookStatus` 等）编码正常。影响仅限可读性，但 `Hook.java` 恰好是模块入口，注释失效对新贡献者不友好；建议用 `iconv` 类工具回滚或重写注释。

> 更正：我最初把 `.gitignore` 也列入了乱码文件，这是误判——当时用 `Get-Content` 读，PowerShell 5.1 默认按 ANSI(GBK) 解码 UTF-8 文件，看起来就成了乱码。用 `[IO.File]::ReadAllText(..., UTF8)` 复验后确认 `.gitignore` 编码正常。判定编码问题必须以字节/显式 UTF-8 解码为准。

#### P3 — README 与代码漂移

| README 说法 | 代码事实 |
|---|---|
| 渐变"默认 300ms"（功能行） | `Config.DEFAULT_FADE = 300` ✓ |
| 配置表 `hidepill_fade_ms` 默认 **220** | 与上一行自相矛盾，代码是 300 |
| 配置表只列 3 个键 | 实际有 6 个业务键（`hidepill_sb_enabled` / `hidepill_sb_hidden` / `hidepill_sb_qs_only` 未记录），另有 4 个握手/诊断键 |
| 签名"详见 keystore/README.md" | 仓库内无 `keystore/` 目录，是死链（`.gitignore` 排除了它，但文档不该指向不存在的文件） |

#### P3 — 死代码 / 遗留物

- `MainActivity.kt:250` 的 `selected` → 只用于 `selectedCount`，而 `HomePage` 收了 `selectedCount` **从未使用**（`pkgsText` 同理）——白名单数量展示被删后的残留；
- `PillFeatureActivity.kt:97` 的 `selected` 完全未使用；同文件 `hasGrant()` 定义后从未调用；`import android.content.Intent`、`import ...ArrowPreference` 未使用；
- `UiState.kt` 的 `AppEntry` data class、`UiPrefs.liquidGlass` 无人引用（注释还说"Monet 已移除"）；
- `BlurUtils.kt` 的 `pageContentPadding()`、`ColorBlendToken` 未使用；`pageScrollModifiers` 的 `showTopAppBar=false` 分支从未走到。

#### P3 — 其余小问题

- `PageScaffold.kt:138` `with(LocalDensity.current) { 150.toDp() }`：把 `Int` 当像素转 dp，实际意图是 150dp，写法误导（注释也写的是"150px"）；
- `StatusBarController` 的 `SCANNED` 用自定义 `LinkedHashMapCap` 限 24 条，调用点又判了一次 `size() < 24`，重复；
- `writeDiag()` 每 800ms 变更就写一次 `Settings.Global`（值里含 `sExpCalls`，下拉动画期间会持续变化），`Settings.Global` 写入是 SQLite + 全系统 observer 通知，属于"能用但偏重"的做法；内容还包含 SystemUI 内部类名/字段名，对同机其他 App 可读，属轻微信息暴露；
- `pkill -f com.android.systemui`（`MainActivity.restartSystemUI` / `deploy.ps1`）按命令行模糊匹配，理论上可能误杀名字相近的进程，更稳的是 `am crash com.android.systemui` 或 `pkill -x`；
- `RootProject.name = "hidepill"`，包内状态键、日志 TAG 也都是 `hidepill`，与产品名 HyperStatus 不一致（README 解释是"改名会丢配置"）；
- Release tag 序列为 `v0.1.0-rc1` / `-rc02` / `-rc04`（缺 rc03，且 rc1 与 rc0X 命名风格不统一）；
- `publish.py` 把 token 拼进 remote URL 并 `--force` 推 main：token 会以明文留在 `.git/config`，`--force` 有覆盖他人提交的风险（单人仓库可接受，多协作者前必须改）；
- `xposedminversion=93` 与随仓库分发的 `api-82.jar` 版本不一致（LSPosed 实际不校验，但与声明不符）。

---

## 5. 兼容性与适配风险

| 风险点 | 说明 |
|---|---|
| `NavigationHandle.mPaint` 字段名 | HyperOS 一旦改名/换成 `Paint` 池，`applyPaintAlpha` 抛异常被吞 → 表现为"隐藏生效、渐变失效"（`shouldSkipDraw` 不依赖 mPaint，仍工作）|
| `QuickswitchOrientedNavHandle` | 若该类无 `mPaint`，同样只有渐变失效；`hookOnDraw` 已用独立 try 包裹，不会连累主路径 |
| 状态栏类名/字段名 | 已用"候选硬编码 + ClassLoader 扫描 + 方法名兜底"三重策略覆盖，是全项目适配性最强的部分；但 `RIGHT_BLOCK_LIST` 这类**静态字段名**一旦改动，小米通道整体失效，只能靠 AOSP 兜底（AOSP 兜底对小米 ROM 未必生效）→ `hidepill_sb_diag` 里 `bl=0/0` 就是这种情况的信号 |
| `minSdk 35` | 只能装在 Android 15+；与 HyperOS 3 目标一致，但排除了大量 HyperOS 1/2 设备 |
| Android 16/17 的 `getRunningTasks` | 依赖 SystemUI 自身权限，非系统应用调用一律返回空；`ActivityManagerWrapper` 反射是主路径，若 `sInstance` 改单例实现则退化到轮询失败（表现为横条永不隐藏） |
| 目标 ROM 单一 | 候选类名几乎都是 MIUI/HyperOS 路径，AOSP/Pixel 上状态栏功能基本不工作（README 未声明这一限制） |

---

## 6. 改进建议（按性价比排序）

1. **修 `apply()` 的早退**（§4.2 P2 第一条）：加一个 `sCfgDirty` 标志，`tick()` 里 `loadConfig` 返回 true 时置位，`apply()` 判 `pkg.equals(sTopPkg) && !sCfgDirty` 才返回。改动 3 行，解决两个可复现的"开关不即时生效"问题。
2. **补 LICENSE**（Apache-2.0 或 MIT），并在 README 加"仅支持 HyperOS/MIUI""需 root + LSPosed""不改变手势逻辑"的环境前提。
3. **把注释编码修回 UTF-8**（`Hook.java`），顺便核对 `README` 的 300/220 矛盾与 6 个配置键。
4. **给 `loadClass` 扫描加开关或时间窗**，默认关闭；把 `SCANNED` 的扫描结果只写进 diag，供开启诊断时使用。
5. **`applyBlockList()` 加注释/断言"必须在主线程"**，或用 `synchronized (RIGHT_BLOCK_LIST)` 包一层，避免未来被挪到后台线程。
6. **加最小 CI**：`assembleRelease` + `ktlint/lint` 作为 PR 门槛；发布时用 `softprops/action-gh-release` 替代本地 `publish.py`，顺带解决 token 明文落进 `.git/config` 的问题。
7. **清理死代码**（`selectedCount`/`pkgsText`/`AppEntry`/`liquidGlass`/`ColorBlendToken`/未用 import），把 `PkgRules` 的解析逻辑抽出来补几个单测——白名单解析和别名映射是最容易被后续改动破坏的纯逻辑。
8. **`writeDiag` 降频**：只在 `bl/ctl/scan` 变化时写（把 `sExpCalls` 移出 diag 或改写到 `hidepill_sb_diag_exp` 独立低优先级键），减少 `Settings.Global` 写放大的与信息暴露。
9. **状态栏功能加"作用 ROM"提示**：`hidepill_sb_diag` 里 `miui=no` 时在 UI 明说"当前 ROM 不支持小米屏蔽表，已退化为 AOSP 模式"，比只显示"模块未激活"更准确。

---

## 7. 结论

**定位**：一个刚起步（12 小时内 6 次提交、3 个 rc 版本）、目标极其聚焦的 HyperOS 增强模块，作者对"该 hook 哪里、怎么兜底、怎么让用户反馈可定位"理解得相当清楚，代码不是玩具级别。

**优点**：切点克制（只动绘制/可见性）、三层兜底（快路径 + 轮询 + 扫描）、失败可观测（自检串）、激活状态可证伪（握手）——这四点合起来说明作者踩过真实的适配坑并有系统性对策。R8 keep、配置键集中、UI 与业务分离、构建发布脚本齐全，工程完成度超出同类个人模块的平均水平。

**主要短板**：无 LICENSE、无 CI/测试、一个可复现的状态机早退缺陷、注释编码损坏、README 与代码漂移、若干死代码；以及对单一 ROM 的强依赖（`MiuiIconManagerUtils` 静态表）尚未在文档里说明边界。

**量级判断**：作为个人自用/小范围分发的模块，当前质量"可用且可维护"；若要面向酷安大规模分发（README 里有酷安链接），建议先做 §6 的 1/2/3/8 四项——把"开关不即时生效"和"没有许可证"解决掉，再补 CI，其余的可以随版本迭代。

---

## 8. 修复记录（2026-12-10，本轮改动）

### 8.1 定位改述：状态栏界面美化

| 位置 | 改动 |
|---|---|
| `README.md` | 首段改为「用于**状态栏界面的美化与精简**」，功能表把「状态栏图标隐藏 / 仅控制中心显示」提到最前，新增「支持范围」表（ROM/系统/环境）与「许可证」小节 |
| `app/src/main/AndroidManifest.xml` | `xposeddescription`：`桌面隐藏底部手势条，进入应用自动恢复显示` → `状态栏界面美化：隐藏状态栏图标与桌面手势小横条`（LSPosed 模块列表里展示的就是这句） |
| `tools/publish.py` / `tools/publish.ps1` | 仓库简介默认值改为 `LSPosed module: status bar beautification — hide status bar icons and the launcher gesture pill`；Release 正文首句同步（两个发布脚本都改） |
| `MainActivity.kt` | 关于页副标题：`v… · 状态栏界面美化 · LSPosed 模块` |

> GitHub 仓库页右侧的 About 描述存在 GitHub 设置里，文件改动不会自动同步。建议手动改成上面那句，或用：`gh api -X PATCH /repos/Yinqiu100102/HyperStatus -f description="LSPosed module: status bar beautification — hide status bar icons and the launcher gesture pill"`

### 8.2 逻辑缺陷

`PillController`：

- 新增 `sCfgDirty`，`loadConfig()` 改为「先读局部变量 → 与旧值比较 → 变了才置 dirty」；
- `apply()` 的早退条件从 `pkg.equals(sTopPkg)` 改为 `pkg.equals(sTopPkg) && !dirty`；
- `tick()` 在功能关闭分支里把 `sHide` 复位为 `false`。

现在「桌面关掉总开关再打开」和「改完白名单停在原应用」都会立即重算并触发动画。

### 8.3 性能与边界

| 文件 | 改动 |
|---|---|
| `StatusBarController.java` | `ClassLoader#loadClass` 扫描增加自动关闭：找到 `MiuiIconManagerUtils` 或超过 180s 后不再扫描（`sScanClosed`），避免长期占着每次类加载的热路径 |
| `StatusBarController.java` | `writeDiag()` 只按「结构性字段」判重，`sExpCalls` 仅作为附加上报——不再因为下拉动画每 800ms 写一次 `Settings.Global` |
| `StatusBarController.java` | `applyBlockList()` 明确「只允许主线程调用」的约束，并在真的跑在非主线程时告警一次 |
| `StatusBarController.java` | 删掉冗余的 `LinkedHashMapCap`（调用点已有 `size() < 24` 上限） |

### 8.4 工程规范

- 新增 `LICENSE`（MIT）与 README「许可证」小节；
- `Hook.java` 全部中文注释按原文重写为正常 UTF-8（**代码逐字未改**）；
- README 配置表补全 6 个业务键、`hidepill_fade_ms` 默认值 220→300、`keystore/README.md` 死链改为环境变量说明；
- 清理死代码：`pkgsText`/`selectedCount`/`AppEntry`/`liquidGlass`/`ColorBlendToken`/`pageContentPadding`/`hasGrant()`/未用 import；
- `PageScaffold` 的 `150.toDp()` 改为 `150.dp`（原写法把 Int 当像素）；
- 新增 `app/src/test/java/btm/m/hyperstatus/PkgRulesTest.kt`（4 个用例）并在 `app/build.gradle.kts` 加 `testImplementation("junit:junit:4.13.2")`；
- `.ps1` 脚本补 UTF-8 BOM（见下）。

### 8.4.1 新发现：`.ps1` 在中文 Windows PowerShell 5.1 下解析失败

`build.ps1` / `deploy.ps1` / `tools/publish.ps1` 都是 **UTF-8 无 BOM**，而 `deploy.ps1` 与 `tools/publish.ps1` 的字符串/注释里有中文。在中文 Windows 的 **Windows PowerShell 5.1** 里，无 BOM 的 UTF-8 会被按 ANSI(GBK) 解码，字节错位后直接报「字符串缺少终止符」，脚本根本不是"跑得慢"而是**跑不起来**。

已复现：`[ScriptBlock]::Create((Get-Content tools\publish.ps1 -Raw))` 在 5.1 下抛语法错误；给 `deploy.ps1` 与 `tools\publish.ps1` 加 BOM 后同一路径解析通过，中文也正常显示（PS 7 同样兼容 BOM）。`build.ps1` 是纯 ASCII，未动。

### 8.5 未做 / 需要环境的项

- **CI**：`compileSdkVersion("android-37.2")` 不是标准平台号，标准 `sdkmanager` 未必能安装；release 又依赖 `keystore/debug.keystore`。要做 CI 得先确定这套 SDK/签名怎么在 runner 上复现，属于单独一轮的活。
- **`pkill -f com.android.systemui`**：没改。换成 `-x` 在部分 ROM 的 toybox 上匹配不到进程，风险大于收益。
- **构建验证**：本机无 JDK / Android SDK，`assembleRelease` 与单测均未实际运行，建议本地跑一遍 `./gradlew testDebugUnitTest` 与 `assembleRelease`。

### 8.6 建议你手工验收的三条

1. 桌面 → 关「桌面隐藏小横条」→ 再打开：横条应立刻隐藏，不需要切应用；
2. `adb shell settings put global hidepill_pkgs com.android.settings`：停在桌面时横条应立即恢复；
3. `adb logcat -s HidePill | findstr "sb scan closed"`：确认扫描在找到小米类后自行关闭。

