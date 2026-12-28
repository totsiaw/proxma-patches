package app.proxma.mytelenor;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.net.HttpURLConnection;
import java.net.URL;

public final class StreakClaim {

    private static final String TAG = "PROXMA_MT";
    private static final String PREFS = "proxma_mytelenor";
    private static final int TIMEOUT_MS = 15000;
    // Generous: a read timeout after the server already acted is the worst case (reward
    // processed, response lost), and slow networks hit it at 15 s.
    private static final int READ_TIMEOUT_MS = 30000;
    private static final long[] NET_RETRY_DELAYS_MS = {3_000L, 8_000L};

    // Opening the app refreshes the session and queues a run, so these need no retry.
    static final String NOT_LOGGED_IN = "not logged in, open the app";
    static final String LOGIN_EXPIRED = "login expired, open the app";

    static String sResult = "n/a";

    private StreakClaim() {}

    public static String getResult() { return sResult; }

    public static boolean tryClaimStreak(Context context) {
        sResult = "n/a";
        try {
            return claimInner(context);
        } catch (Throwable t) {
            Log.i(TAG, "STREAK_ERR " + t);
            sResult = "error: " + t.getMessage();
            return false;
        }
    }

    private static boolean claimInner(Context context) throws Exception {
        String skip = AutoClaim.check(context, "streak");
        if (skip != null) {
            Log.i(TAG, "STREAK_SKIP " + skip);
            sResult = skip;
            return true;
        }

        // A retry can't fix an unknown version, and guessed names would send wrong headers.
        AppVersion app = AppVersion.get(context);
        if (app == null) {
            Log.i(TAG, "STREAK_SKIP unsupported-version");
            sResult = AppVersion.unsupported(context);
            return true;
        }

        String msisdn = resolveMsisdn(context);
        if (msisdn == null || msisdn.isEmpty()) {
            Log.i(TAG, "STREAK_SKIP no-msisdn");
            sResult = "no msisdn";
            return true;
        }
        if (!loggedIn(context)) {
            Log.i(TAG, "STREAK_SKIP no-token");
            sResult = NOT_LOGGED_IN;
            return true;
        }

        // Step 1: Get streak info. 4.2.63: GET with the msisdn in the path. 4.2.64: the getter takes
        // no argument and the app POSTs StreakInfoRequest {"msisdn":...}; its path is only known
        // natively, so there is no fallback URL.
        HttpResult infoResult;
        if (app.postBodies) {
            String streakInfoUrl = resolveUrl("getDailyRewardList", null);
            if (streakInfoUrl == null) {
                Log.i(TAG, "STREAK_INFO_NO_URL");
                sResult = "streak info url unavailable";
                return false;
            }
            String infoBody = new org.json.JSONObject().put("msisdn", msisdn).toString();
            Log.i(TAG, "STREAK_INFO_POST url=" + truncate(streakInfoUrl));
            infoResult = withNetRetry("streak-info", () -> httpPost(context, streakInfoUrl, infoBody, msisdn));
        } else {
            String streakInfoUrl = resolveUrl("getDailyRewardList", "api/streak/info/" + msisdn + "/v2", msisdn);
            Log.i(TAG, "STREAK_INFO_START url=" + truncate(streakInfoUrl));
            infoResult = withNetRetry("streak-info", () -> httpGet(context, streakInfoUrl, msisdn));
        }
        if (authFailed(infoResult)) {
            Log.i(TAG, "STREAK_AUTH " + infoResult.code + " " + truncate(infoResult.body));
            sResult = LOGIN_EXPIRED;
            return true;
        }
        // A body-level error here doesn't stop us: the claim response is authoritative.
        if (infoResult.code < 200 || infoResult.code >= 300) {
            Log.i(TAG, "STREAK_INFO_FAIL " + infoResult.code + " " + truncate(infoResult.body));
            sResult = "info fail " + infoResult.code;
            return false;
        }
        Log.i(TAG, "STREAK_INFO " + truncate(infoResult.body));

        // Step 2: Claim streak — body mirrors PostDailyRewardDTO: {"msisdn":"03xxx"}
        String claimUrl = resolveUrl("getClaimStreak", "api/streak/claim");
        String body = "{\"msisdn\":\"" + msisdn + "\"}";
        Log.i(TAG, "STREAK_CLAIM_START");
        HttpResult claimResult = withNetRetry("streak-claim", () -> httpPost(context, claimUrl, body, msisdn));

        if (succeeded(claimResult)) {
            AutoClaim.latch(context, "streak");
            Log.i(TAG, "STREAK_CLAIMED " + claimResult.code + " " + truncate(claimResult.body));
            sResult = "claimed";
            return true;
        }
        if (authFailed(claimResult)) {
            Log.i(TAG, "STREAK_AUTH " + claimResult.code + " " + truncate(claimResult.body));
            sResult = LOGIN_EXPIRED;
            return true;
        }

        int status = bodyStatus(claimResult);
        if (status == 409 || status == 400 || claimResult.code == 409 || claimResult.code == 400) {
            String bodyLower = bodyLower(claimResult);
            if (bodyLower.contains("already") || bodyLower.contains("claimed")
                || bodyLower.contains("not eligible") || bodyLower.contains("not available")) {
                AutoClaim.latch(context, "streak");
                Log.i(TAG, "STREAK_ALREADY " + claimResult.code + " " + truncate(claimResult.body));
                sResult = "already claimed";
                return true;
            }
        }

        // "No active streak found": the app only shows this too, and retrying can't change it today.
        if (status == 413) {
            AutoClaim.latch(context, "streak");
            Log.i(TAG, "STREAK_NONE " + truncate(claimResult.body));
            sResult = "no active streak today";
            return true;
        }

        Log.i(TAG, "STREAK_FAIL " + claimResult.code + " " + truncate(claimResult.body));
        sResult = "fail " + claimResult.code;
        return false;
    }

