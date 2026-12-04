package patches.uptcl

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal val COMPATIBILITY_UPTCL = Compatibility(
    name = "UPTCL",
    packageName = "com.ufoneselfcare",
    apkFileType = ApkFileType.APK_REQUIRED,
    appIconColor = 0xF58220, // UPTCL orange
    // emptySet() = accept any signing key, so Manager lists an installed UPTCL as patchable.
    signatures = emptySet(),
    targets = listOf(
        AppTarget(
            version = "11.0.41",
            minSdk = 23,
        ),
    ),
)
