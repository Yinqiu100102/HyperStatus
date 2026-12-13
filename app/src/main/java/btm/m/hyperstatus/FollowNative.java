package btm.m.hyperstatus;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 状态栏跟随应用动画（澎湃 3.0 的效果，在 OS4 上用镜像复制条实现）。
 *
 * <h3>为什么不用 3.0 原生那套</h3>
 * 3.0 在 WM 里同时存在两块状态栏窗口：mStatusBar[0] 归桌面、mStatusBar[1]（title 末位 1）归应用任务。
 * 开合应用时 MiuiStatusBarController 把 home 栏 reparent 到 Task.getStatusBarParent()，
 * 再对两块栏做 alpha 插值（animateStatusBarTo）。
 *
 * OS4 的 SystemUI 只创建一块状态栏窗口，mStatusBar[1] 永远为 null，于是
 * startStatusBarAnimation 的 isTaskBarReady() 和 animateStatusBarTo 的
 * MULTIS_STATUSBAR_ENABLED() 门控把整段逻辑 return 掉 —— 原生跟随是死代码，
 * 只靠 system_server 无法复活（要复活必须重写 SystemUI 侧第二块栏窗口）。
 *
 * <h3>镜像跟随</h3>
 * <pre>
 *   mirror = SurfaceControl.mirrorSurface(状态栏表面)       // 复制一份状态栏内容
 *   tx.reparent(mirror, 本次过渡里应用窗口的 leash)          // 成为应用窗口的子层
 *   tx.show / setAlpha(1) / setLayer(MAX) / setPosition(...)
 *   tx.setPosition(状态栏表面, -10000, -10000)              // 真栏同帧移出屏幕
 * </pre>
 * 复制体是应用窗口的子表面，WM 每帧给窗口写动画矩阵时它自然跟着缩放/位移；
 * 打开、关闭、手势回退同一套几何，不用自己算插值。
 * 真栏用「移出屏幕」而不是改 alpha：真栏 alpha 由 WM/SystemUI 每帧写，我们写必然打架（顶部闪）。
 *
 * <h3>挂载入口（本机实测）</h3>
 * <ul>
 *   <li>{@code Transition#onTransactionReady(int, SurfaceControl.Transaction)}：主入口。
 *       这个 ROM 的签名只给事务、不给 TransitionInfo，但 Transition 自己带着
 *       {@code mChanges}（活的 ArrayMap）、{@code mOnTopDisplayAtReady}（DisplayContent）、
 *       {@code mRecentsDisplayId}，够还原 HBF 的全部判据。</li>
 *   <li>{@code SurfaceAnimator#startAnimation}：兜底。冷启动等场景不一定有 mChanges 可用，
 *       窗口级动画仍会经过这里，能直接拿到被动画的窗口表面。</li>
 * </ul>
 *
 * 收尾：SurfaceAnimator 动画结束回调 / Transition.finishTransition / legacyRestoreNavigationBarFromApp，
 * 另外还有 900ms 定时器和 2.5s 看门狗，保证真栏绝不会留在屏幕外。
 */
public final class FollowNative {

    /**
     * 原生双栏模式：第二块状态栏窗口建起来之后，跟随交给 MIUI 原生
     * MiuiStatusBarController（reparentStausBarToAppTask + animateStatusBarTo），
     * 旧的「镜像挂应用窗口」路径必须关掉，否则同一时刻会有两块栏。
     */
    private static volatile boolean sNativeMode = true;
    /**
     * 小横条镜像跟随开关。
     *
     * 实测把真导航栏 alpha 藏起来之后收尾不可靠（WM 不会把容器 alpha 写回），
     * 小横条会永久消失，所以先停用。小横条的跟随后面按状态栏同一套「原生双栏」思路再做。
     */
    private static final boolean NAV_MIRROR_FOLLOW = true;
    private static final int COPY_LAYER = 0x7fffffff;
    private static final int OFFSCREEN = -10000;
    /** 同一段动画里不重复挂载。 */
    private static final long REATTACH_GUARD_MS = 1200L;
    /** 挂上之后最迟什么时候强制收尾（兜底）。 */
    private static final long SAFETY_MS = 1200L;
    /** 兜底超时：超过这个时间还没收到收尾事件就直接还原。 */
    private static final long ACTIVE_TIMEOUT_MS = 2500L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static ClassLoader sCl;
    private static Context sCtx;
    private static volatile boolean sHooked;

    // ---------------- 状态栏窗口：只能在 addWindowLw 那一刻抓到 ----------------
    private static volatile Object sStatusWindow;
    private static volatile Object sAppWindow;
    private static volatile String sCapture = "-";

    // ---------------- 复制体 ----------------
    private static volatile Object sMirror;
    private static volatile Object sMirrorSource;
    /** 当前跟随：{mirror, statusSurface, lastLayer, posX, posY, time, tag} */
    private static volatile Object[] sActive;

    // ---------------- 诊断 ----------------
    private static volatile int sAttachCount;
    private static volatile int sRestoreCount;
    private static volatile int sFailCount;
    private static volatile int sAnimCount;
    private static volatile int sAnimEnd;
    private static volatile String sLastErr = "-";
    private static volatile String sLastBranch = "-";
    private static volatile String sAnimTarget = "-";
    private static volatile String sSeen = "-";
    private static volatile String sSigs = "-";
    /** 最近 4 条事件（环形覆盖），diag 里一起报，免得只看最后一条。 */
    private static final String[] EVENTS = new String[4];
    private static volatile int sEventIdx;

    private static void event(String msg) {
        try {
            EVENTS[sEventIdx++ & 3] = msg;
        } catch (Throwable ignored) {
        }
    }

    private static String eventRing() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 4; i++) {
            String v = EVENTS[(sEventIdx + i) & 3];
            if (v == null) continue;
            if (sb.length() > 0) sb.append('|');
            sb.append(v);
        }
        return sb.length() == 0 ? "-" : sb.toString();
    }
    private static volatile boolean sDumped;
    // ---- 原生双栏探针 ----
    private static volatile int sMultiGate;      // MULTIS_STATUSBAR_ENABLED 被调用次数
    private static volatile int sStartBar;       // startStatusBarAnimation 调用次数
    private static volatile int sUpdateState;    // updateBarState 调用次数
    private static volatile int sSysWinAdded;    // onSystemWindowAdded 调用次数
    private static volatile String sNativeErr = "-";
    private static volatile int sRoute;   // 外观路由纠偏次数
    // ---- 原生控制器探针（MiuiStatusBarController）----
    private static volatile int sAnimTo;      // animateStatusBarTo
    private static volatile int sReparent;    // reparentStausBarToAppTask
    private static volatile int sBarAlpha;    // updateBarAlpha / updateStatusBarAlpha
    private static volatile int sUpdStatus;   // updateStatusBar
    private static volatile Object sAppBarWindow;   // type=2041 的第二块栏窗口
    private static volatile Object sDisplayPolicy;
    /** 本次过渡的目标 Task（ChangeInfo.mContainer），其 mNavBarParent 就是 3.0 用的导航栏容器。 */
    private static volatile Object sTargetTask;
    private static volatile String sNavParentInfo = "-";
    /** 自建的「每任务导航栏容器」（3.0 CreateBarRunnable 的等价物）。 */
    private static volatile Object sNavTaskContainer;
    private static volatile Object sNavTaskContainerParent;
    /** 方法名 -> 调用次数（只统计 MiuiStatusBarController / BarFollowAnimationImpl）。 */
    private static final java.util.Map<String, int[]> sCallCount =
            new java.util.concurrent.ConcurrentHashMap<>();
    private static volatile String sAppBarPrep = "-";
    // ---- 小横条（导航栏）跟随 ----
    private static volatile Object sNavWindow;      // type=2019 导航栏窗口
    private static volatile Object sNavMirror;      // 导航栏镜像
    private static volatile Object sNavMirrorSource;
    /** 当前跟随的导航栏记录：{mirror, navSurface, lastLayer, posX, posY, time} */
    private static volatile Object[] sNavActive;
    private static volatile int sNavAtt;
    private static volatile String sNavBranch = "-";

    private FollowNative() {
    }

    // ================================================================ 安装

    static void start(ClassLoader cl, Context ctx) {
        sCl = cl;
        sCtx = ctx;
        if (sHooked) return;
        try {
            hookStatusWindowCapture();
        } catch (Throwable t) {
            XLog.e("follow capture", t);
        }
        try {
            hookTransitionReady();
        } catch (Throwable t) {
            XLog.e("follow ready", t);
        }
        try {
            hookSurfaceAnimator();
        } catch (Throwable t) {
            XLog.e("follow animator", t);
        }
        try {
            hookRestorePoints();
        } catch (Throwable t) {
            XLog.e("follow restore", t);
        }
        try {
            hookNativeFollow();
        } catch (Throwable t) {
            XLog.e("follow native probe", t);
        }
        try {
            hookAppearance();
        } catch (Throwable t) {
            XLog.e("follow appearance", t);
        }
        sHooked = true;
        XLog.i("follow hooked capture=" + sCapture + " sigs=" + sSigs);
        startWatchdog();
        startDiagLoop();
        healNavBar();
    }

    /** 状态栏 WindowState：本机 DisplayPolicy.getStatusBar() / mStatusBar[] 全为 null，只能当场抓。 */
    private static void hookStatusWindowCapture() {
        Class<?> dp = XposedHelpers.findClassIfExists("com.android.server.wm.DisplayPolicy", sCl);
        if (dp == null) return;
        XposedBridge.hookAllMethods(dp, "addWindowLw", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object win = param.args != null && param.args.length > 0 ? param.args[0] : null;
                    if (win == null) return;
                    Object attrs = field(win, "mAttrs");
                    int type = attrs == null ? -1 : intOf(field(attrs, "type"));
                    sDisplayPolicy = param.thisObject;
                    if (type == 2000) {
                        sStatusWindow = win;
                        sCapture = "addWindowLw";
                        XLog.i("follow: status bar window captured");
                    } else if (type == 2041) {
                        sAppBarWindow = win;
                        XLog.i("follow: APP bar window (2041) captured");
                        // 第二块栏注册进来之后，把它从这里"交给"原生控制器：
                        // 填控制器缓存 + 放开可见性 + 让 WM 重新走一遍 system bar 属性
                        MAIN.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                prepareAppBar();
                            }
                        }, 300L);
                    } else if (type == 2019) {
                        sNavWindow = win;
                        XLog.i("follow: nav bar window (2019) captured");
                    } else if (type == 1) {
                        sAppWindow = win;
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        XposedBridge.hookAllMethods(dp, "removeWindowLw", new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Object win = param.args != null && param.args.length > 0 ? param.args[0] : null;
                    if (win != null && win == sStatusWindow) {
                        sStatusWindow = null;
                        sCapture = "removed";
                    }
                } catch (Throwable ignored) {
                }
            }
        });
        if (sCapture.equals("-")) sCapture = "hooked";
    }

    /** 主入口：过渡事务就绪时挂复制体（3.0 的原生跟随也挂在这个时机）。 */
    private static void hookTransitionReady() {
        Class<?> tr = XposedHelpers.findClassIfExists("com.android.server.wm.Transition", sCl);
        if (tr == null) {
            sSigs = "no-Transition";
            return;
        }
        StringBuilder sigs = new StringBuilder();
        Method[] ms = tr.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            if (!m.getName().equals("onTransactionReady")) continue;
            Class<?>[] pt = m.getParameterTypes();
            if (sigs.length() > 0) sigs.append(';');
            sigs.append('(');
            for (int k = 0; k < pt.length; k++) {
                if (k > 0) sigs.append(',');
                sigs.append(pt[k].getSimpleName());
            }
            sigs.append(')');
            try {
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            Object tx = null;
                            Object[] a = param.args;
                            if (a != null) {
                                for (int j = 0; j < a.length; j++) {
                                    Object v = a[j];
                                    if (v != null && v.getClass().getName().startsWith(
                                            "android.view.SurfaceControl$Transaction")) {
                                        tx = v;
                                        break;
                                    }
                                }
                            }
                            onReady(param.thisObject, tx);
                        } catch (Throwable t) {
                            sFailCount++;
                            sLastErr = "ready:" + shortOf(t);
                        }
                    }
                });
            } catch (Throwable ignored) {
            }
        }
        sSigs = sigs.length() == 0 ? "none" : sigs.toString();
    }

    /** 兜底入口：窗口级动画（冷启动等场景 mChanges 可能不齐）。 */
    private static void hookSurfaceAnimator() {
        Class<?> sa = XposedHelpers.findClassIfExists("com.android.server.wm.SurfaceAnimator", sCl);
        if (sa == null) return;
        Method[] ms = sa.getDeclaredMethods();
        for (int i = 0; i < ms.length; i++) {
            final Method m = ms[i];
            if (m.getName().equals("startAnimation")) {
                try {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                Object tx = null;
                                Object[] a = param.args;
                                if (a != null) {
                                    for (int j = 0; j < a.length; j++) {
                                        Object v = a[j];
                                        if (v != null && v.getClass().getName().startsWith(
                                                "android.view.SurfaceControl$Transaction")) {
                                            tx = v;
                                            break;
                                        }
                                    }
                                }
                                onAnimStart(param.thisObject, tx);
                            } catch (Throwable t) {
                                sFailCount++;
                                sLastErr = "anim:" + shortOf(t);
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            } else if (m.getName().equals("onAnimationFinished")
                    || m.getName().equals("cancel")
                    || m.getName().equals("cancelAnimation")) {
                try {
                    m.setAccessible(true);
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            sAnimEnd++;
                            final Object animator = param.thisObject;
                            MAIN.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    restore("animEnd", animator);
                                }
                            }, 40L);
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        }
    }

    /**
     * 第二块栏注册进来后必须补的三件事（照参考实现 ServerBarPreparedWindow 的做法）：
     *
     * 1. {@code MiuiStatusBarController#updateStatusBar()} —— 把新窗口的 WindowToken 填进原生缓存，
     *    否则 {@code getAppTaskBar()} 仍然拿到 null；
     * 2. {@code enableStatusBarVisibility(1)} + {@code WindowState#show(false,true)} ——
     *    2041 被 keyguard 的常规 show 流程排除，必须手动让它进入可见策略；
     * 3. {@code DisplayPolicy#updateSystemBarAttributes()} —— 触发一次 system bar 属性刷新。
     */
    private static void prepareAppBar() {
        StringBuilder sb = new StringBuilder();
        try {
            Object win = sAppBarWindow;
            Object controller = statusBarController();
            sb.append("win=").append(win != null).append(" ctl=").append(controller != null);
            if (controller != null) {
                Object r1 = call(controller, "updateStatusBar");
                sb.append(" upd=").append(r1 == null ? "null" : "ok");
                call(controller, "enableStatusBarVisibility", Integer.valueOf(1));
                sb.append(" vis=1");
            }
            if (win != null) {
                Object r2 = call(win, "show", Boolean.FALSE, Boolean.TRUE);
                sb.append(" show=").append(r2 == null ? "null" : "ok");
            }
            Object policy = sDisplayPolicy;
            if (policy != null) {
                call(policy, "updateSystemBarAttributes");
                sb.append(" attrs=ok");
            }
            sb.append(" content=").append(attachBarContent());
        } catch (Throwable t) {
            sb.append(" err=").append(shortOf(t));
        }
        // 顺手把 DisplayPolicy 里 appearance 相关的整型字段全 dump 出来，找真源
        try {
            Object policy = sDisplayPolicy;
            if (policy != null) {
                Field[] fs = policy.getClass().getDeclaredFields();
                StringBuilder ap = new StringBuilder(" fields:");
                for (int i = 0; i < fs.length; i++) {
                    String n = fs[i].getName();
                    if (fs[i].getType() != int.class) continue;
                    String ln = n.toLowerCase();
                    if (!ln.contains("appear") && !ln.contains("systembar")) continue;
                    try {
                        fs[i].setAccessible(true);
                        ap.append(' ').append(n).append('=').append(fs[i].get(policy));
                    } catch (Throwable ignored) {
                    }
                }
                sb.append(ap);
            }
        } catch (Throwable ignored) {
        }
        sAppBarPrep = sb.toString();
        event("P:" + sAppBarPrep);
        XLog.i("follow appbar prep: " + sAppBarPrep);
    }

    /**
     * 给第二块状态栏窗口提供像素：把 Home 状态栏的镜像表面挂进它的窗口表面。
     *
     * 这样 WM/原生负责几何与 alpha（真·3.0 通路），我们只负责「这块窗里画什么」——
     * 画的是 Home 栏的实时内容，所以图标、时间、电量、超级岛都是真的。
     */
    private static volatile Object sContentParent;
    /** 4x5 颜色矩阵（SurfaceControl.setColor）：反相，用来把白图标变深色。 */
    private static final float[] INVERT = new float[]{
            -1f, 0f, 0f, 0f, 255f,
            0f, -1f, 0f, 0f, 255f,
            0f, 0f, -1f, 0f, 255f,
            0f, 0f, 0f, 1f, 0f};
    private static volatile int sAppearance = -1;
    private static volatile String sAppearancePair = "-";
    /** WM 真正下发的系统栏 appearance（真源）。 */
    private static volatile int sSysAppearance = -1;
    private static volatile int sSysAppearanceHits;

    /** 读某个窗口请求的 insets appearance 位。 */
    private static int appearanceOf(Object win) {
        try {
            Object attrs = field(win, "mAttrs");
            Object flags = attrs == null ? null : field(attrs, "insetsFlags");
            Object ap = flags == null ? null : field(flags, "appearance");
            return ap instanceof Integer ? ((Integer) ap).intValue() : -1;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 把 appearance 里的明暗位应用到镜像层：浅色背景（要深色图标）时反相。 */
    private static void applyTint(Object tx, Object surface, int appearance, int mask) {
        if (tx == null || surface == null) return;
        try {
            boolean light = appearance >= 0 && (appearance & mask) != 0;
            if (light) {
                call(tx, "setColor", new Object[]{surface, INVERT});
            }
        } catch (Throwable ignored) {
        }
    }

    private static String attachBarContent() {
        try {
            Object appWin = sAppBarWindow;
            Object homeWin = sStatusWindow;
            if (appWin == null || homeWin == null) return "no-win";
            Object appSurface = call(appWin, "getSurfaceControl");
            // 源优先用 Home 栏的「窗口表面」：window token 容器会被原生 updateHomeBarAlpha
            // 淡到 0，镜像跟着透明；窗口表面在容器之内，镜像不继承祖先的 alpha。
            Object homeSurface = call(homeWin, "getSurfaceControl");
            if (homeSurface == null) {
                Object homeToken = field(homeWin, "mToken");
                homeSurface = homeToken == null ? null : call(homeToken, "getSurfaceControl");
            }
            if (appSurface == null || homeSurface == null) {
                return "surf-" + (appSurface != null) + "/" + (homeSurface != null);
            }
            Object mirror = ensureMirror(homeSurface);
            if (mirror == null) return "no-mirror";
            if (sContentParent == appSurface) return "same";
            Object tx = newTransaction();
            if (tx == null) return "no-tx";
            call(tx, "reparent", new Object[]{mirror, appSurface});
            call(tx, "show", new Object[]{mirror});
            call(tx, "setAlpha", new Object[]{mirror, Float.valueOf(1f)});
            call(tx, "setLayer", new Object[]{mirror, Integer.valueOf(COPY_LAYER)});
            call(tx, "setPosition", new Object[]{mirror, Float.valueOf(0f), Float.valueOf(0f)});
            // 明暗：镜像源是 Home 栏，就按 Home 栏拿到的 appearance 反相（8 = LIGHT_STATUS_BARS）
            int ap = sSysAppearance >= 0 ? sSysAppearance : appearanceOf(sStatusWindow);
            sAppearance = ap;
            sAppearancePair = "sys" + ap;
            applyTint(tx, mirror, ap, 8);
            call(tx, "apply");
            sContentParent = appSurface;
            return "ok ap=" + sAppearancePair;
        } catch (Throwable t) {
            return "err:" + shortOf(t);
        }
    }

    /**
     * 小横条跟随：把导航栏窗口的镜像挂到应用窗口表面，同帧把真导航栏移出屏幕。
     *
     * 与状态栏同一套机制（镜像 + 移出屏幕 + 16ms 重写），只是源和尺寸换成导航栏。
     */
    private static void attachNav(Object parent, String tag) {
        try {
            Object navWin = sNavWindow;
            if (navWin == null || parent == null) {
                sNavBranch = "nav:no-" + (navWin == null ? "bar" : "parent");
                return;
            }
            Object[] cur = sNavActive;
            if (cur != null
                    && System.currentTimeMillis() - ((Long) cur[5]).longValue()
                    < REATTACH_GUARD_MS) {
                return;
            }
            Object navToken = field(navWin, "mToken");
            // 镜像源：窗口表面（真正画内容的那层）
            Object mirrorSource = call(navWin, "getSurfaceControl");
            // 隐藏对象：token 容器表面（和镜像源必须是不同表面！同一表面会让镜像也变透明）
            Object hideSurface = navToken == null ? null : call(navToken, "getSurfaceControl");
            if (mirrorSource == null) mirrorSource = hideSurface;
            if (hideSurface == null) hideSurface = mirrorSource;
            if (mirrorSource == null) {
                sNavBranch = "nav:no-surface";
                return;
            }
            if (sNavMirror == null || sNavMirrorSource != mirrorSource) {
                sNavMirror = createMirror(mirrorSource);
                sNavMirrorSource = mirrorSource;
            }
            Object mirror = sNavMirror;
            if (mirror == null) {
                sNavBranch = "nav:no-mirror";
                return;
            }
            // 父层：3.0 用的是目标任务的 mNavBarParent（每任务导航栏容器），
            // WM 动画任务时这个容器会跟着走；拿不到再退回应用主窗口表面。
            Object navParentSurface = null;
            Object task = sTargetTask;
            if (task != null) {
                Object np = field(task, "mNavBarParent");
                if (np == null) np = call(task, "getNavBarParent");
                if (np != null) navParentSurface = np;
            }
            Object appWinSurface = sAppWindow == null ? null
                    : call(sAppWindow, "getSurfaceControl");
            Object attachParent;
            String how;
            if (navParentSurface != null) {
                attachParent = navParentSurface;
                how = "taskNP";
            } else {
                // 3.0 是在 WM 里给每个任务造一个导航栏容器；OS4 不造了，我们自己造一个
                Object taskSurface = task == null ? null : call(task, "getSurfaceControl");
                Object container = makeNavContainer(taskSurface);
                if (container != null) {
                    attachParent = container;
                    how = "ownContainer";
                } else if (taskSurface != null) {
                    attachParent = taskSurface;
                    how = "taskSurface";
                } else if (appWinSurface != null) {
                    attachParent = appWinSurface;
                    how = "appWin";
                } else {
                    attachParent = parent;
                    how = "fallback";
                }
            }
            sNavParentInfo = how + " np=" + (navParentSurface != null)
                    + " task=" + (task != null);
            Object frame = call(navWin, "getFrame");
            int navX = rectLeft(frame);
            int navY = rectTop(frame);
            int navH = rectBottom(frame) - rectTop(frame);
            if (navH <= 0) navH = 55;
            // 目标表面（应用任务）的可视区域：全屏时就是 (0,0)-(1080,2160)
            Object appBounds = null;
            try {
                if (sAppWindow != null) {
                    appBounds = call(sAppWindow, "getFrame");
                }
                if (appBounds == null) appBounds = call(attachParent, "getBounds");
            } catch (Throwable ignored) {
            }
            int appLeft = appBounds == null ? 0 : rectLeft(appBounds);
            int appTop = appBounds == null ? 0 : rectTop(appBounds);
            int appBottom = appBounds == null ? 2160 : rectBottom(appBounds);
            Object dcObj = field(navWin, "mDisplayContent");
            if (appBounds == null) {
                appLeft = 0;
                appTop = 0;
                appBottom = navY + navH;
            }
            int copyX = navX - appLeft;
            if (copyX < 0) copyX = 0;
            int copyY = (appBottom - appTop) >= navH ? (appBottom - appTop - navH)
                    : (navY - appTop);
            if (copyY < 0) copyY = 0;
            int navLayer = intOf(call(navToken, "getLastLayer"));
            Object tx = newTransaction();
            if (tx == null) {
                sNavBranch = "nav:no-tx";
                return;
            }
            // 镜像挂到应用任务表面底部、最高层
            call(tx, "reparent", new Object[]{mirror, attachParent});
            call(tx, "setPosition", new Object[]{mirror,
                    Float.valueOf(copyX), Float.valueOf(copyY)});
            call(tx, "setLayer", new Object[]{mirror, Integer.valueOf(COPY_LAYER)});
            call(tx, "setAlpha", new Object[]{mirror, Float.valueOf(0f)});
            call(tx, "show", new Object[]{mirror});
            call(tx, "apply");
            sNavActive = new Object[]{mirror, hideSurface, Integer.valueOf(navLayer),
                    Integer.valueOf(copyX), Integer.valueOf(copyY),
                    Long.valueOf(System.currentTimeMillis()), mirrorSource};
            sNavAtt++;
            sNavBranch = "nav:attached(" + tag + ") copy=" + copyX + "," + copyY
                    + " navH=" + navH;
            // 真栏 160ms 淡出，镜像 200ms 淡入（和 HBF 一致）
            fade(hideSurface, 1f, 0f, 160);
            fade(mirror, 0f, 1f, 200);
            final Object[] mine = sNavActive;
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (sNavActive == mine) restoreNav("timer");
                }
            }, SAFETY_MS);
        } catch (Throwable t) {
            sNavBranch = "nav:err:" + shortOf(t);
        }
    }

    /**
     * 造一个挂在任务表面下的导航栏容器（等价 3.0 的 BarFollowAnimationImpl$CreateBarRunnable）。
     * 同一个任务表面复用同一个容器。
     */
    private static Object makeNavContainer(Object taskSurface) {
        if (taskSurface == null) return null;
        Object cached = sNavTaskContainer;
        if (cached != null && sNavTaskContainerParent == taskSurface) return cached;
        if (cached != null) {
            try {
                Object tx = newTransaction();
                if (tx != null) {
                    call(tx, "remove", new Object[]{cached});
                    call(tx, "apply");
                }
                call(cached, "release");
            } catch (Throwable ignored) {
            }
            sNavTaskContainer = null;
            sNavTaskContainerParent = null;
        }
        try {
            Class<?> ssCls = Class.forName("android.view.SurfaceSession", false, sCl);
            Class<?> bCls = Class.forName("android.view.SurfaceControl$Builder", false, sCl);
            Object session = ssCls.getConstructor().newInstance();
            Object builder = bCls.getConstructor(ssCls).newInstance(session);
            invokeWith(builder, "setParent", new Class<?>[]{Class.forName(
                    "android.view.SurfaceControl", false, sCl)}, taskSurface);
            invokeWith(builder, "setName", new Class<?>[]{String.class},
                    "NavBar Container of Task");
            try {
                invokeWith(builder, "setCallsite", new Class<?>[]{String.class}, "HidePill");
            } catch (Throwable ignored) {
            }
            Object container = invokeWith(builder, "build", new Class<?>[0]);
            if (container == null) return null;
            Object tx = newTransaction();
            if (tx != null) {
                call(tx, "setLayer", new Object[]{container, Integer.valueOf(0x7ffffff4)});
                call(tx, "show", new Object[]{container});
                call(tx, "apply");
            }
            sNavTaskContainer = container;
            sNavTaskContainerParent = taskSurface;
            event("N:container");
            return container;
        } catch (Throwable t) {
            sNavParentInfo = sNavParentInfo + " cErr:" + shortOf(t);
            return null;
        }
    }

    private static Object invokeWith(Object target, String name, Class<?>[] sig, Object... args) {
        try {
            Method m = target.getClass().getMethod(name, sig);
            m.setAccessible(true);
            return m.invoke(target, args);
        } catch (Throwable t) {
            sLastErr = name + ":" + shortOf(t);
            return null;
        }
    }

    /** 逐帧写 alpha（自建事务 + apply），20ms 一步。 */
    private static void fade(final Object surface, final float from, final float to,
                             final int durationMs) {
        if (surface == null) return;
        final int steps = Math.max(2, durationMs / 20);
        final int[] i = {0};
        Runnable r = new Runnable() {
            @Override
            public void run() {
                try {
                    float a = from + (to - from) * (((float) i[0]) / steps);
                    if (i[0] >= steps) a = to;
                    Object tx = newTransaction();
                    if (tx != null) {
                        call(tx, "setAlpha", new Object[]{surface, Float.valueOf(a)});
                        call(tx, "apply");
                    }
                } catch (Throwable ignored) {
                }
                i[0]++;
                if (i[0] <= steps) MAIN.postDelayed(this, 20L);
            }
        };
        MAIN.postDelayed(r, 0L);
    }

    /** 隐藏期间每 16ms 重写「真导航栏在屏幕外」。 */
    private static void startNavHiddenLoop(final Object[] mine) {
        final int[] n = {0};
        Runnable r = new Runnable() {
            @Override
            public void run() {
                try {
                    if (sNavActive != mine || n[0]++ > 150) return;
                    Object tx = newTransaction();
                    if (tx != null) {
                        call(tx, "setAlpha", new Object[]{mine[1], Float.valueOf(0f)});
                        call(tx, "apply");
                    }
                } catch (Throwable ignored) {
                }
                MAIN.postDelayed(this, 16L);
            }
        };
        MAIN.postDelayed(r, 16L);
    }

    private static void restoreNav(String why) {
        Object[] a = sNavActive;
        if (a == null) return;
        sNavActive = null;
        Object mirror = a[0];
        Object hideSurface = a[1];
        try {
            Object tx = newTransaction();
            if (tx != null && mirror != null) {
                call(tx, "hide", new Object[]{mirror});
                call(tx, "apply");
            }
            // 真栏淡回可见
            fade(hideSurface, 0f, 1f, 200);
            Object navWin = sNavWindow;
            if (navWin != null) {
                Object tok = field(navWin, "mToken");
                Object sfc = tok == null ? null : call(tok, "getSurfaceControl");
                if (sfc != null) {
                    Object tx2 = newTransaction();
                    if (tx2 != null) {
                        call(tx2, "show", new Object[]{sfc});
                        call(tx2, "setPosition", new Object[]{sfc,
                                Float.valueOf(0f), Float.valueOf(0f)});
                        call(tx2, "apply");
                    }
                }
            }
            sNavBranch = "nav:restore(" + why + ")";
        } catch (Throwable t) {
            sNavBranch = "nav:restore-err:" + shortOf(t);
        }
    }

    /**
     * 抓系统栏 appearance 的真源。
     *
     * 本机 WindowState.mAttrs.insetsFlags.appearance 恒为 0，真正算出来的值在
     * DisplayPolicy.mLastAppearance 上（updateSystemBarAttributes 里写）。
     * 这里 hook 该方法，把它读出来，再按 LIGHT_STATUS_BARS(8) / LIGHT_NAVIGATION_BARS(16)
     * 决定镜像层是否反相。
     */
    private static void hookAppearance() {
        Class<?> dp = XposedHelpers.findClassIfExists(
                "com.android.server.wm.DisplayPolicy", sCl);
        if (dp == null) {
            sNativeErr = sNativeErr + " no-DP";
            return;
        }
        try {
            XposedBridge.hookAllMethods(dp, "updateSystemBarAttributes", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object policy = param.thisObject;
                        sDisplayPolicy = policy;
                        Field f = policy.getClass().getDeclaredField("mLastAppearance");
                        f.setAccessible(true);
                        Object v = f.get(policy);
                        if (v instanceof Integer) {
                            int ap = ((Integer) v).intValue();
                            if (ap != sSysAppearance) {
                                sSysAppearance = ap;
                                sSysAppearanceHits++;
                                sContentParent = null;   // 让内容重挂，写入新配色
                                attachBarContent();
                            }
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
            XLog.i("follow: appearance hook ok (mLastAppearance)");
        } catch (Throwable t) {
            sNativeErr = sNativeErr + " appH:" + shortOf(t);
        }
    }

    /** 开机救场：导航栏 alpha 拉回 1（真栏位置不动，只写 alpha=1 + 位置归零）。 */
    private static void healNavBar() {
        for (int i = 0; i < 4; i++) {
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    forceNavVisible();
                }
            }, 3000L + i * 2500L);
        }
    }

    /** 把真导航栏强制置为可见（alpha=1、位置按当前 frame）。 */
    private static void forceNavVisible() {
        try {
            Object navWin = sNavWindow;
            if (navWin == null) return;
            Object token = field(navWin, "mToken");
            Object surface = token == null ? null : call(token, "getSurfaceControl");
            if (surface == null) return;
            Object tx = newTransaction();
            if (tx == null) return;
            call(tx, "setAlpha", new Object[]{surface, Float.valueOf(1f)});
            // 容器表面原点是 (0,0)：窗口自己已经定位在底部，写 frame 会二次偏移把横条推到屏幕外
            call(tx, "setPosition", new Object[]{surface,
                    Float.valueOf(0f), Float.valueOf(0f)});
            call(tx, "apply");
        } catch (Throwable ignored) {
        }
    }

    /** 导航栏复核：把 alpha 拉回 1、位置归位。WM 的布局/insets 刷新可能覆盖，所以复核两次。 */
    private static void confirmNav(final Object navSurface, final int posX, final int posY,
                                   final int lastLayer) {
        if (navSurface == null) return;
        for (int i = 0; i < 2; i++) {
            final long delay = i == 0 ? 180L : 400L;
            MAIN.postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        Object tx = newTransaction();
                        if (tx != null) {
                            call(tx, "show", new Object[]{navSurface});
                            call(tx, "setAlpha", new Object[]{navSurface, Float.valueOf(1f)});
                            call(tx, "setPosition", new Object[]{navSurface,
                                    Float.valueOf(0f), Float.valueOf(0f)});
                            if (lastLayer > 0) {
                                call(tx, "setLayer", new Object[]{navSurface,
                                        Integer.valueOf(lastLayer)});
                            }
                            call(tx, "apply");
                        }
                    } catch (Throwable ignored) {
                    }
                }
            }, delay);
        }
    }

    /** 取 BarFollowAnimationStub 里的 MiuiStatusBarController。 */
    private static Object statusBarController() {
        try {
            Class<?> stub = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.BarFollowAnimationStub", sCl);
            Object impl = stub == null ? null : XposedHelpers.callStaticMethod(stub, "getInstance");
            return impl == null ? null : field(impl, "mStatusBarController");
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 原生双栏探针 + 门控。
     *
     * 3.0 的跟随本体是 MiuiStatusBarController（reparentStausBarToAppTask / animateStatusBarTo），
     * 它由 BarFollowAnimationImpl#startStatusBarAnimation(TransitionInfo) 从 WM 过渡里触发，
     * 且被 BarFollowAnimationUtils.MULTIS_STATUSBAR_ENABLED() 门控。
     * 本机这四件事是否真的发生还没验证过 —— 先只计数 + 把门控放开，看 diag 里的 fnN。
     */
    private static void hookNativeFollow() {
        Class<?> utils = XposedHelpers.findClassIfExists(
                "com.android.server.wm.BarFollowAnimationUtils", sCl);
        if (utils != null) {
            try {
                XposedBridge.hookAllMethods(utils, "MULTIS_STATUSBAR_ENABLED",
                        new XC_MethodHook() {
                            @Override
                            protected void beforeHookedMethod(MethodHookParam param) {
                                sMultiGate++;
                                // 门控放开：只有为 true 时 animateStatusBarTo 才会真正插值
                                if (enabled()) param.setResult(Boolean.TRUE);
                            }
                        });
            } catch (Throwable t) {
                sNativeErr = "gate:" + shortOf(t);
            }
        } else {
            sNativeErr = "no-Utils";
        }
        Class<?> impl = XposedHelpers.findClassIfExists(
                "com.android.server.wm.BarFollowAnimationImpl", sCl);
        if (impl == null) {
            sNativeErr = sNativeErr + " no-Impl";
            return;
        }
        Class<?> ctl = XposedHelpers.findClassIfExists(
                "com.android.server.wm.MiuiStatusBarController", sCl);
        if (ctl != null) {
            probeCount(ctl, "animateStatusBarTo", 4);
            probeCount(ctl, "reparentStausBarToAppTask", 5);
            probeCount(ctl, "updateBarAlpha", 6);
            probeCount(ctl, "updateStatusBarAlpha", 6);
            probeCount(ctl, "updateAppBarAlpha", 6);
            probeCount(ctl, "updateStatusBar", 7);
        } else {
            sNativeErr = sNativeErr + " no-Ctl";
        }
        countAll(impl);
        countAll(ctl);
        try {
            Class<?> ws = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.WindowState", sCl);
            if (ws != null) {
                Method route = impl.getDeclaredMethod("getDisplayIdWithStatusIdBit", ws, int.class);
                route.setAccessible(true);
                XposedBridge.hookMethod(route, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        // 只纠 display 0；返回值高位是 statusId 位，原生用它选栏
                        Object a = param.args != null && param.args.length > 1
                                ? param.args[1] : null;
                        if (!routeFixOn()) return;
                        if (a instanceof Integer && ((Integer) a).intValue() == 0) {
                            param.setResult(Integer.valueOf(0));
                            sRoute++;
                        }
                    }
                });
                XLog.i("follow: appearance route hook ok");
            }
        } catch (Throwable t) {
            sNativeErr = sNativeErr + " route:" + shortOf(t);
        }
        probeCount(impl, "startStatusBarAnimation", 0);
        probeCount(impl, "updateBarState", 1);
        probeCount(impl, "onSystemWindowAdded", 2);
        probeCount(impl, "systemReady", 3);
    }

    /** 给一个类的所有方法挂计数（按方法名聚合）。 */
    private static void countAll(Class<?> cls) {
        if (cls == null) return;
        try {
            Method[] ms = cls.getDeclaredMethods();
            for (int i = 0; i < ms.length; i++) {
                final String n = ms[i].getName();
                if (n.startsWith("lambda$") || n.startsWith("-$$Nest$")) continue;
                try {
                    ms[i].setAccessible(true);
                    XposedBridge.hookMethod(ms[i], new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            int[] c = sCallCount.get(n);
                            if (c == null) {
                                c = new int[]{0};
                                sCallCount.put(n, c);
                            }
                            c[0]++;
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            sNativeErr = "count:" + shortOf(t);
        }
    }

    /** 把计数按次数排序取前 10，拼成 "名字:次数" 便于一行看完。 */
    private static String topCalls() {
        try {
            java.util.List<java.util.Map.Entry<String, int[]>> list =
                    new java.util.ArrayList<>(sCallCount.entrySet());
            java.util.Collections.sort(list, new java.util.Comparator<
                    java.util.Map.Entry<String, int[]>>() {
                @Override
                public int compare(java.util.Map.Entry<String, int[]> a,
                                   java.util.Map.Entry<String, int[]> b) {
                    return Integer.compare(b.getValue()[0], a.getValue()[0]);
                }
            });
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < list.size() && i < 10; i++) {
                if (sb.length() > 0) sb.append(',');
                sb.append(list.get(i).getKey()).append(':')
                        .append(list.get(i).getValue()[0]);
            }
            return sb.length() == 0 ? "-" : sb.toString();
        } catch (Throwable t) {
            return "err";
        }
    }

    private static void probeCount(Class<?> cls, String name, final int kind) {
        try {
            XposedBridge.hookAllMethods(cls, name, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (kind == 0) {
                        sStartBar++;
                        event("N:startBar" + param.args.length);
                    } else if (kind == 4) {
                        sAnimTo++;
                        event("N:animTo" + param.args.length);
                    } else if (kind == 5) {
                        sReparent++;
                        event("N:reparent");
                    } else if (kind == 6) {
                        sBarAlpha++;
                    } else if (kind == 7) {
                        sUpdStatus++;
                    } else if (kind == 1) {
                        sUpdateState++;
                    } else if (kind == 2) {
                        sSysWinAdded++;
                        Object a0 = param.args != null && param.args.length > 0
                                ? param.args[0] : null;
                        event("N:winAdded" + (a0 == null ? "?"
                                : a0.getClass().getSimpleName()));
                    }
                }
            });
        } catch (Throwable t) {
            sNativeErr = name + ":" + shortOf(t);
        }
    }

    /** 其余收尾点。 */
    private static void hookRestorePoints() {
        Class<?> tr = XposedHelpers.findClassIfExists("com.android.server.wm.Transition", sCl);
        if (tr == null) return;
        try {
            Class<?> ac = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.ActionChain", sCl);
            if (ac != null) {
                Method m = tr.getDeclaredMethod("finishTransition", ac);
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        final Object trObj = param.thisObject;
                        MAIN.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                restore("finish", trObj);
                            }
                        }, 60L);
                    }
                });
            }
        } catch (Throwable ignored) {
        }
        try {
            Method m = tr.getDeclaredMethod("legacyRestoreNavigationBarFromApp");
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    // 官方恢复导航栏 = 本次开合动画收尾，直接收（钥匙不限制）
                    restore("legacyRestore", null);
                }
            });
        } catch (Throwable ignored) {
        }
        try {
            Method m = tr.getDeclaredMethod("abort");
            m.setAccessible(true);
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    final Object trObj = param.thisObject;
                    MAIN.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            restore("abort", trObj);
                        }
                    }, 400L);
                }
            });
        } catch (Throwable ignored) {
        }
    }

    // ================================================================ 过渡入口

    /**
     * 过渡就绪：从 Transition 自己的字段还原 HBF 的判据。
     *
     * 本 ROM 上 TransitionInfo 没有以字段形式挂在 Transition 上，但：
     *   mChanges            = ArrayMap<WindowContainer, TransitionInfo.Change>（活的对象，带 mode/leash）
     *   mOnTopDisplayAtReady = DisplayContent
     *   mRecentsDisplayId    = int（>=0 表示最近任务）
     */
    private static void onReady(Object transition, Object tx) {
        if (!enabled() || transition == null) return;
        if (sActive != null) return;
        Collection<?> changes = valuesOf(field(transition, "mChanges"));
        if (changes == null || changes.isEmpty()) {
            sLastBranch = "ready:no-changes";
            return;
        }
        int recents = intOf(field(transition, "mRecentsDisplayId"));
        if (recents >= 0) {
            sLastBranch = "ready:recents(" + recents + ")";
            return;
        }
        Object openParent = null;
        Object closeParent = null;
        int open = 0;
        int close = 0;
        boolean first = true;
        for (Object c : changes) {
            if (c == null) continue;
            // 本机 mChanges 里是 com.android.server.wm.Transition$ChangeInfo：
            //   mReadyMode      = 过渡模式（1/3 = 打开方向，2/4 = 关闭方向）
            //   mContainer      = 变化的窗口容器（Task）
            //   mWindowingMode  = 1 全屏 / 2 PINNED / 3 分屏 / 4 FREEFORM
            int mode = modeOf(c);
            int wm = intOf(field(c, "mWindowingMode"));
            if (wm == 2 || wm == 3 || wm == 4) {
                if (first) {
                    first = false;
                    event("C:winmode" + wm);
                }
                continue;
            }
            Object container = field(c, "mContainer");
            String cname = container == null ? "null" : container.getClass().getSimpleName();
            // 只跟任务级容器：DisplayArea/DisplayContent 的变化跟应用窗口动画无关，
            // 挂上去复制条不会动，还会让真栏被白移走一次（用户看到的就是「闪一下」）。
            if (container == null || !container.getClass().getName().endsWith("Task")) {
                if (first) {
                    first = false;
                    event("C:" + c.getClass().getSimpleName() + " m" + mode + " c" + cname);
                }
                continue;
            }
            // 只跟应用任务：桌面(HOME=2)/最近任务(RECENTS=3)/Dream(5) 都是任务，
            // 但它们不是「应用卡片」，状态栏跟着桌面走就完全不搭。
            int atype = intOf(call(container, "getActivityType"));
            if (atype != 1) {
                if (first) {
                    first = false;
                    event("C:" + c.getClass().getSimpleName() + " m" + mode + " c" + cname
                            + " t" + atype);
                }
                continue;
            }
            sTargetTask = container;
            Object sc = call(container, "getSurfaceControl");
            if (sc == null) sc = call(c, "getLeash");
            if (first) {
                first = false;
                event("C:" + c.getClass().getSimpleName() + " m" + mode + " c" + cname
                        + " t" + atype + " s" + (sc != null));
            }
            if (sc == null) continue;
            if (mode == 1 || mode == 3) {
                open++;
                if (openParent == null) openParent = sc;
            } else if (mode == 2 || mode == 4) {
                close++;
                if (closeParent == null) closeParent = sc;
            }
        }
        if (open == 0 && close == 0) {
            sLastBranch = "ready:no-mode n=" + changes.size();
            event("S:noMode" + changes.size());
            return;
        }
        // 方向判定跟 3.0 / HBF 一致：WM 在「返回桌面/关闭」时会把导航栏挂到应用上，
        // mNavigationBarAttachedToApp 为 true 就是关闭方向；否则是打开方向。
        // 只按 mode 猜会错 —— 打开应用时桌面是 TO_BACK(2)、应用是 TO_FRONT(3)，两种 mode 同时存在。
        Object controller = field(transition, "mController");
        boolean navAttached = bool(controller, "mNavigationBarAttachedToApp");
        // 应用任务里出现 CLOSE/TO_BACK 就是关闭方向；出现 OPEN/TO_FRONT 就是打开方向。
        // （桌面任务已在上面被 activityType 过滤掉，所以这里不会再把桌面当目标。）
        boolean useClose = closeParent != null && (openParent == null || navAttached);
        Object parent = useClose ? closeParent : openParent;
        // 优先挂「应用主窗口表面」：Task 表面层级链不一定把我们的层画出来（实测有的 ROM 挂上去看不见），
        // 而窗口表面是实测能渲染的那个父层，同时它也在 WM 的动画子树里。
        Object aw = sAppWindow;
        Object awSurface = aw == null ? null : call(aw, "getSurfaceControl");
        if (awSurface != null) {
            boolean awFullscreen = true;
            Object awWm = call(aw, "getWindowingMode");
            if (awWm instanceof Integer) {
                int m = ((Integer) awWm).intValue();
                awFullscreen = (m == 1 || m == 0);
            }
            if (awFullscreen) parent = awSurface;
        }
        event("S:" + (useClose ? "close" : "open") + open + "/" + close
                + " nav" + (navAttached ? 1 : 0));
        if (parent == null) {
            sLastBranch = "ready:no-parent open=" + open + " close=" + close;
            return;
        }
        attach(parent, tx, useClose ? "close" : "open", 0, 0, null, transition);
    }

    /** 兜底：窗口级动画。只跟应用主窗口（type=1），状态栏/面板一律不跟。 */
    private static void onAnimStart(Object animator, Object tx) {
        if (!enabled()) {
            if (sActive != null) restore("disabled", null);
            return;
        }
        Object target = field(animator, "mAnimatable");
        if (target == null) return;
        String cn = target.getClass().getName();
        String simple = cn.substring(cn.lastIndexOf('.') + 1);
        sAnimTarget = simple;
        sAnimCount++;
        recordSeen(simple);

        Object parent;
        int offX = 0;
        int offY = 0;
        String tag;
        if (cn.endsWith("WindowState")) {
            Object attrs = field(target, "mAttrs");
            int type = attrs == null ? -1 : intOf(field(attrs, "type"));
            if (type != 1) {
                sLastBranch = "anim:skip-type" + type;
                return;
            }
            Object winFrame = call(target, "getFrame");
            Object barFrame = sStatusWindow == null ? null : call(sStatusWindow, "getFrame");
            if (winFrame != null && barFrame != null) {
                offX = rectLeft(barFrame) - rectLeft(winFrame);
                offY = rectTop(barFrame) - rectTop(winFrame);
            }
            parent = call(target, "getSurfaceControl");
            if (parent == null) parent = field(animator, "mLeash");
            tag = "anim";
        } else if (cn.endsWith("Task")) {
            Object wmode = call(target, "getWindowingMode");
            if (wmode instanceof Integer) {
                int w = ((Integer) wmode).intValue();
                // 1 = FULLSCREEN；0 = UNDEFINED（过渡中还没算出来）。小窗/分屏不跟。
                if (w != 1 && w != 0) {
                    sLastBranch = "anim:skip-win" + w;
                    return;
                }
            }
            parent = call(target, "getSurfaceControl");
            if (parent == null) parent = field(animator, "mLeash");
            tag = "animTask";
        } else {
            return;
        }
        if (parent == null) {
            sLastBranch = "anim:no-parent";
            return;
        }
        attach(parent, tx, tag, offX, offY, animator, null);
    }

    // ================================================================ 挂 / 还原

    /**
     * 把复制体挂到 parent 上，同一帧把真栏移出屏幕。
     *
     * @param tx 本次过渡/动画的事务；为 null 时自建并 apply
     */
    private static void attach(Object parent, Object tx, String tag, int offX, int offY,
                               Object sourceAnimator, Object sourceTransition) {
        if (sNativeMode) {
            // 交给原生双栏搬位置/做 alpha，我们只负责把像素喂进第二块栏；
            // 小横条没有对应的原生双栏，仍然用镜像跟随。
            attachBarContent();
            if (NAV_MIRROR_FOLLOW) attachNav(parent, tag);
            return;
        }
        Object[] cur = sActive;
        if (cur != null
                && System.currentTimeMillis() - ((Long) cur[5]).longValue() < REATTACH_GUARD_MS) {
            return;
        }
        Object sw = sStatusWindow;
        if (sw == null) {
            sLastBranch = "attach:no-bar";
            return;
        }
        Object token = field(sw, "mToken");
        Object statusSurface = token == null ? null : call(token, "getSurfaceControl");
        if (statusSurface == null) {
            sLastBranch = "attach:no-surface";
            return;
        }
        Object mirror = ensureMirror(statusSurface);
        if (mirror == null) {
            sLastBranch = "attach:no-mirror";
            return;
        }
        boolean own = false;
        Object use = tx;
        if (use == null) {
            use = newTransaction();
            own = true;
        }
        if (use == null) {
            sLastBranch = "attach:no-tx";
            return;
        }
        int lastLayer = intOf(call(token, "getLastLayer"));
        int posX = 0;
        int posY = 0;
        Object frame = call(sw, "getFrame");
        if (frame != null) {
            posX = rectLeft(frame);
            posY = rectTop(frame);
        }

        // 真栏：移到屏幕外（同帧），alpha 保持 1 —— 绝不改 alpha，改了就会和 WM 打架
        call(use, "setAlpha", new Object[]{statusSurface, Float.valueOf(1f)});
        call(use, "setPosition", new Object[]{statusSurface,
                Float.valueOf(OFFSCREEN), Float.valueOf(OFFSCREEN)});
        // 复制体：挂到应用窗口上，跟着动画走
        call(use, "reparent", new Object[]{mirror, parent});
        call(use, "show", new Object[]{mirror});
        call(use, "setAlpha", new Object[]{mirror, Float.valueOf(1f)});
        call(use, "setLayer", new Object[]{mirror, Integer.valueOf(COPY_LAYER)});
        final boolean hold = holdOn();
        call(use, "setPosition", new Object[]{mirror,
                Float.valueOf(offX), Float.valueOf(offY + (hold ? 200 : 0))});
        if (own) call(use, "apply");

        // [0]mirror [1]statusSurface [2]lastLayer [3]posX [4]posY [5]time [6]tag
        // [7]挂在哪个 SurfaceAnimator 上 [8]挂在哪个 Transition 上（收尾时用来对号）
        final Object[] mine = new Object[]{mirror, statusSurface, Integer.valueOf(lastLayer),
                Integer.valueOf(posX), Integer.valueOf(posY),
                Long.valueOf(System.currentTimeMillis()), tag, sourceAnimator, sourceTransition};
        sActive = mine;
        sAttachCount++;
        sLastBranch = "attach(" + tag + ") layer=" + lastLayer + " pos=" + posX + "," + posY
                + " off=" + offX + "," + offY;
        event("A:" + tag + " " + parent.getClass().getSimpleName());
        sLastErr = "-";
        startHiddenLoop(mine);
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (sActive == mine) restore("timer", null);
            }
        }, hold ? 20000L : SAFETY_MS);
    }

    /** 真栏被移出屏幕后 WM 每帧还会自己写位置；每 16ms 重写一次，保证过渡期间不露头。 */
    private static void startHiddenLoop(final Object[] mine) {
        final int[] n = {0};
        Runnable r = new Runnable() {
            @Override
            public void run() {
                try {
                    if (sActive != mine || n[0]++ > 150) return;
                    Object tx = newTransaction();
                    if (tx != null) {
                        call(tx, "setAlpha", new Object[]{mine[1], Float.valueOf(1f)});
                        call(tx, "setPosition", new Object[]{mine[1],
                                Float.valueOf(OFFSCREEN), Float.valueOf(OFFSCREEN)});
                        call(tx, "apply");
                    }
                } catch (Throwable ignored) {
                }
                MAIN.postDelayed(this, 16L);
            }
        };
        MAIN.postDelayed(r, 16L);
    }

    /**
     * 收尾。
     *
     * @param source 触发收尾的对象（SurfaceAnimator 或 Transition）。非空时只有「挂载它的那个」
     *               才能收尾 —— 否则任何别的窗口动画结束都会把刚挂上的复制条撤掉（表现为只闪一下）。
     */
    private static void restore(String why, Object source) {
        Object[] a = sActive;
        if (a == null) return;
        // 调试：hold 打开时不做任何收尾，方便截图确认复制条位置（清掉 hold 后看门狗会还原）
        if (holdOn() && !"disabled".equals(why)) return;
        if (source != null) {
            boolean match = a[7] == source || a[8] == source;
            if (!match) return;
        }
        sActive = null;
        Object mirror = a[0];
        Object original = a[1];
        int lastLayer = intOf(a[2]);
        int posX = intOf(a[3]);
        int posY = intOf(a[4]);

        // 用最新 frame / layer：旋转、insets、分屏之后旧快照会过期
        Object sw = sStatusWindow;
        if (sw != null) {
            Object f = call(sw, "getFrame");
            if (f != null) {
                posX = rectLeft(f);
                posY = rectTop(f);
            }
            Object tok = field(sw, "mToken");
            Object lyr = tok == null ? null : call(tok, "getLastLayer");
            if (lyr instanceof Integer) lastLayer = ((Integer) lyr).intValue();
        }
        try {
            Object tx = newTransaction();
            if (tx != null && original != null) {
                call(tx, "show", new Object[]{original});
                call(tx, "setAlpha", new Object[]{original, Float.valueOf(1f)});
                call(tx, "setPosition", new Object[]{original,
                        Float.valueOf(posX), Float.valueOf(posY)});
                if (lastLayer > 0) {
                    call(tx, "setLayer", new Object[]{original, Integer.valueOf(lastLayer)});
                }
                if (mirror != null) call(tx, "hide", new Object[]{mirror});
                call(tx, "apply");
            }
            sRestoreCount++;
            sLastBranch = "restore(" + why + ") pos=" + posX + "," + posY + " layer=" + lastLayer;
            event("R:" + why);
        } catch (Throwable t) {
            sFailCount++;
            sLastErr = "restore:" + shortOf(t);
        }
        confirmLater(original, posX, posY, lastLayer);
        restoreNav(why);
    }

    /** 300ms 后复核一次真栏位置/层级（不改 alpha，免得打扰沉浸式全屏）。 */
    private static void confirmLater(final Object original, final int posX, final int posY,
                                     final int lastLayer) {
        if (original == null) return;
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    if (sActive != null) return;
                    Object tx = newTransaction();
                    if (tx != null) {
                        call(tx, "show", new Object[]{original});
                        call(tx, "setPosition", new Object[]{original,
                                Float.valueOf(posX), Float.valueOf(posY)});
                        if (lastLayer > 0) {
                            call(tx, "setLayer", new Object[]{original,
                                    Integer.valueOf(lastLayer)});
                        }
                        call(tx, "apply");
                    }
                } catch (Throwable ignored) {
                }
            }
        }, 300L);
    }

    // ================================================================ 复制体

    private static Object ensureMirror(Object statusSurface) {
        Object m = sMirror;
        if (m != null && sMirrorSource == statusSurface) return m;
        if (m != null) {
            // SystemUI 重启后状态栏表面会重建，旧复制体作废
            try {
                Object tx = newTransaction();
                if (tx != null) {
                    call(tx, "remove", new Object[]{m});
                    call(tx, "apply");
                }
                call(m, "release");
            } catch (Throwable ignored) {
            }
            sMirror = null;
            sMirrorSource = null;
        }
        Object created = createMirror(statusSurface);
        if (created == null) return null;
        sMirror = created;
        sMirrorSource = statusSurface;
        return created;
    }

    /**
     * 复制真实状态栏的表面内容。
     *
     * 我们是 system_server 本身，不受 targetSdk 的非 SDK 接口限制；
     * lint 的 BlockedPrivateApi 只对普通应用有意义，这里显式压掉。
     */
    @android.annotation.SuppressLint("BlockedPrivateApi")
    private static Object createMirror(Object src) {
        try {
            Class<?> sc = Class.forName("android.view.SurfaceControl", false, sCl);
            Method m = sc.getDeclaredMethod("mirrorSurface", sc);
            m.setAccessible(true);
            return m.invoke(null, src);
        } catch (Throwable t) {
            sLastErr = "mirrorSurface:" + shortOf(t);
            return null;
        }
    }

    private static Object newTransaction() {
        try {
            Class<?> tx = Class.forName("android.view.SurfaceControl$Transaction", false, sCl);
            return tx.getConstructor().newInstance();
        } catch (Throwable t) {
            sLastErr = "tx:" + shortOf(t);
            return null;
        }
    }

    // ================================================================ 开关 / 看门狗 / 诊断

    /** 调试键：1 = 挂上后不收尾，并把复制条下移 200px（截图验证渲染用）。 */
    private static boolean holdOn() {
        if (sCtx == null) return false;
        try {
            return Settings.Global.getInt(sCtx.getContentResolver(),
                    "hidepill_follow_hold", 0) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 外观路由纠偏开关（hidepill_route_fix，默认 1）。关掉用于定位小横条/配色问题。 */
    private static boolean routeFixOn() {
        if (sCtx == null) return true;
        try {
            return Settings.Global.getInt(sCtx.getContentResolver(),
                    "hidepill_route_fix", 1) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

    private static boolean enabled() {
        if (sCtx == null) return false;
        try {
            return Settings.Global.getInt(sCtx.getContentResolver(), Config.KEY_FOLLOW, 0) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void startWatchdog() {
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                try {
                    Object[] na = sNavActive;
                    if (na != null && System.currentTimeMillis()
                            - ((Long) na[5]).longValue() > ACTIVE_TIMEOUT_MS) {
                        restoreNav("timeout");
                    }
                    Object[] a = sActive;
                    if (a != null) {
                        long born = ((Long) a[5]).longValue();
                        if (!holdOn()
                                && System.currentTimeMillis() - born > ACTIVE_TIMEOUT_MS) {
                            restore("timeout", null);
                        }
                    }
                } catch (Throwable t) {
                    sLastErr = "wd:" + shortOf(t);
                }
                MAIN.postDelayed(this, 1500L);
            }
        }, 3000L);
    }

    private static void startDiagLoop() {
        MAIN.postDelayed(new Runnable() {
            @Override
            public void run() {
                writeDiag();
                // 第二块栏重布局/旋转后会换窗口 surface，定时空闲时补挂一次内容
                if (sNativeMode && sAppBarWindow != null && sActive == null) {
                    attachBarContent();
                }
                // 导航栏镜像跟随已停用：这里只保证真导航栏一直可见（alpha=1）
                if (!NAV_MIRROR_FOLLOW) forceNavVisible();
                MAIN.postDelayed(this, 1500L);
            }
        }, 2000L);
    }

    private static void writeDiag() {
        if (sCtx == null) return;
        try {
            Settings.Global.putString(sCtx.getContentResolver(), Config.KEY_FOLLOW_DIAG, summary());
        } catch (Throwable ignored) {
        }
    }

    static String summary() {
        return "fnHook=" + (sHooked ? 1 : 0)
                + " fnOn=" + (enabled() ? 1 : 0)
                + " fnBar=" + (sStatusWindow != null ? 1 : 0)
                + " fnCap=" + sCapture
                + " fnAnim=" + sAnimCount
                + " fnAEnd=" + sAnimEnd
                + " fnTgt=" + sAnimTarget
                + " fnSeen=" + sSeen
                + " fnAct=" + (sActive != null ? 1 : 0)
                + " fnAtt=" + sAttachCount
                + " fnRst=" + sRestoreCount
                + " fnFail=" + sFailCount
                + " fnSig=" + sSigs
                + " fnErr=" + sLastErr
                + " fnBr=" + sLastBranch
                + " fnN=" + sStartBar + "/" + sUpdateState + "/" + sSysWinAdded
                + "/" + sMultiGate + " " + sNativeErr
                + " fnC=" + sAnimTo + "/" + sReparent + "/" + sBarAlpha + "/" + sUpdStatus
                + " fnAB=" + (sAppBarWindow != null ? 1 : 0) + " " + sAppBarPrep
                + " fnM=" + topCalls() + " fnRt=" + sRoute
                + " fnNav=" + sNavAtt + "/" + (sNavWindow != null ? 1 : 0) + " " + sNavBranch
                + " fnAp=" + sAppearancePair + "/h" + sSysAppearanceHits
                + " fnNP=" + sNavParentInfo
                + " fnEv=" + eventRing();
    }

    /** 记录最近见过的被动画对象类型（去重，最多 5 个）。 */
    private static void recordSeen(String name) {
        if (name == null || name.length() == 0) return;
        String cur = sSeen;
        if (cur.equals("-")) {
            sSeen = name;
            return;
        }
        if (cur.contains(name)) return;
        if (cur.split(",").length >= 5) return;
        sSeen = cur + "," + name;
    }

    private static String shortOf(Throwable t) {
        if (t == null) return "null";
        String n = t.getClass().getSimpleName();
        String m = t.getMessage();
        if (m != null) {
            int i = m.indexOf('\n');
            if (i > 0) m = m.substring(0, i);
            if (m.length() > 50) m = m.substring(0, 50);
            return n + ":" + m;
        }
        return n;
    }

    // ================================================================ 反射工具

    private static Object field(Object o, String name) {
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

    /** ArrayMap / Map / Collection 统一取成 Collection。 */
    private static Collection<?> valuesOf(Object container) {
        if (container == null) return null;
        try {
            if (container instanceof Map) return ((Map<?, ?>) container).values();
            if (container instanceof Collection) return (Collection<?>) container;
            Method m = container.getClass().getMethod("values");
            Object v = m.invoke(container);
            if (v instanceof Collection) return (Collection<?>) v;
        } catch (Throwable ignored) {
        }
        return null;
    }

    /**
     * 一次性把 mChanges 里那个 change 对象的结构写到 /data/system/follow_change.txt。
     * 本机它叫 ChangeInfo，getMode()/mMode 都取不到，需要离线看真正的字段名。
     */
    private static void dumpChange(Object change) {
        if (sDumpedChange || change == null) return;
        sDumpedChange = true;
        StringBuilder sb = new StringBuilder();
        try {
            Class<?> c = change.getClass();
            while (c != null && c != Object.class) {
                sb.append("== ").append(c.getName()).append('\n');
                Field[] fs = c.getDeclaredFields();
                for (int i = 0; i < fs.length; i++) {
                    boolean st = java.lang.reflect.Modifier.isStatic(fs[i].getModifiers());
                    sb.append(st ? "  S " : "  F ").append(fs[i].getType().getSimpleName())
                            .append(' ').append(fs[i].getName());
                    if (!st) {
                        try {
                            fs[i].setAccessible(true);
                            Object v = fs[i].get(change);
                            String t = v == null ? "null" : v.getClass().getSimpleName();
                            if (v instanceof Integer || v instanceof Boolean
                                    || v instanceof Long) {
                                sb.append(" = ").append(v);
                            } else {
                                sb.append(" : ").append(t);
                            }
                        } catch (Throwable ignored) {
                        }
                    }
                    sb.append('\n');
                }
                Method[] ms = c.getDeclaredMethods();
                for (int i = 0; i < ms.length; i++) {
                    String n = ms[i].getName().toLowerCase();
                    if (!n.contains("mode") && !n.contains("leash") && !n.contains("target")
                            && !n.contains("container") && !n.contains("bounds")) {
                        continue;
                    }
                    sb.append("  M ").append(ms[i].getName()).append('(');
                    Class<?>[] pt = ms[i].getParameterTypes();
                    for (int k = 0; k < pt.length; k++) {
                        if (k > 0) sb.append(',');
                        sb.append(pt[k].getSimpleName());
                    }
                    sb.append(") -> ").append(ms[i].getReturnType().getSimpleName()).append('\n');
                }
                c = c.getSuperclass();
            }
        } catch (Throwable t) {
            sb.append("err ").append(t).append('\n');
        }
        try {
            java.io.FileOutputStream fos = new java.io.FileOutputStream(
                    "/data/system/follow_change.txt");
            fos.write(sb.toString().getBytes("UTF-8"));
            fos.close();
        } catch (Throwable t) {
            XLog.e("follow change dump", t);
        }
    }

    private static volatile boolean sDumpedChange;

    private static boolean bool(Object o, String name) {
        Object v = field(o, name);
        return v instanceof Boolean && ((Boolean) v).booleanValue();
    }

    /** 取 change 的 mode（getMode() 拿不到就读 mMode 字段）。 */
    private static int modeOf(Object change) {
        int m = intOf(field(change, "mReadyMode"));
        if (m < 0) m = intOf(call(change, "getMode"));
        if (m < 0) m = intOf(field(change, "mMode"));
        return m;
    }

    private static int intOf(Object v) {
        return v instanceof Integer ? ((Integer) v).intValue() : -1;
    }

    private static int rectLeft(Object r) {
        Object v = field(r, "left");
        return v instanceof Integer ? ((Integer) v).intValue() : 0;
    }

    private static int rectBottom(Object r) {
        Object v = field(r, "bottom");
        return v instanceof Integer ? ((Integer) v).intValue() : -1;
    }

    private static int rectTop(Object r) {
        Object v = field(r, "top");
        return v instanceof Integer ? ((Integer) v).intValue() : -1;
    }

    /** 按「方法名 + 参数个数」反射调用（Transaction 上方法极多，签名硬编码容易漏）。 */
    private static Object call(Object o, String name, Object... args) {
        if (o == null) return null;
        int want = args == null ? 0 : args.length;
        try {
            Class<?> c = o.getClass();
            while (c != null) {
                Method[] ms = c.getDeclaredMethods();
                for (int i = 0; i < ms.length; i++) {
                    Method m = ms[i];
                    if (!m.getName().equals(name) || m.getParameterTypes().length != want) continue;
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
