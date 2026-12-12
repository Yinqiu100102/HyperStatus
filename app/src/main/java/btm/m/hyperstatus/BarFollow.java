package btm.m.hyperstatus;

import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 状态栏跟随应用过渡动画（把 HyperBarFollow 4.6.x 的实现移植进本模块）。
 *
 * 原理（和 HBF 一致）：
 *   系统原本只有导航栏会跟随应用窗口动画，状态栏不会。做法是给状态栏窗口的
 *   SurfaceControl 做一份 **mirrorSurface 复制体**，把复制体挂到本次过渡的目标
 *   Surface（应用窗口的 leash）上，同时把真实状态栏移出屏幕；过渡结束时再还原。
 *
 * 挂钩点（与 HBF 相同，都是 system_server 的 Transition 方法）：
 *   Transition#handleLegacyRecentsStartBehavior(DisplayContent, TransitionInfo)  开
 *   Transition#legacyRestoreNavigationBarFromApp()                                收
 *
 * 与 HBF 的差异：
 *   - 不复制整套 nav 跟随，只做状态栏；
 *   - 「最近任务」过渡（mRecentsDisplayId >= 0）整段跳过，避免状态栏被裁进卡片；
 *   - 所有反射都包在 try/catch 里，任何一个环节失败就放弃本次跟随，
 *     绝不让异常冒到 system_server（HBF 在这台机器上偶发重启就是这个原因）。
 */
public final class BarFollow {

    private static final String CLS_TRANSITION = "com.android.server.wm.Transition";
    private static final String CLS_DISPLAY_CONTENT = "com.android.server.wm.DisplayContent";
    private static final String CLS_TRANSITION_INFO = "android.window.TransitionInfo";

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static ClassLoader sCl;
    private static android.content.Context sCtx;
    private static boolean sHooked;

    /** 每个 display 一份复制体：{copy, original, displayId, lastLayer, posX, posY} */
    private static final java.util.HashMap<Integer, Object[]> COPIES = new java.util.HashMap<>();
    private static volatile Object sDc;
    private static volatile Object sStatusWindow;
    private static volatile Object sOriginal;
    private static volatile int sLastLayer;
    private static volatile int sPosX;
    private static volatile int sPosY;
    private static volatile Object sCopy;
    private static volatile boolean sAttached;
    private static volatile int sStartCount;
    private static volatile int sRestoreCount;
    private static volatile int sFailCount;
    private static volatile String sLastErr = "-";
    private static volatile String sLastInfo = "-";
    private static volatile boolean sRecentsSkip;

    private BarFollow() {
    }

