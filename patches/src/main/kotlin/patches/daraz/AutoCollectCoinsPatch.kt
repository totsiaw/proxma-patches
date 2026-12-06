package patches.daraz

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference

private const val COINS = "Lapp/proxma/daraz/CoinsAutoCollect;"
private const val SESSION_STORE = "Lapp/proxma/daraz/SessionStore;"
private const val APPLICATION = "Lpt/rocket/app/LazadaApplication;"

// Daraz persists the login (sessionId / refreshToken / userId / expiry) through this class, which
// stores the values in Alibaba SecurityGuard's dynamic data store and encrypts them with its
// dynamic-data encryptor. Both are bound to the installed package identity, so a patched/mounted
// copy cannot read them back: the token is still on disk (un-mounting restores the login) but the
// running patched app sees an empty session and shows the login screen. We swap those two
// SecurityGuard components for plain, best-effort ones so the session survives patching.
private const val LAZ_SECURITY_COMPONENT = "Lcom/lazada/android/provider/login/LazSecurityComponent;"
private const val DYNAMIC_DATA_STORE =
    "Lcom/taobao/wireless/security/sdk/dynamicdatastore/IDynamicDataStoreComponent;"
private const val DYNAMIC_DATA_ENCRYPT =
    "Lcom/taobao/wireless/security/sdk/dynamicdataencrypt/IDynamicDataEncryptComponent;"

// Daraz's opening full-screen ad ("splash") is driven by Lazada's splash SDK. SplashPresenterImpl
// renders it and runs the 3-2-1 countdown; on some devices that countdown stalls at 1s and never
// dismisses, trapping the user on the ad. The presenter already has its own "skip the splash" path
// (when onCreateSplashUI decides to skip, it calls the host listener's onSplashStop() and returns
// immediately, before ever drawing the ad). We take that same path unconditionally at the top of
// onCreateSplashUI, so the splash is dismissed through the app's own callback and the app goes
// straight to home. This uses the real dismiss path — unlike nulling the ad "material", which left a
// caller dereferencing a null and crash-looped the app on launch.
private const val SPLASH_PRESENTER = "Lcom/lazada/android/splash/ui/SplashPresenterImpl;"
private const val MATERIAL_VO = "Lcom/lazada/android/splash/db/MaterialVO;"
private const val ON_SPLASH_LISTENER = "Lcom/lazada/android/splash/ui/ISplashPresenter\$OnSplashListener;"

// WindVane is Alibaba's web container. Daraz loads every server page (Daraz Coins included) in it,
// through the UC core when available and the system WebView otherwise. Both client classes keep
// their real names in 9.41.1, and Daraz's own client calls super.onPageFinished first.
private const val UC_WEB_CLIENT = "Landroid/taobao/windvane/extra/uc/WVUCWebViewClient;"
private const val UC_WEB_VIEW = "Lcom/uc/webview/export/WebView;"
private const val SYSTEM_WEB_CLIENT = "Landroid/taobao/windvane/webview/WVWebViewClient;"
private const val SYSTEM_WEB_VIEW = "Landroid/webkit/WebView;"

internal val darazApplicationOnCreateFingerprint = Fingerprint(
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC),
    parameters = listOf(),
    custom = { method, classDef -> classDef.type == APPLICATION && method.name == "onCreate" },
)

// attachBaseContext(Context) runs before onCreate and is a common place for Alibaba's SecurityGuard
// to initialise. Matching by class + name + the single Context parameter only (no accessFlags: it is
// declared protected, not public). Optional — if this build doesn't override it, the onCreate
// install still runs.
internal val darazApplicationAttachBaseFingerprint = Fingerprint(
    returnType = "V",
    parameters = listOf("Landroid/content/Context;"),
    custom = { method, classDef -> classDef.type == APPLICATION && method.name == "attachBaseContext" },
)

internal val ucWebClientPageFinishedFingerprint = Fingerprint(
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC),
    parameters = listOf(UC_WEB_VIEW, "Ljava/lang/String;"),
    custom = { method, classDef -> classDef.type == UC_WEB_CLIENT && method.name == "onPageFinished" },
)

internal val systemWebClientPageFinishedFingerprint = Fingerprint(
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC),
    parameters = listOf(SYSTEM_WEB_VIEW, "Ljava/lang/String;"),
    custom = { method, classDef -> classDef.type == SYSTEM_WEB_CLIENT && method.name == "onPageFinished" },
)

// onCreateSplashUI(isColdBoot, activity, material, listener) is the single entry that builds and
// shows the opening ad. Its 4th parameter is the host's OnSplashListener; calling onSplashStop() on
// it is exactly how the presenter's own skip branch tells the host "splash done, carry on to home".
internal val splashCreateUiFingerprint = Fingerprint(
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC),
    parameters = listOf("Z", "Landroid/app/Activity;", MATERIAL_VO, ON_SPLASH_LISTENER),
    custom = { method, classDef -> classDef.type == SPLASH_PRESENTER && method.name == "onCreateSplashUI" },
)