    // --- MSISDN resolution: mirrors ConnectUserInfo.d().e() with persistence ---

    static String resolveMsisdn(Context context) {
        // Primary: ConnectUserInfo singleton (warm start)
        AppVersion app = AppVersion.get(context);
        if (app == null) {
            Log.i(TAG, "MSISDN_CUI_SKIP unsupported-version");
        } else {
            try {
                Class<?> cuiClass = Class.forName("com.telenor.pakistan.mytelenor.models.ConnectSDKData.ConnectUserInfo");
                // Static singleton getter: d() on 4.2.63, c() on 4.2.64 (where d() is an instance getter)
                Object singleton = cuiClass.getMethod(app.userInfoSingleton).invoke(null);
                if (singleton != null) {
                    // ConnectUserInfo.e() returns the Msisdn field (field a) in both versions
                    String ms = (String) cuiClass.getMethod("e").invoke(singleton);
                    if (ms != null && !ms.isEmpty()) {
                        persistMsisdn(context, ms);
                        return ms;
                    }
                }
            } catch (Throwable t) {
                Log.i(TAG, "MSISDN_CUI_ERR " + t.getClass().getSimpleName());
            }
        }

        // Fallback: app's SharedPreferences
        try {
            SharedPreferences prefs = context.getSharedPreferences(
                context.getPackageName(), 0);
            String ms = prefs.getString("msisdn", null);
            if (ms != null && !ms.isEmpty()) {
                persistMsisdn(context, ms);
                return ms;
            }
            ms = prefs.getString("login_msisdn", null);
            if (ms != null && !ms.isEmpty()) {
                persistMsisdn(context, ms);
                return ms;
            }
        } catch (Throwable t) {
            Log.i(TAG, "MSISDN_PREFS_ERR " + t.getClass().getSimpleName());
        }

        // Last resort: our own persisted value
        return storedMsisdn(context);
    }

    private static void persistMsisdn(Context context, String msisdn) {
        // Persist to both our key AND AccountScope's keyed store so latch checks work
        AccountScope.saveMsisdn(context, msisdn);
        try {
            context.getSharedPreferences(PREFS, 0).edit()
                .putString("proxma_msisdn", msisdn).apply();
        } catch (Throwable ignored) {}
    }

