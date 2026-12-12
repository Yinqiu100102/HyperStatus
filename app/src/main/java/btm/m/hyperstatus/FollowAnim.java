package btm.m.hyperstatus;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.view.ViewParent;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 状态栏跟随应用卡片动画。
 *
 * 3.0.306 的真实现（反编译 MiuiSystemUI.apk 17.03.260226.r 得到）：
 *   StatusBarTransitionAnimatorController implements ActivityTransitionAnimator$Controller
 *     getOpeningWindowSyncView() → NotificationShadeWindowControllerImpl.mWindowRootView
 *     onTransitionAnimationProgress(TransitionAnimator$State, F linear, F progress)
 *     图标淡入用 getProgressInternal(progress, linear, 100f, 400f) + 82ms 延迟
 *
 * 4.0 把这条链拆了，且类名不可预知。所以这里**不按类名猜**，按「类里声明了哪个方法」认：
 *   - 任何 com.android.systemui / com.miui.systemui 下的类，只要自己声明了
 *     onTransitionAnimationProgress / onTransitionAnimationStart / getOpeningWindowSyncView
 *     之一，就当动画控制器挂上；
 *   - 再挂 AOSP 稳定类 TransitionAnimator$State 的构造器，作为「每帧矩形」的备用来源；
 *   - 两条通道谁先来用谁：progress 通道在，就一直用 progress；没有的话，
 *     用「切应用后 CORRELATE_MS 内的 State」当帧，避免把下拉面板等动画误当应用启动。
 *
 * 自检串把每一层都拆开写（start/prog/state/rect/frames/hooks），哪层是 0 一眼能看出来。
 */
public final class FollowAnim {

    /** 3.0.306 实测类；4.0 就算改名也不影响下面按方法名扫 */
    private static final String CLS_ANIM_CONTROLLER =
            "com.android.systemui.statusbar.phone.StatusBarTransitionAnimatorController";
    private static final String CLS_SHADE_WINDOW_CTRL =
            "com.android.systemui.shade.NotificationShadeWindowControllerImpl";

    /** 认定「这是动画控制器」的方法名（声明在类自己身上才算） */
    private static final String[] ANCHOR_METHODS = {
            "onTransitionAnimationProgress",
            "onTransitionAnimationStart",
            "onTransitionAnimationEnd",
            "onTransitionAnimationCancelled",
            "getOpeningWindowSyncView",
    };

    /** 每帧矩形的备用来源：AOSP 的 State 数据类，跨版本名字最稳 */
    private static final String[] STATE_CLASSES = {
            "com.android.systemui.animation.TransitionAnimator$State",
            "com.android.systemui.animation.LaunchAnimator$State",
    };

    /**
     * 真正画到屏幕上的那几个 View。
     *
     * 注意：不能只改 View 的 scale/translation——WindowRootView 这类场景化容器每帧布局都会
     * 把自己的变换重设回 1，改属性会被覆盖掉。所以走 Canvas 级变换（save/scale/translate），
     * 在 draw 里做，谁也覆盖不了。
     */
    private static final String[] CANVAS_CLASSES = {
            "com.android.systemui.statusbar.phone.MiuiPhoneStatusBarView",
            "com.android.systemui.statusbar.phone.PhoneStatusBarView",
            "com.android.systemui.statusbar.window.StatusBarWindowView",
            "com.android.systemui.scene.ui.view.WindowRootView",
            "com.android.systemui.navigationbar.gestural.NavigationHandle",
            "com.android.systemui.navigationbar.gestural.QuickswitchOrientedNavHandle",
    };

    /** 类名里带这些词的，都试着挂 Canvas 变换 */
    private static final String[] CANVAS_TOKENS = {
            "PhoneStatusBarView",
            "StatusBarWindowView",
            "WindowRootView",
            "NavigationHandle",
    };

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long POLL_MS = 500L;
    private static final long SCAN_BUDGET_MS = 180_000L;
    private static final int CHECK_CAP = 8000;
    private static final long sScanStart = System.currentTimeMillis();
    private static final long STUCK_MS = 2500L;
    /** 切应用后多久内的 State 帧算作启动/关闭动画 */
    private static final long CORRELATE_MS = 1200L;

    private static Context sCtx;
    private static volatile boolean sEnabled;
    private static volatile float sScale = 1f;
    private static volatile float sMove = 1f;
    private static volatile boolean sAlphaFollow = true;
    private static volatile boolean sPillFollow = true;

