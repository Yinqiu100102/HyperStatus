package btm.m.hyperstatus;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;

/**
 * 状态栏图标显隐（HyperOS / MIUI 为主，AOSP 兜底）。
 *
 * 小米 SystemUI 不认 AOSP 的 setIconVisibility，自己维护图标屏蔽表：
 *   MiuiIconManagerUtils.RIGHT_BLOCK_LIST        状态栏右侧图标
 *   MiuiIconManagerUtils.CONTROL_CENTER_BLOCK_LIST 控制中心
 * 把 slot 名加进对应列表才会真正隐藏（参考 HyperCeiler / AnyCyCle 的实现）。
 *
 * 语义：
 *   全局关闭      → 两张表都加，状态栏与控制中心都不显示
 *   仅控制中心显示 → 只加 RIGHT_BLOCK_LIST，控制中心里仍显示
 *
 * 类名在各版本 HyperOS 上会变，所以除了写死的候选，还 hook ClassLoader#loadClass
 * 做一次扫描（只记 com.android.systemui / com.miui.systemui 下名字里带
 * IconController / StatusBarIcon / IconManager 的类），发现新类就补挂。
 * 扫描结果写进自检信息，方便定位。
 */
public final class StatusBarController {

    private static final String[] CONTROLLER_CLASSES = {
            "com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl",
            "com.android.systemui.statusbar.phone.StatusBarIconControllerImpl",
            "com.android.systemui.statusbar.phone.MiuiStatusBarIconControllerImpl",
            "com.android.systemui.statusbar.MiuiStatusBarIconController",
    };

    private static final String[] MIUI_UTILS_CLASSES = {
            "com.android.systemui.statusbar.phone.MiuiIconManagerUtils",
            "com.android.systemui.statusbar.MiuiIconManagerUtils",
            "com.miui.systemui.statusbar.MiuiIconManagerUtils",
    };

    private static final String[] PANEL_CLASSES = {
            "com.android.systemui.shade.NotificationPanelViewController",
            "com.android.systemui.statusbar.phone.NotificationPanelViewController",
            "com.android.systemui.shade.ShadeViewController",
            "com.android.systemui.shade.NotificationShadeWindowViewController",
            "com.android.systemui.statusbar.phone.CentralSurfacesImpl",
            "com.android.systemui.controlcenter.phone.ControlCenter",
    };

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final long POLL_MS = 800L;

    private static Context sCtx;
    private static volatile Set<String> sHidden = new HashSet<>();
    private static volatile boolean sQsOnly;
    private static volatile boolean sEnabled = true;
    private static volatile boolean sQsExpanded;
    private static long sCfgStamp;

    private static final Map<String, Boolean> SYSTEM_VISIBLE = new HashMap<>();
    private static final Map<String, Object> ICON_ARG = new HashMap<>();
    private static final Map<String, Method> ICON_METHOD = new HashMap<>();
    private static final Set<String> SEEN_SLOTS = new LinkedHashSet<>();
    private static final Set<String> HOOKED = new LinkedHashSet<>();
    /** 扫描到的候选类（名 → 类），最多留 24 条 */
    private static final Map<String, Class<?>> SCANNED = new java.util.LinkedHashMap<>();
    private static final Set<String> PANEL_HOOKED = new LinkedHashSet<>();
    /** 已尝试过展开 hook 的类，避免重复扫描方法表 */
    private static final Set<String> EXP_TRIED = new LinkedHashSet<>();
    private static int sExpCalls;
    private static float sExpFraction = -1f;
    /**
     * ClassLoader 扫描挂在每次类加载的热路径上，不能一直开着：
     * 小米屏蔽表一找到就关，找不到也给个时间上限。
     */
    private static final long SCAN_BUDGET_MS = 180_000L;
    private static final long sScanStart = System.currentTimeMillis();
    private static volatile boolean sScanClosed;
    private static boolean sOffMainWarned;

