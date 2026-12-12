package btm.m.hyperstatus;

import android.content.Context;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 第二步：让状态栏跟着应用卡片动 —— 在 system_server 里直接改状态栏窗口的 SurfaceControl。
 *
 * 和 HBF 的区别（也是它两个 bug 的根因）：
 *   HBF 把状态栏 surface **真 reparent** 成应用 task 的子节点 →
 *     ①最近任务的卡片会连状态栏一起画进去；
 *     ②状态栏窗口边界变了，LightBar/DarkIconDispatcher 的区域采样失效，颜色就不适配。
 *   我们**不改父子关系**，只对状态栏自己的 leash 做 setMatrix(缩放) + setPosition(位移) + setAlpha。
 *     ①surface 仍挂在自己的窗口下，任务卡片里不会出现状态栏；
 *     ②窗口边界和采样都不动，深浅色链路完好，不需要任何补色补丁。
 *
 * 整条链路：
 *   Transition 生命周期回调（onTransitionReady / startAnimation / finishTransition / abort）
 *     → 起一段 ~280ms 的自驱补间
 *     → 每帧 tx.setMatrix(状态栏, sx, 0, 0, sy) + tx.setPosition(状态栏, x, y) + tx.setAlpha(...)
 *     → 收尾/看门狗把 matrix=1、position 回原 frame、alpha=1
 *
 * 默认关闭（KEY_AF_ENABLED 默认 0），只有用户显式打开才会碰 Surface。
 */
public final class LeashFollow {

    private static final String CLS_TRANSITION = "com.android.server.wm.Transition";
    private static final String[] TRANSITION_CLASSES = {
            "com.android.server.wm.Transition",
            "com.android.server.wm.TransitionController",
            "com.android.server.wm.TransitionImpl",
    };
    private static final String[] START_METHODS = {
            "onTransitionReady", "startAnimation", "onTransactionReady",
    };
    private static final String[] END_METHODS = {
            "finishTransition", "abort", "onAbort", "cleanUpInternal",
    };

    private static final long DURATION_MS = 280L;
    private static final long TICK_MS = 8L;
    /** 看门狗：无论回调怎么丢，这段时间后一定复原 */
    private static final long WATCHDOG_MS = 700L;

    private static Context sCtx;
    private static ClassLoader sCl;

    private static HandlerThread sThread;
    private static Handler sHandler;

    private static volatile Object sSbSc;
    private static volatile int sFrameL;
    private static volatile int sFrameT;
    private static volatile int sFrameR;
    private static volatile int sFrameB;

    private static volatile boolean sRunning;
    private static volatile long sStartAt;
    private static volatile long sLastStart;
    private static volatile int sStarted;
    private static volatile int sApplied;
    private static volatile int sRestored;
    private static volatile int sSkipped;
    private static volatile String sLastErr = "-";
    private static volatile boolean sHooked;
    private static final java.util.Map<Integer, Integer> TYPES = new java.util.HashMap<>();

    /** 只跟这几种转场走：OPEN / CLOSE / TO_OPEN / TO_CLOSE（AOSP 常量 1~4） */
    private static final int[] ALLOWED_TYPES = {1, 2, 3, 4};
    /** 两次跟随之间至少隔这么久，避免通知栏、锁屏等连续转场把状态栏抖成筛子 */
    private static final long DEBOUNCE_MS = 700L;

    private static final Runnable TICK = new Runnable() {
        @Override
        public void run() {
            try {
                step();
            } catch (Throwable t) {
                sLastErr = t.getClass().getSimpleName();
                XLog.e("leash tick", t);
            }
        }
    };

    private LeashFollow() {
    }

    static void start(Context ctx, ClassLoader cl) {
        sCtx = ctx;
        sCl = cl;
        if (!ensureThread()) return;
        hookTransitions();
        XLog.i("leash follow started hooked=" + sHooked);
    }

