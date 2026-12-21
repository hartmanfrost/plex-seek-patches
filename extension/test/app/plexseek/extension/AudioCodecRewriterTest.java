package app.plexseek.extension;

import app.plexseek.extension.AudioCodecRewriter.Config;
import app.plexseek.extension.AudioCodecRewriter.Result;
import app.plexseek.extension.AudioCodecRewriter.Target;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests of AudioCodecRewriter on a plain JVM, run by the testExtension Gradle task.
 *
 *     AudioCodecRewriterTest <resources dir> [--ref-cases <file>]
 *
 * The resources hold three real X-Plex-Client-Profile-Extra values Plex 2026.24.1 sent (TV with
 * the new player, TV with the previous player, phone) and golden.tsv, the reference model's
 * output for them (extension/test/ref/compare.py golden). With --ref-cases, the port is also
 * compared byte for byte with the model over the cases compare.py wrote. AudioCodecsGlueTest
 * covers the hook in AudioCodecs around the rewrite, PlexLogTest the token masking of PlexLog,
 * BackBufferSimulationTest the byte limit of the back buffer.
 */
public final class AudioCodecRewriterTest {
    private static final Charset UTF_8 = Charset.forName("UTF-8");
    private static final String DEFAULT = AudioCodecRewriter.DEFAULT_ORDER;
    private static final String PARAM = AudioCodecRewriter.PARAM;

    private static int checks;
    private static final List<String> failures = new ArrayList<String>();

    // name -> label -> {order, allowUnoffered, value}
    private static final Map<String, Map<String, String[]>> golden = new LinkedHashMap<String, Map<String, String[]>>();
    private static final Map<String, String> decoded = new HashMap<String, String>();

    public static void main(String[] args) throws Exception {
        if (args.length < 1) throw new IllegalArgumentException("usage: <resources dir> [--ref-cases <file>]");
        File resources = new File(args[0]);
        loadResources(resources);

        testEncoding();
        testGolden();
        testWorkedExample();
        testStructure();
        testIdempotent();
        testStaleBlocks();
        testSameInstance();
        testMalformed();
        testMusicProfiles();
        testDuplicateAndOtherTargets();
        testCodecAddDirectives();
        testAllowUnoffered();
        testUnknownAppCodecs();
        testMultipleParams();
        testResultRecord();
        testConfig();
        AudioCodecsGlueTest.run();
        PlexLogTest.run();
        BackBufferSimulationTest.run();

        for (int i = 1; i < args.length; i++) {
            if (args[i].equals("--ref-cases") && i + 1 < args.length) compareWithReference(new File(args[++i]));
        }

        System.out.println("AudioCodecRewriterTest: " + checks + " checks, " + failures.size() + " failures");
        for (String f : failures.subList(0, Math.min(failures.size(), 40))) System.out.println("  FAIL " + f);
        if (!failures.isEmpty()) System.exit(1);
    }

    // ---- Tests. ----

    private static void testEncoding() {
        for (String name : golden.keySet()) {
            String encoded = AudioCodecRewriter.encode(decoded.get(name));
            eq(golden.get(name).get("input")[2], encoded, "encodeURIComponent of " + name);
            eq(decoded.get(name), AudioCodecRewriter.decode(encoded), "decode of " + name);
        }
        eq("%C3%A9%20a%2B(b)*", AudioCodecRewriter.encode("\u00e9 a+(b)*"), "encode non-ASCII and reserved");
        eq("\u00e9 a+", AudioCodecRewriter.decode("%c3%A9%20a%2b"), "decode mixed case escapes");
    }

