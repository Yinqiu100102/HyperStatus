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
        sHooked = true;
        XLog.i("follow hooked capture=" + sCapture + " sigs=" + sSigs);
        startWatchdog();
        startDiagLoop();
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
                    if (type == 2000) {
                        sStatusWindow = win;
                        sCapture = "addWindowLw";
                        XLog.i("follow: status bar window captured");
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
