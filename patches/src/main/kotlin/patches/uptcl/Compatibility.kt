package patches.uptcl

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal val COMPATIBILITY_UPTCL = Compatibility(
    name = "My Ufone",
    packageName = "com.ufoneselfcare",
    // Single, non-split APK (app namespace work.space.superapp). Non-required so Manager still
    // lists it if the on-device container differs slightly.
    apkFileType = ApkFileType.APK,
    appIconColor = 0xF58220, // Ufone orange
    // emptySet() = accept any signing key, so Manager lists an installed My Ufone as patchable.
    signatures = emptySet(),
    targets = listOf(
        AppTarget(
            version = "11.0.41",
            minSdk = 23,
        ),
    ),
)
