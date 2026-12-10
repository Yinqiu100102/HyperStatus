package btm.m.hyperstatus;

import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 「模块到底有没有被 LSPosed 加载进 SystemUI」的唯一判定通道。
 *
 * 应用进程里没有办法直接问 LSPosed「模块是否启用」：本 APK 没有被注入到
 * 自己的进程里，XposedBridge 在这个进程中也根本不存在。所以旧代码只能退而
 * 去读 hidepill_enabled 这个业务开关，结果就是只要用户没关过开关，界面永远
 * 显示「模块已激活」。
 *
 * 这里改成一次握手：
 *   1. 应用侧往 Settings.Global 写一个随机 token（hidepill_probe）；
 *   2. 真正活着的 SystemUI 侧（Hook 里注册的 ContentObserver）看到 token 变化，
 *      把 token 原样写回 hidepill_ack，并刷新 hidepill_hook_seen；
 *   3. 应用侧等到 ack == 自己的 token 才算「已激活」，超时即判定未激活。
 *
 * 选 Settings.Global 作通道，是因为两边都能碰：SystemUI 以 system uid 运行、
 * 天然持有 WRITE_SECURE_SETTINGS，模块应用侧本来也要这个权限改配置。
 * 不需要额外的 ContentProvider、广播或 root。
 *
 * 下面这些键都只是内部状态，与用户配置（hidepill_enabled / hidepill_pkgs /
 * hidepill_fade_ms）无关，不会出现在设置界面里。
 */
public final class HookStatus {

    /** 应用侧写入的探测 token */
    static final String KEY_PROBE = "hidepill_probe";
    /** SystemUI 侧回写的 token；与应用侧写入的一致即视为握手成功 */
    static final String KEY_ACK = "hidepill_ack";
    /** SystemUI 侧最后一次存活/握手的时间戳（毫秒），用于告诉用户「上次生效是什么时候」 */
    static final String KEY_SEEN = "hidepill_hook_seen";
    /** 装上的钩子数量；0 表示模块被加载了，但一个钩子都没挂上 */
    static final String KEY_HOOKS = "hidepill_hook_count";

    public static final int ACTIVE = 0;
    public static final int INACTIVE = 1;
    /** 应用侧没有 WRITE_SECURE_SETTINGS，写不进探测 token，无法判定 */
    public static final int NO_PERMISSION = 2;

    private static final String PERM_WRITE_SECURE =
            "android.permission.WRITE_SECURE_SETTINGS";

    private HookStatus() {
    }

    /**
     * SystemUI 侧：Hook 在拿到 Context 之后调用一次。
     *
     * 先把「我还活着」写进去（这样即便后面握手失败，界面也能显示上次生效时间），
     * 再挂上探测观察者，等应用侧写入 token 就回写。
     */
    static void install(Context ctx, int hookCount) {
        Context c = appOf(ctx);
        if (c == null) return;
        final ContentResolver cr = c.getContentResolver();

        try {
            Settings.Global.putString(cr, KEY_HOOKS, String.valueOf(hookCount));
            Settings.Global.putString(cr, KEY_SEEN,
                    String.valueOf(System.currentTimeMillis()));
        } catch (Throwable t) {
            XLog.e("write alive", t);
        }

        try {
            ContentObserver ob = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange, Uri uri) {
                    try {
                        String token = Settings.Global.getString(cr, KEY_PROBE);
                        if (token == null || token.isEmpty()) return;
                        Settings.Global.putString(cr, KEY_ACK, token);
                        Settings.Global.putString(cr, KEY_SEEN,
                                String.valueOf(System.currentTimeMillis()));
                    } catch (Throwable t) {
                        XLog.e("ack probe", t);
                    }
                }
            };
            cr.registerContentObserver(Settings.Global.getUriFor(KEY_PROBE), false, ob);
            XLog.i("probe channel ready, hooks=" + hookCount);
        } catch (Throwable t) {
            XLog.e("probe channel", t);
        }
    }

    /**
     * 应用侧：发一次探测并等待回应（阻塞调用，放到 IO 线程）。
     *
     * @return {@link #ACTIVE}、{@link #INACTIVE} 或 {@link #NO_PERMISSION}
     */
    public static int probe(Context ctx, long timeoutMs) {
        Context c = appOf(ctx);
        if (c == null) return INACTIVE;

        // 写不进 Settings.Global 就没法握手；这种情况要单独告诉用户，而不是谎报未激活
        if (c.checkSelfPermission(PERM_WRITE_SECURE) != PackageManager.PERMISSION_GRANTED) {
            return NO_PERMISSION;
        }

        final ContentResolver cr = c.getContentResolver();
        // token 用纳秒 + 随机数，保证同一进程里连续探测不会撞上上一次的回写
        final String token = "hs-" + Long.toHexString(System.nanoTime())
                + "-" + Integer.toHexString((int) (Math.random() * 0x7fffffff));
        final CountDownLatch latch = new CountDownLatch(1);

        ContentObserver ob = new ContentObserver(new Handler(Looper.getMainLooper())) {
            @Override
            public void onChange(boolean selfChange, Uri uri) {
                try {
                    if (token.equals(Settings.Global.getString(cr, KEY_ACK))) {
                        latch.countDown();
                    }
                } catch (Throwable ignored) {
                }
            }
        };

        try {
            // 先挂观察者再写 token，避免回写快到我们还没开始监听
            cr.registerContentObserver(Settings.Global.getUriFor(KEY_ACK), false, ob);
            Settings.Global.putString(cr, KEY_PROBE, token);
            return latch.await(Math.max(200L, timeoutMs), TimeUnit.MILLISECONDS)
                    ? ACTIVE : INACTIVE;
        } catch (SecurityException se) {
            // 权限列表里有、实际写入被拒（部分 ROM 的额外限制），同样归类为「测不了」
            XLog.e("probe denied", se);
            return NO_PERMISSION;
        } catch (Throwable t) {
            XLog.e("probe", t);
            return INACTIVE;
        } finally {
            try {
                cr.unregisterContentObserver(ob);
            } catch (Throwable ignored) {
            }
        }
    }

    /** 应用侧：SystemUI 最后一次被确认活着的时间；0 表示从来没有过 */
    public static long lastSeen(Context ctx) {
        Context c = appOf(ctx);
        if (c == null) return 0L;
        try {
            String v = Settings.Global.getString(c.getContentResolver(), KEY_SEEN);
            return v == null ? 0L : Long.parseLong(v.trim());
        } catch (Throwable t) {
            return 0L;
        }
    }

    /** 应用侧：上次被加载时挂上的钩子数量 */
    public static int hookCount(Context ctx) {
        Context c = appOf(ctx);
        if (c == null) return 0;
        try {
            String v = Settings.Global.getString(c.getContentResolver(), KEY_HOOKS);
            return v == null ? 0 : Integer.parseInt(v.trim());
        } catch (Throwable t) {
            return 0;
        }
    }

    private static Context appOf(Context ctx) {
        if (ctx == null) return null;
        try {
            Context app = ctx.getApplicationContext();
            return app != null ? app : ctx;
        } catch (Throwable t) {
            return ctx;
        }
    }
}
