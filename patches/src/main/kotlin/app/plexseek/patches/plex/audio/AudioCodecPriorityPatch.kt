package app.plexseek.patches.plex.audio

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.Match
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.booleanOption
import app.morphe.patcher.patch.document
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceFile
import app.morphe.patcher.patch.stringOption
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.returnEarly
import app.plexseek.patches.shared.Constants.COMPATIBILITY_PLEX
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.FiveRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.Instruction
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction
import com.android.tools.smali.dexlib2.iface.instruction.RegisterRangeInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.MethodReference
import org.w3c.dom.Element
import java.io.DataInputStream
import java.io.IOException
import java.util.logging.Logger

private const val EXTENSION_CLASS = "Lapp/plexseek/extension/AudioCodecs;"
private const val REWRITE_URL = "$EXTENSION_CLASS->rewriteUrl(Ljava/lang/String;)Ljava/lang/String;"
private const val INIT = "$EXTENSION_CLASS->init(Landroid/content/Context;)V"
private const val AFTER_MAIN_BUNDLE =
    "$EXTENSION_CLASS->afterMainBundle(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/String;Z)V"

private const val EDITOR_ACTIVITY = "app.plexseek.extension.AudioCodecsActivity"
private const val EDITOR_SCHEME = "plexseek-audio"
private const val EDITOR_LABEL = "Audio codecs"
private const val LAUNCHER_LABEL = "Plex audio codecs"

// Class and method names kept by R8: React Native and Nitro call them by name.
private const val RN_NETWORKING_MODULE = "Lcom/facebook/react/modules/network/NetworkingModule;"
private const val NITRO_REQUEST = "Lcom/margelo/nitro/nitrofetch/NitroRequest;"
private const val NITRO_CRONET = "Lcom/margelo/nitro/nitrofetch/HybridNitroCronet;"

private const val BUNDLE = "assets/index.android.bundle"

// Hermes bytecode file header: magic (8 bytes, little endian), bytecode version (uint32),
// then the SHA-1 of the JavaScript source the bundle was compiled from.
private val HERMES_MAGIC = byteArrayOf(
    0xc6.toByte(), 0x1f, 0xbc.toByte(), 0x03, 0xc1.toByte(), 0x03, 0x19, 0x1f
)
private const val SOURCE_HASH_OFFSET = 12
private const val SOURCE_HASH_BYTES = 20

// The settings script, in the patches file and in the APK. The extension loads it by this name.
private const val SETTINGS_SCRIPT_RESOURCE = "plexseek/plexseek-audio-codecs.js"
private const val SETTINGS_SCRIPT_ASSET = "assets/plexseek-audio-codecs.js"

/**
 * Metro module ids the settings script uses. They are numbered when the bundle is built, so they
 * belong to one bundle, identified by the source hash in its Hermes header. "Use the new player by
 * default" changes bytecode only, which leaves that hash as it is.
 *
 * @param settingsGroups The module exporting `settingsGroups` (the `video-audio` group holds `passthrough`).
 * @param settingDefinitions The module whose `default` export maps setting keys to their definitions.
 * @param reactNative The `react-native` index module, for `Linking`.
 * @param overlay The module with `suppressOverlayClose()`, which Plex calls before it opens another app.
 */
private class BundleModules(
    val settingsGroups: Int,
    val settingDefinitions: Int,
    val reactNative: Int,
    val overlay: Int,
)

private val BUNDLE_MODULES = mapOf(
    // Plex 2026.24.1 (versionCode 971050679), Hermes bytecode version 99.
    "53e78a73290c8b5016f505f21fc71c5486e6ec6a" to BundleModules(
        settingsGroups = 4109,
        settingDefinitions = 4111,
        reactNative = 19,
        overlay = 3547,
    ),
)

// The codecs the editor knows, in their default order, and the ones the server can encode to.
// The extension parses the order the same way.
private val KNOWN_CODECS = listOf("ac3", "eac3", "aac", "mp3", "pcm", "dca", "truehd", "flac", "opus", "vorbis")
private val ENCODABLE_CODECS = setOf("ac3", "eac3", "aac", "mp3", "opus", "vorbis", "flac", "alac")
private val DEFAULT_CODEC_ORDER = KNOWN_CODECS.joinToString(",")