    private static Object sController;
    private static Class<?> sMiuiUtils;
    private static Method sSetVisibility;
    private static int sRightSize;
    private static int sCcSize;
    private static String sLastDiag = "";
    private static final ThreadLocal<Boolean> REPLAY = new ThreadLocal<>();
    /** 记录「哪些条目是我们自己写进屏蔽表的」，对账时只撤自己的，不碰 ROM 原有项 */
    private static final Set<String> ADDED_RIGHT = new HashSet<>();
    private static final Set<String> ADDED_CC = new HashSet<>();
    /** 上次看到的「恢复默认」信号值 */
    private static long sLastReset;
    private static boolean sResetPending;

    private static final Runnable POLL = new Runnable() {
        @Override
        public void run() {
            try {
                hookNewlyScanned();
                if (loadConfig(false)) {
                    applyBlockList();
                    replay();
                }
            } catch (Throwable t) {
                XLog.e("sb poll", t);
            } finally {
                writeDiag();
                MAIN.removeCallbacks(this);
                MAIN.postDelayed(this, POLL_MS);
            }
        }
    };

    private StatusBarController() {
    }

    static void start(Context ctx, ClassLoader cl) {
        try {
            sCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        } catch (Throwable t) {
            sCtx = ctx;
        }
        loadConfig(true);
        hookClassScan();
        hookMiuiBlockList(cl);
        applyBlockList();
        hookPanel(cl);
        hookController(cl);
        hookExpansionCandidates(cl);
        MAIN.removeCallbacks(POLL);
        MAIN.postDelayed(POLL, POLL_MS);
        XLog.i("sb started hidden=" + sHidden + " qsOnly=" + sQsOnly);
    }

    // ------------------------------------------------------------------
    // 类名扫描：HyperOS 各版本类名会挪，扫到就补挂
    // ------------------------------------------------------------------

