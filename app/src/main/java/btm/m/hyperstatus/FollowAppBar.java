package btm.m.hyperstatus;

import android.content.Context;
import android.graphics.Color;
import android.os.Bundle;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.View;
import android.view.WindowManager;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 第二块状态栏窗口（SystemUI 侧）—— 复刻澎湃 3.0 的 {@code StatusBar1}。
 *
 * <h3>为什么需要它</h3>
 * 3.0 的状态栏跟随本体在 system_server：{@code MiuiStatusBarController} 把「桌面栏」reparent 到
 * 应用任务的 StatusBar 容器上，再在两块栏之间做 alpha/位移插值。
 * 它的前提是 WM 里同时存在两块状态栏窗口：
 *
 * <pre>
 *   DisplayPolicy.addWindowLw(WindowState win, LayoutParams attrs)
 *     type ∈ {2000, 2041} 且 title 最后一个字符决定槽位：
 *       "StatusBar"  (末位 'r') → mStatusBar[0]  桌面栏
 *       "StatusBar1" (末位 '1') → mStatusBar[1]  应用栏
 * </pre>
 *
 * OS4 的 SystemUI 只创建了 Home 那一块，所以 {@code getAppTaskBar()} 恒为 null，
 * {@code startStatusBarAnimation} 在 {@code isTaskBarReady()} 直接 return，整段原生跟随是死代码。
 *
 * <h3>做法</h3>
 * LayoutParams 不自己拼：直接问 Home 那块栏的 {@code StatusBarWindowControllerImpl}
 * 要 {@code getBarLayoutParamsForRotation(rotation)} 的成品（flags、insets source owner、
 * 旋转几何、cutout 策略、package、Binder token 全都是系统自己算好的），
 * 只改两处：{@code type = 2041} 和 {@code title = "StatusBar1"}。
 * 然后把 4 个旋转的 LP 写回隐藏字段 {@code paramsForRotation}，用 2041 的 WindowContext 挂上去。
 *
 * 窗口内容先放一个透明 View：WM 只按 type/title 分槽，不需要内容就能把槽位占上；
 * 真正的像素由 system_server 侧把状态栏镜像 SurfaceControl 挂进这块窗口来提供。
 */
final class FollowAppBar {

    /** 2041 = TYPE_MIUI_STATUS_BAR_APP（系统窗口，需要 uid 1000，本模块跑在 SystemUI 里满足）。 */
    private static final int TYPE_APP_BAR = 2041;
    private static final String TITLE = "StatusBar1";

    private static ClassLoader sCl;
    private static volatile Object sController;
    private static volatile boolean sCreated;
    private static volatile String sState = "-";

    private FollowAppBar() {
    }

