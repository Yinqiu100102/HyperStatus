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
 * 状态栏跟随应用动画 —— 直接复刻澎湃 3.0 的服务端实现。
 *
 * 3.0 的做法（反编译 miui-services.jar 的 MiuiStatusBarController 得出）：
 *   Transition#handleLegacyRecentsStartBehavior(DisplayContent, TransitionInfo)
 *     → BarFollowAnimationImpl → MiuiStatusBarController.startStatusBarAnimation(info, cb)
 *     → reparentStausBarToAppTask(task)   把「home 状态栏」reparent 到
 *                                          Task.getStatusBarParent()，由 WM 窗口动画带着走
 *     → animateStatusBarTo(homeAlpha, appAlpha, ...)  双状态栏之间做 alpha 插值
 *
 * 本机（OS4）的关键事实：
 *   - BarFollowAnimationImpl / MiuiStatusBarController 都在，且已初始化；
 *   - animateStatusBarTo 第一条指令就是 BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED()，
 *     为 false 时直接 return —— OS4 只有一块状态栏，双栏插值走不通；
 *   - reparentStausBarToAppTask 不在门控里，是可以真正生效的那一段。
 *
 * 所以这里走的是 3.0 真正生效的那一段：把状态栏 reparent 到应用任务容器上，
 * 让 WM 的窗口动画带着它动；收尾时挂回。
 */
public final class FollowNative {

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static ClassLoader sCl;
    private static android.content.Context sCtx;
    private static boolean sHooked;

    private static volatile int sStart;
    private static volatile int sRestore;
    private static volatile int sFail;
    private static volatile String sLastErr = "-";
    private static volatile String sGate = "-";
    private static volatile String sLastInfo = "-";
    private static volatile Object sHomeTask;
    private static volatile boolean sActive;

    private FollowNative() {
    }

