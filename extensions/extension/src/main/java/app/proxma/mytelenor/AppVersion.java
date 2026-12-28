package app.proxma.mytelenor;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;

/**
 * The app's obfuscated names for the installed My Telenor version. R8 renames getters whenever a
 * class gains a method, so a lookup by the wrong version's name returns another field's value
 * instead of failing. An unknown version therefore gets no names at all and every run is skipped.
 */
final class AppVersion {

    private static final String TAG = "PROXMA_MT";
    private static final String PREFS = "proxma_mytelenor";
    private static final String KEY_CACHE_VERSION = "cache_app_version";
    // Builds before the version stamp only knew 4.2.63's names, so their cache is valid on it.
    private static final String LEGACY_VERSION = "4.2.63";

    // NetworkHeader values, in the order of the name arrays below.
    static final int PRICE_PLAN = 0;
    static final int SEGMENT = 1;
    static final int SEGMENT_TYPE = 2;
    static final int PACKAGE_PLAN = 3;
    static final int PLAN_TYPE = 4;
    static final int CUSTOMER_CODE = 5;
    static final int OPERATOR_TYPE = 6;
    static final int MBB_SEGMENT_TYPE = 7;

    /** Our cache key per NetworkHeader value. */
    static final String[] NH_CACHE = {
        "nh_pp", "nh_seg", "nh_segt", "nh_pkgp", "nh_plt", "nh_cc", "nh_opt", "nh_mbbt",
    };

    /** Everything we cache that was read through a version-specific name. */
    private static final String[] VERSIONED_CACHE = {
        "nh_pp", "nh_seg", "nh_segt", "nh_pkgp", "nh_plt", "nh_cc", "nh_opt", "nh_mbbt",
        "xenon", "xenon_v2",
    };

    final String version;
    /** NetworkHeader getter per value, null where the version has none. */
    final String[] nhGet;
    /** NetworkHeader setter per value, null where the version has none. */
    final String[] nhSet;
    /** Utils.v static getters: X-XENON-TOKEN and X-XENON-TOKEN-V2. */
    final String xenonV1;
    final String xenonV2;
    /** Static (Context) -> String giving X-screen-resolution. */
    final String resolutionClass;
    final String resolutionMethod;
    /** The interceptor class: (Context) ctor, b() -> holder with c() make / d() model. */
    final String deviceBuilder;
    /** ConnectUserInfo static singleton getter. */
    final String userInfoSingleton;
    /**
     * 4.2.64: streak info and quiz questions are POSTs with a JSON body (their URL getters take
     * no argument), quiz bodies carry isWatchAd/isExtraMb, and the old Retrofit quiz models are gone.
     */
    final boolean postBodies;
    /**
     * APIEndPoints getters whose URLs get x-user-webhook-type: the interceptor adds it when the
     * request URL contains one of them, ignoring case (4.2.64 m50.c.f). Null where the app has none.
     */
    final String[] webhookUrlGetters;
    /**
     * Class whose public static String field {@link #WEBHOOK_ID_FIELD} the interceptor sends as
     * x-user-webhook-type (4.2.64 mq.i.b; each Play & Win screen sets a random UUID on open).
     * Null where the app has none.
     */
    final String webhookIdClass;
    static final String WEBHOOK_ID_FIELD = "b";
    /**
     * 4.2.64: SubmitQuestionBO has only its Parcel ctor, so the quiz bean is built with Gson, and
     * mark/submit/claim go only through MyEndPointsInterface.submitQuestionAnswerNWin (returns a
     * retrofit2.Call; ServiceEndpoints' quiz calls are suspend functions). Never sent directly.
     */
    final boolean quizBeanViaGson;

    private AppVersion(String version, String[] nhGet, String[] nhSet, String xenonV1, String xenonV2,
            String resolutionClass, String resolutionMethod, String deviceBuilder,
            String userInfoSingleton, boolean postBodies, String[] webhookUrlGetters,
            String webhookIdClass, boolean quizBeanViaGson) {
        this.version = version;
        this.nhGet = nhGet;
        this.nhSet = nhSet;
        this.xenonV1 = xenonV1;
        this.xenonV2 = xenonV2;
        this.resolutionClass = resolutionClass;
        this.resolutionMethod = resolutionMethod;
        this.deviceBuilder = deviceBuilder;
        this.userInfoSingleton = userInfoSingleton;
        this.postBodies = postBodies;
        this.webhookUrlGetters = webhookUrlGetters;
        this.webhookIdClass = webhookIdClass;
        this.quizBeanViaGson = quizBeanViaGson;
    }

    // Order: price plan, segment, segment type, package plan, plan type, customer code,
    // operator type, MBB segment type (fields a, b, l, m, n, o, p, q in both versions).
    private static final AppVersion[] KNOWN = {
        new AppVersion("4.2.63",
            new String[] {"g", "h", "i", "e", "f", "b", null, null},
            new String[] {"n", "o", "p", "l", "m", "j", null, null},
            "h", "i",
            "com.telenor.pakistan.mytelenor.Utils.p0", "P",
            "g50.b", "d", false,
            null,
            null, false),
        new AppVersion("4.2.64",
            new String[] {"j", "k", "l", "h", "i", "b", "e", "d"},
            new String[] {"r", "s", "t", "p", "q", "m", "o", "n"},
            "j", "k",
            "com.telenor.pakistan.mytelenor.Utils.l0", "J",
            "m50.c", "c", true,
            new String[] {
                "getAdWatchConfirmationAnswerAndWin", "getClaimAnswerAndWin",
                "getAdWatchConfirmationDailyReward",
            },
            "mq.i", true),
    };

    private static boolean sResolved;
    private static String sInstalled;
    private static AppVersion sCurrent;

    /** Names for the installed version, or null when it is not one we know. */
    static synchronized AppVersion get(Context context) {
        if (sResolved) return sCurrent;
        sResolved = true;
        try {
            sInstalled = context.getPackageManager()
                .getPackageInfo(context.getPackageName(), 0).versionName;
        } catch (Throwable t) {
            Log.i(TAG, "APP_VERSION_ERR " + t.getClass().getSimpleName());
        }
        for (AppVersion known : KNOWN) {
            if (known.version.equals(sInstalled)) sCurrent = known;
        }
        if (sCurrent == null) {
            Log.i(TAG, "APP_VERSION_UNSUPPORTED " + sInstalled);
            return null;
        }
        Log.i(TAG, "APP_VERSION " + sCurrent.version);
        resetStaleCache(context, sCurrent.version);
        return sCurrent;
    }

    /** Result text for a run skipped on an unknown version. */
    static String unsupported(Context context) {
        get(context);
        return "unsupported app version " + sInstalled + ", update the patch";
    }

    /** Values cached under another version were read through that version's names. */
    private static void resetStaleCache(Context context, String version) {
        try {
            SharedPreferences sp = context.getSharedPreferences(PREFS, 0);
            String stamp = sp.getString(KEY_CACHE_VERSION, null);
            if (version.equals(stamp)) return;
            SharedPreferences.Editor ed = sp.edit();
            if (stamp == null && LEGACY_VERSION.equals(version)) {
                Log.i(TAG, "CACHE_STAMP legacy cache kept for " + version);
            } else {
                for (String key : VERSIONED_CACHE) ed.remove(key);
                Log.i(TAG, "CACHE_RESET " + (stamp == null ? "unstamped" : stamp) + " -> " + version);
            }
            ed.putString(KEY_CACHE_VERSION, version).commit();
        } catch (Throwable t) {
            Log.i(TAG, "CACHE_RESET_ERR " + t.getClass().getSimpleName());
        }
    }
}
