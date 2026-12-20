package app.plexseek.extension;

import android.content.SharedPreferences;

import app.plexseek.extension.AudioCodecRewriter.Config;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static app.plexseek.extension.AudioCodecRewriterTest.check;
import static app.plexseek.extension.AudioCodecRewriterTest.eq;
import static app.plexseek.extension.AudioCodecRewriterTest.input;

/**
 * Tests of AudioCodecs.rewriteUrl, the hook around the rewrite, on the JVM. The settings are an
 * in-memory SharedPreferences put into AudioCodecs by reflection, as there is no Context here.
 */
final class AudioCodecsGlueTest {
    private AudioCodecsGlueTest() {
    }

    private static final String PARAM = AudioCodecRewriter.PARAM;
    private static final String BASE = "https://pms.example:32400/video/:/transcode/universal/";

    static void run() throws Exception {
        MemoryPrefs prefs = new MemoryPrefs();
        Field field = AudioCodecs.class.getDeclaredField("prefs");
        field.setAccessible(true);
        field.set(null, prefs);
        try {
            inactiveByDefault(prefs);
            active(prefs);
            storedList(prefs);
            invalidList(prefs);
            settings(prefs);
            requestKinds();
        } finally {
            field.set(null, null);
        }
    }

    private static void inactiveByDefault(MemoryPrefs prefs) {
        check(AudioCodecs.rewriteUrl(null) == null, "glue: null");
        String plain = BASE + "start.m3u8?session=1&X-Plex-Token=secret";
        int before = AudioCodecs.recent().size();
        check(AudioCodecs.rewriteUrl(plain) == plain, "glue: URL without the parameter, same instance");
        eq(before, AudioCodecs.recent().size(), "glue: URL without the parameter is not recorded");

        String url = BASE + "decision?directPlay=0&" + PARAM + input("tv-next-player") + "&X-Plex-Token=secret";
        check(AudioCodecs.rewriteUrl(url) == url, "glue: inactive by default, same instance");
        String last = AudioCodecs.lastLine(prefs);
        eq("decision via AudioCodecsGlueTest.inactiveByDefault: offered aac,pcm,mp3,ac3,eac3; list off, sent as is",
                last, "glue: inactive line");
        eq(Arrays.asList("aac", "pcm", "mp3", "ac3", "eac3"), AudioCodecs.offeredIn(last), "glue: offered parsed back");
        check(!last.contains("secret") && !last.contains("pms.example"), "glue: no URL or token in the line");
        AudioCodecs.Entry e = lastEntry();
        check(!e.rewritten && e.kind.equals("decision"), "glue: inactive entry");
    }

    private static void active(MemoryPrefs prefs) {
        prefs.edit().putBoolean(AudioCodecs.KEY_ACTIVE, true).apply();
        String url = BASE + "decision?directPlay=0&" + PARAM + input("tv-next-player") + "&X-Plex-Token=secret";
        Config def = Config.parse(AudioCodecRewriter.DEFAULT_ORDER, AudioCodecRewriter.DEFAULT_ORDER, true, false);
        String expected = AudioCodecRewriter.rewriteUrl(url, def);
        String out = AudioCodecs.rewriteUrl(url);
        eq(expected, out, "glue: active, default list");
        eq("decision via AudioCodecsGlueTest.active: offered aac,pcm,mp3,ac3,eac3 -> sent ac3,eac3,aac,mp3,pcm; "
                + "transcode ac3; 7 blocks", AudioCodecs.lastLine(prefs), "glue: active line");
        check(lastEntry().rewritten, "glue: active entry counts as a rewrite");

        // A second hook on the same request sees our list, which must not replace Plex's in "last".
        String start = out.replace("/decision?", "/start.mkv?");
        String again = AudioCodecs.rewriteUrl(start);
        check(again == start, "glue: already rewritten URL, same instance");
        check(lastEntry().line.contains("already rewritten") && !lastEntry().rewritten, "glue: already rewritten entry");
        eq(Arrays.asList("aac", "pcm", "mp3", "ac3", "eac3"), AudioCodecs.offeredIn(AudioCodecs.lastLine(prefs)),
                "glue: last keeps what Plex offered");
        eq("start.mkv", lastEntry().kind, "glue: start request kind");
    }

    private static void storedList(MemoryPrefs prefs) {
        prefs.edit().putString(AudioCodecs.KEY_ORDER, "eac3,ac3").apply();
        String url = BASE + "start.m3u8?" + PARAM + input("tv-legacy-player");
        Config list = Config.parse("eac3,ac3", AudioCodecRewriter.DEFAULT_ORDER, true, false);
        eq(AudioCodecRewriter.rewriteUrl(url, list), AudioCodecs.rewriteUrl(url), "glue: stored list used");
        check(AudioCodecs.lastLine(prefs).contains("transcode eac3"), "glue: stored list line");
        prefs.edit().putBoolean(AudioCodecs.KEY_ALLOW_UNOFFERED, true).putString(AudioCodecs.KEY_ORDER, "truehd,ac3").apply();
        Config changed = Config.parse("truehd,ac3", AudioCodecRewriter.DEFAULT_ORDER, true, true);
        String out = AudioCodecs.rewriteUrl(url);
        eq(AudioCodecRewriter.rewriteUrl(url, changed), out, "glue: allowUnoffered and a new list picked up at once");
        check(out.contains("audioCodec%3Dtruehd%2Cac3%2C"), "glue: unoffered truehd sent first");
        prefs.edit().remove(AudioCodecs.KEY_ALLOW_UNOFFERED).remove(AudioCodecs.KEY_ORDER).apply();
    }