private val logger = Logger.getLogger("AudioCodecPriorityPatch")

/**
 * Checks a codec order and writes it in its normal form: every known codec once, lowercase, in the
 * given order, with the codecs it leaves out appended in the default order and switched on.
 *
 * @throws IllegalArgumentException If a codec is unknown, or no codec the server can encode to is on.
 */
private fun normalizeCodecOrder(order: String): String {
    val codecs = LinkedHashMap<String, Boolean>()
    order.split(',').map { it.trim() }.filter { it.isNotEmpty() }.forEach { token ->
        val on = !token.startsWith("-")
        val codec = token.removePrefix("-").trim().lowercase()
        require(codec in KNOWN_CODECS) {
            "unknown audio codec \"$codec\", known are ${KNOWN_CODECS.joinToString(", ")}"
        }
        // The first entry of a codec wins.
        if (codec !in codecs) codecs[codec] = on
    }
    KNOWN_CODECS.forEach { if (it !in codecs) codecs[it] = true }
    require(codecs.any { (codec, on) -> on && codec in ENCODABLE_CODECS }) {
        "at least one of ${KNOWN_CODECS.filter { it in ENCODABLE_CODECS }.joinToString(", ")} must be on"
    }
    return codecs.entries.joinToString(",") { (codec, on) -> if (on) codec else "-$codec" }
}