// LazSecurityComponent is Daraz's single session store. Its no-arg constructor assigns the two
// SecurityGuard components to fields "a" (data store) and "b" (dynamic encryptor). We keep the real
// ones for best-effort reads (setRealStore/setRealCrypto) and then replace the fields with the plain
// SessionStore proxies so the login no longer depends on SecurityGuard's package-bound crypto.
internal val lazSecurityComponentInitFingerprint = Fingerprint(
    returnType = "V",
    parameters = listOf(),
    custom = { method, classDef ->
        classDef.type == LAZ_SECURITY_COMPONENT && method.name == "<init>"
    },
)

@Suppress("unused")
val autoCollectCoinsPatch = bytecodePatch(
    name = "Auto collect Daraz Coins",
    description = "Presses the daily Check-in / Collect button on the Daraz Coins page for you. " +
        "Open the Coins page once so the patch learns it; after that it opens the page by itself " +
        "once a day when you open Daraz, collects, and goes back. Needs you to be signed in. " +
        "It also skips Daraz's opening full-screen ad so the app goes straight to the home screen, " +
        "and keeps your Daraz login alive when the patched app is mounted. Because the old session " +
        "was encrypted against the original install, sign in to Daraz once after installing this build.",
) {
    compatibleWith(COMPATIBILITY_DARAZ)
    extendWith("extensions/extension.mpe")

    execute {
        // Install the signing-certificate spoof as early as possible — before Daraz's SecurityGuard
        // can cache the patched cert. attachBaseContext runs before onCreate; p1 is its Context
        // argument (the base context, whose PackageManager is usable here even before super runs).
        // Non-fatal: if this build doesn't override attachBaseContext the onCreate install covers it.
        runCatching { darazApplicationAttachBaseFingerprint.method }.getOrNull()?.addInstructions(
            0,
            "invoke-static {p1}, $COINS->onAttachBaseContext(Landroid/content/Context;)V",
        )

        darazApplicationOnCreateFingerprint.method.addInstructions(
            0,
            "invoke-static {p0}, $COINS->onAppCreate(Landroid/app/Application;)V",
        )

        var hooked = 0
        val ucPage = runCatching { ucWebClientPageFinishedFingerprint.method }.getOrNull()
        if (ucPage != null) {
            ucPage.addInstructions(
                0,
                "invoke-static {p1, p2}, $COINS->onPageFinished(Ljava/lang/Object;Ljava/lang/String;)V",
            )
            hooked++
        }
        val systemPage = runCatching { systemWebClientPageFinishedFingerprint.method }.getOrNull()
        if (systemPage != null) {
            systemPage.addInstructions(
                0,
                "invoke-static {p1, p2}, $COINS->onPageFinished(Ljava/lang/Object;Ljava/lang/String;)V",
            )
            hooked++
        }
        if (hooked == 0) {
            throw PatchException("Neither WindVane web client onPageFinished was found to hook")
        }

        // Skip Daraz's opening full-screen ad by dismissing the splash through the host's own
        // OnSplashListener before the ad is ever drawn — the app's legitimate skip path. Guard the
        // listener for null like the app does. Non-fatal: if the splash SDK ever moves, the Coins
        // feature still applies.
        runCatching { splashCreateUiFingerprint.method }.getOrNull()?.addInstructions(
            0,
            """
                if-eqz p4, :proxma_continue
                invoke-interface {p4}, $ON_SPLASH_LISTENER->onSplashStop()V
                return-void
                :proxma_continue
                nop
            """,
        )

        // Keep the Daraz login alive across mounting/patche: swap the SecurityGuard session store
        // and encryptor for plain, local ones (see SessionStore). We inject right AFTER each
        // `iput-object ...->a` / `->b` so the real component is still in v2 for setReal* and our
        // proxy then overwrites the field. Non-fatal: if the constructor shape changes we leave the
        // session path untouched rather than break startup.
        runCatching {
            val ctor = lazSecurityComponentInitFingerprint.method
            val snapshot = ctor.instructions.toList()
            fun fieldIputIndex(name: String) = snapshot.indexOfFirst { instruction ->
                val reference = (instruction as? ReferenceInstruction)?.reference as? FieldReference
                    ?: return@indexOfFirst false
                reference.definingClass == LAZ_SECURITY_COMPONENT && reference.name == name
            }
            val storeIndex = fieldIputIndex("a")
            val encryptIndex = fieldIputIndex("b")
            // Insert the later assignment first so the earlier index stays valid.
            if (encryptIndex >= 0) {
                ctor.addInstructions(
                    encryptIndex + 1,
                    """
                        invoke-static {v2}, $SESSION_STORE->setRealCrypto(Ljava/lang/Object;)V
                        invoke-static {}, $SESSION_STORE->crypto()Ljava/lang/Object;
                        move-result-object v2
                        check-cast v2, $DYNAMIC_DATA_ENCRYPT
                        iput-object v2, p0, $LAZ_SECURITY_COMPONENT->b:$DYNAMIC_DATA_ENCRYPT
                    """,
                )
            }
            if (storeIndex >= 0) {
                ctor.addInstructions(
                    storeIndex + 1,
                    """
                        invoke-static {v2}, $SESSION_STORE->setRealStore(Ljava/lang/Object;)V
                        invoke-static {}, $SESSION_STORE->dataStore()Ljava/lang/Object;
                        move-result-object v2
                        check-cast v2, $DYNAMIC_DATA_STORE
                        iput-object v2, p0, $LAZ_SECURITY_COMPONENT->a:$DYNAMIC_DATA_STORE
                    """,
                )
            }
        }
    }
}
