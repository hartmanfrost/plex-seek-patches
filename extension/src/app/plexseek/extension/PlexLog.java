package app.plexseek.extension;

import android.util.Log;

import java.util.ArrayList;
import java.util.List;

/**
 * Mirrors Plex's own Java log lines to logcat, with the tag PlexLog.
 *
 * Plex's Kotlin code logs through com.margelo.nitro.plexlogging.LogKt (logDebug, logInfo, logWarn,
 * logError), and every level ends in the native NativeLog.write(level, message), which never
 * reaches logcat. The patch "Player log to logcat" calls {@link #write(int, String)} with the same
 * arguments right before each of those native calls.
 *
 * Token values are masked before a line leaves the app: see {@link #maskTokens(String)}.
 */
@SuppressWarnings("unused")
public final class PlexLog {
    private PlexLog() {
    }

    static final String TAG = "PlexLog";
    static final String MASK = "***";

    // logcat cuts one entry at about 4 KiB. 1000 characters are at most 3000 bytes of UTF-8.
    static final int MAX_PIECE = 1000;

    // The levels of LogKt.
    private static final int DEBUG = 1;
    private static final int INFO = 2;
    private static final int WARNING = 3;
    private static final int ERROR = 4;

    private static final String KEY_SUFFIX = "token";
    private static final String AUTHORIZATION = "authorization";

    // A line repeated back to back is written once, then a count at most this often, then once more
    // with the count when another line comes. Plex's load control logs one line on every call.
    static final long REPEAT_REPORT_MS = 10000L;

    private static final Repeats REPEATS = new Repeats();

    /** Called by code the patch adds before every NativeLog.write(level, message). Never throws. */
    public static void write(int level, String message) {
        try {
            if (message == null) return;
            int priority = priority(level);
            List<String> lines;
            synchronized (REPEATS) {
                lines = REPEATS.accept(priority, maskTokens(message), System.currentTimeMillis());
            }
            for (int i = 0; i < lines.size(); i += 2) {
                int linePriority = Integer.parseInt(lines.get(i));
                for (String piece : pieces(lines.get(i + 1))) {
                    Log.println(linePriority, TAG, piece);
                }
            }
        } catch (Throwable ignored) {
            // Logging must never break the app.
        }
    }

    /**
     * Collapses back-to-back repeats of one line. {@link #accept} returns what to write now, as
     * pairs of priority and message.
     */
    static final class Repeats {
        private String last;
        private int lastPriority;
        private int suppressed;
        private long reportedAtMs;

        List<String> accept(int priority, String message, long nowMs) {
            List<String> out = new ArrayList<String>(4);
            if (message.equals(last) && priority == lastPriority) {
                suppressed++;
                if (nowMs - reportedAtMs >= REPEAT_REPORT_MS) {
                    out.add(String.valueOf(priority));
                    out.add(repeated(suppressed, message));
                    suppressed = 0;
                    reportedAtMs = nowMs;
                }
                return out;
            }
            if (suppressed > 0) {
                out.add(String.valueOf(lastPriority));
                out.add(repeated(suppressed, last));
            }
            out.add(String.valueOf(priority));
            out.add(message);
            last = message;
            lastPriority = priority;
            suppressed = 0;
            reportedAtMs = nowMs;
            return out;
        }

        private static String repeated(int count, String message) {
            int end = message.indexOf('\n');
            String head = end < 0 ? message : message.substring(0, end);
            return "(repeated " + count + (count == 1 ? " more time) " : " more times) ") + head;
        }
    }

    /** The logcat priority of a LogKt level. */
    static int priority(int level) {
        switch (level) {
            case DEBUG:
                return Log.DEBUG;
            case WARNING:
                return Log.WARN;
            case ERROR:
                return Log.ERROR;
            case INFO:
            default:
                return Log.INFO;
        }
    }

    /**
     * The lines of a message, each cut into pieces of at most {@link #MAX_PIECE} characters, so a
     * stack trace or a long URL arrives whole. A surrogate pair is never split.
     */
    static List<String> pieces(String message) {
        List<String> pieces = new ArrayList<String>();
        int length = message.length();
        int lineStart = 0;
        while (lineStart <= length) {
            int lineEnd = message.indexOf('\n', lineStart);
            if (lineEnd < 0) lineEnd = length;
            // The end of a message that ends with a line break is not a line of its own.
            if (lineStart == length && lineStart > 0) break;
            int start = lineStart;
            do {
                int end = Math.min(lineEnd, start + MAX_PIECE);
                if (end < lineEnd && Character.isHighSurrogate(message.charAt(end - 1))) end--;
                pieces.add(message.substring(start, end));
                start = end;
            } while (start < lineEnd);
            lineStart = lineEnd + 1;
        }
        return pieces;
    }

