package app.plexseek.patches.plex.buffering

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod.Companion.toMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.HiddenApiRestriction
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.Annotation
import com.android.tools.smali.dexlib2.iface.ClassDef
import com.android.tools.smali.dexlib2.iface.Method
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ThreeRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference
import com.android.tools.smali.dexlib2.immutable.ImmutableMethod
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodImplementation
import com.android.tools.smali.dexlib2.immutable.ImmutableMethodParameter
import java.util.logging.Logger

private const val EXTENSION_CLASS = "Lapp/plexseek/extension/PlexBuffers;"

/** The method the patch adds to the sample queue. */
private const val QUEUE_HOOK_NAME = "plexseekBackBufferDiscardUs"

private val logger = Logger.getLogger("BackBufferByteLimit")

/**
 * media3's `SampleQueue.discardTo(long timeUs, boolean toKeyframe, boolean stopAtReadPosition)`:
 *
 * ```java
 * public final void discardTo(long timeUs, boolean toKeyframe, boolean stopAtReadPosition) {
 *   sampleDataQueue.discardDownstreamTo(discardSampleMetadataTo(timeUs, toKeyframe, stopAtReadPosition));
 * }
 * private synchronized long discardSampleMetadataTo(long timeUs, boolean toKeyframe, boolean stopAtReadPosition) {
 *   if (length == 0 || timeUs < timesUs[relativeFirstIndex]) return C.INDEX_UNSET;
 *   int searchLength = stopAtReadPosition && readPosition != length ? readPosition + 1 : length;
 *   int discardCount = findSampleBefore(relativeFirstIndex, searchLength, timeUs, toKeyframe);
 *   if (discardCount == -1) return C.INDEX_UNSET;
 *   return discardSamples(discardCount);
 * }
 * ```
 *
 * R8 inlined the synchronized part into `discardTo` (a `monitor-enter` on the queue) and kept
 * `findSampleBefore` as a `(long, int, int, boolean) -> int` and `discardSamples` as an
 * `(int) -> long` method of the queue's own class. Nothing else in media3 has that shape.
 */
internal object SampleQueueDiscardToFingerprint : Fingerprint(
    returnType = "V",
    parameters = listOf("J", "Z", "Z"),
    custom = { method, classDef ->
        val instructions = method.implementation?.instructions?.toList().orEmpty()
        instructions.any { it.opcode == Opcode.MONITOR_ENTER } &&
            instructions.count { it.isCallOn(classDef.type, listOf("J", "I", "I", "Z"), "I") } == 1 &&
            instructions.count { it.isCallOn(classDef.type, listOf("I"), "J") } == 1
    }
)

/** The fields of the sample queue's table of queued samples, a ring of `capacity` entries. */
private class SampleTable(
    val timesUs: FieldReference,
    val offsets: FieldReference,
    val sizes: FieldReference,
    val flags: FieldReference,
    val capacity: FieldReference,
    val relativeFirstIndex: FieldReference,
    val length: FieldReference,
)

/**
 * Keeps no more bytes behind the playback position than ahead of it, in every sample queue.
 *
 * ExoPlayer drops played samples by time only, with the back buffer the load control gave when
 * the player was built. Plex's load control counts those bytes against its target and, once the
 * target is reached, waits until the allocated bytes fall to 0.75 of it. A busy scene behind the
 * position, a long GOP, or a target cut after a memory warning can make the played bytes alone
 * reach that point, and then loading stops while the forward buffer runs dry.
 *
 * Two hooks, both in media3 code:
 * - ExoPlayerImplInternal's discard of the playback tick (`doSomeWork`, every 10 ms while playing)
 *   tells the extension which back buffer it discards with, just before the call, and that the call
 *   is over, just after it. The discards after a seek and in the escape are left alone.
 * - SampleQueue.discardTo asks the extension, with the queue's lock held, which time to discard to,
 *   and whether to keep the keyframe alignment. The extension reads the queue's own sample table
 *   (times, byte offsets, sizes, flags), so the rule is exact in bytes and needs no counting on the
 *   loading thread.
 *
 * @param playerType ExoPlayerImplInternal's class.
 * @param getBackBufferDurationUs The LoadControl interface method its constructor asks.
 */
