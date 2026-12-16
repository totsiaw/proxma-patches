package patches.urdutyper

import app.morphe.patcher.patch.ApkFileType
import app.morphe.patcher.patch.AppTarget
import app.morphe.patcher.patch.Compatibility

internal val COMPATIBILITY_URDUTYPER = Compatibility(
    name = "Urdu Typer",
    packageName = "com.vikisoft.muhammadwaqarafzal.urdutyper",
    // Urdu Typer ships as split APKs (base + abi/density/lang splits). All DEX and both target
    // methods live in base.apk, so patching the base is sufficient — matches the repo convention of
    // APK_REQUIRED for the other split apps here (foodpanda).
    apkFileType = ApkFileType.APK_REQUIRED,
    appIconColor = 0x2E7D32, // Urdu Typer green
    // emptySet() = accept any signing key, so Manager lists an installed Urdu Typer as patchable.
    signatures = emptySet(),
    targets = listOf(
        AppTarget(
            // APK manifest: versionName 26.09.07 (versionCode 434), minSdkVersion 23.
            version = "26.09.07",
            minSdk = 23,
        ),
    ),
)
