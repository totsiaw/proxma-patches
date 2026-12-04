package app.proxma.uptcl;

import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Claims today's 7-day Daily Reward through the app's own repository, so the request goes through
 * its Ktor client with the AES-GCM body, SHA-256 signature and session headers untouched.
 *
 * <p>Names verified in UPTCL 11.0.41 (smali dumps):
 * <ul>
 * <li>{@code o.setWidthState} — the daily-reward repository interface (smali/o/setWidthState.smali),
 *     bound in Koin to DailyRewardRepoImpl (smali/o/LayoutWeightNode.smali addCallbackdefault).</li>
 * <li>{@code setWidthState.DateRangePickerKtExternalSyntheticLambda3(Continuation)} — reward list,
 *     {@code DateRangePickerKtExternalSyntheticLambda2(ClaimRewardRequestModel, Continuation)} — claim.
 *     Both are what the use case o.LazyGridDslKtitems8 forwards to (smali/o/LazyGridDslKtitems8.smali).</li>
 * <li>{@code org.koin.java.KoinJavaComponent.get(Class)} (smali/org/koin/java/KoinJavaComponent.smali).</li>
 * <li>{@code RequestInterceptorKt.getToken()} / {@code coroutineBoundary()} — session headers loaded
 *     from the "applicationHeaders" pref (smali/.../data/common/utils/RequestInterceptorKt$1.smali).</li>
 * </ul>
 *
 * <p>The request mirrors DailyRewardsViewModel$3 (smali7/.../DailyRewardsViewModel$3.smali): today's
 * tile is the one whose day equals the list's dayCount; value/apId/day/dayIdentifier/price come from
 * that tile, type is the list's type (or ""), and claimType is "" because the tile-tap path
 * (getFlaky HelpAndSupportVideoUIKtExternalSyntheticLambda2) sets the VM's ad flag to false before the
 * claim. Only the "Can't wait for tomorrow? Access now" ad path sets it true and sends the list
 * identifier instead; this patch never takes that path.
 */
final class DailyReward {

    private static final String TAG = "PROXMA_UP";

    private static final String REPO = "o.setWidthState";
    private static final String LIST = "o.isTappableElementVisible";
    private static final String TILE = "o.isTappableElementVisibleannotations";
    private static final String CLAIM_DATA = "o.LazyListMeasureKt";
    private static final String CLAIM_REQUEST =
        "work.space.superapp.domain.models.daily_rewards.request.ClaimRewardRequestModel";
    private static final String WRAPPED = "work.space.superapp.data.common.utils.WrappedResponse";
    private static final String RESULT_PREFIX = "work.space.superapp.config.constants.BaseResult$";
    private static final String SUCCESS = RESULT_PREFIX + "Success";
    private static final String ERROR = RESULT_PREFIX + "Error";
    private static final String INTERCEPTOR = "work.space.superapp.data.common.utils.RequestInterceptorKt";
    private static final String KOIN = "org.koin.java.KoinJavaComponent";

    private static final long SESSION_WAIT_MS = 15_000L;
    private static final long CALL_TIMEOUT_MS = 20_000L;

    enum Kind { CLAIMED, ALREADY, NOT_LOGGED_IN, REFUSED, ERROR }

    static final class Outcome {
        final Kind kind;
        final String text;

        Outcome(Kind kind, String text) {
            this.kind = kind;
            this.text = text;
        }

        @Override
        public String toString() {
            return kind + " " + text;
        }
    }

    private DailyReward() {}

