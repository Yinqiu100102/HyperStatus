package btm.m.hyperstatus;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 系统服务（system_server）侧的**只读探测**。
 *
 * 为什么要有这一步：状态栏跟随的正解是在 WindowManager 里对状态栏窗口的 SurfaceControl 做变换
 * （HBF 那个模块就是这么干的，只不过它把状态栏 surface「真 reparent」成应用 task 的子节点，
 * 于是最近任务卡片里会带上状态栏、深浅色链路也会被打断）。
 *
 * 我们要改成「不 reparent，只对状态栏自己的 leash 做变换」，那就必须先确认三件事能不能拿到：
 *   1. DisplayContent / DisplayPolicy 实例
 *   2. DisplayPolicy.mStatusBar（状态栏的 WindowState）
 *   3. 状态栏 WindowState 的 SurfaceControl 和当前 frame
 *
 * 这个类**只读**：只记录引用、反射读字段、读类是否存在，绝不调用任何会改窗口状态的方法，
 * 也绝不碰 SurfaceControl.Transaction。所以它对开机没有风险。
 */
public final class LeashProbe {

    private static final long POLL_MS = 3000L;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static Context sCtx;
    private static ClassLoader sCl;
    private static volatile Object sDisplayContent;
    private static volatile Object sDisplayPolicy;
    private static volatile boolean sHooked;
    private static volatile boolean sWarned;
    private static volatile String sDiag = "";
    /** 状态栏窗口是从哪条路找到的：policy / type / - */
    private static volatile String sSbSrc = "-";
    private static volatile String sNavSrc = "-";
    private static volatile String sSbPolicyCls = "-";
    private static volatile String sSbTypeCls = "-";
    private static volatile String sNavPolicyCls = "-";
    private static volatile String sNavTypeCls = "-";
    private static volatile boolean sSbTypeFound;

    private static final Runnable POLL = new Runnable() {
        @Override
        public void run() {
            try {
                writeDiag();
            } catch (Throwable t) {
                XLog.e("leash poll", t);
            } finally {
                MAIN.removeCallbacks(this);
                MAIN.postDelayed(this, POLL_MS);
            }
        }
    };

    private LeashProbe() {
    }

    static void start(XC_LoadPackage.LoadPackageParam lpparam) {
        sCl = lpparam == null ? null : lpparam.classLoader;
        sCtx = systemContext();
        hookDisplayContent();
        MAIN.removeCallbacks(POLL);
        MAIN.postDelayed(POLL, POLL_MS);
        XLog.i("leash probe started ctx=" + (sCtx != null) + " hooked=" + sHooked);
    }

