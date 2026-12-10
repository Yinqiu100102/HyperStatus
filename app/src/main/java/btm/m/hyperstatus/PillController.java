package btm.m.hyperstatus;

import android.animation.ValueAnimator;
import android.app.ActivityManager;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.view.View;
import android.view.animation.DecelerateInterpolator;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 状态机：判断「当前最顶层是不是桌面」，并驱动小横条淡入淡出。
 *
 * 原理：
 *  1. NavigationHandle.onDraw() 用 mPaint 画那颗胶囊。控住 mPaint 的 alpha 就等于控住横条的透明度。
 *  2. 桌面 <-> 应用切换时，用一个 ValueAnimator 把 alpha 从 1 连续变到 0（或反过来），
 *     每帧 invalidate() 让 onDraw 重画，形成真正的透明度渐变。
 *  3. alpha 归零后直接跳过绘制，省掉整帧开销；手势区、上滑、返回手势全程不受影响。
 */
public final class PillController {

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ArrayList<WeakReference<View>> VIEWS = new ArrayList<>();
    private static final long POLL_MS = 500L;
    private static final long CFG_TTL_MS = 800L;

    private static Context sCtx;
    private static ClassLoader sCl;
    private static Method sGetRunningTask;
    private static Object sInstance;
    private static boolean sStarted;
    private static boolean sHide;
    private static String sTopPkg = "";

    /** 当前横条透明度：1=完全显示，0=完全隐藏 */
    private static volatile float sAlpha = 1f;
    private static ValueAnimator sAnim;

    private static volatile boolean sCfgEnabled = true;
    private static volatile int sFadeMs = Config.DEFAULT_FADE;
    private static final Set<String> HOME = new HashSet<>();
    private static long sCfgStamp;

    private static final Runnable POLL = new Runnable() {
        @Override
        public void run() {
            try {
                tick();
            } catch (Throwable t) {
                XLog.e("poll", t);
            } finally {
                MAIN.removeCallbacks(this);
                MAIN.postDelayed(this, POLL_MS);
            }
        }
    };

    private PillController() {
    }

