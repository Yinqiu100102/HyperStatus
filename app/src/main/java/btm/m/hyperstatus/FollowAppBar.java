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
        // 3.0 里每块状态栏都有自己的 StatusBarWindowController；4.0 只有一个，
        // Home 控制器收到的 force/visibility/旋转/高度更新，第二块真实控制器也要收到。
        String[] forwards = {"apply", "calculateStatusBarLocationsForAllRotations",
                "refreshStatusBarHeight"};
        for (int i = 0; i < forwards.length; i++) {
            try {
                XposedBridge.hookAllMethods(impl, forwards[i], new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        forwardToReal(param.thisObject, param.method.getName(),
                                param.args);
                    }
                });
            } catch (Throwable t) {
                XLog.e("appbar forward " + forwards[i], t);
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
    private static volatile Object sRealController;
    private static volatile String sRealState = "-";
    private static volatile android.content.Context sWinCtx;
    private static volatile View sRoot;
    private static volatile WindowManager sWm;
    private static volatile WindowManager.LayoutParams sMainLp;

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
        sWinCtx = winCtx;
        try {
            android.provider.Settings.Global.putInt(
                    winCtx.getContentResolver(), "hidepill_appbar_real", 0);
        } catch (Throwable ignored) {
        }
        if (tryCreateReal(winCtx, wm, controller)) {
            sCreated = true;
            sState = "real second StatusBarWindowController";
            XLog.i("appbar: " + sState);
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
        View root = new View(winCtx);
        root.setBackgroundColor(Color.TRANSPARENT);
        sRoot = root;
        sWm = wm;
        sMainLp = lp;
        try {
            wm.addView(root, lp);
            sCreated = true;
            sState = "added type=" + lp.type + " title=" + lp.getTitle()
                    + " alpha=" + lp.alpha;
            XLog.i("appbar: " + sState);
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
     * 按 3.0 的 MultiStatusBarWindowController / StatusBarInitializer 结构，
     * 用 4.0 自己的 Dagger 工厂造第二块真正的状态栏窗口 + 真正的系统栏内容。
     *
     * <p>3.0 的 per-token 栈在 4.0 被删掉了，只留下按 display 的工厂；这里从
     * StatusBarWindowControllerStore 取出 4.0 的 controllerFactory 和
     * StatusBarInitializer 工厂，为同一个 display(0) 再造一份。失败时返回 false，
     * 调用方继续走旧的“空窗口 + system_server 镜像”兜底。
     */
    private static void forwardToReal(Object home, String method, Object[] args) {
        Object second = sRealController;
        if (second == null || home == null || home != sController) return;
        try {
            if ("apply".equals(method) && args != null && args.length > 0) {
                setField(second, "mCurrentState", args[0]);
            }
            call(second, method, args == null ? new Object[0] : args);
        } catch (Throwable ignored) {
        }
    }

    private static boolean tryCreateReal(Context winCtx, WindowManager wm,
                                         Object homeController) {
        Object second = null;
        Object view = null;
        Object initializer = null;
        Object config = null;
        Object listener = null;
        boolean added = false;
        boolean listenerAdded = false;
        try {
            Object store = dependency(
                    "com.android.systemui.statusbar.window.StatusBarWindowControllerStore");
            if (store == null) {
                sRealState = "no-store";
                return false;
            }
            Object factory = getField(store, "controllerFactory");
            config = getField(homeController, "mStatusBarConfigurationController");
            Object insets = getField(homeController, "mContentInsetsProvider");
            if (factory == null || config == null || insets == null) {
                sRealState = "no-factory";
                return false;
            }
            second = call(factory, "create", winCtx, wm, config, insets,
                    Integer.valueOf(0));
            if (second == null) {
                sRealState = "create-null";
                return false;
            }
            view = getField(second, "mStatusBarWindowView");
            if (!(view instanceof View)) {
                sRealState = "no-view";
                return false;
            }
            call(view, "setStatusBarConfigurationController", config);

            // 从 4.0 Dagger 组件里取出 same-display 的 initializer 工厂与依赖。
            Object outer = getField(factory, "this$0");
            Object component = getField(outer, "referenceSysUIComponentImpl");
            Object initStoreProvider = getField(component,
                    "multiDisplayStatusBarInitializerStoreProvider");
            Object initStore = call(initStoreProvider, "get");
            Object homeInit = call(initStore, "forDisplay", Integer.valueOf(0));
            if (homeInit == null) {
                sRealState = "no-home-init";
                return false;
            }
            Object initFactory = getField(initStore, "factory");
            Object rootFactory = getField(homeInit, "statusBarRootFactory");
            Object componentFactory = getField(homeInit, "componentFactory");
            Object repo = getField(homeInit, "statusBarModePerDisplayRepository");
            if (initFactory == null || rootFactory == null
                    || componentFactory == null || repo == null) {
                sRealState = "no-init-deps";
                return false;
            }
            initializer = call(initFactory, "create", Integer.valueOf(0), second,
                    repo, rootFactory, componentFactory);
            if (initializer == null) {
                sRealState = "init-null";
                return false;
            }

            // 3.0 的第二块栏是独立 StatusBarWindowController：LP 由控制器生成，
            // 只改 type/title（2041 / StatusBar1），保留系统给它的 insets/旋转配置。
            WindowManager.LayoutParams[] rotations =
                    new WindowManager.LayoutParams[4];
            for (int i = 0; i < 4; i++) {
                Object lpObj = call(second, "getBarLayoutParamsForRotation",
                        Integer.valueOf(i));
                if (!(lpObj instanceof WindowManager.LayoutParams)) {
                    sRealState = "no-lp";
                    return false;
                }
                WindowManager.LayoutParams lp =
                        (WindowManager.LayoutParams) lpObj;
                lp.type = TYPE_APP_BAR;
                lp.setTitle(TITLE);
                lp.alpha = 1f;
                // 内容由真正的 StatusBarWindowView/Compose 提供；不要抢触摸，
                // 下拉通知栏仍由 Home 那块状态栏窗口处理。
                lp.flags |= WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
                rotations[i] = lp;
            }
            int rot = winCtx.getDisplay().getRotation();
            WindowManager.LayoutParams main =
                    detach(rotations[rot >= 0 && rot < 4 ? rot : 0]);
            try {
                Field pf = WindowManager.LayoutParams.class.getField(
                        "paramsForRotation");
                pf.set(main, rotations);
            } catch (Throwable ignored) {
            }
            setField(second, "mLp", main);
            Object lpChanged = getField(second, "mLpChanged");
            if (lpChanged instanceof WindowManager.LayoutParams) {
                ((WindowManager.LayoutParams) lpChanged).copyFrom(main);
            }

            // 先启动系统自己的 StatusBarInitializer（Compose 内容 + HomeStatusBarComponent），
            // 再把真正的 StatusBarWindowView 交给 WindowManager。
            call(initializer, "start");
            wm.addView((View) view, main);
            added = true;
            setField(second, "mIsAttached", Boolean.TRUE);
            call(second, "refreshStatusBarHeight");
            call(second, "calculateStatusBarLocationsForAllRotations");
            call(second, "apply", getField(second, "mCurrentState"));
            listener = getField(second, "mConfigurationListener");
            if (listener != null) {
                call(config, "addCallback", listener);
                listenerAdded = true;
            }

            sRealController = second;
            sRoot = (View) view;
            sWm = wm;
            sMainLp = main;
            sRealState = "ok";
            try {
                android.provider.Settings.Global.putInt(
                        winCtx.getContentResolver(), "hidepill_appbar_real", 1);
            } catch (Throwable ignored) {
            }
            return true;
        } catch (Throwable t) {
            sRealState = "ex:" + t.getClass().getSimpleName() + ":"
                    + t.getMessage();
            try {
                if (listenerAdded && listener != null) {
                    call(config, "removeCallback", listener);
                }
                if (added && view != null) {
                    wm.removeView((View) view);
                }
            } catch (Throwable ignored) {
            }
            return false;
        }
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
            XLog.i("appbar: promoted alpha=1");
        } catch (Throwable t) {
            sState = sState + " promote:" + t.getClass().getSimpleName();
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
            // 3.0 里第二块状态栏就是个正常窗口：创建时 alpha 就是 1，显隐由 WM 侧
            // 容器 alpha（updateHomeBarAlpha / updateAppBarAlpha）决定。
            // 之前给 0f 再靠 promote() 转正，快速重建/开合时没人转正就会「应用上没有状态栏」。
            lp.alpha = 1f;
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
        lp.alpha = 1f;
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

    private static void setField(Object o, String name, Object value) {
        if (o == null) return;
        try {
            Class<?> c = o.getClass();
            while (c != null) {
                try {
                    Field f = c.getDeclaredField(name);
                    f.setAccessible(true);
                    f.set(o, value);
                    return;
                } catch (NoSuchFieldException e) {
                    c = c.getSuperclass();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Object dependency(String className) {
        try {
            Class<?> dep = Class.forName("com.android.systemui.Dependency", false, sCl);
            Class<?> iface = Class.forName(className, false, sCl);
            Method get = dep.getMethod("get", Class.class);
            return get.invoke(null, iface);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object call(Object o, String name, Object... args) {
        if (o == null) return null;
        int want = args == null ? 0 : args.length;
        try {
            Class<?> c = o.getClass();
            while (c != null) {
                Method[] ms = c.getDeclaredMethods();
                for (int i = 0; i < ms.length; i++) {
                    Method m = ms[i];
                    if (!m.getName().equals(name)) continue;
                    if (m.getParameterTypes().length != want) continue;
                    try {
                        m.setAccessible(true);
                        return m.invoke(o, args);
                    } catch (Throwable t) {
                        continue;
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

}
