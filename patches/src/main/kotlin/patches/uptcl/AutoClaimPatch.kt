package patches.uptcl

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import org.w3c.dom.Element

private const val ENTRY_POINT = "Lapp/proxma/uptcl/EntryPoint;"
private const val ACTIVITY = "Landroid/app/Activity;"

private const val JOB_SERVICE = "app.proxma.uptcl.ClaimJobService"
private const val CLAIM_SERVICE = "app.proxma.uptcl.ClaimService"
private const val CLAIM_ALARM = "app.proxma.uptcl.ClaimAlarm"
private const val BOOT_RECEIVER = "app.proxma.uptcl.BootReceiver"

private val claimJobServiceManifestPatch = resourcePatch {
    finalize {
        document("AndroidManifest.xml").use { doc ->
            val manifest = doc.documentElement
            val permissions = doc.getElementsByTagName("uses-permission")
            listOf(
                "android.permission.RECEIVE_BOOT_COMPLETED",
                // ClaimService (foreground, dataSync) started by the exact ClaimAlarm
                "android.permission.FOREGROUND_SERVICE",
                "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
                "android.permission.SCHEDULE_EXACT_ALARM",
            ).forEach { permission ->
                if ((0 until permissions.length).none {
                        (permissions.item(it) as Element).getAttribute("android:name") == permission
                    }
                ) {
                    manifest.insertBefore(
                        doc.createElement("uses-permission").apply { setAttribute("android:name", permission) },
                        manifest.firstChild,
                    )
                }
            }

            val application = doc.getElementsByTagName("application").item(0) as Element
            application.appendChild(
                doc.createElement("service").apply {
                    setAttribute("android:name", JOB_SERVICE)
                    setAttribute("android:permission", "android.permission.BIND_JOB_SERVICE")
                    setAttribute("android:exported", "true")
                },
            )
            application.appendChild(
                doc.createElement("service").apply {
                    setAttribute("android:name", CLAIM_SERVICE)
                    setAttribute("android:foregroundServiceType", "dataSync")
                    setAttribute("android:exported", "false")
                },
            )
            application.appendChild(
                doc.createElement("receiver").apply {
                    setAttribute("android:name", CLAIM_ALARM)
                    setAttribute("android:exported", "false")
                },
            )
            application.appendChild(
                doc.createElement("receiver").apply {
                    setAttribute("android:name", BOOT_RECEIVER)
                    setAttribute("android:exported", "true")
                    appendChild(
                        doc.createElement("intent-filter").apply {
                            appendChild(
                                doc.createElement("action").apply {
                                    setAttribute("android:name", "android.intent.action.BOOT_COMPLETED")
                                },
                            )
                        },
                    )
                },
            )
        }
    }
}

@Suppress("unused")
val autoClaimPatch = bytecodePatch(
    name = "Auto-claim daily reward",
    description = "Claims the daily 7-day reward (free MBs) automatically through the app's own " +
        "network stack, so the request is signed and encrypted exactly like the app's. Runs at 00:05 PKT " +
        "and shortly after the app is opened, then checks again every 6 hours, retrying failures until late " +
        "evening. A short \"Claiming daily reward\" notification keeps the battery manager from cutting the " +
        "run off; allow \"Alarms & reminders\" for UPTCL so the 00:05 run is exact. A notification shows each " +
        "result. Swiping the app away from recents force-stops it and cancels the schedule until it is opened again.",
) {
    compatibleWith(COMPATIBILITY_UPTCL)
    extendWith("extensions/extension.mpe")
    dependsOn(claimJobServiceManifestPatch)

    execute {
        val onCreate = uptclUserActivityOnCreateFingerprint.method
        val instructions = onCreate.instructions.toList()

        val superCall = instructions.indexOfFirst { instruction ->
            if (instruction.opcode != Opcode.INVOKE_SUPER && instruction.opcode != Opcode.INVOKE_SUPER_RANGE) {
                return@indexOfFirst false
            }
            val reference = (instruction as? ReferenceInstruction)?.reference as? MethodReference
                ?: return@indexOfFirst false
            reference.name == "onCreate" &&
                reference.parameterTypes.size == 1 &&
                reference.parameterTypes.first().toString() == BUNDLE
        }
        if (superCall < 0) {
            throw PatchException(
                "UserActivity.onCreate has no invoke-super onCreate(Bundle) to anchor the scheduler on",
            )
        }

        onCreate.addInstructions(
            superCall + 1,
            "invoke-static/range {p0 .. p0}, $ENTRY_POINT->onActivityCreate($ACTIVITY)V",
        )
    }
}