    private static String storedMsisdn(Context context) {
        // Check AccountScope first (keyed by hash), then our flat key
        String fromAS = AccountScope.msisdn(context);
        if (fromAS != null && !fromAS.isEmpty()) return fromAS;
        try {
            String ms = context.getSharedPreferences(PREFS, 0)
                .getString("proxma_msisdn", null);
            if (ms != null && !ms.isEmpty()) {
                Log.i(TAG, "MSISDN_COLD_START using stored");
                return ms;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // --- HTTP with full header pipeline mirroring x40.C23362b interceptor ---

    static final class HttpResult {
        final int code;
        final String body;
        HttpResult(int code, String body) { this.code = code; this.body = body; }
    }

    static HttpResult httpGet(Context context, String urlStr, String msisdn) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod("GET");
            addHeaders(conn, context, null, msisdn);
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            return readResponse(conn);
        } finally {
            conn.disconnect();
        }
    }

    interface Request {
        HttpResult send() throws Exception;
    }

    /**
     * Retries connection-level failures (reset, timeout, DNS) a couple of times within the run.
     * Callers must tolerate a duplicate: the failed attempt may have reached the server.
     */
    static HttpResult withNetRetry(String what, Request request) throws Exception {
        for (int i = 0; ; i++) {
            try {
                return request.send();
            } catch (java.io.IOException e) {
                Log.i(TAG, "NET_ERR " + what + " try=" + i + " " + e.getClass().getSimpleName());
                if (i >= NET_RETRY_DELAYS_MS.length) throw e;
                Thread.sleep(NET_RETRY_DELAYS_MS[i]);
            }
        }
    }

    static HttpResult httpPost(Context context, String urlStr, String body, String msisdn) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod("POST");
            addHeaders(conn, context, body, msisdn);
            conn.setConnectTimeout(TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setDoOutput(true);
            OutputStream out = conn.getOutputStream();
            out.write(body.getBytes("UTF-8"));
            out.flush();
            out.close();
            return readResponse(conn);
        } finally {
            conn.disconnect();
        }
    }

    private static HttpResult readResponse(HttpURLConnection conn) throws Exception {
        int code = conn.getResponseCode();
        java.io.InputStream stream = (code >= 200 && code < 300)
            ? conn.getInputStream() : conn.getErrorStream();
        StringBuilder text = new StringBuilder();
        if (stream != null) {
            BufferedReader reader = new BufferedReader(new InputStreamReader(stream));
            String line;
            while ((line = reader.readLine()) != null) text.append(line);
            reader.close();
        }
        return new HttpResult(code, text.toString());
    }

    /** {make, model} from the app's own header builder (g50.b / m50.c .b() → getters c/d), or null. */
    private static String[] appDevice(Context context, AppVersion app) {
        try {
            Class<?> cls = Class.forName(app.deviceBuilder);
            Object builder = cls.getConstructor(Context.class).newInstance(context);
            Object holder = cls.getMethod("b").invoke(builder);
            String make = invoke(holder, "c");
            String model = invoke(holder, "d");
            if (make != null && model != null) return new String[] {make, model};
        } catch (Throwable t) {
            Log.i(TAG, "HDR_DEVICE_ERR " + t.getClass().getSimpleName());
        }
        return null;
    }

