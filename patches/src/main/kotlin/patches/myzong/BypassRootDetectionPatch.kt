package patches.myzong

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

/*
 * Bypass MyZong's root detection (com.zong.customercare 5.19.19.112).
 *
 * On a rooted device the app shows a generic "We are sorry" error on login and when opening bundles.
 * The cause is a custom root check (NOT RootBeer, NOT Play Integrity/SafetyNet) in one R8-renamed
 * class (base dex, 5.19.19.112 ships it as `LPersistentList;`). The class exposes one public final
 * aggregator `isDeviceRooted()Z` that ORs three private static `()Z` probes:
 *   - Build.TAGS contains "test-keys"
 *   - Runtime.exec("which","su") returns a path
 *   - any of /system/bin/su, /system/xbin/su, /sbin/su, /system/app/Superuser.apk,
 *     /system/app/Magisk.apk exists
 * The only caller is the OkHttp request executor: when the request host is the Zong keystone gateway
 * (https://keystonehgw.zong.com.pk) and isDeviceRooted() is true, it short-circuits the call with a
 * synthesized "Rooted device detected" error response — which surfaces as the "We are sorry" screen.
 *
 * Fix: force root detection to always report "not rooted". Each of the three probes is stubbed to
 * return false (so the OR is false), and the aggregator is stubbed too as the single direct gate.
 *
 * Obfuscation: R8 name obfuscation + opaque-predicate control flow. Class/method names are unstable
 * across builds, so the three probes are anchored on their own string constants (su paths, "which"/
 * "su", "test-keys") and the aggregator on structure (a public/final no-arg Z method that calls >=2
 * no-arg Z methods of its own class). Stubbing the three probes alone already defeats the check;
 * every stub is best-effort so a probe absent in some build doesn't fail the whole patch.
 */

// Build.TAGS contains "test-keys"
internal val rootTestKeysFingerprint = Fingerprint(
    returnType = "Z",
    parameters = listOf(),
    strings = listOf("test-keys"),
)

// Runtime.exec("which","su")
internal val rootWhichSuFingerprint = Fingerprint(
    returnType = "Z",
    parameters = listOf(),
    strings = listOf("which", "su"),
)

// File.exists() over the su / Superuser / Magisk paths
internal val rootSuPathsFingerprint = Fingerprint(
    returnType = "Z",
    parameters = listOf(),
    strings = listOf("/system/bin/su", "/system/app/Superuser.apk"),
)

// The public aggregator isDeviceRooted(): ORs the three static probes above. It holds no string
// constants, so anchor on structure — a no-arg Z method that invokes >=2 no-arg Z methods declared
// on its own class.
internal val rootIsDeviceRootedFingerprint = Fingerprint(
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    returnType = "Z",
    parameters = listOf(),
    custom = { m, c ->
        val sameClassBoolCalls = m.implementation?.instructions?.toList().orEmpty()
            .mapNotNull { (it as? ReferenceInstruction)?.reference as? MethodReference }
            .count { it.definingClass == c.type && it.returnType == "Z" && it.parameterTypes.isEmpty() }
        sameClassBoolCalls >= 2
    },
)

@Suppress("unused")
val bypassRootDetectionPatch = bytecodePatch(
    name = "Bypass root detection",
    description = "Stops MyZong blocking rooted devices with the \"We are sorry\" error on login and " +
        "bundles. The app's custom root check (su paths, `which su`, test-keys build) is forced to " +
        "always report the device as not rooted, so requests to the Zong gateway are no longer blocked.",
) {
    compatibleWith(COMPATIBILITY_MYZONG)

    execute {
        val returnFalse = """
            const/4 v0, 0x0
            return v0
        """.trimIndent()

        // Each stub is best-effort so a probe absent in some build doesn't fail the whole patch.
        fun stub(fingerprint: Fingerprint) {
            try {
                fingerprint.method.addInstructions(0, returnFalse)
            } catch (_: Exception) {
                // fingerprint didn't resolve — skip
            }
        }

        listOf(
            rootTestKeysFingerprint,
            rootWhichSuFingerprint,
            rootSuPathsFingerprint,
            rootIsDeviceRootedFingerprint,
        ).forEach { stub(it) }
    }
}
