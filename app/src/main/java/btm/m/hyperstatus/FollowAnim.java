package btm.m.hyperstatus;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 状态栏跟随应用卡片动画。
 *
 * 澎湃 3.0.306 的真实现（从 MiuiSystemUI.apk 反编译得到的结论）：
 *
 *   ActivityTransitionAnimator（Shell Transition 驱动）
 *     → StatusBarTransitionAnimatorController implements ActivityTransitionAnimator$Controller
 *          getOpeningWindowSyncView()  → NotificationShadeWindowControllerImpl.mWindowRootView
 *          onTransitionAnimationStart(Z)
 *          onTransitionAnimationProgress(TransitionAnimator$State, F linearProgress, F progress)
 *          onTransitionAnimationEnd(Z) / onTransitionAnimationCancelled()
 *          hideIconsDuringLaunchAnimation: 用 TransitionAnimator.Companion.getProgressInternal(
 *              progress, linearProgress, 100f, 400f) 配 ANIMATION_DELAY_ICON_FADE_IN=82ms，
 *              淡入结束后 commandQueue.recomputeDisableFlags(displayId, false) 收尾
 *
 * 也就是说：3.0.306 是让「状态栏所在窗口」充当 openingWindowSyncView，由系统把状态栏窗口
 * 和应用窗口塞进同一条动画里，于是状态栏与小横条会跟着应用卡片一起位移/缩放。
 *
 * 4.0 换成 Compose 化的 SystemBarUtilsState / ShadeAnimationInteractor 之后，这条链路不一定
 * 还在（用户实测没有跟随），所以这个类做的是「自己补上这一步」：
 *
 *   1) 挂 StatusBarTransitionAnimatorController 的进度回调（4.0 换类名就按名字特征扫描补挂）；
 *   2) 每一帧从 TransitionAnimator$State 里取应用卡片的矩形（left/top/right/bottom/visible）；
 *   3) 按强度把状态栏窗口根 View 和小横条 View 一起做 pivot+scale+translation；
 *   4) 动画结束/取消/超时立刻复原，不留在屏幕上。
 *
 * 全程只改 View 的变换属性，不动布局、不动触摸区。
 */
public final class FollowAnim {

    /** 3.0.306 实测类：ActivityTransitionAnimator$Controller 的包装 */
    private static final String CLS_ANIM_CONTROLLER =
            "com.android.systemui.statusbar.phone.StatusBarTransitionAnimatorController";
    /** 状态栏窗口根 View 的来源 */
    private static final String CLS_SHADE_WINDOW_CTRL =
            "com.android.systemui.shade.NotificationShadeWindowControllerImpl";

    /** 4.0 可能换名的特征词 */
    private static final String[] SCAN_TOKENS = {
            "TransitionAnimatorController",
            "StatusBarTransitionAnimator",
            "ActivityLaunchAnimator",
    };

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long POLL_MS = 500L;
    private static final long SCAN_BUDGET_MS = 180_000L;
    private static final long sScanStart = System.currentTimeMillis();
    /** 进度回调断了（4.0 提前收尾等）也不能把 View 留在变形状态 */
    private static final long STUCK_MS = 2500L;

    private static Context sCtx;
    private static volatile boolean sEnabled;
    private static volatile float sScale = 1f;
    private static volatile float sMove = 1f;
    private static volatile boolean sAlphaFollow = true;
    private static volatile boolean sPillFollow = true;

    private static volatile boolean sAnimating;
    private static volatile long sStartAt;
    private static volatile float sLastProgress;
    private static volatile int sFrames;
    private static volatile boolean sScanClosed;

    private static volatile View sSyncView;
    private static volatile View sContainer;

    private static final Set<String> HOOKED = new LinkedHashSet<>();
    private static final WeakHashMap<View, Boolean> TOUCHED = new WeakHashMap<>();

