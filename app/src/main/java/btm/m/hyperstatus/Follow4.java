package btm.m.hyperstatus;

import android.content.Context;
import android.provider.Settings;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 直接接管 4.0 里那些「和 3.0 同名同姓」的原生方法，按 3.0 的语义纠正它们的结论。
 *
 * <p>对照 4.0 源码已确认：4.0 的 {@code BarFollowAnimationImpl} / {@code MiuiStatusBarController} /
 * {@code MiuiNavigationBarController} 一个都没少（62 / 70 / 62 个方法），跟随也是它们在跑
 * （{@code updateAppBarAlpha}/{@code updateHomeBarAlpha} 各 2000+ 次）。</p>
 *
 * <p>所以不该像之前那样在外面另起一套镜像，而是照 3.0 的做法纠正原生的判定：</p>
 * <ul>
 *   <li>3.0 {@code MiuiNavigationBarController.showOrHideAppNavBar()}：<b>应用在前台时 home=1、app=1</b>，
 *       桌面那根靠 z 序被卡片盖住，不做淡出；</li>
 *   <li>3.0 {@code MiuiStatusBarController.updateAppBarAlpha()}：应用任务在前台时应用栏 alpha 必须是 1；</li>
 *   <li>两者都只在「不在过渡里」时纠正（{@code resetBarState} 的 inTransition 守卫同理）。</li>
 * </ul>
 */
final class Follow4 {

    private static final String IMPL = "com.android.server.wm.BarFollowAnimationImpl";
    private static final String CTL = "com.android.server.wm.MiuiStatusBarController";
    private static final String NAV = "com.android.server.wm.MiuiNavigationBarController";

    private static volatile boolean sInstalled;
    private static volatile Context sCtx;
    private static volatile ClassLoader sCl;

    private static volatile int sNavFix;
    private static volatile int sSbFix;
    private static volatile int sSkip;
    private static volatile int sFail;
    private static volatile String sErr = "-";

    private Follow4() {
    }

    static void install(ClassLoader cl, Context ctx) {
        if (sInstalled) return;
        sInstalled = true;
        sCl = cl;
        sCtx = ctx;
        // 只保留小横条 alpha 的 3.0 语义纠正；状态栏的快速开合由 FollowState 过滤 4.0 新增状态后交给 4.0 原生流程
        hookNav();
        XLog.i("Follow4 installed");
    }

    // ================================================================ 小横条

    /** 3.0：{@code showOrHideAppNavBar} 之后应用栏应该是 1；这里在 4.0 的同一批方法后面再断言一次。 */
    private static void hookNav() {
        Class<?> nav = XposedHelpers.findClassIfExists(NAV, sCl);
        if (nav == null) {
            sErr = "no-nav";
            return;
        }
        String[] after = new String[]{
                "showOrHideAppNavBar",
                "updateNavBarTaskSnapshot",
                "updateNavBarToCurrentApp",
                "updateNavBarAppOpen",
                "resetNavBarState",
                "showAllNavBar",
                // 4.0 里真正高频被调的是这几个；之前只挂 showOrHideAppNavBar，一次都没触发过
                "updateNavBarAlpha",
                "updateAppSurfaceAlpha",
                "showAppSurface",
                "showCurNavBar",
                "setNavBarState",
        };
        for (final String name : after) {
            try {
                XposedBridge.hookAllMethods(nav, name, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam p) {
                        // 小横条跟随是独立开关（状态栏跟随关掉不影响它）
                        if (!navEnabled()) return;
                        try {
                            assertNavAppBarVisible(name);
                        } catch (Throwable t) {
                            sFail++;
                            sErr = "nav:" + t.getClass().getSimpleName();
                        }
                    }
                });
            } catch (Throwable t) {
                // 4.0 没这个方法就跳过，不报错
            }
        }
    }

    /**
     * 把应用侧导航栏表面 alpha 拉回 1（不 reparent、不改位置，只 setAlpha + apply）。
     * 只在「应用在前台」且「不在过渡里」时做，等价 3.0 showOrHideAppNavBar 的 1/1 结论。
     */
    private static void assertNavAppBarVisible(String why) {
        if (!appOnTop() || inTransition()) {
            sSkip++;
            return;
        }
        Object ctl = instanceOf(NAV);
        if (ctl == null) return;
        Object appSurface = field(ctl, "mAppSurface");
        if (appSurface == null) {
            Object r = call(ctl, "calculateAppSurface");
            appSurface = r;
        }
        if (appSurface == null) return;
        Object txObj = field(ctl, "mNavBarT");
        Object tx = txObj != null ? txObj : newTx();
        if (tx == null) return;
        Float cur = (Float) call(ctl, "getCurrentFakeNavBarAlpha");
        float alpha = (cur != null && cur.floatValue() >= 0.99f) ? cur.floatValue() : 1f;
        call(tx, "setAlpha", appSurface, Float.valueOf(alpha));
        call(tx, "show", appSurface);
        call(tx, "apply");
        sNavFix++;
    }

    // ================================================================ 判定与工具

    /** 当前是不是「应用在前台」（不是桌面、不是最近任务）。 */
    private static boolean appOnTop() {
        Object task = currentFocusTask();
        if (task == null) return false;
        Object home = call(task, "isActivityTypeHomeOrRecents");
        return home instanceof Boolean && !((Boolean) home).booleanValue();
    }

    /** 当前焦点窗口所在的应用任务。 */
    private static Object currentFocusTask() {
        try {
            Object dc = displayContent();
            if (dc == null) return null;
            Object focus = field(dc, "mCurrentFocus");
            if (focus == null) return null;
            Object ar = call(focus, "getActivityRecord");
            if (ar == null) return null;
            return call(ar, "getTask");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 3.0 {@code resetBarState} 的守卫：还在过渡里就什么都别改。 */
    private static boolean inTransition() {
        try {
            Object dc = displayContent();
            Object top = dc == null ? null : call(dc, "getTopRootTask");
            Object r = top == null ? null : call(top, "inTransition");
            return r instanceof Boolean && ((Boolean) r).booleanValue();
        } catch (Throwable t) {
            return false;
        }
    }

    /** 从前台任务里反查 DisplayContent（避免依赖某个类的静态字段）。 */
    private static Object displayContent() {
        Object ctl = instanceOf(CTL);
        Object dc = field(ctl, "mDisplayContent");
        if (dc != null) return dc;
        Object nav = instanceOf(NAV);
        dc = field(nav, "mDisplayContent");
        return dc;
    }

    /** 拿某个单例的实例（3.0/4.0 都是 getInstance()）。 */
    private static Object instanceOf(String cls) {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(cls, sCl);
            if (c == null) return null;
            Method m = c.getDeclaredMethod("getInstance");
            m.setAccessible(true);
            return m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object newTx() {
        try {
            Class<?> tx = XposedHelpers.findClass("android.view.SurfaceControl$Transaction", sCl);
            return XposedHelpers.newInstance(tx);
        } catch (Throwable t) {
            return null;
        }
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

    /** 小横条跟随开关（与状态栏跟随分开）。 */
    private static boolean navEnabled() {
        try {
            Context ctx = sCtx;
            if (ctx == null) return false;
            return Settings.Global.getInt(ctx.getContentResolver(),
                    Config.KEY_NAV_FOLLOW, 0) != 0;
        } catch (Throwable t) {
            return false;
        }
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
        return "f4=" + (sInstalled ? 1 : 0)
                + " f4Nav=" + sNavFix
                + " f4Sb=" + sSbFix
                + " f4Skip=" + sSkip
                + " f4F=" + sFail
                + " f4Er=" + sErr;
    }
}