    private static void hookClassScan() {
        try {
            XposedBridge.hookAllMethods(ClassLoader.class, "loadClass", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (sScanClosed) return;
                        // 小米屏蔽表找到后就不必再扫；找不到也给个时间上限，
                        // 免得 SystemUI 的每一次类加载都过一遍我们的回调。
                        if (sMiuiUtils != null
                                || System.currentTimeMillis() - sScanStart > SCAN_BUDGET_MS) {
                            sScanClosed = true;
                            XLog.i("sb scan closed");
                            return;
                        }
                        Object r = param.getResult();
                        if (!(r instanceof Class)) return;
                        Class<?> c = (Class<?>) r;
                        String n = c.getName();
                        if (n == null || n.length() > 120) return;
                        if (!n.startsWith("com.android.systemui")
                                && !n.startsWith("com.miui.systemui")) {
                            return;
                        }
                        if (n.contains("Panel") || n.contains("Shade")
                                || n.contains("ControlCenter") || n.contains("QS")) {
                            hookExpansionIfAny(c);
                        }
                        if (!n.contains("IconController") && !n.contains("StatusBarIcon")
                                && !n.contains("IconManager")) {
                            return;
                        }
                        synchronized (SCANNED) {
                            if (SCANNED.size() < 24) SCANNED.put(n, c);
                        }
                    } catch (Throwable ignored) {
                    }
                }
            });
        } catch (Throwable t) {
            XLog.e("sb scan", t);
        }
    }

    private static void hookNewlyScanned() {
        List<Class<?>> fresh = new ArrayList<>();
        synchronized (SCANNED) {
            for (Class<?> c : SCANNED.values()) {
                if (!HOOKED.contains(c.getSimpleName())) fresh.add(c);
            }
        }
        for (Class<?> c : fresh) {
            String n = c.getName();
            if (sMiuiUtils == null && n.contains("IconManager")) {
                sMiuiUtils = c;
                XLog.i("sb miui utils (scan) " + n);
                applyBlockList();
            } else if (n.contains("IconController")) {
                hookControllerClass(c);
            }
        }
    }

    // ------------------------------------------------------------------
    // 控制中心展开状态：类名不可靠，所以按方法名兜底 hook
    // ------------------------------------------------------------------

    private static final String[] EXPANSION_CANDIDATES = {
            "com.android.systemui.shade.NotificationPanelViewController",
            "com.android.systemui.shade.ShadeControllerImpl",
            "com.android.systemui.shade.ShadeViewController",
            "com.android.systemui.shade.NotificationShadeWindowViewController",
            "com.android.systemui.statusbar.phone.CentralSurfacesImpl",
            "com.android.systemui.qs.QSPanelController",
            "com.android.systemui.qs.QSPanel",
            "com.android.systemui.statusbar.StatusBarStateControllerImpl",
            "com.android.systemui.controlcenter.phone.ControlCenter",
    };

    private static void hookExpansionCandidates(ClassLoader cl) {
        for (String name : EXPANSION_CANDIDATES) {
            Class<?> c = XposedHelpers.findClassIfExists(name, cl);
            if (c != null) hookExpansionIfAny(c);
        }
    }

    /** 类里只要有展开相关方法就挂上：不管 HyperOS 把类挪到哪 */
    private static void hookExpansionIfAny(Class<?> c) {
        if (c == null) return;
        String cn = c.getName();
        synchronized (EXP_TRIED) {
            if (EXP_TRIED.contains(cn)) return;
            EXP_TRIED.add(cn);
        }
        for (Method m : c.getDeclaredMethods()) {
            String n = m.getName();
            if (!"onPanelExpansionChanged".equals(n)
                    && !"onPanelExpandedChanged".equals(n)
                    && !"setQsExpansion".equals(n)
                    && !"onQsExpansionChanged".equals(n)) {
                continue;
            }
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        try {
                            sExpCalls++;
                            Boolean expanded = expandedFrom(param);
                            if (expanded == null) return;
                            if (expanded == sQsExpanded) return;
                            sQsExpanded = expanded;
                            XLog.i("sb qsExpanded(scan)=" + expanded + " @ " + c.getSimpleName());
                            applyBlockList();
                            replay();
                        } catch (Throwable ignored) {
                        }
                    }
                });
                PANEL_HOOKED.add(c.getSimpleName() + "#" + n);
            } catch (Throwable ignored) {
            }
        }
    }

    // ------------------------------------------------------------------
    // 小米通道：MiuiIconManagerUtils 的静态屏蔽表
    // ------------------------------------------------------------------

    private static void hookMiuiBlockList(ClassLoader cl) {
        for (String name : MIUI_UTILS_CLASSES) {
            Class<?> c = XposedHelpers.findClassIfExists(name, cl);
            if (c == null) continue;
            sMiuiUtils = c;
            XLog.i("sb miui utils " + name);
            return;
        }
        XLog.i("sb no miui utils in candidates; waiting for scan");
    }

    /** 撤掉所有由本模块写入的屏蔽项（恢复默认用） */
    private static void purgeOwned(List<Object> right, List<Object> cc) {
        for (String alias : new ArrayList<>(ADDED_RIGHT)) {
            if (right.contains(alias)) right.remove(alias);
        }
        for (String alias : new ArrayList<>(ADDED_CC)) {
            if (cc.contains(alias)) cc.remove(alias);
        }
        ADDED_RIGHT.clear();
        ADDED_CC.clear();
    }

    /** 把当前配置同步进小米的两张屏蔽表（可重复调用：增删对账） */
    private static void applyBlockList() {
        if (sMiuiUtils == null) return;
        // 这两张静态表由 SystemUI 主线程在渲染路径上遍历；本方法的所有调用点
        // （POLL 与 hook 回调）都在主线程。要挪到后台线程，必须自己加锁。
        if (!sOffMainWarned && Looper.myLooper() != Looper.getMainLooper()) {
            sOffMainWarned = true;
            XLog.i("sb applyBlockList ran off the main thread");
        }
        List<Object> right = staticList(sMiuiUtils, "RIGHT_BLOCK_LIST");
        List<Object> cc = staticList(sMiuiUtils, "CONTROL_CENTER_BLOCK_LIST");
        if (right == null || cc == null) {
            XLog.i("sb no BLOCK_LIST fields");
            return;
        }
        if (sResetPending) {
            sResetPending = false;
            purgeOwned(right, cc);
            sRightSize = right.size();
            sCcSize = cc.size();
            XLog.i("sb reset purged right=" + sRightSize + " cc=" + sCcSize);
        }
        if (!sEnabled) {
            // 功能总开关关闭：只撤掉「我们自己加进去的」条目，ROM 原有的屏蔽项保持不动
            purgeOwned(right, cc);
            sRightSize = right.size();
            sCcSize = cc.size();
            return;
        }
        boolean dirty = false;
        for (String slot : Slots.MANAGED) {
            boolean hidden = sHidden.contains(slot);
            for (String alias : aliasesOf(slot)) {
                // 只有「被关闭的图标」才动：状态栏一定撤掉；
                // 「仅在控制中心显示」= 控制中心那张表不加，于是控制中心里仍能看到。
                // NFC 例外：系统本来就不在状态栏画它（ROM 自己把它写在 RIGHT_BLOCK_LIST 里），
                // 我们永远不碰状态栏那张表：加会多做一次，删会把系统的默认屏蔽删掉。
                boolean nfc = "nfc".equals(family(slot));
                boolean wantRight = hidden && !nfc;
                boolean wantCc = hidden && (nfc || !sQsOnly);
                // 只增删自己写进去的条目：ROM 原有的项（比如它自己把 nfc 放进右侧表）
                // 不能动，否则「显示 NFC」反而会把它放进状态栏，变成全局显示。
                if (wantRight) {
                    if (!right.contains(alias)) {
                        right.add(alias);
                        ADDED_RIGHT.add(alias);
                        dirty = true;
                    }
                } else if (ADDED_RIGHT.remove(alias) && right.contains(alias)) {
                    right.remove(alias);
                    dirty = true;
                }
                if (wantCc) {
                    if (!cc.contains(alias)) {
                        cc.add(alias);
                        ADDED_CC.add(alias);
                        dirty = true;
                    }
                } else if (ADDED_CC.remove(alias) && cc.contains(alias)) {
                    cc.remove(alias);
                    dirty = true;
                }
            }
        }
        sRightSize = right.size();
        sCcSize = cc.size();
        if (dirty) {
            XLog.i("sb block list right=" + sRightSize + " cc=" + sCcSize);
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Object> staticList(Class<?> c, String field) {
        try {
            Field f = null;
            Class<?> k = c;
            while (k != null && f == null) {
                try {
                    f = k.getDeclaredField(field);
                } catch (NoSuchFieldException ignored) {
                    k = k.getSuperclass();
                }
            }
            if (f == null) return null;
            f.setAccessible(true);
            Object v = f.get(null);
            return v instanceof List ? (List<Object>) v : null;
        } catch (Throwable t) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 控制器 hook（AOSP 兜底）
    // ------------------------------------------------------------------

    private static void hookController(ClassLoader cl) {
        for (String name : CONTROLLER_CLASSES) {
            Class<?> c = XposedHelpers.findClassIfExists(name, cl);
            if (c != null) hookControllerClass(c);
        }
    }

    private static void hookControllerClass(Class<?> c) {
        if (HOOKED.contains(c.getSimpleName())) return;
        try {
            XposedBridge.hookAllMethods(c, "setIcon", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length != 2) return;
                        if (!(param.args[0] instanceof String) || param.args[1] == null) return;
                        String slot = normalize((String) param.args[0]);
                        Object arg = param.args[1];
                        boolean isHolder = arg.getClass().getName().endsWith("StatusBarIconHolder");
                        if (!isHolder && !arg.getClass().getName().endsWith("StatusBarIcon")) return;

                        Object icon = isHolder ? getField(arg, "mIcon") : arg;
                        if (icon == null) return;

                        SEEN_SLOTS.add(slot);
                        if (Boolean.TRUE.equals(REPLAY.get())) return;

                        boolean visible = getBoolean(icon, "visible");
                        synchronized (SYSTEM_VISIBLE) {
                            SYSTEM_VISIBLE.put(slot, visible);
                            ICON_ARG.put(slot, arg);
                            ICON_METHOD.put(slot, (Method) param.method);
                        }
                        if (param.thisObject != null) sController = param.thisObject;
                        if (!shouldShow(slot) && visible) {
                            setBoolean(icon, "visible", false);
                        }
                    } catch (Throwable t) {
                        XLog.e("sb setIcon", t);
                    }
                }
            });
            XposedBridge.hookAllMethods(c, "setIconVisibility", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        if (param.args == null || param.args.length < 2) return;
                        if (!(param.args[0] instanceof String)
                                || !(param.args[1] instanceof Boolean)) return;
                        String slot = normalize((String) param.args[0]);
                        boolean visible = (Boolean) param.args[1];
                        SEEN_SLOTS.add(slot);
                        synchronized (SYSTEM_VISIBLE) {
                            SYSTEM_VISIBLE.put(slot, visible);
                        }
                        if (param.thisObject != null) {
                            sController = param.thisObject;
                            if (sSetVisibility == null) sSetVisibility = (Method) param.method;
                        }
                        if (Boolean.TRUE.equals(REPLAY.get())) return;
                        if (visible && !shouldShow(slot)) {
                            param.args[1] = Boolean.FALSE;
                        }
                    } catch (Throwable t) {
                        XLog.e("sb setIconVisibility", t);
                    }
                }
            });
            HOOKED.add(c.getSimpleName());
            XLog.i("sb hooked " + c.getName());
        } catch (Throwable t) {
            XLog.e("sb hook controller " + c.getName(), t);
        }
    }

    private static void hookPanel(ClassLoader cl) {
        for (String name : PANEL_CLASSES) {
            Class<?> c = XposedHelpers.findClassIfExists(name, cl);
            if (c == null) continue;
            hookAll(c, "onPanelExpansionChanged");
            hookAll(c, "onPanelExpandedChanged");
            hookAll(c, "setQsExpansion");
            hookAll(c, "onQsExpansionChanged");
        }
    }

    private static void hookAll(Class<?> c, String method) {
        boolean exists = false;
        for (Method m : c.getDeclaredMethods()) {
            if (m.getName().equals(method)) {
                exists = true;
                break;
            }
        }
        if (!exists) return;
        try {
            XposedBridge.hookAllMethods(c, method, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Boolean expanded = expandedFrom(param);
                        if (expanded == null || expanded == sQsExpanded) return;
                        sQsExpanded = expanded;
                        XLog.i("sb qsExpanded=" + expanded);
                        applyBlockList();
                        replay();
                    } catch (Throwable t) {
                        XLog.e("sb panel " + method, t);
                    }
                }
            });
            PANEL_HOOKED.add(c.getSimpleName() + "#" + method);
        } catch (Throwable t) {
            // 挂不上就算了，不影响别的
        }
    }

    private static Boolean expandedFrom(XC_MethodHook.MethodHookParam param) {
        if (param.args == null) return null;
        for (Object a : param.args) {
            if (a instanceof Boolean) return (Boolean) a;
            if (a instanceof Float) {
                sExpFraction = (Float) a;
                return ((Float) a) > 0.5f;
            }
            if (a instanceof Number && !(a instanceof Integer)) {
                return ((Number) a).floatValue() > 0.5f;
            }
        }
        return null;
    }

    private static void replay() {
        if (sController == null) return;
        final Map<String, Object> args;
        final Map<String, Method> methods;
        synchronized (SYSTEM_VISIBLE) {
            args = new HashMap<>(ICON_ARG);
            methods = new HashMap<>(ICON_METHOD);
        }
        if (args.isEmpty()) return;
        REPLAY.set(Boolean.TRUE);
        try {
            for (String slot : args.keySet()) {
                Method setIcon = methods.get(slot);
                if (setIcon == null) continue;
                Object arg = args.get(slot);
                Object icon = isHolder(arg) ? getField(arg, "mIcon") : arg;
                if (icon == null) continue;
                Boolean systemWants;
                synchronized (SYSTEM_VISIBLE) {
                    systemWants = SYSTEM_VISIBLE.get(slot);
                }
                boolean want = (systemWants == null || systemWants) && shouldShow(slot);
                try {
                    setBoolean(icon, "visible", want);
                    setIcon.invoke(sController, slot, arg);
                } catch (Throwable t) {
                    XLog.e("sb replay " + slot, t);
                }
            }
        } finally {
            REPLAY.remove();
        }
    }

    /**
     * 动态通道（setIcon / setIconVisibility）用的判定。
     * 注意：「关闭 + 仅在控制中心显示」时这里必须放行——状态栏的隐藏由小米自己的
     * 屏蔽表完成（NFC 就是这么做到"状态栏不显示、控制中心显示"的），
     * 如果这里也强制不可见，控制中心里也会跟着消失。
     */
    private static boolean shouldShow(String slot) {
        if (!sEnabled) return true;
        if (!sHidden.contains(family(slot))) return true;
        // NFC 由控制中心屏蔽表处理，动态通道这里放行，避免把控制中心里的图标也压掉
        if ("nfc".equals(family(slot))) return true;
        return sQsOnly;
    }

    private static String[] aliasesOf(String slot) {
        if ("mobile".equals(slot)) {
            return new String[]{"mobile", "stacked_mobile", "demo_mobile", "no_sim"};
        }
        if ("wifi".equals(slot)) {
            return new String[]{"wifi", "demo_wifi"};
        }
        return new String[]{slot};
    }

    private static String family(String slot) {
        if ("stacked_mobile".equals(slot) || "demo_mobile".equals(slot) || "no_sim".equals(slot)) {
            return "mobile";
        }
        if ("demo_wifi".equals(slot)) return "wifi";
        return slot;
    }

    private static boolean isHolder(Object o) {
        return o != null && o.getClass().getName().endsWith("StatusBarIconHolder");
    }

    private static String normalize(String slot) {
        if (slot == null) return "";
        String s = slot;
        int i = s.indexOf("slot:");
        if (i >= 0) s = s.substring(i + 5);
        return s.trim();
    }

    private static Object getField(Object target, String name) {
        try {
            return XposedHelpers.getObjectField(target, name);
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean getBoolean(Object target, String name) {
        try {
            return XposedHelpers.getBooleanField(target, name);
        } catch (Throwable t) {
            return true;
        }
    }

    private static void setBoolean(Object target, String name, boolean value) {
        try {
            XposedHelpers.setBooleanField(target, name, value);
        } catch (Throwable ignored) {
        }
    }

    // ------------------------------------------------------------------
    // 配置 / 诊断
    // ------------------------------------------------------------------

    private static boolean loadConfig(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && now - sCfgStamp < POLL_MS / 2) return false;
        sCfgStamp = now;
        Set<String> hidden = new HashSet<>();
        boolean qsOnly = false;
        boolean enabled = true;
        try {
            enabled = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_SB_ENABLED, 1) != 0;
        } catch (Throwable ignored) {
        }
        try {
            String raw = Settings.Global.getString(sCtx.getContentResolver(),
                    Config.KEY_SB_HIDDEN);
            if (raw != null) {
                for (String s : raw.split("[,\\s]+")) {
                    s = normalize(s);
                    if (!s.isEmpty()) hidden.add(s);
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            qsOnly = Settings.Global.getInt(sCtx.getContentResolver(),
                    Config.KEY_SB_QS_ONLY, 0) != 0;
        } catch (Throwable ignored) {
        }
        long reset = 0;
        try {
            reset = Settings.Global.getLong(sCtx.getContentResolver(), Config.KEY_SB_RESET, 0);
        } catch (Throwable ignored) {
        }
        boolean resetChanged = reset != 0 && reset != sLastReset;
        if (reset != sLastReset) sLastReset = reset;
        if (resetChanged) {
            // 恢复默认：清空本页配置，屏蔽表由 applyBlockList 里的 purgeOwned 撤掉
            hidden.clear();
            qsOnly = false;
            sResetPending = true;
        }
        boolean changed = resetChanged
                || !hidden.equals(sHidden) || qsOnly != sQsOnly || enabled != sEnabled;
        sHidden = hidden;
        sQsOnly = qsOnly;
        sEnabled = enabled;
        if (changed) XLog.i("sb cfg on=" + enabled + " hidden=" + hidden + " qsOnly=" + qsOnly);
        return changed;
    }

    /** 把两个关键类的静态字段/方法名写进自检，方便远程定位真实 API */
    private static String apiDump() {
        StringBuilder sb = new StringBuilder();
        try {
            Class<?> u = sMiuiUtils;
            if (u != null) {
                sb.append("UF=");
                int n = 0;
                for (Field f : u.getDeclaredFields()) {
                    if (!java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    sb.append(f.getName()).append(',');
                    if (++n >= 6) break;
                }
                sb.append("UM=");
                n = 0;
                for (Method m : u.getDeclaredMethods()) {
                    String nm = m.getName();
                    if (nm.contains("Block") || nm.contains("Hide") || nm.contains("Refresh")
                            || nm.contains("Apply") || nm.contains("List")) {
                        sb.append(nm).append(',');
                        if (++n >= 10) break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        try {
            Class<?> c = sController != null ? sController.getClass() : null;
            if (c != null) {
                sb.append("|CM=");
                int n = 0;
                for (Method m : c.getDeclaredMethods()) {
                    String nm = m.getName();
                    if (nm.startsWith("setIcon") || nm.startsWith("getIcon")
                            || nm.contains("IconVisib") || nm.contains("Block")) {
                        sb.append(nm).append('/');
                        if (++n >= 10) break;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return sb.toString();
    }

    private static void writeDiag() {
        if (sCtx == null) return;
        StringBuilder sb = new StringBuilder("sb2");
        sb.append("|miui=").append(sMiuiUtils == null ? "no" : shortName(sMiuiUtils));
        sb.append("|bl=").append(sRightSize).append("/").append(sCcSize);
        sb.append("|ctl=").append(sController == null ? "no" : "yes");
        sb.append("|hook=").append(HOOKED.isEmpty() ? "-" : join(HOOKED, ","));
        sb.append("|panel=").append(PANEL_HOOKED.size());
        sb.append("|scan=");
        List<String> names = new ArrayList<>();
        synchronized (SCANNED) {
            for (String n : SCANNED.keySet()) names.add(shortNameOf(n));
        }
        sb.append(names.isEmpty() ? "-" : join(names, ","));
        sb.append("|cfg=").append(sHidden.isEmpty() ? "-" : join(sHidden, ","))
                .append("/").append(sQsOnly ? 1 : 0);
        sb.append("|api=").append(apiDump());
        // 只有结构性字段（miui/bl/ctl/hook/panel/scan/cfg/api）变化才写。
        // exp 里的 sExpCalls 每次下拉动画都在变，若参与判定就变成每 800ms 写一次
        // Settings.Global（SQLite 写入 + 全系统 observer 通知），代价不值得。
        String structural = sb.toString();
        if (structural.length() > 1000) structural = structural.substring(0, 1000);
        if (structural.equals(sLastDiag)) return;
        sLastDiag = structural;
        String diag = structural + "|exp=" + sExpCalls + "x" + (sQsExpanded ? 1 : 0)
                + ":" + (int) (sExpFraction * 100);
        if (diag.length() > 1100) diag = diag.substring(0, 1100);
        try {
            Settings.Global.putString(sCtx.getContentResolver(), Config.KEY_SB_DIAG, diag);
        } catch (Throwable t) {
            XLog.e("sb diag", t);
        }
    }

    private static String shortName(Class<?> c) {
        String n = c.getName();
        return n != null && n.length() > 40 ? n.substring(n.lastIndexOf('.') + 1) : n;
    }

    private static String shortNameOf(String n) {
        return n == null ? "" : n.substring(n.lastIndexOf('.') + 1);
    }

    private static String join(java.util.Collection<String> set, String sep) {
        StringBuilder sb = new StringBuilder();
        for (String s : set) {
            if (sb.length() > 0) sb.append(sep);
            sb.append(s);
        }
        return sb.toString();
    }

    public static final class Slots {
        public static final java.util.List<String> MANAGED = Arrays.asList(
                "clock", "battery", "wifi", "mobile", "bluetooth", "alarm_clock",
                "volume", "zen", "location", "nfc", "cast", "screen_record",
                "headset", "airplane", "vpn"
        );

        private Slots() {
        }
    }
}