    private static void invalidList(MemoryPrefs prefs) {
        prefs.edit().putString(AudioCodecs.KEY_ORDER, "-ac3,-eac3,-aac,-mp3,-flac,-opus,-vorbis").apply();
        String url = BASE + "decision?" + PARAM + input("phone");
        check(AudioCodecs.rewriteUrl(url) == url, "glue: invalid list, same instance");
        check(lastEntry().line.contains("no encodable codec"), "glue: invalid list entry");
        prefs.edit().remove(AudioCodecs.KEY_ORDER).apply();
    }

    private static void settings(MemoryPrefs prefs) {
        Config c = AudioCodecs.config(prefs).withMoved(1, 0).withToggled("aac").withActive(false).withAllowUnoffered(true);
        AudioCodecs.save(prefs, c);
        Config read = AudioCodecs.config(prefs);
        eq(c.format(), read.format(), "glue: saved list read back");
        check(!read.active && read.allowUnoffered, "glue: saved switches read back");
        eq(AudioCodecs.VERSION, prefs.getInt(AudioCodecs.KEY_VERSION, 0), "glue: version written");

        AudioCodecs.setSettingsRow(prefs, false);
        check(!AudioCodecs.settingsRowEnabled(prefs), "glue: row switched off");
        prefs.edit().putInt(AudioCodecs.KEY_ROW_STRIKES, 2).apply();
        AudioCodecs.setSettingsRow(prefs, true);
        check(AudioCodecs.settingsRowEnabled(prefs) && AudioCodecs.rowStrikes(prefs) == 0, "glue: row on, strikes cleared");

        String last = AudioCodecs.lastLine(prefs);
        AudioCodecs.reset(prefs);
        Config defaults = AudioCodecs.config(prefs);
        eq(AudioCodecRewriter.DEFAULT_ORDER, defaults.format(), "glue: reset list");
        check(!defaults.active && !defaults.allowUnoffered, "glue: reset switches (inactive by default)");
        eq(last, AudioCodecs.lastLine(prefs), "glue: reset keeps the diagnostics");
        check(AudioCodecs.offeredIn(null) == null && AudioCodecs.offeredIn("request via x: left alone") == null,
                "glue: no offered list");
    }

    private static void requestKinds() {
        eq("decision", AudioCodecs.requestKind(BASE + "decision?a=1"), "kind: decision");
        eq("start.m3u8", AudioCodecs.requestKind(BASE + "start.m3u8?a=1#x"), "kind: start.m3u8");
        eq("start.mpd", AudioCodecs.requestKind(BASE + "start.mpd"), "kind: start.mpd");
        eq("start", AudioCodecs.requestKind("provider://tv.plex.provider.vod/start#a/b"), "kind: provider start");
        eq("request", AudioCodecs.requestKind(BASE + "session/1/base/index.m3u8?a=b/c"), "kind: other");
    }

    private static AudioCodecs.Entry lastEntry() {
        List<AudioCodecs.Entry> entries = AudioCodecs.recent();
        return entries.get(entries.size() - 1);
    }

    /** SharedPreferences in memory. apply() and commit() write at once. */
    static final class MemoryPrefs implements SharedPreferences {
        final Map<String, Object> values = new HashMap<String, Object>();

        @Override
        public Map<String, ?> getAll() {
            return new HashMap<String, Object>(values);
        }

        @Override
        public String getString(String key, String defValue) {
            return values.containsKey(key) ? (String) values.get(key) : defValue;
        }

        @Override
        @SuppressWarnings("unchecked")
        public Set<String> getStringSet(String key, Set<String> defValues) {
            return values.containsKey(key) ? (Set<String>) values.get(key) : defValues;
        }

        @Override
        public int getInt(String key, int defValue) {
            return values.containsKey(key) ? (Integer) values.get(key) : defValue;
        }

        @Override
        public long getLong(String key, long defValue) {
            return values.containsKey(key) ? (Long) values.get(key) : defValue;
        }

        @Override
        public float getFloat(String key, float defValue) {
            return values.containsKey(key) ? (Float) values.get(key) : defValue;
        }

        @Override
        public boolean getBoolean(String key, boolean defValue) {
            return values.containsKey(key) ? (Boolean) values.get(key) : defValue;
        }

        @Override
        public boolean contains(String key) {
            return values.containsKey(key);
        }

        @Override
        public Editor edit() {
            return new MemoryEditor(this);
        }

        @Override
        public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }

        @Override
        public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) {
        }
    }

    static final class MemoryEditor implements SharedPreferences.Editor {
        private final MemoryPrefs prefs;
        private final Map<String, Object> changes = new HashMap<String, Object>();
        private final Set<String> removals = new java.util.HashSet<String>();
        private boolean clear;

        MemoryEditor(MemoryPrefs prefs) {
            this.prefs = prefs;
        }

        @Override
        public SharedPreferences.Editor putString(String key, String value) {
            changes.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor putStringSet(String key, Set<String> values) {
            changes.put(key, values);
            return this;
        }

        @Override
        public SharedPreferences.Editor putInt(String key, int value) {
            changes.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor putLong(String key, long value) {
            changes.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor putFloat(String key, float value) {
            changes.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor putBoolean(String key, boolean value) {
            changes.put(key, value);
            return this;
        }

        @Override
        public SharedPreferences.Editor remove(String key) {
            removals.add(key);
            return this;
        }

        @Override
        public SharedPreferences.Editor clear() {
            clear = true;
            return this;
        }

        @Override
        public boolean commit() {
            // As Android: clear first, then removals, then the new values.
            if (clear) prefs.values.clear();
            for (String key : removals) prefs.values.remove(key);
            prefs.values.putAll(changes);
            return true;
        }

        @Override
        public void apply() {
            commit();
        }
    }
}