internal fun limitBackBufferByBytes(playerType: String, getBackBufferDurationUs: MethodReference) {
    hookPlaybackDiscard(mutableClassDefBy(playerType), getBackBufferDurationUs)
    hookSampleQueueDiscard()
}

/**
 * Brackets `mediaPeriod.discardBuffer(playbackInfo.positionUs - backBufferDurationUs, retain)` in
 * doSomeWork with beginBackBufferDiscard(discardUs, backBufferDurationUs) and endBackBufferDiscard().
 * doSomeWork has no try block of its own; if an exception skips the end, the extension still only
 * applies the rule to discards to exactly that discardUs, and the next tick's begin replaces it.
 *
 * The field is the one the constructor stores the result of [getBackBufferDurationUs] in. The site
 * is the only read of it in the method that opens the trace section "doSomeWork" that is subtracted
 * from a value and passed on, as the first argument, to a `(long, boolean) -> void` call.
 */
private fun hookPlaybackDiscard(player: MutableClass, getBackBufferDurationUs: MethodReference) {
    val backBufferField = player.backBufferField(getBackBufferDurationUs)

    data class Site(
        val method: MutableMethod,
        val subtractIndex: Int,
        val callIndex: Int,
        val backBufferRegister: Int,
        val differenceRegister: Int,
    )

    val sites = player.methods.filter { it.opensTraceSection("doSomeWork") }.flatMap { method ->
        val instructions = method.implementation!!.instructions.toList()
        instructions.indices.mapNotNull { readIndex ->
            val read = instructions[readIndex]
            if (read.opcode != Opcode.IGET_WIDE || !read.references(backBufferField)) return@mapNotNull null
            val backBuffer = (read as TwoRegisterInstruction).registerA

            val subtractIndex = (readIndex + 1..minOf(readIndex + 3, instructions.lastIndex)).firstOrNull {
                instructions[it].subtrahendRegister() == backBuffer
            } ?: return@mapNotNull null
            val difference = (instructions[subtractIndex] as OneRegisterInstruction).registerA

            val callIndex = (subtractIndex + 1..minOf(subtractIndex + 3, instructions.lastIndex)).firstOrNull {
                instructions[it].isDiscardBufferCall(difference)
            } ?: return@mapNotNull null
            Site(method, subtractIndex, callIndex, backBuffer, difference)
        }
    }

    val site = sites.singleOrNull() ?: throw PatchException(
        "${player.type}: expected one doSomeWork discard with the back buffer of $backBufferField, found ${sites.size}"
    )

    // begin(discardUs, backBufferUs) right after the subtraction, while both values are in their
    // registers: the difference is the time the queues are asked to discard to.
    val difference = site.differenceRegister
    val backBuffer = site.backBufferRegister
    if (difference == backBuffer || difference == backBuffer + 1 || difference + 1 == backBuffer) {
        throw PatchException("${player.type}->${site.method.name}: the discard time overwrites the back buffer register")
    }
    val beginArguments = when {
        backBuffer == difference + 2 -> "invoke-static/range { v$difference .. v${backBuffer + 1} }"
        maxOf(difference, backBuffer) + 1 < 16 ->
            "invoke-static { v$difference, v${difference + 1}, v$backBuffer, v${backBuffer + 1} }"
        else -> throw PatchException("${player.type}->${site.method.name}: discard registers out of reach")
    }

    // The later index first, so the earlier one stays valid. Nothing jumps into this sequence.
    site.method.addInstructions(
        site.callIndex + 1,
        "invoke-static { }, $EXTENSION_CLASS->endBackBufferDiscard()V"
    )
    site.method.addInstructions(
        site.subtractIndex + 1,
        "$beginArguments, $EXTENSION_CLASS->beginBackBufferDiscard(JJ)V"
    )
    logger.info("${player.type}->${site.method.name}: playback discard bracketed ($backBufferField)")
}

/**
 * Lets SampleQueue.discardTo replace its time and keyframe arguments with the extension's, right
 * after it took its lock and read the queue length, inside the range whose catch-all handler
 * releases the lock again.
 */