    private static void testGolden() {
        for (String name : golden.keySet()) {
            String input = input(name);
            for (Map.Entry<String, String[]> e : golden.get(name).entrySet()) {
                if (e.getKey().equals("input")) continue;
                String[] g = e.getValue();
                Config cfg = Config.parse(g[0], DEFAULT, true, g[1].equals("1"));
                eq(g[2], AudioCodecRewriter.rewriteValue(input, cfg), "golden value " + name + "/" + e.getKey());
                for (String[] wrap : wrappers()) {
                    String url = wrap[0] + input + wrap[1];
                    eq(wrap[0] + g[2] + wrap[1], AudioCodecRewriter.rewriteUrl(url, cfg),
                            "golden URL " + name + "/" + e.getKey() + " in " + wrap[0]);
                }
            }
        }
    }

    private static void testWorkedExample() {
        String in = input("tv-next-player");
        String out = AudioCodecRewriter.rewriteValue(in, def());
        eq(2432, in.length(), "13:32 value length before");
        eq(3860, out.length(), "13:32 value length after");
        List<String> a = AudioCodecRewriter.splitPieces(in);
        List<String> b = AudioCodecRewriter.splitPieces(out);
        eq(13, a.size(), "13:32 pieces before");
        eq(20, b.size(), "13:32 pieces after");
        check(a.get(0).contains("av1%26audioCodec%3Daac%2Cpcm%2Cmp3%2Cac3%2Ceac3%26subtitleCodec"), "13:32 target before");
        eq(a.get(0).replace("audioCodec%3Daac%2Cpcm%2Cmp3%2Cac3%2Ceac3%26", "audioCodec%3Dac3%2Ceac3%2Caac%2Cmp3%2Cpcm%26"),
                b.get(0), "13:32 target after: only the audio run changes");
        for (int i = 1; i < 13; i++) eq(a.get(i), b.get(i), "13:32 piece " + i + " byte-identical");
        String[] blocked = {"eac3", "aac", "mp3", "opus", "vorbis", "flac", "alac"};
        for (int i = 0; i < blocked.length; i++) {
            eq(AudioCodecRewriter.encode(AudioCodecRewriter.block(blocked[i], "all", "hls")), b.get(13 + i),
                    "13:32 appended block " + blocked[i]);
        }
        check(b.get(13).startsWith("add-limitation(scope%3DvideoTranscodeTarget%26scopeName%3Deac3%26scopeType%3DaudioCodec"
                + "%26context%3Dall%26protocol%3Dhls%26type%3DupperBound%26name%3Daudio.channels%26value%3D0"
                + "%26onlyTranscodes%3Dtrue)"), "13:32 first block text");

        Result legacy = AudioCodecRewriter.rewrite("?" + PARAM + input("tv-legacy-player"), def());
        eq(Arrays.asList("ac3", "eac3", "aac", "mp3", "pcm", "dca"), legacy.mainTarget().sent, "09:54 kept list");
        eq(3615 + 1 + PARAM.length(), legacy.url.length(), "09:54 value length after");
    }

    /** For every golden case: piece 0 differs only in its audio run, the rest is copied, then blocks. */
    private static void testStructure() {
        for (String name : golden.keySet()) {
            String in = input(name);
            List<String> a = AudioCodecRewriter.splitPieces(in);
            for (Map.Entry<String, String[]> e : golden.get(name).entrySet()) {
                if (e.getKey().equals("input")) continue;
                Config cfg = Config.parse(e.getValue()[0], DEFAULT, true, e.getValue()[1].equals("1"));
                Result r = AudioCodecRewriter.rewrite("?" + PARAM + in, cfg);
                List<String> b = AudioCodecRewriter.splitPieces(r.url.substring(1 + PARAM.length()));
                Target t = r.mainTarget();
                String label = name + "/" + e.getKey();
                check(t != null && t.chosen != null, label + ": target handled");
                if (t == null || t.chosen == null) continue;
                eq(a.size() + 7, b.size(), label + ": seven blocks appended");
                eq(replaceAudioRun(a.get(0), AudioCodecRewriter.join(t.sent, "%2C")), b.get(0), label + ": target");
                for (int i = 1; i < a.size(); i++) eq(a.get(i), b.get(i), label + ": piece " + i);
                int k = a.size();
                for (String c : AudioCodecRewriter.ENCODABLE) {
                    if (c.equals(t.chosen)) continue;
                    eq(AudioCodecRewriter.encode(AudioCodecRewriter.block(c, "all", "hls")), b.get(k++), label + ": block " + c);
                }
                eq(t.sent.get(0).equals(t.chosen) || !AudioCodecRewriter.ENCODABLE.contains(t.sent.get(0)), true,
                        label + ": chosen is the first encodable codec sent");
            }
        }
    }

