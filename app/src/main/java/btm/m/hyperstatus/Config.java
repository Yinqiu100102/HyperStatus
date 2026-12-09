package btm.m.hyperstatus;

public final class Config {
    public static final String KEY_ENABLED = "hidepill_enabled";
    public static final String KEY_PKGS = "hidepill_pkgs";
    /** 淡入淡出时长，毫秒；0 = 立即切换 */
    public static final String KEY_FADE = "hidepill_fade_ms";
    public static final String DEFAULT_PKGS = "com.miui.home";

    private Config() {
    }
}
