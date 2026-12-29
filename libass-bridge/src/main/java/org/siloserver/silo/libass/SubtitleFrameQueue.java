package org.siloserver.silo.libass;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.function.Consumer;

/**
 * Thread-safe PTS-ordered lookahead queue with identity-deduplicated byte
 * accounting.
 *
 * <p>Static subtitles produce many consecutive frames sharing the exact same
 * {@link SubtitleFrame} reference. Tracking reference counts by object identity
 * ensures those shared frames are counted once toward the memory budget rather
 * than inflating queue memory artificially.
 */
final class SubtitleFrameQueue<T> {

    private static final class Entry<T> {
        final long ptsUs;
        final long assTimeMs;
        final T payload;
        final long payloadBytes;

        Entry(long ptsUs, long assTimeMs, T payload, long payloadBytes) {
            this.ptsUs = ptsUs;
            this.assTimeMs = assTimeMs;
            this.payload = payload;
            this.payloadBytes = Math.max(0L, payloadBytes);
        }
    }

    private final Consumer<T> releaser;
    private final ArrayDeque<Entry<T>> entries = new ArrayDeque<>();
    private final IdentityHashMap<T, Integer> identityCounts = new IdentityHashMap<>();
    private long uniqueBytes = 0L;
    private long generation = 0L;

    SubtitleFrameQueue(Consumer<T> releaser) {
        this.releaser = releaser;
    }

    synchronized long generation() {
        return generation;
    }

    /** Atomically advances the queue generation and releases every queued frame. */
    synchronized long invalidate() {
        generation++;
        clear();
        return generation;
    }

    /**
     * Atomically inserts a frame only if the queue is still at
     * {@code expectedGeneration}; otherwise releases {@code payload} via
     * {@code releaser} and returns {@code false}.
     */
    synchronized boolean offerIfGeneration(
            long expectedGeneration,
            long ptsUs,
            long assTimeMs,
            T payload,
            long payloadBytes
    ) {
        if (expectedGeneration != generation) {
            if (releaser != null && payload != null) {
                releaser.accept(payload);
            }
            return false;
        }
        offer(ptsUs, assTimeMs, payload, payloadBytes);
        return true;
    }

    /**
     * Appends or inserts a frame in ascending PTS order. Ownership of one
     * reference to {@code payload} transfers to the queue; if an entry with the
     * exact same {@code ptsUs} already exists, the older entry is released.
     */
    synchronized void offer(long ptsUs, T payload, long payloadBytes) {
        offer(ptsUs, Long.MIN_VALUE, payload, payloadBytes);
    }

    /**
     * Appends or inserts a frame in ascending PTS order, tagged with the exact
     * {@code assTimeMs} it was rasterized for (or {@link Long#MIN_VALUE} for a
     * wildcard/half-rate paired frame).
     */
    synchronized void offer(long ptsUs, long assTimeMs, T payload, long payloadBytes) {
        Entry<T> entry = new Entry<>(ptsUs, assTimeMs, payload, payloadBytes);
        if (entries.isEmpty() || ptsUs > entries.peekLast().ptsUs) {
            entries.addLast(entry);
            trackAdded(entry);
            return;
        }
        // Rare out-of-order insert or duplicate PTS replacement.
        ArrayDeque<Entry<T>> rebuilt = new ArrayDeque<>(entries.size() + 1);
        boolean inserted = false;
        for (Entry<T> existing : entries) {
            if (!inserted && ptsUs <= existing.ptsUs) {
                rebuilt.addLast(entry);
                trackAdded(entry);
                inserted = true;
                if (existing.ptsUs == ptsUs) {
                    trackRemovedAndRelease(existing);
                    continue;
                }
            }
            rebuilt.addLast(existing);
        }
        if (!inserted) {
            rebuilt.addLast(entry);
            trackAdded(entry);
        }
        entries.clear();
        entries.addAll(rebuilt);
    }

    /** Drops and releases all queued entries strictly older than {@code minPtsUs}. */
    synchronized int dropBefore(long minPtsUs) {
        int dropped = 0;
        while (!entries.isEmpty() && entries.peekFirst().ptsUs < minPtsUs) {
            Entry<T> old = entries.removeFirst();
            trackRemovedAndRelease(old);
            dropped++;
        }
        return dropped;
    }