    private static void testIdempotent() {
        for (String name : golden.keySet()) {
            for (String order : new String[]{DEFAULT, "eac3,ac3,aac", "aac,-ac3", "mp3,pcm,-eac3,dca", "-ac3,flac"}) {
                for (boolean allow : new boolean[]{false, true}) {
                    Config cfg = Config.parse(order, DEFAULT, true, allow);
                    for (String[] wrap : wrappers()) {
                        String url = wrap[0] + input(name) + wrap[1];
                        String once = AudioCodecRewriter.rewriteUrl(url, cfg);
                        String twice = AudioCodecRewriter.rewriteUrl(once, cfg);
                        check(twice == once, "idempotent, same instance: " + name + " " + order + " allow=" + allow);
                    }
                }
            }
        }
    }

    private static void testStaleBlocks() {
        Config eac3First = Config.parse("eac3,ac3,aac,mp3,pcm", DEFAULT, true, false);
        for (String name : golden.keySet()) {
            String url = "https://pms.example/video/:/transcode/universal/start.m3u8?a=1&" + PARAM + input(name) + "&b=2";
            String first = AudioCodecRewriter.rewriteUrl(url, def());
            String second = AudioCodecRewriter.rewriteUrl(first, eac3First);
            eq(AudioCodecRewriter.rewriteUrl(url, eac3First), second, "list change regenerates the blocks: " + name);
            check(!second.contains(AudioCodecRewriter.encode(AudioCodecRewriter.block("eac3", "all", "hls"))),
                    "the new first codec is not blocked: " + name);
            check(second.contains(AudioCodecRewriter.encode(AudioCodecRewriter.block("ac3", "all", "hls"))),
                    "the old first codec is blocked: " + name);
            Result r = AudioCodecRewriter.rewrite(first, eac3First);
            eq(7, r.ownBlocksDropped, "own blocks dropped on the second pass: " + name);
            eq(7, r.blocksAppended, "blocks appended on the second pass: " + name);
            // And back.
            eq(first, AudioCodecRewriter.rewriteUrl(second, def()), "back to the default list: " + name);
        }
    }

    private static void testSameInstance() {
        String url = "https://pms.example/video/:/transcode/universal/decision?x=1&" + PARAM + input("tv-next-player");
        check(AudioCodecRewriter.rewriteUrl(url, def().withActive(false)) == url, "inactive: same instance");
        Config invalid = Config.parse("pcm,dca,truehd,-ac3,-eac3,-aac,-mp3,-flac,-opus,-vorbis", DEFAULT, true, true);
        check(!invalid.isValid(), "no encodable codec on: invalid");
        check(AudioCodecRewriter.rewriteUrl(url, invalid) == url, "invalid: same instance");
        String plain = "https://pms.example/library/sections?X-Plex-Token=abc";
        check(AudioCodecRewriter.rewriteUrl(plain, def()) == plain, "no parameter: same instance");
        String notParam = "https://pms.example/x?aX-Plex-Client-Profile-Extra=" + input("tv-next-player");
        check(AudioCodecRewriter.rewriteUrl(notParam, def()) == notParam, "name not after ? or &: same instance");
        check(AudioCodecRewriter.rewriteUrl(null, def()) == null, "null stays null");
        check(AudioCodecRewriter.rewriteUrl(url, null) == url, "no config: same instance");
        String rewritten = AudioCodecRewriter.rewriteUrl(url, def());
        check(rewritten != url && !rewritten.equals(url), "active: rewritten");
    }