    private static boolean ensureThread() {
        if (sHandler != null) return true;
        try {
            HandlerThread t = new HandlerThread("hbf-leash");
            t.start();
            sThread = t;
            sHandler = new Handler(t.getLooper());
            return true;
        } catch (Throwable e) {
            XLog.e("leash thread", e);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Transition 生命周期：只当作「开始/结束」信号，不改它的任何参数
    // ------------------------------------------------------------------

    private static void hookTransitions() {
        for (String name : TRANSITION_CLASSES) {
            Class<?> c = null;
            try {
                c = XposedHelpers.findClassIfExists(name, sCl);
            } catch (Throwable ignored) {
            }
            if (c == null) continue;
            for (String m : START_METHODS) hookOn(c, m, true);
            for (String m : END_METHODS) hookOn(c, m, false);
            sHooked = true;
            XLog.i("leash hook transition " + name);
        }
    }

    private static void hookOn(Class<?> c, String method, final boolean start) {
        try {
            XposedBridge.hookAllMethods(c, method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (start) onTransitionStart(param.thisObject);
                        else onTransitionEnd(method);
                    } catch (Throwable t) {
                        XLog.e("leash transition cb", t);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    /**
     * 转场开始。这里必须过滤，否则 77 次转场全触发（下拉通知、最近任务、锁屏都算），
     * 状态栏就会一直抖。
     */
    private static void onTransitionStart(Object transition) {
        if (!enabled()) {
            if (sRunning) restore("disabled");
            return;
        }
        int type = typeOf(transition);
        recordType(type);
        if (type > 0 && !allowed(type)) {
            sSkipped++;
            return;
        }
        long now = System.currentTimeMillis();
        if (now - sLastStart < DEBOUNCE_MS) {
            sSkipped++;
            return;
        }
        if (!refreshSurface()) return;
        sLastStart = now;
        startAnim();
    }

    private static boolean allowed(int type) {
        for (int t : ALLOWED_TYPES) {
            if (t == type) return true;
        }
        return false;
    }

    /** Transition 的类型：getType()/getTransitType()/mType 都试一遍 */
    private static int typeOf(Object t) {
        if (t == null) return -1;
        for (String m : new String[]{"getType", "getTransitType", "getTransitionType"}) {
            try {
                Method mm = t.getClass().getMethod(m);
                Object r = mm.invoke(t);
                if (r instanceof Integer) return (Integer) r;
            } catch (Throwable ignored) {
            }
        }
        for (String f : new String[]{"mType", "mTransitType", "mTransitionType"}) {
            Object v = LeashProbe.fieldOf(t, f);
            if (v instanceof Integer) return (Integer) v;
        }
        return -1;
    }

    private static void recordType(int type) {
        synchronized (TYPES) {
            Integer c = TYPES.get(type);
            TYPES.put(type, c == null ? 1 : c + 1);
        }
    }

    private static void onTransitionEnd(String why) {
        if (sRunning) restore("transition:" + why);
    }

    // ------------------------------------------------------------------
    // 逐帧变换
    // ------------------------------------------------------------------

    private static void startAnim() {
        if (sHandler == null) return;
        sRunning = true;
        sStartAt = System.currentTimeMillis();
        sStarted++;
        sHandler.removeCallbacks(TICK);
        sHandler.post(TICK);
        // 看门狗：回调丢失也不会把状态栏留在变形状态
        sHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (sRunning) restore("watchdog");
            }
        }, WATCHDOG_MS);
    }

    private static void step() {
        if (!sRunning) return;
        long now = System.currentTimeMillis();
        long elapsed = now - sStartAt;
        float f = elapsed / (float) DURATION_MS;
        if (f >= 1f) {
            restore("done");
            return;
        }
        float eased = decelerate(f);
        // 打开：从卡片大小长回满尺寸；这里用「从 0.9 长到 1」的收口曲线，强度由 scale/move 控制
        float scalePct = readInt(Config.KEY_AF_SCALE, Config.DEFAULT_AF_SCALE) / 100f;
        float movePct = readInt(Config.KEY_AF_MOVE, Config.DEFAULT_AF_MOVE) / 100f;
        float s = 1f - (1f - eased) * 0.10f * scalePct;
        float alpha = readInt(Config.KEY_AF_ALPHA, 1) != 0 ? (0.82f + 0.18f * eased) : 1f;
        applyTransform(s, s, movePct, alpha);
        sApplied++;
        sHandler.postDelayed(TICK, TICK_MS);
    }

    private static void applyTransform(float sx, float sy, float movePct, float alpha) {
        Object tx = newTransaction();
        if (tx == null) return;
        Object sc = sSbSc;
        if (sc == null) return;
        try {
            int cx = (sFrameL + sFrameR) / 2;
            int cy = (sFrameT + sFrameB) / 2;
            // 以状态栏自身中心为轴心做缩放，再按 move 强度给一点位移
            float dx = (1f - sx) * cx * movePct;
            float dy = (1f - sy) * cy * movePct;
            call(tx, "setMatrix", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class, float.class, float.class, float.class},
                    sc, sx, 0f, 0f, sy);
            call(tx, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class, float.class}, sc, sFrameL + dx, sFrameT + dy);
            call(tx, "setAlpha", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class}, sc, alpha);
            call(tx, "apply", new Class<?>[]{});
        } catch (Throwable t) {
            sLastErr = t.getClass().getSimpleName();
        }
    }

    private static void restore(String why) {
        sRunning = false;
        if (sHandler != null) sHandler.removeCallbacks(TICK);
        Object tx = newTransaction();
        Object sc = sSbSc;
        if (tx == null || sc == null) return;
        try {
            call(tx, "setMatrix", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class, float.class, float.class, float.class},
                    sc, 1f, 0f, 0f, 1f);
            call(tx, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class, float.class}, sc, (float) sFrameL, (float) sFrameT);
            call(tx, "setAlpha", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class}, sc, 1f);
            call(tx, "apply", new Class<?>[]{});
            sRestored++;
        } catch (Throwable t) {
            sLastErr = t.getClass().getSimpleName();
        }
        XLog.i("leash restore (" + why + ") applied=" + sApplied);
    }

    private static float decelerate(float t) {
        float x = 1f - t;
        return 1f - x * x;
    }

    private static Object newTransaction() {
        try {
            Class<?> c = Class.forName("android.view.SurfaceControl$Transaction");
            return c.getConstructor().newInstance();
        } catch (Throwable t) {
            sLastErr = "tx";
            return null;
        }
    }

    private static Object call(Object target, String name, Class<?>[] sig, Object... args) {
        try {
            Method m = target.getClass().getMethod(name, sig);
            return m.invoke(target, args);
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 句柄刷新 & 配置
    // ------------------------------------------------------------------

    /** 从 LeashProbe 已经探到的状态栏 WindowState 上取 surface 和 frame；拿到就缓存 */
    private static boolean refreshSurface() {
        if (sSbSc != null) return true; // 缓存命中，避免每次转场失败（之前 txErr=no-sc 就是这么来的）
        try {
            Object ws = LeashProbe.statusBarWindowState();
            if (ws == null) {
                sLastErr = "no-ws";
                return false;
            }
            Object sc = LeashProbe.surfaceOfWindow(ws);
            if (sc == null) {
                sLastErr = "no-sc";
                return false;
            }
            int[] f = LeashProbe.frameOfWindow(ws);
            sSbSc = sc;
            if (f != null) {
                sFrameL = f[0];
                sFrameT = f[1];
                sFrameR = f[2];
                sFrameB = f[3];
            }
            sLastErr = "-";
            return true;
        } catch (Throwable t) {
            sLastErr = t.getClass().getSimpleName();
            return false;
        }
    }

    private static boolean enabled() {
        return readInt(Config.KEY_AF_ENABLED, 0) != 0;
    }

    private static int readInt(String key, int def) {
        if (sCtx == null) return def;
        try {
            return Settings.Global.getInt(sCtx.getContentResolver(), key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    /** 给 LeashProbe 的自检用 */
    static String summary() {
        String types;
        synchronized (TYPES) {
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<Integer, Integer> e : TYPES.entrySet()) {
                if (sb.length() > 0) sb.append(',');
                sb.append(e.getKey()).append(':').append(e.getValue());
            }
            types = sb.length() == 0 ? "-" : sb.toString();
        }
        return "tx=" + (sRunning ? 1 : 0)
                + " txHook=" + (sHooked ? 1 : 0)
                + " txStart=" + sStarted
                + " txSkip=" + sSkipped
                + " txFrame=" + sApplied
                + " txRestore=" + sRestored
                + " txSc=" + (sSbSc != null ? 1 : 0)
                + " txErr=" + sLastErr
                + " txTypes=" + types;
    }
}