    /**
     * Drops stale frames strictly before {@code targetPtsUs - toleranceUs},
     * then pops and returns the earliest frame within {@code ±toleranceUs} of
     * {@code targetPtsUs}. Returns {@code null} on a miss without dropping
     * future frames ahead of {@code targetPtsUs + toleranceUs}.
     *
     * <p>Ownership of the returned payload transfers to the caller (it is NOT
     * passed to {@code releaser}).
     */
    synchronized T takeMatching(long targetPtsUs, long toleranceUs) {
        return takeMatching(targetPtsUs, toleranceUs, Long.MIN_VALUE);
    }

    /**
     * Variant of {@link #takeMatching(long, long)} that also requires the
     * queued frame's rasterized {@code assTimeMs} to match
     * {@code expectedAssTimeMs} (unless either value is {@link Long#MIN_VALUE}),
     * preventing a predicted frame at {@code 999 ms} from falsely matching a
     * cue boundary at {@code 1000 ms}.
     */
    synchronized T takeMatching(long targetPtsUs, long toleranceUs, long expectedAssTimeMs) {
        long minAcceptable = targetPtsUs - toleranceUs;
        long maxAcceptable = targetPtsUs + toleranceUs;
        dropBefore(minAcceptable);

        Entry<T> best = null;
        long bestDistance = Long.MAX_VALUE;
        Iterator<Entry<T>> it = entries.iterator();
        while (it.hasNext()) {
            Entry<T> candidate = it.next();
            if (candidate.ptsUs > maxAcceptable) {
                break;
            }
            if (expectedAssTimeMs != Long.MIN_VALUE
                    && candidate.assTimeMs != Long.MIN_VALUE
                    && candidate.assTimeMs != expectedAssTimeMs) {
                continue;
            }
            long distance = Math.abs(candidate.ptsUs - targetPtsUs);
            if (distance <= bestDistance) {
                best = candidate;
                bestDistance = distance;
            } else {
                break;
            }
        }
        if (best == null) {
            return null;
        }
        // Drop any entries older than the matched frame, then pop the matched frame itself.
        while (!entries.isEmpty()) {
            Entry<T> head = entries.removeFirst();
            if (head == best) {
                trackRemovedWithoutRelease(head);
                return head.payload;
            }
            trackRemovedAndRelease(head);
        }
        return null;
    }

    /** Drops and releases every queued frame. */
    synchronized void clear() {
        while (!entries.isEmpty()) {
            Entry<T> entry = entries.removeFirst();
            trackRemovedAndRelease(entry);
        }
        identityCounts.clear();
        uniqueBytes = 0L;
    }

    synchronized int size() {
        return entries.size();
    }

    synchronized boolean isEmpty() {
        return entries.isEmpty();
    }

    synchronized long totalBytes() {
        return uniqueBytes;
    }

    synchronized long headPtsUs() {
        return entries.isEmpty() ? Long.MIN_VALUE : entries.peekFirst().ptsUs;
    }

    synchronized long tailPtsUs() {
        return entries.isEmpty() ? Long.MIN_VALUE : entries.peekLast().ptsUs;
    }

    private void trackAdded(Entry<T> entry) {
        if (entry.payload == null || entry.payloadBytes == 0L) return;
        Integer count = identityCounts.get(entry.payload);
        if (count == null) {
            identityCounts.put(entry.payload, 1);
            uniqueBytes += entry.payloadBytes;
        } else {
            identityCounts.put(entry.payload, count + 1);
        }
    }

    private void trackRemovedWithoutRelease(Entry<T> entry) {
        if (entry.payload == null || entry.payloadBytes == 0L) return;
        Integer count = identityCounts.get(entry.payload);
        if (count == null) return;
        if (count <= 1) {
            identityCounts.remove(entry.payload);
            uniqueBytes = Math.max(0L, uniqueBytes - entry.payloadBytes);
        } else {
            identityCounts.put(entry.payload, count - 1);
        }
    }

    private void trackRemovedAndRelease(Entry<T> entry) {
        trackRemovedWithoutRelease(entry);
        if (releaser != null && entry.payload != null) {
            releaser.accept(entry.payload);
        }
    }
}
