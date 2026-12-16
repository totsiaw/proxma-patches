package patches.uptcl

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.bytecodePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.TypeReference

/*
 * UPTCL ("My Ufone") — claim capture (DIAGNOSTIC / security-testing build).
 *
 * This patch is run by the feature requester on their OWN Ufone account to observe the Daily
 * Rewards claim flow when they tap "Claim" manually, so the real auto-claim can be built from
 * the observed shape. Because a third party reads this logcat live, NO secret or PII value is ever
 * emitted. Every inserted `Log.d` prints only:
 *   - fixed structural marker strings,
 *   - field / header / JSON KEY names,
 *   - booleans (present / empty),
 *   - the VerifyResponse enum constant name (an enum result, not a value),
 *   - the decrypted endpoint PATH (structural, no query values).
 * It never prints the token, msisdn, subToken, segment ids, names, balances, OTP, fcmID, header
 * values, or any request/response body value.
 *
 * All insertions reuse registers that are dead at the insertion point (immediately overwritten by
 * the original method body, or verified unread afterwards), so no register is clobbered.
 */

private const val TAG = "PROXMA_UPTCL"
private const val LOG_D =
    "invoke-static { %s, %s }, Landroid/util/Log;->d(Ljava/lang/String;Ljava/lang/String;)I"

