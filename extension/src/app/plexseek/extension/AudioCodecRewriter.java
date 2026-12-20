package app.plexseek.extension;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Rewrites the audio codec list Plex sends to the server, the pure part of the audio codec patch.
 *
 * Plex describes what the device can play in the query parameter X-Plex-Client-Profile-Extra,
 * a list of directives joined with "+" and encoded with encodeURIComponent. The first
 * add-transcode-target(type=videoProfile...) directive carries the audio codecs the server may
 * transcode to or copy, in the order the app prefers; the server picks the first one it can
 * encode. This class:
 *   - reorders and filters that list by the user's list, keeping only codecs the app offered
 *     (unless allowUnoffered is set), so it never adds a codec the device dropped;
 *   - removes codecs that are off from the codec-add directives that carry type=videoProfile;
 *   - appends one add-limitation per other encodable codec that sets its channel limit to 0
 *     for transcodes only, so the server cannot transcode to anything but the first codec;
 *   - recognises those limitations on a second pass and generates them again, so a URL that
 *     goes through two hooks, with the list changed in between, never ends up with the chosen
 *     codec blocked.
 *
 * Works on the encoded text: the value is split on %2B, each piece is decoded only to classify
 * it, and untouched pieces are copied byte for byte. Any error returns the input unchanged.
 *
 * Uses only java.* so it can be tested on a JVM. A line-by-line port of the reference model in
 * extension/test/ref/audio_codec_ref.py; keep the two in step.
 */
@SuppressWarnings({"unused", "WeakerAccess"})
public final class AudioCodecRewriter {
    private AudioCodecRewriter() {
    }

    public static final String PARAM = "X-Plex-Client-Profile-Extra=";

    /** Codecs the user list holds, in the default order. */
    public static final List<String> KNOWN = Collections.unmodifiableList(Arrays.asList(
            "ac3", "eac3", "aac", "mp3", "pcm", "dca", "truehd", "flac", "opus", "vorbis"));

    /** Codecs the server can encode to, in the order their blocks are appended. */
    public static final List<String> ENCODABLE = Collections.unmodifiableList(Arrays.asList(
            "ac3", "eac3", "aac", "mp3", "opus", "vorbis", "flac", "alac"));

    /** Codecs the server can only copy. */
    public static final List<String> COPY_ONLY = Collections.unmodifiableList(Arrays.asList(
            "pcm", "dca", "truehd"));

    /** The default user list: every known codec, all on. */
    public static final String DEFAULT_ORDER = "ac3,eac3,aac,mp3,pcm,dca,truehd,flac,opus,vorbis";

    private static final Set<String> CODEC_ADD = new HashSet<String>(Arrays.asList(
            "add-transcode-target-codec", "add-transcode-target-audio-codec",
            "append-transcode-target-codec", "append-transcode-target-audio-codec"));

    private static final String UNRESERVED =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_.!~*'()";

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    // One of our own limitations, decoded. Plex itself only ever sends value=2. Context and protocol
    // are copied from the target, whose values never hold '&', so any such value is recognised and
    // the rewrite stays idempotent whatever they are.
    private static final Pattern OWN_BLOCK = Pattern.compile(
            "add-limitation\\(scope=videoTranscodeTarget&scopeName=[a-z0-9]+&scopeType=audioCodec"
                    + "&context=[^&]+&protocol=[^&]+&type=upperBound&name=audio\\.channels&value=0"
                    + "&onlyTranscodes=true\\)");

    // The start of the audioCodec value inside an encoded directive.
    private static final Pattern AUDIO_CODEC_KEY = Pattern.compile(
            "(^|\\(|%26)(audioCodec)%3D", Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE);

    private static final Charset UTF_8 = Charset.forName("UTF-8");

    // ---- Configuration. ----

    /** The user's list and switches. Immutable. */
    public static final class Config {
        /** Whether the rewrite runs at all. */
        public final boolean active;
        /** Whether codecs the app did not offer may be sent too. */
        public final boolean allowUnoffered;
        private final String[] codecs;
        private final boolean[] on;

        private Config(boolean active, boolean allowUnoffered, String[] codecs, boolean[] on) {
            this.active = active;
            this.allowUnoffered = allowUnoffered;
            this.codecs = codecs;
            this.on = on;
        }

