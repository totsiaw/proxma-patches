package patches.urdutyper

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.methodCall
import app.morphe.patcher.newInstance
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.AccessFlags

internal const val CONTEXT_KT =
    "Lcom/vikisoft/muhammadwaqarafzal/urdutyper/extensions/ContextKt;"
internal const val AD_VIEW = "Lcom/google/android/gms/ads/AdView;"
internal const val BUY_SUBSCRIPTION_ACTIVITY =
    "Lcom/vikisoft/muhammadwaqarafzal/urdutyper/ui/buySubscription/BuySubscriptionActivity;"

/**
 * `ContextKt.getIsPremium(Context): Boolean` — the single client-side source of truth for the
 * premium entitlement. It reads the `SharedPreferences` boolean under the key `"isPremium"` and is
 * consumed by 31 call sites plus every secondary gate (`isPremiumOrDebug`, `runIfPremium`,
 * `requirePremium`) and the self-gated interstitial loaders.
 *
 * The same class has two identically-shaped getters — `getInTrial` (string `"inTrial"`) and
 * `getIsFirstTimeLaunchOn41` (string `"isFirstTime-43"`) — so we must NOT key on method name or on
 * shape alone. Anchored name-agnostically on:
 *   1. the first-party `ContextKt.getPreferences(Context)` call (the app's own prefs accessor),
 *   2. the stable pref-key string literal `"isPremium"` (disambiguates from the sibling getters),
 *   3. the `SharedPreferences.getBoolean(...)` read.
 * Combined with the exact method shape (public static final, one `Context` param, returns Z) this
 * pins `getIsPremium` uniquely. No obfuscated identifier is referenced (app type names are not
 * obfuscated).
 */
internal val getIsPremiumFingerprint = Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC, AccessFlags.FINAL),
    returnType = "Z",
    parameters = listOf("Landroid/content/Context;"),
    filters = listOf(
        methodCall(
            definingClass = CONTEXT_KT,
            name = "getPreferences",
        ),
        string("isPremium"),
        methodCall(
            definingClass = "Landroid/content/SharedPreferences;",
            name = "getBoolean",
        ),
    ),
)

/**
 * `BuySubscriptionActivity.loadAds(): Unit` — the only ad surface not already gated by the premium
 * getter (a premium user normally never opens the purchase screen, so it is low value, but we no-op
 * it for complete ad removal). It builds an `AdView` banner, sets its ad-unit id, then calls
 * `AndroidApp.buildAdRequest()` and `AdView.loadAd(AdRequest)`.
 *
 * Scoped to the app's own (non-obfuscated) `BuySubscriptionActivity` via `custom`, and anchored on
 * the GMA AdView construction + load sequence, so it never matches the identically-named empty
 * `AuthActivity.loadAds()`.
 */
internal val buySubscriptionLoadAdsFingerprint = Fingerprint(
    accessFlags = listOf(AccessFlags.PRIVATE, AccessFlags.FINAL),
    returnType = "V",
    parameters = listOf(),
    filters = listOf(
        newInstance(AD_VIEW),
        methodCall(definingClass = AD_VIEW, name = "setAdUnitId"),
        methodCall(name = "buildAdRequest"),
        methodCall(definingClass = AD_VIEW, name = "loadAd"),
    ),
    custom = { _, c -> c.type == BUY_SUBSCRIPTION_ACTIVITY },
)
