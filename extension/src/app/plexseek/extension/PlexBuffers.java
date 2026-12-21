package app.plexseek.extension;

import java.io.BufferedReader;
import java.io.FileReader;

/**
 * Sizes Plex's player buffers from the memory that is free right now.
 *
 * Called by code the patches add to Plex. Uses only java.* so it builds without the Android SDK.
 *
 * Plex buffers media in two places, one after the other:
 *   network -> native demuxer cache (a ring of container bytes) -> demuxer -> ExoPlayer sample queues
 * Both are sized here from one budget: (MemAvailable - reserve) * share.
 *
 * The opt*() methods are placeholders: the patch replaces their bodies with the option values.
 */
@SuppressWarnings("unused")
public final class PlexBuffers {
    private PlexBuffers() {
    }

    private static final long MIB = 1024L * 1024L;
    // ExoPlayer's allocator hands out 64 KiB segments.
    private static final long SEGMENT = 64L * 1024L;
    // Never go below this, or playback has nothing to ride out a network hiccup.
    private static final long MIN_TARGET_BYTES = 24L * MIB;
    // Bitrate Plex itself assumes while the real one is unknown, in Kibit/s.
    private static final int ASSUMED_BITRATE_KBPS = 10000;

    private static volatile int lastBitrateKbps;
    private static volatile int lastTier = -1;

    // What the hooks handed out last, and what the process used before it had any buffers.
    // A player that is rebuilt mid film (another audio track, another quality) sizes its buffers
    // while the buffers of the previous one are still allocated. Without counting those as free
    // again, the new player would get less than the one it replaces.
    private static volatile long grantedRingBytes;
    private static volatile long grantedTargetBytes;
    private static volatile long residentBaselineBytes = -1;
    private static volatile long heapBaselineBytes = -1;
    private static volatile long memAvailableBytes = -1;
    private static volatile long memAvailableReadAt;

    // ---- Options, replaced by the patch. ----

    /** Memory left to the rest of the system, in MiB. */
    private static int optReserveMb() {
        return 400;
    }

    /** Share of the memory above the reserve that buffers may use, in percent. */
    private static int optRamSharePercent() {
        return 50;
    }

    /** Share of the free Java heap the sample queues may use, in percent. */
    private static int optHeapSharePercent() {
        return 50;
    }

    /** Upper limit of the sample queues, in MiB. */
    private static int optMaxSampleBufferMb() {
        return 384;
    }

    /** Media the sample queues should hold when memory allows, in seconds. */
    private static int optTargetSeconds() {
        return 180;
    }

    /** Longest back buffer, in milliseconds. 0 keeps Plex's behaviour (none). */
    private static int optBackBufferMaxMs() {
        return 60000;
    }

    /** Share of the sample queue budget the back buffer may use, in percent. */
    private static int optBackBufferSharePercent() {
        return 33;
    }

    // Capacity of the native demuxer cache per tier, in MiB. These are Plex's own sizes; the
    // native patch replaces them together with the table in the library.

    private static int optDemuxCacheLargeMb() {
        return 50;
    }

    private static int optDemuxCacheMediumMb() {
        return 32;
    }

    private static int optDemuxCacheSmallMb() {
        return 20;
    }

    private static int demuxCacheMb(int tier) {
        return tier <= 0 ? optDemuxCacheLargeMb() : tier == 1 ? optDemuxCacheMediumMb() : optDemuxCacheSmallMb();
    }

    // ---- Hooks. ----

    /**
     * Picks the tier of the native demuxer cache from free memory instead of the device class.
     *
     * @param stockTier The tier Plex chose: 0 above 192 MiB memory class, 1 above 128, else 2,
     *                  one higher after recent memory pressure.
     */
    public static int demuxCacheTier(int stockTier) {
        int tier = stockTier;
        try {
            long budget = budgetBytes();
            if (budget >= 0) {
                // A tier fits when its ring leaves at least half as much again for the sample queues.
                if (budget >= demuxCacheMb(0) * MIB * 3 / 2) {
                    tier = 0;
                } else if (budget >= demuxCacheMb(1) * MIB * 3 / 2) {
                    tier = 1;
                } else {
                    tier = 2;
                }
            }
            log("demux cache tier " + tier + " (stock " + stockTier + "), budget " + mib(budget)
                    + ", own buffers counted as free " + mib(ownResidentBytes()));
        } catch (Throwable t) {
            tier = stockTier;
        }
        lastTier = tier;
        grantedRingBytes = demuxCacheMb(tier) * MIB;
        return tier;
    }