@Suppress("unused")
val claimCapturePatch = bytecodePatch(
    name = "UPTCL claim capture (diagnostic)",
    description = "Diagnostic/security-testing build: logs the daily-reward claim flow to logcat " +
        "(tag PROXMA_UPTCL) when Claim is tapped. Logs only structural markers, field/key names, " +
        "present/empty booleans, the response-verify result, and the decrypted endpoint path. All " +
        "secrets and PII (token, msisdn, names, header/body values) are masked at the source.",
    default = false,
) {
    compatibleWith(COMPATIBILITY_UPTCL)

    execute {
        // -----------------------------------------------------------------------------------------
        // #1 CLAIM FIRED (PRIMARY, fatal if missing) — entry of the claim launcher.
        // DailyRewardsViewModel.<launcher>()V. At index 0 v0/v1 are free (the original body
        // re-initialises them with new-instance/const immediately after).
        // -----------------------------------------------------------------------------------------
        dailyRewardClaimLauncherFingerprint.method.addInstructions(
            0,
            """
                const-string v0, "$TAG"
                const-string v1, "claim: launcher fired"
                ${LOG_D.format("v0", "v1")}
            """,
        )

        // -----------------------------------------------------------------------------------------
        // #2 TOKEN PRESENT boolean — CustomRequest.addEncryptedHeader() (built for every signed
        // request, so this fires for the claim too). The token is read through the public accessor
        // RequestInterceptorKt.getToken() and only a present/empty BOOLEAN is logged; the value is
        // never touched. At index 0 v0/v1 are free (re-initialised by the original body).
        // -----------------------------------------------------------------------------------------
        addEncryptedHeaderFingerprint.methodOrNull?.addInstructionsWithLabels(
            0,
            """
                invoke-static {}, $REQUEST_INTERCEPTOR_KT->getToken()Ljava/lang/String;
                move-result-object v0
                invoke-static {v0}, Landroid/text/TextUtils;->isEmpty(Ljava/lang/CharSequence;)Z
                move-result v0
                const-string v1, "$TAG"
                if-eqz v0, :proxma_tok_present
                const-string v0, "token present: false (empty/unset)"
                goto :proxma_tok_log
                :proxma_tok_present
                const-string v0, "token present: true"
                :proxma_tok_log
                ${LOG_D.format("v1", "v0")}
            """,
        )

        // -----------------------------------------------------------------------------------------
        // #3 CLAIM REQUEST STRUCTURE — DailyRewardsViewModel$3.invokeSuspend, right before the
        // ClaimRewardRequestModel(7 x String) is constructed. The 7 args are in v6..v12:
        //   v6=value  v7=apId  v8=day  v9=dayIdentifier  v10=status  v11=selectableYear  v12=price
        // Only a per-field present/empty BOOLEAN (keyed by field NAME) is logged — no value. v1/v2
        // are dead here (v1 is overwritten by the following new-instance; v2 is unread afterwards).
        // -----------------------------------------------------------------------------------------
        claimRequestLambdaFingerprint.methodOrNull?.let { method ->
            val modelIndex = method.instructions.indexOfFirst { insn ->
                insn.opcode == Opcode.NEW_INSTANCE &&
                    ((insn as? ReferenceInstruction)?.reference as? TypeReference)?.type ==
                    CLAIM_REWARD_REQUEST_MODEL
            }
            if (modelIndex >= 0) {
                val fields = listOf(
                    "v6" to "value",
                    "v7" to "apId",
                    "v8" to "day",
                    "v9" to "dayIdentifier",
                    "v10" to "status",
                    "v11" to "selectableYear",
                    "v12" to "price",
                )
                val smali = buildString {
                    appendLine("const-string v1, \"$TAG\"")
                    fields.forEachIndexed { i, (reg, name) ->
                        appendLine("invoke-static {$reg}, Landroid/text/TextUtils;->isEmpty(Ljava/lang/CharSequence;)Z")
                        appendLine("move-result v2")
                        appendLine("if-eqz v2, :proxma_f${i}_present")
                        appendLine("const-string v2, \"claim field[$name] set=false\"")
                        appendLine("goto :proxma_f${i}_log")
                        appendLine(":proxma_f${i}_present")
                        appendLine("const-string v2, \"claim field[$name] set=true\"")
                        appendLine(":proxma_f${i}_log")
                        appendLine(LOG_D.format("v1", "v2"))
                    }
                }
                method.addInstructionsWithLabels(modelIndex, smali)
            }
        }

        // -----------------------------------------------------------------------------------------
        // #4 ENDPOINT (structural) — DailyRewardRepoImpl.<claim>(ClaimRewardRequestModel, Cont).
        // The endpoint path is decrypted at runtime into a String and interned; the interned result
        // lands in a register via `move-result-object` after `String.intern()`. The path itself is
        // structural (no query values), so it is logged as-is.
        //
        // `invoke-static` (smali 35c) can only address v0..v15, so the two Log.d calls must use LOW
        // registers. Immediately after the `move-result-object` insertion point the original body
        // re-initialises v6/v8/v9 with consts (`const-string v6, ""`, `const/4 v8, 0x0`,
        // `const/4 v9, 0x0`) before they are read by the following `DailyRewardRepoImpl$1`
        // constructor, so v6/v8/v9 are safe dead scratch here: v6 holds the tag, v8 the marker, and
        // v9 receives a copy of the interned path via `move-object/from16` (which accepts a src of
        // any width, so this is correct even if the interned path lands in a high register). The
        // path register itself is only READ (never written), so the live value the constructor
        // consumes is preserved.
        // -----------------------------------------------------------------------------------------
        dailyRewardRepoClaimFingerprint.methodOrNull?.let { method ->
            val insns = method.instructions.toList()
            val internIndex = insns.indexOfFirst { insn ->
                val reference = (insn as? ReferenceInstruction)?.reference as? MethodReference
                reference?.definingClass == "Ljava/lang/String;" && reference.name == "intern"
            }
            if (internIndex >= 0 && internIndex + 1 < insns.size) {
                val moveIndex = internIndex + 1
                val move = insns[moveIndex]
                if (move.opcode == Opcode.MOVE_RESULT_OBJECT) {
                    val pathReg = "v${(move as OneRegisterInstruction).registerA}"
                    method.addInstructions(
                        moveIndex + 1,
                        """
                            const-string v6, "$TAG"
                            const-string v8, "claim endpoint (decrypted path):"
                            ${LOG_D.format("v6", "v8")}
                            move-object/from16 v9, $pathReg
                            ${LOG_D.format("v6", "v9")}
                        """,
                    )
                }
            }
        }

        // -----------------------------------------------------------------------------------------
        // #5 RESPONSE RESULT — CustomRequest.checkSHAKey(...)VerifyResponse. Logs a structural entry
        // marker, then the VerifyResponse enum constant name at each return site (Verified /
        // NotVerified / ResponseIsEmpty — an enum RESULT, not a body value). Response body values
        // and the signature strings are never read. HTTP status is not available at this call site.
        // Return sites are patched high-to-low; the entry marker is added last (lowest index).
        // At each return, v0/v1 are dead (the method is returning). At entry, v0/v1 are free.
        // -----------------------------------------------------------------------------------------
        checkShaKeyFingerprint.methodOrNull?.let { method ->
            val returnIndices = method.instructions.withIndex()
                .filter { it.value.opcode == Opcode.RETURN_OBJECT }
                .map { it.index }

            returnIndices.sortedDescending().forEach { index ->
                val reg = "v${method.getInstruction<OneRegisterInstruction>(index).registerA}"
                method.addInstructions(
                    index,
                    """
                        invoke-virtual {$reg}, Ljava/lang/Enum;->name()Ljava/lang/String;
                        move-result-object v0
                        const-string v1, "$TAG"
                        ${LOG_D.format("v1", "v0")}
                    """,
                )
            }

            method.addInstructions(
                0,
                """
                    const-string v0, "$TAG"
                    const-string v1, "checkSHAKey: verifying response (result below; keys responseConfig/responseString)"
                    ${LOG_D.format("v0", "v1")}
                """,
            )
        }
    }
}
