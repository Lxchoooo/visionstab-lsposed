package com.visionstab.module;

import android.util.Log;

import io.github.libxposed.api.XposedInterface;

/**
 * Routes module logs through the libxposed framework log (visible in the
 * LSPosed/Vector module log file) when attached, falling back to logcat.
 */
final class ModuleLog {
    private static volatile XposedInterface sink;

    private ModuleLog() {
    }

    static void attach(XposedInterface xposed) {
        sink = xposed;
    }

    static void log(String tag, String msg) {
        XposedInterface xposed = sink;
        if (xposed != null) {
            try {
                xposed.log(Log.INFO, tag, msg);
                return;
            } catch (Throwable ignored) {
            }
        }
        Log.i(tag, msg);
    }

    static void error(String tag, String msg, Throwable t) {
        XposedInterface xposed = sink;
        if (xposed != null) {
            try {
                xposed.log(Log.ERROR, tag, msg, t);
                return;
            } catch (Throwable ignored) {
            }
        }
        Log.e(tag, msg, t);
    }
}