    static void addHeaders(HttpURLConnection conn, Context context, String body, String msisdn) {
        // Names from another version read other fields, so never send without a known version.
        AppVersion app = AppVersion.get(context);
        if (app == null) {
            Log.i(TAG, "HDR_SKIP unsupported-version");
            throw new IllegalStateException(AppVersion.unsupported(context));
        }

        // 1. Static headers — mirrors the interceptor's fixed map; the app sends its own versionName
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Accept", "application/json");
        conn.setRequestProperty("X-request-os", "Android");
        conn.setRequestProperty("X-app-version", app.version);
        conn.setRequestProperty("X-app-build-version", app.version);
        conn.setRequestProperty("X-os-version", Build.VERSION.RELEASE);
        conn.setRequestProperty("X-request-channel", "DCE-APP-ANDROID");
        conn.setRequestProperty("X-app-language", "EN");

        // 2. Dynamic headers from NetworkHeader singleton. Same fields in both versions, getter
        // names per version (AppVersion): a price plan, b segment, l segment type (the quiz
        // endpoints reject an empty one with 412), m package plan (signature 3rd arg), n plan type,
        // o customer code (signature 2nd arg); 4.2.64 adds p operator type, q MBB segment type.
        SharedPreferences sp = context.getSharedPreferences(PREFS, 0);
        String[] values = new String[AppVersion.NH_CACHE.length];
        for (int i = 0; i < values.length; i++) values[i] = "";

        try {
            // NetworkHeader.c() returns singleton (never null — creates new if absent)
            Class<?> nhClass = Class.forName("com.telenor.pakistan.mytelenor.BaseApp.NetworkHeader");
            Object nh = nhClass.getMethod("c").invoke(null);
            if (nh != null) {
                SharedPreferences.Editor ed = sp.edit();
                for (int i = 0; i < values.length; i++) {
                    if (app.nhGet[i] == null) continue;
                    String live = invoke(nh, app.nhGet[i]);
                    if (live != null && !live.isEmpty()) {
                        ed.putString(AppVersion.NH_CACHE[i], live);
                        values[i] = live;
                    }
                }
                ed.apply();
            }
        } catch (Throwable t) {
            Log.i(TAG, "HDR_NH_ERR " + t.getClass().getSimpleName());
        }
        // Fill blanks from persisted (cold start)
        for (int i = 0; i < values.length; i++) {
            if (app.nhGet[i] != null && values[i].isEmpty()) {
                values[i] = sp.getString(AppVersion.NH_CACHE[i], "");
            }
        }
        String pkgPlan = values[AppVersion.PACKAGE_PLAN];
        String customerCode = values[AppVersion.CUSTOMER_CODE];

        setAlways(conn, "X-user-price-plan", values[AppVersion.PRICE_PLAN]);
        setAlways(conn, "X-user-segment", values[AppVersion.SEGMENT]);
        setAlways(conn, "x-user-segment-type", values[AppVersion.SEGMENT_TYPE]);
        setAlways(conn, "x-user-package-plan", pkgPlan);
        setAlways(conn, "x-user-plan-type", values[AppVersion.PLAN_TYPE]);
        // 4.2.64's interceptor sends these two on every request, empty or not
        if (app.nhGet[AppVersion.OPERATOR_TYPE] != null) {
            setAlways(conn, "x-operator-type", values[AppVersion.OPERATOR_TYPE]);
        }
        if (app.nhGet[AppVersion.MBB_SEGMENT_TYPE] != null) {
            setAlways(conn, "x-mbb-segment-type", values[AppVersion.MBB_SEGMENT_TYPE]);
        }

        // 3. Device info, normalized the way the app's interceptor (g50.b / m50.c) does it
        String[] device = appDevice(context, app);
        conn.setRequestProperty("X-device-make", device != null ? device[0] : Build.MANUFACTURER);
        conn.setRequestProperty("X-device-model", device != null ? device[1] : Build.MODEL);

        try {
            // Utils.p0.P on 4.2.63, Utils.l0.J on 4.2.64
            Class<?> resClass = Class.forName(app.resolutionClass);
            String resolution = (String) resClass.getMethod(app.resolutionMethod, Context.class).invoke(null, context);
            if (resolution != null && !resolution.isEmpty()) {
                conn.setRequestProperty("X-screen-resolution", resolution);
            }
        } catch (Throwable t) {
            Log.i(TAG, "HDR_RES_ERR " + t.getClass().getSimpleName());
        }

        // Device ID — Utils.v.f() with persistence
        String deviceId = "";
        try {
            Class<?> vClass = Class.forName("com.telenor.pakistan.mytelenor.Utils.v");
            deviceId = (String) vClass.getMethod("f").invoke(null);
        } catch (Throwable ignored) {}
        if (deviceId != null && !deviceId.isEmpty()) {
            sp.edit().putString("device_id", deviceId).apply();
        } else {
            deviceId = sp.getString("device_id", "");
        }
        setIfNonEmpty(conn, "X-device-id", deviceId);

        // 4. Xenon tokens — Utils.v h()/i() on 4.2.63, j()/k() on 4.2.64 (where h() returns the
        // raw V2 pref) with persistence; skip v1 when equal to v2
        String xenon = null;
        String xenonV2 = null;
        try {
            Class<?> vClass = Class.forName("com.telenor.pakistan.mytelenor.Utils.v");
            xenon = (String) vClass.getMethod(app.xenonV1).invoke(null);
            xenonV2 = (String) vClass.getMethod(app.xenonV2).invoke(null);
        } catch (Throwable t) {
            Log.i(TAG, "HDR_XENON_ERR " + t.getClass().getSimpleName());
        }
        if (xenon != null && !xenon.isEmpty()) {
            sp.edit().putString("xenon", xenon)
                .putString("xenon_v2", xenonV2 != null ? xenonV2 : "").apply();
        } else {
            xenon = sp.getString("xenon", null);
            xenonV2 = sp.getString("xenon_v2", null);
        }
        boolean same = (xenon != null && xenon.equals(xenonV2));
        if (!same && xenon != null && !xenon.isEmpty()) {
            conn.setRequestProperty("X-XENON-TOKEN", xenon);
        }
        if (xenonV2 != null && !xenonV2.isEmpty()) {
            conn.setRequestProperty("X-XENON-TOKEN-V2", xenonV2);
        }

        // 5. Signature — NdkHeader.d(body, customerCode, packagePlan)
        // Real smali: field 'a' on NdkHeader (static final singleton)
        // d(String, String, String) -> SHA256(payload + customerCode + packagePlan + headerKey)
        // The interceptor always sends signature (f81246d = true); body is null for GET
        try {
            Object ndkInstance = getNdkSingleton();
            if (ndkInstance != null) {
                // For GET requests, interceptor passes null body. NdkHeader.d() concatenates
                // null as the literal string "null" (Kotlin null.toString())
                String sigBody = body;
                if (sigBody == null) sigBody = "null";
                String sig = (String) ndkInstance.getClass()
                    .getMethod("d", String.class, String.class, String.class)
                    .invoke(ndkInstance, sigBody, customerCode, pkgPlan);
                if (sig != null && !sig.isEmpty()) {
                    conn.setRequestProperty("signature", sig);
                    Log.i(TAG, "SIG_OK len=" + sig.length());
                } else {
                    Log.i(TAG, "SIG_SKIP empty");
                }
            } else {
                Log.i(TAG, "SIG_SKIP no-instance");
            }
        } catch (Throwable t) {
            Log.i(TAG, "SIG_ERR " + t.getClass().getSimpleName() + " " + t.getMessage());
        }

        // 6. x-user-webhook-type (4.2.64): the interceptor sends String.valueOf(mq.i.b) on the
        // ad-watch and quiz-claim URLs, and every Play & Win screen sets mq.i.b to a random UUID
        // when it opens. Only direct requests get here (the app client's interceptor adds its own),
        // so send the same UUID the app would, never the literal "null".
        if (app.webhookUrlGetters != null) {
            String match = webhookMatch(conn.getURL().toString(), app.webhookUrlGetters);
            if (match != null) {
                String id = webhookId(app);
                if (id != null) {
                    Log.i(TAG, "HDR_WEBHOOK_TYPE app-uuid match=" + match);
                } else {
                    id = java.util.UUID.randomUUID().toString();
                    Log.i(TAG, "HDR_WEBHOOK_TYPE own-uuid match=" + match);
                }
                conn.setRequestProperty("x-user-webhook-type", id);
            }
        }
    }