private fun hookSampleQueueDiscard() {
    val matches = SampleQueueDiscardToFingerprint.matchAllOrNull().orEmpty()
    val match = matches.singleOrNull() ?: throw PatchException(
        "Expected one SampleQueue.discardTo, found ${matches.size}" +
            matches.joinToString(prefix = ": ") { "${it.originalMethod.definingClass}->${it.originalMethod.name}" }
    )
    val queue = mutableClassDefBy(match.originalMethod.definingClass)
    val discardTo = queue.methods.single { it.sameSignature(match.originalMethod) }
    val table = queue.sampleTable(discardTo)

    val instructions = discardTo.implementation!!.instructions.toList()
    val lockIndex = instructions.indexOfFirst { it.opcode == Opcode.MONITOR_ENTER }
    val lengthReadIndex = (lockIndex + 1 until instructions.size).first { instructions[it].opcode == Opcode.IGET }
    val insertIndex = lengthReadIndex + 1
    if (!discardTo.coveredByCatchAll(lengthReadIndex) || !discardTo.coveredByCatchAll(insertIndex)) {
        throw PatchException("${queue.type}->${discardTo.name}: the length read is not guarded by the lock's handler")
    }

    // A helper with registers of its own reads the table, so discardTo needs no free register.
    val helper = ImmutableMethod(
        queue.type,
        QUEUE_HOOK_NAME,
        listOf(ImmutableMethodParameter("J", null, null)),
        "J",
        AccessFlags.PRIVATE.value or AccessFlags.FINAL.value,
        emptySet<Annotation>(),
        emptySet<HiddenApiRestriction>(),
        // v0 to v8, then this and the long.
        ImmutableMethodImplementation(12, emptyList<Instruction>(), null, null),
    ).toMutable()
    helper.addInstructions(
        0,
        """
            move-wide v0, p1
            iget-object v2, p0, ${table.timesUs}
            iget-object v3, p0, ${table.offsets}
            iget-object v4, p0, ${table.sizes}
            iget-object v5, p0, ${table.flags}
            iget v6, p0, ${table.capacity}
            iget v7, p0, ${table.relativeFirstIndex}
            iget v8, p0, ${table.length}
            invoke-static/range { v0 .. v8 }, $EXTENSION_CLASS->backBufferDiscardUs(J[J[J[I[IIII)J
            move-result-wide v0
            return-wide v0
        """
    )
    if (queue.methods.any { it.name == QUEUE_HOOK_NAME } || !queue.methods.add(helper)) {
        throw PatchException("${queue.type}: could not add $QUEUE_HOOK_NAME")
    }

    // discardTo(timeUs, toKeyframe, stopAtReadPosition): p1/p2, p3, p4.
    discardTo.addInstructions(
        insertIndex,
        """
            invoke-direct/range { p0 .. p2 }, ${queue.type}->$QUEUE_HOOK_NAME(J)J
            move-result-wide p1
            invoke-static/range { p3 .. p3 }, $EXTENSION_CLASS->backBufferToKeyframe(Z)Z
            move-result p3
        """
    )
    logger.info("${queue.type}->${discardTo.name}: back buffer limited to the bytes ahead")
}

/** The long field the constructors store the result of [getter] in. */
private fun ClassDef.backBufferField(getter: MethodReference): FieldReference {
    val fields = methods.filter { it.name == "<init>" }.flatMap { constructor ->
        val instructions = constructor.implementation?.instructions?.toList().orEmpty()
        instructions.indices.filter { instructions[it].isInterfaceCallTo(getter) }.mapNotNull { callIndex ->
            val result = instructions.getOrNull(callIndex + 1)
            if (result?.opcode != Opcode.MOVE_RESULT_WIDE) return@mapNotNull null
            val register = (result as OneRegisterInstruction).registerA
            instructions.drop(callIndex + 2).firstOrNull {
                it.opcode == Opcode.IPUT_WIDE && (it as TwoRegisterInstruction).registerA == register
            }?.let { (it as ReferenceInstruction).reference as FieldReference }
        }
    }.filter { it.definingClass == type }.distinctBy { it.toString() }

    return fields.singleOrNull()
        ?: throw PatchException("$type: field holding ${getter.name}() not found (candidates: $fields)")
}

