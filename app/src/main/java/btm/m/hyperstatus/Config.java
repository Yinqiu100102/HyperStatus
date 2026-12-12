package btm.m.hyperstatus;

public final class Config {
    public static final String KEY_ENABLED = "hidepill_enabled";
    public static final String KEY_PKGS = "hidepill_pkgs";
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

    /** 状态栏跟随应用动画总开关，1 = 启用（默认关：3.0.306 原生就有，只在 4.0 需要补） */
    public static final String KEY_AF_ENABLED = "hidepill_af_enabled";
    /** 缩放跟随强度，0~100（100 = 完全缩放到应用卡片大小） */
    public static final String KEY_AF_SCALE = "hidepill_af_scale";
    /** 位移跟随强度，0~100（100 = 完全跟随卡片中心） */
    public static final String KEY_AF_MOVE = "hidepill_af_move";
    /** 1 = 状态栏内容跟随动画淡入淡出 */
    public static final String KEY_AF_ALPHA = "hidepill_af_alpha";
    /** 1 = 小横条一起跟随 */
    public static final String KEY_AF_PILL = "hidepill_af_pill";
    /** SystemUI 侧写入的动画跟随自检信息 */
    public static final String KEY_AF_DIAG = "hidepill_af_diag";
    /** 系统服务（WindowManager）侧写入的只读探测结果 */
    public static final String KEY_LEASH_DIAG = "hidepill_leash_diag";

    /** 状态栏跟随时的不透明度，0~100（跟随时状态栏整体 alpha） */
    public static final String KEY_HBF_ALPHA = "hidepill_hbf_alpha";
    /** 1 = 最近任务转场不做跟随（避免卡片带上状态栏） */
    public static final String KEY_HBF_SKIP_RECENTS = "hidepill_hbf_skip_recents";
    public static final int DEFAULT_HBF_ALPHA = 100;

    public static final int DEFAULT_AF_SCALE = 100;
    public static final int DEFAULT_AF_MOVE = 100;
    public static final String DEFAULT_PKGS = "com.miui.home";

    public static final int DEFAULT_FADE = 300;
    public static final int MAX_FADE = 600;

    private Config() {
    }
}