    private static void testMalformed() {
        String in = input("tv-next-player");
        String upper = "?" + PARAM + in;
        String lower = "?" + PARAM + in.replace("%2B", "%2b");
        eq(AudioCodecRewriter.rewriteUrl(upper, def()), AudioCodecRewriter.rewriteUrl(lower, def()),
                "lowercase %2b: split the same way, joined with %2B");

        String truncated = upper + "%";
        Result r = AudioCodecRewriter.rewrite(truncated, def());
        check(r.url == truncated && r.error != null, "truncated escape: input returned");
        String truncated2 = upper + "%2";
        check(AudioCodecRewriter.rewriteUrl(truncated2, def()) == truncated2, "escape with one digit: input returned");
        String badHex = upper + "%2Bfoo%zz";
        check(AudioCodecRewriter.rewriteUrl(badHex, def()) == badHex, "bad escape: input returned");
        String badUtf8 = upper + "%2Bfoo%C3%28";
        check(AudioCodecRewriter.rewriteUrl(badUtf8, def()) == badUtf8, "invalid UTF-8: input returned");

        String noParen = "?" + PARAM + in.replaceFirst("\\)", "");
        check(AudioCodecRewriter.rewriteUrl(noParen, def()) == noParen, "target without ')': left alone");
        String noType = "?" + PARAM + AudioCodecRewriter.encode(decoded.get("tv-next-player").replaceFirst("type=videoProfile&", ""));
        check(AudioCodecRewriter.rewriteUrl(noType, def()) == noType, "target without type: left alone");
        String literalEq = "?" + PARAM + in.replaceFirst("audioCodec%3D", "audioCodec=");
        Result e = AudioCodecRewriter.rewrite(literalEq, def());
        check(e.url == literalEq && e.error != null, "audio run not found in the encoded text: input returned");
        String empty = "?" + PARAM;
        check(AudioCodecRewriter.rewriteUrl(empty, def()) == empty, "empty value: left alone");
        String garbage = "?" + PARAM + "%2B%2B)(%2B";
        check(AudioCodecRewriter.rewriteUrl(garbage, def()) == garbage, "garbage value: left alone");
    }

    private static void testMusicProfiles() {
        String music = "add-transcode-target(type=musicProfile&context=streaming&protocol=http&container=mp3&audioCodec=mp3,aac)";
        String onlyMusic = "?" + PARAM + AudioCodecRewriter.encode(music);
        check(AudioCodecRewriter.rewriteUrl(onlyMusic, def()) == onlyMusic, "music profile alone: same instance");
        String both = "?" + PARAM + AudioCodecRewriter.encode(music + "+" + decoded.get("tv-next-player"));
        String out = AudioCodecRewriter.rewriteUrl(both, def());
        check(out.startsWith("?" + PARAM + AudioCodecRewriter.encode(music) + "%2B"), "music piece byte-identical");
        check(out.contains("audioCodec%3Dac3%2Ceac3%2Caac%2Cmp3%2Cpcm%26"), "video target next to music rewritten");
        String photo = "?" + PARAM + AudioCodecRewriter.encode("add-transcode-target(type=photoProfile&audioCodec=aac)");
        check(AudioCodecRewriter.rewriteUrl(photo, def()) == photo, "photo profile: same instance");
    }