    /** system_server 里没有 Application，用 ActivityThread.getSystemContext() 拿一个 Context 写 Settings */
    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Method current = at.getDeclaredMethod("currentActivityThread");
            current.setAccessible(true);
            Object thread = current.invoke(null);
            if (thread != null) {
                Method getSystemContext = at.getDeclaredMethod("getSystemContext");
                getSystemContext.setAccessible(true);
                Object ctx = getSystemContext.invoke(thread);
                if (ctx instanceof Context) return (Context) ctx;
            }
        } catch (Throwable ignored) {
        }
        try {
            return android.app.AndroidAppHelper.currentApplication();
        } catch (Throwable ignored) {
        }
        return null;
    }

    /** 只挂构造函数做「抓实例」，不改任何行为 */
    private static void hookDisplayContent() {
        try {
            Class<?> dc = XposedHelpers.findClassIfExists(
                    "com.android.server.wm.DisplayContent", sCl);
            if (dc == null) {
                XLog.i("leash: DisplayContent not found");
                return;
            }
            XposedBridge.hookAllConstructors(dc, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (param.thisObject != null) sDisplayContent = param.thisObject;
                    } catch (Throwable ignored) {
                    }
                }
            });
            // getDisplayPolicy() 是只读方法，顺手把 policy 也抓下来
            for (Method m : dc.getDeclaredMethods()) {
                if (!"getDisplayPolicy".equals(m.getName())) continue;
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            try {
                                if (param.getResult() != null) sDisplayPolicy = param.getResult();
                            } catch (Throwable ignored) {
                            }
                        }
                    });
                } catch (Throwable ignored) {
                }
            }
            sHooked = true;
            XLog.i("leash: hooked DisplayContent");
        } catch (Throwable t) {
            XLog.e("leash hook dc", t);
        }
    }

    // ------------------------------------------------------------------
    // 只读反射
    // ------------------------------------------------------------------

    private static Object policy() {
        Object dp = sDisplayPolicy;
        if (dp != null) return dp;
        Object dc = sDisplayContent;
        if (dc == null) return null;
        try {
            Method m = dc.getClass().getMethod("getDisplayPolicy");
            Object r = m.invoke(dc);
            if (r != null) {
                sDisplayPolicy = r;
                return r;
            }
        } catch (Throwable ignored) {
        }
        return fieldAny(dc, "mDisplayPolicy");
    }

    private static Object fieldAny(Object target, String name) {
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

    private static Object windowState(String field) {
        Object dp = policy();
        if (dp == null) return null;
        Object v = fieldAny(dp, field);
        if (v != null) return v;
        // 有的版本是 getStatusBar()/getNavigationBar()
        try {
            String getter = "mStatusBar".equals(field) ? "getStatusBar" : "getNavigationBar";
            Method m = dp.getClass().getMethod(getter);
            return m.invoke(dp);
        } catch (Throwable ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 4.0 兜底：不依赖 DisplayPolicy 字段，直接在 WindowContainer 树里
    // 按窗口类型找（TYPE_STATUS_BAR=2000 / TYPE_NAVIGATION_BAR=2013）
    // ------------------------------------------------------------------

    private static Object findByWindowType(int type) {
        Object dc = sDisplayContent;
        if (dc == null) return null;
        return walkForType(dc, type, 0);
    }

    private static Object walkForType(Object node, int type, int depth) {
        if (node == null || depth > 14) return null;
        try {
            String cn = node.getClass().getName();
            if (cn.contains("WindowState")) {
                Object attrs = fieldAny(node, "mAttrs");
                Object t = attrs == null ? null : fieldAny(attrs, "type");
                if (t instanceof Integer && ((Integer) t) == type) return node;
            }
        } catch (Throwable ignored) {
        }
        Object children = null;
        try {
            Method m = node.getClass().getMethod("getChildren");
            children = m.invoke(node);
        } catch (Throwable ignored) {
        }
        if (children == null) children = fieldAny(node, "mChildren");
        if (children instanceof Iterable) {
            for (Object child : (Iterable<?>) children) {
                Object hit = walkForType(child, type, depth + 1);
                if (hit != null) return hit;
            }
        }
        return null;
    }

    /** 状态栏 WindowState：policy 与「按类型找」两条路都试，优先取能拿到 surface 的那个 */
    private static Object statusBarWindow() {
        Object byPolicy = windowState("mStatusBar");
        Object byType = findByWindowType(2000);
        sSbPolicyCls = simpleName(byPolicy);
        sSbTypeCls = byType != null ? simpleName(byType) : "-";
        sSbTypeFound = byType != null;

        boolean pSc = surfaceOf(byPolicy) != null;
        boolean tSc = surfaceOf(byType) != null;

        if (byPolicy != null && pSc) {
            sSbSrc = "policy";
            return byPolicy;
        }
        if (byType != null && tSc) {
            sSbSrc = "type";
            return byType;
        }
        if (byPolicy != null) {
            sSbSrc = "policy-nosc";
            return byPolicy;
        }
        if (byType != null) {
            sSbSrc = "type-nosc";
            return byType;
        }
        sSbSrc = "-";
        return null;
    }

    private static Object navigationBarWindow() {
        Object byPolicy = windowState("mNavigationBar");
        Object byType = findByWindowType(2013);
        sNavPolicyCls = simpleName(byPolicy);
        sNavTypeCls = byType != null ? simpleName(byType) : "-";

        boolean pSc = surfaceOf(byPolicy) != null;
        boolean tSc = surfaceOf(byType) != null;

        if (byPolicy != null && pSc) {
            sNavSrc = "policy";
            return byPolicy;
        }
        if (byType != null && tSc) {
            sNavSrc = "type";
            return byType;
        }
        if (byPolicy != null) {
            sNavSrc = "policy-nosc";
            return byPolicy;
        }
        if (byType != null) {
            sNavSrc = "type-nosc";
            return byType;
        }
        sNavSrc = "-";
        return null;
    }

    /** WindowState → SurfaceControl（只读，无副作用）。4.0 上 getSurfaceControl() 可能返回 null，多路兜底 */
    private static Object surfaceOf(Object ws) {
        if (ws == null) return null;
        Object v;
        try {
            Method m = ws.getClass().getMethod("getSurfaceControl");
            v = m.invoke(ws);
            if (v != null) return v;
        } catch (Throwable ignored) {
        }
        v = fieldAny(ws, "mSurfaceControl");
        if (v != null) return v;
        v = fieldAny(ws, "mSurfaceControlBuilder");
        if (v != null) return v;
        // WindowContainer 上还有个 getSurfaceControl()，从父类再试一次
        try {
            Method m = ws.getClass().getMethod("getSurfaceControl");
            m.setAccessible(true);
            v = m.invoke(ws);
            if (v != null) return v;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static String simpleName(Object o) {
        if (o == null) return "-";
        String n = o.getClass().getName();
        int i = n.lastIndexOf('.');
        return i >= 0 ? n.substring(i + 1) : n;
    }

    /** WindowState 当前 frame（只读） */
    private static String frameOf(Object ws) {
        if (ws == null) return "-";
        try {
            Object frames = fieldAny(ws, "mWindowFrames");
            Object rect = frames == null ? null : fieldAny(frames, "mFrame");
            if (rect instanceof android.graphics.Rect) {
                android.graphics.Rect r = (android.graphics.Rect) rect;
                return r.left + "," + r.top + "," + r.right + "," + r.bottom;
            }
        } catch (Throwable ignored) {
        }
        try {
            Method m = ws.getClass().getMethod("getBounds");
            Object r = m.invoke(ws);
            if (r instanceof android.graphics.Rect) {
                android.graphics.Rect rect = (android.graphics.Rect) r;
                return rect.left + "," + rect.top + "," + rect.right + "," + rect.bottom;
            }
        } catch (Throwable ignored) {
        }
        return "-";
    }

    // ------------------------------------------------------------------
    // 给 LeashFollow 用的包内接口（都只读）
    // ------------------------------------------------------------------

    static Context ctx() {
        return sCtx;
    }

    static Object statusBarWindowState() {
        try {
            return statusBarWindow();
        } catch (Throwable t) {
            return null;
        }
    }

    static Object surfaceOfWindow(Object ws) {
        return surfaceOf(ws);
    }

    /** 反射读任意字段（给 LeashFollow 读 Transition.mType 之类用） */
    static Object fieldOf(Object target, String name) {
        return fieldAny(target, name);
    }

    /** 返回 [left, top, right, bottom]，拿不到返回 null */
    static int[] frameOfWindow(Object ws) {
        if (ws == null) return null;
        try {
            Object frames = fieldAny(ws, "mWindowFrames");
            Object rect = frames == null ? null : fieldAny(frames, "mFrame");
            if (rect instanceof android.graphics.Rect) {
                android.graphics.Rect r = (android.graphics.Rect) rect;
                return new int[]{r.left, r.top, r.right, r.bottom};
            }
        } catch (Throwable ignored) {
        }
        try {
            Method m = ws.getClass().getMethod("getBounds");
            Object r = m.invoke(ws);
            if (r instanceof android.graphics.Rect) {
                android.graphics.Rect rect = (android.graphics.Rect) r;
                return new int[]{rect.left, rect.top, rect.right, rect.bottom};
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int classExists(String name) {        try {
            return XposedHelpers.findClassIfExists(name, sCl) != null ? 1 : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    private static void writeDiag() {
        if (sCtx == null) {
            if (!sWarned) {
                sWarned = true;
                XLog.i("leash: no Context, cannot write diag");
            }
            return;
        }
        Object dp = policy();
        Object sb = statusBarWindow();
        Object nav = navigationBarWindow();
        Object sbSc = surfaceOf(sb);
        Object navSc = surfaceOf(nav);

        String s = "ss=1"
                + " hooked=" + (sHooked ? 1 : 0)
                + " dc=" + (sDisplayContent != null ? 1 : 0)
                + " dp=" + (dp != null ? 1 : 0)
                + " sb=" + (sb != null ? 1 : 0) + "@" + sSbSrc
                + " sbCls=" + sSbPolicyCls
                + " sbType=" + (sSbTypeFound ? 1 : 0) + ":" + sSbTypeCls
                + " nav=" + (nav != null ? 1 : 0) + "@" + sNavSrc
                + " navCls=" + sNavPolicyCls
                + " navType=" + sNavTypeCls
                + " sbSc=" + (sbSc != null ? 1 : 0)
                + " navSc=" + (navSc != null ? 1 : 0)
                + " sbFrame=" + frameOf(sb)
                + " navFrame=" + frameOf(nav)
                + " stub=" + classExists("com.android.server.wm.BarFollowAnimationStub")
                + " trans=" + classExists("com.android.server.wm.Transition")
                + " shTrans=" + classExists("com.android.wm.shell.transition.Transitions")
                + " shHandler=" + classExists("com.android.wm.shell.transition.DefaultTransitionHandler")
                + " " + LeashFollow.summary();
        if (s.equals(sDiag)) return;
        sDiag = s;
        try {
            Settings.Global.putString(sCtx.getContentResolver(), Config.KEY_LEASH_DIAG, s);
        } catch (Throwable t) {
            XLog.e("leash write diag", t);
        }
        XLog.i("leash diag " + s);
    }
}
