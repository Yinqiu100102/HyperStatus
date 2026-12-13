package btm.m.hyperstatus;

import android.app.ActivityManager;
import android.content.Context;
import android.graphics.Canvas;
import android.os.Build;
import android.view.View;

import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed 模块入口，只处理 com.android.systemui。
 *
 * 两件事：
 *  - 手势小横条：NavigationHandle 在 HyperOS 上用 onDraw 里的 drawRoundRect 画那颗胶囊，
 *    QuickswitchOrientedNavHandle 是它的变体，同样有 onDraw；控住 mPaint 的 alpha 就等于控住透明度。
 *  - 淡入淡出：用一个 ValueAnimator 把 alpha 从 1 连续变到 0（或反过来），
 *    每帧 invalidate 让 onDraw 重画，形成真正的渐变。
 */
public class Hook implements IXposedHookLoadPackage {

    private static final String PKG_SYSTEMUI = "com.android.systemui";
    /** system_server 的包名就是 android */
    private static final String PKG_ANDROID = "android";
    private static final String CLS_HANDLE =
            "com.android.systemui.navigationbar.gestural.NavigationHandle";
    private static final String CLS_QS_HANDLE =
            "com.android.systemui.navigationbar.gestural.QuickswitchOrientedNavHandle";
    private static final String CLS_TASK_LISTENER =
            "com.android.systemui.shared.system.TaskStackChangeListener";