    static void start(ClassLoader cl, android.content.Context ctx) {
        sCl = cl;
        sCtx = ctx != null ? ctx : currentApp();
        if (sHooked) return;
        try {
            Class<?> tr = XposedHelpers.findClassIfExists(CLS_TRANSITION, cl);
            Class<?> dc = XposedHelpers.findClassIfExists(CLS_DISPLAY_CONTENT, cl);
            Class<?> ti = XposedHelpers.findClassIfExists(CLS_TRANSITION_INFO, cl);
            if (tr == null || dc == null || ti == null) {
                sLastErr = "class-missing tr=" + (tr != null) + " dc=" + (dc != null)
                        + " ti=" + (ti != null);
                XLog.i("barfollow: " + sLastErr);
                return;
            }
            Method attach = null;
            try {
                attach = tr.getDeclaredMethod("handleLegacyRecentsStartBehavior", dc, ti);
            } catch (Throwable ignored) {
            }
            if (attach != null) {
                XposedBridge.hookMethod(attach, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args != null && param.args.length >= 2) {
                                onStart(param.thisObject, param.args[0], param.args[1]);
                            }
                        } catch (Throwable t) {
                            sFailCount++;
                            sLastErr = "start:" + t.getClass().getSimpleName();
                        }
                    }
                });
            }
            Method restore = null;
            try {
                restore = tr.getDeclaredMethod("legacyRestoreNavigationBarFromApp");
            } catch (Throwable ignored) {
            }
            if (restore != null) {
                XposedBridge.hookMethod(restore, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            doRestore("legacyRestore");
                        } catch (Throwable t) {
                            sFailCount++;
                            sLastErr = "restore:" + t.getClass().getSimpleName();
                        }
                    }
                });
            }
            hookStatusBarWindowCapture();
            sHooked = attach != null || restore != null;
            XLog.i("barfollow hooked=" + sHooked + " attach=" + (attach != null)
                    + " restore=" + (restore != null));
            startDiagLoop();
        } catch (Throwable t) {
            sLastErr = "hook:" + t.getClass().getSimpleName();
            XLog.e("barfollow hook", t);
        }
    }

    /** 周期性把自检串写进 Settings.Global，方便 adb 直接读 */
    private static void startDiagLoop() {
        final Runnable r = new Runnable() {
            @Override
            public void run() {
                writeDiag();
                MAIN.postDelayed(this, 1500L);
            }
        };
        MAIN.postDelayed(r, 1000L);
    }

    private static void writeDiag() {
        if (sCtx == null) return;
        try {
            Settings.Global.putString(sCtx.getContentResolver(),
                    Config.KEY_AF_DIAG, summary());
        } catch (Throwable ignored) {
        }
    }

    private static android.content.Context currentApp() {
        try {
            return android.app.AndroidAppHelper.currentApplication();
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 开始一次跟随
    // ------------------------------------------------------------------

    private static void onStart(Object transition, Object dc, Object info) {
        if (!enabled()) {
            if (sAttached) doRestore("disabled");
            return;
        }
        // 最近任务：App 会被裁进卡片，状态栏绝不能挂上去
        int recentsId = intField(transition, "mRecentsDisplayId");
        sRecentsSkip = recentsId >= 0;
        if (sRecentsSkip) {
            if (sAttached) doRestore("recents");
            sLastInfo = "skip recents(" + recentsId + ")";
            return;
        }
        if (!sHooked) return;

        // 首选：MIUI 自己 BarFollowAnimationImpl.getStatusBarSurfaceControl()。
        // services.jar 里的 BarFollowAnimationStub 是空桩，但运行时 getInstance()
        // 返回的是 miui-services.jar 里的真实现，它能直接给出状态栏 SurfaceControl。
        Object statusSurface = stubStatusBarSurface();
        int posX = 0;
        int posY = 0;
        int layer = 0x7ffffff0;
        Object statusWindow = sStatusWindow;
        if (statusWindow == null) {
            statusWindow = statusBarWindow(dc);
        } else {
            sLastInfo = "sb=captured";
        }
        if (statusWindow != null) {
            if (statusSurface == null) {
                statusSurface = call(statusWindow, "getSurfaceControl");
                if (statusSurface != null) sLastInfo = "sb=window.surface";
            }
            Object frame = call(statusWindow, "getFrame");
            posX = rectLeft(frame);
            posY = rectTop(frame);
            // 复制体必须压在应用窗口内容之上，否则看不见。
            // 用 HBF 同款高层级（0x7ffffff0），不依赖 getLastLayer（本机返回 0）：
            layer = 0x7ffffff0;
        }
        if (statusSurface == null) {
            if (sLastErr == null || !sLastErr.startsWith("no-sb")) {
                sLastErr = "no-status-surface";
            }
            XLog.i("barfollow " + sLastErr + " " + sLastInfo);
            return;
        }
        if (statusWindow == null) sLastInfo = "sb=stubSurface";
        // ===== 首选：直接驱动 MIUI 原生跟随（澎湃 3.0 的实现本体）=====
        // MiuiStatusBarController.reparentStausBarToAppTask(Task) 就是把状态栏
        // reparent 到 Task.getStatusBarParent()，之后由 WM 的窗口动画带着它动。
        // OS4 只是 mAppSurface 为 null 让入口 isTaskBarReady() 提前 return，
        // 方法本身完好，所以这里直接调用它 —— 这是最 1:1 的复刻。
        Object task = findTargetTask(info);
        if (task == null) {
            task = topTaskFromDisplay(dc);
            if (task != null) XLog.i("barfollow task from display: "
                    + task.getClass().getSimpleName());
        }
        Object controller = statusBarController();
        if (task != null && controller != null) {
            Class<?> taskCls = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.Task", sCl);
            if (taskCls != null) {
                call(controller, "reparentStausBarToAppTask",
                        new Class<?>[]{taskCls}, task);
            }
            sLastInfo = "native reparent task=" + task.getClass().getSimpleName();
            XLog.i("barfollow native reparent task -> " + sLastInfo);
            sAttached = true;
            sStartCount++;
            sLastErr = "-";
            sTxLog = "native=reparentStausBarToAppTask dst=" + sLastInfo;
            scheduleWatchdog();
            return;
        }

        Object target = findTargetSurface(info);
        if (target == null) {
            sLastErr = "no-target-surface";
            return;
        }

        XLog.i("barfollow statusWindow ok " + sLastInfo);
        sPosX = posX;
        sPosY = posY;
        sLastLayer = layer;

        Object copy = obtainCopy(dc, statusSurface);
        if (copy == null) {
            sLastErr = "mirror-failed";
            return;
        }
        sDc = dc;
        sStatusWindow = statusWindow;
        sOriginal = statusSurface;
        sCopy = copy;

        Object tx = call(dc, "getPendingTransaction");
        if (tx == null) {
            sLastErr = "no-pending-tx";
            return;
        }
        try {
            StringBuilder log = new StringBuilder();
            log.append(step(tx, "reparent", new Class<?>[]{android.view.SurfaceControl.class,
                    android.view.SurfaceControl.class}, copy, target)).append(' ');
            log.append(step(tx, "show", new Class<?>[]{android.view.SurfaceControl.class},
                    copy)).append(' ');
            log.append(step(tx, "setAlpha", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class}, copy, 1f)).append(' ');
            log.append(step(tx, "setLayer", new Class<?>[]{android.view.SurfaceControl.class,
                    int.class}, copy, 0x7fffffff)).append(' ');
            log.append(step(tx, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class, float.class}, copy, 0f, 0f)).append(' ');
            // 真栏移出屏幕
            log.append(step(tx, "hideReal(setPosition)", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class, float.class}, statusSurface, -10000f, -10000f));
            sTxLog = log.toString();
            XLog.i("barfollow tx: " + sTxLog);
            Object wm = field(dc, "mWmService");
            if (wm != null) call(wm, "scheduleAnimationLocked");
            sAttached = true;
            sStartCount++;
            sLastErr = "-";
            sLastInfo = "attached copy->leash layer=" + sLastLayer;
            XLog.i("barfollow attach pos=" + sPosX + "," + sPosY + " layer=" + sLastLayer);
            scheduleWatchdog();
        } catch (Throwable t) {
            sFailCount++;
            sLastErr = "attach:" + t.getClass().getSimpleName();
            XLog.e("barfollow attach", t);
        }
    }

    /**
     * 找状态栏窗口。本机实测 DisplayPolicy.getStatusBar() 会返回 null，
     * 所以依次尝试：getStatusBar() → mStatusBar[0] → 在 DisplayContent 里
     * 按窗口类型 2000（TYPE_STATUS_BAR）深搜。
     */
    private static Object statusBarWindow(Object dc) {
        try {
            Object policy = call(dc, "getDisplayPolicy");
            if (policy == null) policy = field(dc, "mPolicy");
            if (policy != null) {
                Object w = call(policy, "getStatusBar");
                if (w != null) {
                    sLastInfo = "sb=policy.getStatusBar";
                    return w;
                }
                // 本机实测 mStatusBar[0] 可能为 null（SystemUI 还没把状态栏窗口加进来），
                // 所以遍历整个数组取第一个非 null 的。
                Object arr = field(policy, "mStatusBar");
                if (arr instanceof Object[]) {
                    Object[] a = (Object[]) arr;
                    for (int i = 0; i < a.length; i++) {
                        if (a[i] != null) {
                            sLastInfo = "sb=mStatusBar[" + i + "]/" + a.length;
                            return a[i];
                        }
                    }
                }
            }
            // 本机实测 DisplayPolicy.mStatusBar[0..2] 全为 null，
            // 所以直接扫 WindowManagerService.mWindowMap 找 type==2000 的窗口。
            Object w = statusWindowFromWmMap(dc);
            if (w != null) {
                sLastInfo = "sb=windowMap";
                return w;
            }
            w = walkStatusWindow(dc, 0);
            if (w != null) {
                sLastInfo = "sb=walkType2000";
                return w;
            }
            // 记录到底哪一级失败，便于定位
            Object arr2 = policy == null ? null : field(policy, "mStatusBar");
            int arrLen = arr2 instanceof Object[] ? ((Object[]) arr2).length : -1;
            Object first = null;
            if (arr2 instanceof Object[]) {
                Object[] a2 = (Object[]) arr2;
                for (int i = 0; i < a2.length; i++) {
                    if (a2[i] != null) {
                        first = a2[i];
                        break;
                    }
                }
            }
            Object children = call(dc, "getChildren");
            sLastErr = "no-sb(pol=" + (policy != null)
                    + ",arr=" + arrLen
                    + ",first=" + (first != null)
                    + ",kids=" + (children != null)
                    + ",mc=" + (field(dc, "mChildren") != null) + ")";
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 直接捕获状态栏 WindowState。
     *
     * 本机实测 DisplayPolicy.mStatusBar[0..2] 恒为 null、mWindowMap 里也扫不到
     * type==2000，所以「事后查找」全都靠不住。改成在窗口注册的那一刻
     * （DisplayPolicy.addWindowLw）把它存下来，之后一直用这个引用。
     */
    private static void hookStatusBarWindowCapture() {
        try {
            Class<?> dp = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.DisplayPolicy", sCl);
            if (dp == null) {
                XLog.i("barfollow: DisplayPolicy missing");
                return;
            }
            XposedBridge.hookAllMethods(dp, "addWindowLw", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object win = param.args != null && param.args.length > 0
                                ? param.args[0] : null;
                        if (win == null) return;
                        Object attrs = field(win, "mAttrs");
                        Object type = attrs == null ? null : field(attrs, "type");
                        if (type instanceof Integer && ((Integer) type) == 2000) {
                            sStatusWindow = win;
                            sSbCapture = "addWindowLw";
                            XLog.i("barfollow: captured status bar window (addWindowLw)");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XposedBridge.hookAllMethods(dp, "removeWindowLw", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object win = param.args != null && param.args.length > 0
                                ? param.args[0] : null;
                        if (win != null && win == sStatusWindow) {
                            sStatusWindow = null;
                            sSbCapture = "removed";
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XLog.i("barfollow: status bar window capture hooked");
        } catch (Throwable t) {
            XLog.e("barfollow hook addWindowLw", t);
        }
    }

    private static volatile String sSbCapture = "-";
    /** 事务每一步的结果，例如 reparent=ok show=ok/hide:NoSuchMethod */
    private static volatile String sTxLog = "-";

    /** 事务里的一步：成功记 ok，失败记方法名+异常类 */
    private static String step(Object tx, String name, Class<?>[] sig, Object... args) {
        if (tx == null) return name + "=no-tx";
        try {
            java.lang.reflect.Method m = null;
            Class<?> k = tx.getClass();
            while (k != null && m == null) {
                try {
                    m = k.getDeclaredMethod(name, sig);
                } catch (NoSuchMethodException e) {
                    k = k.getSuperclass();
                }
            }
            if (m == null) return name + "=NO_M";
            m.setAccessible(true);
            m.invoke(tx, args);
            return name + "=ok";
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            return name + "=" + c.getClass().getSimpleName();
        }
    }

    /** 通过 MIUI 真实现拿状态栏 SurfaceControl（本机唯一稳定的来源） */
    private static Object stubStatusBarSurface() {
        try {
            Class<?> stub = Class.forName("com.android.server.wm.BarFollowAnimationStub", false, sCl);
            Method get = stub.getDeclaredMethod("getInstance");
            get.setAccessible(true);
            Object impl = get.invoke(null);
            if (impl == null) return null;
            Object sc = call(impl, "getStatusBarSurfaceControl");
            if (sc != null) {
                sLastInfo = "sb=impl." + impl.getClass().getSimpleName();
            }
            return sc;
        } catch (Throwable t) {
            sLastErr = "stub:" + t.getClass().getSimpleName();
            return null;
        }
    }

    /** 从 WMS.mWindowMap 里按窗口类型 2000 找状态栏窗口 */
    private static Object statusWindowFromWmMap(Object dc) {
        try {
            Object wm = field(dc, "mWmService");
            if (wm == null) return null;
            Object map = field(wm, "mWindowMap");
            if (!(map instanceof java.util.Map)) return null;
            for (Object v : ((java.util.Map<?, ?>) map).values()) {
                if (v == null) continue;
                Object attrs = field(v, "mAttrs");
                Object type = attrs == null ? null : field(attrs, "type");
                if (type instanceof Integer && ((Integer) type) == 2000) {
                    return v;
                }
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object walkStatusWindow(Object node, int depth) {
        if (node == null || depth > 16) return null;
        String cn = node.getClass().getName();
        if (cn.contains("WindowState")) {
            Object attrs = field(node, "mAttrs");
            Object type = attrs == null ? null : field(attrs, "type");
            if (type instanceof Integer && ((Integer) type) == 2000) return node;
            return null;
        }
        Object children = field(node, "mChildren");
        if (children == null) children = call(node, "getChildren");
        if (children instanceof Iterable) {
            for (Object ch : (Iterable<?>) children) {
                Object hit = walkStatusWindow(ch, depth + 1);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    /** 从 TransitionInfo 里找「应用窗口的 leash」作为挂载目标 */
    private static Object findTargetSurface(Object info) {
        try {
            Object changes = call(info, "getChanges");
            if (!(changes instanceof List)) return null;
            Object bestFallback = null;
            for (Object c : (List<?>) changes) {
                if (c == null) continue;
                Object leash = call(c, "getLeash");
                if (leash == null) leash = field(c, "mLeash");
                if (leash == null) continue;
                Object container = call(c, "getContainer");
                // 跳过状态栏自己（容器类型 2000）
                if (container != null && container.getClass().getName().contains("WindowState")) {
                    Object attrs = field(container, "mAttrs");
                    Object type = attrs == null ? null : field(attrs, "type");
                    if (type instanceof Integer && ((Integer) type) == 2000) continue;
                }
                Object modeObj = call(c, "getMode");
                int mode = modeObj instanceof Integer ? (Integer) modeObj : -1;
                // 打开(1/3) 与 关闭(2/4) 都要跟随
                if (mode == 1 || mode == 3 || mode == 2 || mode == 4) {
                    return leash;
                }
                if (bestFallback == null) bestFallback = leash;
            }
            return bestFallback;
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object obtainCopy(Object dc, Object statusSurface) {
        try {
            int displayId = intField(dc, "mDisplayId");
            Object[] rec = COPIES.get(displayId);
            if (rec != null && rec[0] != null && rec[1] == statusSurface) {
                return rec[0];
            }
            if (rec != null && rec[0] != null) {
                // SystemUI 重启后原 surface 变了，旧复制体作废
                try {
                    Object tx = call(dc, "getPendingTransaction");
                    if (tx != null) call(tx, "remove", new Class<?>[]{
                            android.view.SurfaceControl.class}, rec[0]);
                    call(rec[0], "release");
                } catch (Throwable ignored) {
                }
                COPIES.remove(displayId);
            }
            Object mirror = createMirror(statusSurface);
            if (mirror == null) return null;
            COPIES.put(displayId, new Object[]{mirror, statusSurface});
            XLog.i("barfollow copy created display=" + displayId);
            return mirror;
        } catch (Throwable t) {
            sLastErr = "obtainCopy:" + t.getClass().getSimpleName();
            return null;
        }
    }

    @android.annotation.SuppressLint("BlockedPrivateApi")
    private static Object createMirror(Object src) {
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl", false, sCl);
            Method m = sc.getDeclaredMethod("mirrorSurface", sc);
            m.setAccessible(true);
            return m.invoke(null, src);
        } catch (Throwable t) {
            sLastErr = "mirror:" + t.getClass().getSimpleName();
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 收尾
    // ------------------------------------------------------------------

    private static void scheduleWatchdog() {
        MAIN.removeCallbacksAndMessages(null);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (sAttached) doRestore("watchdog");
            }
        }, 1500L);
    }

    /** 取 MIUI 状态栏控制器（BarFollowAnimationImpl.mStatusBarController） */
    private static Object statusBarController() {
        try {
            Class<?> stub = Class.forName("com.android.server.wm.BarFollowAnimationStub", false, sCl);
            Method get = stub.getDeclaredMethod("getInstance");
            get.setAccessible(true);
            Object impl = get.invoke(null);
            if (impl == null) return null;
            Object c = field(impl, "mStatusBarController");
            if (c != null) sLastInfo = "ctl=" + c.getClass().getSimpleName();
            return c;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 从 DisplayContent 取顶层 Task（change 链上没有 Task 时的兜底） */
    private static Object topTaskFromDisplay(Object dc) {
        if (dc == null) return null;
        for (String m : new String[]{"getFocusedRootTask", "getTopRootTask"}) {
            Object t = call(dc, m);
            if (t != null && t.getClass().getName().endsWith("Task")) return t;
            Object p = t;
            for (int i = 0; i < 6 && p != null; i++) {
                if (p.getClass().getName().endsWith("Task")) return p;
                Object pp = call(p, "getParent");
                if (pp == null) pp = field(p, "mParent");
                p = pp;
            }
        }
        try {
            Object area = call(dc, "getDefaultTaskDisplayArea");
            if (area != null) {
                Object t = call(area, "getTopRootTask");
                if (t != null && t.getClass().getName().endsWith("Task")) return t;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 从 TransitionInfo 里解析出目标 Task（供原生 reparent 使用） */
    private static Object findTargetTask(Object info) {
        try {
            Object changes = call(info, "getChanges");
            if (!(changes instanceof List)) return null;
            for (Object c : (List<?>) changes) {
                if (c == null) continue;
                Object modeObj = call(c, "getMode");
                int mode = modeObj instanceof Integer ? (Integer) modeObj : -1;
                Object n = call(c, "getContainer");
                for (int i = 0; i < 12 && n != null; i++) {
                    if (n.getClass().getName().endsWith("Task")) {
                        return n;
                    }
                    Object p = call(n, "getParent");
                    if (p == null) p = field(n, "mParent");
                    n = p;
                }
                if (mode == 1 || mode == 3) continue;
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    static void doRestore(String why) {
        Object dc = sDc;
        Object copy = sCopy;
        Object original = sOriginal;
        if (dc == null) return;
        sAttached = false;
        try {
            Object tx = call(dc, "getPendingTransaction");
            if (tx != null) {
                if (copy != null) {
                    // 复制体移出屏幕即可（保留下一次复用）
                    call(tx, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                            float.class, float.class}, copy, -10000f, -10000f);
                }
                if (original != null) {
                    call(tx, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                            float.class, float.class}, original, (float) sPosX, (float) sPosY);
                    call(tx, "setLayer", new Class<?>[]{android.view.SurfaceControl.class, int.class},
                            original, sLastLayer);
                    call(tx, "setAlpha", new Class<?>[]{android.view.SurfaceControl.class,
                            float.class}, original, 1f);
                }
            }
            sRestoreCount++;
            XLog.i("barfollow restore (" + why + ")");
            // WM 可能在同一帧写回位置，稍后再确认一次
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        Object d = sDc;
                        Object o = sOriginal;
                        if (d == null || o == null) return;
                        Object t = call(d, "getPendingTransaction");
                        if (t == null) return;
                        call(t, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                                float.class, float.class}, o, (float) sPosX, (float) sPosY);
                        call(t, "setAlpha", new Class<?>[]{android.view.SurfaceControl.class,
                                float.class}, o, 1f);
                    } catch (Throwable ignored) {
                    }
                }
            }, 120L);
        } catch (Throwable t) {
            sFailCount++;
            sLastErr = "restore:" + t.getClass().getSimpleName();
            XLog.e("barfollow restore", t);
        }
    }

    // ------------------------------------------------------------------
    // 反射工具
    // ------------------------------------------------------------------

    private static Object call(Object target, String name, Class<?>[] sig, Object... args) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(name, sig);
            return m.invoke(target, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object call(Object target, String name) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(name);
            return m.invoke(target);
        } catch (Throwable ignored) {
        }
        // 私有方法：往上找 declared 再放开访问权限
        try {
            Class<?> k = target.getClass();
            while (k != null) {
                try {
                    Method m = k.getDeclaredMethod(name);
                    m.setAccessible(true);
                    return m.invoke(target);
                } catch (NoSuchMethodException e) {
                    k = k.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object field(Object target, String name) {
        if (target == null) return null;
        try {
            Field f = null;
            Class<?> k = target.getClass();
            while (k != null && f == null) {
                try {
                    f = k.getDeclaredField(name);
                } catch (NoSuchFieldException e) {
                    k = k.getSuperclass();
                }
            }
            if (f == null) return null;
            f.setAccessible(true);
            return f.get(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int intField(Object target, String name) {
        Object v = field(target, name);
        return v instanceof Integer ? (Integer) v : -1;
    }

    private static int rectLeft(Object r) {
        return r instanceof android.graphics.Rect ? ((android.graphics.Rect) r).left : 0;
    }

    private static int rectTop(Object r) {
        return r instanceof android.graphics.Rect ? ((android.graphics.Rect) r).top : 0;
    }

    private static boolean enabled() {
        if (sCtx == null) return true;
        try {
            return Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_AF_ENABLED, 0) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 自检串 */
    static String summary() {
        return "bfHook=" + (sHooked ? 1 : 0)
                + " bfOn=" + (enabled() ? 1 : 0)
                + " bfAttached=" + (sAttached ? 1 : 0)
                + " bfStart=" + sStartCount
                + " bfRestore=" + sRestoreCount
                + " bfFail=" + sFailCount
                + " bfErr=" + sLastErr
                + " bfInfo=" + sLastInfo
                + " bfRecents=" + (sRecentsSkip ? 1 : 0)
                + " bfSbWin=" + (sStatusWindow != null ? 1 : 0)
                + " bfCap=" + sSbCapture
                + " bfTx=[" + sTxLog + "]";
    }
}
