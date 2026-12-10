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
 * LSPosed 閸忋儱褰涢妴鍌欑稊閻劌鐓欓崣顏堟付鐟?com.android.systemui閵? *
 * 閸忔娊鏁悙鐧哥窗
 *  - 鐏忓繑铆閺?= NavigationHandle閿涘湚yperOS 閸?onDraw 闁插瞼鏁?drawRoundRect 閻紮绱氶敍? *    QuickswitchOrientedNavHandle 缂佈勫鐎瑰啫鑻熼柌宥呭晸 onDraw閿涘奔琚辨稉顏堝厴鐟曚焦瀚ら妴? *  - 濡楀矂娼?鎼存梻鏁ら崚鍥ㄥ床閺冩湹绗夐弰顖溾€栭崚鍥风礉閼板本妲搁幎濠勬暰缁楁棃顤侀懝鑼畱 alpha 娴?1 鏉╃偟鐢荤紓鈺佸煂 0閿涘牊鍨ㄩ崣宥呮倻閿涘绱? *    濮ｅ繐鎶?invalidate 闁插秶绮敍灞借埌閹存劙鈧繑妲戞惔锔界瑤閸欐ǜ鈧? */
public class Hook implements IXposedHookLoadPackage {

    private static final String PKG_SYSTEMUI = "com.android.systemui";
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
        if (lpparam == null || !PKG_SYSTEMUI.equals(lpparam.packageName)) return;

        XLog.i("loaded in " + lpparam.packageName + " sdk=" + Build.VERSION.SDK_INT
                + " process=" + lpparam.processName);

        hookOnDraw(lpparam, CLS_HANDLE);
        hookOnDraw(lpparam, CLS_QS_HANDLE);
        hookTaskStackListener(lpparam);
        hookContextForConfig(lpparam);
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
     * 閹跺﹤鐨Ο顏呮蒋閻㈣崵鐟惃鍕偓蹇旀鎼达箒顔曢幋?a閵?     *
     * NavigationHandle 閻?mPaint閿涘潐rawRoundRect 閻ㄥ嫬鏁稉鈧悽鑽ょ應閿涘鏁鹃柇锝夘暭閼宠泛娉妴?     * 閸欘亞缂夐弨楣冾杹閼?alpha 娴兼碍濡搁妴灞藉磹闁繑妲戦惂鐣屼紗閵嗗秴褰夐幋鎰┾偓灞藉磹闁繑妲戞鎴欌偓宥忕礉
     * 閹碘偓娴犮儴绻栭柌灞炬暭 Paint 閼奉亣闊╅惃?alpha閿涘牊鏆ｉ弨顖滄暰缁楁梻娈戞稉宥夆偓蹇旀鎼达讣绱氶敍?     * 妫版粏澹?RGB 閸滃苯鐣犻懛顏勭敨閻?alpha 闁垝绗夐崝銊ｂ偓?     */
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

    /** 鐎瑰苯鍙忛弰鍓с仛閺冭埖濡搁悽鑽ょ應閹垹顦查崢鐔哥壉 */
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
     * 韫囶偉鐭惧鍕剁窗SystemUI 閼奉亜绻佸▔銊ュ斀娴?TaskStackListener閿?     * 娴犺濮熼崚鍥у煂閸撳秴褰撮弮鎯板厴缁斿鍩㈤幏鍨煂 topActivity閿涘苯鍨忓宀勬桨/閸掑洤绨查悽銊╂祩瀵ゆ儼绻滈妴?     */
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

    /** 閹?SystemUI 閻?Context 娴溿倗绮伴幒褍鍩楅崳顭掔礄鐠?Settings.Global 娑撳骸褰囨い璺虹湴娴犺濮熼敍?*/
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
