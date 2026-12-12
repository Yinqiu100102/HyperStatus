package btm.m.hyperstatus;

public final class Config {
    public static final String KEY_ENABLED = "hidepill_enabled";
    public static final String KEY_PKGS = "hidepill_pkgs";
    /**
     * 桌面隐藏小横条的功能开关，1 = 启用。
     *
     * 注意：这里是**功能开关**，和 KEY_ENABLED（首页「启用模块」总开关）是两回事。
     * 以前这一页直接读写 KEY_ENABLED，导致「打开总开关 = 顺带打开小横条隐藏」、
     * 「关掉小横条 = 顺带关掉整个模块」，属于键复用 bug。
     */
    public static final String KEY_PILL_ENABLED = "hidepill_pill_enabled";
    /** 淡入淡出时长，毫秒；0 = 立即切换 */
    public static final String KEY_FADE = "hidepill_fade_ms";
    /** 状态栏图标隐藏功能总开关，1 = 启用 */
    public static final String KEY_SB_ENABLED = "hidepill_sb_enabled";
    /** 状态栏里被完全隐藏的图标，逗号分隔的 slot 名，如 wifi,mobile */
    public static final String KEY_SB_HIDDEN = "hidepill_sb_hidden";
    /** 1 = 状态栏图标只在控制中心（下拉）里显示，收起时全部隐藏 */
    public static final String KEY_SB_QS_ONLY = "hidepill_sb_qs_only";
    /** 恢复默认信号：值变化时 SystemUI 侧撤掉本模块写入的全部屏蔽项 */
    public static final String KEY_SB_RESET = "hidepill_sb_reset";

    /** SystemUI 侧写入的自检信息（状态栏功能诊断用） */
    public static final String KEY_SB_DIAG = "hidepill_sb_diag";

    /**
     * 状态栏跟随应用动画开关，1 = 启用。
     *
     * 旧的跟随实现（含各种 AF/HBF 调试项）已全部移除，这里是全新的单一开关，
     * 具体实现另行接入，先只提供开关本身。
     */
    public static final String KEY_FOLLOW = "hidepill_follow_enabled";

    /** 跟随功能自检信息 */
    public static final String KEY_FOLLOW_DIAG = "hidepill_follow_diag";

    public static final String DEFAULT_PKGS = "com.miui.home";

    public static final int DEFAULT_FADE = 300;
    public static final int MAX_FADE = 600;

    private Config() {
    }
}
