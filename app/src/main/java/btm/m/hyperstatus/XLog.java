package btm.m.hyperstatus;

import android.util.Log;

import de.robv.android.xposed.XposedBridge;

/** 统一日志，带前缀方便 logcat 过滤：adb logcat -s HidePill */
final class XLog {
    private static final String TAG = "HidePill";

    private XLog() {
    }

    static void i(String msg) {
        try {
            XposedBridge.log(TAG + ": " + msg);
        } catch (Throwable ignored) {
        }
        Log.i(TAG, msg);
    }

    static void e(String msg, Throwable t) {
        try {
            XposedBridge.log(TAG + " ERR " + msg + ": " + t);
        } catch (Throwable ignored) {
        }
        Log.e(TAG, msg, t);
    }
}