    private static void testDuplicateAndOtherTargets() {
        String dup = "add-transcode-target(type=videoProfile&context=all&protocol=hls&container=mkv&videoCodec=h264&audioCodec=eac3,ac3)";
        String url = "?" + PARAM + AudioCodecRewriter.encode(decoded.get("tv-next-player") + "+" + dup);
        Result r = AudioCodecRewriter.rewrite(url, def());
        check(r.url.contains("%2B" + AudioCodecRewriter.encode(dup) + "%2B"), "duplicate target byte-identical");
        eq(2, r.targets.size(), "both targets seen");
        check(r.targets.get(1).duplicate && r.targets.get(1).sent == null, "second target marked duplicate");
        eq(7, r.blocksAppended, "blocks only for the first target");

        // Context and protocol are compared without regard to case, as the server does.
        String dupCase = "add-transcode-target(type=videoProfile&Context=ALL&protocol=HLS&videoCodec=h264&audioCodec=eac3,ac3)";
        Result rc = AudioCodecRewriter.rewrite("?" + PARAM + AudioCodecRewriter.encode(decoded.get("tv-next-player") + "+" + dupCase), def());
        check(rc.targets.size() == 2 && rc.targets.get(1).duplicate, "target differing only in case: duplicate");
        eq(7, rc.blocksAppended, "target differing only in case: no blocks of its own");

        // Any context or protocol value: our blocks are recognised on the next pass.
        String odd = decoded.get("tv-next-player").replace("protocol=hls&container=mkv", "protocol=hls2&container=mkv");
        String oddUrl = "?" + PARAM + AudioCodecRewriter.encode(odd);
        String oddOnce = AudioCodecRewriter.rewriteUrl(oddUrl, def());
        check(oddOnce != oddUrl, "protocol hls2: rewritten");
        check(AudioCodecRewriter.rewriteUrl(oddOnce, def()) == oddOnce, "protocol hls2: idempotent");
        Result oddSecond = AudioCodecRewriter.rewrite(oddOnce, Config.parse("eac3,ac3", DEFAULT, true, false));
        eq(7, oddSecond.ownBlocksDropped, "protocol hls2: own blocks dropped on a list change");
        check(!oddSecond.url.contains(AudioCodecRewriter.encode(AudioCodecRewriter.block("eac3", "all", "hls2"))),
                "protocol hls2: the newly chosen codec is not blocked");

        String other ="add-transcode-target(type=videoProfile&context=streaming&protocol=dash&videoCodec=h264&audioCodec=aac,ac3,opus)";
        String url2 = "?" + PARAM + AudioCodecRewriter.encode(decoded.get("tv-next-player") + "+" + other);
        Result r2 = AudioCodecRewriter.rewrite(url2, def());
        eq(14, r2.blocksAppended, "a second (context, protocol) gets its own blocks");
        check(r2.url.contains(AudioCodecRewriter.encode(AudioCodecRewriter.block("aac", "streaming", "dash"))),
                "block for the second target");
        check(r2.url.contains("audioCodec%3Dac3%2Caac%2Copus)"), "second target reordered");

        String bare = "?" + PARAM + AudioCodecRewriter.encode("add-transcode-target(type=videoProfile&videoCodec=h264&audioCodec=aac,ac3)");
        Result r3 = AudioCodecRewriter.rewrite(bare, def());
        check(r3.url.contains(AudioCodecRewriter.encode(AudioCodecRewriter.block("eac3", "all", "*"))),
                "no context/protocol: all and *");
        check(AudioCodecRewriter.rewriteUrl(r3.url, def()) == r3.url, "no context/protocol: idempotent");
    }

