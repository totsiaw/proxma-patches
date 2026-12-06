package app.proxma.daraz;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * Daraz keeps the signed-in session (sessionId, refreshToken, userId, expiry times) in Alibaba
 * SecurityGuard's dynamic data store, encrypted with its dynamic-data encryptor. Both are tied to
 * the installed package's identity, so a patched / re-signed / mounted copy cannot decrypt the
 * values the original install wrote. The token bytes are still on disk (which is why un-mounting
 * brings the login back), but the running patched app reads them as empty and shows the login
 * screen. This is the actual reason the login "disappears when mounted".
 *
 * This installs plain, in-process replacements for those two SecurityGuard components, scoped to
 * the app's own session wrapper (LazSecurityComponent). They keep values in a private
 * SharedPreferences file, so the session no longer depends on SecurityGuard's package-bound crypto.
 * The original SecurityGuard components are still queried first, best-effort, so an install where
 * they do work keeps its existing session; values written through the patch are always readable.
 *
 * Nothing here is fatal: any failure falls back to the original component, so it can never make
 * the app worse than the un-patched build.
 */
public final class SessionStore {

    private static final String TAG = "PROXMA_DARAZ";
    private static final String PREFS = "proxma_daraz_session";

    private static volatile Context sContext;
    private static volatile Object sRealStore;
    private static volatile Object sRealCrypto;
    private static volatile Object sStore;
    private static volatile Object sCrypto;

    private SessionStore() {}

    /** Capture the application context as early as possible (Application.attachBaseContext/onCreate). */
    public static void init(Context context) {
        try {
            if (context == null) return;
            Context app = context.getApplicationContext();
            sContext = app != null ? app : context;
        } catch (Throwable t) {
            sContext = context;
        }
    }

    /** Called from LazSecurityComponent's constructor with the real SecurityGuard components. */
    public static void setRealStore(Object store) {
        sRealStore = store;
    }

    public static void setRealCrypto(Object crypto) {
        sRealCrypto = crypto;
    }

    public static Object dataStore() {
        Object o = sStore;
        if (o != null) return o;
        synchronized (SessionStore.class) {
            if (sStore != null) return sStore;
            try {
                Class<?> iface = Class.forName(
                        "com.taobao.wireless.security.sdk.dynamicdatastore.IDynamicDataStoreComponent",
                        false, SessionStore.class.getClassLoader());
                sStore = Proxy.newProxyInstance(
                        iface.getClassLoader(), new Class<?>[]{iface}, new StoreHandler());
                Log.i(TAG, "SESSION store installed");
            } catch (Throwable t) {
                Log.w(TAG, "SESSION_STORE_ERR " + t);
            }
            return sStore;
        }
    }

    public static Object crypto() {
        Object o = sCrypto;
        if (o != null) return o;
        synchronized (SessionStore.class) {
            if (sCrypto != null) return sCrypto;
            try {
                Class<?> iface = Class.forName(
                        "com.taobao.wireless.security.sdk.dynamicdataencrypt.IDynamicDataEncryptComponent",
                        false, SessionStore.class.getClassLoader());
                sCrypto = Proxy.newProxyInstance(
                        iface.getClassLoader(), new Class<?>[]{iface}, new CryptoHandler());
                Log.i(TAG, "SESSION crypto installed");
            } catch (Throwable t) {
                Log.w(TAG, "SESSION_CRYPTO_ERR " + t);
            }
            return sCrypto;
        }
    }

    // ---------------------------------------------------------------- helpers

    private static Context context() {
        Context c = sContext;
        if (c != null) return c;
        try {
            Class<?> lazGlobal = Class.forName(
                    "com.lazada.android.common.LazGlobal", false, SessionStore.class.getClassLoader());
            Object app = lazGlobal.getField("a").get(null);
            if (app instanceof Context) {
                c = (Context) app;
                sContext = c;
            }
        } catch (Throwable ignored) {
        }
        return c;
    }