    static void start(ClassLoader cl, android.content.Context ctx) {
        sCl = cl;
        sCtx = ctx != null ? ctx : currentApp();
        if (sHooked) return;
        try {
            Class<?> tr = XposedHelpers.findClassIfExists("com.android.server.wm.Transition", cl);
            Class<?> dc = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.DisplayContent", cl);
            Class<?> ti = XposedHelpers.findClassIfExists("android.window.TransitionInfo", cl);
            if (tr == null || dc == null || ti == null) {
                sLastErr = "class-missing";
                return;
            }
            try {
                Method m = tr.getDeclaredMethod("handleLegacyRecentsStartBehavior", dc, ti);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            if (param.args != null && param.args.length >= 2) {
                                onStart(param.thisObject, param.args[0], param.args[1]);
                            }
                        } catch (Throwable t) {
                            sFail++;
                            sLastErr = "start:" + t.getClass().getSimpleName();
                        }
                    }
                });
            } catch (Throwable t) {
                sLastErr = "no-attach:" + t.getClass().getSimpleName();
            }
            try {
                Method r = tr.getDeclaredMethod("legacyRestoreNavigationBarFromApp");
                XposedBridge.hookMethod(r, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            onRestore("legacyRestore");
                        } catch (Throwable t) {
                            sFail++;
                            sLastErr = "restore:" + t.getClass().getSimpleName();
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
            sHooked = true;
            probeGates();
            startDiagLoop();
            XLog.i("follow-native hooked=" + sHooked + " gate=" + sGate);
        } catch (Throwable t) {
            sLastErr = "hook:" + t.getClass().getSimpleName();
            XLog.e("follow-native hook", t);
        }
    }

    private static android.content.Context currentApp() {
        try {
            return android.app.AndroidAppHelper.currentApplication();
        } catch (Throwable t) {
            return null;
        }
    }

    /** 读出 3.0 那两个门控，确认本机是否具备双状态栏能力 */
    private static void probeGates() {
        try {
            Class<?> u = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.BarFollowAnimationUtils", sCl);
            if (u == null) {
                sGate = "utils-missing";
                return;
            }
            Object multi = callStatic(u, "MULTIS_STATUSBAR_ENABLED");
            Object disable = staticField(u, "disableMultiBars");
            Object beyond = staticField(u, "isBeyondNormalLevel");
            Object level = staticField(u, "computilityLevel");
            sGate = "multi=" + multi + " noMulti=" + disable
                    + " beyond=" + beyond + " lvl=" + level;
            XLog.i("follow-native gate: " + sGate);
        } catch (Throwable t) {
            sGate = "gate-err:" + t.getClass().getSimpleName();
        }
    }

    private static void onStart(Object transition, Object dc, Object info) {
        if (!enabled()) {
            if (sActive) onRestore("disabled");
            return;
        }
        // 最近任务：应用会被裁进卡片，状态栏不能跟进去
        int recentsId = intField(transition, "mRecentsDisplayId");
        if (recentsId >= 0) {
            if (sActive) onRestore("recents");
            sLastInfo = "skip recents(" + recentsId + ")";
            return;
        }
        Object controller = statusBarController();
        if (controller == null) {
            sLastErr = "no-controller";
            return;
        }
        Object task = findTargetTask(info);
        if (task == null) task = topTaskFromDisplay(dc);
        if (task == null) {
            sLastErr = "no-task";
            return;
        }
        if (sHomeTask == null) sHomeTask = topTaskFromDisplay(dc);
        try {
            Class<?> taskCls = XposedHelpers.findClassIfExists("com.android.server.wm.Task", sCl);
            if (taskCls == null) {
                sLastErr = "no-task-class";
                return;
            }
            // ★ 3.0 真正生效的那一句
            invoke(controller, "reparentStausBarToAppTask", new Class<?>[]{taskCls}, task);
            sActive = true;
            sStart++;
            sLastErr = "-";
            sLastInfo = "reparent -> " + task.getClass().getSimpleName();
            XLog.i("follow-native reparent task ok (" + sStart + ")");
            scheduleWatchdog();
        } catch (Throwable t) {
            sFail++;
            sLastErr = "reparent:" + t.getClass().getSimpleName();
            XLog.e("follow-native reparent", t);
        }
    }

    private static void scheduleWatchdog() {
        MAIN.removeCallbacksAndMessages(null);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (sActive) onRestore("watchdog");
            }
        }, 1800L);
    }

    private static void onRestore(String why) {
        if (!sActive) return;
        sActive = false;
        Object controller = statusBarController();
        if (controller == null) {
            sFail++;
            sLastErr = "restore-no-controller";
            return;
        }
        try {
            // 挂回桌面任务（3.0 收尾同样是 reparent 回去）
            Object home = sHomeTask != null ? sHomeTask : topTaskFromDisplay(null);
            Class<?> taskCls = XposedHelpers.findClassIfExists("com.android.server.wm.Task", sCl);
            if (taskCls != null && home != null) {
                invoke(controller, "reparentStausBarToAppTask",
                        new Class<?>[]{taskCls}, home);
            }
            // 再让控制器刷新一次可见性/alpha（若门控为 false 它自己会直接 return）
            try {
                invoke(controller, "updateStatusBarAppOpen", new Class<?>[]{});
            } catch (Throwable ignored) {
            }
            sRestore++;
            XLog.i("follow-native restore (" + why + ")");
        } catch (Throwable t) {
            sFail++;
            sLastErr = "restore:" + t.getClass().getSimpleName();
        }
    }

    // ---------- 取对象 ----------

    private static Object statusBarController() {
        try {
            Class<?> stub = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.BarFollowAnimationStub", sCl);
            if (stub == null) return null;
            Object impl = callStatic(stub, "getInstance");
            if (impl == null) return null;
            return field(impl, "mStatusBarController");
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object findTargetTask(Object info) {
        try {
            Object changes = call(info, "getChanges");
            if (!(changes instanceof List)) return null;
            for (Object c : (List<?>) changes) {
                if (c == null) continue;
                Object n = call(c, "getContainer");
                for (int i = 0; i < 12 && n != null; i++) {
                    if (n.getClass().getName().endsWith("Task")) return n;
                    Object p = call(n, "getParent");
                    if (p == null) p = field(n, "mParent");
                    n = p;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object topTaskFromDisplay(Object dc) {
        Object d = dc;
        if (d == null) {
            // 没有 dc 时从 WMS 根节点找主显示
            try {
                Class<?> wms = XposedHelpers.findClassIfExists(
                        "com.android.server.wm.WindowManagerService", sCl);
                d = null;
                if (wms != null) {
                    Object svc = XposedHelpers.callStaticMethod(wms, "getInstance");
                    Object root = svc == null ? null : field(svc, "mRoot");
                    d = root == null ? null : call(root, "getTopDisplayContent");
                    if (d == null) d = field(root, "mDisplayContents");
                }
            } catch (Throwable ignored) {
            }
        }
        if (d == null) return null;
        for (String m : new String[]{"getFocusedRootTask", "getTopRootTask"}) {
            Object t = call(d, m);
            if (t != null && t.getClass().getName().endsWith("Task")) return t;
        }
        try {
            Object area = call(d, "getDefaultTaskDisplayArea");
            if (area != null) {
                Object t = call(area, "getTopRootTask");
                if (t != null && t.getClass().getName().endsWith("Task")) return t;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ---------- 反射 ----------

    private static Object invoke(Object target, String name, Class<?>[] sig, Object... args) {
        if (target == null) return null;
        try {
            Method m = null;
            Class<?> k = target.getClass();
            while (k != null && m == null) {
                try {
                    m = k.getDeclaredMethod(name, sig);
                } catch (NoSuchMethodException e) {
                    k = k.getSuperclass();
                }
            }
            if (m == null) return null;
            m.setAccessible(true);
            return m.invoke(target, args);
        } catch (Throwable t) {
            Throwable c = t.getCause() != null ? t.getCause() : t;
            sLastErr = name + ":" + c.getClass().getSimpleName();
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

    private static Object callStatic(Class<?> k, String name) {
        try {
            Method m = k.getDeclaredMethod(name);
            m.setAccessible(true);
            return m.invoke(null);
        } catch (Throwable t) {
            try {
                Method m = k.getMethod(name);
                m.setAccessible(true);
                return m.invoke(null);
            } catch (Throwable t2) {
                return null;
            }
        }
    }

    private static Object field(Object target, String name) {
        if (target == null) return null;
        try {
            Class<?> k = target.getClass();
            while (k != null) {
                try {
                    Field f = k.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(target);
                } catch (NoSuchFieldException e) {
                    k = k.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object staticField(Class<?> c, String name) {
        try {
            Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int intField(Object target, String name) {
        Object v = field(target, name);
        return v instanceof Integer ? (Integer) v : -1;
    }

    private static boolean enabled() {
        if (sCtx == null) return true;
        try {
            return Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_FOLLOW, 0) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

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
            Settings.Global.putString(sCtx.getContentResolver(), Config.KEY_FOLLOW_DIAG,
                    summary());
        } catch (Throwable ignored) {
        }
    }

    static String summary() {
        return "fnHook=" + (sHooked ? 1 : 0)
                + " fnOn=" + (enabled() ? 1 : 0)
                + " fnAct=" + (sActive ? 1 : 0)
                + " fnStart=" + sStart
                + " fnRestore=" + sRestore
                + " fnFail=" + sFail
                + " fnErr=" + sLastErr
                + " fnInfo=" + sLastInfo
                + " fnGate=" + sGate;
    }
}