/**
 * The sample table, from the methods discardTo calls: findSampleBefore reads times, flags and the
 * capacity, discardSamples reads offsets and sizes. In discardTo itself the queue length is the
 * first field read under the lock, and the relative first index is the index of its times read.
 */
private fun MutableClass.sampleTable(discardTo: Method): SampleTable {
    val discardInstructions = discardTo.implementation!!.instructions.toList()
    fun calledMethod(parameters: List<String>, returnType: String): Method {
        val reference = discardInstructions.single { it.isCallOn(type, parameters, returnType) }
            .let { (it as ReferenceInstruction).reference as MethodReference }
        return methods.single { it.sameSignature(reference) }
    }
    val findSampleBefore = calledMethod(listOf("J", "I", "I", "Z"), "I")
    val discardSamples = calledMethod(listOf("I"), "J")

    fun Method.singleFieldRead(opcode: Opcode, fieldType: String): FieldReference {
        val read = implementation!!.instructions.filter { it.opcode == opcode }
            .map { (it as ReferenceInstruction).reference as FieldReference }
            .filter { it.definingClass == type && it.type == fieldType }
            .distinctBy { it.toString() }
        return read.singleOrNull()
            ?: throw PatchException("$type->$name: expected one $fieldType field read, found ${read.map { it.name }}")
    }

    val timesUs = findSampleBefore.singleFieldRead(Opcode.IGET_OBJECT, "[J")
    val flags = findSampleBefore.singleFieldRead(Opcode.IGET_OBJECT, "[I")
    val capacity = findSampleBefore.singleFieldRead(Opcode.IGET, "I")
    val offsets = discardSamples.singleFieldRead(Opcode.IGET_OBJECT, "[J")
    val sizes = discardSamples.singleFieldRead(Opcode.IGET_OBJECT, "[I")

    val lockIndex = discardInstructions.indexOfFirst { it.opcode == Opcode.MONITOR_ENTER }
    val length = discardInstructions.drop(lockIndex + 1).first { it.opcode == Opcode.IGET }
        .let { (it as ReferenceInstruction).reference as FieldReference }

    // aget-wide vX, vTimes, vIndex: vIndex was last loaded from the relative first index field.
    val timesRead = discardInstructions.indices.first { index ->
        val instruction = discardInstructions[index]
        instruction.opcode == Opcode.AGET_WIDE && (0 until index).reversed().map { discardInstructions[it] }
            .firstOrNull { it.writesRegister((instruction as ThreeRegisterInstruction).registerB) }
            ?.references(timesUs) == true
    }
    val indexRegister = (discardInstructions[timesRead] as ThreeRegisterInstruction).registerC
    val relativeFirstIndex = (0 until timesRead).reversed().map { discardInstructions[it] }
        .first { it.writesRegister(indexRegister) }
        .takeIf { it.opcode == Opcode.IGET }
        ?.let { (it as ReferenceInstruction).reference as FieldReference }
        ?: throw PatchException("$type->${discardTo.name}: the relative first index is not a field read")

    val all = listOf(timesUs, offsets, sizes, flags, capacity, relativeFirstIndex, length).map { it.toString() }
    if (all.distinct().size != all.size || timesUs.toString() == offsets.toString()) {
        throw PatchException("$type: the sample table fields are not distinct: $all")
    }
    return SampleTable(timesUs, offsets, sizes, flags, capacity, relativeFirstIndex, length)
}

private fun Method.opensTraceSection(name: String): Boolean {
    val instructions = implementation?.instructions?.toList() ?: return false
    return instructions.withIndex().any { (index, instruction) ->
        instruction.opcode == Opcode.CONST_STRING &&
            ((instruction as ReferenceInstruction).reference as StringReference).string == name &&
            instructions.drop(index + 1).take(2).any {
                val called = (it as? ReferenceInstruction)?.reference as? MethodReference
                called?.definingClass == "Landroid/os/Trace;" && called.name == "beginSection"
            }
    }
}