@Suppress("unused")
val audioCodecPriorityPatch = patch(
    name = "Audio codec priority",
    description = "Lets you choose which audio codecs Plex asks the server to transcode to, and in which " +
        "order, for example AC3 5.1 before AAC. The list is edited in Settings, below Passthrough, or from " +
        "the \"Plex audio codecs\" launcher entry, and it stays off until it is switched on there. While it " +
        "is off, requests are sent as they are, but the settings row and the launcher entry are still added.",
    default = true
) {
    compatibleWith(COMPATIBILITY_PLEX)

    extendWith("extensions/plexseek.mpe")

    val activeByDefault by booleanOption(
        key = "activeByDefault",
        default = false,
        title = "Use the codec list from the start",
        description = "Off: Plex behaves as before until the list is switched on in the editor. On: the " +
            "list is used from the first start, without opening the editor."
    )

    val defaultOrder by stringOption(
        key = "defaultOrder",
        default = DEFAULT_CODEC_ORDER,
        title = "Default codec order",
        description = "The list the editor starts with, most preferred first, separated by commas. A leading " +
            "\"-\" turns a codec off. Known codecs: ${KNOWN_CODECS.joinToString(", ")}; codecs left out are " +
            "appended switched on. At least one of " +
            "${KNOWN_CODECS.filter { it in ENCODABLE_CODECS }.joinToString(", ")} must be on. Only codecs " +
            "Plex itself offers for the device are ever sent, so a codec switched on here is never added.",
        validator = { it == null || runCatching { normalizeCodecOrder(it) }.isSuccess }
    )

    val settingsRow by booleanOption(
        key = "settingsRow",
        default = true,
        title = "Entry in Plex settings",
        description = "Adds an \"Audio codecs\" row below Passthrough in Plex's audio settings, which opens " +
            "the editor. It is a small script run after Plex's own; if Plex stops within 30 seconds of " +
            "loading it on two starts in a row, it is no longer loaded until it is switched on again in the " +
            "editor. Only for builds whose script modules are known (2026.24.1)."
    )

    val launcherEntry by booleanOption(
        key = "launcherEntry",
        default = true,
        title = "Launcher entry",
        description = "Adds \"$LAUNCHER_LABEL\" to the home screen, which opens the editor. It shows " +
            "Plex's banner, so only its name tells it apart."
    )

    execute {
        fun extensionOption(name: String, returnType: String) = Fingerprint(
            definingClass = EXTENSION_CLASS,
            name = name,
            returnType = returnType,
        ).method

        val order = try {
            normalizeCodecOrder(defaultOrder ?: DEFAULT_CODEC_ORDER)
        } catch (e: IllegalArgumentException) {
            throw PatchException("Option defaultOrder: ${e.message}")
        }
        extensionOption("optActiveByDefault", "Z").returnEarly(activeByDefault!!)
        extensionOption("optDefaultOrder", "Ljava/lang/String;").returnEarly(order)

        // H1. The decision request through nitrofetch: NitroRequest carries the URL. Rewrite it where
        //     the constructor stores it, like "Disable telemetry" filters it there. Both patches insert
        //     their own call right before the store, in either order, on the same register.
        var nitroStores = 0
        mutableClassDefBy(NITRO_REQUEST).methods.filter { it.name == "<init>" }.forEach { constructor ->
            val instructions = constructor.implementation?.instructions ?: return@forEach
            instructions.indices.reversed().forEach { index ->
                val instruction = instructions[index]
                if (instruction.opcode != Opcode.IPUT_OBJECT) return@forEach
                val field = (instruction as ReferenceInstruction).reference as FieldReference
                if (field.name != "url" || field.type != "Ljava/lang/String;") return@forEach

                constructor.addInstructions(index, rewriteUrl((instruction as TwoRegisterInstruction).registerA))
                nitroStores++
            }
        }
        if (nitroStores == 0) throw PatchException("$NITRO_REQUEST: url field store not found")

        // H2. The streaming API of nitrofetch takes the URL directly.
        (mutableClassDefBy(NITRO_CRONET).methods.singleOrNull {
            it.name == "newUrlRequestBuilder" &&
                it.parameterTypes.map(CharSequence::toString) == listOf("Ljava/lang/String;")
        } ?: throw PatchException("$NITRO_CRONET: newUrlRequestBuilder(String) not found"))
            .addInstructions(0, rewriteUrl("p1"))

        // H3. The decision request through React Native's networking module, if fetch is not nitrofetch.
        //     sendRequest(method, url, requestId, headers, data, responseType, ...)
        mutableClassDefBy(RN_NETWORKING_MODULE).methods.filter {
            it.name == "sendRequest" && it.parameterTypes.size >= 2 &&
                it.parameterTypes[1].toString() == "Ljava/lang/String;"
        }.ifEmpty {
            throw PatchException("$RN_NETWORKING_MODULE: sendRequest(String, String, ...) not found")
        }.forEach { it.addInstructions(0, rewriteUrl("p2")) }

        // H4. The playback request (start.m3u8 / start.mkv / start.mpd) of both players for server://
        //     items: media3 OkHttpDataSource.open, after it turns the DataSpec URI into a string.
        OkHttpDataSourceOpenFingerprint.single("OkHttpDataSource.open").let { match ->
            val method = match.method
            // The only Uri.toString() before the "Malformed URL" error.
            val uriString = method.uriString(match.instructionMatches.last().index, "OkHttpDataSource.open")
            method.addInstructions(uriString.insertIndex, rewriteUrl(uriString.register))
        }

        // H5. The same request for provider:// items: media3 DefaultHttpDataSource.open (HttpURLConnection),
        //     between Uri.toString() and new URL(String).
        DefaultHttpDataSourceFingerprint.single("DefaultHttpDataSource")
        DefaultHttpDataSourceOpenFingerprint.single("DefaultHttpDataSource.open").let { match ->
            val method = match.method
            val urlConstructor = match.instructionMatches.last()
            val uriString = method.uriString(urlConstructor.index, "DefaultHttpDataSource.open")
            val urlArgument = (urlConstructor.instruction as? FiveRegisterInstruction)?.registerD
            if (urlArgument != uriString.register) {
                throw PatchException(
                    "DefaultHttpDataSource.open: new URL() takes v$urlArgument, " +
                        "not the URI string in v${uriString.register}"
                )
            }
            method.addInstructions(uriString.insertIndex, rewriteUrl(uriString.register))
        }

        // H6. The application context, for the extension's settings. It is the first thing to run.
        MainApplicationOnCreateFingerprint.single("MainApplication.onCreate").method
            .addInstructions(0, "invoke-static/range { p0 .. p0 }, $INIT")

        // H7 and the settings script: the "Audio codecs" row in Plex's audio settings.
        val rowInstalled = settingsRow!! && addSettingsRow()
        extensionOption("optSettingsRow", "Z").returnEarly(rowInstalled)

        // The startup guard does not see a row that breaks later, when the settings screen shows it;
        // the launcher entry is then the way to the editor that switches the row off.
        if (rowInstalled && !launcherEntry!!) {
            logger.warning(
                "launcherEntry is off: if the \"Audio codecs\" row breaks Plex settings, the editor that " +
                    "switches it off can only be opened with adb (am start -d $EDITOR_SCHEME://codecs)."
            )
        }
        if (!rowInstalled && !launcherEntry!! && !activeByDefault!!) {
            logger.warning(
                "Neither the settings row nor the launcher entry is added and activeByDefault is off: the codec " +
                    "list stays off unless the editor is opened with adb (am start -d $EDITOR_SCHEME://codecs)."
            )
        }

        // The editor, opened by the settings row with plexseek-audio://codecs and from the launcher.
        addEditorActivity(launcherEntry!!)
    }
}