    static Outcome claim() {
        String stage = "session";
        try {
            if (!waitForSession()) {
                Log.i(TAG, "NO_SESSION token empty after " + SESSION_WAIT_MS + " ms");
                return new Outcome(Kind.NOT_LOGGED_IN, "Not logged in – open the app once");
            }

            stage = "koin";
            Class<?> repoClass = Class.forName(REPO);
            Object repo = Class.forName(KOIN).getMethod("get", Class.class).invoke(null, repoClass);
            if (repo == null) throw new IllegalStateException("Koin returned no " + REPO);

            stage = "list";
            Class<?> cont = Class.forName("kotlin.coroutines.Continuation");
            Method listCall = repoClass.getMethod("DateRangePickerKtExternalSyntheticLambda3", cont);
            Object listFlow = Suspend.call(listCall, repo, new Object[0], CALL_TIMEOUT_MS);
            Object listResult = Suspend.firstResult(listFlow, RESULT_PREFIX, CALL_TIMEOUT_MS);
            Object listWrapped = wrapped(listResult);
            String listCode = str(WRAPPED, listWrapped, "getResponseCode");
            Object list = listWrapped == null ? null : call(WRAPPED, listWrapped, "getData");
            if (!isSuccess(listResult) || !"200".equals(listCode) || list == null) {
                String desc = str(WRAPPED, listWrapped, "getResponseDesc");
                Log.i(TAG, "LIST_REFUSED result=" + simpleName(listResult) + " code=" + listCode + " desc=" + desc);
                return new Outcome(Kind.REFUSED, refusedText("list", listCode, desc));
            }

            String claimedStatus = str(LIST, list, "getTodayClaimedStatus");
            String todayLimit = str(LIST, list, "getTodayLimit");
            String dayCount = str(LIST, list, "getDayCount");
            String type = str(LIST, list, "getType");
            if (type.isEmpty()) type = "dailyreward"; // DailyRewardsViewModel$5$invoke fallback
            Log.i(TAG, "LIST_OK dayCount=" + dayCount + " todayClaimedStatus=" + claimedStatus
                + " todayLimit=" + todayLimit + " type=" + type
                + " watchAdFlag=" + str(LIST, list, "getWatchAdFlag")
                + " identifier=" + str(LIST, list, "getIdentifier"));

            Object tile = todayTile(list, dayCount);
            String day = tile == null ? dayCount : str(TILE, tile, "getDay");

            // The app only opens the claim dialog when todayClaimedStatus is "1" and todayLimit is not
            // "1" (getFlaky HelpAndSupportVideoUIKtExternalSyntheticLambda2); anything else is "done".
            if (!"1".equalsIgnoreCase(claimedStatus) || "1".equals(todayLimit)) {
                Log.i(TAG, "ALREADY day=" + day + " todayClaimedStatus=" + claimedStatus + " todayLimit=" + todayLimit);
                return new Outcome(Kind.ALREADY, "Day " + day + " already claimed today");
            }
            if (tile == null) {
                Log.i(TAG, "NO_TILE dayCount=" + dayCount);
                return new Outcome(Kind.ERROR, "Error: no tile for day " + dayCount);
            }

            stage = "claim";
            String value = str(TILE, tile, "getValue");
            Constructor<?> ctor = Class.forName(CLAIM_REQUEST).getConstructor(String.class, String.class,
                String.class, String.class, String.class, String.class, String.class);
            Object request = ctor.newInstance(
                value,                                // value
                str(TILE, tile, "getApId"),           // apId
                day,                                  // day
                str(TILE, tile, "getDayIdentifier"),  // dayIdentifier
                "",                                   // claimType (tile-tap path)
                type,                                 // type
                str(TILE, tile, "getPrice"));         // price
            Log.i(TAG, "CLAIM_SEND " + request);

            Method claimCall = repoClass.getMethod("DateRangePickerKtExternalSyntheticLambda2",
                Class.forName(CLAIM_REQUEST), cont);
            Object claimFlow = Suspend.call(claimCall, repo, new Object[]{request}, CALL_TIMEOUT_MS);
            Object claimResult = Suspend.firstResult(claimFlow, RESULT_PREFIX, CALL_TIMEOUT_MS);
            Object claimWrapped = wrapped(claimResult);
            String code = str(WRAPPED, claimWrapped, "getResponseCode");
            String desc = str(WRAPPED, claimWrapped, "getResponseDesc");

            // DailyRewardsViewModel$3$DateRangePickerKtExternalSyntheticLambda2: Success, code != "993",
            // code == "200" is the app's own success branch.
            if (!isSuccess(claimResult) || "993".equals(code) || !"200".equals(code)) {
                Log.i(TAG, "CLAIM_REFUSED result=" + simpleName(claimResult) + " code=" + code + " desc=" + desc);
                return new Outcome(Kind.REFUSED, refusedText("claim", code, desc));
            }

            String reward = rewardText(claimWrapped, tile);
            String text = "Claimed Day " + day + (reward.isEmpty() ? "" : " – " + reward);
            if (!desc.isEmpty()) text += "\n" + desc;
            Log.i(TAG, "CLAIMED day=" + day + " reward=" + reward + " desc=" + desc);
            return new Outcome(Kind.CLAIMED, text);
        } catch (Throwable t) {
            Log.w(TAG, "ERR stage=" + stage + " " + t, t);
            return new Outcome(Kind.ERROR, "Error (" + stage + "): " + t.getClass().getSimpleName());
        }
    }