    /**
     * The app's x-user-webhook-type value (4.2.64 mq.i.b), set to a fresh random UUID first if it
     * is still null, as a Play & Win screen does on open. Null where the version has no such field
     * or it can't be reached.
     */
    static String webhookId(AppVersion app) {
        if (app.webhookIdClass == null) return null;
        try {
            Field f = Class.forName(app.webhookIdClass).getDeclaredField(AppVersion.WEBHOOK_ID_FIELD);
            if (!Modifier.isStatic(f.getModifiers()) || f.getType() != String.class) {
                Log.i(TAG, "WEBHOOK_ID_BAD_FIELD " + f);
                return null;
            }
            f.setAccessible(true);
            String current = (String) f.get(null);
            if (current != null && !current.isEmpty()) {
                Log.i(TAG, "WEBHOOK_ID_KEPT");
                return current;
            }
            String id = java.util.UUID.randomUUID().toString();
            f.set(null, id);
            Log.i(TAG, "WEBHOOK_ID_SET");
            return id;
        } catch (Throwable t) {
            Log.i(TAG, "WEBHOOK_ID_ERR " + t.getClass().getSimpleName());
            return null;
        }
    }

    /** The getter whose URL the request URL contains, ignoring case (Kotlin contains(.., true)), or null. */
    private static String webhookMatch(String url, String[] getters) {
        for (String getter : getters) {
            // No fallback path: a getter that fails matches nothing rather than every URL.
            String path = resolveUrl(getter, null);
            if (path == null) continue;
            for (int i = 0; i + path.length() <= url.length(); i++) {
                if (url.regionMatches(true, i, path, 0, path.length())) return getter;
            }
        }
        return null;
    }