/** Calls `rewriteUrl(String)` on the String in [register], such as `p1`, and keeps the result there. */
private fun rewriteUrl(register: String) = """
    invoke-static/range { $register .. $register }, $REWRITE_URL
    move-result-object $register
"""

private fun rewriteUrl(register: Int) = rewriteUrl("v$register")

/** Matches the fingerprint and fails unless exactly one method matches. */
private fun Fingerprint.single(site: String): Match {
    val matches = matchAllOrNull().orEmpty()
    if (matches.size != 1) {
        throw PatchException("$site: expected exactly one matching method, found ${matches.size}")
    }
    return matches.single()
}

private fun Instruction.isUriToString(): Boolean {
    val reference = (this as? ReferenceInstruction)?.reference as? MethodReference ?: return false
    return reference.definingClass == URI_CLASS && reference.name == "toString" &&
        reference.parameterTypes.isEmpty() && reference.returnType == "Ljava/lang/String;"
}

/**
 * Where a data source turns the DataSpec URI into the URL string.
 *
 * @param register The register `move-result-object` stores the string in.
 * @param insertIndex The index right after that `move-result-object`.
 */
private class UriString(val register: Int, val insertIndex: Int)

/** The only `Uri.toString()` call before [endIndex]; its result must be kept in a register. */
private fun MutableMethod.uriString(endIndex: Int, site: String): UriString {
    val instructions = implementation!!.instructions
    val calls = (0 until endIndex).filter { instructions[it].isUriToString() }
    if (calls.size != 1) {
        throw PatchException("$site: expected one Uri.toString() call before the hook, found ${calls.size}")
    }
    val result = instructions.getOrNull(calls.single() + 1)
    if (result?.opcode != Opcode.MOVE_RESULT_OBJECT) {
        throw PatchException("$site: the result of Uri.toString() is not kept")
    }
    return UriString((result as OneRegisterInstruction).registerA, calls.single() + 2)
}

/**
 * Writes the settings script with the module ids of this bundle and loads it after the main bundle.
 *
 * @return False if the bundle is not one the script knows; the rewrite works without the row.
 */
private fun addSettingsRow(): Boolean {
    val sourceHash = bundleSourceHash()
    val modules = sourceHash?.let(BUNDLE_MODULES::get)
    if (modules == null) {
        logger.warning(
            "$BUNDLE has an unknown source hash ($sourceHash), so the \"Audio codecs\" row is not added to " +
                "Plex settings. The codec list still works; open the editor from the launcher entry."
        )
        return false
    }

    val template = AudioCodecPriorityResources.read(SETTINGS_SCRIPT_RESOURCE)
    val values = mapOf(
        "@G@" to modules.settingsGroups,
        "@D@" to modules.settingDefinitions,
        "@R@" to modules.reactNative,
        "@O@" to modules.overlay,
    )
    val missing = values.keys.filter { it !in template }
    if (missing.isNotEmpty()) {
        throw PatchException("$SETTINGS_SCRIPT_RESOURCE lacks the placeholders ${missing.joinToString()}")
    }
    val script = values.entries.fold(template) { text, (placeholder, id) -> text.replace(placeholder, id.toString()) }
    Regex("@[A-Z]@").find(script)?.let {
        throw PatchException("$SETTINGS_SCRIPT_RESOURCE has an unknown placeholder ${it.value}")
    }
    resourceFile(SETTINGS_SCRIPT_ASSET, copy = false).apply { parentFile?.mkdirs() }.writeText(script)

    // H7. Right after the main bundle is handed to the JavaScript runtime:
    //     afterMainBundle(delegate, assetManager, assetUrl, loadSynchronously)
    AssetLoaderLoadScriptFingerprint.single("JSBundleLoader asset loader").let { match ->
        val method = match.method
        val call = match.instructionMatches.single()
        val arguments = when (val instruction = call.instruction) {
            is FiveRegisterInstruction -> {
                if (instruction.registerCount != 4) {
                    throw PatchException("loadScriptFromAssets: unexpected call with ${instruction.registerCount} registers")
                }
                "invoke-static { v${instruction.registerC}, v${instruction.registerD}, " +
                    "v${instruction.registerE}, v${instruction.registerF} }"
            }

            is RegisterRangeInstruction -> instruction.startRegister.let { start ->
                "invoke-static/range { v$start .. v${start + instruction.registerCount - 1} }"
            }

            else -> throw PatchException("loadScriptFromAssets: unexpected call form")
        }
        method.addInstructions(call.index + 1, "$arguments, $AFTER_MAIN_BUNDLE")
    }
    return true
}

