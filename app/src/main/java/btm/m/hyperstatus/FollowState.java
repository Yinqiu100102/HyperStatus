package btm.m.hyperstatus;

import android.content.Context;
import android.provider.Settings;

import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * OS4 新增、3.0 不存在的状态栏跟随手势状态：13/14/15。
 *
 * <p>对照结果：
 * <ul>
 *   <li>3.0 的 WM Shell 在 SystemUI 里，{@code RecentsTransitionHandler} 没有
 *       {@code onGestureStateUpdated} 包装器，直接把 WM 回调交给桌面；
 *       3.0 的 {@code BarFollowAnimationImpl$8} 状态机只定义 0..12。</li>
 *   <li>4.0 把 WM Shell 拆到 {@code Miui-WindowManager-Shell.jar}，并新增
 *       MultipleSplit（3.0 没有）。4.0 的 {@code RecentsTransitionHandler$1}
 *       会处理 13/14/15 并继续把原值转发给 WM。</li>
 *   <li>4.0 的 {@code BarFollowAnimationImpl} 仍然只认 0..12：13/14/15 落进默认分支，
 *       却会被 {@code shouldHandleStatusBarAnimation()} 当成正常应用状态。
 *       实测日志中快速打断失效就从 st13/14/15 开始。</li>
 * </ul>
 *
 * <p>3.0 没有这些状态；这里把 4.0 最近任务新增状态映射回 3.0 桌面实际会发的值：
 * <ul>
 *   <li>13 (RECENTS_CARD_TO_APP) → 7 (noStartActivityAppOpen)：3.0 点击最近任务卡片
 *       进入应用时发出的是 7。</li>
 *   <li>15 (TO_RECENTS_STACKED) → 0 (toRecents)：3.0 进入最近任务（包括堆叠布局）
 *       统一发 0。</li>
 *   <li>14 (WALLPAPER_BLUR_READY) → 3 (crossSafeArea)：3.0 最近任务手势越过安全区
 *       时发 3，4.0 的 14 是进入最近任务手势的就绪节点。</li>
 * </ul>
 * 4.0 Shell 自己的 MultipleSplit UI 逻辑不受影响；最近任务页面本体在 4.0 是
 * Flutter 版 MiuiHome，不在本模块的 SystemUI 作用域内，能还原的是系统 UI/WM 的
 * 状态契约与窗口控制器层。
 *
 * <p>4.0 added extra homeTaskonTop gates, while its implementation still uses the
 * 3.0 `mHomeTask.isVisible()`. On Android 17 home task can be visible-but-not-top
 * while an app holds focus, so this class tightens it to `isVisible && isOnTop`.
 */
final class FollowState {

    private static final String IMPL = "com.android.server.wm.BarFollowAnimationImpl";

    private static volatile boolean sInstalled;
    private static volatile ClassLoader sCl;
    private static volatile Context sCtx;
    private static volatile int sDropped;
    private static volatile int sMapped;
    private static volatile int sHomeTop;
    private static volatile int sFail;
    private static volatile String sErr = "-";

    private FollowState() {
    }

    static void install(ClassLoader cl, Context ctx) {
        if (sInstalled) return;
        sInstalled = true;
        sCl = cl;
        sCtx = ctx;
        try {
            Class<?> impl = XposedHelpers.findClassIfExists(IMPL, sCl);
            Class<?> info = XposedHelpers.findClassIfExists(
                    "android.window.TransitionInfo", sCl);
            if (impl == null || info == null) {
                sErr = "no-class";
                return;
            }
            Method m = impl.getDeclaredMethod("updateBarState", info, int.class);
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam p) {
                    if (!enabled()) return;
                    try {
                        int state = ((Integer) p.args[1]).intValue();
                        if (state == 13) {
                            // 3.0 桌面点最近任务卡片进应用时发的是 noStartActivityAppOpen(7)，
                            // 4.0 新状态 13 就是 RECENTS_CARD_TO_APP；映射回 3.0 的 7。
                            p.args[1] = Integer.valueOf(7);
                            sMapped++;
                            FollowNative.event("fz13>7");
                        } else if (state == 14) {
                            // 3.0 最近任务手势越过安全区时发 crossSafeArea(3)，4.0 新状态
                            // 14（WALLPAPER_BLUR_READY）是进入最近任务手势的就绪节点；
                            // 映射回 3.0 的 3。
                            p.args[1] = Integer.valueOf(3);
                            sMapped++;
                            FollowNative.event("fz14>3");
                        } else if (state == 15) {
                            // 3.0 进入最近任务发 toRecents(0)，4.0 新状态 15 是
                            // TO_RECENTS_STACKED；映射回 3.0 的 0。
                            p.args[1] = Integer.valueOf(0);
                            sMapped++;
                            FollowNative.event("fz15>0");
                        } else if (state > 12) {
                            // 其余未知 >12 直接吞掉，不写 mStatusState。
                            p.setResult(null);
                            sDropped++;
                            FollowNative.event("fz" + state);
                        }
                    } catch (Throwable t) {
                        sFail++;
                        sErr = "drop:" + t.getClass().getSimpleName();
                    }
                }
            });
        } catch (Throwable t) {
            sErr = "hook:" + t.getClass().getSimpleName();
        }

        try {
            Class<?> ctl = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.MiuiStatusBarController", sCl);
            if (ctl != null) {
                Method m = ctl.getDeclaredMethod("homeTaskonTop");
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam p) {
                        if (!enabled()) return;
                        try {
                            Object home = XposedHelpers.getObjectField(
                                    p.thisObject, "mHomeTask");
                            boolean r = home != null
                                    && Boolean.TRUE.equals(XposedHelpers.callMethod(
                                            home, "isVisible"))
                                    && Boolean.TRUE.equals(XposedHelpers.callMethod(
                                            home, "isOnTop"));
                            if (r) sHomeTop++;
                            p.setResult(Boolean.valueOf(r));
                        } catch (Throwable t) {
                            sFail++;
                            sErr = "homeTop:" + t.getClass().getSimpleName();
                        }
                    }
                });
            }
        } catch (Throwable t) {
            sErr = "hookHome:" + t.getClass().getSimpleName();
        }
        XLog.i("FollowState installed dropped=" + sDropped + " err=" + sErr);
    }

    private static boolean enabled() {
        try {
            Context ctx = sCtx;
            if (ctx == null) return false;
            return Settings.Global.getInt(ctx.getContentResolver(),
                    Config.KEY_FOLLOW, 0) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    static String summary() {
        return "fz=" + (sInstalled ? 1 : 0)
                + " fzD=" + sDropped
                + " fzM=" + sMapped
                + " fzT=" + sHomeTop
                + " fzF=" + sFail
                + " fzE=" + sErr;
    }
}