    // The app's interceptor adds these even when empty; the quiz API rejects a request missing them.
    private static void setAlways(HttpURLConnection conn, String header, String value) {
        conn.setRequestProperty(header, value == null ? "" : value);
    }

    /** The gateway wraps failures in HTTP 200; the real status is the body's statusCode. */
    static int bodyStatus(HttpResult r) {
        try {
            String code = new org.json.JSONObject(r.body).optString("statusCode", "");
            if (!code.isEmpty()) return Integer.parseInt(code.trim());
        } catch (Throwable ignored) {}
        return r.code;
    }

    static boolean succeeded(HttpResult r) {
        int body = bodyStatus(r);
        return r.code >= 200 && r.code < 300 && body >= 200 && body < 300;
    }

    static boolean authFailed(HttpResult r) {
        int body = bodyStatus(r);
        return r.code == 401 || r.code == 403 || body == 401 || body == 403;
    }

    /** Without a xenon token (live or cached from a warm run) every call fails. */
    static boolean loggedIn(Context context) {
        AppVersion app = AppVersion.get(context);
        if (app == null) return false;
        try {
            Class<?> vClass = Class.forName("com.telenor.pakistan.mytelenor.Utils.v");
            String live = (String) vClass.getMethod(app.xenonV2).invoke(null);
            if (live == null || live.isEmpty()) live = (String) vClass.getMethod(app.xenonV1).invoke(null);
            if (live != null && !live.isEmpty()) return true;
        } catch (Throwable ignored) {}
        SharedPreferences sp = context.getSharedPreferences(PREFS, 0);
        return !sp.getString("xenon_v2", "").isEmpty() || !sp.getString("xenon", "").isEmpty();
    }

    static String bodyLower(HttpResult r) {
        return r.body != null ? r.body.toLowerCase() : "";
    }

