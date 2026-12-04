package patches.uptcl

import app.morphe.patcher.Fingerprint
import com.android.tools.smali.dexlib2.AccessFlags

internal const val USER_ACTIVITY = "Lwork/space/superapp/presentation/activities/UserActivity;"
internal const val BUNDLE = "Landroid/os/Bundle;"

/**
 * The launcher activity's onCreate(Bundle) (smali7/work/space/superapp/presentation/activities/
 * UserActivity.smali). The class keeps its real name in 11.0.41; the method is a 16k-line flattened
 * body with a single invoke-super/range BaseActivity.onCreate near its end.
 */
internal val uptclUserActivityOnCreateFingerprint = Fingerprint(
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC),
    parameters = listOf(BUNDLE),
    custom = { method, classDef ->
        classDef.type == USER_ACTIVITY && method.name == "onCreate"
    },
)
