package edu.lsu.cct.javalineer;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The admission, parts and release of one runPartitioned, runPartitionedFut or reducePartitioned call.
 * <p>
 * The call takes one range per list, the union of its parts' ranges (for a list with nGhosts ghosts and parts covering
 * [lo, hi), the write range is [lo, hi) and the read range [lo - nGhosts, hi + nGhosts), its ends saturated to the int
 * range), through one condition on that list's RangeAccountant. Its parts then run with no further accounting, and the
 * last part to finish releases the call's ranges (one guarded release and signalAll per list) and only then completes
 * the call's future, so the future completes when every range of the call is free again. Per call that is L conditions
 * and L releases for L lists, instead of a condition and a release per part per list, and the RangeAccountants hold a
 * range per call, not per part.
 * <p>
 * What this gives up: a part of a later call can no longer start as soon as the parts of an earlier call which it
 * overlaps are over; it waits for the whole earlier call. Mutual exclusion among calls is unchanged (the union covers
 * every part).
 * <p>
 * Nothing admits a call's parts against each other, so their writable ranges must be disjoint on every list the call
 * writes. {@link #ofChunks} parts are by construction; {@link #ofRanges} checks a provider's parts and rejects the call
 * with IllegalArgumentException, before anything is admitted, if two of them overlap: running them would be a data
 * race, and it is the program's bug. Parts may overlap on a call that only reads.
 * <p>
 * The lists are admitted one after another in the order of their RangeAccountants' guards, never all at once: a call
 * holding some of its lists waits only for lists later in that order, so calls which overlap on several lists cannot
 * wait for each other in a cycle, which they could when every list was admitted independently. Every kind of call
 * (runPartitioned, runPartitionedFut, reducePartitioned) goes through this one admission, so they cannot deadlock
 * against each other either. A list may appear more than once in a call only with read intents (each is admitted, in
 * a row): with a write, the call's second admission would conflict with its own first one and wait forever, so the
 * call is rejected with IllegalArgumentException. Under fair admission all of a call's positions on one list are one
 * admission, all or nothing: a read (they are all reads) of the union of their ranges, made for the list's first
 * position in the order and released once. Admitted one by one, the second could be queued behind a write that came
 * between the two, which waits for the first, so the call would never be admitted. The rejection of a list repeated
 * with a write stays under both policies: merged into one read-write admission it would no longer deadlock, but
 * nothing admits a call's parts against each other, so a part's ghost read could meet another part's write.
 * <p>
 * The order in which a list admits the calls that request it is {@link RangeAccountant}'s policy: reader preference
 * by default, or fair admission ({@code -DJAVALINEER_FAIR_RANGES=true}), under which a request is also refused while a
 * conflicting request made before it is still queued. Both keep the guard order above: under fair admission a call
 * holding some of its lists waits on its next list for the ranges held there and for the conflicting requests queued
 * there before it, and each of those calls waits only for lists later in the order or for requests queued earlier.
 * <p>
 * A runPartitionedFut call ({@link #withPartFutures}) differs in one thing: a part is a body returning a future, and
 * the call's ranges are released when the last part's body returns, not when the parts' futures complete, so a part
 * may return the future of a call on a sub-range of the same list (MergeSort's recursion), which could not be
 * admitted while the enclosing call held its range. A part's future must therefore not use the part's views after its
 * body has returned. The call's future completes when the ranges are released and every part's future is complete.
 */
final class PartCall {
    private final PartitionableList<?>[] lists;
    private final PartIntentKind[] kinds;
    private final int[] lo, hi;
    // A provider's parts as they were read at the call and checked (ofRanges); null for parts split by partIndex
    private final int[] partBegin, partEnd;
    // For parts split by partIndex (ofChunks), per list the quotient of its writable size by the number of parts, from
    // which chunkBegin and chunkSize compute a part without a division; null for a provider's parts, and for a call
    // whose parts need partIndex's saturation (ofWideChunks), which has each list's size instead
    private final int[] quotients, sizes;
    private final int nGhosts;
    private final int nParts;
    // The parts whose body has not returned yet: the last one to return releases the call's ranges
    private final AtomicInteger remaining;
    // What the call's future waits for: the release, and in a runPartitionedFut call every part's future too
    private final AtomicInteger unfinished = new AtomicInteger(1);
    private boolean partFutures = false;
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final CompletableFuture<Void> done = new CompletableFuture<>();
    // The lists in admission order, and how many of them have been admitted (written only by the admission chain)
    private final int[] order;
    private int admitted = 0;
    // Under fair admission, whether the request on the list being admitted has been refused, and so is queued in that
    // list's RangeAccountant. Read and written only by that list's checks, under its guard; false again once admitted,
    // before the next list's first check (which runs after the admission's future completes).
    private boolean queued = false;

    private PartCall(int nParts, int nGhosts, PartitionableList<?>[] lists, PartIntentKind[] kinds, int[] lo, int[] hi,
                     int[] partBegin, int[] partEnd, int[] quotients, int[] sizes) {
        if (nParts < 0) {
            throw new IllegalArgumentException("a partitioned call of " + nParts + " parts");
        }
        this.lists = lists;
        this.kinds = kinds;
        this.lo = lo;
        this.hi = hi;
        this.partBegin = partBegin;
        this.partEnd = partEnd;
        this.quotients = quotients;
        this.sizes = sizes;
        this.nGhosts = nGhosts;
        this.nParts = nParts;
        this.remaining = new AtomicInteger(nParts);
        this.order = new int[lists.length];
        var boxed = new Integer[lists.length];
        for (int j = 0; j < lists.length; j++) {
            boxed[j] = j;
        }
        // Stable, so a list appearing twice keeps its positions' order
        Arrays.sort(boxed, (a, b) -> lists[a].rangeAccountant.compareTo(lists[b].rangeAccountant));
        for (int j = 0; j < lists.length; j++) {
            order[j] = boxed[j];
        }
        for (int k = 1; k < order.length; k++) {
            int a = order[k - 1], b = order[k];
            if (lists[a] == lists[b] && (kinds[a] != PartIntentKind.ReadOnly || kinds[b] != PartIntentKind.ReadOnly)) {
                throw new IllegalArgumentException("a list appears more than once in a partitioned call (arguments "
                        + (Math.min(a, b) + 1) + " and " + (Math.max(a, b) + 1) + "), not only with read intents");
            }
        }
        if (RangeAccountant.FAIR) {
            // One admission per list (admitFrom, release), for the list's first position in the order: widen that
            // position's range to the union of the list's positions' ranges. ofChunks and ofRanges give every position
            // of a list the same range, so today this changes nothing; it keeps the one admission covering them all.
            for (int k = 1, head = 0; k < order.length; k++) {
                if (lists[order[k]] == lists[order[head]]) {
                    int h = order[head], j = order[k];
                    lo[h] = Math.min(lo[h], lo[j]);
                    hi[h] = Math.max(hi[h], hi[j]);
                } else {
                    head = k;
                }
            }
        }
    }

    /**
     * A call of nChunks parts split by {@link PartitionableList#partIndex}: each list's parts cover
     * [partIndex(0), partIndex(nChunks)) of that list. With no parts the call takes nothing and is over at once. The
     * parts' writable ranges are disjoint: partIndex does not decrease with the part when the list has room for its
     * ghosts, and when it does not, every writable range is empty. Ghosts widen only the read ranges.
     * <p>
     * Each list's size is read here, not by the parts: they split the size that the call's range was computed from.
     * A list that grows before the parts run must have had room for its ghosts here (size >= 2 * nGhosts). Otherwise a
     * part can read new cells that lie outside the range held: its ghosts reach past the end that the list had.
     * <p>
     * Keep this method small: C2 does not inline a method compiled into more than 2500 bytes (InlineSmallCode), and
     * this one compiles into about 2250 (JDK 25, x86-64); at about 2700, an earlier version was not inlined.
     */
    static PartCall ofChunks(int nChunks, int nGhosts, PartitionableList<?>[] lists, PartIntentKind[] kinds) {
        var lo = new int[lists.length];
        var hi = new int[lists.length];
        var quotients = new int[lists.length];
        for (int j = 0; nChunks > 0 && j < lists.length; j++) {
            int size = lists[j].data.size();
            // With no ghosts below 0, partIndex is an int without saturation for every part. If the writable size is an
            // int too, so are the sizes of the parts.
            if (nGhosts < 0 || size - 2L * nGhosts < Integer.MIN_VALUE) {
                return ofWideChunks(nChunks, nGhosts, lists, kinds);
            }
            int writableSize = size - 2 * nGhosts;
            int quotient = writableSize / nChunks;
            quotients[j] = quotient;
            // partIndex(0) and partIndex(nChunks)
            lo[j] = Math.min(0, writableSize - quotient * nChunks) + nGhosts;
            hi[j] = size - nGhosts;
        }
        return new PartCall(nChunks, nGhosts, lists, kinds, lo, hi, null, null, quotients, null);
    }

    // The rare case of ofChunks: with ghosts below 0, or a writable size that is not an int. It is a method of its own
    // to keep ofChunks small enough to be inlined into its callers, where the number of lists is a constant.
    private static PartCall ofWideChunks(int nChunks, int nGhosts, PartitionableList<?>[] lists,
                                         PartIntentKind[] kinds) {
        var lo = new int[lists.length];
        var hi = new int[lists.length];
        var sizes = new int[lists.length];
        for (int j = 0; j < lists.length; j++) {
            int size = lists[j].data.size();
            sizes[j] = size;
            lo[j] = PartitionableList.partIndex(0, nChunks, size, nGhosts);
            hi[j] = PartitionableList.partIndex(nChunks, nChunks, size, nGhosts);
        }
        return new PartCall(nChunks, nGhosts, lists, kinds, lo, hi, null, null, null, sizes);
    }

    /**
     * A call with the parts of ranges, the same in every list: the writable union is the smallest range containing
     * every part's writable range (their hull: for parts with gaps between them, the gaps are taken too, which
     * excludes other calls on the gaps; coarser, never unsafe).
     * <p>
     * A part whose end is before its start is empty: it is taken as [start, start) here, so the hull, the check below
     * and the part's view agree on it. Like every empty part it counts in the hull, since its view may read ghosts.
     * <p>
     * Unless every intent is a read, the parts' writable ranges must be disjoint (adjacent is fine, and an empty range
     * conflicts with nothing), or this throws IllegalArgumentException naming two that overlap. Only the writable
     * ranges are compared: ghosts widen a part's read range, and that may overlap another part's. The parts read here
     * are the ones the call runs ({@link #partBegin}, {@link #partEnd}), so a provider changing later changes nothing.
     */
    static PartCall ofRanges(PartitionRangeProvider ranges, int nGhosts, PartitionableList<?>[] lists,
                             PartIntentKind[] kinds) {
        int nParts = ranges.numPartitions();
        var partBegin = new int[Math.max(nParts, 0)];
        var partEnd = new int[partBegin.length];
        int begin = Integer.MAX_VALUE, end = Integer.MIN_VALUE;
        for (int p = 0; p < nParts; p++) {
            partBegin[p] = ranges.getWritableBegin(p);
            partEnd[p] = Math.max(partBegin[p], ranges.getWritableEnd(p));
            begin = Math.min(begin, partBegin[p]);
            end = Math.max(end, partEnd[p]);
        }
        if (nParts <= 0) {
            begin = end = 0;
        }
        var lo = new int[lists.length];
        var hi = new int[lists.length];
        Arrays.fill(lo, begin);
        Arrays.fill(hi, end);
        var call = new PartCall(nParts, nGhosts, lists, kinds, lo, hi, partBegin, partEnd, null, null);
        for (var kind : kinds) {
            if (kind != PartIntentKind.ReadOnly) {
                checkPartsDisjoint(partBegin, partEnd);
                break;
            }
        }
        return call;
    }

    // Sorted by start, the non-empty ranges are disjoint if each neighboring pair is: each then ends before the next
    // one ends. The start sits above the part number in a long, so that a primitive sort orders them by (signed) start.
    private static void checkPartsDisjoint(int[] partBegin, int[] partEnd) {
        var byStart = new long[partBegin.length];
        int n = 0;
        for (int p = 0; p < partBegin.length; p++) {
            if (partBegin[p] < partEnd[p]) {
                byStart[n++] = ((long) partBegin[p] << 32) | p;
            }
        }
        Arrays.sort(byStart, 0, n);
        for (int k = 1; k < n; k++) {
            int a = (int) byStart[k - 1], b = (int) byStart[k];
            if (partBegin[b] < partEnd[a]) {
                throw new IllegalArgumentException("the parts of a partitioned call write overlapping ranges: part " + a
                        + " [" + partBegin[a] + ", " + partEnd[a] + ") and part " + b
                        + " [" + partBegin[b] + ", " + partEnd[b] + ")");
            }
        }
    }

    /** The start of part p's writable range in a call made by {@link #ofRanges}. */
    int partBegin(int p) {
        return partBegin[p];
    }

    /** The end of part p's writable range in a call made by {@link #ofRanges}: never before its start. */
    int partEnd(int p) {
        return partEnd[p];
    }

    /** The start of part p on list j in a call made by {@link #ofChunks}: partIndex(p). */
    int chunkBegin(int j, int p) {
        if (quotients != null) {
            // The exact value is an int, so int arithmetic gives it even if the product wraps around
            return quotients[j] * p + Math.min(p, chunkRemainder(j)) + nGhosts;
        }
        return PartitionableList.partIndex(p, nParts, sizes[j], nGhosts);
    }

    /** The size of part p's view on list j in a call made by {@link #ofChunks}: see {@link #partSize}. */
    int chunkSize(int j, int p) {
        if (quotients != null) {
            return quotients[j] + (p < chunkRemainder(j) ? 1 : 0);
        }
        return partSize(chunkBegin(j, p), chunkBegin(j, p + 1));
    }

    // The remainder of list j's writable size by the number of parts: hi is the list's size less nGhosts (ofChunks).
    // hi[j] is partIndex(nParts) of this list also under fair admission, where the constructor widens a repeated
    // list's first position: every position of one list has the same end.
    private int chunkRemainder(int j) {
        return hi[j] - nGhosts - quotients[j] * nParts;
    }

    /**
     * The size of a part's view over [lo, hi), saturated to the int range. A difference taken in int arithmetic could
     * wrap around into a positive size for an inverted range. It is negative for an inverted part of {@link #ofChunks}
     * (a list with no room for its ghosts): such a part writes nothing and reads [lo - nGhosts, hi + nGhosts).
     */
    static int partSize(int lo, int hi) {
        return RangeAccountant.saturate((long) hi - lo);
    }

    /**
     * Makes this a runPartitionedFut call: every part must also end with exactly one {@link #partFutureDone}, when the
     * future its body returned completes, and the call's future waits for those too. Called before {@link #start}.
     */
    PartCall withPartFutures() {
        partFutures = true;
        unfinished.set(nParts + 1);
        return this;
    }

    int numParts() {
        return nParts;
    }

    /**
     * The call's future: it completes once every part has finished and every range of the call is released,
     * (in a runPartitionedFut call, and every part's future is complete), exceptionally with the first failure if
     * there was one.
     */
    CompletableFuture<Void> future() {
        return done;
    }

    /**
     * Admits the call (every list, in order) and then starts its parts: part p runs parts.run(p). The parts run in
     * the pool, except the last, which runs on the thread that finished the admission when that is the calling
     * thread (the common case: no other call holds a conflicting range). When the admission waits, the thread that
     * finishes it is releasing another call's range inside that list's guard, so every part goes to the pool. Each
     * part must end with exactly one {@link #partDone} (and in a runPartitionedFut call one {@link #partFutureDone}).
     * With no parts, the call is over at once and takes nothing.
     */
    void start(PartRunner parts) {
        if (nParts == 0) {
            done.complete(null);
            return;
        }
        var admission = admitFrom(0);
        boolean inline = admission.isDone();
        admission.whenComplete((v, t) -> {
            if (t != null) {
                // A condition failed (it threw): nothing ran, so give back what was admitted and fail.
                failure.compareAndSet(null, t);
                release().whenComplete((v2, e) -> finish(e));
                return;
            }
            for (int p = 0; p < nParts; p++) {
                final int partNum = p;
                if (inline && p == nParts - 1) {
                    parts.run(partNum);
                } else {
                    try {
                        Pool.getPool().execute(() -> parts.run(partNum));
                    } catch (RejectedExecutionException e) {
                        partDone(e);
                        if (partFutures) {
                            partFutureDone(e);
                        }
                    }
                }
            }
        });
    }

    @FunctionalInterface
    interface PartRunner {
        void run(int partNum);
    }

    private CompletableFuture<Void> admitFrom(int k) {
        if (k == order.length) {
            return CompletableFuture.completedFuture(null);
        }
        int j = order[k];
        var list = lists[j];
        if (RangeAccountant.FAIR && k > 0 && lists[order[k - 1]] == list) {
            // A list repeated in the call (read intents only): its first position's read, of the union of the
            // positions' ranges (the constructor), is the list's one admission
            admitted = k + 1;
            return admitFrom(k + 1);
        }
        var kind = kinds[j];
        int l = lo[j], h = hi[j];
        return Guard.runCondition(list.rangeAccountantCond, (rangeAccountantVar) -> {
            if (!RangeAccountant.FAIR) {
                return rangeAccountantVar.get().isRangeOk(kind, l, h, nGhosts);
            }
            // Fair admission: the call names its request, which is queued from its first refusal until admitted
            boolean ok = rangeAccountantVar.get().isRangeOkFair(this, queued, kind, l, h, nGhosts);
            queued = !ok;
            return ok;
        }).thenCompose(v -> {
            admitted = k + 1;
            return admitFrom(k + 1);
        });
    }

    /**
     * A part is over (in a runPartitionedFut call: its body has returned), with t its failure or null. The last part
     * releases the call's ranges, and the call's future completes once they are released (and, in a
     * runPartitionedFut call, every part's future is complete).
     */
    void partDone(Throwable t) {
        if (t != null) {
            failure.compareAndSet(null, t);
        }
        int left = remaining.decrementAndGet();
        assert left >= 0 : "a part of a partitioned call finished twice";
        if (left == 0) {
            release().whenComplete((v, e) -> finishOne(e));
        }
    }

    /** In a runPartitionedFut call, the future a part's body returned is complete, with t its failure or null. */
    void partFutureDone(Throwable t) {
        assert partFutures;
        finishOne(t);
    }

    private void finishOne(Throwable t) {
        if (t != null) {
            failure.compareAndSet(null, t);
        }
        int left = unfinished.decrementAndGet();
        assert left >= 0 : "a partitioned call finished twice";
        if (left == 0) {
            finish(null);
        }
    }

    private void finish(Throwable t) {
        if (t != null) {
            failure.compareAndSet(null, t);
        }
        var first = failure.get();
        if (first == null) {
            done.complete(null);
        } else {
            done.completeExceptionally(first);
        }
    }

    // Releases the admitted lists' ranges. Each release goes through the list's guard and may queue; the returned
    // future completes when all of them have run.
    private CompletableFuture<Void> release() {
        var releases = new CompletableFuture<?>[admitted];
        for (int k = 0; k < admitted; k++) {
            int j = order[k];
            var list = lists[j];
            if (RangeAccountant.FAIR && k > 0 && lists[order[k - 1]] == list) {
                // Admitted once, for its first position (admitFrom), so released once
                releases[k] = CompletableFuture.completedFuture(null);
                continue;
            }
            var kind = kinds[j];
            int l = lo[j], h = hi[j];
            releases[k] = Guard.runGuarded(list.rangeAccountant, (rangeAccountantVar) -> {
                rangeAccountantVar.get().release(kind, l, h, nGhosts);
                list.rangeAccountantCond.signalAll();
            });
        }
        return CompletableFuture.allOf(releases);
    }
}
