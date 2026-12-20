package app.plexseek.patches.plex.audio

import app.morphe.patcher.Fingerprint
import app.morphe.patcher.methodCall
import app.morphe.patcher.string

internal const val URI_CLASS = "Landroid/net/Uri;"
internal const val JS_BUNDLE_LOADER_DELEGATE = "Lcom/facebook/react/bridge/JSBundleLoaderDelegate;"

/** `Uri.toString()`: how both media3 HTTP data sources turn the DataSpec URI into a URL string. */
internal fun uriToStringCall() = methodCall(
    definingClass = URI_CLASS,
    name = "toString",
    parameters = emptyList(),
    returnType = "Ljava/lang/String;",
)

/**
 * `OkHttpDataSource.open(DataSpec)` of media3: the player's requests for `start.m3u8`, `start.mkv`
 * and `start.mpd` (both players, server:// items) and every HLS playlist and segment. It builds the
 * OkHttp request from `dataSpec.uri.toString()`, and its "Malformed URL" error exists nowhere else.
 *
 * ```
 * iget-object v9, v0, Lpy0;->a:Landroid/net/Uri;
 * invoke-virtual {v9}, Landroid/net/Uri;->toString()Ljava/lang/String;
 * move-result-object v9            <- hooked after this
 * ```
 */
internal object OkHttpDataSourceOpenFingerprint : Fingerprint(
    returnType = "J",
    // The obfuscated media3 DataSpec.
    parameters = listOf("L"),
    filters = listOf(
        uriToStringCall(),
        string("Malformed URL"),
    ),
)

/**
 * The class of media3's `DefaultHttpDataSource` (HttpURLConnection): its `closeConnectionQuietly`
 * logs this message, and nothing else in the app does.
 */
internal object DefaultHttpDataSourceFingerprint : Fingerprint(
    filters = listOf(
        string("Unexpected error while disconnecting"),
    ),
)

/**
 * `DefaultHttpDataSource.open(DataSpec)`: the provider:// path of the new player and every request
 * made through `DefaultDataSource` without OkHttp.
 *
 * ```
 * new-instance v2, Ljava/net/URL;
 * iget-object v3, v0, Lpy0;->a:Landroid/net/Uri;
 * invoke-virtual {v3}, Landroid/net/Uri;->toString()Ljava/lang/String;
 * move-result-object v3            <- hooked after this
 * invoke-direct {v2, v3}, Ljava/net/URL;-><init>(Ljava/lang/String;)V
 * ```
 */
internal object DefaultHttpDataSourceOpenFingerprint : Fingerprint(
    classFingerprint = DefaultHttpDataSourceFingerprint,
    returnType = "J",
    parameters = listOf("L"),
    filters = listOf(
        uriToStringCall(),
        methodCall(
            definingClass = "Ljava/net/URL;",
            name = "<init>",
            parameters = listOf("Ljava/lang/String;"),
            returnType = "V",
        ),
    ),
)

/** `MainApplication.onCreate()`: the class name is kept because the manifest names it. */
internal object MainApplicationOnCreateFingerprint : Fingerprint(
    definingClass = "Ltv/plex/app/MainApplication;",
    name = "onCreate",
    returnType = "V",
    parameters = emptyList(),
)

/**
 * `JSBundleLoader.createAssetLoader(...).loadScript(JSBundleLoaderDelegate)`: loads
 * `assets://index.android.bundle`. React Native keeps these names (JNI and reflection).
 *
 * ```
 * invoke-interface {p1, v0, v1, v2}, Lcom/facebook/react/bridge/JSBundleLoaderDelegate;->loadScriptFromAssets(Landroid/content/res/AssetManager;Ljava/lang/String;Z)V
 *                                  <- hooked after this
 * iget-object p0, p0, ...->$assetUrl:Ljava/lang/String;
 * return-object p0
 * ```
 */
internal object AssetLoaderLoadScriptFingerprint : Fingerprint(
    name = "loadScript",
    returnType = "Ljava/lang/String;",
    parameters = listOf(JS_BUNDLE_LOADER_DELEGATE),
    filters = listOf(
        methodCall(
            definingClass = JS_BUNDLE_LOADER_DELEGATE,
            name = "loadScriptFromAssets",
            parameters = listOf("Landroid/content/res/AssetManager;", "Ljava/lang/String;", "Z"),
            returnType = "V",
        ),
    ),
)