    private static void testCodecAddDirectives() {
        String directive = "add-transcode-target-audio-codec(type=videoProfile&context=streaming&protocol=hls&audioCodec=dca,eac3)";
        String base = decoded.get("tv-next-player");
        String url = "?" + PARAM + AudioCodecRewriter.encode(base + "+" + directive);
        Config eac3Off = Config.parse("ac3,-eac3", DEFAULT, true, false);
        String out = AudioCodecRewriter.rewriteUrl(url, eac3Off);
        check(out.contains(AudioCodecRewriter.encode(directive.replace("dca,eac3", "dca"))), "off codec removed from a codec-add directive");
        Config bothOff = Config.parse("ac3,-eac3,-dca", DEFAULT, true, false);
        Result r = AudioCodecRewriter.rewrite(url, bothOff);
        check(!r.url.contains("add-transcode-target-audio-codec"), "codec-add directive with nothing left is dropped");
        eq(1, r.directivesDropped, "dropped directive counted");
        String allOn = AudioCodecRewriter.rewriteUrl(url, def());
        check(allOn.contains("%2B" + AudioCodecRewriter.encode(directive)), "codec-add directive with all codecs on: copied");

        // The legacy player's codec-add directives carry no type: never touched.
        String legacy = input("tv-legacy-player");
        Config mp3Off = Config.parse("ac3,eac3,aac,-mp3,pcm,dca", DEFAULT, true, false);
        String legacyOut = AudioCodecRewriter.rewriteValue(legacy, mp3Off);
        List<String> before = AudioCodecRewriter.splitPieces(legacy);
        List<String> after = AudioCodecRewriter.splitPieces(legacyOut);
        for (int i = 1; i < before.size(); i++) eq(before.get(i), after.get(i), "09:54 piece " + i + " untouched with mp3 off");
    }

    private static void testAllowUnoffered() {
        String url = "?" + PARAM + input("tv-next-player");
        Config list = Config.parse("dca,truehd,ac3,eac3,aac,mp3,pcm", DEFAULT, true, false);
        eq(Arrays.asList("ac3", "eac3", "aac", "mp3", "pcm"), AudioCodecRewriter.rewrite(url, list).mainTarget().sent,
                "without allowUnoffered: only offered codecs");
        Result r = AudioCodecRewriter.rewrite(url, list.withAllowUnoffered(true));
        eq(Arrays.asList("dca", "truehd", "ac3", "eac3", "aac", "mp3", "pcm", "flac", "opus", "vorbis"), r.mainTarget().sent,
                "with allowUnoffered: every codec that is on, in order");
        eq("ac3", r.mainTarget().chosen, "with allowUnoffered: first encodable codec chosen");
        Config notOffered = Config.parse("flac,-ac3,-eac3,-aac,-mp3", DEFAULT, true, false);
        String plain = "?" + PARAM + input("tv-next-player");
        check(AudioCodecRewriter.rewriteUrl(plain, notOffered) == plain, "no offered encodable codec on: left alone");
        eq("flac", AudioCodecRewriter.rewrite(plain, notOffered.withAllowUnoffered(true)).mainTarget().chosen,
                "allowUnoffered: an encodable codec not offered can be chosen");
    }

    private static void testUnknownAppCodecs() {
        String s = decoded.get("tv-next-player").replace("audioCodec=aac,pcm,mp3,ac3,eac3", "audioCodec=aac,AC3,xyz,alac,mp2,AAC");
        Result r = AudioCodecRewriter.rewrite("?" + PARAM + AudioCodecRewriter.encode(s), def());
        eq(Arrays.asList("aac", "ac3", "xyz", "alac", "mp2"), r.mainTarget().offered, "offered: lowercased, deduplicated");
        eq(Arrays.asList("ac3", "aac", "xyz", "mp2"), r.mainTarget().sent, "unknown codecs kept at the end, alac dropped");
    }

    private static void testMultipleParams() {
        String v = input("tv-next-player");
        String url = "https://pms.example/a?" + PARAM + v + "&b=1&" + PARAM + v + "#" + PARAM + v;
        String expected = AudioCodecRewriter.rewriteValue(v, def());
        eq("https://pms.example/a?" + PARAM + expected + "&b=1&" + PARAM + expected + "#" + PARAM + v,
                AudioCodecRewriter.rewriteUrl(url, def()), "every occurrence before the fragment rewritten");
    }

