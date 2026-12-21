package app.plexseek.extension;

import java.util.Arrays;
import java.util.List;

import static app.plexseek.extension.AudioCodecRewriterTest.check;
import static app.plexseek.extension.AudioCodecRewriterTest.eq;

/**
 * Tests of PlexLog's token masking and line splitting on the JVM. PlexLog.write itself calls
 * android.util.Log, which the stubs on this classpath do not implement, so it is not called here.
 */
final class PlexLogTest {
    private PlexLogTest() {
    }

    static void run() {
        masking();
        unchanged();
        pieces();
        repeats();
    }

    private static void masking() {
        mask("query", "GET https://10.0.0.5:32400/library/parts/1/file.mkv?X-Plex-Token=AbC-12_x9&offset=3",
                "GET https://10.0.0.5:32400/library/parts/1/file.mkv?X-Plex-Token=***&offset=3");
        mask("lower case at the end", "url ...&x-plex-token=abc", "url ...&x-plex-token=***");
        mask("header", "X-Plex-Token: abcdef\nAccept: */*", "X-Plex-Token: ***\nAccept: */*");
        mask("json", "{\"authToken\":\"abc.def\",\"id\":1}", "{\"authToken\":\"***\",\"id\":1}");
        mask("escaped json", "body={\\\"X-Plex-Token\\\":\\\"abc\\\"}", "body={\\\"X-Plex-Token\\\":\\\"***\\\"}");
        mask("url-encoded", "u=http%3A%2F%2Fh%2Fa%3FX-Plex-Token%3Dabc%26b%3D1",
                "u=http%3A%2F%2Fh%2Fa%3FX-Plex-Token%3D***%26b%3D1");
        mask("map", "{X-Plex-Token=[abc], Accept=[json]}", "{X-Plex-Token=[***], Accept=[json]}");
        mask("blanks around the separator", "token = abc", "token = ***");
        mask("two in one line", "a?X-Plex-Token=one&b=2 c?X-Plex-Token=two", "a?X-Plex-Token=***&b=2 c?X-Plex-Token=***");
        mask("access_token", "access_token=ya29.a0+b/c=", "access_token=***=");
        mask("kotlin pair", "headers [(X-Plex-Token, AbC123), (Accept, json)]",
                "headers [(X-Plex-Token, ***), (Accept, json)]");
        mask("double url-encoded", "next=%2Fa%253FX-Plex-Token%253Dabc%2526b%253D1",
                "next=%2Fa%253FX-Plex-Token%253D***%2526b%253D1");
        mask("triple url-encoded", "X-Plex-Token%25253Dabc", "X-Plex-Token%25253D***");
        mask("bearer", "Authorization: Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.sig-_x\nAccept: */*",
                "Authorization: Bearer ***\nAccept: */*");
        mask("basic", "authorization=Basic dXNlcjpwYXNz==", "authorization=Basic ***");
        mask("authorization without scheme", "{Authorization=[abc]}", "{Authorization=[***]}");
        mask("key as the value", "token= X-Plex-Token=abc", "token= X-Plex-Token=***");
        mask("key as the value, no blank", "a?token=X-Plex-Token%3Dabc", "a?token=X-Plex-Token%3D***");
    }

    private static void unchanged() {
        String[] texts = {
            "[LoadControl] New bitrate: 35241 kbps",
            "Token refresh: ok",
            "tokens: 5",
            "X-Plex-Token=",
            "X-Plex-Token=&b=1",
            "token",
            "Refreshing the token, then retrying",
            "authorization granted",
            "",
        };
        for (String text : texts) {
            check(PlexLog.maskTokens(text) == text, "PlexLog: unchanged and same instance: " + text);
        }
    }