private fun Method.sameSignature(other: MethodReference): Boolean =
    name == other.name && returnType == other.returnType &&
        parameterTypes.map(CharSequence::toString) == other.parameterTypes.map(CharSequence::toString)

/** True when a try block with a catch-all handler covers the instruction at [index]. */
private fun Method.coveredByCatchAll(index: Int): Boolean {
    val implementation = implementation ?: return false
    val address = implementation.instructions.take(index).sumOf { it.codeUnits }
    return implementation.tryBlocks.any { tryBlock ->
        address >= tryBlock.startCodeAddress && address < tryBlock.startCodeAddress + tryBlock.codeUnitCount &&
            tryBlock.exceptionHandlers.any { it.exceptionType == null }
    }
}

private fun Instruction.references(field: FieldReference): Boolean =
    ((this as? ReferenceInstruction)?.reference as? FieldReference)?.toString() == field.toString()

/** The register subtracted by a `sub-long` (vA = vB - vC) or `sub-long/2addr` (vA -= vB). */
private fun Instruction.subtrahendRegister(): Int? = when (opcode) {
    Opcode.SUB_LONG -> (this as ThreeRegisterInstruction).registerC
    Opcode.SUB_LONG_2ADDR -> (this as TwoRegisterInstruction).registerB
    else -> null
}

/** A call of a `(long, boolean) -> void` method whose long argument is in [register]. */
private fun Instruction.isDiscardBufferCall(register: Int): Boolean {
    val called = (this as? ReferenceInstruction)?.reference as? MethodReference ?: return false
    if (called.returnType != "V" || called.parameterTypes.map(CharSequence::toString) != listOf("J", "Z")) return false
    return when (this) {
        is FiveRegisterInstruction -> opcode != Opcode.INVOKE_STATIC && registerD == register
        is RegisterRangeInstruction -> opcode != Opcode.INVOKE_STATIC_RANGE && startRegister + 1 == register
        else -> false
    }
}

private fun Instruction.isInterfaceCallTo(reference: MethodReference): Boolean {
    if (opcode != Opcode.INVOKE_INTERFACE && opcode != Opcode.INVOKE_INTERFACE_RANGE) return false
    val called = (this as ReferenceInstruction).reference as? MethodReference ?: return false
    return called.definingClass == reference.definingClass && called.name == reference.name &&
        called.returnType == reference.returnType &&
        called.parameterTypes.map(CharSequence::toString) == reference.parameterTypes.map(CharSequence::toString)
}

private fun Instruction.isCallOn(type: String, parameters: List<String>, returnType: String): Boolean {
    if (opcode != Opcode.INVOKE_VIRTUAL && opcode != Opcode.INVOKE_VIRTUAL_RANGE &&
        opcode != Opcode.INVOKE_DIRECT && opcode != Opcode.INVOKE_DIRECT_RANGE
    ) return false
    val called = (this as ReferenceInstruction).reference as? MethodReference ?: return false
    return called.definingClass == type && called.returnType == returnType &&
        called.parameterTypes.map(CharSequence::toString) == parameters
}

/** True for the instructions that set [register] (or its pair's low half) as their destination. */
private fun Instruction.writesRegister(register: Int): Boolean {
    if (this !is OneRegisterInstruction) return false
    if (registerA != register) return false
    return when (opcode) {
        Opcode.IGET, Opcode.IGET_OBJECT, Opcode.IGET_WIDE, Opcode.MOVE, Opcode.MOVE_FROM16, Opcode.MOVE_16,
        Opcode.MOVE_OBJECT, Opcode.MOVE_OBJECT_FROM16, Opcode.MOVE_RESULT, Opcode.MOVE_RESULT_OBJECT,
        Opcode.CONST_4, Opcode.CONST_16, Opcode.CONST, Opcode.SGET, Opcode.SGET_OBJECT, Opcode.AGET,
        Opcode.AGET_OBJECT, Opcode.ADD_INT_LIT8, Opcode.ADD_INT_LIT16 -> true
        else -> false
    }
}
