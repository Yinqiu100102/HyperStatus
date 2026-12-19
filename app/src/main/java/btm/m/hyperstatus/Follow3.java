package btm.m.hyperstatus;

import android.content.Context;
import android.os.Handler;
import android.provider.Settings;

import java.lang.reflect.Method;
import java.util.Collection;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 把 OS4 原生 {@code BarFollowAnimationImpl} 里被改坏的几步按 3.0.4.0 的语义补回来。
 *
 * <p>用 Turbo 4 Pro 的 OS3.0.4.0.WOLCNXM 的 miui-services.jar 对照 4.0 字节码确认：
 * <ul>
 *   <li>3.0 {@code resetBarState} 在 {@code topRootTask.inTransition()} 时**不会**跳过
 *       状态栏 reset：它先把 {@code resetStatusBarState(...)} post 到 handler，之后才单独判断
 *       inTransition 来跳过导航栏 reset。4.0 把 inTransition 判断挪到了最前面并直接 return，
 *       快速连续开合应用时上一段过渡还没结束，状态栏的 reset 就被丢掉，应用侧第二块状态栏
 *       的 alpha 留在 0 → 应用上没有状态栏。</li>
 *   <li>3.0 {@code updateBarState} 的 state 0/1 只判断 {@code !hasSystemWindows()}，
 *       4.0 额外要求 {@code homeTaskOnTop}。快速切应用/回桌面时这个标志可能还没更新，
 *       4.0 就跳过 {@code updateStatusBarToHome/ToRecents}，栏的 alpha 不会切回正确一侧。</li>
 *   <li>3.0 {@code shouldHandleStatusBarAnimation} 没有 {@code mFullGestureProcessing}
 *       这套额外门控；4.0 在状态 0/1/3/12 上会把它置 true 并改变后续 startBarAnimation 的路径。</li>
 * </ul>
 *
 * <p>这里只在状态栏跟随开启时补 3.0 的行为，不新增任何“自己写”的显隐/配色逻辑。</p>
 */
final class Follow3 {

    private static final String IMPL = "com.android.server.wm.BarFollowAnimationImpl";

    private static volatile boolean sInstalled;
    private static volatile Context sCtx;
    private static volatile ClassLoader sCl;
    private static volatile int sResetEmu;
    private static volatile int sStateEmu;
    private static volatile int sShouldFix;
    private static volatile int sReparentFix;
    private static volatile int sTopTaskFix;
    private static volatile int sFail;
    private static volatile String sErr = "-";
    /** updateBarState 入口处 4.0 计算出的 homeTaskOnTop（用于判断它是否跳过了 3.0 的动作）。 */
    private static final ThreadLocal<Boolean> sHomeAtUpdate = new ThreadLocal<>();

    private Follow3() {
    }

    static void install(ClassLoader cl, Context ctx) {
        if (sInstalled) return;
        sInstalled = true;
        sCl = cl;
        sCtx = ctx;
        hookResetBarState();
        // vc170 回退：不启用 updateBarState 的 3.0 覆盖，保留 4.0 homeTaskonTop 门控
        hookShouldHandle();
        hookShouldNeedReparent();
        hookTaskAppeared();
        XLog.i("Follow3 installed");
    }

    // ================================================================ resetBarState