        /**
         * Parses a list such as "ac3,eac3,-aac": comma separated, a "-" prefix means off.
         * Tokens are lowercased; unknown tokens are dropped; of duplicates the first wins; known
         * codecs that are missing are appended in the order and with the state they have in
         * {@code defaultOrder}, which is itself completed from {@link #DEFAULT_ORDER}.
         */
        public static Config parse(String order, String defaultOrder, boolean active, boolean allowUnoffered) {
            List<String> names = new ArrayList<String>();
            List<Boolean> states = new ArrayList<Boolean>();
            addTokens(order, names, states);
            List<String> defaultNames = new ArrayList<String>();
            List<Boolean> defaultStates = new ArrayList<Boolean>();
            addTokens(defaultOrder, defaultNames, defaultStates);
            addTokens(DEFAULT_ORDER, defaultNames, defaultStates);
            for (int i = 0; i < defaultNames.size(); i++) {
                if (!names.contains(defaultNames.get(i))) {
                    names.add(defaultNames.get(i));
                    states.add(defaultStates.get(i));
                }
            }
            String[] codecs = names.toArray(new String[0]);
            boolean[] on = new boolean[codecs.length];
            for (int i = 0; i < on.length; i++) on[i] = states.get(i);
            return new Config(active, allowUnoffered, codecs, on);
        }

        /** The default list with the given switches. */
        public static Config defaults(String defaultOrder, boolean active, boolean allowUnoffered) {
            return parse(null, defaultOrder, active, allowUnoffered);
        }

        private static void addTokens(String order, List<String> names, List<Boolean> states) {
            if (order == null) return;
            for (String raw : order.split(",")) {
                String token = raw.trim().toLowerCase(Locale.ROOT);
                boolean enabled = true;
                if (token.startsWith("-")) {
                    enabled = false;
                    token = token.substring(1).trim();
                }
                if (!KNOWN.contains(token) || names.contains(token)) continue;
                names.add(token);
                states.add(enabled);
            }
        }

        /** Every known codec, in the user's order. */
        public List<String> codecs() {
            return Collections.unmodifiableList(Arrays.asList(codecs));
        }

        public boolean isOn(String codec) {
            int i = indexOf(codec);
            return i >= 0 && on[i];
        }

        public int indexOf(String codec) {
            for (int i = 0; i < codecs.length; i++) {
                if (codecs[i].equals(codec)) return i;
            }
            return -1;
        }

        /** Codecs that are on, in order. */
        public List<String> onList() {
            List<String> list = new ArrayList<String>();
            for (int i = 0; i < codecs.length; i++) {
                if (on[i]) list.add(codecs[i]);
            }
            return list;
        }

        /** Codecs that are off. */
        public Set<String> offSet() {
            Set<String> set = new HashSet<String>();
            for (int i = 0; i < codecs.length; i++) {
                if (!on[i]) set.add(codecs[i]);
            }
            return set;
        }

        /** A list without an encodable codec that is on is invalid and changes nothing. */
        public boolean isValid() {
            for (int i = 0; i < codecs.length; i++) {
                if (on[i] && ENCODABLE.contains(codecs[i])) return true;
            }
            return false;
        }

        /** Number of encodable codecs that are on. */
        public int encodableOnCount() {
            int count = 0;
            for (int i = 0; i < codecs.length; i++) {
                if (on[i] && ENCODABLE.contains(codecs[i])) count++;
            }
            return count;
        }

        /** The list in the form {@link #parse} reads. */
        public String format() {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < codecs.length; i++) {
                if (i > 0) sb.append(',');
                if (!on[i]) sb.append('-');
                sb.append(codecs[i]);
            }
            return sb.toString();
        }

        public Config withActive(boolean value) {
            return new Config(value, allowUnoffered, codecs, on);
        }

        public Config withAllowUnoffered(boolean value) {
            return new Config(active, value, codecs, on);
        }

        /** The same list with one codec switched. */
        public Config withToggled(String codec) {
            int i = indexOf(codec);
            if (i < 0) return this;
            boolean[] states = on.clone();
            states[i] = !states[i];
            return new Config(active, allowUnoffered, codecs, states);
        }