    private static void setIfNonEmpty(HttpURLConnection conn, String header, String value) {
        if (value != null && !value.isEmpty()) {
            conn.setRequestProperty(header, value);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T invoke(Object target, String method) {
        try {
            return (T) target.getClass().getMethod(method).invoke(target);
        } catch (Throwable t) {
            return null;
        }
    }

    // --- NdkHeader singleton resolution ---
    // Real smali field: public static final a:Lcom/.../NdkHeader;
    // It's set in <clinit>, always present once the class is loaded.
    // libmytelenor.so is loaded in DaggerApplication.onCreate() so it's available
    // even in WorkManager cold starts (same process).

    private static Object sNdk;
    private static boolean sNdkResolved;

    private static Object getNdkSingleton() {
        if (sNdkResolved) return sNdk;
        sNdkResolved = true;
        try {
            Class<?> ndkClass = Class.forName("com.telenor.pakistan.mytelenor.newstructure.utils.NdkHeader");
            // Real field name is "a" (confirmed in smali)
            sNdk = ndkClass.getField("a").get(null);
        } catch (Throwable t) {
            Log.i(TAG, "NDK_FIELD_ERR " + t.getClass().getSimpleName());
            // Fallback: scan static fields
            try {
                Class<?> ndkClass = Class.forName("com.telenor.pakistan.mytelenor.newstructure.utils.NdkHeader");
                for (Field f : ndkClass.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        Object obj = f.get(null);
                        if (obj != null && ndkClass.isInstance(obj)) {
                            sNdk = obj;
                            break;
                        }
                    }
                }
            } catch (Throwable t2) {
                Log.i(TAG, "NDK_SCAN_ERR " + t2.getClass().getSimpleName());
            }
        }
        return sNdk;
    }

    // --- URL resolution via native APIEndPoints singleton ---

    /** Native getter's URL, else base + fallbackPath; null when it fails and there is no fallback. */
    static String resolveUrl(String nativeMethodName, String fallbackPath) {
        Object endpoints = getEndpointsSingleton();
        if (endpoints != null) {
            try {
                String url = (String) endpoints.getClass()
                    .getMethod(nativeMethodName).invoke(endpoints);
                if (url != null && !url.isEmpty()) return url;
            } catch (Throwable t) {
                Log.i(TAG, "URL_" + nativeMethodName + "_ERR " + t.getClass().getSimpleName());
            }
        }
        if (fallbackPath == null) {
            Log.i(TAG, "URL_" + nativeMethodName + "_NO_FALLBACK");
            return null;
        }
        String base = getBaseUrl();
        if (base == null) base = "https://galvorn.telenor.com.pk/";
        return base + fallbackPath;
    }

    static String resolveUrl(String nativeMethodName, String fallbackPath, String arg) {
        Object endpoints = getEndpointsSingleton();
        if (endpoints != null) {
            try {
                String url = (String) endpoints.getClass()
                    .getMethod(nativeMethodName, String.class).invoke(endpoints, arg);
                if (url != null && !url.isEmpty()) return url;
            } catch (Throwable t) {
                Log.i(TAG, "URL_" + nativeMethodName + "_ERR " + t.getClass().getSimpleName());
            }
        }
        String base = getBaseUrl();
        if (base == null) base = "https://galvorn.telenor.com.pk/";
        return base + fallbackPath;
    }

    static String getBaseUrl() {
        Object endpoints = getEndpointsSingleton();
        if (endpoints != null) {
            try {
                return (String) endpoints.getClass().getMethod("getBaseUrl").invoke(endpoints);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Object sEndpoints;
    private static boolean sEndpointsResolved;

    private static Object getEndpointsSingleton() {
        if (sEndpointsResolved) return sEndpoints;
        sEndpointsResolved = true;
        try {
            Class<?> cls = Class.forName(
                "com.telenor.pakistan.mytelenor.newstructure.utils.Constants$APIEndPoints");
            // Real field name is "a" (confirmed in smali)
            sEndpoints = cls.getField("a").get(null);
        } catch (Throwable t) {
            Log.i(TAG, "ENDPOINTS_FIELD_ERR " + t.getClass().getSimpleName());
            // Fallback: scan static fields
            try {
                Class<?> cls = Class.forName(
                    "com.telenor.pakistan.mytelenor.newstructure.utils.Constants$APIEndPoints");
                for (Field f : cls.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        f.setAccessible(true);
                        Object obj = f.get(null);
                        if (obj != null && cls.isInstance(obj)) {
                            sEndpoints = obj;
                            break;
                        }
                    }
                }
            } catch (Throwable t2) {
                Log.i(TAG, "ENDPOINTS_SCAN_ERR " + t2.getClass().getSimpleName());
            }
        }
        return sEndpoints;
    }

    private static String truncate(String value) {
        if (value == null) return "";
        return value.length() > 200 ? value.substring(0, 200) : value;
    }
}