    /**
     * Replaces the value of every key that ends in "token", and of "Authorization", case ignored,
     * with {@link #MASK}: query parameters ({@code X-Plex-Token=abc}, also URL-encoded once or more,
     * {@code %3D}, {@code %253D}), headers ({@code X-Plex-Token: abc}, {@code Authorization: Bearer
     * abc}), maps ({@code {X-Plex-Token=[abc]}}), Kotlin pairs ({@code (X-Plex-Token, abc)}) and JSON
     * ({@code "authToken":"abc"}, also escaped inside another string). The key stays, so a line still
     * shows that a token was there. A "value" that is itself such a key with a separator after it
     * (as in {@code token= X-Plex-Token=abc}) is not taken as the value: the key after it is masked.
     *
     * @return The message itself when it holds no such value.
     */
    static String maskTokens(String message) {
        int length = message.length();
        StringBuilder out = null;
        int copied = 0;
        int from = 0;
        while (from < length) {
            int key = nextKey(message, from);
            if (key < 0) break;
            boolean authorization = message.regionMatches(true, key, AUTHORIZATION, 0, AUTHORIZATION.length());
            int keyStart = keyStart(message, key);
            from = key + (authorization ? AUTHORIZATION.length() : KEY_SUFFIX.length());

            // The closing quote of a quoted key, then the separator.
            int at = skip(message, from, " \t\"'\\");
            int separator = separatorLength(message, at);
            // A Kotlin Pair prints as (key, value).
            if (separator == 0 && at < length && message.charAt(at) == ','
                    && keyStart > 0 && message.charAt(keyStart - 1) == '(') {
                separator = 1;
            }
            if (separator == 0) continue;

            int start = skip(message, at + separator, " \t\"'\\[");
            if (authorization) {
                // Authorization: <scheme> <credentials>; mask the credentials.
                int scheme = start;
                while (scheme < length && Character.isLetter(message.charAt(scheme))) scheme++;
                if (scheme > start && scheme < length && message.charAt(scheme) == ' ') {
                    start = skip(message, scheme, " ");
                }
            }
            int end = start;
            while (end < length && isValueChar(message.charAt(end))) end++;
            // Base64 padding.
            while (end > start && end < length && message.charAt(end) == '=' && authorization) end++;
            if (end == start) continue;

            // The value is the next key: leave it to the next round.
            if (nextKey(message, start) >= 0 && nextKey(message, start) < end
                    && separatorLength(message, skip(message, end, " \t\"'\\")) > 0) {
                from = start;
                continue;
            }

            if (out == null) out = new StringBuilder(length);
            out.append(message, copied, start).append(MASK);
            copied = end;
            from = end;
        }
        if (out == null) return message;
        return out.append(message, copied, length).toString();
    }

    /** Index of the next "token" or "authorization" at or after {@code from}, or -1. */
    private static int nextKey(String text, int from) {
        int token = indexOfIgnoreCase(text, KEY_SUFFIX, from);
        int authorization = indexOfIgnoreCase(text, AUTHORIZATION, from);
        if (token < 0) return authorization;
        if (authorization < 0) return token;
        return Math.min(token, authorization);
    }

    /** Start of the word that ends with the key found at {@code key}, such as X-Plex- before token. */
    private static int keyStart(String text, int key) {
        int i = key;
        while (i > 0 && isValueChar(text.charAt(i - 1))) i--;
        return i;
    }

    private static int indexOfIgnoreCase(String text, String part, int from) {
        int last = text.length() - part.length();
        for (int i = from; i <= last; i++) {
            if (text.regionMatches(true, i, part, 0, part.length())) return i;
        }
        return -1;
    }

    private static int skip(String text, int from, String chars) {
        int i = from;
        while (i < text.length() && chars.indexOf(text.charAt(i)) >= 0) i++;
        return i;
    }

    /**
     * Length of the separator at {@code at}: = or :, also URL-encoded any number of times (%3D,
     * %253D, %25253D), or 0 for none.
     */
    private static int separatorLength(String text, int at) {
        if (at >= text.length()) return 0;
        char c = text.charAt(at);
        if (c == '=' || c == ':') return 1;
        if (c != '%') return 0;
        int i = at + 1;
        while (text.regionMatches(true, i, "25", 0, 2)) i += 2;
        if (text.regionMatches(true, i, "3D", 0, 2) || text.regionMatches(true, i, "3A", 0, 2)) return i + 2 - at;
        return 0;
    }

    /** Characters of a token value: letters, digits and the unreserved and base64 punctuation. */
    private static boolean isValueChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                || c == '-' || c == '_' || c == '.' || c == '~' || c == '+' || c == '/';
    }
}