    /** 在 SystemUI 里安装：等 Home 状态栏窗口 attach 完，再照它的 LP 造第二块。 */
    static void install(ClassLoader cl) {
        sCl = cl;
        Class<?> impl = XposedHelpers.findClassIfExists(
                "com.android.systemui.statusbar.window.StatusBarWindowControllerImpl", cl);
        if (impl == null) {
            sState = "no-impl";
            XLog.i("appbar: StatusBarWindowControllerImpl missing");
            return;
        }
        // 不同 ROM 上这个类的方法名不一致（本机没有 attach()），所以从构造函数直接抓实例
        try {
            XposedBridge.hookAllConstructors(impl, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    onController(param.thisObject, "ctor");
                }
            });
        } catch (Throwable t) {
            XLog.e("appbar ctor hook", t);
        }
        String[] names = {"attach", "apply", "refreshStatusBarHeight",
                "calculateStatusBarLocationsForAllRotations", "updateStatusBarHeight"};
        for (int i = 0; i < names.length; i++) {
            try {
                XposedBridge.hookAllMethods(impl, names[i], new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        onController(param.thisObject, "call");
                    }
                });
            } catch (Throwable t) {
                XLog.e("appbar hook " + names[i], t);
            }
        }
        XLog.i("appbar: hooks installed");
    }

    /** 拿到 controller 之后：延迟几次尝试建窗（太早的时候状态栏高度/状态还没算好）。 */
    private static void onController(Object controller, String from) {
        if (controller == null) return;
        sController = controller;
        if (sCreated || sRetrying) return;
        sRetrying = true;
        sState = "got:" + from;
        publish(null);
        new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(new Runnable() {
            int attempt = 0;

            @Override
            public void run() {
                if (sCreated) {
                    sRetrying = false;
                    return;
                }
                attempt++;
                try {
                    create();
                } catch (Throwable t) {
                    sState = "create:" + t.getClass().getSimpleName() + ":" + t.getMessage();
                    XLog.e("appbar create", t);
                }
                publish(null);
                if (!sCreated && attempt < 8) {
                    new android.os.Handler(android.os.Looper.getMainLooper())
                            .postDelayed(this, 1500L);
                } else {
                    sRetrying = false;
                }
            }
        }, 1200L);
    }

    private static volatile boolean sRetrying;
    private static volatile android.content.Context sWinCtx;
    private static volatile View sRoot;
    private static volatile WindowManager sWm;
    private static volatile WindowManager.LayoutParams sMainLp;

    /** 把建窗状态写进 Settings.Global，方便 adb 直接读（SystemUI 有 WRITE_SECURE_SETTINGS）。 */
    private static void publish(Throwable t) {
        android.content.Context ctx = sWinCtx;
        if (ctx == null) {
            Object c = sController;
            ctx = c == null ? null : (android.content.Context) getField(c, "mContext");
        }
        if (ctx == null) return;
        String msg = "made=" + (sCreated ? 1 : 0) + " retry=" + (sRetrying ? 1 : 0)
                + " apHits=" + sApHits + " apLast=" + sApLast
                + " state=" + sState + (t == null ? "" : " ex=" + t);
        try {
            android.provider.Settings.Global.putString(
                    ctx.getContentResolver(), "hidepill_appbar_diag", msg);
        } catch (Throwable ignored) {
        }
    }

    private static void create() {
        Object controller = sController;
        if (controller == null) {
            controller = fromDependency();
            if (controller != null) sController = controller;
        }
        if (controller == null) {
            sState = "no-controller";
            return;
        }
        Context base = (Context) getField(controller, "mContext");
        if (base == null) {
            sState = "no-context";
            return;
        }
        Display display = base.getDisplay();
        // 2041 的 WindowContext：token、资源主题、insets 归属都由它决定
        Context winCtx = createWindowContext(base, display, TYPE_APP_BAR);
        if (winCtx == null) {
            sState = "no-winctx";
            return;
        }
        int theme = winCtx.getResources().getIdentifier(
                "Theme.SystemUI", "style", "com.android.systemui");
        if (theme != 0) {
            try {
                winCtx.setTheme(theme);
            } catch (Throwable ignored) {
            }
        }
        sWinCtx = winCtx;
        WindowManager wm = (WindowManager) winCtx.getSystemService(Context.WINDOW_SERVICE);
        if (wm == null) {
            sState = "no-wm";
            return;
        }
        WindowManager.LayoutParams[] rotations = new WindowManager.LayoutParams[4];
        WindowManager.LayoutParams main = null;
        boolean nativeLp = true;
        for (int i = 0; i < 4; i++) {
            WindowManager.LayoutParams src = barParams(controller, i);
            if (src == null) {
                nativeLp = false;
                break;
            }
            // 系统返回的 LP 自己带 paramsForRotation，直接复用会触发
            // "Params cannot contain params recursively"：每份都做独立拷贝并清空嵌套字段
            rotations[i] = detach(src);
        }
        if (!nativeLp) {
            // 拿不到系统成品 LP 就手拼一份：type/title 是 WM 分槽的唯一依据，
            // 其余按状态栏窗口的常规配置给（透明、不可触摸、贴顶、全宽、状态栏高度）。
            int h = statusBarHeight(winCtx);
            for (int i = 0; i < 4; i++) {
                rotations[i] = handLp(winCtx, h);
            }
            sState = "handLp h=" + h;
            XLog.i("appbar: " + sState);
        }
        int rot = display.getRotation();
        // 主 LP 必须是独立实例，否则 rotations[] 里包含自己 → 自引用
        main = detach(rotations[rot >= 0 && rot < 4 ? rot : 0]);
        try {
            Field pf = WindowManager.LayoutParams.class.getField("paramsForRotation");
            pf.set(main, rotations);
        } catch (Throwable t) {
            XLog.e("appbar paramsForRotation", t);
        }
        WindowManager.LayoutParams lp = main;
        // 内容先留空（透明），像素由 system_server 挂镜像表面进来。
        // 调试键 hidepill_appbar_probe=1 时刷成纯红：用来判断这块栏在应用里有没有被显示出来。
        View root = new View(winCtx);
        boolean probe = false;
        try {
            probe = android.provider.Settings.Global.getInt(
                    winCtx.getContentResolver(), "hidepill_appbar_probe", 0) != 0;
        } catch (Throwable ignored) {
        }
        root.setBackgroundColor(probe ? 0xFFFF0000 : Color.TRANSPARENT);
        if (probe) sState = "probe-red";
        sRoot = root;
        sWm = wm;
        sMainLp = lp;
        try {
            wm.addView(root, lp);
            sCreated = true;
            sState = "added type=" + lp.type + " title=" + lp.getTitle()
                    + " alpha=" + lp.alpha;
            XLog.i("appbar: " + sState);
            publish(null);
            new android.os.Handler(android.os.Looper.getMainLooper()).postDelayed(
                    new Runnable() {
                        @Override
                        public void run() {
                            promote();
                        }
                    }, 2000L);
        } catch (Throwable t) {
            sState = "addView:" + t.getClass().getSimpleName() + ":" + t.getMessage();
            XLog.e("appbar addView", t);
            return;
        }
        // 让系统重新算一次栏位置/高度
        try {
            Method m = controller.getClass().getDeclaredMethod(
                    "calculateStatusBarLocationsForAllRotations");
            m.setAccessible(true);
            m.invoke(controller);
        } catch (Throwable ignored) {
        }
        XLog.i("appbar: ready " + sState);
    }

    /**
     * 把窗口 alpha 从 0 转正到 1。
     *
     * 建窗时先透明上线是为了避开 attach 瞬间的白块；转正之后「看不看得见」完全交给
     * 原生 MiuiStatusBarController 的容器 alpha 动画，这才是 3.0 的行为。
     */
    static void promote() {
        try {
            View root = sRoot;
            WindowManager wm = sWm;
            WindowManager.LayoutParams lp = sMainLp;
            if (root == null || wm == null || lp == null) return;
            WindowManager.LayoutParams copy = new WindowManager.LayoutParams();
            copy.copyFrom(lp);
            copy.alpha = 1f;
            java.lang.reflect.Field pf = WindowManager.LayoutParams.class
                    .getField("paramsForRotation");
            pf.set(copy, null);
            wm.updateViewLayout(root, copy);
            sMainLp = copy;
            sState = sState + " promoted";
            publish(null);
            XLog.i("appbar: promoted alpha=1");
        } catch (Throwable t) {
            sState = sState + " promote:" + t.getClass().getSimpleName();
            publish(t);
            XLog.e("appbar promote", t);
        }
    }

    /** 拷贝一份 LP 并清掉嵌套的 paramsForRotation（否则 WM 会报自引用）。 */
    private static WindowManager.LayoutParams detach(WindowManager.LayoutParams src) {
        WindowManager.LayoutParams copy = new WindowManager.LayoutParams();
        copy.copyFrom(src);
        try {
            Field pf = WindowManager.LayoutParams.class.getField("paramsForRotation");
            pf.set(copy, null);
        } catch (Throwable ignored) {
        }
        return copy;
    }

    /** 照 Home 栏的成品 LP 改两个字段（type / title），其余全部保留系统算好的值。 */
    private static WindowManager.LayoutParams barParams(Object controller, int rotation) {
        try {
            Method m = controller.getClass().getDeclaredMethod(
                    "getBarLayoutParamsForRotation", int.class);
            m.setAccessible(true);
            WindowManager.LayoutParams lp =
                    (WindowManager.LayoutParams) m.invoke(controller, rotation);
            if (lp == null) return null;
            lp.type = TYPE_APP_BAR;
            lp.setTitle(TITLE);
            // 先透明、不可触摸上线；native 会在动画里自己把 alpha 推上去
            lp.alpha = 0f;
            lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            return lp;
        } catch (Throwable t) {
            XLog.e("appbar barParams", t);
            return null;
        }
    }

    /** SystemUI 的 DI：Dependency.get(StatusBarWindowController.class)。 */
    private static Object fromDependency() {
        try {
            Class<?> dep = Class.forName("com.android.systemui.Dependency", false, sCl);
            Class<?> iface = Class.forName(
                    "com.android.systemui.statusbar.window.StatusBarWindowController", false, sCl);
            Method get = dep.getMethod("get", Class.class);
            return get.invoke(null, iface);
        } catch (Throwable t) {
            return null;
        }
    }

    private static int statusBarHeight(Context ctx) {
        int id = ctx.getResources().getIdentifier("status_bar_height", "dimen", "android");
        if (id > 0) {
            try {
                return ctx.getResources().getDimensionPixelSize(id);
            } catch (Throwable ignored) {
            }
        }
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        return (int) (28 * dm.density);
    }

    /** 手拼一份状态栏窗口 LP（系统成品 LP 拿不到时用）。 */
    private static WindowManager.LayoutParams handLp(Context ctx, int height) {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
        lp.type = TYPE_APP_BAR;
        lp.setTitle(TITLE);
        lp.width = WindowManager.LayoutParams.MATCH_PARENT;
        lp.height = height > 0 ? height : WindowManager.LayoutParams.MATCH_PARENT;
        lp.gravity = android.view.Gravity.TOP | android.view.Gravity.START;
        lp.format = android.graphics.PixelFormat.TRANSLUCENT;
        lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                | WindowManager.LayoutParams.FLAG_SPLIT_TOUCH;
        lp.alpha = 0f;
        try {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams
                    .LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        } catch (Throwable ignored) {
        }
        lp.packageName = "com.android.systemui";
        return lp;
    }

    private static Context createWindowContext(Context base, Display display, int type) {
        try {
            Method m = Context.class.getMethod("createWindowContext",
                    Display.class, int.class, Bundle.class);
            return (Context) m.invoke(base, display, type, null);
        } catch (Throwable t) {
            XLog.e("appbar createWindowContext", t);
            return null;
        }
    }

    private static Object getField(Object o, String name) {
        if (o == null) return null;
        try {
            Class<?> c = o.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    return f.get(o);
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static volatile int sApHits;
    private static volatile int sApLast = -1;

    /**
     * 在 SystemUI 里看外观回调有没有真的到达（以及带的是哪个 appearance）。
     * 只用于诊断：WM 下发的 appearance 若根本到不了 SystemUI，图标就不会变色。
     */
    static void hookAppearanceReceiver(ClassLoader cl, android.content.Context ctx) {
        String[] names = {
                "com.android.systemui.statusbar.phone.CentralSurfacesImpl",
                "com.android.systemui.statusbar.StatusBar",
                "com.android.systemui.statusbar.phone.StatusBar"
        };
        for (int i = 0; i < names.length; i++) {
            Class<?> c = XposedHelpers.findClassIfExists(names[i], cl);
            if (c == null) continue;
            try {
                XposedBridge.hookAllMethods(c, "onSystemBarAttributesChanged", new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object[] a = param.args;
                            if (a != null && a.length > 1 && a[1] instanceof Integer) {
                                sApLast = ((Integer) a[1]).intValue();
                                sApHits++;
                                publish(null);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                });
                XLog.i("appbar: appearance receiver hooked on " + names[i]);
            } catch (Throwable t) {
                XLog.e("appbar appearance hook " + names[i], t);
            }
        }
    }

    static String summary() {
        return "abOn=" + (sController != null ? 1 : 0)
                + " abMade=" + (sCreated ? 1 : 0)
                + " abState=" + sState;
    }
}