    /** Remembers the bitrate the next {@link #targetBufferBytes(long)} call is for, in Kibit/s. */
    public static void setBitrate(int bitrateKbps) {
        lastBitrateKbps = bitrateKbps;
    }

    /**
     * Replaces the byte budget of the ExoPlayer sample queues.
     *
     * @param stock What Plex calculated: 120 s of media, at most 20 % of the memory class and 140 MiB.
     */
    public static long targetBufferBytes(long stock) {
        try {
            int bitrate = Math.max(lastBitrateKbps, ASSUMED_BITRATE_KBPS);
            long wanted = bitrate * 1024L / 8L * optTargetSeconds();

            // The sample queues are byte[] on the Java heap.
            Runtime runtime = Runtime.getRuntime();
            long heapUsed = runtime.totalMemory() - runtime.freeMemory();
            long heapFree = runtime.maxMemory() - heapUsed;
            if (heapBaselineBytes < 0) heapBaselineBytes = heapUsed;
            // Heap the previous buffer still holds and gives back once its player is released.
            long heapReclaimable = clamp(heapUsed - heapBaselineBytes, 0, grantedTargetBytes);
            long heapLimit = (heapFree + heapReclaimable) * optHeapSharePercent() / 100L;

            long target = Math.min(Math.min(wanted, heapLimit), optMaxSampleBufferMb() * MIB);

            long budget = budgetBytes();
            if (budget >= 0) {
                // The native ring is allocated already but not filled, so it is still counted as free.
                long ring = lastTier >= 0 ? demuxCacheMb(lastTier) * MIB : 0;
                target = Math.min(target, budget - ring);
            }

            target = Math.max(target, Math.min(stock, MIN_TARGET_BYTES));
            target = Math.max(target / SEGMENT, 256L) * SEGMENT;
            // Callers narrow the result to int.
            target = Math.min(target, 1024L * MIB);

            log("sample buffer " + (target / MIB) + " MiB (stock " + (stock / MIB) + " MiB), bitrate "
                    + lastBitrateKbps + " kbps, heap free " + (heapFree / MIB) + " MiB + "
                    + (heapReclaimable / MIB) + " MiB reclaimable, budget " + mib(budget));
            grantedTargetBytes = target;
            return target;
        } catch (Throwable t) {
            return stock;
        }
    }

    /**
     * Longest back buffer in microseconds. Called only when the back buffer option is above 0.
     *
     * The back buffer counts against the same byte budget as the forward buffer, so it is limited
     * to a share of that budget at the bitrate the load control knows. ExoPlayer asks once, when the
     * player is built, so that is the film's average bitrate (10 Mbit/s while it is still unknown)
     * and the budget of that moment. It is only the upper limit: while playing, the sample queues
     * keep no more bytes behind the playback position than they hold ahead of it (see
     * {@link #backBufferDiscardUs}).
     */
    public static long backBufferUs(long targetBufferBytes, int bitrateKbps) {
        try {
            long maxMs = optBackBufferMaxMs();
            if (maxMs <= 0 || targetBufferBytes <= 0) return 0;
            long bytesPerSecond = Math.max(bitrateKbps, ASSUMED_BITRATE_KBPS) * 1024L / 8L;
            long budgetMs = targetBufferBytes * optBackBufferSharePercent() / 100L * 1000L / bytesPerSecond;
            return Math.min(maxMs, budgetMs) * 1000L;
        } catch (Throwable t) {
            return 0;
        }
    }

    // ---- Back buffer limited by bytes. ----
    //
    // ExoPlayer drops played samples by time only: every playback tick it calls
    // discardBuffer(position - backBuffer, toKeyframe) and each sample queue keeps the samples from
    // the keyframe at or before that time. The patch brackets that one call with
    // beginBackBufferDiscard/endBackBufferDiscard, and SampleQueue.discardTo, while it holds the
    // queue's lock, asks backBufferDiscardUs how far to discard. The answer keeps no more bytes
    // behind the position than the queue holds ahead of it, and no more seconds, but never trims a
    // queue below BACK_BUFFER_FLOOR_BYTES behind. The sizes come from the queue's own sample table,
    // so nothing is counted on the loading thread.

    private static final int BUFFER_FLAG_KEY_FRAME = 1;
    /** Returned by byteLimitedDiscardUs when no keyframe is recent enough: keep nothing behind. */
    static final long KEEP_NOTHING = Long.MIN_VALUE;

    /**
     * Bytes behind the position a queue may always keep. A subtitle queue holds a few KiB for a
     * whole film and often nothing ahead during a pause in the dialogue; without this floor a rewind
     * would find its cues gone. Each queue adds at most this much to the allocated bytes.
     */
    static final long BACK_BUFFER_FLOOR_BYTES = 2L * 1024L * 1024L;