    private static volatile boolean sAnimating;
    private static volatile long sStartAt;
    private static volatile long sTaskAt;
    private static volatile float sLastProgress;
    private static volatile int sFrames;
    private static volatile int sStartCalls;
    private static volatile int sProgCalls;
    private static volatile int sStateFrames;
    private static volatile String sLastRect = "";
    private static volatile boolean sScanClosed;

    private static volatile View sSyncView;
    private static volatile View sContainer;

    /** Canvas 级变换：正在生效的值，draw 里读它 */
    private static volatile boolean sCanvasActive;
    private static volatile float sCurSx = 1f;
    private static volatile float sCurSy = 1f;
    private static volatile float sCurTx;
    private static volatile float sCurTy;
    private static volatile float sCurPivotX;
    private static volatile float sCurPivotY;
    private static volatile int sCanvasDraws;
    private static volatile int sCanvasHooks;

    private static final Set<String> HOOKED = new LinkedHashSet<>();
    private static final Set<String> CHECKED = new LinkedHashSet<>();
    private static final Set<String> DRAWN = new LinkedHashSet<>();
    private static final WeakHashMap<View, Boolean> TOUCHED = new WeakHashMap<>();

    private static long sCfgStamp;
    private static long sDiagStamp;
    private static String sDiag = "";
    /** 明确记录三个关键类到底找到没有，跟 hooks=无 区分开：找不到 vs 找到没挂上 */
    private static volatile String sRoots = "";
    /** 明确记录三个关键类到底找到没有，跟 hooks=无 区分开：找不到 vs 找到没挂上 */
    private static volatile String sFind = "";
    private static volatile long sBootAt;

    private static final Runnable POLL = new Runnable() {
        @Override
        public void run() {
            try {
                readConfig(false);
                if (sAnimating && System.currentTimeMillis() - sStartAt > STUCK_MS) {
                    sAnimating = false;
                    restore("stuck");
                }
                writeDiag();
            } catch (Throwable t) {
                XLog.e("af poll", t);
            } finally {
                MAIN.removeCallbacks(this);
                MAIN.postDelayed(this, POLL_MS);
            }
        }
    };

    private FollowAnim() {
    }

    static void start(Context ctx, ClassLoader cl) {
        try {
            sCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        } catch (Throwable t) {
            sCtx = ctx;
        }
        readConfig(true);
        sBootAt = System.currentTimeMillis();
        StringBuilder find = new StringBuilder();
        try {
            Class<?> c = XposedHelpers.findClassIfExists(CLS_ANIM_CONTROLLER, cl);
            find.append("ctrl=").append(c != null ? 1 : 0);
            if (c != null) hookController(c);
        } catch (Throwable t) {
            XLog.e("af find controller", t);
            find.append("ctrl=E");
        }
        try {
            Class<?> c = XposedHelpers.findClassIfExists(CLS_SHADE_WINDOW_CTRL, cl);
            find.append(" shade=").append(c != null ? 1 : 0);
            if (c != null) hookShadeWindow(c);
        } catch (Throwable t) {
            XLog.e("af find shade window", t);
            find.append(" shade=E");
        }
        for (String name : STATE_CLASSES) {
            try {
                Class<?> c = XposedHelpers.findClassIfExists(name, cl);
                find.append(' ').append(name.endsWith("LaunchAnimator$State") ? "lstate=" : "state=")
                        .append(c != null ? 1 : 0);
                if (c != null) hookStateClass(c);
            } catch (Throwable ignored) {
            }
        }
        // 真正画到屏幕上的 View：Canvas 变换挂这里
        int canvasFound = 0;
        for (String name : CANVAS_CLASSES) {
            try {
                Class<?> c = XposedHelpers.findClassIfExists(name, cl);
                if (c != null) {
                    canvasFound++;
                    hookCanvas(c);
                }
            } catch (Throwable ignored) {
            }
        }
        find.append(" canvas=").append(canvasFound);
        // 总入口：所有 View 的 draw 都会经过这里，按类名/祖先过滤后做画布变换
        hookViewDraw(cl);
        sFind = find.toString();
        hookClassScan();
        MAIN.removeCallbacks(POLL);
        MAIN.postDelayed(POLL, POLL_MS);
        XLog.i("af started " + sFind + " enabled=" + sEnabled
                + " scale=" + sScale + " move=" + sMove);
        // 立刻写一次自检，页面能马上判断「SystemUI 到底跑没跑这段代码」
        forceDiag();
    }

    // ------------------------------------------------------------------
    // 类扫描：按「声明了哪些方法」认，不按类名猜
    // ------------------------------------------------------------------

