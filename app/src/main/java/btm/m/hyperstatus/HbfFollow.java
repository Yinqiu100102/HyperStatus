package btm.m.hyperstatus;

import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.provider.Settings;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 鐘舵€佹爮璺熼殢锛堢Щ妞?HBF 鐘舵€佹爮璺熼殢 4.4.2 鐨勭畻娉曪級銆? *
 * 閫嗗悜 HBF 4.4.2锛坈om.hbf.statusbarfollow 4.4.2锛宻cope=system + com.android.systemui锛夊緱鍒板畠鐨勬牳蹇冿細
 *
 *   attachRealReparent(task/container, statusBarSurface, birthParentWindowContainer, dc, view, i, alpha)
 *     parent      = task.getStatusBarParent()          // 搴旂敤閭ｄ晶鐨勫鍣? *     birthParent = parent.getParent()                 // 鐘舵€佹爮鍘熸湰鐨勭埗锛圵indowContainer锛? *     birthSc     = birthParent.getSurfaceControl()
 *     tx.setAlpha(statusBarSc, alpha)
 *     tx.setLayer(statusBarSc, Integer.MAX_VALUE)      // 椤跺埌鏈€涓婂眰锛屼繚璇佺湅寰楄
 *     tx.reparent(statusBarSc, parentSc)               // 鈽?鐪熼噸鎸傚埌搴旂敤瀹瑰櫒
 *     tx.show(parentSc); tx.hide(other); tx.apply()
 *     璁板綍 sReparented / sReparentDc / sReparentSurface / sReparentBirthParent / sReparentBirthLayer
 *   restoreRealReparent() 鈫?setLayer(鍘?layer) + reparent(鍘熺埗) + setAlpha(1f) + apply()
 *
 * 涔熷氨鏄锛氬畠鎶娿€岀姸鎬佹爮鑷繁鐨?surface銆嶅湪杞満鏈熼棿涓存椂鎸傚埌搴旂敤绐楀彛鐨勫鍣ㄤ笅闈紝
 * 浜庢槸鐘舵€佹爮鍦ㄨ瑙変笂灏辫窡鐫€搴旂敤鍗＄墖涓€璧峰姩锛岀粨鏉熸椂鍐嶆寕鍥炲師澶勩€? *
 * 鏈被鎸夊悓涓€濂楅『搴忓疄鐜帮紝鍙緷璧?WindowManager 鐨勫叕鍏卞弽灏勯潰锛圱ransition / TransitionInfo /
 * WindowState / SurfaceControl.Transaction锛夛紝涓嶇 systemui 渚х殑浠讳綍涓滆タ銆? */
public final class HbfFollow {

    private static final String CLS_TRANSITION = "com.android.server.wm.Transition";
    private static final String[] TRANSITION_CLASSES = {
            "com.android.server.wm.Transition",
            "com.android.server.wm.TransitionImpl",
            "com.android.server.wm.TransitionController",
    };
    private static final String[] START_METHODS = {
            "onTransitionReady", "startAnimation", "onTransactionReady",
    };
    private static final String[] END_METHODS = {
            "finishTransition", "abort", "onAbort", "cleanUpInternal",
    };
    private static final String CLS_DISPLAY_CONTENT = "com.android.server.wm.DisplayContent";

    /** 鍗℃鐪嬮棬鐙楋細鏃犺鍥炶皟涓笉涓紝杩欎釜鏃堕棿鍚庝竴瀹氭寕鍥炲師澶?*/
    private static final long WATCHDOG_MS = 2000L;

    private static ClassLoader sCl;
    private static android.content.Context sCtx;
    private static volatile Object sDisplayContent;

    /** 鐘舵€佹爮 surface 涓庡畠鐨勫嚭鐢熶俊鎭?*/
    private static volatile Object sSbSc;
    private static volatile int sSbLayer = -1;
    private static volatile Object sBirthParentSc;
    private static volatile Object sParentContainer;
    private static volatile Object sReparentedSc;
    private static volatile boolean sActive;

    private static volatile int sStarted;
    private static volatile int sRestored;
    private static volatile int sFail;
    private static volatile int sSkipped;
    private static volatile String sLastErr = "-";
    private static volatile String sLastInfo = "-";
    private static volatile boolean sHooked;

    private static volatile int sRestoreFail;
    private static volatile String sLastWritten = "";
    private static int sProbe;

    private static volatile long sStartAt;

    private static HandlerThread sThread;
    private static Handler sHandler;

    private HbfFollow() {
    }

    /**
     * 鏃╂湡閽?DisplayContent 鏋勯€犲櫒鎶撳疄渚嬨€?     *
     * 蹇呴』鍦?handleLoadPackage 闃舵灏辨寕涓婏細绛夊埌 Application.onCreate 鏃讹紝
     * WindowManagerService 鏃╁氨鎶?DisplayContent 寤哄ソ浜嗭紝鏋勯€犲櫒閽╁瓙姘歌繙涓嶄細鍐嶈Е鍙戯紝
     * sDisplayContent 灏变細涓€鐩存槸 null锛屽悗闈㈡墍鏈夊彞鏌勬煡鎵鹃兘浼氬け璐ャ€?     * 杩欓噷鍙寕鏋勯€犲櫒銆佷笉鏀硅涓猴紝涓嶄細褰卞搷鍚姩銆?     */
    static void hookDisplayContentEarly(ClassLoader cl) {
        sCl = cl;
        hookDisplayContent();
    }

    static void start(ClassLoader cl, android.content.Context ctx) {
        sCl = cl;
        sCtx = ctx != null ? ctx : currentApp();
        if (sDisplayContent == null) hookDisplayContent();
        hookTransitions();
        ensureThread();
        probeStub();
        hookMiuiImpl();
        hookSurfaceAnimator();
        XLog.i("hbf follow started hooked=" + sHooked + " ctx=" + (sCtx != null)
                + " dc=" + (sDisplayContent != null));
        // 鍏堝悓姝ュ啓涓€娆★紝纭 Settings 鍐欏叆杩欐潯璺槸閫氱殑
        writeDiag();
        MAIN.postDelayed(DIAG_LOOP, 1500L);
    }

    /**
     * 鎷?Context 鍙兘璧般€屽凡缁忓瓨鍦ㄧ殑 Application銆嶃€?     *
     * 缁濆涓嶈兘璋?ActivityThread.systemMain()锛氶偅浼氬嚟绌哄啀寤轰竴涓?ActivityThread锛?     * 鎵撴柇 SystemServer.startOtherServices 鈫?installSystemProviders 鐨勬甯稿簭鍒楋紝
     * 缁撴灉鏄?system_server 鍦ㄨ provider 鏃跺穿鎺夈€佹棤闄愰噸鍚紙宸插疄娴嬭俯杩囪繖涓潙锛夈€?     */
    /**
     * 探测 MIUI 自己的跟随实现是否可用。
     *
     * services.jar 里的 BarFollowAnimationStub 全是空方法（getStatusBarSurfaceControl 直接 return null），
     * 真实现在 /system_ext/framework/miui-services.jar 的 BarFollowAnimationImpl，
     * 由 MiuiStubUtil 在运行时替换。这里把实现类名和几个静态门打出来。
     */
    private static void probeStub() {
        try {
            Class<?> stub = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.BarFollowAnimationStub", sCl);
            if (stub == null) {
                sStubInfo = "stub-class-missing";
                return;
            }
            Object inst = call(stub, "getInstance");
            String implCls = inst == null ? "null" : inst.getClass().getName();
            StringBuilder sb = new StringBuilder("impl=" + implCls);
            Class<?> u = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.BarFollowAnimationUtils", sCl);
            if (u != null) {
                sb.append(" lvl=").append(staticInt(u, "computilityLevel"));
                sb.append(" beyond=").append(staticBool(u, "isBeyondNormalLevel"));
                sb.append(" noMulti=").append(staticBool(u, "disableMultiBars"));
            } else {
                sb.append(" utils-missing");
            }
            sStubInfo = sb.toString();
            XLog.i("hbf stub probe: " + sStubInfo);
        } catch (Throwable t) {
            sStubInfo = "probe-err:" + t.getClass().getSimpleName();
            XLog.e("hbf stub probe", t);
        }
    }