    private static boolean sHooked;
    private static int sHookCount;
    private static long sLastLog;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null) return;

        // 系统服务：状态栏跟随（OS4 上没有第二块状态栏窗口，走镜像复制条跟随，见 FollowNative）
        if (PKG_ANDROID.equals(lpparam.packageName)) {
            hookSystemServer(lpparam);
            return;
        }

        if (!PKG_SYSTEMUI.equals(lpparam.packageName)) return;

        XLog.i("loaded in " + lpparam.packageName + " sdk=" + Build.VERSION.SDK_INT
                + " process=" + lpparam.processName);

        try {
            FollowAppBar.install(lpparam.classLoader);
        } catch (Throwable t) {
            XLog.e("install app bar", t);
        }
        try {
            FollowAppBar.hookAppearanceReceiver(lpparam.classLoader, (android.content.Context) null);
        } catch (Throwable t) {
            XLog.e("hook appearance receiver", t);
        }
        hookOnDraw(lpparam, CLS_HANDLE);
        hookOnDraw(lpparam, CLS_QS_HANDLE);
        hookTaskStackListener(lpparam);
        hookContextForConfig(lpparam);
    }

    /**
     * system_server 侧的入口。
     *
     * 关键：**不能**在 handleLoadPackage 里直接干活，也不要碰 ActivityThread.systemMain()。
     * 那个时机 system_server 还在 startOtherServices / installSystemProviders，
     * 任何提前建 ActivityThread 的行为都会让 provider 安装失败、system_server 崩溃重启。
     * 所以等 Application.onCreate —— 那时启动序列已经走完，拿到的也是真正的系统 Context。
     */
    private void hookSystemServer(final XC_LoadPackage.LoadPackageParam lpparam) {
        // 状态栏跟随：OS4 的 SystemUI 不再创建第二块状态栏窗口，原生 BarFollowAnimation
        // 整段是死代码；这里改用 SurfaceControl 镜像复制条跟随（详见 FollowNative 注释）。
        // 启动必须放到 Application.onCreate —— 那时 system_server 的启动序列已走完，
        // 拿到的才是真正的系统 Context；更早的动作（尤其 ActivityThread.systemMain()）
        // 会让 provider 安装失败、system_server 无限崩溃重启。
        try {
            XposedHelpers.findAndHookMethod("android.app.Application", lpparam.classLoader,
                    "onCreate", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                FollowNative.start(lpparam.classLoader,
                                        (Context) param.thisObject);
                            } catch (Throwable t) {
                                XLog.e("follow native start", t);
                            }
                        }
                    });
            XLog.i("system server: waiting for Application.onCreate");
        } catch (Throwable t) {
            XLog.e("hook system server", t);
        }
    }

    private void hookOnDraw(XC_LoadPackage.LoadPackageParam lpparam, String className) {
        try {
            XposedHelpers.findAndHookMethod(className, lpparam.classLoader, "onDraw",
                    Canvas.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            try {
                                View v = (View) param.thisObject;
                                if (PillController.shouldSkipDraw(v)) {
                                    param.setResult(null);
                                    return;
                                }
                                float a = PillController.alphaFactor();
                                if (a < 0.999f) {
                                    applyPaintAlpha(v, a);
                                } else {
                                    restorePaint(v);
                                }
                            } catch (Throwable t) {
                                XLog.e("onDraw", t);
                            }
                        }
                    });
            XLog.i("hooked " + className + "#onDraw");
            sHooked = true;
            sHookCount++;
        } catch (Throwable t) {
            XLog.e("hook " + className + " failed", t);
        }
    }

    /**
     * 直接改 NavigationHandle 的 mPaint 透明度（a）。
     *
     * NavigationHandle 用 mPaint 画 drawRoundRect 的圆角矩形，改它的 alpha 即可。
     * 但这里不能每次都从当前值开始乘——已经淡出过的 paint 再乘一次会越乘越小，
     * 所以要记住每个 View 的原始 Paint alpha，永远以基准值乘 a。
     * 好处是只改 alpha，RGB 颜色不动。
     */
    private static void applyPaintAlpha(View v, float a) {
        try {
            android.graphics.Paint p = (android.graphics.Paint)
                    XposedHelpers.getObjectField(v, "mPaint");
            if (p == null) return;

            Integer base = sBasePaintAlpha.get(v);
            if (base == null) {
                base = p.getAlpha();
                sBasePaintAlpha.put(v, base);
            }
            p.setAlpha(Math.max(0, Math.min(255, Math.round(base * a))));

            long now = System.currentTimeMillis();
            if (now - sLastLog > 150) {
                sLastLog = now;
                XLog.i("fade a=" + String.format("%.3f", a)
                        + " paintAlpha=" + p.getAlpha() + "/" + base
                        + " color=" + Integer.toHexString(p.getColor()));
            }
        } catch (Throwable t) {
            XLog.e("applyPaintAlpha", t);
        }
    }

    /** 恢复到原始透明度（功能关闭或需要完全显示时） */
    private static void restorePaint(View v) {
        try {
            Integer base = sBasePaintAlpha.get(v);
            if (base == null) return;
            android.graphics.Paint p = (android.graphics.Paint)
                    XposedHelpers.getObjectField(v, "mPaint");
            if (p != null && p.getAlpha() != base) p.setAlpha(base);
        } catch (Throwable ignored) {
        }
    }

    private static final java.util.WeakHashMap<View, Integer> sBasePaintAlpha =
            new java.util.WeakHashMap<>();

    /**
     * 顶层应用变化：SystemUI 里的 TaskStackChangeListener，
     * 每次有任务切到前台就回调，比轮询快，用它拿 topActivity 判断桌面/应用。
     */
    private void hookTaskStackListener(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod(CLS_TASK_LISTENER, lpparam.classLoader,
                    "onTaskMovedToFront", ActivityManager.RunningTaskInfo.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                ActivityManager.RunningTaskInfo info =
                                        (ActivityManager.RunningTaskInfo) param.args[0];
                                PillController.onTaskMoved(info);
                            } catch (Throwable t) {
                                XLog.e("onTaskMovedToFront", t);
                            }
                        }
                    });
            XLog.i("hooked " + CLS_TASK_LISTENER + "#onTaskMovedToFront");
        } catch (Throwable t) {
            XLog.e("hook task listener failed", t);
        }
    }

    /** 拿到 SystemUI 的 Context 后启动各控制器（配置读 Settings.Global） */
    private void hookContextForConfig(XC_LoadPackage.LoadPackageParam lpparam) {
        try {
            XposedHelpers.findAndHookMethod("android.app.Application", lpparam.classLoader,
                    "onCreate", new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                PillController.start((Context) param.thisObject,
                                        lpparam.classLoader);
                            } catch (Throwable t) {
                                XLog.e("start controller", t);
                            }
                            try {
                                StatusBarController.start((Context) param.thisObject,
                                        lpparam.classLoader);
                            } catch (Throwable t) {
                                XLog.e("start status bar controller", t);
                            }
                            try {
                                // 把「模块真的活在 SystemUI 里」这件事告诉应用侧。
                                // 单独 try：状态通道不能因为控制器出问题而一起挂掉
                                HookStatus.install((Context) param.thisObject, sHookCount);
                            } catch (Throwable t) {
                                XLog.e("install hook status", t);
                            }
                        }
                    });
        } catch (Throwable t) {
            XLog.e("hook Application failed", t);
            try {
                android.app.Application app = android.app.AndroidAppHelper.currentApplication();
                try {
                    PillController.start(app, lpparam.classLoader);
                } catch (Throwable ignored) {
                }
                try {
                    StatusBarController.start(app, lpparam.classLoader);
                } catch (Throwable ignored) {
                }
                HookStatus.install(app, sHookCount);
            } catch (Throwable ignored) {
            }
        }
        XposedBridge.log("HidePill: hook install finished, hooked=" + sHooked
                + " count=" + sHookCount);
    }
}