    private static long sCfgStamp;
    private static long sDiagStamp;
    private static String sDiag = "";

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
        try {
            Class<?> c = XposedHelpers.findClassIfExists(CLS_ANIM_CONTROLLER, cl);
            if (c != null) hookController(c);
        } catch (Throwable t) {
            XLog.e("af find controller", t);
        }
        try {
            Class<?> c = XposedHelpers.findClassIfExists(CLS_SHADE_WINDOW_CTRL, cl);
            if (c != null) hookShadeWindow(c);
        } catch (Throwable t) {
            XLog.e("af find shade window", t);
        }
        hookClassScan();
        MAIN.removeCallbacks(POLL);
        MAIN.postDelayed(POLL, POLL_MS);
        XLog.i("af started enabled=" + sEnabled + " scale=" + sScale + " move=" + sMove);
    }

    // ------------------------------------------------------------------
    // 挂钩
    // ------------------------------------------------------------------

    /**
     * 4.0 的类名不可预知，按特征词扫一遍：谁身上有 onTransitionAnimationProgress
     * 就挂谁。扫到非接口类才挂，接口挂上去等于没挂。
     */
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
                        if (c.isInterface()) return;
                        String n = c.getName();
                        if (n == null || n.length() > 140) return;
                        if (!n.startsWith("com.android.systemui")
                                && !n.startsWith("com.miui.systemui")) {
                            return;
                        }
                        for (String token : SCAN_TOKENS) {
                            if (n.contains(token)) {
                                hookController(c);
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

    /** 状态栏窗口根 View：3.0.306 里就是从 NotificationShadeWindowControllerImpl.mWindowRootView 拿的 */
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

    /** 按 kind 分发回调：1=start 2=progress 3=end 4=syncView 5=container */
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
    // 动画状态
    // ------------------------------------------------------------------

    private static void onStart() {
        sAnimating = true;
        sStartAt = System.currentTimeMillis();
        sFrames = 0;
        sLastProgress = 0f;
    }

    private static void onProgress(Object[] args) {
        if (args == null || args.length == 0) return;
        sAnimating = true;
        sStartAt = System.currentTimeMillis();

        Object state = null;
        float progress = 1f;
        for (Object a : args) {
            if (a == null) continue;
            if (a instanceof Float) {
                // 签名是 (State, F linearProgress, F progress)，取最后一个 float 当 progress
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

    private static void apply(Object state, float progress) {
        if (!sEnabled) {
            restore("disabled");
            return;
        }
        int sw = screenW();
        int sh = screenH();
        if (sw <= 0 || sh <= 0) return;

        int left = intField(state, "left", -1);
        int top = intField(state, "top", -1);
        int right = intField(state, "right", -1);
        int bottom = intField(state, "bottom", -1);
        if (right <= left || bottom <= top) {
            restore("bad-rect");
            return;
        }
        boolean visible = boolField(state, "visible", true);

        float cardW = right - left;
        float cardH = bottom - top;
        float cardCx = (left + right) / 2f;
        float cardCy = (top + bottom) / 2f;

        // 状态栏/横条本来是满屏宽、贴在边上的；按卡片的尺寸和位置把它压过去
        float sx = 1f + (cardW / sw - 1f) * sScale;
        float sy = 1f + (cardH / sh - 1f) * sScale;
        float tx = (cardCx - sw / 2f) * sMove;
        float ty = (cardCy - sh / 2f) * sMove;

        float alpha = 1f;
        if (sAlphaFollow) {
            alpha = visible ? clamp01(progress) : 0f;
        }

        List<View> targets = targets();
        for (View v : targets) {
            applyTo(v, cardCx, cardCy, sx, sy, tx, ty, alpha);
        }
        sFrames++;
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

    /** 把动过的 View 全部复原 */
    private static void restore(String why) {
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

        String s = "on=" + (sEnabled ? 1 : 0)
                + " anim=" + (sAnimating ? 1 : 0)
                + " p=" + String.format(java.util.Locale.US, "%.2f", sLastProgress)
                + " frames=" + sFrames
                + " scale=" + Math.round(sScale * 100)
                + " move=" + Math.round(sMove * 100)
                + " sync=" + (sSyncView != null ? 1 : 0)
                + " container=" + (sContainer != null ? 1 : 0)
                + " views=" + touched
                + " hooks=" + (hooks.isEmpty() ? "无" : hooks);
        if (s.equals(sDiag)) return;
        sDiag = s;
        try {
            Settings.Global.putString(sCtx.getContentResolver(), Config.KEY_AF_DIAG, s);
        } catch (Throwable ignored) {
        }
    }
}