    private static void testResultRecord() {
        Result r = AudioCodecRewriter.rewrite("?" + PARAM + input("tv-next-player"), def());
        Target t = r.mainTarget();
        check(r.changed, "result: changed");
        eq(Arrays.asList("aac", "pcm", "mp3", "ac3", "eac3"), t.offered, "result: offered");
        eq(Arrays.asList("ac3", "eac3", "aac", "mp3", "pcm"), t.sent, "result: sent");
        eq("ac3", t.chosen, "result: chosen");
        eq("all", t.context, "result: context");
        eq("hls", t.protocol, "result: protocol");
        eq(7, r.blocksAppended, "result: blocks");
        eq(0, r.ownBlocksDropped, "result: no own blocks on the first pass");
        check(r.error == null, "result: no error");
        Result again = AudioCodecRewriter.rewrite(r.url, def());
        check(!again.changed && again.url == r.url, "result: second pass unchanged");
    }

    private static void testConfig() {
        Config c = Config.parse(" AC3, -eac3,foo,ac3,-AAC,,-,--mp3", DEFAULT, true, false);
        eq("ac3,-eac3,-aac,mp3,pcm,dca,truehd,flac,opus,vorbis", c.format(), "parse: case, unknown, duplicates, missing");
        Config d = Config.parse("ac3", "eac3,-ac3,-aac,mp3", true, false);
        eq("ac3,eac3,-aac,mp3,pcm,dca,truehd,flac,opus,vorbis", d.format(), "missing codecs take the default order and state");
        Config e = Config.parse(null, "vorbis,-opus", false, false);
        eq("vorbis,-opus,ac3,eac3,aac,mp3,pcm,dca,truehd,flac", e.format(), "empty list: the default list");
        Config f = Config.parse("", null, false, false);
        eq(DEFAULT, f.format(), "no default: the built-in default");
        eq(c.format(), Config.parse(c.format(), DEFAULT, true, false).format(), "format round trip");
        eq(10, c.codecs().size(), "every known codec present");
        check(c.isValid(), "valid with ac3 on");
        eq(7, Config.parse(DEFAULT, DEFAULT, true, false).encodableOnCount(), "encodable codecs in the default list");
        eq("eac3,ac3,aac,mp3,pcm,dca,truehd,flac,opus,vorbis", Config.parse(DEFAULT, DEFAULT, true, false).withMoved(1, 0).format(), "move up");
        eq("eac3,aac,mp3,pcm,dca,truehd,flac,opus,vorbis,ac3", Config.parse(DEFAULT, DEFAULT, true, false).withMoved(0, 9).format(), "move to the end");
        eq(DEFAULT, Config.parse(DEFAULT, DEFAULT, true, false).withMoved(0, -1).format(), "move past the top: no-op");
        eq("-ac3,eac3,aac,mp3,pcm,dca,truehd,flac,opus,vorbis", Config.parse(DEFAULT, DEFAULT, true, false).withToggled("ac3").format(), "toggle");
        check(!Config.parse("-ac3,-eac3,-aac,-mp3,-flac,-opus,-vorbis", DEFAULT, true, false).isValid(), "copy-only codecs only: invalid");
    }

    // ---- Comparison with the reference model. ----