    private static void hookResetBarState() {
        Class<?> impl = XposedHelpers.findClassIfExists(IMPL, sCl);
        if (impl == null) {
            sErr = "no-impl";
            return;
        }
        try {
            Class<?> tr = XposedHelpers.findClass("com.android.server.wm.Transition", sCl);
            Method m = impl.getDeclaredMethod("resetBarState", tr);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!enabled()) return;
                    try {
                        emulateResetIf40Skipped(p.thisObject, p.args != null && p.args.length > 0
                                ? p.args[0] : null);
                    } catch (Throwable t) {
                        sFail++;
                        sErr = "reset:" + t.getClass().getSimpleName();
                    }
                }
            });
        } catch (Throwable t) {
            sErr = "hookReset:" + t.getClass().getSimpleName();
        }
    }

    /**
     * 4.0 在下面两种情况下会跳过它自己的状态栏 reset（3.0 不会）：
     * 1. 默认屏 topRootTask 还在过渡中；
     * 2. focus 是外置 home 组件且 type=6、只有一个 change。
     */
    private static void emulateResetIf40Skipped(Object self, Object transition) {
        if (transition == null) return;
        if (boolField(self, "mForceBlack") || boolField(self, "mIsSuperSavePowerMode")
                || boolCall(self, "isFlipFolded") || boolCall(self, "hasSystemWindows")) {
            return;
        }
        Object wm = field(self, "mWmService");
        Object root = wm == null ? null : field(wm, "mRoot");
        Object def = root == null ? null : call(root, "getDefaultDisplay");
        Object dc = def == null ? null : field(def, "mDisplayContent");
        if (dc == null) return;
        Object topTask = call(dc, "getTopRootTask");
        boolean skipped = topTask != null && boolCall(topTask, "inTransition");
        if (!skipped) {
            Object focus = field(dc, "mCurrentFocus");
            Object info = transitionInfo(transition);
            if (focus != null && info != null) {
                Object ar = call(focus, "getActivityRecord");
                if (ar != null) {
                    try {
                        Class<?> utils = XposedHelpers.findClassIfExists(
                                "com.android.server.wm.BarFollowAnimationUtils", sCl);
                        Object homeExt = utils == null ? null : XposedHelpers.callStaticMethod(
                                utils, "isHomeExternalComponent", ar, field(self, "mContext"));
                        int type = intOf(call(info, "getType"));
                        Object changes = call(info, "getChanges");
                        int n = changes instanceof Collection
                                ? ((Collection<?>) changes).size() : -1;
                        if (homeExt instanceof Boolean && ((Boolean) homeExt).booleanValue()
                                && type == 6 && n == 1) {
                            skipped = true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        if (!skipped) return;

        Object ctl = field(self, "mStatusBarController");
        Object handlerObj = field(self, "mHandler");
        Object info = transitionInfo(transition);
        if (ctl == null || !(handlerObj instanceof Handler) || info == null) return;
        try {
            Object openEx = call(ctl, "isOpenExcludeFromRecentsTask", info);
            if (openEx instanceof Boolean && ((Boolean) openEx).booleanValue()) return;
            final Object ctlF = ctl;
            final Object trF = transition;
            final boolean hasTopFull = boolCall(ctl, "hasTopFullAndVisibleTask");
            final boolean hasTopHome = boolCall(ctl, "homeTaskonTop");
            ((Handler) handlerObj).post(new Runnable() {
                @Override
                public void run() {
                    try {
                        XposedHelpers.callMethod(ctlF, "resetStatusBarState",
                                trF, Boolean.valueOf(hasTopFull), Boolean.valueOf(hasTopHome));
                        sResetEmu++;
                        FollowNative.event("f3R");
                    } catch (Throwable t) {
                        sFail++;
                        sErr = "resetRun:" + t.getClass().getSimpleName();
                    }
                }
            });
        } catch (Throwable t) {
            sErr = "resetPrep:" + t.getClass().getSimpleName();
        }
    }

    // ================================================================ updateBarState

    private static void hookUpdateBarState() {
        Class<?> impl = XposedHelpers.findClassIfExists(IMPL, sCl);
        if (impl == null) return;
        try {
            Class<?> infoCls = XposedHelpers.findClass("android.window.TransitionInfo", sCl);
            Method m = impl.getDeclaredMethod("updateBarState", infoCls, int.class);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    sHomeAtUpdate.remove();
                    if (!enabled()) return;
                    try {
                        Object info = p.args[0];
                        int state = ((Integer) p.args[1]).intValue();
                        if (state != 0 && state != 1) return;
                        if (boolCall(p.thisObject, "isSeamlessAnimation", info)
                                || boolCall(p.thisObject, "disableBarFollowAnimation", info)
                                || boolField(p.thisObject, "mIsSuperSavePowerMode")) {
                            return;
                        }
                        Object ctl = field(p.thisObject, "mStatusBarController");
                        if (ctl == null) return;
                        sHomeAtUpdate.set(Boolean.valueOf(boolCall(ctl, "homeTaskonTop")));
                    } catch (Throwable t) {
                        sFail++;
                        sErr = "stateB:" + t.getClass().getSimpleName();
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    Boolean home = sHomeAtUpdate.get();
                    sHomeAtUpdate.remove();
                    if (!enabled() || home == null || home.booleanValue()) return;
                    try {
                        int state = ((Integer) p.args[1]).intValue();
                        Object ctl = field(p.thisObject, "mStatusBarController");
                        Object handlerObj = field(p.thisObject, "mHandler");
                        if (ctl == null || !(handlerObj instanceof Handler)) return;
                        if (boolCall(p.thisObject, "hasSystemWindows")) return;
                        final Object ctlF = ctl;
                        final int st = state;
                        ((Handler) handlerObj).post(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    if (st == 1) {
                                        XposedHelpers.callMethod(ctlF, "updateStatusBarToHome");
                                    } else {
                                        XposedHelpers.callMethod(ctlF, "updateStatusBarToRecents");
                                    }
                                    sStateEmu++;
                                    FollowNative.event("f3S" + st);
                                } catch (Throwable t) {
                                    sFail++;
                                    sErr = "stateRun:" + t.getClass().getSimpleName();
                                }
                            }
                        });
                    } catch (Throwable t) {
                        sFail++;
                        sErr = "stateA:" + t.getClass().getSimpleName();
                    }
                }
            });
        } catch (Throwable t) {
            sErr = "hookState:" + t.getClass().getSimpleName();
        }
    }

    // ================================================================ shouldHandleStatusBarAnimation

    private static void hookShouldHandle() {
        Class<?> impl = XposedHelpers.findClassIfExists(IMPL, sCl);
        if (impl == null) return;
        try {
            Class<?> task = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.Task", sCl);
            Class<?> ctlCls = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.MiuiStatusBarController", sCl);
            if (task == null || ctlCls == null) return;
            Method m = impl.getDeclaredMethod("shouldHandleStatusBarAnimation",
                    int.class, task, task, ctlCls);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!enabled()) return;
                    try {
                        Object[] a = p.args;
                        int state = ((Integer) a[0]).intValue();
                        Object cur = a[1];
                        Object assoc = a[2];
                        Object ctl = a[3];
                        boolean ok = state != -1 && state != 6 && cur != null && assoc != null
                                && intOf(field(cur, "mTaskId")) == intOf(field(assoc, "mTaskId"))
                                && intOf(call(cur, "getWindowingMode"))
                                == intOf(call(assoc, "getWindowingMode"))
                                && boolField(ctl, "mAssociatedTaskisVisible")
                                && !boolField(ctl, "mHomeTaskisVisible");
                        p.setResult(Boolean.valueOf(ok));
                        sShouldFix++;
                    } catch (Throwable t) {
                        sFail++;
                        sErr = "should:" + t.getClass().getSimpleName();
                    }
                }
            });
        } catch (Throwable t) {
            sErr = "hookShould:" + t.getClass().getSimpleName();
        }
    }

    // ================================================================ shouldNeedReparentToTopAppTask

    /**
     * 3.0：已有关联任务但目标是另一个全屏可见应用任务时，只要当前任务全屏可见就 reparent；
     * 4.0 多加了 {@code mCurrentTaskIsTop} 条件。快速开合时该标志可能还是 false，
     * 于是 4.0 不把应用栏 reparent 到应用任务，应用上自然看不到第二块状态栏。
     */
    private static void hookShouldNeedReparent() {
        Class<?> ctlCls = XposedHelpers.findClassIfExists(
                "com.android.server.wm.MiuiStatusBarController", sCl);
        if (ctlCls == null) return;
        try {
            Method m = ctlCls.getDeclaredMethod("shouldNeedReparentToTopAppTask");
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!enabled()) return;
                    try {
                        boolean rep = shouldNeedReparent3(p.thisObject);
                        p.setResult(Boolean.valueOf(rep));
                        sReparentFix++;
                        if (rep) FollowNative.event("f3P");
                    } catch (Throwable t) {
                        sFail++;
                        sErr = "rep:" + t.getClass().getSimpleName();
                    }
                }
            });
        } catch (Throwable t) {
            sErr = "hookRep:" + t.getClass().getSimpleName();
        }
    }

    private static boolean shouldNeedReparent3(Object ctl) {
        Object cur = field(ctl, "mCurrentTopTask");
        if (cur == null || !boolCall(cur, "isOnHomeDisplay")) return false;
        boolean curFullVisible = intOf(call(cur, "getWindowingMode")) == 1
                && boolField(ctl, "mCurrentTopTaskisVisible");
        Object assoc = field(ctl, "mAssociatedTask");
        if (assoc != null) {
            boolean assocOnHome = boolCall(assoc, "isOnHomeDisplay");
            boolean different = cur != assoc;
            boolean assocNotFullOrInvisible =
                    !(intOf(call(assoc, "getWindowingMode")) == 1
                            && boolField(ctl, "mAssociatedTaskisVisible"));
            if (assocOnHome && different) {
                return assocNotFullOrInvisible || curFullVisible;
            }
            return false;
        }
        return curFullVisible;
    }

    // ================================================================ onTaskAppearedForCaptionBar

    /**
     * 3.0 在 onTaskAppearedForCaptionBar 里只要任务类型是应用、全屏就写入
     * {@code mCurrentTopTask}；4.0 多加 {@code task.shouldBeVisible(null)} 判断。
     * 快速开合时任务还没标记可见，4.0 就不更新当前任务，后续 checkBarAlpha 认错目标。
     */
    private static void hookTaskAppeared() {
        Class<?> impl = XposedHelpers.findClassIfExists(IMPL, sCl);
        Class<?> taskCls = XposedHelpers.findClassIfExists(
                "com.android.server.wm.Task", sCl);
        if (impl == null || taskCls == null) return;
        try {
            Method m = impl.getDeclaredMethod("onTaskAppearedForCaptionBar", taskCls);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam p) {
                    if (!enabled()) return;
                    try {
                        Object task = p.args != null && p.args.length > 0 ? p.args[0] : null;
                        if (task == null || !boolCall(task, "isOnHomeDisplay")) return;
                        Object ctl = field(p.thisObject, "mStatusBarController");
                        if (ctl == null) return;
                        int type = intOf(call(task, "getActivityType"));
                        int wm = intOf(call(task, "getWindowingMode"));
                        if (type == 1 && wm == 1) {
                            setField(ctl, "mCurrentTopTask", task);
                            sTopTaskFix++;
                            FollowNative.event("f3T");
                        } else if (type == 2 && wm == 1) {
                            setField(ctl, "mHomeTask", task);
                        }
                    } catch (Throwable t) {
                        sFail++;
                        sErr = "appear:" + t.getClass().getSimpleName();
                    }
                }
            });
        } catch (Throwable t) {
            sErr = "hookAppear:" + t.getClass().getSimpleName();
        }
    }

    // ================================================================ 工具

    private static Object transitionInfo(Object transition) {
        Object logger = field(transition, "mLogger");
        return logger == null ? null : field(logger, "mInfo");
    }

    private static boolean enabled() {
        try {
            Context ctx = sCtx;
            if (ctx == null) return false;
            return Settings.Global.getInt(ctx.getContentResolver(), Config.KEY_FOLLOW, 0) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean boolField(Object o, String name) {
        Object v = field(o, name);
        return v instanceof Boolean && ((Boolean) v).booleanValue();
    }

    private static boolean boolCall(Object o, String name, Object... args) {
        Object v = call(o, name, args);
        return v instanceof Boolean && ((Boolean) v).booleanValue();
    }

    private static int intOf(Object v) {
        return v instanceof Integer ? ((Integer) v).intValue() : -1;
    }

    private static Object field(Object o, String name) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(o);
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return null;
            }
        }
        return null;
    }

    private static void setField(Object o, String name, Object value) {
        if (o == null) return;
        Class<?> c = o.getClass();
        while (c != null) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                f.set(o, value);
                return;
            } catch (NoSuchFieldException e) {
                c = c.getSuperclass();
            } catch (Throwable t) {
                return;
            }
        }
    }

    private static Object call(Object o, String name, Object... args) {
        if (o == null) return null;
        Class<?> c = o.getClass();
        while (c != null) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name)) continue;
                if (m.getParameterTypes().length != args.length) continue;
                try {
                    m.setAccessible(true);
                    return m.invoke(o, args);
                } catch (Throwable t) {
                    return null;
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }

    static String summary() {
        return "f3=" + (sInstalled ? 1 : 0)
                + " f3R=" + sResetEmu
                + " f3S=" + sStateEmu
                + " f3H=" + sShouldFix
                + " f3Rp=" + sReparentFix
                + " f3Tk=" + sTopTaskFix
                + " f3F=" + sFail
                + " f3Er=" + sErr;
    }
}