    /** After a cold start the headers sit in prefs until coroutineBoundary() loads them on IO. */
    private static boolean waitForSession() throws Exception {
        Class<?> interceptor = Class.forName(INTERCEPTOR);
        Method getToken = interceptor.getMethod("getToken");
        if (!isEmpty((String) getToken.invoke(null))) return true;
        Log.i(TAG, "SESSION_LOAD");
        interceptor.getMethod("coroutineBoundary").invoke(null);
        long until = System.currentTimeMillis() + SESSION_WAIT_MS;
        while (System.currentTimeMillis() < until) {
            Thread.sleep(500L);
            if (!isEmpty((String) getToken.invoke(null))) {
                Log.i(TAG, "SESSION_READY");
                return true;
            }
        }
        return false;
    }

    /** The tile whose day equals dayCount, as DailyRewardsViewModel$5$invoke selects it. */
    private static Object todayTile(Object list, String dayCount) throws Exception {
        Object tiles = call(LIST, list, "getDayList");
        if (!(tiles instanceof List)) return null;
        for (Object tile : (List<?>) tiles) {
            if (tile != null && dayCount.equals(str(TILE, tile, "getDay"))) return tile;
        }
        return null;
    }

    private static String rewardText(Object claimWrapped, Object tile) throws Exception {
        Object data = call(WRAPPED, claimWrapped, "getData");
        Object source = data == null ? null : call(CLAIM_DATA, data, "getData");
        if (source == null) source = tile;
        String value = str(TILE, source, "getValue");
        String unit = str(TILE, source, "getRewardType");
        if (!value.isEmpty() && !unit.isEmpty() && value.matches("[0-9.]+")) return value + " " + unit;
        return value;
    }

    private static String refusedText(String stage, String code, String desc) {
        return "Server refused " + stage + " (" + (code.isEmpty() ? "?" : code) + ")"
            + (desc.isEmpty() ? "" : ": " + desc);
    }

    private static Object wrapped(Object result) throws Exception {
        if (result == null) return null;
        String name = result.getClass().getName();
        if (SUCCESS.equals(name)) return call(SUCCESS, result, "getResponseData");
        if (ERROR.equals(name)) return call(ERROR, result, "getCacheResponse");
        return null;
    }

    private static boolean isSuccess(Object result) {
        return result != null && SUCCESS.equals(result.getClass().getName());
    }

    /** Resolve on the app's public base type, so the call dispatches to the (possibly hidden) subclass. */
    private static Object call(String owner, Object target, String getter) throws Exception {
        if (target == null) return null;
        return Class.forName(owner).getMethod(getter).invoke(target);
    }

    private static String str(String owner, Object target, String getter) throws Exception {
        Object value = call(owner, target, getter);
        return value == null ? "" : value.toString();
    }

    private static String simpleName(Object o) {
        return o == null ? "null" : o.getClass().getSimpleName();
    }

    private static boolean isEmpty(String s) {
        return s == null || s.trim().isEmpty();
    }
}
