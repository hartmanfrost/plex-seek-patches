package app.plexseek.extension;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static app.plexseek.extension.AudioCodecRewriterTest.check;
import static app.plexseek.extension.AudioCodecRewriterTest.eq;

/**
 * Tests of the byte limit of the back buffer (PlexBuffers.backBufferDiscardUs): the rule on its own,
 * then a simulation of loading, playback and discarding with the rules of Plex 2026.24.1.
 *
 * Load control (m15.shouldContinueLoading): loads until the allocated bytes reach the target T,
 * then refuses until they fall to T - max(T/4, 4 MiB). While refusing, with less than 500 ms
 * buffered it loads anyway up to T + max(T/4, 4 MiB).
 * ExoPlayerImplInternal: every 10 ms tick it asks the load control, and when that refuses with less
 * than the escape threshold buffered (media3 500 ms, 8 s with the patch) and a back buffer is
 * configured, discards everything behind the position and asks again. Then it discards each queue to
 * position - back buffer, from the keyframe at or before it.
 * SampleQueue.discardTo: as media3, with the patch's hook (PlexBuffers) called under the "lock".
 * Renderers: the decoder and audio sink hold DECODER_LEAD_US ahead of the position; playback starts
 * with START_US more than that, freezes when no more than that is buffered and resumes at REBUFFER_US,
 * the patch's defaults.
 *
 * The buffered duration counts what the decoders hold, so with a 0.6 s pipeline a frozen player
 * reports more than 500 ms buffered: neither Plex's 500 ms valve nor media3's escape opens. That is
 * the modelled cause of a stall with a full back buffer; the device's own decoder depth is not known.
 * The freezes of the old release here depend on DECODER_LEAD_US being above 500 ms, and the profiles
 * named after the two stalls seen on the device do not freeze it: the model does not reproduce
 * those stalls, so their cause stays unverified. The pass criteria compare the patched player with
 * Plex's own (STOCK) on the same profile and link, not with an absolute number.
 */
final class BackBufferSimulationTest {
    private BackBufferSimulationTest() {
    }

    private static final long MIB = 1024L * 1024L;
    private static final long SEGMENT = 64L * 1024L;
    private static final long TICK_US = 10000L;
    private static final long DECODER_LEAD_US = 600000L;
    private static final long START_US = 500000L;
    private static final long REBUFFER_US = 3000000L;
    private static final long VALVE_US = 500000L;
    private static final long STOCK_ESCAPE_US = 500000L;
    private static final long PATCHED_ESCAPE_US = 8000000L;
    private static final long FRAME_US = 41667L;
    private static final long AUDIO_FRAME_US = 20000L;

    static void run() {
        rule();
        simulations();
    }

    // ---- The rule on its own. ----