    private static final int STATE_BACK_BUFFER_US = 0;
    private static final int STATE_DROP_KEYFRAME = 1;
    private static final int STATE_DISCARD_US = 2;

    // Per playback thread, so two players never mix their state. Allocated once per thread.
    private static final ThreadLocal<long[]> DISCARD_STATE = new ThreadLocal<long[]>() {
        @Override
        protected long[] initialValue() {
            return new long[3];
        }
    };

    /**
     * ExoPlayer is about to call discardBuffer(discardUs, ...) with this back buffer, in
     * microseconds. Only discards to exactly discardUs on this thread follow the rule, so a bracket
     * whose end was skipped by an exception affects no other discard; the next begin replaces it.
     */
    public static void beginBackBufferDiscard(long discardUs, long backBufferUs) {
        try {
            long[] state = DISCARD_STATE.get();
            state[STATE_BACK_BUFFER_US] = backBufferUs;
            state[STATE_DISCARD_US] = discardUs;
            state[STATE_DROP_KEYFRAME] = 0;
        } catch (Throwable ignored) {
            // The queues then discard as ExoPlayer asked.
        }
    }

    /** The discard of the playback tick is over. */
    public static void endBackBufferDiscard() {
        try {
            DISCARD_STATE.get()[STATE_BACK_BUFFER_US] = 0;
        } catch (Throwable ignored) {
            // Nothing to do.
        }
    }

    /**
     * The time SampleQueue.discardTo discards to instead of timeUs. Called with the queue's lock
     * held, on the playback thread, with the queue's sample table (a ring of capacity entries,
     * length of them used from index first).
     *
     * Outside the bracketed discard, and for any time other than the bracketed one, it returns
     * timeUs. A media period that shifts time (media3's TimeOffsetMediaPeriod, made only for a
     * non-zero offset) therefore keeps the time-only back buffer. Inside the bracket, the position is
     * timeUs plus the back buffer of the call.
     * When a keyframe allows it, the result is the time of the oldest keyframe from which the
     * samples behind the position are no more bytes than those after it, never below timeUs.
     * Otherwise it is the position, and backBufferToKeyframe makes the queue drop the keyframe
     * alignment, so nothing played stays. Any failure also keeps nothing behind.
     */
    public static long backBufferDiscardUs(long timeUs, long[] timesUs, long[] offsets, int[] sizes,
            int[] flags, int capacity, int first, int length) {
        long[] state;
        try {
            state = DISCARD_STATE.get();
            state[STATE_DROP_KEYFRAME] = 0;
        } catch (Throwable t) {
            return timeUs;
        }
        long backBufferUs = state[STATE_BACK_BUFFER_US];
        if (backBufferUs <= 0 || timeUs != state[STATE_DISCARD_US]) return timeUs;
        long positionUs = timeUs + backBufferUs;
        try {
            long result = byteLimitedDiscardUs(timeUs, positionUs, timesUs, offsets, sizes, flags, capacity,
                    first, length);
            if (result != KEEP_NOTHING) return result;
        } catch (Throwable ignored) {
            // Keep nothing behind, as Plex does.
        }
        state[STATE_DROP_KEYFRAME] = 1;
        return positionUs;
    }

