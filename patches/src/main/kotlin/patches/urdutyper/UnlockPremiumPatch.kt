package patches.urdutyper

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch

/*
 * Urdu Typer (com.vikisoft.muhammadwaqarafzal.urdutyper 26.09.07) premium unlock + ad removal.
 *
 * The entire client-side premium decision is one boolean read through a single top-level Kotlin
 * extension getter, `ContextKt.getIsPremium(Context): Boolean` (reads the SharedPreferences boolean
 * "isPremium"). 31 call sites and every secondary gate (isPremiumOrDebug / runIfPremium /
 * requirePremium) funnel through it, and the interstitial loaders (MainActivity.loadInterstitialAd /
 * showInterstitialIfReady) are self-gated on it. Forcing this getter to return true therefore
 * unlocks every premium feature AND disables interstitial ads in one shot. Because the reads then
 * ignore the stored value, no reset vector (setIsPremium from billing/Firestore sync) needs
 * neutralising.
 *
 * As a supplement for complete ad removal we also no-op `BuySubscriptionActivity.loadAds()` — the
 * one banner surface that is NOT premium-gated (a premium user never normally opens the purchase
 * screen). `AuthActivity.loadAds()` is already an empty return-void and needs no patch.
 *
 * Scope: client-side only, on the user's own device. Server-gated Qalam (social feed) content stays
 * server-controlled (Firestore rules + App Check / Play Integrity); forcing local premium lets the
 * client ask but cannot deliver entitled-only post bodies. Local premium features (fonts, templates,
 * editor tools, export, watermark removal, interstitial removal) are purely client-side.
 */
@Suppress("unused")
val unlockPremiumPatch = bytecodePatch(
    name = "Unlock premium (Urdu Typer)",
    description = "Unlocks Urdu Typer premium — forces the app's single premium check " +
        "(ContextKt.getIsPremium) to report premium, which unlocks every premium feature and, " +
        "because the interstitial loaders are self-gated on it, also removes interstitial ads. " +
        "Also no-ops the one remaining (purchase-screen) banner. Server-gated Qalam feed content " +
        "still requires a real account.",
) {
    compatibleWith(COMPATIBILITY_URDUTYPER)

    execute {
        // PRIMARY: force the premium entitlement getter to return true at method entry.
        getIsPremiumFingerprint.method.addInstructions(
            0,
            """
                const/4 v0, 0x1
                return v0
            """.trimIndent(),
        )

        // SUPPLEMENT: no-op the non-premium-gated purchase-screen banner (best-effort — this is the
        // only ad surface Target 1 does not already cover).
        buySubscriptionLoadAdsFingerprint.methodOrNull?.addInstructions(0, "return-void")
    }
}
