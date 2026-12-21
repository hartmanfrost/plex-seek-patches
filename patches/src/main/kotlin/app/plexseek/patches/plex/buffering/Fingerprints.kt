package app.plexseek.patches.plex.buffering

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.literal
import app.morphe.patcher.methodCall
import app.morphe.patcher.string
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.WideLiteralInstruction
import com.android.tools.smali.dexlib2.iface.reference.MethodReference

/**
 * `LoadControl.shouldContinueLoading(Parameters)` of Plex's own load controls.
 *
 * Plex ships two of them with the same shape: one for the legacy player (`tv.plex.video`)
 * and one for the "next" player (`tv.plex.video.next`). Both log this line, and nothing
 * else in the app does, so the fingerprint is matched with `matchAll()` and every match
 * identifies one load control class.
 */
internal object PlexLoadControlShouldContinueLoadingFingerprint : Fingerprint(
    returnType = "Z",
    // The obfuscated media3 `LoadControl.Parameters`.
    parameters = listOf("L"),
    filters = listOf(
        string("[LoadControl] Target buffer size reached with less than 500ms of buffered media.")
    )
)

/**
 * media3's `PLAYBACK_BUFFER_EMPTY_THRESHOLD_US`: below this much buffered media,
 * ExoPlayerImplInternal drops the back buffer when the load control refuses to load.
 */
internal const val STOCK_BACK_BUFFER_ESCAPE_US = 500_000L

private val LONG_LITERAL_OPCODES = listOf(Opcode.CONST_WIDE_16, Opcode.CONST_WIDE_32, Opcode.CONST_WIDE)

private val INTERFACE_CALL_OPCODES = listOf(Opcode.INVOKE_INTERFACE, Opcode.INVOKE_INTERFACE_RANGE)

/**
 * ExoPlayerImplInternal's continue-loading check (media3 1.x `shouldContinueLoading()`, which R8
 * inlined into its caller in Plex 2026.24.1):
 *
 * ```java
 * boolean shouldContinueLoading = loadControl.shouldContinueLoading(loadParameters);
 * MediaPeriodHolder playingPeriodHolder = queue.getPlayingPeriod();
 * if (!shouldContinueLoading
 *     && playingPeriodHolder.prepared
 *     && bufferedDurationUs < PLAYBACK_BUFFER_EMPTY_THRESHOLD_US     // 500_000, a long
 *     && (backBufferDurationUs > 0 || retainBackBufferFromKeyframe)) {
 *   playingPeriodHolder.mediaPeriod.discardBuffer(playbackInfo.positionUs, false);
 *   shouldContinueLoading = loadControl.shouldContinueLoading(loadParameters);
 * }
 * ```
 *
 * Matched by its shape only: the only method that calls [shouldContinueLoading] (the method of the
 * LoadControl interface, as ExoPlayer calls it) exactly twice and loads [STOCK_BACK_BUFFER_ESCAPE_US]
 * as a long exactly once, in between. The literal is the second instruction match.
 */
internal fun backBufferEscapeFingerprint(shouldContinueLoading: MethodReference) = Fingerprint(
    filters = listOf(
        shouldContinueLoadingCall(shouldContinueLoading),
        literal(STOCK_BACK_BUFFER_ESCAPE_US, LONG_LITERAL_OPCODES),
        shouldContinueLoadingCall(shouldContinueLoading),
    ),
    custom = { method, _ ->
        val instructions = method.implementation?.instructions?.toList().orEmpty()
        instructions.count { it.isCallTo(shouldContinueLoading) } == 2 &&
            instructions.count { it.isWideLiteral(STOCK_BACK_BUFFER_ESCAPE_US) } == 1
    }
)

private fun shouldContinueLoadingCall(reference: MethodReference) = methodCall(
    definingClass = reference.definingClass,
    name = reference.name,
    parameters = reference.parameterTypes.map(CharSequence::toString),
    returnType = reference.returnType,
    opcodes = INTERFACE_CALL_OPCODES,
)

private fun Instruction.isCallTo(reference: MethodReference): Boolean {
    if (opcode !in INTERFACE_CALL_OPCODES) return false
    val called = (this as ReferenceInstruction).reference as? MethodReference ?: return false
    return called.definingClass == reference.definingClass && called.name == reference.name &&
        called.returnType == reference.returnType &&
        called.parameterTypes.map(CharSequence::toString) == reference.parameterTypes.map(CharSequence::toString)
}

private fun Instruction.isWideLiteral(value: Long) =
    opcode in LONG_LITERAL_OPCODES && (this as WideLiteralInstruction).wideLiteral == value

/**
 * The media source factory of the "next" player, where the tier of the native demuxer cache
 * is chosen from the memory class of the device and stored in the cache configuration.
 */
internal object DemuxCacheTierFingerprint : Fingerprint(
    filters = listOf(
        string("[DemuxCache] Tier ")
    )
)

/** Size of the buffer that carries network data from Java into the native demuxer, in bytes. */
internal const val STOCK_IO_CHUNK_BYTES = 0x2000

/**
 * Constructors and read loops of the JNI binding classes that allocate or clamp to the
 * transfer buffer. The class names are kept by R8 because native code registers on them.
 */
internal object IoChunkBindingFingerprint : Fingerprint(
    filters = listOf(
        literal(STOCK_IO_CHUNK_BYTES)
    ),
    custom = { _, classDef ->
        classDef.type.endsWith("/ffmpeg/bindings/DemuxerBinding;") ||
            classDef.type.endsWith("/ffmpeg/bindings/DemuxerSourceBinding;")
    }
)

/**
 * `Extractor.read()` of the "next" player's FFmpeg extractor: asks native code how many bytes
 * it wants, clamps that to the transfer buffer and reads them from the data source.
 */
internal object IoChunkExtractorReadFingerprint : Fingerprint(
    filters = listOf(
        methodCall(name = "requiredSize", returnType = "I"),
        literal(STOCK_IO_CHUNK_BYTES)
    ),
    custom = { _, classDef ->
        !classDef.type.contains("/ffmpeg/bindings/")
    }
)
