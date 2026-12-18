package patches.uptcl

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch

private const val INSTALLED_CERTIFICATE = "Lapp/proxma/uptcl/InstalledCertificate;"

@Suppress("unused")
val trustInstalledCertificatePatch = bytecodePatch(
    name = "Trust installed certificate (UPTCL)",
    description = "Lets UPTCL launch after it has been re-signed. The app checks its own signing " +
        "certificate at startup against a built-in list of trusted certificates and aborts if it " +
        "is not on that list, which a re-signed build never is. This adds the certificate the app " +
        "is actually signed with to that list at runtime, so the startup check passes. Enabled by " +
        "default, because without it the app closes immediately on launch.",
    // Must run by default: a patched (re-signed) build does not start otherwise.
    default = true,
) {
    compatibleWith(COMPATIBILITY_UPTCL)
    extendWith("extensions/extension.mpe")

    execute {
        // The verifier descriptor matches 3 methods in 11.0.41; all are the same obfuscated
        // verifier family (each takes the Context + the trusted-digest String[]). Augmenting the
        // String[] is harmless to any non-verifier that happened to share the descriptor, so every
        // match is patched. Reflective dispatch hides which one onCreate actually calls, so covering
        // all of them is what guarantees the live check is neutralised.
        val matches = signingCertificateVerifierFingerprint.matchAllOrNull()
            ?: throw PatchException(
                "No method with the signature-verifier descriptor " +
                    "(Context, String[], int, long, int) -> Object[] was found; the UPTCL RASP " +
                    "funnel may have changed in this version.",
            )

        matches.forEach { match ->
            // p0 = Context, p1 = String[] (the trusted-digest allow-list). These are the first two
            // of six parameter registers, and both methods carry 60+ registers, so the call must
            // use /range (p0/p1 are unreachable by the 4-bit non-range form). appendSha256Hex
            // returns the same array widened with the installed certificate's SHA-256, written back
            // over p1 before the method's own code reads it.
            match.method.addInstructions(
                0,
                """
                    invoke-static/range { p0 .. p1 }, $INSTALLED_CERTIFICATE->appendSha256Hex(Landroid/content/Context;[Ljava/lang/String;)[Ljava/lang/String;
                    move-result-object p1
                """.trimIndent(),
            )
        }
    }
}