    /** The toKeyframe argument the queue goes on with, after backBufferDiscardUs. */
    public static boolean backBufferToKeyframe(boolean toKeyframe) {
        try {
            return toKeyframe && DISCARD_STATE.get()[STATE_DROP_KEYFRAME] == 0;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * The rule itself, without state. Samples behind are those up to the first one, in queue
     * order, after positionUs; their bytes are the span of the queue's byte offsets.
     *
     * A queue with at most BACK_BUFFER_FLOOR_BYTES behind is left alone. Otherwise what stays behind
     * may be as many bytes as ahead (or the floor, if that is more), and no longer than the queue
     * reaches ahead of the position. The time limit matters when the link is slower than the media:
     * a busy scene just played can then hold more seconds than are left ahead in fewer bytes.
     *
     * @return timeUs when it already keeps little enough, the time of the oldest keyframe that
     *     does (at least timeUs), or KEEP_NOTHING.
     */
    static long byteLimitedDiscardUs(long timeUs, long positionUs, long[] timesUs, long[] offsets, int[] sizes,
            int[] flags, int capacity, int first, int length) {
        if (length <= 0 || capacity <= 0) return timeUs;

        // The first sample after the position. Queue order is decode order, whose timestamps only
        // step back by a few frames, so a binary search lands on the boundary within them.
        int low = 0;
        int high = length;
        while (low < high) {
            int middle = (low + high) >>> 1;
            if (timesUs[ring(first, middle, capacity)] <= positionUs) low = middle + 1;
            else high = middle;
        }
        int boundary = low;
        if (boundary == 0) return timeUs;

        int last = ring(first, length - 1, capacity);
        long end = offsets[last] + sizes[last];
        long boundaryOffset = boundary < length ? offsets[ring(first, boundary, capacity)] : end;
        long ahead = end - boundaryOffset;
        long behind = boundaryOffset - offsets[ring(first, 0, capacity)];
        if (behind <= BACK_BUFFER_FLOOR_BYTES) return timeUs;

        long allowedBytes = Math.max(ahead, BACK_BUFFER_FLOOR_BYTES);
        long oldestAllowedUs = positionUs - Math.max(0, timesUs[last] - positionUs);
        boolean tooManyBytes = behind > allowedBytes;
        boolean tooLong = timesUs[ring(first, 0, capacity)] < oldestAllowedUs;
        if (!tooManyBytes && !tooLong) return timeUs;

        // The oldest sample that may stay.
        int from = 0;
        if (tooManyBytes) {
            long keepFrom = boundaryOffset - allowedBytes;
            low = 0;
            high = boundary;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (offsets[ring(first, middle, capacity)] < keepFrom) low = middle + 1;
                else high = middle;
            }
            from = low;
        }
        if (tooLong) {
            low = from;
            high = boundary;
            while (low < high) {
                int middle = (low + high) >>> 1;
                if (timesUs[ring(first, middle, capacity)] < oldestAllowedUs) low = middle + 1;
                else high = middle;
            }
            from = low;
        }
        for (int i = from; i < boundary; i++) {
            int index = ring(first, i, capacity);
            if ((flags[index] & BUFFER_FLAG_KEY_FRAME) != 0) return Math.max(timeUs, timesUs[index]);
        }
        return KEEP_NOTHING;
    }

    private static int ring(int first, int i, int capacity) {
        int index = first + i;
        return index >= capacity ? index - capacity : index;
    }

    // ---- Memory. ----

    /** Bytes the buffers may use in total, or -1 when free memory cannot be read. */
    private static long budgetBytes() {
        long available = memAvailableBytes();
        if (available < 0) return -1;
        long budget = (available + ownResidentBytes() - optReserveMb() * MIB) * optRamSharePercent() / 100L;
        return Math.max(budget, 0);
    }

    /**
     * Memory this process took since the first hook call, at most what the hooks handed out:
     * the buffers of the current or the previous player. It is free again for a new player.
     */
    private static long ownResidentBytes() {
        long resident = residentBytes();
        if (resident < 0) return 0;
        if (residentBaselineBytes < 0) {
            residentBaselineBytes = resident;
            return 0;
        }
        return clamp(resident - residentBaselineBytes, 0, grantedRingBytes + grantedTargetBytes);
    }

    /** VmRSS of /proc/self/status, or -1. */
    private static long residentBytes() {
        return readKilobytes("/proc/self/status", "VmRSS:");
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(value, max));
    }

    /** MemAvailable of /proc/meminfo: what the kernel can hand out without swapping. */
    private static long memAvailableBytes() {
        long now = System.nanoTime();
        if (memAvailableBytes >= 0 && now - memAvailableReadAt < 2000000000L) return memAvailableBytes;

        long result = readKilobytes("/proc/meminfo", "MemAvailable:");
        memAvailableBytes = result;
        memAvailableReadAt = now;
        return result;
    }

    /** The value of a "Key:   123 kB" line of a /proc file in bytes, or -1. */
    private static long readKilobytes(String file, String key) {
        BufferedReader reader = null;
        try {
            reader = new BufferedReader(new FileReader(file), 1024);
            String line;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith(key)) continue;
                String digits = line.replaceAll("[^0-9]", "");
                return digits.length() > 0 ? Long.parseLong(digits) * 1024L : -1;
            }
        } catch (Throwable ignored) {
            // Leave -1: callers keep Plex's own sizes.
        } finally {
            try {
                if (reader != null) reader.close();
            } catch (Throwable ignored) {
                // Nothing to do.
            }
        }
        return -1;
    }

    private static String mib(long bytes) {
        return bytes < 0 ? "unknown" : (bytes / MIB) + " MiB";
    }

    private static void log(String message) {
        // Ends up in logcat with the tag System.out.
        System.out.println("PlexSeek: " + message);
    }
}