        /** The same list with the codec at {@code from} moved to {@code to}. */
        public Config withMoved(int from, int to) {
            if (from < 0 || from >= codecs.length || to < 0 || to >= codecs.length || from == to) return this;
            List<String> names = new ArrayList<String>(Arrays.asList(codecs));
            List<Boolean> states = new ArrayList<Boolean>();
            for (boolean b : on) states.add(b);
            String name = names.remove(from);
            Boolean state = states.remove(from);
            names.add(to, name);
            states.add(to, state);
            boolean[] moved = new boolean[states.size()];
            for (int i = 0; i < moved.length; i++) moved[i] = states.get(i);
            return new Config(active, allowUnoffered, names.toArray(new String[0]), moved);
        }

        @Override
        public String toString() {
            return (active ? "active " : "inactive ") + format() + (allowUnoffered ? " +unoffered" : "");
        }
    }

    // ---- Result. ----

    /** One add-transcode-target(type=videoProfile) directive that was looked at. */
    public static final class Target {
        /** Context and protocol as used for the blocks: "all" and "*" when absent. */
        public final String context;
        public final String protocol;
        /** The app's codecs: lowercased, without duplicates. */
        public final List<String> offered;
        /** The codecs sent instead, or null when the directive was left alone. */
        public final List<String> sent;
        /** The codec the server will transcode to, or null when the directive was left alone. */
        public final String chosen;
        /** True for a later directive with a context and protocol already handled. */
        public final boolean duplicate;

        Target(String context, String protocol, List<String> offered, List<String> sent, String chosen,
               boolean duplicate) {
            this.context = context;
            this.protocol = protocol;
            this.offered = offered;
            this.sent = sent;
            this.chosen = chosen;
            this.duplicate = duplicate;
        }
    }

    /** What one call did, for diagnostics. */
    public static final class Result {
        /** The rewritten URL, the input instance when nothing changed. */
        public final String url;
        public final boolean changed;
        /** Every video transcode target seen, also those left alone. */
        public final List<Target> targets;
        /** Our own limitations from an earlier pass that were dropped and generated again. */
        public final int ownBlocksDropped;
        public final int blocksAppended;
        /** Codec-add directives that lost codecs, or that were dropped because none was left. */
        public final int directivesFiltered;
        public final int directivesDropped;
        /** The exception that made the call return its input, or null. */
        public final Throwable error;

        Result(String url, boolean changed, List<Target> targets, int ownBlocksDropped, int blocksAppended,
               int directivesFiltered, int directivesDropped, Throwable error) {
            this.url = url;
            this.changed = changed;
            this.targets = targets;
            this.ownBlocksDropped = ownBlocksDropped;
            this.blocksAppended = blocksAppended;
            this.directivesFiltered = directivesFiltered;
            this.directivesDropped = directivesDropped;
            this.error = error;
        }

        /** The first target the rewrite handled, else the first one seen, else null. */
        public Target mainTarget() {
            for (Target t : targets) {
                if (t.chosen != null) return t;
            }
            return targets.isEmpty() ? null : targets.get(0);
        }
    }

    // Counters of one call. Values whose pieces end up unchanged do not count.
    private static final class Stats {
        final List<Target> targets = new ArrayList<Target>();
        int ownBlocksDropped;
        int blocksAppended;
        int directivesFiltered;
        int directivesDropped;
    }

    // ---- Entry points. ----

    /** Whether the URL carries the parameter at all. Cheap: a plain substring search. */
    public static boolean hasParam(String url) {
        return url != null && url.contains(PARAM);
    }

    /**
     * Rewrites every X-Plex-Client-Profile-Extra value in the URL.
     *
     * @return The new URL, or the same instance when the config is inactive or invalid, the
     * parameter is missing, nothing changed, or anything failed.
     */
    public static String rewriteUrl(String url, Config config) {
        return rewrite(url, config).url;
    }

    /** As {@link #rewriteUrl}, with a record of what was done. */
    public static Result rewrite(String url, Config config) {
        List<Target> none = Collections.emptyList();
        if (url == null || config == null || !config.active || !config.isValid() || !url.contains(PARAM)) {
            return new Result(url, false, none, 0, 0, 0, 0, null);
        }
        Stats stats = new Stats();
        try {
            String out = rewriteUrlInternal(url, config, stats);
            boolean changed = !out.equals(url);
            return new Result(changed ? out : url, changed, Collections.unmodifiableList(stats.targets),
                    stats.ownBlocksDropped, stats.blocksAppended, stats.directivesFiltered, stats.directivesDropped,
                    null);
        } catch (Throwable t) {
            return new Result(url, false, Collections.unmodifiableList(stats.targets), 0, 0, 0, 0, t);
        }
    }

    /**
     * Rewrites one encoded parameter value. Throws on malformed input, for the caller to return
     * its input.
     */
    public static String rewriteValue(String value, Config config) {
        return rewriteValue(value, config, new Stats());
    }

    // ---- The rewrite. ----

    private static String rewriteUrlInternal(String url, Config cfg, Stats stats) {
        int i = 0;
        while (true) {
            int j = url.indexOf(PARAM, i);
            if (j < 0) return url;
            if (j == 0 || (url.charAt(j - 1) != '?' && url.charAt(j - 1) != '&')) {
                i = j + 1;
                continue;
            }
            int s = j + PARAM.length();
            int e = url.length();
            int amp = url.indexOf('&', s);
            if (amp >= 0) e = Math.min(e, amp);
            int hash = url.indexOf('#', s);
            if (hash >= 0) e = Math.min(e, hash);
            String replacement = rewriteValue(url.substring(s, e), cfg, stats);
            url = url.substring(0, s) + replacement + url.substring(e);
            i = s + replacement.length();
        }
    }

    private static String rewriteValue(String v, Config cfg, Stats stats) {
        if (!cfg.active) return v;
        List<String> on = cfg.onList();
        Set<String> off = cfg.offSet();
        List<String> pieces = splitPieces(v);
        List<String> out = new ArrayList<String>();
        // context, protocol, chosen
        List<String[]> targets = new ArrayList<String[]>();
        List<Target> seen = new ArrayList<Target>();
        int ownBlocksDropped = 0;
        int directivesFiltered = 0;
        int directivesDropped = 0;

        for (String p : pieces) {
            String d = decode(p);
            if (OWN_BLOCK.matcher(d).matches()) {
                // Ours: generated again below.
                ownBlocksDropped++;
                continue;
            }
            Directive pr = Directive.parse(d);
            if (pr == null) {
                out.add(p);
                continue;
            }
            String typeValue = pr.get("type");
            boolean video = (typeValue == null ? "" : typeValue).toLowerCase(Locale.ROOT).equals("videoprofile");
            String ac = pr.get("audioCodec");
            String name = pr.name.toLowerCase(Locale.ROOT);

            if (name.equals("add-transcode-target") && video && ac != null) {
                String ctx = orDefault(pr.get("context"), "all");
                String proto = orDefault(pr.get("protocol"), "*");
                List<String> app = new ArrayList<String>();
                for (String c : split(ac.toLowerCase(Locale.ROOT), ',')) {
                    if (!c.isEmpty() && !app.contains(c)) app.add(c);
                }
                // The server compares context and protocol without regard to case.
                boolean duplicate = false;
                for (String[] t : targets) {
                    if (t[0].toLowerCase(Locale.ROOT).equals(ctx.toLowerCase(Locale.ROOT))
                            && t[1].toLowerCase(Locale.ROOT).equals(proto.toLowerCase(Locale.ROOT))) {
                        duplicate = true;
                        break;
                    }
                }
                if (duplicate) {
                    // The server ignores later duplicates.
                    seen.add(new Target(ctx, proto, app, null, null, true));
                    out.add(p);
                    continue;
                }
                List<String> kept = new ArrayList<String>();
                for (String c : on) {
                    if (cfg.allowUnoffered || app.contains(c)) kept.add(c);
                }
                for (String c : app) {
                    if (!KNOWN.contains(c) && !ENCODABLE.contains(c)) kept.add(c);
                }
                String chosen = null;
                for (String c : kept) {
                    if (ENCODABLE.contains(c)) {
                        chosen = c;
                        break;
                    }
                }
                if (chosen == null) {
                    seen.add(new Target(ctx, proto, app, null, null, false));
                    out.add(p);
                    continue;
                }
                out.add(replaceList(p, "audioCodec", encodeAll(kept)));
                targets.add(new String[]{ctx, proto, chosen});
                seen.add(new Target(ctx, proto, app, Collections.unmodifiableList(kept), chosen, false));
            } else if (CODEC_ADD.contains(name) && video && ac != null) {
                List<String> all = split(ac, ',');
                List<String> keep = new ArrayList<String>();
                for (String c : all) {
                    if (!off.contains(c.toLowerCase(Locale.ROOT))) keep.add(c);
                }
                if (keep.size() == all.size()) {
                    out.add(p);
                } else if (!keep.isEmpty()) {
                    out.add(replaceList(p, "audioCodec", encodeAll(keep)));
                    directivesFiltered++;
                } else {
                    // Dropped: it would only add codecs that are off.
                    directivesDropped++;
                }
            } else {
                out.add(p);
            }
        }
        int blocksAppended = 0;
        for (String[] t : targets) {
            for (String c : ENCODABLE) {
                if (!c.equals(t[2])) {
                    out.add(encode(block(c, t[0], t[1])));
                    blocksAppended++;
                }
            }
        }
        stats.targets.addAll(seen);
        if (targets.isEmpty()) return v;
        stats.ownBlocksDropped += ownBlocksDropped;
        stats.blocksAppended += blocksAppended;
        stats.directivesFiltered += directivesFiltered;
        stats.directivesDropped += directivesDropped;
        return join(out, "%2B");
    }

    /** The limitation that keeps the server from transcoding to {@code codec}. Not encoded. */
    public static String block(String codec, String context, String protocol) {
        return "add-limitation(scope=videoTranscodeTarget&scopeName=" + codec + "&scopeType=audioCodec&context="
                + context + "&protocol=" + protocol
                + "&type=upperBound&name=audio.channels&value=0&onlyTranscodes=true)";
    }

    /** Replaces the encoded run after "key%3D" up to the next %26 or the last ')'. */
    private static String replaceList(String pieceEnc, String key, List<String> newList) {
        Matcher m = AUDIO_CODEC_KEY.matcher(pieceEnc);
        if (!m.find()) throw new IllegalArgumentException("no " + key + " in the encoded directive");
        int start = m.end();
        int amp = pieceEnc.indexOf("%26", start);
        int paren = pieceEnc.lastIndexOf(')');
        int end;
        if (amp >= 0 && paren >= 0) {
            end = Math.min(amp, paren);
        } else if (amp >= 0) {
            end = amp;
        } else if (paren >= 0) {
            end = paren;
        } else {
            throw new IllegalArgumentException("unterminated " + key);
        }
        return pieceEnc.substring(0, start) + join(newList, "%2C") + pieceEnc.substring(end);
    }

    // ---- Directives. ----

    /** A decoded "name(key=value&...)" directive. */
    private static final class Directive {
        final String name;
        final List<String[]> pairs;

        private Directive(String name, List<String[]> pairs) {
            this.name = name;
            this.pairs = pairs;
        }

        /** The equivalent of the regex ([A-Za-z-]+)\((.*)\), matched against the whole text. */
        static Directive parse(String d) {
            int n = 0;
            while (n < d.length() && isNameChar(d.charAt(n))) n++;
            if (n == 0 || n >= d.length() || d.charAt(n) != '(') return null;
            if (d.length() < n + 2 || d.charAt(d.length() - 1) != ')') return null;
            String inner = d.substring(n + 1, d.length() - 1);
            List<String[]> pairs = new ArrayList<String[]>();
            if (!inner.isEmpty()) {
                for (String kv : split(inner, '&')) {
                    int eq = kv.indexOf('=');
                    pairs.add(eq < 0 ? new String[]{kv, ""} : new String[]{kv.substring(0, eq), kv.substring(eq + 1)});
                }
            }
            return new Directive(d.substring(0, n), pairs);
        }

        /** The first value whose key matches case-insensitively, or null. */
        String get(String key) {
            String wanted = key.toLowerCase(Locale.ROOT);
            for (String[] pair : pairs) {
                if (pair[0].toLowerCase(Locale.ROOT).equals(wanted)) return pair[1];
            }
            return null;
        }

        private static boolean isNameChar(char c) {
            return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || c == '-';
        }
    }

    // ---- Encoding. ----

    /** encodeURIComponent: UTF-8, every byte outside the unreserved set as %XX in upper case. */
    public static String encode(String s) {
        byte[] bytes = s.getBytes(UTF_8);
        StringBuilder sb = new StringBuilder(bytes.length * 3);
        for (byte b : bytes) {
            int v = b & 0xff;
            if (v < 0x80 && UNRESERVED.indexOf(v) >= 0) {
                sb.append((char) v);
            } else {
                sb.append('%').append(HEX[v >> 4]).append(HEX[v & 0xf]);
            }
        }
        return sb.toString();
    }

    /**
     * Decodes %XX escapes and UTF-8. Strict: a '%' must be followed by two hex digits and the
     * bytes must be valid UTF-8, otherwise this throws and the whole URL stays as it was.
     */
    public static String decode(String s) {
        ByteBuffer out = ByteBuffer.allocate(s.length() * 4 + 4);
        int i = 0;
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length()) throw new IllegalArgumentException("truncated escape");
                int hi = hexValue(s.charAt(i + 1));
                int lo = hexValue(s.charAt(i + 2));
                if (hi < 0 || lo < 0) throw new IllegalArgumentException("bad escape");
                out.put((byte) ((hi << 4) | lo));
                i += 3;
            } else {
                if (c < 0x80) {
                    out.put((byte) c);
                    i++;
                    continue;
                }
                int cp = s.codePointAt(i);
                if (cp >= Character.MIN_SURROGATE && cp <= Character.MAX_SURROGATE) {
                    throw new IllegalArgumentException("lone surrogate");
                }
                out.put(new String(Character.toChars(cp)).getBytes(UTF_8));
                i += Character.charCount(cp);
            }
        }
        out.flip();
        CharsetDecoder decoder = UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            CharBuffer chars = decoder.decode(out);
            return chars.toString();
        } catch (CharacterCodingException e) {
            throw new IllegalArgumentException("not UTF-8", e);
        }
    }

    // Only ASCII hex digits count. The reference model uses Python's int(x, 16), which also takes
    // a sign, spaces, other scripts' digits and one digit at the end of the text; such escapes
    // never come from encodeURIComponent, and here they leave the URL alone.
    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        if (c >= 'a' && c <= 'f') return c - 'a' + 10;
        if (c >= 'A' && c <= 'F') return c - 'A' + 10;
        return -1;
    }

    private static List<String> encodeAll(List<String> codecs) {
        List<String> encoded = new ArrayList<String>(codecs.size());
        for (String c : codecs) encoded.add(encode(c));
        return encoded;
    }

    // ---- Small helpers. ----

    /** Splits on %2B or %2b, like re.split(r"%2[Bb]"): left to right, keeping empty pieces. */
    static List<String> splitPieces(String v) {
        List<String> pieces = new ArrayList<String>();
        int start = 0;
        int i = 0;
        while (i + 3 <= v.length()) {
            if (v.charAt(i) == '%' && v.charAt(i + 1) == '2' && (v.charAt(i + 2) == 'B' || v.charAt(i + 2) == 'b')) {
                pieces.add(v.substring(start, i));
                i += 3;
                start = i;
            } else {
                i++;
            }
        }
        pieces.add(v.substring(start));
        return pieces;
    }

    /** Like Python's str.split(sep): keeps empty pieces, including a trailing one. */
    static List<String> split(String s, char sep) {
        List<String> parts = new ArrayList<String>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) == sep) {
                parts.add(s.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(s.substring(start));
        return parts;
    }

    static String join(List<String> parts, String sep) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) sb.append(sep);
            sb.append(parts.get(i));
        }
        return sb.toString();
    }

    private static String orDefault(String value, String fallback) {
        return value == null || value.isEmpty() ? fallback : value;
    }
}