    private static void rule() {
        // Ten samples of 1 MiB at 0..9 s, keyframes at 0, 3 and 6 s, position 6.5 s:
        // seven behind (0..6), three ahead (7..9). The floor of 2 MiB behind is below all of it.
        long[] times = new long[10];
        long[] offsets = new long[10];
        int[] sizes = new int[10];
        int[] flags = new int[10];
        for (int i = 0; i < 10; i++) {
            times[i] = i * 1000000L;
            offsets[i] = 5000 + i * MIB;
            sizes[i] = (int) MIB;
            flags[i] = i % 3 == 0 ? 1 : 0;
        }
        long position = 6500000L;
        // 7 MiB behind, 3 ahead: the oldest keyframe with at most 3 MiB behind is the one at 6 s.
        eq(6000000L, PlexBuffers.byteLimitedDiscardUs(-1000000L, position, times, offsets, sizes, flags, 10, 0, 10),
                "rule: oldest keyframe that keeps at most the bytes ahead");
        // ExoPlayer's own time is later than that keyframe: it stays.
        eq(6200000L, PlexBuffers.byteLimitedDiscardUs(6200000L, position, times, offsets, sizes, flags, 10, 0, 10),
                "rule: a later time of ExoPlayer is kept");
        // Position 2.5 s: 3 MiB behind, 7 ahead: nothing to trim.
        eq(-500000L, PlexBuffers.byteLimitedDiscardUs(-500000L, 2500000L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: few bytes behind, unchanged");
        // Position 9.5 s: 10 MiB behind, nothing ahead, 2 MiB allowed: no keyframe qualifies.
        eq(PlexBuffers.KEEP_NOTHING, PlexBuffers.byteLimitedDiscardUs(0L, 9500000L, times, offsets, sizes, flags,
                10, 0, 10), "rule: nothing ahead keeps nothing");
        // Position 7.5 s: 8 MiB behind, 2 ahead; the keyframe at 6 s keeps 2 MiB: allowed.
        eq(6000000L, PlexBuffers.byteLimitedDiscardUs(0L, 7500000L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: equal bytes behind and ahead are allowed");
        // Position 8.5 s: 9 MiB behind, 1 ahead, 2 allowed; from 6 s 3 MiB would stay: none qualifies.
        eq(PlexBuffers.KEEP_NOTHING, PlexBuffers.byteLimitedDiscardUs(0L, 8500000L, times, offsets, sizes, flags,
                10, 0, 10), "rule: a keyframe too far back keeps nothing");
        eq(0L, PlexBuffers.byteLimitedDiscardUs(0L, 5000000L, times, offsets, sizes, flags, 10, 0, 0),
                "rule: empty queue unchanged");
        eq(-7000000L, PlexBuffers.byteLimitedDiscardUs(-7000000L, -6000000L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: nothing behind unchanged");

        // The same samples in a ring of 16 starting at index 12.
        long[] ringTimes = new long[16];
        long[] ringOffsets = new long[16];
        int[] ringSizes = new int[16];
        int[] ringFlags = new int[16];
        for (int i = 0; i < 10; i++) {
            int index = (12 + i) % 16;
            ringTimes[index] = times[i];
            ringOffsets[index] = offsets[i];
            ringSizes[index] = sizes[i];
            ringFlags[index] = flags[i];
        }
        eq(6000000L, PlexBuffers.byteLimitedDiscardUs(-1000000L, position, ringTimes, ringOffsets, ringSizes,
                ringFlags, 16, 12, 10), "rule: ring that wraps");

        // The stateful entry: unchanged outside a bracketed discard, the rule inside it.
        eq(-1000000L, PlexBuffers.backBufferDiscardUs(-1000000L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: outside the playback discard unchanged");
        check(PlexBuffers.backBufferToKeyframe(true), "rule: outside the playback discard keyframe kept");
        PlexBuffers.beginBackBufferDiscard(-1000000L, 7500000L);
        eq(6000000L, PlexBuffers.backBufferDiscardUs(-1000000L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: inside the playback discard");
        check(PlexBuffers.backBufferToKeyframe(true), "rule: keyframe kept when one qualifies");
        PlexBuffers.endBackBufferDiscard();
        PlexBuffers.beginBackBufferDiscard(0L, 9500000L);
        eq(9500000L, PlexBuffers.backBufferDiscardUs(0L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: keep nothing discards to the position");
        check(!PlexBuffers.backBufferToKeyframe(true), "rule: keep nothing drops the keyframe alignment");
        // A broken table (offsets too short) keeps nothing as well.
        eq(9500000L, PlexBuffers.backBufferDiscardUs(0L, times, new long[1], sizes, flags, 10, 0, 10),
                "rule: failure discards to the position");
        check(!PlexBuffers.backBufferToKeyframe(true), "rule: failure drops the keyframe alignment");
        PlexBuffers.endBackBufferDiscard();
        eq(0L, PlexBuffers.backBufferDiscardUs(0L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: after the playback discard unchanged");
        check(PlexBuffers.backBufferToKeyframe(true), "rule: after the playback discard keyframe kept");

        // An exception between begin and end: the end never runs. Only a discard to exactly the
        // bracketed time follows the rule; ExoPlayer's escape (to the position, 9.5 s) and a seek's
        // discard (another time) stay as asked, and the next begin replaces the state.
        PlexBuffers.beginBackBufferDiscard(0L, 9500000L);
        eq(9500000L, PlexBuffers.backBufferDiscardUs(9500000L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: end skipped, the escape discard is unchanged");
        check(PlexBuffers.backBufferToKeyframe(false) == false && PlexBuffers.backBufferToKeyframe(true),
                "rule: end skipped, the escape keeps its keyframe argument");
        eq(-3000000L, PlexBuffers.backBufferDiscardUs(-3000000L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: end skipped, a seek discard is unchanged");
        check(PlexBuffers.backBufferToKeyframe(true), "rule: end skipped, a seek discard keeps the keyframe");
        PlexBuffers.beginBackBufferDiscard(-1000000L, 7500000L);
        eq(6000000L, PlexBuffers.backBufferDiscardUs(-1000000L, times, offsets, sizes, flags, 10, 0, 10),
                "rule: the next begin replaces the state");
        PlexBuffers.endBackBufferDiscard();

        // The floor: a subtitle queue, cues of 200 bytes every 4 s up to 76 s, nothing ahead of the
        // position 80 s during a pause in the dialogue, back buffer 60 s. Nothing is trimmed, so a
        // rewind of 10 s (or 60 s) finds every cue.
        Queue text = new Queue();
        for (int cue = 0; cue <= 76; cue += 4) text.commit(cue * 1000000L, cue * 1000000L, 200, true);
        text.readPosition = text.length;
        PlexBuffers.beginBackBufferDiscard(20000000L, 60000000L);
        text.discardTo(20000000L, true, true);
        PlexBuffers.endBackBufferDiscard();
        eq(20000000L, text.oldestTimeUs(), "floor: a subtitle queue keeps its cues of the back buffer");
        check(text.countFrom(70000000L) == 2, "floor: the cues of the last 10 s stay: " + text.countFrom(70000000L));
    }

    // ---- Simulation. ----

    enum Variant {
        /** Plex: no back buffer. */
        STOCK(false, false, STOCK_ESCAPE_US),
        /** The release that stalled: a back buffer fixed in time, media3's 500 ms escape. */
        OLD(true, false, STOCK_ESCAPE_US),
        /** OLD with only the 8 s escape. */
        ESCAPE_ONLY(true, false, PATCHED_ESCAPE_US),
        /** OLD with only the byte limit. */
        BYTES_ONLY(true, true, STOCK_ESCAPE_US),
        /** This release: byte limit and 8 s escape. */
        NEW(true, true, PATCHED_ESCAPE_US);

        final boolean backBuffer;
        final boolean byteLimit;
        final long escapeUs;

        Variant(boolean backBuffer, boolean byteLimit, long escapeUs) {
            this.backBuffer = backBuffer;
            this.byteLimit = byteLimit;
            this.escapeUs = escapeUs;
        }
    }

    /** Video bitrate segments: {seconds, Mbit/s}. */
    static final class Profile {
        final String name;
        final long targetBytes;
        final long halvedAtUs;
        final int buildBitrateKbps;
        final int gopFrames;
        final double audioMbps;
        final double disabledAudioMbps;
        final double[][] segments;

        Profile(String name, long targetBytes, long halvedAtUs, int buildBitrateKbps, int gopFrames,
                double audioMbps, double disabledAudioMbps, double[][] segments) {
            this.name = name;
            this.targetBytes = targetBytes;
            this.halvedAtUs = halvedAtUs;
            this.buildBitrateKbps = buildBitrateKbps;
            this.gopFrames = gopFrames;
            this.audioMbps = audioMbps;
            this.disabledAudioMbps = disabledAudioMbps;
            this.segments = segments;
        }

        long durationUs() {
            double seconds = 0;
            for (double[] segment : segments) seconds += segment[0];
            return (long) (seconds * 1000000L);
        }

        double videoMbpsAt(long timeUs) {
            double seconds = timeUs / 1000000.0;
            for (double[] segment : segments) {
                if (seconds < segment[0]) return segment[1];
                seconds -= segment[0];
            }
            return segments[segments.length - 1][1];
        }
    }

    private static double[][] alternate(double a, double b, double every, double total) {
        List<double[]> list = new ArrayList<double[]>();
        for (double t = 0; t < total; t += every) list.add(new double[] {every, list.size() % 2 == 0 ? a : b});
        return list.toArray(new double[0][]);
    }

    private static double[][] concat(double[][]... parts) {
        List<double[]> list = new ArrayList<double[]>();
        for (double[][] part : parts) for (double[] segment : part) list.add(segment);
        return list.toArray(new double[0][]);
    }

    private static double[][] seg(double seconds, double mbps) {
        return new double[][] {{seconds, mbps}};
    }

    private static final int AVERAGE_KBPS = 35241;

    private static List<Profile> profiles() {
        List<Profile> list = new ArrayList<Profile>();
        list.add(new Profile("stall 1: 20-30 then 50 Mbit/s for 25 s, T 243 MiB", 243 * MIB, -1, AVERAGE_KBPS, 24,
                4, 3, concat(alternate(20, 30, 20, 240), seg(25, 50), seg(120, 25))));
        list.add(new Profile("stall 2: 15-19 then 40 Mbit/s for 30 s, T 164 MiB", 164 * MIB, -1, AVERAGE_KBPS, 24,
                4, 3, concat(alternate(15, 19, 20, 240), seg(30, 40), seg(120, 17))));
        list.add(new Profile("stall 3: 25 then 50 Mbit/s, T 213 MiB, built at unknown bitrate", 213 * MIB, -1, 0,
                24, 4, 3, concat(seg(240, 25), seg(30, 50), seg(120, 25))));
        list.add(new Profile("128 Mbit/s for 60 s, T 164 MiB", 164 * MIB, -1, AVERAGE_KBPS, 24, 4, 3,
                concat(seg(180, 30), seg(60, 128), seg(120, 30))));
        list.add(new Profile("128 Mbit/s, 10 s GOP, T 164 MiB", 164 * MIB, -1, AVERAGE_KBPS, 240, 4, 3,
                concat(seg(180, 30), seg(60, 128), seg(120, 30))));
        list.add(new Profile("T 243 MiB halved at 150 s, then 60 Mbit/s", 243 * MIB, 150000000L, AVERAGE_KBPS, 24,
                4, 3, concat(seg(150, 31), seg(40, 60), seg(150, 30))));
        list.add(new Profile("busy behind, quiet ahead: 128 then 4 Mbit/s, T 164 MiB", 164 * MIB, -1, AVERAGE_KBPS,
                24, 4, 3, concat(seg(150, 30), seg(20, 128), seg(60, 4), seg(150, 40))));
        list.add(new Profile("4K remux 60-95 Mbit/s, T 164 MiB", 164 * MIB, -1, 70000, 24, 4, 3,
                concat(seg(120, 60), seg(40, 90), seg(60, 60), seg(40, 95), seg(120, 60))));
        return list;
    }

    // Pass criteria against Plex's own behaviour (STOCK) on the same profile and link.
    /** Least forward buffer while playing, as a share of Plex's, on a link faster than the film. */
    private static final double FAST_LINK_SHARE = 0.4;
    /** The same on a link slower than the busiest scenes, where Plex itself has no stall. */
    private static final double SLOW_LINK_SHARE = 0.2;
    private static final long FAST_LINK = 25000000L;
    private static final long[] SLOW_LINKS = {8000000L, 11000000L, 12500000L, 14000000L};

    private static void simulations() {
        List<Profile> profiles = profiles();
        System.out.println("Back buffer simulation at 25 MB/s (stalls / least buffered while playing after 30 s, in s):");
        for (Profile profile : profiles) {
            StringBuilder line = new StringBuilder("  " + profile.name + ":");
            Result stock = null;
            Result old = null;
            for (Variant variant : Variant.values()) {
                Result result = new Simulation(profile, variant, FAST_LINK).run();
                line.append(String.format(Locale.ROOT, " %s %d/%.1f", variant, result.stalls, result.minBufferedUs / 1e6));
                if (result.firstStallUs >= 0) {
                    line.append(String.format(Locale.ROOT, " (at %.0f s)", result.firstStallUs / 1e6));
                }
                if (variant == Variant.STOCK) stock = result;
                if (variant == Variant.OLD) old = result;
            }
            System.out.println(line);
            Result patched = new Simulation(profile, Variant.NEW, FAST_LINK).run();
            compare(profile.name + " at 25 MB/s", stock, patched, FAST_LINK_SHARE);
            if (profile.name.startsWith("stall 3") || profile.name.startsWith("128 Mbit/s for")
                    || profile.name.startsWith("T 243") || profile.name.startsWith("busy behind")) {
                check(old.stalls > 0, "simulation OLD stalls where expected: " + profile.name);
            }
        }

        // Links slower than the busiest scenes: the forward buffer gathered in quiet scenes has to
        // carry playback through them, and the back buffer takes part of the target from it.
        System.out.println("Slow links (stalls / least buffered, STOCK vs NEW):");
        for (Profile profile : profiles) {
            StringBuilder line = new StringBuilder("  " + profile.name + ":");
            for (long link : SLOW_LINKS) {
                Result stock = new Simulation(profile, Variant.STOCK, link).run();
                Result patched = new Simulation(profile, Variant.NEW, link).run();
                line.append(String.format(Locale.ROOT, " | %.1f MB/s %d/%.1f %d/%.1f", link / 1e6, stock.stalls,
                        stock.minBufferedUs / 1e6, patched.stalls, patched.minBufferedUs / 1e6));
                compare(profile.name + String.format(Locale.ROOT, " at %.1f MB/s", link / 1e6), stock, patched,
                        SLOW_LINK_SHARE);
            }
            System.out.println(line);
        }

        // Steady bitrates: the back buffer keeps its full length.
        System.out.println("Steady state (at the top of a fill / at the release point):");
        long[][] steady = {{164, 35000, 31}, {243, 35000, 31}, {164, 64000, 60}};
        for (long[] row : steady) {
            long target = row[0] * MIB;
            Profile profile = new Profile("steady", target, -1, (int) row[1], 24, 4, 0, seg(600, row[2]));
            Result result = new Simulation(profile, Variant.NEW, FAST_LINK).run();
            long capUs = PlexBuffers.backBufferUs(target, (int) row[1]);
            System.out.println(String.format(Locale.ROOT,
                    "  T %d MiB, %d Mbit/s, back buffer limit %.1f s: forward %.1f s %.0f MiB / %.1f s %.0f MiB, "
                            + "back %.1f s %.0f MiB / %.1f s %.0f MiB, stalls %d",
                    target / MIB, row[2] + 4, capUs / 1e6,
                    result.topForwardUs / 1e6, result.topForwardBytes / (double) MIB,
                    result.releaseForwardUs / 1e6, result.releaseForwardBytes / (double) MIB,
                    result.topBackUs / 1e6, result.topBackBytes / (double) MIB,
                    result.releaseBackUs / 1e6, result.releaseBackBytes / (double) MIB, result.stalls));
            String what = " at T " + row[0] + ", " + (row[2] + 4) + " Mbit/s";
            check(result.stalls == 0, "steady state: no stall" + what);
            check(Math.abs(result.releaseBackUs - capUs) <= 1100000L,
                    "steady state: full back buffer at the release point" + what);
            check(Math.abs(result.topBackUs - capUs) <= 1100000L, "steady state: full back buffer at the top" + what);
        }
    }

    /**
     * The patched player against Plex's on one run: no stall where Plex has none, at most a tenth
     * more (rounded up) where Plex stalls anyway, and, where Plex has no stall, a least forward
     * buffer of at least the given share of Plex's.
     */
    private static void compare(String what, Result stock, Result patched, double share) {
        int allowed = stock.stalls + (stock.stalls + 9) / 10;
        check(patched.stalls <= allowed, "simulation: stalls " + patched.stalls + " vs Plex " + stock.stalls + ": " + what);
        if (stock.stalls == 0) {
            check(patched.minBufferedUs >= share * stock.minBufferedUs, String.format(Locale.ROOT,
                    "simulation: least forward %.1f s vs Plex %.1f s: %s", patched.minBufferedUs / 1e6,
                    stock.minBufferedUs / 1e6, what));
        }
    }

    static final class Result {
        int stalls;
        long firstStallUs = -1;
        long minBufferedUs = Long.MAX_VALUE;
        long topForwardUs;
        long topForwardBytes;
        long topBackUs;
        long topBackBytes;
        long releaseForwardUs;
        long releaseForwardBytes;
        long releaseBackUs;
        long releaseBackBytes;
    }

    /** One track: its samples in decode order, and the queue holding the loaded ones. */
    static final class Track {
        final boolean enabled;
        final boolean video;
        final Queue queue = new Queue();
        long nextDecodeUs;
        int nextFrame;
        long gopBytes;

        Track(boolean enabled, boolean video) {
            this.enabled = enabled;
            this.video = video;
        }
    }

    /** media3's SampleQueue: a ring of sample metadata over one stream of sample bytes. */
    static final class Queue {
        int capacity = 1000;
        long[] times = new long[capacity];
        long[] decodeTimes = new long[capacity];
        long[] offsets = new long[capacity];
        int[] sizes = new int[capacity];
        int[] flags = new int[capacity];
        int first;
        int length;
        int readPosition;
        long writeOffset;
        long firstOffset;
        long largestQueuedUs = Long.MIN_VALUE;

        void commit(long timeUs, long decodeUs, int size, boolean keyframe) {
            if (length == capacity) {
                int newCapacity = capacity + 1000;
                long[] newTimes = new long[newCapacity];
                long[] newDecodeTimes = new long[newCapacity];
                long[] newOffsets = new long[newCapacity];
                int[] newSizes = new int[newCapacity];
                int[] newFlags = new int[newCapacity];
                for (int i = 0; i < length; i++) {
                    int index = (first + i) % capacity;
                    newTimes[i] = times[index];
                    newDecodeTimes[i] = decodeTimes[index];
                    newOffsets[i] = offsets[index];
                    newSizes[i] = sizes[index];
                    newFlags[i] = flags[index];
                }
                times = newTimes;
                decodeTimes = newDecodeTimes;
                offsets = newOffsets;
                sizes = newSizes;
                flags = newFlags;
                first = 0;
                capacity = newCapacity;
            }
            int index = (first + length) % capacity;
            times[index] = timeUs;
            decodeTimes[index] = decodeUs;
            offsets[index] = writeOffset;
            sizes[index] = size;
            flags[index] = keyframe ? 1 : 0;
            if (length == 0) firstOffset = writeOffset;
            writeOffset += size;
            length++;
            largestQueuedUs = Math.max(largestQueuedUs, timeUs);
        }

        /** Segments of 64 KiB the queue holds. */
        long allocatedBytes() {
            if (length == 0) return 0;
            return ((writeOffset + SEGMENT - 1) / SEGMENT - firstOffset / SEGMENT) * SEGMENT;
        }

        /** SampleQueue.discardTo as Plex 2026.24.1 runs it, with the patch's hook. */
        void discardTo(long timeUs, boolean toKeyframe, boolean stopAtReadPosition) {
            timeUs = PlexBuffers.backBufferDiscardUs(timeUs, times, offsets, sizes, flags, capacity, first, length);
            toKeyframe = PlexBuffers.backBufferToKeyframe(toKeyframe);
            if (length == 0 || timeUs < times[first]) return;
            int searchLength = stopAtReadPosition && readPosition != length ? readPosition + 1 : length;
            int count = findSampleBefore(first, searchLength, timeUs, toKeyframe);
            if (count == -1) return;
            first = (first + count) % capacity;
            length -= count;
            readPosition = Math.max(readPosition - count, 0);
            firstOffset = length == 0 ? writeOffset : offsets[first];
        }

        private int findSampleBefore(int start, int searchLength, long timeUs, boolean keyframe) {
            int result = -1;
            int index = start;
            for (int i = 0; i < searchLength && times[index] <= timeUs; i++) {
                if (!keyframe || (flags[index] & 1) != 0) {
                    result = i;
                    if (times[index] == timeUs) break;
                }
                index++;
                if (index == capacity) index = 0;
            }
            return result;
        }

        long bytesUpTo(long positionUs, boolean behind) {
            long bytes = 0;
            for (int i = 0; i < length; i++) {
                int index = (first + i) % capacity;
                if ((times[index] <= positionUs) == behind) bytes += sizes[index];
            }
            return bytes;
        }

        int countFrom(long timeUs) {
            int count = 0;
            for (int i = 0; i < length; i++) if (times[(first + i) % capacity] >= timeUs) count++;
            return count;
        }

        long oldestTimeUs() {
            long oldest = Long.MAX_VALUE;
            for (int i = 0; i < length; i++) oldest = Math.min(oldest, times[(first + i) % capacity]);
            return oldest;
        }
    }

    static final class Simulation {
        final Profile profile;
        final Variant variant;
        final long bytesPerSecond;
        final Track video = new Track(true, true);
        final Track audio = new Track(true, false);
        final Track disabledAudio = new Track(false, false);
        final Track[] tracks;
        long targetBytes;
        boolean latched;
        long positionUs;
        long loadBudget;
        boolean playing;
        boolean started;
        final long capUs;
        final Result result = new Result();
        int cycles;

        final long escapeUs;

        Simulation(Profile profile, Variant variant, long bytesPerSecond) {
            this(profile, variant, bytesPerSecond, variant.escapeUs);
        }

        Simulation(Profile profile, Variant variant, long bytesPerSecond, long escapeUs) {
            this.profile = profile;
            this.variant = variant;
            this.escapeUs = escapeUs;
            this.bytesPerSecond = bytesPerSecond;
            this.targetBytes = profile.targetBytes;
            this.tracks = profile.disabledAudioMbps > 0 ? new Track[] {video, audio, disabledAudio}
                    : new Track[] {video, audio};
            this.capUs = variant.backBuffer ? PlexBuffers.backBufferUs(profile.targetBytes, profile.buildBitrateKbps) : 0;
        }

        Result run() {
            long durationUs = profile.durationUs();
            long endTick = durationUs / TICK_US + 6000;
            for (long tick = 0; tick < endTick && positionUs < durationUs - 1000000L; tick++) {
                long now = tick * TICK_US;
                if (profile.halvedAtUs >= 0 && now == profile.halvedAtUs) targetBytes /= 2;
                boolean loadingDone = loadingDone(durationUs);

                // updatePeriods -> maybeContinueLoading.
                boolean load = !loadingDone && shouldContinueLoadingWithEscape();
                if (load) {
                    loadBudget += bytesPerSecond * TICK_US / 1000000L;
                    while (loadBudget > 0 && !loadingDone(durationUs)) loadBudget -= writeNextSample();
                } else {
                    loadBudget = 0;
                }

                // Renderers.
                long buffered = bufferedUs();
                boolean dataLeft = !loadingDone(durationUs);
                if (!started) {
                    // The first frame is out once the pipeline holds its lead and START_US more.
                    if (buffered >= DECODER_LEAD_US + START_US || !dataLeft) started = playing = true;
                } else if (playing) {
                    if (buffered <= DECODER_LEAD_US && dataLeft) {
                        playing = false;
                        result.stalls++;
                    }
                } else if (buffered >= REBUFFER_US || !dataLeft) {
                    playing = true;
                }
                if (playing) {
                    positionUs += TICK_US;
                    // After the first fill: the start itself begins with little buffered.
                    if (dataLeft && positionUs > 30000000L) {
                        result.minBufferedUs = Math.min(result.minBufferedUs, bufferedUs());
                    }
                } else if (started && result.firstStallUs < 0) {
                    result.firstStallUs = positionUs;
                }
                for (Track track : tracks) {
                    if (track.enabled) track.queue.readPosition = readPosition(track.queue);
                }

                // doSomeWork's discard, bracketed by the patch.
                if (variant.byteLimit) PlexBuffers.beginBackBufferDiscard(positionUs - capUs, capUs);
                for (Track track : tracks) track.queue.discardTo(positionUs - capUs, variant.backBuffer, track.enabled);
                if (variant.byteLimit) PlexBuffers.endBackBufferDiscard();
            }
            if (result.minBufferedUs == Long.MAX_VALUE) result.minBufferedUs = 0;
            if (cycles > 0) {
                result.topForwardUs /= cycles;
                result.topForwardBytes /= cycles;
                result.topBackUs /= cycles;
                result.topBackBytes /= cycles;
                result.releaseForwardUs /= cycles;
                result.releaseForwardBytes /= cycles;
                result.releaseBackUs /= cycles;
                result.releaseBackBytes /= cycles;
            }
            return result;
        }

        private boolean loadingDone(long durationUs) {
            for (Track track : tracks) if (track.nextDecodeUs < durationUs) return false;
            return true;
        }

        /** ExoPlayerImplInternal's continue-loading check with its escape. */
        private boolean shouldContinueLoadingWithEscape() {
            long buffered = bufferedUs();
            boolean load = shouldContinueLoading(buffered);
            if (!load && buffered < escapeUs && variant.backBuffer) {
                for (Track track : tracks) track.queue.discardTo(positionUs, false, track.enabled);
                load = shouldContinueLoading(buffered);
            }
            return load;
        }

        /** m15.shouldContinueLoading. */
        private boolean shouldContinueLoading(long bufferedUs) {
            long allocated = allocatedBytes();
            long margin = Math.max(targetBytes / 4, 4 * MIB);
            if (latched) {
                if (allocated <= Math.max(targetBytes - margin, 0)) {
                    latched = false;
                    record(false);
                }
            } else if (allocated >= targetBytes) {
                latched = true;
                record(true);
            }
            if (!latched) return true;
            if (bufferedUs >= VALVE_US) return false;
            return allocated < targetBytes + margin;
        }

        /** Forward and back buffer when the latch closes (top of a fill) or opens (release point). */
        private void record(boolean top) {
            if (positionUs < 120000000L || profile.disabledAudioMbps > 0) return;
            long forwardBytes = 0;
            long backBytes = 0;
            for (Track track : tracks) {
                forwardBytes += track.queue.bytesUpTo(positionUs, false);
                backBytes += track.queue.bytesUpTo(positionUs, true);
            }
            long backUs = positionUs - video.queue.oldestTimeUs();
            if (top) {
                cycles++;
                result.topForwardUs += bufferedUs();
                result.topForwardBytes += forwardBytes;
                result.topBackUs += backUs;
                result.topBackBytes += backBytes;
            } else if (cycles > 0) {
                result.releaseForwardUs += bufferedUs();
                result.releaseForwardBytes += forwardBytes;
                result.releaseBackUs += backUs;
                result.releaseBackBytes += backBytes;
            }
        }

        private long allocatedBytes() {
            long bytes = 0;
            for (Track track : tracks) bytes += track.queue.allocatedBytes();
            return bytes;
        }

        /** The minimum over the enabled tracks of the largest queued time, minus the position. */
        private long bufferedUs() {
            long buffered = Long.MAX_VALUE;
            for (Track track : tracks) {
                if (!track.enabled) continue;
                long largest = track.queue.largestQueuedUs;
                buffered = Math.min(buffered, largest == Long.MIN_VALUE ? 0 : largest - positionUs);
            }
            return Math.max(buffered, 0);
        }

        /** Samples handed to the decoder: decode time up to the decoder lead. */
        private int readPosition(Queue queue) {
            int read = queue.readPosition;
            while (read < queue.length && queue.decodeTimes[(queue.first + read) % queue.capacity]
                    <= positionUs + DECODER_LEAD_US) {
                read++;
            }
            return read;
        }

        /** Writes the track's next sample in decode order, interleaved by decode time. */
        private long writeNextSample() {
            Track next = null;
            for (Track track : tracks) if (next == null || track.nextDecodeUs < next.nextDecodeUs) next = track;
            if (next.video) {
                int frame = next.nextFrame;
                int inGop = frame % profile.gopFrames;
                if (inGop == 0) {
                    double mbps = profile.videoMbpsAt(frame * FRAME_US);
                    next.gopBytes = (long) (mbps * 1000000 / 8 * profile.gopFrames * FRAME_US / 1e6);
                }
                // Keyframe 5 parts, others 1; P B B groups shown in presentation order 2 0 1.
                int parts = profile.gopFrames - 1 + 5;
                int size = (int) (next.gopBytes * (inGop == 0 ? 5 : 1) / parts);
                int presentation = inGop == 0 ? frame : reordered(frame, inGop);
                next.queue.commit(presentation * FRAME_US, frame * FRAME_US, size, inGop == 0);
                next.nextFrame++;
                next.nextDecodeUs = next.nextFrame * FRAME_US;
                return size;
            }
            double mbps = next == audio ? profile.audioMbps : profile.disabledAudioMbps;
            int size = (int) (mbps * 1000000 / 8 * AUDIO_FRAME_US / 1e6);
            next.queue.commit(next.nextDecodeUs, next.nextDecodeUs, size, true);
            next.nextDecodeUs += AUDIO_FRAME_US;
            return size;
        }

        private int reordered(int frame, int inGop) {
            int group = (inGop - 1) / 3;
            int inGroup = (inGop - 1) % 3;
            int groupStart = frame - inGroup;
            int groupFrames = Math.min(3, profile.gopFrames - 1 - group * 3);
            if (groupFrames < 3) return frame;
            return groupStart + (inGroup == 0 ? 2 : inGroup - 1);
        }
    }
}
