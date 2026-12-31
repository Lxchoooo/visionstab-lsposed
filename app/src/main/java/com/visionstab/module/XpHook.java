package com.visionstab.module;

import java.lang.reflect.Constructor;
import java.lang.reflect.Executable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

import io.github.libxposed.api.XposedInterface;

/**
 * Small adapter that gives libxposed API 102's interceptor chains the same
 * before/after callback shape the hooks in MainHook were written against.
 * Exceptions thrown by a callback are logged and never escape into the host
 * app, matching legacy XC_MethodHook behaviour.
 */
final class XpHook {
    private static final String TAG = "VisionStab";

    private XpHook() {
    }

    abstract static class Callback {
        protected void beforeHookedMethod(Param param) throws Throwable {
        }

        protected void afterHookedMethod(Param param) throws Throwable {
        }
    }

    static final class Param {
        public final Executable method;
        public final Object thisObject;
        public final Object[] args;
        private Object result;
        private Throwable throwable;
        private boolean resultSet;
        private boolean throwableSet;

        Param(Executable method, Object thisObject, Object[] args) {
            this.method = method;
            this.thisObject = thisObject;
            this.args = args;
        }

        public Object getResult() {
            return result;
        }

        public void setResult(Object value) {
            result = value;
            resultSet = true;
            throwable = null;
            throwableSet = false;
        }

        public Throwable getThrowable() {
            return throwable;
        }

        public void setThrowable(Throwable t) {
            throwable = t;
            throwableSet = true;
            result = null;
            resultSet = false;
        }

        public boolean hasThrowable() {
            return throwableSet;
        }

        boolean earlyReturn() {
            return resultSet || throwableSet;
        }
    }

    private static Object intercept(XposedInterface.Chain chain, Callback callback) throws Throwable {
        Executable executable = chain.getExecutable();
        Object[] args = chain.getArgs().toArray();
        Param param = new Param(executable, chain.getThisObject(), args);
        try {
            callback.beforeHookedMethod(param);
        } catch (Throwable t) {
            ModuleLog.error(TAG, "before hook failed: " + executable, t);
        }
        if (!param.earlyReturn()) {
            try {
                Object value = chain.proceed(param.args);
                param.result = value;
                param.resultSet = true;
            } catch (Throwable t) {
                param.throwable = t;
                param.throwableSet = true;
            }
        }
        try {
            callback.afterHookedMethod(param);
        } catch (Throwable t) {
            ModuleLog.error(TAG, "after hook failed: " + executable, t);
        }
        if (param.throwableSet) throw param.throwable;
        return param.result;
    }

    private static boolean hookMethod(XposedInterface xposed, Executable executable, Callback callback) {
        try {
            xposed.hook(executable).intercept(chain -> intercept(chain, callback));
            return true;
        } catch (Throwable t) {
            ModuleLog.error(TAG, "hook failed: " + executable, t);
            return false;
        }
    }

    static void hookAllMethods(XposedInterface xposed, Class<?> cls, String name, Callback callback) {
        int hooked = 0;
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            Method[] methods;
            try {
                methods = c.getDeclaredMethods();
            } catch (Throwable t) {
                continue;
            }
            for (Method method : methods) {
                if (!method.getName().equals(name)) continue;
                int mod = method.getModifiers();
                if (Modifier.isAbstract(mod)) continue;
                if (method.isBridge() || method.isSynthetic()) continue;
                if (hookMethod(xposed, method, callback)) hooked++;
            }
        }
        if (hooked == 0) {
            ModuleLog.log(TAG, "no method hooked: " + cls.getName() + "." + name);
        }
    }

    static void hookAllConstructors(XposedInterface xposed, Class<?> cls, Callback callback) {
        int hooked = 0;
        try {
            for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                if (hookMethod(xposed, ctor, callback)) hooked++;
            }
        } catch (Throwable t) {
            ModuleLog.error(TAG, "constructor enumeration failed: " + cls.getName(), t);
        }
        if (hooked == 0) {
            ModuleLog.log(TAG, "no constructor hooked: " + cls.getName());
        }
    }

    static Class<?> findClass(String name, ClassLoader cl) {
        try {
            return Class.forName(name, false, cl);
        } catch (ClassNotFoundException e) {
            throw new NoClassDefFoundError(name);
        }
    }
}