    private static void compareWithReference(File casesFile) throws Exception {
        Map<String, String> inputs = new HashMap<String, String>();
        int cases = 0;
        int mismatches = 0;
        BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(casesFile), UTF_8));
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) continue;
                String[] f = line.split("\t", -1);
                if (f[0].equals("I")) {
                    inputs.put(f[1], f[2]);
                    continue;
                }
                // C, input, active, allow, orderA, shaA, orderB, allowB, shaB
                String url = inputs.get(f[1]);
                Config a = Config.parse(f[4], DEFAULT, f[2].equals("1"), f[3].equals("1"));
                String out1 = AudioCodecRewriter.rewriteUrl(url, a);
                boolean ok = sha256(out1).equals(f[5]);
                if (!f[6].equals("-")) {
                    Config b = Config.parse(f[6], DEFAULT, true, f[7].equals("1"));
                    ok &= sha256(AudioCodecRewriter.rewriteUrl(out1, b)).equals(f[8]);
                }
                cases++;
                if (!ok) {
                    mismatches++;
                    if (mismatches <= 10) failures.add("reference mismatch: input " + f[1] + " list " + f[4] + " allow " + f[3]
                            + (f[6].equals("-") ? "" : " then " + f[6] + " allow " + f[7]));
                }
            }
        } finally {
            reader.close();
        }
        checks += cases;
        if (mismatches > 10) failures.add("... " + (mismatches - 10) + " more reference mismatches");
        System.out.println("Reference comparison: " + cases + " cases over " + inputs.size() + " URLs, "
                + mismatches + " mismatches");
        check(cases > 0, "reference cases read");
    }

    // ---- Helpers. ----

    private static Config def() {
        return Config.parse(DEFAULT, DEFAULT, true, false);
    }

    static String input(String name) {
        return golden.get(name).get("input")[2];
    }

    private static String[][] wrappers() {
        String q = "directPlay=0&directStream=1&directStreamAudio=1&protocol=hls&path=%2Flibrary%2Fmetadata%2F42";
        return new String[][]{
                {"https://pms.example:32400/video/:/transcode/universal/decision?" + q + "&" + PARAM,
                        "&X-Plex-Client-Profile-Name=Generic&X-Plex-Token=xxxxxxxxxxxxxxxxxxxx"},
                {"https://pms.example:32400/video/:/transcode/universal/start.m3u8?" + q + "&" + PARAM,
                        "&X-Plex-Client-Profile-Name=Generic"},
                {"https://pms.example:32400/video/:/transcode/universal/start.mkv?" + PARAM, ""},
                {"provider://tv.plex.provider.vod/start?" + PARAM, "#t=10"},
        };
    }

    private static String replaceAudioRun(String piece, String run) {
        int start = piece.indexOf("audioCodec%3D") + "audioCodec%3D".length();
        int end = piece.indexOf("%26", start);
        if (end < 0) end = piece.lastIndexOf(')');
        return piece.substring(0, start) + run + piece.substring(end);
    }

    private static void loadResources(File dir) throws IOException {
        for (String line : readLines(new File(dir, "golden.tsv"))) {
            if (line.isEmpty()) continue;
            String[] f = line.split("\t", -1);
            Map<String, String[]> byLabel = golden.get(f[0]);
            if (byLabel == null) golden.put(f[0], byLabel = new LinkedHashMap<String, String[]>());
            byLabel.put(f[1], new String[]{f[2], f[3], f[4]});
        }
        for (String name : golden.keySet()) {
            decoded.put(name, readLines(new File(dir, "profile-extra/" + name + ".txt")).get(0).trim());
        }
        check(golden.size() == 3, "three profile strings loaded");
    }

    private static List<String> readLines(File file) throws IOException {
        List<String> lines = new ArrayList<String>();
        BufferedReader reader = new BufferedReader(new InputStreamReader(new FileInputStream(file), UTF_8));
        try {
            String line;
            while ((line = reader.readLine()) != null) lines.add(line);
        } finally {
            reader.close();
        }
        return lines;
    }

    private static String sha256(String s) throws Exception {
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(s.getBytes(UTF_8));
        StringBuilder sb = new StringBuilder();
        for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    static void check(boolean ok, String what) {
        checks++;
        if (!ok) failures.add(what);
    }

    static void eq(Object expected, Object actual, String what) {
        checks++;
        boolean ok = expected == null ? actual == null : expected.equals(actual);
        if (!ok) {
            String e = String.valueOf(expected);
            String a = String.valueOf(actual);
            int i = 0;
            while (i < e.length() && i < a.length() && e.charAt(i) == a.charAt(i)) i++;
            failures.add(what + ": differs at " + i + ": expected ..." + snippet(e, i) + " got ..." + snippet(a, i));
        }
    }

    private static String snippet(String s, int i) {
        return s.substring(Math.max(0, i - 20), Math.min(s.length(), i + 60));
    }
}
