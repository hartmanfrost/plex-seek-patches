package app.plexseek.extension;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.AssetManager;
import android.os.Handler;
import android.os.Looper;

import app.plexseek.extension.AudioCodecRewriter.Config;
import app.plexseek.extension.AudioCodecRewriter.Result;
import app.plexseek.extension.AudioCodecRewriter.Target;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Android side of the audio codec patch: the user's list, the URL hooks and the settings row.
 *
 * The patch routes every URL the app hands to an HTTP stack through {@link #rewriteUrl}:
 * nitrofetch and React Native's NetworkingModule (the transcode decision request) and the
 * player's data sources (the transcode start request). Only URLs with the
 * X-Plex-Client-Profile-Extra parameter are looked at; the rewrite itself is
 * {@link AudioCodecRewriter}. While the list is off (the default) every URL is returned as the
 * same instance, and the app behaves as without the patch.
 *
 * The list is kept in the SharedPreferences file plexseek_audio_codecs and edited in
 * {@link AudioCodecsActivity}; a change applies from the next request.
 *
 * The opt*() methods are placeholders: the patch replaces their bodies with the option values.
 */
@SuppressWarnings("unused")
public final class AudioCodecs {
    private AudioCodecs() {
    }

    static final String PREFS = "plexseek_audio_codecs";
    static final String KEY_VERSION = "v";
    static final String KEY_ACTIVE = "active";
    static final String KEY_ORDER = "order";
    static final String KEY_ALLOW_UNOFFERED = "allowUnoffered";
    static final String KEY_SETTINGS_ROW = "settingsRow";
    static final String KEY_ROW_STRIKES = "rowStrikes";
    static final String KEY_LAST = "last";
    static final int VERSION = 1;

    /** The script that adds the settings row, written into the APK's assets by the patch. */
    static final String ASSET = "plexseek-audio-codecs.js";
    private static final String MAIN_BUNDLE = "index.android.bundle";
    private static final String BUNDLE_LOADER_DELEGATE = "com.facebook.react.bridge.JSBundleLoaderDelegate";

    /** Starts that loaded the row script without surviving this long count as failed. */
    static final int MAX_ROW_STRIKES = 2;
    private static final long ROW_STRIKE_RESET_MS = 30000;

    private static final int RING_SIZE = 8;

    private static volatile Context appContext;
    private static volatile SharedPreferences prefs;

    // The stored list as last parsed, to skip parsing on every request: {text, Config}.
    private static volatile Object[] parsedOrder;

    private static final List<Entry> ring = new ArrayList<Entry>();
    private static String lastLogged;

    /** One request the hooks saw. */
    static final class Entry {
        final long time;
        final String kind;
        final String site;
        final String line;
        final boolean rewritten;

        Entry(long time, String kind, String site, String line, boolean rewritten) {
            this.time = time;
            this.kind = kind;
            this.site = site;
            this.line = line;
            this.rewritten = rewritten;
        }
    }

    // ---- Options, replaced by the patch. ----

    /** Whether the list is used before the user switches it on or off in the editor. */
    private static boolean optActiveByDefault() {
        return false;
    }

    /** The list before the user changes it. */
    private static String optDefaultOrder() {
        return AudioCodecRewriter.DEFAULT_ORDER;
    }

    /** Whether this build adds the row to Plex's settings. */
    private static boolean optSettingsRow() {
        return true;
    }

    static boolean activeByDefault() {
        return optActiveByDefault();
    }

    static String defaultOrder() {
        return optDefaultOrder();
    }

    static boolean settingsRowBuilt() {
        return optSettingsRow();
    }

    // ---- Hooks. ----

    /**
     * Called first in Application.onCreate. Starts loading the settings, so the first request
     * does not wait for the disk.
     */
    public static void init(Context context) {
        try {
            if (context == null || prefs != null) return;
            Context app = context.getApplicationContext();
            if (app == null) app = context;
            appContext = app;
            prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            // Without settings every URL stays as it is.
        }
    }

    /**
     * Rewrites the audio codec list of a transcode request.
     *
     * @return The new URL, or the same instance when the URL has no profile parameter, the list
     * is off or invalid, nothing changed, or anything failed.
     */
    public static String rewriteUrl(String url) {
        try {
            if (url == null || url.indexOf(AudioCodecRewriter.PARAM) < 0) return url;
            SharedPreferences p = prefs();
            if (p == null) return url;
            Config config = config(p);
            if (!config.active) {
                observe(url);
                return url;
            }
            if (!config.isValid()) {
                record(url, null, "list has no encodable codec on, left alone", false, true);
                return url;
            }
            Result result = AudioCodecRewriter.rewrite(url, config);
            record(url, result, null, result.changed, true);
            return result.url;
        } catch (Throwable t) {
            return url;
        }
    }

    /**
     * Called right after React Native was told to load the main bundle. Loads the script that
     * adds the settings row, which then runs after the bundle.
     *
     * The row is a guess about Plex's JavaScript, so it is guarded: every start that loads it
     * counts a strike, cleared once the app has run for 30 seconds. After two starts in a row
     * that did not get that far, the script is no longer loaded until the row is switched on
     * again in the editor.
     *
     * @param delegate A com.facebook.react.bridge.JSBundleLoaderDelegate.
     * @param assets   The AssetManager the main bundle was loaded from.
     * @param url      The main bundle's URL.
     * @param sync     Whether the main bundle was loaded synchronously.
     */
    public static void afterMainBundle(Object delegate, Object assets, String url, boolean sync) {
        try {
            if (delegate == null || !(assets instanceof AssetManager) || url == null || !url.endsWith(MAIN_BUNDLE)) return;
            if (!optSettingsRow()) return;
            final SharedPreferences p = prefs();
            if (p == null || !p.getBoolean(KEY_SETTINGS_ROW, true)) return;
            int strikes = p.getInt(KEY_ROW_STRIKES, 0);
            if (strikes >= MAX_ROW_STRIKES) {
                log("settings row skipped after " + strikes + " failed starts");
                return;
            }
            AssetManager am = (AssetManager) assets;
            InputStream in = am.open(ASSET);
            in.close();

            // A strike that cannot be stored would leave the guard blind, so the script is not loaded.
            if (!p.edit().putInt(KEY_ROW_STRIKES, strikes + 1).commit()) {
                log("settings row skipped: its start could not be counted");
                return;
            }
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    try {
                        p.edit().putInt(KEY_ROW_STRIKES, 0).apply();
                    } catch (Throwable ignored) {
                        // Next start counts one more strike.
                    }
                }
            }, ROW_STRIKE_RESET_MS);

            Class<?> loader = Class.forName(BUNDLE_LOADER_DELEGATE, false, delegate.getClass().getClassLoader());
            Method load = loader.getMethod("loadScriptFromAssets", AssetManager.class, String.class, boolean.class);
            Method source = loader.getMethod("setSourceURLs", String.class, String.class);
            try {
                load.invoke(delegate, am, "assets://" + ASSET, sync);
            } finally {
                // Loading a script makes it the source URL; the main bundle's has to stay.
                source.invoke(delegate, url, url);
            }
            log("settings row script loaded");
        } catch (Throwable t) {
            log("settings row script not loaded: " + t.getClass().getSimpleName());
        }
    }

    // ---- Settings. ----

    /** The settings, or null before the app has a context. */
    static SharedPreferences prefs() {
        SharedPreferences p = prefs;
        if (p != null) return p;
        Context context = appContext;
        if (context == null) context = nitroContext();
        if (context == null) return null;
        init(context);
        return prefs;
    }

    /** The settings, for the editor. */
    static SharedPreferences prefs(Context context) {
        init(context);
        return prefs;
    }

    /** The stored list and switches. */
    static Config config(SharedPreferences p) {
        String text = p.getString(KEY_ORDER, null);
        Object[] cached = parsedOrder;
        Config order;
        if (cached != null && (text == null ? cached[0] == null : text.equals(cached[0]))) {
            order = (Config) cached[1];
        } else {
            order = Config.parse(text, optDefaultOrder(), false, false);
            parsedOrder = new Object[]{text, order};
        }
        return order.withActive(p.getBoolean(KEY_ACTIVE, optActiveByDefault()))
                .withAllowUnoffered(p.getBoolean(KEY_ALLOW_UNOFFERED, false));
    }

    /** Saves the list and switches. */
    static void save(SharedPreferences p, Config config) {
        p.edit()
                .putInt(KEY_VERSION, VERSION)
                .putBoolean(KEY_ACTIVE, config.active)
                .putString(KEY_ORDER, config.format())
                .putBoolean(KEY_ALLOW_UNOFFERED, config.allowUnoffered)
                .apply();
    }

    /** Whether the settings row is loaded on the next start. */
    static boolean settingsRowEnabled(SharedPreferences p) {
        return p.getBoolean(KEY_SETTINGS_ROW, true);
    }

    static int rowStrikes(SharedPreferences p) {
        return p.getInt(KEY_ROW_STRIKES, 0);
    }

    /** Switches the settings row and clears its strikes. */
    static void setSettingsRow(SharedPreferences p, boolean enabled) {
        p.edit().putInt(KEY_VERSION, VERSION).putBoolean(KEY_SETTINGS_ROW, enabled).putInt(KEY_ROW_STRIKES, 0).apply();
    }

    /** Back to the defaults of this build. The diagnostics are kept. */
    static void reset(SharedPreferences p) {
        p.edit()
                .putInt(KEY_VERSION, VERSION)
                .remove(KEY_ACTIVE)
                .remove(KEY_ORDER)
                .remove(KEY_ALLOW_UNOFFERED)
                .remove(KEY_SETTINGS_ROW)
                .putInt(KEY_ROW_STRIKES, 0)
                .apply();
    }

    // ---- Diagnostics. ----

    /** The last request line saved, or null. Never holds a URL or token. */
    static String lastLine(SharedPreferences p) {
        return p.getString(KEY_LAST, null);
    }

    /** The codecs Plex offered according to a line from {@link #lastLine}, or null. */
    static List<String> offeredIn(String line) {
        if (line == null) return null;
        int start = line.indexOf("offered ");
        if (start < 0) return null;
        start += "offered ".length();
        int end = start;
        while (end < line.length() && line.charAt(end) != ' ' && line.charAt(end) != ';') end++;
        List<String> codecs = new ArrayList<String>();
        for (String c : line.substring(start, end).split(",")) {
            if (!c.isEmpty()) codecs.add(c);
        }
        return codecs;
    }

    /** The requests seen since the app started, oldest first. */
    static List<Entry> recent() {
        synchronized (ring) {
            return new ArrayList<Entry>(ring);
        }
    }

    static String time(long millis) {
        return new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date(millis));
    }

    /** With the list off, notes what Plex offered without changing anything. */
    private static void observe(String url) {
        Config all = Config.defaults(AudioCodecRewriter.DEFAULT_ORDER, true, true);
        Result result = AudioCodecRewriter.rewrite(url, all);
        record(url, result, null, false, false);
    }

    private static void record(String url, Result result, String note, boolean rewritten, boolean active) {
        String kind = requestKind(url);
        String site = callerSite();
        StringBuilder line = new StringBuilder(kind).append(" via ").append(site).append(": ");
        boolean keep = true;
        Target t = result == null ? null : result.mainTarget();
        if (note != null) {
            line.append(note);
        } else if (result.error != null) {
            line.append("left alone after ").append(result.error.getClass().getSimpleName());
        } else if (t == null) {
            line.append("no video transcode target, left alone");
        } else if (!active) {
            line.append("offered ").append(AudioCodecRewriter.join(t.offered, ",")).append("; list off, sent as is");
        } else if (t.chosen == null) {
            line.append("offered ").append(AudioCodecRewriter.join(t.offered, ","))
                    .append("; no codec of the list offered, left alone");
        } else if (!rewritten && result.ownBlocksDropped > 0) {
            // A URL a hook before this one already rewrote: its list is ours, not Plex's.
            line.append("already rewritten, sent ").append(AudioCodecRewriter.join(t.sent, ","));
            keep = false;
        } else {
            line.append("offered ").append(AudioCodecRewriter.join(t.offered, ","))
                    .append(" -> sent ").append(AudioCodecRewriter.join(t.sent, ","))
                    .append("; transcode ").append(t.chosen)
                    .append("; ").append(result.blocksAppended).append(" blocks");
            if (result.directivesFiltered + result.directivesDropped > 0) {
                line.append("; ").append(result.directivesFiltered + result.directivesDropped).append(" codec directives changed");
            }
        }
        String text = line.toString();
        synchronized (ring) {
            ring.add(new Entry(System.currentTimeMillis(), kind, site, text, rewritten));
            while (ring.size() > RING_SIZE) ring.remove(0);
            if (!text.equals(lastLogged)) {
                lastLogged = text;
                log("audio codecs " + text);
            }
        }
        if (keep) {
            SharedPreferences p = prefs;
            if (p != null && !text.equals(p.getString(KEY_LAST, null))) p.edit().putString(KEY_LAST, text).apply();
        }
    }

    /** "decision", "start.m3u8", ...: the last path segment of a transcode request, nothing else. */
    static String requestKind(String url) {
        int end = url.length();
        int q = url.indexOf('?');
        if (q >= 0) end = q;
        int hash = url.indexOf('#');
        if (hash >= 0 && hash < end) end = hash;
        int slash = url.lastIndexOf('/', end - 1);
        String segment = url.substring(slash + 1, end);
        if (segment.equals("decision")) return segment;
        if (segment.startsWith("start")) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < segment.length() && sb.length() < 16; i++) {
                char c = segment.charAt(i);
                if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '.') sb.append(c);
            }
            return sb.toString();
        }
        return "request";
    }

    /** Class and method of the hook that called rewriteUrl, as the app names them. */
    private static String callerSite() {
        StackTraceElement[] stack = new Throwable().getStackTrace();
        for (int i = 0; i < stack.length - 1; i++) {
            if (stack[i].getClassName().equals(AudioCodecs.class.getName()) && stack[i].getMethodName().equals("rewriteUrl")) {
                StackTraceElement caller = stack[i + 1];
                String cls = caller.getClassName();
                return cls.substring(cls.lastIndexOf('.') + 1) + "." + caller.getMethodName();
            }
        }
        return "unknown";
    }

    private static Context nitroContext() {
        try {
            Object context = Class.forName("com.margelo.nitro.NitroModules").getMethod("getApplicationContext").invoke(null);
            if (!(context instanceof Context)) return null;
            Context app = ((Context) context).getApplicationContext();
            return app != null ? app : (Context) context;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void log(String message) {
        // Ends up in logcat with the tag System.out.
        System.out.println("PlexSeek: " + message);
    }
}