    private static Object staticField(Class<?> c, String name) {
        try {
            java.lang.reflect.Field f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String staticInt(Class<?> c, String name) {
        Object v = staticField(c, name);
        return v instanceof Integer ? String.valueOf(v) : "-";
    }

    private static String staticBool(Class<?> c, String name) {
        Object v = staticField(c, name);
        return v instanceof Boolean ? String.valueOf(v) : "-";
    }

    private static volatile String sStubInfo = "-";

    private static android.content.Context currentApp() {        try {
            android.app.Application app = android.app.AndroidAppHelper.currentApplication();
            if (app != null) return app;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final Runnable DIAG_LOOP = new Runnable() {
        @Override
        public void run() {
            try {
                writeDiag();
                if (sActive && System.currentTimeMillis() - sStartAt > WATCHDOG_MS + 500L
                        && readInt("hidepill_af_debug_hold", 0) <= 0) {
                    restore("watchdog-main");
                }
            } catch (Throwable t) {
                XLog.e("hbf diag", t);
            } finally {
                MAIN.removeCallbacks(this);
                MAIN.postDelayed(this, 1500L);
            }
        }
    };
    private static boolean ensureThread() {
        if (sHandler != null) return true;
        try {
            sThread = new HandlerThread("hbf-follow");
            sThread.start();
            sHandler = new Handler(sThread.getLooper());
            return true;
        } catch (Throwable t) {
            XLog.e("hbf thread", t);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 鎸傞挬
    // ------------------------------------------------------------------

    private static void hookDisplayContent() {
        try {
            Class<?> dc = XposedHelpers.findClassIfExists(CLS_DISPLAY_CONTENT, sCl);
            if (dc == null) {
                XLog.i("hbf: DisplayContent class not found");
                return;
            }
            XposedBridge.hookAllConstructors(dc, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) sDisplayContent = param.thisObject;
                }
            });
            // fallback: capture the instance on any getDisplayPolicy() call
            XposedBridge.hookAllMethods(dc, "getDisplayPolicy", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject != null) sDisplayContent = param.thisObject;
                }
            });
            XLog.i("hbf: DisplayContent hooked");
        } catch (Throwable t) {
            XLog.e("hbf hook dc", t);
        }
    }