    private static void hookClassScan() {
        try {
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (sScanClosed) return;
                        if (System.currentTimeMillis() - sScanStart > SCAN_BUDGET_MS) {
                            sScanClosed = true;
                            return;
                        }
                        Object r = param.getResult();
                        if (!(r instanceof Class)) return;
                        Class<?> c = (Class<?>) r;
                        String n = c.getName();
                        if (n == null || n.length() > 140) return;
                        if (!n.startsWith("com.android.systemui")
                                && !n.startsWith("com.miui.systemui")) {
                            return;
                        }
                        synchronized (CHECKED) {
                            if (CHECKED.size() > CHECK_CAP) return;
                            if (CHECKED.contains(n)) return;
                            CHECKED.add(n);
                        }
                        if (c.isInterface()) return;
                        if (declaresAny(c)) {
                            hookController(c);
                            return;
                        }
                        // Animator 内部的 State 数据类：名字里带 $State，且外层是 Animator
                        if (n.contains("Animator$State")) {
                            hookStateClass(c);
                            return;
                        }
                        // 画状态栏/小横条的 View，按名字特征挂 Canvas 变换
                        for (String token : CANVAS_TOKENS) {
                            if (n.contains(token)) {
                                hookCanvas(c);
                                return;
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XLog.e("af scan", t);
        }
    }

    private static boolean declaresAny(Class<?> c) {
        try {
            for (java.lang.reflect.Method m : c.getDeclaredMethods()) {
                String mn = m.getName();
                for (String anchor : ANCHOR_METHODS) {
                    if (anchor.equals(mn)) return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    private static void hookController(Class<?> c) {
        if (c == null || c.isInterface()) return;
        String n = c.getName();
        synchronized (HOOKED) {
            if (HOOKED.contains(n)) return;
            HOOKED.add(n);
        }
        hookAfter(c, "onTransitionAnimationStart", new FrameHook(1));
        hookAfter(c, "onIntentStarted", new FrameHook(1));
        hookAfter(c, "onTransitionAnimationProgress", new FrameHook(2));
        hookAfter(c, "onTransitionAnimationEnd", new FrameHook(3));
        hookAfter(c, "onTransitionAnimationCancelled", new FrameHook(3));
        hookAfter(c, "getOpeningWindowSyncView", new FrameHook(4));
        hookAfter(c, "getTransitionContainer", new FrameHook(5));
        XLog.i("af hooked " + n);
    }

    private static void hookAfter(Class<?> c, String method, XC_MethodHook cb) {
        try {
            XposedBridge.hookAllMethods(c, method, cb);
        } catch (Throwable ignored) {
        }
    }

    private static void hookShadeWindow(Class<?> c) {
        XC_MethodHook cb = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object v = XposedHelpers.getObjectField(param.thisObject, "mWindowRootView");
                    if (v instanceof View) sSyncView = (View) v;
                } catch (Throwable ignored) {
                }
            }
        };
        hookAfter(c, "attach", cb);
        hookAfter(c, "apply", cb);
    }

    // ------------------------------------------------------------------
    // Canvas 级变换：只有它不会被容器每帧重置掉
    // ------------------------------------------------------------------

    private static void hookCanvas(Class<?> c) {
        if (c == null || c.isInterface()) return;
        String n = c.getName();
        if (n == null) return;
        if (!matchesCanvasName(n)) return;
        synchronized (HOOKED) {
            if (HOOKED.contains(n)) return;
            HOOKED.add(n);
        }
        // 记下来只是为了自检里能看到「哪些类被认出来了」，
        // 真正的变换统一挂在 android.view.View#draw 上（见 hookViewDraw）。
        XLog.i("af canvas target " + n);
    }

    private static boolean matchesCanvasName(String n) {
        if (n == null) return false;
        for (String token : CANVAS_TOKENS) {
            if (n.contains(token)) return true;
        }
        return false;
    }

    /**
     * 特征词没命中时，看祖先几层内有没有我们认的容器（覆盖 Compose 画的 AndroidComposeView）。
     *
     * 注意：这里绝不能放宽到「同一个窗口根」——那会把状态栏窗口里的兄弟 View 全部卷进来，
     * 同一帧共享的画布被连续缩小，状态栏会整块看不见（0.2.6 就是这么把状态栏弄没的）。
     */
    private static boolean matchesCanvasAncestor(Object v, int maxDepth) {
        if (!(v instanceof View)) return false;
        try {
            ViewParent p = ((View) v).getParent();
            for (int i = 0; i < maxDepth && p != null; i++) {
                if (p instanceof View && matchesCanvasName(p.getClass().getName())) return true;
                p = p.getParent();
            }
        } catch (Throwable ignored) {
        }
        return false;
    }

    /** 记录被变换过的类名，自检里回显，方便下一轮精确定位 */
    private static void recordDrawn(Object v) {
        try {
            String n = v.getClass().getName();
            int i = n.lastIndexOf('.');
            String simple = i >= 0 ? n.substring(i + 1) : n;
            synchronized (DRAWN) {
                if (DRAWN.size() < 8) DRAWN.add(simple);
            }
        } catch (Throwable ignored) {
        }
    }

    /**
     * 核心：挂 android.view.View#draw 这个总入口，再按实例类名过滤。
     *
     * 之前按类挂 draw/dispatchDraw 没效果，因为 hookAllMethods 只挂「类自己声明的」方法，
     * WindowRootView / MiuiPhoneStatusBarView 的 draw 是继承来的，等于空挂。
     * 挂 View#draw 之后，任何子类（不管继承几层）画的时候都会进来。
     */
    private static void hookViewDraw(ClassLoader cl) {
        try {
            Class<?> view = XposedHelpers.findClass("android.view.View", cl);
            java.util.Set<XC_MethodHook.Unhook> unhooks =
                    XposedBridge.hookAllMethods(view, "draw", new ViewDrawHook());
            int n = unhooks == null ? 0 : unhooks.size();
            sCanvasHooks += n;
            XLog.i("af hooked View#draw x" + n);
        } catch (Throwable t) {
            XLog.e("af hook View#draw", t);
        }
    }

    /**
     * View#draw(Canvas) / draw(Canvas, ViewGroup, long) 的前后做画布变换。
     * 只对状态栏/小横条那几类 View 生效，其他 View 一次字符串比较就退出。
     */
    private static final class ViewDrawHook extends XC_MethodHook {
        private static final String KEY = "af_vdraw";

        @Override
        protected void beforeHookedMethod(MethodHookParam param) {
            if (!sCanvasActive) return;
            Object self = param.thisObject;
            if (!(self instanceof View)) return;
            try {
                // 只认「自己就是状态栏视图」或「祖先就是我们认的容器」，
                // 不再用「同窗口根」兜底：那会把兄弟 View 一起卷进来，
                // 同一帧共享的画布被连续缩小，状态栏就整个看不见了。
                if (!matchesCanvasName(self.getClass().getName())
                        && !matchesCanvasAncestor(self, 3)) {
                    return;
                }
                recordDrawn(self);
                if (param.args == null || param.args.length == 0) return;
                if (!(param.args[0] instanceof android.graphics.Canvas)) return;
                float sx = sCurSx;
                float sy = sCurSy;
                if (Math.abs(sx - 1f) < 0.0005f && Math.abs(sy - 1f) < 0.0005f
                        && Math.abs(sCurTx) < 0.5f && Math.abs(sCurTy) < 0.5f) {
                    return;
                }
                android.graphics.Canvas c = (android.graphics.Canvas) param.args[0];
                // 用 save 的返回值 + restoreToCount，配对比 restore() 更稳：
                // 就算中间有别的 save/restore，也能准确回到我们这一层。
                int count = c.save();
                c.translate(sCurTx, sCurTy);
                c.scale(sx, sy, sCurPivotX, sCurPivotY);
                param.setObjectExtra(KEY, count);
            } catch (Throwable t) {
                XLog.e("af view draw before", t);
            }
        }

        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            Object extra = param.getObjectExtra(KEY);
            if (!(extra instanceof Integer)) return;
            try {
                android.graphics.Canvas c = (android.graphics.Canvas) param.args[0];
                c.restoreToCount((Integer) extra);
                sCanvasDraws++;
            } catch (Throwable t) {
                XLog.e("af view draw after", t);
            }
        }
    }

    /** State 数据类：每帧都 new 一个，构造完就拿来当一帧矩形 */    private static void hookStateClass(Class<?> c) {
        if (c == null || c.isInterface()) return;
        String n = c.getName();
        synchronized (HOOKED) {
            if (HOOKED.contains(n)) return;
            HOOKED.add(n);
        }
        try {
            for (Constructor<?> ct : c.getDeclaredConstructors()) {
                XposedBridge.hookMethod(ct, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            onStateFrame(param.thisObject);
                        } catch (Throwable t) {
                            XLog.e("af state frame", t);
                        }
                    }
                });
            }
            XLog.i("af hooked state " + n);
        } catch (Throwable t) {
            XLog.e("af hook state " + n, t);
        }
    }

    private static final class FrameHook extends XC_MethodHook {
        private final int kind;

        FrameHook(int kind) {
            this.kind = kind;
        }

        @Override
        protected void afterHookedMethod(MethodHookParam param) {
            try {
                switch (kind) {
                    case 1:
                        onStart();
                        break;
                    case 2:
                        onProgress(param.args);
                        break;
                    case 3:
                        sAnimating = false;
                        restore("end");
                        break;
                    case 4:
                        if (param.getResult() instanceof View) {
                            sSyncView = (View) param.getResult();
                        }
                        break;
                    case 5:
                        if (param.getResult() instanceof View) {
                            sContainer = (View) param.getResult();
                        }
                        break;
                    default:
                        break;
                }
            } catch (Throwable t) {
                XLog.e("af frame " + kind, t);
            }
        }
    }

    // ------------------------------------------------------------------
    // 两种帧来源
    // ------------------------------------------------------------------

    /** 由 Hook 的 TaskStackChangeListener 调进来：记录「刚切了应用」 */
    static void onTaskMoved() {
        sTaskAt = System.currentTimeMillis();
    }

    /**
     * 新版入口：带上切换后的包名。
     *
     * ROM 侧不给逐帧数据时（本机实测 start=0 prog=0），就用这个信号自己驱动一段补间，
     * 目标包是桌面算「关闭（卡片收回）」，否则算「打开（卡片外扩）」。
     */
    static void onTaskMoved(String pkg) {
        sTaskAt = System.currentTimeMillis();
        if (!sEnabled) return;
        if (sProgCalls > 0) return;
        boolean toHome;
        try {
            toHome = PillController.isHomePkg(pkg);
        } catch (Throwable t) {
            toHome = false;
        }
        startSelfDrive(toHome);
    }

    // ------------------------------------------------------------------
    // 自驱近似：ROM 不给帧时自己补
    // ------------------------------------------------------------------

    private static volatile android.animation.ValueAnimator sSelfAnim;
    private static volatile int sSelfCount;
    private static volatile boolean sSelfClosing;
    private static final long SELF_MS = 280L;
    /** 卡片起始内缩比例（外扩从这个尺寸长到满屏） */
    private static final float SELF_INSET = 0.12f;

    private static void startSelfDrive(final boolean closing) {
        MAIN.post(new Runnable() {
            @Override
            public void run() {
                try {
                    cancelSelfDrive();
                    sSelfClosing = closing;
                    sSelfCount++;
                    sAnimating = true;
                    sStartAt = System.currentTimeMillis();
                    collectRoots();
                    android.animation.ValueAnimator a =
                            android.animation.ValueAnimator.ofFloat(0f, 1f);
                    a.setDuration(SELF_MS);
                    a.setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f));
                    a.addUpdateListener(anim -> {
                        try {
                            applySelf((float) anim.getAnimatedValue());
                        } catch (Throwable t) {
                            XLog.e("af self update", t);
                        }
                    });
                    a.addListener(new android.animation.AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(android.animation.Animator anim) {
                            sAnimating = false;
                            sSelfAnim = null;
                            restore("self-end");
                        }
                    });
                    sSelfAnim = a;
                    a.start();
                } catch (Throwable t) {
                    XLog.e("af self start", t);
                }
            }
        });
    }

    private static void cancelSelfDrive() {
        android.animation.ValueAnimator a = sSelfAnim;
        if (a != null) {
            try {
                a.cancel();
            } catch (Throwable ignored) {
            }
            sSelfAnim = null;
        }
    }

    private static void applySelf(float f) {
        int sw = screenW();
        int sh = screenH();
        if (sw <= 0 || sh <= 0) return;
        // 打开：卡片从 SELF_INSET 内缩长到满屏；关闭：反过来
        float inset = sSelfClosing ? SELF_INSET * f : SELF_INSET * (1f - f);
        int l = Math.round(sw * inset);
        int t = Math.round(sh * inset);
        int r = Math.round(sw * (1f - inset));
        int b = Math.round(sh * (1f - inset));
        float progress = sSelfClosing ? (1f - f) : f;
        applyRect(l, t, r, b, true, progress);
    }

    private static void onStart() {
        sStartCalls++;
        sAnimating = true;
        sStartAt = System.currentTimeMillis();
        collectRoots();
    }

    private static void onProgress(Object[] args) {
        if (args == null || args.length == 0) return;
        sProgCalls++;
        sAnimating = true;
        sStartAt = System.currentTimeMillis();

        Object state = null;
        float progress = 1f;
        for (Object a : args) {
            if (a == null) continue;
            if (a instanceof Float) {
                // (State, F linearProgress, F progress)：取最后一个 float
                progress = (Float) a;
            } else if (state == null && !(a instanceof Boolean)
                    && !(a instanceof Number) && !(a instanceof CharSequence)) {
                state = a;
            }
        }
        sLastProgress = progress;
        if (state == null) return;
        apply(state, progress);
    }

    /** progress 通道没挂上时的兜底：切应用后短时间内的 State 帧当作启动动画 */
    private static void onStateFrame(Object state) {
        sStateFrames++;
        if (!sEnabled || state == null) return;
        if (sProgCalls > 0) return;
        if (System.currentTimeMillis() - sTaskAt > CORRELATE_MS) return;
        sAnimating = true;
        sStartAt = System.currentTimeMillis();
        apply(state, 1f);
    }

    // ------------------------------------------------------------------
    // 变换
    // ------------------------------------------------------------------

    private static void apply(Object state, float progress) {
        if (!sEnabled) {
            restore("disabled");
            return;
        }
        int left = intField(state, "left", -1);
        int top = intField(state, "top", -1);
        int right = intField(state, "right", -1);
        int bottom = intField(state, "bottom", -1);
        if (right <= left || bottom <= top) {
            restore("bad-rect");
            return;
        }
        boolean visible = boolField(state, "visible", true);
        applyRect(left, top, right, bottom, visible, progress);
    }

    /** 所有变换最终都走这里：给定卡片矩形 + 进度，把状态栏/小横条挪过去 */
    private static void applyRect(int left, int top, int right, int bottom,
                                  boolean visible, float progress) {
        if (!sEnabled) {
            restore("disabled");
            return;
        }
        int sw = screenW();
        int sh = screenH();
        if (sw <= 0 || sh <= 0) return;
        if (right <= left || bottom <= top) return;

        float cardW = right - left;
        float cardH = bottom - top;
        float cardCx = (left + right) / 2f;
        float cardCy = (top + bottom) / 2f;
        sLastRect = left + "," + top + "," + right + "," + bottom;

        float sx = 1f + (cardW / sw - 1f) * sScale;
        float sy = 1f + (cardH / sh - 1f) * sScale;
        float tx = (cardCx - sw / 2f) * sMove;
        float ty = (cardCy - sh / 2f) * sMove;

        // 兜底夹一下，别出现极端值把整块画布缩没
        sx = clampRange(sx, 0.55f, 1f);
        sy = clampRange(sy, 0.55f, 1f);

        float alpha = 1f;
        if (sAlphaFollow) alpha = visible ? clamp01(progress) : 0f;

        // Canvas 通道：把变换写进 draw，容器每帧重置自己的属性也覆盖不掉
        sCurSx = sx;
        sCurSy = sy;
        sCurTx = tx;
        sCurTy = ty;
        sCurPivotX = cardCx;
        sCurPivotY = cardCy;
        sCanvasActive = true;

        // 属性通道只在没有挂到任何 draw 时兜底，避免同一个 View 被变换两次
        if (sCanvasHooks == 0) {
            List<View> targets = targets();
            for (View v : targets) {
                applyTo(v, cardCx, cardCy, sx, sy, tx, ty, alpha);
            }
        } else {
            // Canvas 通道必须自己催重绘：没帧就不会走 draw，变换也就看不到
            invalidateTargets();
        }
        sFrames++;
    }

    /** Canvas 变换只在 draw 里生效，所以每帧都要把目标 View 催一次重绘 */
    private static void invalidateTargets() {
        // 状态栏到底挂在哪个窗口上不确定，所以把所有窗口根都刷一遍。
        // 只靠 mWindowRootView 那一个是不行的：实测那一棵树里根本没有 MiuiPhoneStatusBarView 的 draw。
        invalidateAllWindows();
        try {
            View sync = sSyncView;
            if (sync != null) sync.invalidate();
        } catch (Throwable ignored) {
        }
        try {
            View container = sContainer;
            if (container != null) container.invalidate();
        } catch (Throwable ignored) {
        }
        try {
            for (View v : PillController.handles()) {
                if (v != null) v.invalidate();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 本进程所有窗口的根 View（WindowManagerGlobal.mViews） */
    private static List<View> windowRoots() {
        List<View> out = new ArrayList<>();
        try {
            Class<?> wmg = Class.forName("android.view.WindowManagerGlobal");
            Object inst = wmg.getMethod("getInstance").invoke(null);
            java.lang.reflect.Field f = wmg.getDeclaredField("mViews");
            f.setAccessible(true);
            Object list = f.get(inst);
            if (list instanceof List) {
                for (Object o : (List<?>) list) {
                    if (o instanceof View) out.add((View) o);
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void invalidateAllWindows() {
        try {
            for (View v : windowRoots()) {
                if (v != null) v.invalidate();
            }
        } catch (Throwable ignored) {
        }
    }

    /** 把窗口清单记下来，自检里能看出状态栏可能是哪个窗口画的 */
    private static void collectRoots() {
        try {
            StringBuilder sb = new StringBuilder();
            for (View v : windowRoots()) {
                String n = v.getClass().getName();
                int i = n.lastIndexOf('.');
                if (sb.length() > 0) sb.append(',');
                sb.append(i >= 0 ? n.substring(i + 1) : n);
            }
            sRoots = sb.length() == 0 ? "-" : sb.toString();
        } catch (Throwable ignored) {
        }
    }

    private static List<View> targets() {
        List<View> out = new ArrayList<>(4);
        View sync = sSyncView;
        if (sync != null) out.add(sync);
        View container = sContainer;
        if (container != null && container != sync) out.add(container);
        if (sPillFollow) {
            try {
                for (View v : PillController.handles()) {
                    if (v != null && !out.contains(v)) out.add(v);
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private static void applyTo(View v, float pivotX, float pivotY,
                               float sx, float sy, float tx, float ty, float alpha) {
        if (v == null) return;
        try {
            synchronized (TOUCHED) {
                TOUCHED.put(v, Boolean.TRUE);
            }
            v.setPivotX(pivotX);
            v.setPivotY(pivotY);
            v.setScaleX(sx);
            v.setScaleY(sy);
            v.setTranslationX(tx);
            v.setTranslationY(ty);
            if (sAlphaFollow) v.setAlpha(alpha);
        } catch (Throwable t) {
            XLog.e("af applyTo", t);
        }
    }

    private static void restore(String why) {
        // Canvas 通道只要关掉开关，下一帧 draw 就自然回到原样
        sCanvasActive = false;
        sCurSx = 1f;
        sCurSy = 1f;
        sCurTx = 0f;
        sCurTy = 0f;
        // 收尾强制重绘一次：把最后一帧可能带着变换的画面刷干净
        try {
            View sync = sSyncView;
            if (sync != null) sync.invalidate();
        } catch (Throwable ignored) {
        }
        View[] views;
        synchronized (TOUCHED) {
            if (TOUCHED.isEmpty()) return;
            views = TOUCHED.keySet().toArray(new View[0]);
            TOUCHED.clear();
        }
        for (View v : views) {
            if (v == null) continue;
            try {
                v.setScaleX(1f);
                v.setScaleY(1f);
                v.setTranslationX(0f);
                v.setTranslationY(0f);
                v.setAlpha(1f);
                v.setPivotX(v.getWidth() / 2f);
                v.setPivotY(v.getHeight() / 2f);
                v.invalidate();
            } catch (Throwable ignored) {
            }
        }
        XLog.i("af restore (" + why + ") frames=" + sFrames + " views=" + views.length);
    }

    private static int screenW() {
        try {
            return sCtx.getResources().getDisplayMetrics().widthPixels;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static int screenH() {
        try {
            return sCtx.getResources().getDisplayMetrics().heightPixels;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static float clamp01(float v) {
        return v < 0f ? 0f : (v > 1f ? 1f : v);
    }

    private static float clampRange(float v, float min, float max) {
        return v < min ? min : (v > max ? max : v);
    }

    private static int intField(Object o, String name, int def) {
        try {
            return XposedHelpers.getIntField(o, name);
        } catch (Throwable ignored) {
        }
        try {
            Object v = XposedHelpers.getObjectField(o, name);
            if (v instanceof Number) return ((Number) v).intValue();
        } catch (Throwable ignored) {
        }
        return def;
    }

    private static boolean boolField(Object o, String name, boolean def) {
        try {
            return XposedHelpers.getBooleanField(o, name);
        } catch (Throwable ignored) {
        }
        try {
            Object v = XposedHelpers.getObjectField(o, name);
            if (v instanceof Boolean) return (Boolean) v;
        } catch (Throwable ignored) {
        }
        return def;
    }

    // ------------------------------------------------------------------
    // 配置 / 诊断
    // ------------------------------------------------------------------

    private static void readConfig(boolean force) {
        if (sCtx == null) return;
        long now = System.currentTimeMillis();
        if (!force && now - sCfgStamp < POLL_MS / 2) return;
        sCfgStamp = now;

        boolean enabled = false;
        int scale = Config.DEFAULT_AF_SCALE;
        int move = Config.DEFAULT_AF_MOVE;
        boolean alpha = true;
        boolean pill = true;
        try {
            enabled = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_AF_ENABLED, 0) != 0;
            scale = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_AF_SCALE, Config.DEFAULT_AF_SCALE);
            move = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_AF_MOVE, Config.DEFAULT_AF_MOVE);
            alpha = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_AF_ALPHA, 1) != 0;
            pill = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_AF_PILL, 1) != 0;
        } catch (Throwable ignored) {
        }
        scale = Math.max(0, Math.min(100, scale));
        move = Math.max(0, Math.min(100, move));

        boolean wasEnabled = sEnabled;
        sEnabled = enabled;
        sScale = scale / 100f;
        sMove = move / 100f;
        sAlphaFollow = alpha;
        sPillFollow = pill;
        if (wasEnabled && !enabled && !sAnimating) restore("toggled-off");
    }

    private static void writeDiag() {
        if (sCtx == null) return;
        long now = System.currentTimeMillis();
        if (now - sDiagStamp < 1000L) return;
        sDiagStamp = now;
        writeDiagNow();
    }

    /** 启动后立刻写一次，不等节流 */
    private static void forceDiag() {
        sDiagStamp = System.currentTimeMillis();
        writeDiagNow();
    }

    private static void writeDiagNow() {
        if (sCtx == null) return;

        String hooks;
        synchronized (HOOKED) {
            StringBuilder sb = new StringBuilder();
            for (String n : HOOKED) {
                int i = n.lastIndexOf('.');
                if (sb.length() > 0) sb.append(' ');
                sb.append(i >= 0 ? n.substring(i + 1) : n);
            }
            hooks = sb.toString();
        }
        int touched;
        synchronized (TOUCHED) {
            touched = TOUCHED.size();
        }
        int checked;
        synchronized (CHECKED) {
            checked = CHECKED.size();
        }
        String drew;
        synchronized (DRAWN) {
            drew = DRAWN.isEmpty() ? "-" : String.join(" ", DRAWN);
        }
        String src = sProgCalls > 0 ? "prog" : (sStateFrames > 0 ? "state" : "none");
        if (sProgCalls == 0 && sSelfCount > 0) src = "self";

        // 把「卡在哪一层」直接写出来，省得反复试
        String hint;
        if (sBootAt <= 0) {
            hint = "boot-missing";
        } else if (hooks.isEmpty()) {
            hint = "no-hook";
        } else if (!sEnabled) {
            hint = "off";
        } else if (sFrames == 0) {
            hint = "no-frame";
        } else if (sCanvasHooks > 0 && sCanvasDraws == 0) {
            hint = "canvas-miss";
        } else if (sCanvasHooks == 0) {
            hint = "view-prop";
        } else {
            hint = "ok";
        }

        String s = "boot=" + (sBootAt > 0 ? 1 : 0)
                + " find=[" + sFind + "]"
                + " on=" + (sEnabled ? 1 : 0)
                + " src=" + src
                + " anim=" + (sAnimating ? 1 : 0)
                + " start=" + sStartCalls
                + " prog=" + sProgCalls
                + " state=" + sStateFrames
                + " self=" + sSelfCount
                + " frames=" + sFrames
                + " ckHooks=" + sCanvasHooks
                + " ckDraws=" + sCanvasDraws
                + " p=" + String.format(Locale.US, "%.2f", sLastProgress)
                + " rect=" + (sLastRect.isEmpty() ? "-" : sLastRect)
                + " scale=" + Math.round(sScale * 100)
                + " move=" + Math.round(sMove * 100)
                + " sync=" + (sSyncView != null ? 1 : 0)
                + " container=" + (sContainer != null ? 1 : 0)
                + " views=" + touched
                + " checked=" + checked
                + " drew=" + drew
                + " roots=" + (sRoots.isEmpty() ? "-" : sRoots)
                + " hint=" + hint
                + " hooks=" + (hooks.isEmpty() ? "无" : hooks);
        if (s.equals(sDiag)) return;
        sDiag = s;
        try {
            Settings.Global.putString(sCtx.getContentResolver(), Config.KEY_AF_DIAG, s);
        } catch (Throwable ignored) {
        }
        XLog.i("af diag " + s);
    }
}
