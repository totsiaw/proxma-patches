package patches.uptcl

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.methodCall
import app.morphe.patcher.newInstance
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

// ---------------------------------------------------------------------------------------------
// UPTCL ("My Ufone") — daily-reward claim capture (diagnostic).
//
// Method names in this app are R8-mangled AND reused across unrelated classes (e.g. many methods
// share `isSelectableDate` / `DateRangePickerKtExternalSyntheticLambda2`). Every fingerprint below
// therefore anchors on the readable enclosing CLASS + exact parameter/return descriptors +
// structure (new-instance / invoke references), never on a mangled method name alone. The three
// stable Kotlin/library method names used (`invokeSuspend`, `addEncryptedHeader`, `checkSHAKey`,
// `getToken`) are not obfuscated and are additionally pinned to their defining class.
// ---------------------------------------------------------------------------------------------

internal const val DAILY_REWARDS_VIEW_MODEL =
    "Lwork/space/superapp/presentation/viewModels/rewards/DailyRewardsViewModel;"
internal const val DAILY_REWARDS_VIEW_MODEL_3 =
    "Lwork/space/superapp/presentation/viewModels/rewards/DailyRewardsViewModel\$3;"
internal const val DAILY_REWARD_REPO_IMPL =
    "Lwork/space/superapp/data/repoImplementation/daily_reward/DailyRewardRepoImpl;"
internal const val CLAIM_REWARD_REQUEST_MODEL =
    "Lwork/space/superapp/domain/models/daily_rewards/request/ClaimRewardRequestModel;"
internal const val CUSTOM_REQUEST =
    "Lwork/space/superapp/data/common/network/CustomRequest;"
internal const val REQUEST_INTERCEPTOR_KT =
    "Lwork/space/superapp/data/common/utils/RequestInterceptorKt;"
internal const val WRAPPED_RESULT_RESPONSE =
    "Lwork/space/superapp/data/common/utils/WrappedResultResponse;"
internal const val VERIFY_RESPONSE =
    "Lwork/space/superapp/data/common/utils/VerifyResponse;"

/**
 * Target 1 (PRIMARY) — the claim launcher.
 *
 * `DailyRewardsViewModel`'s no-arg `()V` method that constructs `DailyRewardsViewModel$3` and calls
 * `BuildersKt.launch$default` — i.e. the "Claim it Now" button action. The method name is
 * R8-mangled and reused, so matched on structure: enclosing class + no params + V + the
 * `new-instance $3` and `launch$default` references.
 */
internal val dailyRewardClaimLauncherFingerprint = Fingerprint(
    returnType = "V",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    parameters = emptyList(),
    filters = listOf(
        newInstance(DAILY_REWARDS_VIEW_MODEL_3),
        methodCall(
            definingClass = "Lkotlinx/coroutines/BuildersKt;",
            name = "launch\$default",
        ),
    ),
    custom = { _, classDef -> classDef.type == DAILY_REWARDS_VIEW_MODEL },
)

/**
 * Target 2 — the claim-request assembly lambda.
 *
 * `DailyRewardsViewModel$3.invokeSuspend(Object)Object`. `invokeSuspend` is the stable Kotlin
 * coroutine method name (not obfuscated); additionally pinned to the `$3` class and verified to
 * construct a `ClaimRewardRequestModel`.
 */
internal val claimRequestLambdaFingerprint = Fingerprint(
    returnType = "Ljava/lang/Object;",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    parameters = listOf("Ljava/lang/Object;"),
    custom = { method, classDef ->
        classDef.type == DAILY_REWARDS_VIEW_MODEL_3 && method.name == "invokeSuspend" &&
            method.implementation?.instructions?.any { insn ->
                ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type == CLAIM_REWARD_REQUEST_MODEL
            } == true
    },
)

/**
 * Target 3 — the repo claim call (deepest signed call; endpoint path is decrypted here).
 *
 * The only method in `DailyRewardRepoImpl` taking `(ClaimRewardRequestModel, Continuation)`. Its
 * name is mangled, so matched purely on class + parameter descriptors + return type.
 */
internal val dailyRewardRepoClaimFingerprint = Fingerprint(
    returnType = "Ljava/lang/Object;",
    accessFlags = listOf(AccessFlags.PUBLIC),
    parameters = listOf(
        CLAIM_REWARD_REQUEST_MODEL,
        "Lkotlin/coroutines/Continuation;",
    ),
    custom = { _, classDef -> classDef.type == DAILY_REWARD_REPO_IMPL },
)

/**
 * Target 2b — the encrypted-header builder, reached on every signed request.
 *
 * `CustomRequest.addEncryptedHeader()HashMap`. `addEncryptedHeader` is a readable, non-obfuscated
 * name; pinned to `CustomRequest`.
 */
internal val addEncryptedHeaderFingerprint = Fingerprint(
    returnType = "Ljava/util/HashMap;",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    parameters = emptyList(),
    custom = { method, classDef ->
        classDef.type == CUSTOM_REQUEST && method.name == "addEncryptedHeader"
    },
)

/**
 * Target 5 — the response verifier.
 *
 * `CustomRequest.checkSHAKey(WrappedResultResponse, String)VerifyResponse`. `checkSHAKey` is
 * readable; pinned to `CustomRequest` with its exact descriptor.
 */
internal val checkShaKeyFingerprint = Fingerprint(
    returnType = VERIFY_RESPONSE,
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.FINAL),
    parameters = listOf(WRAPPED_RESULT_RESPONSE, "Ljava/lang/String;"),
    custom = { method, classDef ->
        classDef.type == CUSTOM_REQUEST && method.name == "checkSHAKey"
    },
)

internal val signingCertificateVerifierFingerprint = Fingerprint(
    returnType = "[Ljava/lang/Object;",
    accessFlags = listOf(AccessFlags.PUBLIC, AccessFlags.STATIC),
    parameters = listOf(
        "Landroid/content/Context;",
        "[Ljava/lang/String;",
        "I",
        "J",
        "I",
    ),
)