/** The source hash in the Hermes header of the bundle, or null if the bundle is not Hermes bytecode. */
private fun bundleSourceHash(): String? {
    val header = ByteArray(SOURCE_HASH_OFFSET + SOURCE_HASH_BYTES)
    try {
        val file = resourceFile(BUNDLE)
        if (!file.isFile || file.length() < header.size) return null
        DataInputStream(file.inputStream()).use { it.readFully(header) }
    } catch (e: IOException) {
        logger.warning("Could not read $BUNDLE: $e")
        return null
    }
    if (HERMES_MAGIC.indices.any { header[it] != HERMES_MAGIC[it] }) return null
    return header.copyOfRange(SOURCE_HASH_OFFSET, header.size).joinToString("") { "%02x".format(it) }
}

/** Anchors the class loader of the patches file, which holds the bundled resources. */
private object AudioCodecPriorityResources {
    fun read(path: String): String =
        (javaClass.classLoader.getResourceAsStream(path) ?: throw PatchException("$path is missing from the patches"))
            .use { String(it.readBytes(), Charsets.UTF_8) }
}

/**
 * Declares the editor activity. It is exported, because Linking.openURL starts it with an implicit
 * intent, and only for its own scheme: the settings row and `adb shell am start -d plexseek-audio://codecs`.
 */
private fun addEditorActivity(launcherEntry: Boolean) {
    document("AndroidManifest.xml").use { manifest ->
        val application = manifest.getElementsByTagName("application").item(0) as? Element
            ?: throw PatchException("AndroidManifest.xml has no application element")
        val activities = manifest.getElementsByTagName("activity")
        if ((0 until activities.length).any { (activities.item(it) as Element).getAttribute("android:name") == EDITOR_ACTIVITY }) {
            throw PatchException("AndroidManifest.xml already declares $EDITOR_ACTIVITY")
        }

        fun element(name: String, vararg attributes: Pair<String, String>) = manifest.createElement(name).apply {
            attributes.forEach { (key, value) -> setAttribute(key, value) }
        }

        val activity = element(
            "activity",
            "android:name" to EDITOR_ACTIVITY,
            "android:exported" to "true",
            "android:excludeFromRecents" to "true",
            "android:theme" to "@android:style/Theme.DeviceDefault.NoActionBar",
            // Launchers read the label of the activity, the label of the intent filter, or both.
            "android:label" to if (launcherEntry) LAUNCHER_LABEL else EDITOR_LABEL,
        )
        // From the settings row: Plex's task, so Back returns to Plex settings.
        activity.appendChild(
            element("intent-filter").apply {
                appendChild(element("action", "android:name" to "android.intent.action.VIEW"))
                appendChild(element("category", "android:name" to "android.intent.category.DEFAULT"))
                appendChild(element("data", "android:scheme" to EDITOR_SCHEME))
            }
        )
        if (launcherEntry) {
            // From the launcher: a task of its own, which does not bring Plex forward.
            activity.setAttribute("android:taskAffinity", "")
            activity.appendChild(
                element("intent-filter", "android:label" to LAUNCHER_LABEL).apply {
                    appendChild(element("action", "android:name" to "android.intent.action.MAIN"))
                    appendChild(element("category", "android:name" to "android.intent.category.LEANBACK_LAUNCHER"))
                }
            )
        }
        application.appendChild(activity)
    }
}