    private static SharedPreferences prefs() {
        try {
            Context c = context();
            return c == null ? null : c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object callReal(Object real, Method method, Object[] args) {
        if (real == null) return null;
        try {
            return method.invoke(real, args);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Object defaultFor(Class<?> type) {
        if (type == void.class) return null;
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return (char) 0;
        return null;
    }

    // ---------------------------------------------------------------- handlers

    private static final class StoreHandler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            String name = method.getName();
            try {
                if (name.equals("toString")) return "ProxmaDarazStore";
                if (name.equals("hashCode")) return System.identityHashCode(proxy);
                if (name.equals("equals")) return proxy == (args == null ? null : args[0]);

                boolean getter = name.startsWith("get") || name.startsWith("is");
                boolean setter = name.startsWith("put") || name.startsWith("set");
                boolean remover = name.startsWith("remove");

                if (args != null && args.length > 0 && args[0] instanceof String) {
                    String key = (String) args[0];
                    if (getter) {
                        Object fromPrefs = readPref(name, key);
                        if (fromPrefs != null) return fromPrefs;
                        Object real = callReal(sRealStore, method, args);
                        if (real instanceof String && ((String) real).isEmpty()) real = null;
                        if (real != null) return real;
                        return defaultFor(method.getReturnType());
                    }
                    if (setter) {
                        writePref(name, args);
                        Object real = callReal(sRealStore, method, args);
                        if (real != null) return real;
                        // The *DDpEx writers report success with a boolean; treat our local write
                        // as success so the caller doesn't retry/abort the save.
                        return method.getReturnType() == boolean.class
                            ? Boolean.TRUE : defaultFor(method.getReturnType());
                    }
                    if (remover) {
                        removePref(name, key);
                        callReal(sRealStore, method, args);
                        return null;
                    }
                }

                Object real = callReal(sRealStore, method, args);
                return real != null ? real : defaultFor(method.getReturnType());
            } catch (Throwable t) {
                Log.w(TAG, "SESSION_STORE_CALL " + name + " " + t);
                return defaultFor(method.getReturnType());
            }
        }

        private Object readPref(String method, String key) {
            SharedPreferences p = prefs();
            if (p == null) return null;
            try {
                if (!p.contains(key)) return null;
                String name = method;
                if (name.contains("String")) return p.getString(key, null);
                if (name.contains("Boolean")) return p.getBoolean(key, false);
                if (name.contains("Long")) return p.getLong(key, 0L);
                if (name.contains("Float")) return p.getFloat(key, 0f);
                if (name.contains("Int")) return p.getInt(key, 0);
                return null;
            } catch (Throwable t) {
                return null;
            }
        }

        private void writePref(String method, Object[] args) {
            SharedPreferences p = prefs();
            if (p == null || args.length < 2) return;
            try {
                String key = (String) args[0];
                Object value = args[1];
                SharedPreferences.Editor e = p.edit();
                if (value instanceof String) e.putString(key, (String) value);
                else if (value instanceof Boolean) e.putBoolean(key, (Boolean) value);
                else if (value instanceof Integer) e.putInt(key, (Integer) value);
                else if (value instanceof Long) e.putLong(key, (Long) value);
                else if (value instanceof Float) e.putFloat(key, (Float) value);
                e.apply();
            } catch (Throwable t) {
                Log.w(TAG, "SESSION_WRITE " + method + " " + t);
            }
        }

        private void removePref(String method, String key) {
            SharedPreferences p = prefs();
            if (p == null) return;
            try {
                p.edit().remove(key).apply();
            } catch (Throwable ignored) {
            }
        }
    }

    private static final class CryptoHandler implements InvocationHandler {
        @Override
        public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
            try {
                if (method.getName().equals("toString")) return "ProxmaDarazCrypto";
                if (method.getName().equals("hashCode")) return System.identityHashCode(proxy);
                if (method.getName().equals("equals")) return proxy == (args == null ? null : args[0]);
                Object real = callReal(sRealCrypto, method, args);
                if (real instanceof String && !((String) real).isEmpty()) return real;
                // Identity fallback: leave the value as-is so plain values written by this patch
                // (or read through the plain store) survive. Never throw: encryption failures in
                // Daraz's path would otherwise abort the whole save.
                if (args != null && args.length == 1) return args[0];
                return real != null ? real : defaultFor(method.getReturnType());
            } catch (Throwable t) {
                Log.w(TAG, "SESSION_CRYPTO_CALL " + method.getName() + " " + t);
                if (args != null && args.length == 1) return args[0];
                return defaultFor(method.getReturnType());
            }
        }
    }
}