    static void start(Context ctx, ClassLoader cl) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        sCtx = app != null ? app : ctx;
        if (cl != null && sCl != cl) {
            sCl = cl;
            sGetRunningTask = null;
            sInstance = null;
        }
        loadConfig(true);
        if (!sStarted) {
            sStarted = true;
            MAIN.removeCallbacks(POLL);
            MAIN.postDelayed(POLL, POLL_MS);
        }
        XLog.i("started enabled=" + sCfgEnabled + " home=" + HOME
                + " fade=" + sFadeMs + "ms");
    }

    /** onDraw 里调用：true 表示这一帧完全不用画（已经透明） */
    static boolean shouldSkipDraw(View v) {
        remember(v);
        return sCfgEnabled && sAlpha <= 0.01f;
    }

    /** onDraw 里调用：本帧应该用的透明度（1=不透明） */
    static float alphaFactor() {
        return sCfgEnabled ? sAlpha : 1f;
    }

    /** TaskStackChangeListener 回调（主线程），快路径 */
    static void onTaskMoved(ActivityManager.RunningTaskInfo info) {
        if (info == null) return;
        String pkg = pkgOf(info);
        if (pkg == null) return;
        apply(pkg, "fast");
    }

    private static String pkgOf(ActivityManager.RunningTaskInfo info) {
        try {
            if (info.topActivity != null) return info.topActivity.getPackageName();
            if (info.baseActivity != null) return info.baseActivity.getPackageName();
            Object ci = getField(info, "topActivityInfo");
            if (ci instanceof android.content.pm.ActivityInfo) {
                return ((android.content.pm.ActivityInfo) ci).packageName;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static void remember(View v) {
        synchronized (VIEWS) {
            for (int i = VIEWS.size() - 1; i >= 0; i--) {
                View w = VIEWS.get(i).get();
                if (w == null) {
                    VIEWS.remove(i);
                } else if (w == v) {
                    return;
                }
            }
            VIEWS.add(new WeakReference<>(v));
        }
    }

    private static void invalidateAll() {
        synchronized (VIEWS) {
            for (int i = VIEWS.size() - 1; i >= 0; i--) {
                View w = VIEWS.get(i).get();
                if (w == null) {
                    VIEWS.remove(i);
                    continue;
                }
                try {
                    w.invalidate();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private static void tick() {
        loadConfig(false);
        if (!sCfgEnabled) {
            if (sAlpha < 1f) animateAlpha(1f);
            return;
        }
        if (!interactive()) return;
        String pkg = topPackage();
        if (pkg != null) apply(pkg, "poll");
    }

    private static void apply(String pkg, String from) {
        if (pkg.equals(sTopPkg)) return;
        sTopPkg = pkg;
        boolean hide;
        synchronized (HOME) {
            hide = sCfgEnabled && HOME.contains(pkg);
        }
        boolean changed = hide != sHide;
        sHide = hide;
        if (changed) {
            XLog.i("[" + from + "] top=" + pkg + " hide=" + hide);
            animateAlpha(hide ? 0f : 1f);
        }
    }

    /** 把横条透明度平滑过渡到 target，每帧重绘 */
    private static void animateAlpha(final float target) {
        MAIN.post(() -> {
            if (Math.abs(sAlpha - target) < 0.01f) {
                sAlpha = target;
                invalidateAll();
                return;
            }
            cancelAnim();
            final float from = sAlpha;
            if (sFadeMs <= 0) {
                sAlpha = target;
                invalidateAll();
                return;
            }
            ValueAnimator a = ValueAnimator.ofFloat(0f, 1f);
            a.setDuration(sFadeMs);
            a.setInterpolator(new DecelerateInterpolator(1.4f));
            a.addUpdateListener(anim -> {
                float f = (float) anim.getAnimatedValue();
                sAlpha = from + (target - from) * f;
                invalidateAll();
            });
            a.addListener(new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(android.animation.Animator anim) {
                    sAlpha = target;
                    invalidateAll();
                    sAnim = null;
                }
            });
            sAnim = a;
            a.start();
        });
    }

    private static void cancelAnim() {
        if (sAnim != null) {
            try {
                sAnim.cancel();
            } catch (Throwable ignored) {
            }
            sAnim = null;
        }
    }

    private static boolean interactive() {
        try {
            PowerManager pm = (PowerManager) sCtx.getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable t) {
            return true;
        }
    }

    private static void loadConfig(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - sCfgStamp < CFG_TTL_MS) return;
        sCfgStamp = now;
        try {
            sCfgEnabled = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_ENABLED, 1) != 0;
        } catch (Throwable t) {
            sCfgEnabled = true;
        }
        try {
            int ms = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_FADE, Config.DEFAULT_FADE);
            sFadeMs = Math.max(0, Math.min(ms, Config.MAX_FADE));
        } catch (Throwable t) {
            sFadeMs = Config.DEFAULT_FADE;
        }
        Set<String> pkgs = new HashSet<>();
        try {
            String raw = Settings.Global.getString(sCtx.getContentResolver(), Config.KEY_PKGS);
            if (raw == null || raw.trim().isEmpty()) raw = Config.DEFAULT_PKGS;
            for (String s : raw.split("[,\\s]+")) {
                s = s.trim();
                if (!s.isEmpty()) pkgs.add(s);
            }
        } catch (Throwable t) {
            pkgs.add(Config.DEFAULT_PKGS);
        }
        if (pkgs.isEmpty()) pkgs.add(Config.DEFAULT_PKGS);
        synchronized (HOME) {
            HOME.clear();
            HOME.addAll(pkgs);
        }
    }

    /** 优先走 SystemUI 自带的 ActivityManagerWrapper（它有 REAL_GET_TASKS 权限） */
    private static String topPackage() {
        String p = viaWrapper();
        if (p != null) return p;
        return viaActivityManager();
    }

    private static String viaWrapper() {
        if (sCl == null) return null;
        try {
            Class<?> c = Class.forName(
                    "com.android.systemui.shared.system.ActivityManagerWrapper", false, sCl);
            if (sInstance == null) {
                Field f = c.getDeclaredField("sInstance");
                f.setAccessible(true);
                sInstance = f.get(null);
            }
            if (sInstance == null) return null;
            if (sGetRunningTask == null) {
                Method m = c.getDeclaredMethod("getRunningTask");
                m.setAccessible(true);
                sGetRunningTask = m;
            }
            Object task = sGetRunningTask.invoke(sInstance);
            if (task instanceof ActivityManager.RunningTaskInfo) {
                return pkgOf((ActivityManager.RunningTaskInfo) task);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    @SuppressWarnings("deprecation")
    private static String viaActivityManager() {
        try {
            ActivityManager am = (ActivityManager) sCtx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
            if (tasks != null && !tasks.isEmpty()) return pkgOf(tasks.get(0));
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object getField(Object o, String name) {
        try {
            Field f = o.getClass().getField(name);
            return f.get(o);
        } catch (Throwable ignored) {
        }
        try {
            Field f = o.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(o);
        } catch (Throwable ignored) {
        }
        return null;
    }
}
