package app.plexseek.patches.plex.logging

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.methodCall
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.patch
import app.morphe.patcher.util.addInstructionsAtControlFlowLabel
import app.plexseek.patches.shared.Constants.COMPATIBILITY_PLEX
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import java.util.logging.Logger

private const val EXTENSION_CLASS = "Lapp/plexseek/extension/PlexLog;"

// Names kept by R8 (NativeLog declares native methods, which are bound by class and method name).
private const val LOG_KT = "Lcom/margelo/nitro/plexlogging/LogKt;"
private const val NATIVE_LOG = "Lcom/margelo/nitro/plexlogging/NativeLog;"
private const val WRITE = "write"
private val WRITE_PARAMETERS = listOf("I", "Ljava/lang/String;")

/** The function of each level of Plex's Java log, in [LOG_KT]. */
private val LEVEL_FUNCTIONS = listOf("logDebug", "logInfo", "logWarn", "logError")

private val STATIC_CALL_OPCODES = listOf(Opcode.INVOKE_STATIC, Opcode.INVOKE_STATIC_RANGE)

private val logger = Logger.getLogger("PlayerLogToLogcatPatch")

/**
 * Every method that calls the native `NativeLog.write(int level, String message)`.
 *
 * Plex's Kotlin code logs with `LogKt.logDebug/logInfo/logWarn(message)` and
 * `logError(message, throwable)`, and each of them ends in that call (Plex 2026.24.1):
 *
 * ```kotlin
 * fun logInfo(message: String) = NativeLog.write(INFO, message)                // 2
 * fun logError(message: String, t: Throwable?) =
 *     NativeLog.write(ERROR, if (t == null) message else message + "\n" + t.stackTraceToString().trimEnd())
 * ```
 *
 * Nothing else calls it, so a hook at these calls covers every level and every caller.
 */
private object NativeLogWriteCallFingerprint : Fingerprint(
    filters = listOf(
        methodCall(
            definingClass = NATIVE_LOG,
            name = WRITE,
            parameters = WRITE_PARAMETERS,
            returnType = "V",
            opcodes = STATIC_CALL_OPCODES,
        )
    )
)

@Suppress("unused")
val playerLogToLogcatPatch = patch(
    name = "Player log to logcat",
    description = "Copies the log lines of Plex's Java code, such as those of its players' load control and " +
        "read-ahead cache, to logcat with the tag PlexLog, with token values masked. Plex hands them only to " +
        "its native logger. For diagnosing playback problems; it logs a lot, so leave it off otherwise.",
    default = false
) {
    compatibleWith(COMPATIBILITY_PLEX)

    extendWith("extensions/plexseek.mpe")

    execute {
        val matches = NativeLogWriteCallFingerprint.matchAllOrNull().orEmpty()

        // Each level function must be among them exactly once, or the shape of Plex's logging changed.
        LEVEL_FUNCTIONS.forEach { name ->
            val count = matches.count { it.originalMethod.definingClass == LOG_KT && it.originalMethod.name == name }
            if (count != 1) {
                throw PatchException("Expected one $LOG_KT->$name that calls $NATIVE_LOG->$WRITE, found $count")
            }
        }

        var hooked = 0
        matches.forEach { match ->
            val method = match.method
            val calls = method.implementation!!.instructions.withIndex()
                .filter { (_, instruction) -> instruction.isNativeLogWrite() }
                .map { it.index }

            // Later indices first, so earlier ones stay valid. The hook gets the same two registers,
            // the level and the message, and runs before the native call, even if that one fails.
            calls.sortedDescending().forEach { index ->
                val arguments = method.implementation!!.instructions.elementAt(index).callArguments()
                method.addInstructionsAtControlFlowLabel(
                    index,
                    "invoke-static$arguments, $EXTENSION_CLASS->write(ILjava/lang/String;)V"
                )
                hooked++
            }
        }
        logger.info("Hooked $hooked calls of $NATIVE_LOG->$WRITE in ${matches.size} methods")
    }
}

private fun Instruction.isNativeLogWrite(): Boolean {
    if (opcode !in STATIC_CALL_OPCODES) return false
    val reference = (this as ReferenceInstruction).reference as? MethodReference ?: return false
    return reference.definingClass == NATIVE_LOG && reference.name == WRITE && reference.returnType == "V" &&
        reference.parameterTypes.map(CharSequence::toString) == WRITE_PARAMETERS
}

/** The argument registers of a call, in smali: ` { v1, v2 }` or `/range { v20 .. v21 }`. */
private fun Instruction.callArguments(): String = when (this) {
    is FiveRegisterInstruction -> listOf(registerC, registerD, registerE, registerF, registerG)
        .take(registerCount).joinToString(prefix = " { ", postfix = " }") { "v$it" }
    is RegisterRangeInstruction -> "/range { v$startRegister .. v${startRegister + registerCount - 1} }"
    else -> throw PatchException("Unexpected form of the $NATIVE_LOG->$WRITE call: $opcode")
}