    private static void pieces() {
        eq(Arrays.asList("one line"), PlexLog.pieces("one line"), "PlexLog: one line");
        eq(Arrays.asList("a", "", "b"), PlexLog.pieces("a\n\nb"), "PlexLog: lines");
        eq(Arrays.asList("a"), PlexLog.pieces("a\n"), "PlexLog: trailing line break");
        eq(Arrays.asList(""), PlexLog.pieces(""), "PlexLog: empty message");

        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < PlexLog.MAX_PIECE * 2 + 10; i++) sb.append((char) ('a' + i % 26));
        String line = sb.toString();
        List<String> pieces = PlexLog.pieces(line + "\nnext");
        eq(4, pieces.size(), "PlexLog: long line pieces");
        eq(line, pieces.get(0) + pieces.get(1) + pieces.get(2), "PlexLog: long line joined");
        eq("next", pieces.get(3), "PlexLog: line after a long line");

        // A surrogate pair across the cut stays in one piece.
        StringBuilder pair = new StringBuilder();
        for (int i = 0; i < PlexLog.MAX_PIECE - 1; i++) pair.append('x');
        pair.append("\uD83C\uDFAC").append("yz");
        List<String> split = PlexLog.pieces(pair.toString());
        eq(2, split.size(), "PlexLog: surrogate pieces");
        check(!Character.isHighSurrogate(split.get(0).charAt(split.get(0).length() - 1)), "PlexLog: pair not split");
        eq(pair.toString(), split.get(0) + split.get(1), "PlexLog: surrogate pieces joined");

        check(PlexLog.priority(1) == 3 && PlexLog.priority(2) == 4 && PlexLog.priority(3) == 5
                && PlexLog.priority(4) == 6 && PlexLog.priority(9) == 4, "PlexLog: priorities");
    }

    private static void repeats() {
        PlexLog.Repeats repeats = new PlexLog.Repeats();
        String line = "[LoadControl] Target buffer size reached with less than 500ms of buffered media.";
        eq(Arrays.asList("4", line), repeats.accept(4, line, 0), "PlexLog: first line written");
        eq(Arrays.asList(), repeats.accept(4, line, 10), "PlexLog: repeat suppressed");
        eq(Arrays.asList(), repeats.accept(4, line, 20), "PlexLog: second repeat suppressed");
        eq(Arrays.asList("4", "(repeated 3 more times) " + line),
                repeats.accept(4, line, PlexLog.REPEAT_REPORT_MS), "PlexLog: repeat count after the interval");
        eq(Arrays.asList(), repeats.accept(4, line, PlexLog.REPEAT_REPORT_MS + 5), "PlexLog: suppressed again");
        eq(Arrays.asList("4", "(repeated 1 more time) " + line, "3", "other"),
                repeats.accept(3, "other", PlexLog.REPEAT_REPORT_MS + 6), "PlexLog: count flushed by another line");
        eq(Arrays.asList("4", "other"), repeats.accept(4, "other", PlexLog.REPEAT_REPORT_MS + 7),
                "PlexLog: same text at another level is written");
        eq(Arrays.asList("4", line), repeats.accept(4, line, PlexLog.REPEAT_REPORT_MS + 8),
                "PlexLog: a line seen before but not last is written");
        eq(Arrays.asList(), repeats.accept(4, line, PlexLog.REPEAT_REPORT_MS + 9), "PlexLog: suppressed");
        eq(Arrays.asList("4", "(repeated 1 more time) " + line, "2", "x\ny"),
                repeats.accept(2, "x\ny", PlexLog.REPEAT_REPORT_MS + 10), "PlexLog: count keeps its own level");
        repeats.accept(2, "x\ny", PlexLog.REPEAT_REPORT_MS + 11);
        eq(Arrays.asList("2", "(repeated 1 more time) x", "2", "z"),
                repeats.accept(2, "z", PlexLog.REPEAT_REPORT_MS + 12), "PlexLog: count shows the first line only");
    }

    private static void mask(String what, String input, String expected) {
        eq(expected, PlexLog.maskTokens(input), "PlexLog: " + what);
    }
}