    /**
     * 挂 MIUI 自己的跟随实现，看它什么时候真正动用状态栏。
     *
     * 反编译 miui-services.jar 得到 BarFollowAnimationImpl 的方法表，
     * 其中 reparentCaptionBar2StatusBarLeash(Transaction, WindowState, SurfaceControl)
     * 就是「把状态栏 reparent 到 leash」那一步。如果它在转场时被调用，
     * 说明原生跟随确实在跑，我们可以在同一个事务里补自己的动作；
     * 如果从不调用，就说明这个机型/模式被门控挡掉了。
     */
    private static void hookMiuiImpl() {
        try {
            Class<?> impl = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.BarFollowAnimationImpl", sCl);
            if (impl == null) {
                XLog.i("hbf: BarFollowAnimationImpl not found");
                return;
            }
            XposedBridge.hookAllMethods(impl, "reparentCaptionBar2StatusBarLeash",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            sMiuiReparent++;
                        }
                    });
            // 关键：MIUI 自己会为每个应用 task 建 leash，结果是一个 Pair(taskBarSurface, leash)。
            // 在它刚建好的这一刻把状态栏 reparent 进去，就等于参加它自己的动画事务，
            // 不会被 WindowManager 的布局覆盖。
            XposedBridge.hookAllMethods(impl, "onAppTaskBarLeashCreate",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            sMiuiLeashCreate++;
                            try {
                                leashFromPair(param.getResult());
                            } catch (Throwable t) {
                                XLog.e("hbf leash hook", t);
                            }
                        }
                    });
            // leash 销毁时挂回原处
            XposedBridge.hookAllMethods(impl, "onAppTaskBarLeashRemoved",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            sMiuiLeashRemoved++;
                            try {
                                restore("leashRemoved");
                            } catch (Throwable t) {
                                XLog.e("hbf leash removed", t);
                            }
                        }
                    });
            XposedBridge.hookAllMethods(impl, "resetBarState",
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            sMiuiReset++;
                            try {
                                restore("resetBarState");
                            } catch (Throwable t) {
                                XLog.e("hbf reset", t);
                            }
                        }
                    });
            sMiuiHooked = true;
            XLog.i("hbf: BarFollowAnimationImpl hooked");
        } catch (Throwable t) {
            XLog.e("hbf hook miui impl", t);
        }
    }

    private static volatile int sMiuiLeashRemoved;

    /**
     * 从 onAppTaskBarLeashCreate 的返回值 Pair 里取出 leash，把状态栏挂进去。
     * Pair 一般是 (taskBarSurface, appLeash)，取能用的那个。
     */
    private static void leashFromPair(Object result) {
        if (result == null) {
            sLastErr = "leash-pair-null";
            return;
        }
        Object a = fieldOf(result, "first");
        Object b = fieldOf(result, "second");
        Object leash = pickLeash(a, b);
        if (leash == null) {
            sLastErr = "leash-none:" + simple(a) + "/" + simple(b);
            return;
        }
        Object sbSc = statusBarSurface();
        if (sbSc == null) {
            sLastErr = "leash-no-sb:" + sLastErr;
            return;
        }
        Object birth = birthSurfaceOfStatusBar();
        if (birth == null) {
            sLastErr = "leash-no-birth";
            return;
        }
        if (sReparentedSc != null) restore("leash-restart");
        Object tx = newTransaction();
        if (tx == null) return;
        try {
            int prevLayer = layerOf(sbSc);
            call(tx, "setAlpha", new Class<?>[]{android.view.SurfaceControl.class, float.class},
                    sbSc, followAlpha());
            call(tx, "setLayer", new Class<?>[]{android.view.SurfaceControl.class, int.class},
                    sbSc, Integer.MAX_VALUE);
            call(tx, "reparent", new Class<?>[]{android.view.SurfaceControl.class,
                    android.view.SurfaceControl.class}, sbSc, leash);
            call(tx, "apply", new Class<?>[]{});
            sReparentedSc = sbSc;
            sBirthParentSc = birth;
            sSbLayer = prevLayer;
            sActive = true;
            sStarted++;
            sStartAt = System.currentTimeMillis();
            sLastErr = "-";
            sLastInfo = "leash ok layer=" + prevLayer;
            scheduleWatchdog();
            XLog.i("hbf: reparented into MIUI task leash, prevLayer=" + prevLayer);
        } catch (Throwable t) {
            sRestoreFail++;
            sLastErr = t.getClass().getSimpleName();
            XLog.e("hbf leash reparent", t);
        }
    }

    private static Object pickLeash(Object a, Object b) {
        String na = a == null ? "" : a.getClass().getName();
        String nb = b == null ? "" : b.getClass().getName();
        boolean aOk = na.contains("SurfaceControl");
        boolean bOk = nb.contains("SurfaceControl");
        if (aOk && !bOk) return a;
        if (bOk && !aOk) return b;
        return a != null ? a : b;
    }

    /** 状态栏当前父层 surface（用于挂回） */
    private static Object birthSurfaceOfStatusBar() {
        Object container = statusBarContainer();
        return findBirthParentSurface(container);
    }

    private static volatile boolean sMiuiHooked;
    private static volatile int sMiuiReparent;
    private static volatile int sMiuiLeashCreate;
    private static volatile int sMiuiReset;

    private static volatile int sLeashCreated;
    private static volatile int sLeashReparented;
    private static volatile String sLeashInfo = "-";

    /**
     * 关键钩子：SurfaceAnimator.createAnimationLeash(...) → SurfaceControl
     *
     * 这是 WM 真正创建「动画 leash」的地方，而且它带着 WM 自己的 Transaction。
     * 在这个事务里把状态栏 reparent 进 leash，就和 leash 创建原子生效，
     * 不会被 WindowManager 后续的布局覆盖——这正是之前用独立事务失败的原因。
     */
    private static void hookSurfaceAnimator() {
        try {
            Class<?> sa = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.SurfaceAnimator", sCl);
            if (sa == null) {
                sLeashInfo = "sa-missing";
                return;
            }
            XposedBridge.hookAllMethods(sa, "createAnimationLeash", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    sLeashCreated++;
                    try {
                        Object animatable = param.args != null && param.args.length > 0
                                ? param.args[0] : null;
                        Object leash = param.getResult();
                        Object wmTx = param.args != null && param.args.length > 2
                                ? param.args[2] : null;
                        onLeashCreated(animatable, leash, wmTx);
                    } catch (Throwable t) {
                        XLog.e("hbf leash create", t);
                    }
                }
            });
            // 注意：removeLeash / cancelAnimation 在一次转场里会被几十个窗口调用，
            // 在这里复原会把跟随提前打断（实测「只跟一小下」就是这个原因）。
            // 复原统一交给 finishTransition / resetBarState / 看门狗。
            sLeashInfo = "sa-hooked";
            XLog.i("hbf: SurfaceAnimator hooked");
        } catch (Throwable t) {
            sLeashInfo = "sa-err:" + t.getClass().getSimpleName();
            XLog.e("hbf hook SurfaceAnimator", t);
        }
    }

    /**
     * 优先用 MIUI 设计好的入口：Task.getStatusBarParent() 返回的 SurfaceControl。
     * 这是 MIUI 自己 BarFollowAnimationImpl 用来挂状态栏的容器，由它的动画控制器驱动；
     * 只有在拿不到 Task 时才退回「挂进 WindowState 的 animation leash」。
     */
    private static Object miuiTargetSurface(Object fallbackLeash) {
        try {
            Object task = findTaskFromDisplay(sDisplayContent);
            if (task != null) {
                Object t = call(task, "getStatusBarParent");
                if (t == null) t = fieldOf(task, "mStatusBarParent");
                if (t != null) {
                    sTargetSrc = "taskParent";
                    return t;
                }
            }
        } catch (Throwable ignored) {
        }
        sTargetSrc = "leash";
        return fallbackLeash;
    }

    private static volatile String sTargetSrc = "-";

    private static void onLeashCreated(Object animatable, Object leash, Object wmTx) {
        if (sLeashCreated <= 10) {
            sLeashInfo = simple(animatable) + "/leash=" + (leash != null ? 1 : 0);
            XLog.i("hbf leash animatable=" + simple(animatable)
                    + " leash=" + simple(leash));
        }
        if (leash == null || !isAppAnimatable(animatable)) return;
        if (!enabled()) return;
        // 同一个 leash 只挂一次
        if (sReparentedSc != null && leash == sLastLeash) return;

        Object sbSc = sCachedSbSc;
        if (sbSc == null) {
            sbSc = statusBarSurface();
            if (sbSc != null) sCachedSbSc = sbSc;
        }
        if (sbSc == null) {
            sLastErr = "leash-no-sb";
            return;
        }
        Object birth = birthSurfaceOfStatusBar();
        if (birth == null) {
            sLastErr = "leash-no-birth";
            return;
        }
        Object target = miuiTargetSurface(leash);
        if (target == null) return;
        Object tx = wmTx != null ? wmTx : newTransaction();
        if (tx == null) return;
        try {
            // 出生父层与原 layer 每次转场只记一次，避免被后续 leash 覆盖成 leash 自己
            if (sBirthParentSc == null) {
                sBirthParentSc = birth;
                sSbLayer = layerOf(sbSc);
                sSbSc = sbSc;
            }
            int prevLayer = sSbLayer;
            // 用 WM 自己的事务，和 leash 创建一起生效
            call(tx, "setLayer", new Class<?>[]{android.view.SurfaceControl.class, int.class},
                    sbSc, Integer.MAX_VALUE);
            call(tx, "reparent", new Class<?>[]{android.view.SurfaceControl.class,
                    android.view.SurfaceControl.class}, sbSc, target);
            // 挂进去之后把位置和矩阵归到原点，避免落在容器之外看不见
            call(tx, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class, float.class}, sbSc, 0f, 0f);
            call(tx, "setMatrix", new Class<?>[]{android.view.SurfaceControl.class,
                            float.class, float.class, float.class, float.class},
                    sbSc, 1f, 0f, 0f, 1f);
            if (tx == wmTx) {
                // 不额外 apply：由 WM 提交这个事务
            } else {
                call(tx, "apply", new Class<?>[]{});
            }
            sReparentedSc = sbSc;
            sLastLeash = leash;
            sLastAnimatable = animatable;
            sActive = true;
            sStarted++;
            sStartAt = System.currentTimeMillis();
            sLeashReparented++;
            sLastErr = "-";
            sLastInfo = "leash " + simple(animatable) + " layer=" + prevLayer;
            scheduleWatchdog();
            XLog.i("hbf: reparented sb into WM leash (" + simple(animatable) + ")");
        } catch (Throwable t) {
            sRestoreFail++;
            sLastErr = t.getClass().getSimpleName();
            XLog.e("hbf leash reparent", t);
        }
    }

    private static volatile Object sLastLeash;
    private static volatile Object sLastAnimatable;
    private static volatile Object sCachedSbSc;

    /** 只处理应用侧的动画容器（Task / ActivityRecord），别碰状态栏自己的 leash */
    /**
     * 只要不是状态栏/导航栏自己的窗口，就当作可跟随的目标。
     *
     * 之前试过用 attrs.type < 2000 严格筛应用窗口，结果大部分 leash 被排除、几乎不跟随
     * （sa 从 49/77 掉到 2/14），所以这里只排除状态栏(2000)/导航栏(2013)。
     */
    private static boolean isAppAnimatable(Object animatable) {
        if (animatable == null) return false;
        String n = animatable.getClass().getName();
        if (!n.startsWith("com.android.server.wm.")) return false;
        if (n.contains("WindowState")) {
            Object attrs = fieldOf(animatable, "mAttrs");
            Object type = attrs == null ? null : fieldOf(attrs, "type");
            if (type instanceof Integer) {
                int t = (Integer) type;
                // 只要应用主窗口（1..99），状态栏/导航栏/壁纸/输入法一概不挂
                return t >= 1 && t < 100;
            }
            return false;
        }
        return n.endsWith("Task") || n.endsWith("ActivityRecord")
                || n.contains("TaskFragment");
    }

    private static void hookTransitions() {
        for (String name : TRANSITION_CLASSES) {
            Class<?> c;
            try {
                c = XposedHelpers.findClassIfExists(name, sCl);
            } catch (Throwable t) {
                c = null;
            }
            if (c == null) continue;
            for (String m : START_METHODS) hookOn(c, m, true);
            for (String m : END_METHODS) hookOn(c, m, false);
            sHooked = true;
            XLog.i("hbf: transition hooked " + name);
        }
    }

    private static void hookOn(Class<?> c, String method, final boolean start) {
        try {
            XposedBridge.hookAllMethods(c, method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (start) onTransitionStart(param.thisObject, param.args);
                        else onTransitionEnd(method);
                    } catch (Throwable t) {
                        XLog.e("hbf transition cb", t);
                    }
                }
            });
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 杞満鐢熷懡鍛ㄦ湡
    // ------------------------------------------------------------------

    /**
     * 浠庨挬瀛愬弬鏁伴噷鎶婇渶瑕佺殑涓滆タ鎹炲嚭鏉ャ€?     *
     * 瀹炴祴杩欏彴鏈哄櫒涓婇挬鍒扮殑褰㈡€佹槸锛?     *   self=TransitionImpl args=[SurfaceControl DisplayContent TransitionInfo ArrayList]
     *   self=Transition     args=[Integer SurfaceControl]      鈫?杩欎釜 Integer 灏辨槸 type
     * 鎵€浠?TransitionInfo / DisplayContent / type 鍏ㄩ儴浠庡弬鏁板彇锛屾瘮浠?thisObject 涓婂弽灏勫彲闈犲緱澶?     * 锛圚BF 涔熸槸浠庡弬鏁版嬁 dc 鐨勶細瀹冩棩蹇楅噷鏈?"reparent skip: null arg dc="锛夈€?     */
    private static final class Args {
        Object info;
        Object dc;
        int type = -1;
    }

    private static Args parseArgs(Object[] args) {
        Args r = new Args();
        if (args == null) return r;
        for (Object a : args) {
            if (a == null) continue;
            String n = a.getClass().getName();
            if (n.contains("TransitionInfo")) {
                // 真 TransitionInfo 才有 getChanges；名字像但没这方法的跳过
                if (r.info == null && hasChanges(a)) r.info = a;
                else if (r.info == null) r.info = a;
            } else if (n.contains("DisplayContent")) {
                r.dc = a;
            } else if (a instanceof Integer && r.type < 0) {
                r.type = (Integer) a;
            }
        }
        if (r.info != null) {
            Object t = call(r.info, "getType");
            if (t instanceof Integer) r.type = (Integer) t;
        }
        return r;
    }

    private static boolean hasChanges(Object info) {
        return changesSize(info) > 0;
    }

    
    /** TransitionInfo 里 changes 的数量；取不到返回 0 */
    private static int changesSize(Object info) {
        if (info == null) return 0;
        Object changes = null;
        for (String m : new String[]{"getChanges", "getTargets"}) {
            changes = call(info, m);
            if (changes != null) break;
        }
        if (changes == null) changes = fieldOf(info, "mChanges");
        if (changes == null) changes = fieldOf(info, "mTargets");
        return flatten(changes).size();
    }

    private static void onTransitionStart(Object self, Object[] args) {
        if (!enabled()) {
            if (sActive) restore("disabled");
            return;
        }
        Args pa = parseArgs(args);
        // 参数里的 TransitionInfo 往往是空壳（实测 getChanges() 返回 ArrayList/0），
        // 真正的 changes 在 Transition 对象自己的 mInfo / getInfo() 上，所以两边都看。
        Object selfInfo = call(self, "getInfo");
        if (selfInfo == null) selfInfo = fieldOf(self, "mInfo");
        if (pa.info == null || changesSize(pa.info) == 0) {
            if (selfInfo != null && changesSize(selfInfo) > 0) pa.info = selfInfo;
            else if (pa.info == null) pa.info = selfInfo;
        }
        if (pa.dc != null) sDisplayContent = pa.dc;
        int type = pa.type;
        recordType(type);
        if (type > 0 && !allowedType(type)) {
            sSkipped++;
            sLastInfo = "skip type=" + type;
            return;
        }
        if (skipRecents()) {
            String pkg = targetPackage(pa.info);
            if (pkg != null && (pkg.equals("com.miui.home")
                    || pkg.toLowerCase(Locale.US).contains("recents"))) {
                sSkipped++;
                sLastInfo = "skip-recents pkg=" + pkg;
                return;
            }
        }
        if (sActive) restore("restart");
        Object tx = newTransaction();
        if (tx == null) {
            sFail++;
            sLastErr = "tx";
            return;
        }
        try {
            Object sbSc = statusBarSurface();
            String sbErr = sbSc == null ? sLastErr : null;
            if (sbSc == null) {
                sFail++;
                sLastErr = sbErr != null ? sbErr : "no-sb";
                return;
            }
            // reparent 路径不需要卡片矩形，先走它（Task.getStatusBarParent 直接给 SurfaceControl）
            Object container = statusBarContainer();
            Object task = findTaskContainer(pa.info);
            if (task == null) {
                // TransitionInfo 在钩到的时点还是空壳（实测 mChanges 为空），
                // 所以直接从 DisplayContent 取「当前顶层 Task」——它就是这次要打开的应用任务。
                task = findTaskFromDisplay(sDisplayContent);
                if (task != null) sProbeInfo = sProbeInfo + " disp-task=1";
            }
            // 优先挂到「正在做动画的 leash」上：Task.getStatusBarParent() 那个容器不参与缩放，
            // 挂上去看不出跟随；change.getLeash() 才是被动画驱动的 surface。
            Object leash = appChangeLeash(pa.info);
            Object targetSc = leash;
            String targetSrc = "leash";
            if (targetSc == null && task != null) {
                targetSc = call(task, "getStatusBarParent");
                if (targetSc == null) targetSc = fieldOf(task, "mStatusBarParent");
                targetSrc = "taskParent";
            }
            Object birthSc = findBirthParentSurface(container);

            if (targetSc != null && birthSc != null) {
                Object sc = sbSc;
                Object txr = newTransaction();
                if (txr == null) {
                    sFail++;
                    sLastErr = "tx";
                    return;
                }
                int prevLayer = layerOf(sc);
                call(txr, "setAlpha", new Class<?>[]{android.view.SurfaceControl.class, float.class},
                        sc, followAlpha());
                call(txr, "setLayer", new Class<?>[]{android.view.SurfaceControl.class, int.class},
                        sc, Integer.MAX_VALUE);
                // 调试：验证位置是否可控（会不会被 WM 每帧覆盖）
                int dbgMove = readInt("hidepill_af_debug_move", 0);
                if (dbgMove != 0) {
                    call(txr, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                            float.class, float.class}, sc, 0f, (float) dbgMove);
                }
                call(txr, "reparent", new Class<?>[]{android.view.SurfaceControl.class,
                        android.view.SurfaceControl.class}, sc, targetSc);
                call(txr, "show", new Class<?>[]{android.view.SurfaceControl.class}, targetSc);
                call(txr, "apply", new Class<?>[]{});

                sReparentedSc = sc;
                sBirthParentSc = birthSc;
                sSbLayer = prevLayer;
                sActive = true;
                sStarted++;
                sStartAt = System.currentTimeMillis();
                sLastErr = "-";
                sLastInfo = "reparent ok via=" + targetSrc + " layer=" + prevLayer;
                scheduleWatchdog();
                XLog.i("hbf: reparented sb into task.getStatusBarParent, prevLayer=" + prevLayer);
                return;
            }

            // reparent 鎷夸笉鍒扮洰鏍囷紝閫€鍥炵煩闃垫柟妗堬紙瑙嗚涓婁細琚?WM 瑕嗙洊锛屼粎浣滃厹搴曪級
            String reparentWhy = "task=" + (task != null ? 1 : 0)
                    + " target=" + (targetSc != null ? 1 : 0)
                    + " birth=" + (birthSc != null ? 1 : 0);
            int[] card = cardRect(pa.info);
            int[] sbRect = rectOf(container);
            if (card == null || sbRect == null) {
                sFail++;
                sLastErr = "no-reparent(" + reparentWhy + ") card="
                        + (card != null ? 1 : 0) + " rect=" + (sbRect != null ? 1 : 0);
                return;
            }
        } catch (Throwable t) {
            sFail++;
            sLastErr = t.getClass().getSimpleName();
            XLog.e("hbf start", t);
        }
    }

    /**
     * 鎵惧埌搴旂敤绐楀彛瀵瑰簲鐨?Task 瀹瑰櫒銆?     *
     * change.getContainer() 鍦?4.0 涓婁竴鑸繑鍥?TaskFragment 涔嬬被锛屼笉涓€瀹氱洿鎺ユ槸 Task锛?     * 鎵€浠ユ部 getParent()/mParent 寰€涓婅蛋鍑犲眰锛屾壘绫诲悕鏄?Task 鐨勯偅涓€?     */
    private static Object findTaskContainer(Object info) {
        if (info == null) return null;
        Object changes = null;
        for (String m : new String[]{"getChanges", "getTargets"}) {
            changes = call(info, m);
            if (changes != null) break;
        }
        if (changes == null) changes = fieldOf(info, "mChanges");
        java.util.List<Object> flat = flatten(changes);
        sProbeInfo = simple(info) + " ch=" + (changes == null ? "-" : simple(changes))
                + "/" + flat.size();
        dumpInfoShape(info);
        if (sProbe++ < 3) XLog.i("hbf task probe: " + sProbeInfo);
        for (Object ch : flat) {
            Object c = call(ch, "getContainer");
            if (c == null) c = fieldOf(ch, "mContainer");
            Object t = walkToTask(c, 0);
            if (t != null) return t;
        }
        return null;
    }

    private static volatile String sProbeInfo = "-";
    private static volatile String sShapeInfo = "-";

    /** 一次性把 TransitionInfo 的真实字段/方法名打出来，避免继续猜访问器 */
    private static void dumpInfoShape(Object info) {
        if (info == null || !"-".equals(sShapeInfo)) return;
        try {
            StringBuilder sb = new StringBuilder("shape:");
            Class<?> k = info.getClass();
            for (java.lang.reflect.Field f : k.getDeclaredFields()) {
                sb.append(' ').append(f.getName());
            }
            sb.append(" |M:");
            for (java.lang.reflect.Method m : k.getDeclaredMethods()) {
                if (m.getParameterCount() == 0) sb.append(' ').append(m.getName());
            }
            String s = sb.toString();
            sShapeInfo = s.length() > 900 ? s.substring(0, 900) : s;
            XLog.i("hbf " + sShapeInfo);
        } catch (Throwable t) {
            sShapeInfo = "shape-err";
        }
    }

    /**
     * 取「正在被动画驱动的 leash」。
     *
     * 转场里真正会缩放/位移的是 TransitionInfo.Change 的 leash（WM 为每个窗口建的动画层），
     * 所以要把状态栏挂到它下面，才会跟着应用卡片一起动。
     */
    private static Object appChangeLeash(Object info) {
        if (info == null) return null;
        Object changes = null;
        for (String m : new String[]{"getChanges", "getTargets"}) {
            changes = call(info, m);
            if (changes != null) break;
        }
        if (changes == null) changes = fieldOf(info, "mChanges");
        for (Object ch : flatten(changes)) {
            Object l = leashOf(ch);
            if (l == null) continue;
            // 跳过状态栏自己那一项，其余第一个能动的就是应用窗口
            Object cont = call(ch, "getContainer");
            if (cont == null) cont = fieldOf(ch, "mContainer");
            if (cont != null && cont.getClass().getName().contains("WindowState")) {
                Object attrs = fieldOf(cont, "mAttrs");
                Object type = attrs == null ? null : fieldOf(attrs, "type");
                if (type instanceof Integer && ((Integer) type) == 2000) continue;
            }
            return l;
        }
        return null;
    }

    /**
     * 从 DisplayContent 直接取顶层 Task。
     *
     * 4.0 上 TransitionInfo.mChanges 在转场回调时点还是空的，拿不到「哪个应用」，
     * 但当前顶层 Task 就是这次要显示的应用任务，等价且更直接。
     */
    private static Object findTaskFromDisplay(Object dc) {
        if (dc == null) return null;
        // 先试直接给 Task 的取值器
        for (String m : new String[]{"getFocusedRootTask", "getTopRootTask",
                "getRootTask", "getFocusedTask"}) {
            Object t = call(dc, m);
            Object hit = walkToTask(t, 0);
            if (hit != null) return hit;
        }
        // 再走 TaskDisplayArea
        for (String m : new String[]{"getDefaultTaskDisplayArea", "getTaskDisplayArea"}) {
            Object area = call(dc, m);
            if (area == null) continue;
            for (String mm : new String[]{"getTopRootTask", "getFocusedRootTask"}) {
                Object t = call(area, mm);
                Object hit = walkToTask(t, 0);
                if (hit != null) return hit;
            }
        }
        // 最后按窗口类型找 Task
        Object t = walkForTypeCls(dc, "Task", 0);
        return walkToTask(t, 0);
    }

    private static Object walkForTypeCls(Object node, String cls, int depth) {
        if (node == null || depth > 14) return null;
        if (node.getClass().getName().endsWith(cls)) return node;
        Object children = call(node, "getChildren");
        if (children == null) children = fieldOf(node, "mChildren");
        if (children instanceof Iterable) {
            for (Object ch : (Iterable<?>) children) {
                Object hit = walkForTypeCls(ch, cls, depth + 1);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    private static Object walkToTask(Object node, int depth) {
        if (node == null || depth > 12) return null;
        String n = node.getClass().getName();
        if (n.endsWith(".Task") || n.endsWith("Task")) {
            try {
                node.getClass().getMethod("getStatusBarParent");
                return node;
            } catch (Throwable ignored) {
            }
            if (fieldOf(node, "mStatusBarParent") != null) return node;
        }
        Object p = call(node, "getParent");
        if (p == null) p = fieldOf(node, "mParent");
        return walkToTask(p, depth + 1);
    }

    /**
     * 鐘舵€佹爮鍘熸潵鐨勭埗灞?surface銆俫etParent() 鐨?surface 鏈夋椂鏄?null锛?     * 鎵€浠ュ線涓婂璧板嚑灞傦紝鍙栫涓€涓潪绌?surface 浣滀负銆屽嚭鐢熺埗灞傘€嶃€?     */
    private static Object findBirthParentSurface(Object container) {
        Object node = container;
        for (int i = 0; i < 4 && node != null; i++) {
            Object p = call(node, "getParent");
            if (p == null) p = fieldOf(node, "mParent");
            if (p == null) return null;
            Object sc = surfaceOf(p);
            if (sc != null) return sc;
            node = p;
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 鐭╅樀鍙樻崲锛堜繚鐣欎綔涓烘棤 reparent 鏃剁殑鍏滃簳鎵嬫锛?    // ------------------------------------------------------------------

    private static final long ANIM_MS = 260L;
    private static final long TICK_MS = 10L;

    private static volatile float sBasePosX, sBasePosY;
    private static volatile int sSbW = 1, sSbH = 1;
    private static volatile float sCardCx, sCardCy, sCardSx = 1f, sCardSy = 1f;

    private static final Runnable TRANSFORM = new Runnable() {
        @Override
        public void run() {
            try {
                tickTransform();
                if (sActive && System.currentTimeMillis() - sStartAt < ANIM_MS) {
                    sHandler.removeCallbacks(this);
                    sHandler.postDelayed(this, TICK_MS);
                }
            } catch (Throwable t) {
                XLog.e("hbf transform", t);
            }
        }
    };

    /** 姣忓抚鎶婄姸鎬佹爮浠庛€屽崱鐗囧昂瀵?浣嶇疆銆嶅钩婊戞媺鍥炲師灏哄/鍘熶綅缃?*/
    private static void tickTransform() {
        Object sc = sSbSc;
        if (sc == null || !sActive) return;
        float t = Math.min(1f, (System.currentTimeMillis() - sStartAt) / (float) ANIM_MS);
        float ease = 1f - (1f - t) * (1f - t);
        float scale = Math.max(0, Math.min(100, readInt(Config.KEY_AF_SCALE, Config.DEFAULT_AF_SCALE))) / 100f;
        float move = Math.max(0, Math.min(100, readInt(Config.KEY_AF_MOVE, Config.DEFAULT_AF_MOVE))) / 100f;

        // 璧峰锛氱缉鍒板崱鐗囧ぇ灏忋€佺Щ鍒板崱鐗囦腑蹇冿紱缁撴潫锛?.0 / 鍘熶綅
        float sx = 1f + (sCardSx - 1f) * (1f - ease) * scale;
        float sy = sx;
        float pivotX = sSbW / 2f;
        float pivotY = sSbH / 2f;
        float dx = (sCardCx - (sBasePosX + pivotX)) * (1f - ease) * move;
        float dy = (sCardCy - (sBasePosY + pivotY)) * (1f - ease) * move;
        // 浣嶇Щ澶圭揣锛氱姸鎬佹爮缁濅笉鑳借鎺ㄥ埌灞忓箷澶?
        dx = Math.max(-160f, Math.min(160f, dx));
        dy = Math.max(-120f, Math.min(120f, dy));

        Object tx = newTransaction();
        if (tx == null) return;
        try {
            call(tx, "setMatrix", new Class<?>[]{android.view.SurfaceControl.class,
                            float.class, float.class, float.class, float.class},
                    sc, Math.max(0.05f, sx), 0f, 0f, Math.max(0.05f, sy));
            call(tx, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class, float.class}, sc, sBasePosX + dx, sBasePosY + dy);
            call(tx, "apply", new Class<?>[]{});
        } catch (Throwable t2) {
            XLog.e("hbf tick", t2);
        }
    }

    private static void onTransitionEnd(String why) {
        if (sActive) restore("transition:" + why);
    }

    /** 鍙窡 OPEN / CLOSE / TO_OPEN / TO_CLOSE锛圓OSP 甯搁噺 1~4锛?*/
    private static boolean allowedType(int type) {
        return type >= 1 && type <= 4;
    }

    private static void recordType(int type) {
        synchronized (TYPES) {
            Integer c = TYPES.get(type);
            TYPES.put(type, c == null ? 1 : c + 1);
        }
    }

    private static final java.util.Map<Integer, Integer> TYPES = new java.util.HashMap<>();

    private static int typeOf(Object t) {
        if (t == null) return -1;
        for (String m : new String[]{"getType", "getTransitType", "getTransitionType"}) {
            Object r = call(t, m);
            if (r instanceof Integer) return (Integer) r;
        }
        for (String f : new String[]{"mType", "mTransitType", "mTransitionType"}) {
            Object v = fieldOf(t, f);
            if (v instanceof Integer) return (Integer) v;
        }
        return -1;
    }

    private static float followAlpha() {
        // 调试开关：强制 alpha=0，用来判定 SurfaceControl 事务到底有没有生效
        if (readInt("hidepill_af_debug_alpha0", 0) != 0) return 0f;
        if (sCtx == null) return 1f;
        try {
            int v = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_HBF_ALPHA, Config.DEFAULT_HBF_ALPHA);
            v = Math.max(0, Math.min(100, v));
            return v / 100f;
        } catch (Throwable t) {
            return 1f;
        }
    }

    private static boolean skipRecents() {
        if (sCtx == null) return true;
        try {
            return Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_HBF_SKIP_RECENTS, 1) != 0;
        } catch (Throwable t) {
            return true;
        }
    }

    /** 浠?TransitionInfo 鐨?change 閲屽彇搴旂敤鍗＄墖鐨勭煩褰?*/
    private static int[] cardRect(Object info) {
        if (info == null) return null;
        Object changes = null;
        for (String m : new String[]{"getChanges", "getTargets"}) {
            changes = call(info, m);
            if (changes != null) break;
        }
        if (changes == null) changes = fieldOf(info, "mChanges");
        for (Object ch : flatten(changes)) {
            // getEndAbsBounds 鍦?4.0 涓婂疄娴嬪彲鐢紝浼樺厛鐢ㄥ畠锛涘叾浣欎粎浣滃厹搴?
            for (String m : new String[]{"getEndAbsBounds", "getStartAbsBounds",
                    "getEndBounds", "getStartBounds"}) {
                Object r = call(ch, m);
                if (!(r instanceof android.graphics.Rect)) continue;
                android.graphics.Rect rect = (android.graphics.Rect) r;
                if (rect.width() <= 0 || rect.height() <= 0) continue;
                return new int[]{rect.left, rect.top, rect.right, rect.bottom};
            }
        }
        return null;
    }

    /** 鐘舵€佹爮绐楀彛褰撳墠鐨?frame */
    private static int[] rectOf(Object windowContainer) {
        if (windowContainer == null) return null;
        Object frames = fieldOf(windowContainer, "mWindowFrames");
        Object rect = frames == null ? null : fieldOf(frames, "mFrame");
        if (rect instanceof android.graphics.Rect) {
            android.graphics.Rect r = (android.graphics.Rect) rect;
            if (r.width() > 0) return new int[]{r.left, r.top, r.right, r.bottom};
        }
        Object b = call(windowContainer, "getBounds");
        if (b instanceof android.graphics.Rect) {
            android.graphics.Rect r = (android.graphics.Rect) b;
            if (r.width() > 0) return new int[]{r.left, r.top, r.right, r.bottom};
        }
        return null;
    }

    private static int readInt(String key, int def) {
        if (sCtx == null) return def;
        try {
            return Settings.Global.getInt(sCtx.getContentResolver(), key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    /** 浠?TransitionInfo 閲岃鐩爣搴旂敤鍖呭悕锛堢敤浜庤烦杩囨渶杩戜换鍔★級 */
    private static String targetPackage(Object info) {
        try {
            if (info == null) return null;
            Object changes = null;
            for (String m : new String[]{"getChanges", "getTargets"}) {
                changes = call(info, m);
                if (changes != null) break;
            }
            if (changes == null) changes = fieldOf(info, "mChanges");
            if (changes == null) return null;
            java.util.List<Object> flat = flatten(changes);
            for (Object ch : flat) {
                Object comp = call(ch, "getActivityComponent");
                if (comp instanceof android.content.ComponentName) {
                    return ((android.content.ComponentName) comp).getPackageName();
                }
                Object task = call(ch, "getTaskInfo");
                if (task != null) {
                    Object base = call(task, "getBaseIntent");
                    if (base instanceof android.content.Intent) {
                        android.content.ComponentName cn =
                                ((android.content.Intent) base).getComponent();
                        if (cn != null) return cn.getPackageName();
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** List / Map / 鏁扮粍 缁熶竴鎽婂钩鎴愪竴涓?List */
    private static java.util.List<Object> flatten(Object container) {
        java.util.List<Object> out = new java.util.ArrayList<>();
        if (container == null) return out;
        try {
            if (container instanceof Iterable) {
                for (Object o : (Iterable<?>) container) out.add(o);
            } else if (container instanceof java.util.Map) {
                out.addAll(((java.util.Map<?, ?>) container).values());
            } else if (container.getClass().isArray()) {
                int n = java.lang.reflect.Array.getLength(container);
                for (int i = 0; i < n; i++) out.add(java.lang.reflect.Array.get(container, i));
            } else {
                out.add(container);
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static void scheduleWatchdog() {
        if (sHandler == null) return;
        sHandler.removeCallbacksAndMessages(null);
        sHandler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (sActive) restore("watchdog");
            }
        }, WATCHDOG_MS);
    }

    /** 鎶婄姸鎬佹爮澶嶄綅锛氱煩闃靛綊 1銆佷綅缃洖鍘熷 */
    /** 复位：reparent 模式挂回原始父层；矩阵模式把矩阵/位置还原 */
    private static void restore(String why) {
        // 调试：hold 期间不复原，用来静止截图判定 reparent 到底有没有视觉效果
        int hold = readInt("hidepill_af_debug_hold", 0);
        if (hold > 0 && System.currentTimeMillis() - sStartAt < hold) {
            return;
        }
        sActive = false;
        Object tx = newTransaction();
        if (tx == null) {
            sRestoreFail++;
            sLastErr = "restore-tx";
            return;
        }
        Object sc = sReparentedSc;
        Object birth = sBirthParentSc;
        if (sc != null) {
            if (birth == null) {
                sRestoreFail++;
                sLastErr = "restore-no-birth";
                sReparentedSc = null;
                return;
            }
            try {
                int layer = sSbLayer > 0 ? sSbLayer : 0;
                call(tx, "setLayer", new Class<?>[]{android.view.SurfaceControl.class, int.class},
                        sc, layer);
                call(tx, "reparent", new Class<?>[]{android.view.SurfaceControl.class,
                        android.view.SurfaceControl.class}, sc, birth);
                call(tx, "setAlpha", new Class<?>[]{android.view.SurfaceControl.class, float.class},
                        sc, 1f);
                call(tx, "apply", new Class<?>[]{});
                sRestored++;
                XLog.i("hbf restore reparent (" + why + ") layer=" + layer);
            } catch (Throwable t) {
                sRestoreFail++;
                sLastErr = t.getClass().getSimpleName();
                XLog.e("hbf restore", t);
            }
            sReparentedSc = null;
            sBirthParentSc = null;
            sLastLeash = null;
            sLastAnimatable = null;
            sCachedSbSc = null;
            return;
        }
        Object msc = sSbSc;
        if (msc == null) return;
        try {
            call(tx, "setMatrix", new Class<?>[]{android.view.SurfaceControl.class,
                            float.class, float.class, float.class, float.class},
                    msc, 1f, 0f, 0f, 1f);
            call(tx, "setPosition", new Class<?>[]{android.view.SurfaceControl.class,
                    float.class, float.class}, msc, sBasePosX, sBasePosY);
            call(tx, "apply", new Class<?>[]{});
            sRestored++;
            XLog.i("hbf restore matrix (" + why + ")");
        } catch (Throwable t) {
            sRestoreFail++;
            sLastErr = t.getClass().getSimpleName();
            XLog.e("hbf restore", t);
        }
        sSbSc = null;
    }

    // ------------------------------------------------------------------
    // 句柄查找
    // ------------------------------------------------------------------

    /** 浠?Transition 涓婂彇瀹冩墍灞炵殑 DisplayContent锛屽彇鍒板氨鏇挎崲鎺変箣鍓嶉挬鍒扮殑閭ｄ唤 */
    private static void refreshDisplayContent(Object transition) {
        if (transition == null) return;
        Object dc = call(transition, "getDisplayContent");
        if (dc == null) dc = fieldOf(transition, "mDisplayContent");
        if (dc == null) {
            Object info = call(transition, "getInfo");
            if (info == null) info = fieldOf(transition, "mInfo");
            if (info != null) dc = call(info, "getDisplayContent");
        }
        if (dc != null) sDisplayContent = dc;
    }

    /** 鐘舵€佹爮 WindowState 鈫?SurfaceControl銆備紭鍏堢敤 MIUI 鑷繁鐨?BarFollowAnimationStub 鍙栵紝鏈€鏉冨▉ */
    private static Object statusBarSurface() {
        Object fromStub = stubStatusBarSurface();
        if (fromStub != null) return fromStub;
        Object ws = statusBarContainer();
        if (ws == null) {
            sLastErr = "no-sb";
            return null;
        }
        Object sc = surfaceOf(ws);
        if (sc == null) {
            sLastErr = "no-sb-sc:" + ws.getClass().getSimpleName();
            return null;
        }
        return sc;
    }

    /** com.android.server.wm.BarFollowAnimationStub.getInstance().getStatusBarSurfaceControl() */
    private static Object stubStatusBarSurface() {
        try {
            Class<?> c = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.BarFollowAnimationStub", sCl);
            if (c == null) return null;
            Object inst = call(c, "getInstance");
            if (inst == null) return null;
            Object sc = call(inst, "getStatusBarSurfaceControl");
            if (sc != null) sSbFromStub = true;
            return sc;
        } catch (Throwable t) {
            return null;
        }
    }

    private static volatile boolean sSbFromStub;
    private static Object sStubInstance;

    private static Object call(Class<?> cls, String name) {
        try {
            java.lang.reflect.Method m = cls.getMethod(name);
            return m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * 鐘舵€佹爮 WindowState銆備笁鏉¤矾渚濇璇曪紝**浼樺厛杩斿洖鐪熺殑甯?surface 鐨勯偅涓?*锛?     *   1. DisplayPolicy.mStatusBar锛堟湁鐨勭増鏈畠涓嶆槸 WindowState锛?     *   2. DisplayPolicy.getStatusBar()
     *   3. 鎸夌獥鍙ｇ被鍨?TYPE_STATUS_BAR=2000 鍦?WindowContainer 鏍戦噷鎵?     */
    private static Object statusBarContainer() {
        Object dc = sDisplayContent;
        if (dc == null) {
            sLastErr = "no-dc";
            return null;
        }
        Object policy = call(dc, "getDisplayPolicy");
        Object fromField = policy == null ? null : fieldOf(policy, "mStatusBar");
        Object fromGetter = policy == null ? null : call(policy, "getStatusBar");
        Object fromTree = walkForType(dc, 2000, 0);
        for (Object cand : new Object[]{fromField, fromGetter, fromTree}) {
            if (cand != null && surfaceOf(cand) != null) return cand;
        }
        // 鍏ㄩ兘娌?surface锛氭妸姣忔潯璺殑缁撴灉鍐欒繘 err锛屾柟渚垮畾浣?
        sLastErr = "no-sb[" + simple(dc)
                + " p=" + (policy != null ? 1 : 0)
                + " f=" + simple(fromField)
                + " g=" + simple(fromGetter)
                + " t=" + simple(fromTree)
                + " sc=" + (surfaceOf(fromTree != null ? fromTree : fromField) != null ? 1 : 0)
                + "]";
        if (fromTree != null) return fromTree;
        if (fromGetter != null) return fromGetter;
        return fromField;
    }

    private static String simple(Object o) {
        if (o == null) return "-";
        String n = o.getClass().getName();
        int i = n.lastIndexOf('.');
        String s = i >= 0 ? n.substring(i + 1) : n;
        return s.length() > 14 ? s.substring(0, 14) : s;
    }

    private static Object walkForType(Object node, int type, int depth) {
        if (node == null || depth > 14) return null;
        try {
            if (node.getClass().getName().contains("WindowState")) {
                Object attrs = fieldOf(node, "mAttrs");
                Object t = attrs == null ? null : fieldOf(attrs, "type");
                if (t instanceof Integer && ((Integer) t) == type) return node;
            }
        } catch (Throwable ignored) {
        }
        Object children = call(node, "getChildren");
        if (children == null) children = fieldOf(node, "mChildren");
        if (children instanceof Iterable) {
            for (Object ch : (Iterable<?>) children) {
                Object hit = walkForType(ch, type, depth + 1);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    /**
     * 浠?Transition 閲屾壘搴旂敤渚х殑 leash銆?     *
     * TransitionInfo 鐨勫彇娉曞悇鐗堟湰涓嶄竴鏍凤細getChanges() / getTargets() / mChanges / mTargets锛?     * 杩斿洖鍊间篃鍙兘鏄?ArrayList 鎴?ArrayMap锛屾墍浠ヨ繖閲屽叏閮ㄥ吋瀹逛竴閬嶏紝鍙栫涓€涓兘鎷垮埌 leash 鐨勩€?     */
    private static Object findAppLeash(Object info) {
        if (info == null) {
            sLastErr = "no-info";
            return null;
        }
        Object changes = null;
        for (String m : new String[]{"getChanges", "getTargets", "getRootChanges"}) {
            changes = call(info, m);
            if (changes != null) break;
        }
        if (changes == null) {
            for (String f : new String[]{"mChanges", "mTargets", "mRootChanges"}) {
                changes = fieldOf(info, f);
                if (changes != null) break;
            }
        }
        if (changes == null) {
            sLastErr = "no-changes";
            return null;
        }
        Object leash = firstLeash(changes);
        if (leash != null) return leash;
        sLastErr = "no-leash:" + simple(changes);
        return null;
    }

    private static Object firstLeash(Object container) {
        try {
            if (container instanceof Iterable) {
                for (Object ch : (Iterable<?>) container) {
                    Object l = leashOf(ch);
                    if (l != null) return l;
                }
            } else if (container instanceof java.util.Map) {
                for (Object ch : ((java.util.Map<?, ?>) container).values()) {
                    Object l = leashOf(ch);
                    if (l != null) return l;
                }
            } else if (container.getClass().isArray()) {
                int n = java.lang.reflect.Array.getLength(container);
                for (int i = 0; i < n; i++) {
                    Object l = leashOf(java.lang.reflect.Array.get(container, i));
                    if (l != null) return l;
                }
            } else {
                return leashOf(container);
            }
        } catch (Throwable t) {
            sLastErr = "leash-ex:" + t.getClass().getSimpleName();
        }
        return null;
    }

    private static Object leashOf(Object change) {
        if (change == null) return null;
        for (String m : new String[]{"getLeash", "getSurfaceControl", "getAnimationLeash"}) {
            Object v = call(change, m);
            if (v != null) return v;
        }
        for (String f : new String[]{"leash", "mLeash", "mSurfaceControl"}) {
            Object v = fieldOf(change, f);
            if (v != null) return v;
        }
        return null;
    }

    private static Object surfaceOf(Object windowContainer) {
        if (windowContainer == null) return null;
        Object sc = call(windowContainer, "getSurfaceControl");
        if (sc != null) return sc;
        sc = fieldOf(windowContainer, "mSurfaceControl");
        if (sc != null) return sc;
        // WindowContainer.getSurfaceControl() 杩斿洖 SurfaceControl 鐨勫瓙绫诲疄渚嬶紝鏈夌殑鐗堟湰瑕佸線涓婃壘
        Object builder = fieldOf(windowContainer, "mSurfaceControlBuilder");
        if (builder != null) {
            Object built = call(builder, "build");
            if (built != null) return built;
        }
        return null;
    }

    private static int layerOf(Object sc) {
        Object v = call(sc, "getLayer");
        if (v instanceof Integer) return (Integer) v;
        return -1;
    }

    // ------------------------------------------------------------------
    // 鍙嶅皠宸ュ叿
    // ------------------------------------------------------------------

    private static Object newTransaction() {
        try {
            Class<?> c = Class.forName("android.view.SurfaceControl$Transaction");
            return c.getConstructor().newInstance();
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object call(Object target, String name, Class<?>[] sig, Object... args) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(name, sig);
            return m.invoke(target, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object call(Object target, String name) {
        if (target == null) return null;
        try {
            Method m = target.getClass().getMethod(name);
            return m.invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object fieldOf(Object target, String name) {
        if (target == null) return null;
        try {
            Field f = null;
            Class<?> k = target.getClass();
            while (k != null && f == null) {
                try {
                    f = k.getDeclaredField(name);
                } catch (NoSuchFieldException e) {
                    k = k.getSuperclass();
                }
            }
            if (f == null) return null;
            f.setAccessible(true);
            return f.get(target);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean enabled() {
        if (sCtx == null) return false;
        try {
            return Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_AF_ENABLED, 0) != 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /** 缁欏簲鐢ㄤ晶鏄剧ず鐨勮嚜妫€涓?*/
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
        return "hook=" + (sHooked ? 1 : 0)
                + " on=" + (enabled() ? 1 : 0)
                + " act=" + (sActive ? 1 : 0)
                + " start=" + sStarted
                + " restore=" + sRestored
                + " rfail=" + sRestoreFail
                + " skip=" + sSkipped
                + " fail=" + sFail
                + " err=" + sLastErr
                + " info=" + sLastInfo
                + " probe=" + sProbeInfo + " stub=" + sStubInfo + " miui=" + (sMiuiHooked ? 1 : 0)+ "/" + sMiuiReparent + "/" + sMiuiLeashCreate + "/" + sMiuiReset+ "/" + sMiuiLeashRemoved+ " sa=" + sLeashReparented + "/" + sLeashCreated + " " + sLeashInfo+ " tgt=" + sTargetSrc + " | " + BarFollow.summary()
                + " types=" + types;
    }

    private static void writeDiag() {
        if (sCtx == null) {
            XLog.i("hbf diag: no ctx");
            return;
        }
        try {
            String s = summary();
            android.content.ContentResolver cr = sCtx.getContentResolver();
            boolean ok = Settings.Global.putString(cr, Config.KEY_AF_DIAG, s);
            if (!s.equals(sLastWritten)) {
                sLastWritten = s;
                XLog.i("hbf diag(write=" + ok + ") " + s);
            }
        } catch (Throwable t) {
            XLog.e("hbf diag write", t);
        }
    }
}
