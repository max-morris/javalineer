package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.PartIntent;
import edu.lsu.cct.javalineer.PartIntentKind;
import edu.lsu.cct.javalineer.PartListView;
import edu.lsu.cct.javalineer.PartitionRangeProvider;
import edu.lsu.cct.javalineer.PartitionableList;
import edu.lsu.cct.javalineer.PartitionableListExt;
import edu.lsu.cct.javalineer.RangeAccountant;
import edu.lsu.cct.javalineer.ReadOnlyPartIntent;
import edu.lsu.cct.javalineer.ReadOnlyPartListView;
import edu.lsu.cct.javalineer.ReadWritePartIntent;
import edu.lsu.cct.javalineer.ReadWritePartListView;
import edu.lsu.cct.javalineer.WriteOnlyPartIntent;
import edu.lsu.cct.javalineer.WriteOnlyPartListView;
import edu.lsu.cct.javalineer.functionalinterfaces.PartTask1;
import edu.lsu.cct.javalineer.functionalinterfaces.VoidPartTask1;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;

/**
 * 32-bit wraparound in partitioned calls. For every int begin, end and ghost count, a cell that a part reads or writes
 * through its view lies in the range held for the call, with that kind, and two parts of a writing call write disjoint
 * cells. Cases (run one with its number as the argument):
 * <ul>
 * <li>0, the accountant: a read range whose widened end passes Integer.MAX_VALUE still excludes a write;</li>
 * <li>1, the views: an index whose sum with the offset wraps around is out of range;</li>
 * <li>2, calls: a write made while a read with 2147483643 ghosts is held waits for it, and the other way around;</li>
 * <li>3, calls: a part (1, Integer.MIN_VALUE) is empty;</li>
 * <li>4, calls: an empty part at Integer.MIN_VALUE with Integer.MAX_VALUE ghosts reads no cell;</li>
 * <li>5, the accountant's overlap tests over all edge values, against long arithmetic;</li>
 * <li>6, calls of one part over all edge values;</li>
 * <li>7, calls of two parts over edge values;</li>
 * <li>8, calls of n chunks over edge values;</li>
 * <li>9, partIndex over all edge values, against BigInteger;</li>
 * <li>10, calls over two lists of different sizes, one read and one written, and over one list named twice for
 * reading;</li>
 * <li>11, calls of n chunks on a list that grows or shrinks before the parts run: they split the size that the list had
 * at the call.</li>
 * </ul>
 */
public class TestPartitionedWrap {
    static final long TIMEOUT_SECONDS = 30;
    static final int MIN = Integer.MIN_VALUE, MAX = Integer.MAX_VALUE, BIG = 1 << 30;
    static final int[] EDGES = {MIN, MIN + 1, MIN + 2, -BIG - 1, -BIG, -BIG + 1, -1, 0, 1, 2, 7, 8, 9,
                                BIG - 1, BIG, BIG + 1, MAX - 2, MAX - 1, MAX};
    static final PartIntentKind[] KINDS = PartIntentKind.values();

    static long checks = 0, failures = 0;

    // Failures are counted, and a case's first few are printed, so that a run says how much is wrong.
    static synchronized void check(boolean b, Object... what) {
        checks++;
        if (!b && ++failures <= 5) {
            var s = new StringBuilder("FAILED:");
            for (var w : what) {
                s.append(' ').append(w);
            }
            System.out.println(s);
        }
    }

    // The arguments of a call, put into words only when a check fails.
    static Object name(Object... parts) {
        return new Object() {
            @Override
            public String toString() {
                return Arrays.deepToString(parts);
            }
        };
    }

    static boolean outOfRange(Runnable r) {
        try {
            r.run();
            return false;
        } catch (IndexOutOfBoundsException e) {
            return true;
        }
    }

    static <T> T await(CompletableFuture<T> f) throws Exception {
        return f.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    static int sat(long x) {
        return x < MIN ? MIN : x > MAX ? MAX : (int) x;
    }

    static boolean isInt(long x) {
        return x == (int) x;
    }

    // region Reflection: the classes and members used here are package-private or private

    static Class<?> cls(String name) {
        try {
            return Class.forName("edu.lsu.cct.javalineer." + name);
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    static Field field(Class<?> c, String name) {
        try {
            var f = c.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static Method method(Class<?> c, String name, Class<?>... types) {
        try {
            var m = c.getDeclaredMethod(name, types);
            m.setAccessible(true);
            return m;
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    static final Field READS = field(RangeAccountant.class, "readRanges");
    static final Field WRITES = field(RangeAccountant.class, "writeRanges");
    static final Field RANGE_START = field(cls("RangeAccountant$Range"), "start");
    static final Field RANGE_END = field(cls("RangeAccountant$Range"), "end");
    static final Field LIST_GUARD = field(PartitionableList.class, "rangeAccountant");
    static final Field GUARD_VAR = field(cls("GuardVar"), "var");
    static final Field VAR_DATA = field(cls("Var"), "data");
    static final Field VIEW_OFFSET = field(PartListView.class, "offset");
    static final Field VIEW_LIST = field(PartListView.class, "underlying");

    // The list's accountant, without its guard: read only from a part (its call holds the only ranges, and they were
    // taken before the part started) or after the call.
    static RangeAccountant accountant(PartitionableList<?> list) throws ReflectiveOperationException {
        return (RangeAccountant) VAR_DATA.get(GUARD_VAR.get(LIST_GUARD.get(list)));
    }

    static Collection<?> reads(RangeAccountant a) throws ReflectiveOperationException {
        return ((Map<?, ?>) READS.get(a)).keySet();
    }

    static Collection<?> writes(RangeAccountant a) throws ReflectiveOperationException {
        return (Collection<?>) WRITES.get(a);
    }

    static boolean covers(Collection<?> ranges, int cell) throws ReflectiveOperationException {
        for (var r : ranges) {
            if (RANGE_START.getInt(r) <= cell && cell < RANGE_END.getInt(r)) {
                return true;
            }
        }
        return false;
    }

    static boolean isExactly(Collection<?> ranges, int start, int end) throws ReflectiveOperationException {
        if (ranges.size() != 1) {
            return false;
        }
        var r = ranges.iterator().next();
        return RANGE_START.getInt(r) == start && RANGE_END.getInt(r) == end;
    }

    // endregion

    // region Calls: every form, on one list

    static PartitionRangeProvider ranges(int... ends) {
        return new PartitionRangeProvider() {
            public int numPartitions() {
                return ends.length / 2;
            }

            public int getWritableBegin(int p) {
                return ends[2 * p];
            }

            public int getWritableEnd(int p) {
                return ends[2 * p + 1];
            }
        };
    }

    static PartIntent<Integer> intent(PartIntentKind kind, PartitionableList<Integer> list) {
        switch (kind) {
            case ReadOnly:
                return list.read();
            case WriteOnly:
                return list.write();
            default:
                return list.readWrite();
        }
    }

    static final Method[][] RUN = new Method[KINDS.length][], RUN_FUT = new Method[KINDS.length][];

    static {
        for (var kind : KINDS) {
            Class<?> c = kind == PartIntentKind.ReadOnly ? ReadOnlyPartIntent.class
                    : kind == PartIntentKind.WriteOnly ? WriteOnlyPartIntent.class : ReadWritePartIntent.class;
            // The read-write forms with ghosts are private
            RUN[kind.ordinal()] = new Method[] {
                method(PartitionableList.class, "runPartitioned", PartitionRangeProvider.class, int.class, c, VoidPartTask1.class),
                method(PartitionableList.class, "runPartitioned", int.class, int.class, c, VoidPartTask1.class)};
            RUN_FUT[kind.ordinal()] = new Method[] {
                method(PartitionableListExt.class, "runPartitionedFut", PartitionRangeProvider.class, int.class, c, PartTask1.class),
                method(PartitionableListExt.class, "runPartitionedFut", int.class, int.class, c, PartTask1.class)};
        }
    }

    /** A call over parts, a PartitionRangeProvider or a number of chunks. */
    @SuppressWarnings("unchecked")
    static CompletableFuture<Void> call(boolean fut, PartIntentKind kind, Object parts, int nGhosts,
                                        PartitionableList<Integer> list, Consumer<PartListView<Integer>> body) {
        VoidPartTask1<PartListView<Integer>> task = body::accept;
        PartTask1<PartListView<Integer>, CompletableFuture<Void>> futTask = v -> {
            body.accept(v);
            return CompletableFuture.completedFuture(null);
        };
        var m = (fut ? RUN_FUT : RUN)[kind.ordinal()][parts instanceof Integer ? 1 : 0];
        try {
            return (CompletableFuture<Void>) m.invoke(null, parts, nGhosts, intent(kind, list), fut ? futTask : task);
        } catch (InvocationTargetException e) {
            if (e.getCause() instanceof IllegalArgumentException) {
                throw (IllegalArgumentException) e.getCause();
            }
            throw new AssertionError(e);
        } catch (IllegalAccessException e) {
            throw new AssertionError(e);
        }
    }

    // endregion

    // region What a view reaches

    /** A list of any size without storage: cell k reads k, and a write is only checked. Case 11 changes the size. */
    static final class Cells extends AbstractList<Integer> {
        // One for all, since filling in the stack trace would be most of the test's time
        static final IndexOutOfBoundsException NO_CELL = new IndexOutOfBoundsException("no such cell");
        int size;

        Cells(int size) {
            this.size = size;
        }

        @Override
        public Integer get(int k) {
            if (k < 0 || k >= size) {
                throw NO_CELL;
            }
            return k;
        }

        @Override
        public Integer set(int k, Integer value) {
            return get(k);
        }

        @Override
        public int size() {
            return size;
        }
    }

    /** The cells of a list of n that are probed: the low ones, and those next to an edge value. */
    static int[] probed(int n) {
        var cells = new java.util.TreeSet<Integer>();
        for (int c = 0; c < 12 && c < n; c++) {
            cells.add(c);
        }
        for (int c : EDGES) {
            if (0 <= c && c < n) {
                cells.add(c);
            }
        }
        if (n > 0) {
            cells.add(n - 1);
        }
        return cells.stream().mapToInt(c -> c).toArray();
    }

    /**
     * Whether the view reads (or writes) a cell of its list. The view adds its offset to an index in int arithmetic, so
     * exactly one int index can lead to the cell: the test is complete over all indices.
     */
    static boolean reaches(PartListView<Integer> v, int cell, boolean write) throws ReflectiveOperationException {
        int i = cell - VIEW_OFFSET.getInt(v);
        try {
            if (write) {
                if (v instanceof WriteOnlyPartListView) {
                    ((WriteOnlyPartListView<Integer>) v).set(i, 0);
                    ((WriteOnlyPartListView<Integer>) v).setInt(i, 0);
                } else if (v instanceof ReadWritePartListView) {
                    ((ReadWritePartListView<Integer>) v).set(i, 0);
                    ((ReadWritePartListView<Integer>) v).setInt(i, 0);
                } else {
                    return false;
                }
                return true;
            }
            int got;
            if (v instanceof ReadOnlyPartListView) {
                got = ((ReadOnlyPartListView<Integer>) v).get(i);
                check(((ReadOnlyPartListView<Integer>) v).getInt(i) == got, "getInt and get differ at", i);
            } else if (v instanceof ReadWritePartListView) {
                got = ((ReadWritePartListView<Integer>) v).get(i);
                check(((ReadWritePartListView<Integer>) v).getInt(i) == got, "getInt and get differ at", i);
            } else {
                return false;
            }
            check(got == cell, "index", i, "reads cell", got, "not", cell);
            return true;
        } catch (IndexOutOfBoundsException e) {
            return false;
        }
    }

    /**
     * Checks the view of a part from its body. The part's exact writable range is [b, e) and its exact readable range
     * [b - g, e + g), as longs. exact says that no computation of this call leaves the int range, so the view must then
     * reach every cell of these ranges, and report the bounds that int arithmetic gives. Returns the written cells.
     */
    static BitSet checkView(PartListView<Integer> v, int[] cells, long b, long e, long g, boolean exact, Object what) {
        var written = new BitSet();
        try {
            var held = accountant(v.getSource());
            var heldReads = reads(held);
            var heldWrites = writes(held);
            boolean readable = !(v instanceof WriteOnlyPartListView), writable = !(v instanceof ReadOnlyPartListView);
            // Slices of the first parts only, for the time that they take
            boolean sliced = v.partitionNum() < 3;
            var slices = sliced ? slices(v) : List.<PartListView<Integer>>of();
            // The slice of the whole part, with its ghosts, reaches what the part does
            boolean whole = sliced && exact && e >= b && g >= 0;
            var same = whole ? slice(v, 0, (int) (e - b), (int) g) : null;
            check(!whole || same != null, what, "a slice of the whole part is refused");
            for (int k = 0; k < cells.length; k++) {
                int c = cells[k];
                boolean r = reaches(v, c, false), w = reaches(v, c, true);
                boolean inRead = readable && b - g <= c && c < e + g, inWrite = writable && b <= c && c < e;
                check(!r || inRead, what, "reads cell", c, "outside its range");
                check(!w || inWrite, what, "writes cell", c, "outside its range");
                check(!r || covers(heldReads, c), what, "reads cell", c, "not held for reading");
                check(!w || covers(heldWrites, c), what, "writes cell", c, "not held for writing");
                if (exact) {
                    check(r == inRead && w == inWrite, what, "cell", c, "read", r, "written", w);
                }
                for (var slice : slices) {
                    check(!reaches(slice, c, false) || r, what, "a slice reads cell", c);
                    check(!reaches(slice, c, true) || w, what, "a slice writes cell", c);
                }
                if (same != null) {
                    check(reaches(same, c, false) == r && reaches(same, c, true) == w, what, "a slice misses cell", c);
                }
                if (w) {
                    written.set(k);
                }
            }
            if (exact) {
                long begin = readable ? -g : 0, end = readable ? e - b + g : e - b;
                check(v.begin() == begin && v.end() == end, what, "begin", v.begin(), "end", v.end());
                check(v.sourceBegin() == b + begin && v.sourceEnd() == b + end, what,
                      "sourceBegin", v.sourceBegin(), "sourceEnd", v.sourceEnd());
                check(v.readableSize() == (readable ? end - begin : 0) && v.writableSize() == (writable ? e - b : 0),
                      what, "readableSize", v.readableSize(), "writableSize", v.writableSize());
            }
            if (readable) {
                checkIterator(v, what);
            }
        } catch (ReflectiveOperationException x) {
            throw new AssertionError(x);
        }
        return written;
    }

    /** The slice [offset, offset + size) of v with nGhosts ghosts; null if it is refused. */
    static PartListView<Integer> slice(PartListView<Integer> v, int offset, int size, int nGhosts) {
        try {
            if (v instanceof ReadOnlyPartListView) {
                return new ReadOnlyPartListView<>((ReadOnlyPartListView<Integer>) v, offset, size, nGhosts);
            } else if (v instanceof WriteOnlyPartListView) {
                return new WriteOnlyPartListView<>((WriteOnlyPartListView<Integer>) v, offset, size, nGhosts);
            }
            return new ReadWritePartListView<>((ReadWritePartListView<Integer>) v, offset, size, nGhosts);
        } catch (IndexOutOfBoundsException e) {
            return null;
        }
    }

    /**
     * Slices of v, those that are not refused: the largest one without ghosts, one with a ghost at each end, the
     * largest one with v's ghosts, and a slice of each of the first two.
     */
    static List<PartListView<Integer>> slices(PartListView<Integer> v) {
        var out = new ArrayList<PartListView<Integer>>();
        boolean readOnly = v instanceof ReadOnlyPartListView;
        int size = readOnly ? v.readableSize() : v.writableSize(), begin = readOnly ? v.begin() : 0;
        var whole = slice(v, begin, size, 0);
        var ghost = slice(v, begin + 1, size - 2, 1);
        out.add(whole);
        out.add(ghost);
        out.add(slice(v, 0, v.writableSize(), v.ghostSize()));
        if (whole != null) {
            out.add(slice(whole, 1, size - 2, 1));
        }
        if (ghost != null) {
            out.add(slice(ghost, readOnly ? -1 : 0, size - 2, 0));
        }
        out.removeIf(x -> x == null);
        return out;
    }

    static void checkIterator(PartListView<Integer> v, Object what) throws ReflectiveOperationException {
        var it = v instanceof ReadOnlyPartListView ? ((ReadOnlyPartListView<Integer>) v).iterator()
                : ((ReadWritePartListView<Integer>) v).iterator();
        check(it.hasNext() == v.readableSize() > 0, what, "the iterator and readableSize disagree");
        for (int i = v.begin(), n = 0; it.hasNext() && n < 32; i++, n++) {
            int first;
            try {
                first = it.next();
            } catch (IndexOutOfBoundsException e) {
                // Ghosts outside the list
                break;
            }
            check(first == VIEW_OFFSET.getInt(v) + (long) i && reaches(v, first, false),
                  what, "the iterator reads cell", first);
        }
    }

    // endregion

    static void accountantGhosts() {
        // [0, 5) with 2147483643 ghosts: the exact end 2147483648 is Integer.MIN_VALUE in int arithmetic
        int g = 2147483643;
        for (var reader : new PartIntentKind[] {PartIntentKind.ReadOnly, PartIntentKind.ReadWrite}) {
            var a = new RangeAccountant();
            check(a.isRangeOk(reader, 0, 5, g), "the first request is admitted");
            check(!a.isRangeOk(PartIntentKind.WriteOnly, 0, 8, 0), reader, ": a write passes the held read range");
            check(!a.isRangeOk(PartIntentKind.WriteOnly, 100, 101, 0), reader, ": a write passes the ghosts");
            check(a.isRangeOk(PartIntentKind.ReadOnly, 100, 101, 0), reader, ": a read shares the ghosts");
            a.release(PartIntentKind.ReadOnly, 100, 101, 0);
            a.release(reader, 0, 5, g);
            check(a.isRangeOk(PartIntentKind.WriteOnly, 0, 8, 0), reader, ": the range is released");
            check(!a.isRangeOk(reader, 10, 15, g), reader, ": the ghosts pass the held write range");
        }
    }

    static void viewIndices() {
        var list = new Cells(8);
        // offset + i for i in [-MAX, MAX): from i = -MAX on, the sum wraps around to cell 1 and up
        var ro = new ReadOnlyPartListView<>(list, MIN, 0, MAX, 0, null);
        var rw = new ReadWritePartListView<>(list, MIN, 0, MAX, 0, null);
        for (int c = 1; c < 8; c++) {
            int i = c - MIN;
            check(outOfRange(() -> ro.get(i)), "a read-only view at", MIN, "reads index", i);
            check(outOfRange(() -> rw.get(i)), "a read-write view at", MIN, "reads index", i);
        }
        // -MIN is MIN in int arithmetic
        var neg = new ReadOnlyPartListView<>(list, MIN, 10, MIN, 0, null);
        check(outOfRange(() -> neg.get(MIN)), "a view with", MIN, "ghosts reads index", MIN);
        // Ghosts past the end of the int range leave the part's own cells readable
        var wide = new ReadOnlyPartListView<>(list, 0, 4, MAX, 0, null);
        check(!outOfRange(() -> wide.get(3)) && !outOfRange(() -> wide.get(7)), "a view with", MAX, "ghosts reads its cells");
        check(wide.readableSize() == MAX, "its readable size is saturated, got", wide.readableSize());
    }

    // A call made inside the part of a call that holds a conflicting range is not admitted before that part is over.
    // Both admission checks run on this thread, so nothing here depends on timing.
    static void ghostRace() throws Exception {
        for (boolean fut : new boolean[] {false, true}) {
            var x = PartitionableList.of(8, i -> 0);
            var ran = new AtomicBoolean();
            var second = new AtomicBoolean();
            var inner = new CompletableFuture[1];
            await(call(fut, PartIntentKind.ReadOnly, ranges(0, 5), 2147483643, x, r -> {
                ran.set(true);
                inner[0] = call(fut, PartIntentKind.WriteOnly, 1, 0, x, w -> {
                    second.set(true);
                    ((WriteOnlyPartListView<Integer>) w).set(0, 99);
                });
                check(!second.get() && !inner[0].isDone(), "a write runs beside the read of the cells that it writes");
                check(((ReadOnlyPartListView<Integer>) r).get(0) == 0, "the read sees the write");
            }));
            await(inner[0]);
            check(ran.get() && second.get(), "both calls ran");
            second.set(false);
            await(call(fut, PartIntentKind.WriteOnly, 1, 0, x, w -> {
                inner[0] = call(fut, PartIntentKind.ReadOnly, ranges(0, 5), 2147483643, x, r -> second.set(true));
                check(!second.get() && !inner[0].isDone(), "a read runs beside the write of the cells that it reads");
            }));
            await(inner[0]);
            check(second.get(), "the read ran");
            check(TestPartitionedRelease.heldRanges(x) == 0, "released");
        }
    }

    // The cells read by a loop over v, up to the first one outside the list.
    static List<Integer> looped(PartListView<Integer> v) {
        var cells = new ArrayList<Integer>();
        try {
            for (int c : v instanceof ReadOnlyPartListView ? (ReadOnlyPartListView<Integer>) v : (ReadWritePartListView<Integer>) v) {
                cells.add(c);
            }
        } catch (IndexOutOfBoundsException e) {
            cells.add(-1);
        }
        return cells;
    }

    static void invertedRace() throws Exception {
        for (boolean fut : new boolean[] {false, true}) {
            for (var kind : KINDS) {
                var data = new ArrayList<>(List.of(0, 0, 0, 0, 0, 0, 0, 0));
                var x = new PartitionableList<>(data);
                var ran = new AtomicInteger();
                await(call(fut, kind, ranges(1, MIN, 1, MIN), 0, x, v -> {
                    ran.incrementAndGet();
                    check(v.size() == 0 && v.readableSize() == 0 && v.writableSize() == 0,
                          kind, ": an inverted part is empty, got size", v.size());
                    for (int i = 0; i < 7; i++) {
                        int i_ = i;
                        if (kind != PartIntentKind.WriteOnly) {
                            check(outOfRange(() -> {
                                if (v instanceof ReadOnlyPartListView) {
                                    ((ReadOnlyPartListView<Integer>) v).get(i_);
                                } else {
                                    ((ReadWritePartListView<Integer>) v).get(i_);
                                }
                            }), kind, ": an inverted part reads index", i);
                        }
                        if (kind != PartIntentKind.ReadOnly) {
                            check(outOfRange(() -> {
                                if (v instanceof WriteOnlyPartListView) {
                                    ((WriteOnlyPartListView<Integer>) v).set(i_, 1);
                                } else {
                                    ((ReadWritePartListView<Integer>) v).set(i_, 1);
                                }
                            }), kind, ": an inverted part writes index", i);
                        }
                    }
                }));
                check(ran.get() == 2, "both parts ran");
                check(data.equals(List.of(0, 0, 0, 0, 0, 0, 0, 0)), kind, ": inverted parts wrote", data);
            }
        }
        // A loop over the view of an inverted part: it reads the ghosts at most
        for (var kind : new PartIntentKind[] {PartIntentKind.ReadOnly, PartIntentKind.ReadWrite}) {
            var x = new PartitionableList<>(new Cells(8));
            await(call(false, kind, ranges(1, MIN), 0, x, v -> check(looped(v).isEmpty(), kind, ": a loop reads", looped(v))));
            await(call(false, kind, ranges(3, MIN), 2, x, v ->
                    check(looped(v).equals(List.of(1, 2, 3, 4)), kind, ": a loop with ghosts reads", looped(v))));
        }
        // Inverted parts beside others: they count in the hull as the empty parts that they are
        var x = PartitionableList.of(16, i -> i);
        await(PartitionableList.runPartitioned(ranges(4, 8, 12, MIN, 2, -5, 10, 9), 1, x.read(), v -> {
            try {
                check(isExactly(reads(accountant(x)), 2 - 1, 12 + 1), "the hull of parts, some of them inverted");
            } catch (ReflectiveOperationException e) {
                throw new AssertionError(e);
            }
            check(v.sourceBegin() == new int[] {3, 11, 1, 9}[v.partitionNum()], "part", v.partitionNum(), "starts there");
            check(v.readableSize() == (v.partitionNum() == 0 ? 6 : 2), "part", v.partitionNum(), "and its ghosts");
        }));
    }

    static void emptyPartRace() throws Exception {
        var x = PartitionableList.of(8, i -> 0);
        var inner = new CompletableFuture[1];
        await(PartitionableList.runPartitioned(ranges(MIN, MIN), MAX, x.read(), r -> {
            var wrote = new AtomicBoolean();
            // The read range [MIN, -1) holds no cell, so the write is admitted, and the part must read none
            inner[0] = PartitionableList.runPartitioned(1, x.write(), w -> {
                w.set(1, 99);
                wrote.set(true);
            });
            check(outOfRange(() -> r.get(1 - MIN)), "a part reads a cell beside its writer (written:", wrote, ")");
        }));
        await(inner[0]);
    }

    /** Every read request against every write request, both ways around, in the held ranges and in the fair queue. */
    static void accountantEdges() throws Exception {
        var a = new RangeAccountant();
        var heldReads = (Map<?, ?>) READS.get(a);
        var heldWrites = writes(a);
        Constructor<?> newQueued = cls("RangeAccountant$Queued").getDeclaredConstructor(
                Object.class, PartIntentKind.class, int.class, int.class, int.class);
        newQueued.setAccessible(true);
        var conflicts = method(cls("RangeAccountant$Queued"), "conflicts", PartIntentKind.class, int.class, int.class, int.class);
        var queuedWrites = new Object[EDGES.length][EDGES.length];
        for (int j = 0; j < EDGES.length; j++) {
            for (int k = 0; k < EDGES.length; k++) {
                queuedWrites[j][k] = newQueued.newInstance(a, PartIntentKind.WriteOnly, EDGES[j], EDGES[k], 0);
            }
        }
        var read = PartIntentKind.ReadOnly;
        var write = PartIntentKind.WriteOnly;
        for (int b : EDGES) {
            for (int e : EDGES) {
                for (int g : EDGES) {
                    long start = (long) b - g, end = (long) e + g;
                    boolean exact = isInt(start) && isInt(end);
                    var queuedRead = newQueued.newInstance(a, read, b, e, g);
                    a.isRangeOk(read, b, e, g);
                    check(isExactly(heldReads.keySet(), sat(start), sat(end)), "the read range of", b, e, g);
                    for (int j = 0; j < EDGES.length; j++) {
                        for (int k = 0; k < EDGES.length; k++) {
                            int b2 = EDGES[j], e2 = EDGES[k];
                            // A cell of both ranges that a list can have
                            boolean share = Math.max(Math.max(start, b2), 0) < Math.min(Math.min(end, e2), MAX);
                            boolean refused = !a.isRangeOk(write, b2, e2, 0);
                            if (!refused) {
                                a.release(write, b2, e2, 0);
                            }
                            check(refused || !share, "write", b2, e2, "beside the held read", b, e, "ghosts", g);
                            if (exact) {
                                check(refused == (b2 < e2 && start < e2 && end > b2), "write", b2, e2, "read", b, e, g);
                            }
                            check(refused == (boolean) conflicts.invoke(queuedRead, write, b2, e2, 0),
                                  "the queued read", b, e, g, "and the held one disagree about write", b2, e2);
                            check(refused == (boolean) conflicts.invoke(queuedWrites[j][k], read, b, e, g),
                                  "the queued write", b2, e2, "disagrees about read", b, e, g);
                        }
                    }
                    a.release(read, b, e, g);
                    check(heldReads.isEmpty() && heldWrites.isEmpty(), "released", b, e, g);
                }
            }
        }
        // The other way around: a read request beside each held write range
        for (int b2 : EDGES) {
            for (int e2 : EDGES) {
                a.isRangeOk(write, b2, e2, 0);
                for (int b : EDGES) {
                    for (int e : EDGES) {
                        for (int g : EDGES) {
                            long start = (long) b - g, end = (long) e + g;
                            boolean share = Math.max(Math.max(start, b2), 0) < Math.min(Math.min(end, e2), MAX);
                            boolean refused = !a.isRangeOk(read, b, e, g);
                            if (!refused) {
                                a.release(read, b, e, g);
                            }
                            check(refused || !share, "read", b, e, "ghosts", g, "beside the held write", b2, e2);
                        }
                    }
                }
                a.release(write, b2, e2, 0);
                check(heldReads.isEmpty() && heldWrites.isEmpty(), "released", b2, e2);
            }
        }
    }

    // Whether int arithmetic is exact in every step for a part [b, e) of a call holding [lo, hi).
    static boolean exactPart(long lo, long hi, long b, long e, long g) {
        for (long x : new long[] {-g, lo - g, hi + g, b - g, e + g, e - b, e - b + g, e - b + 2 * g, 2 * g}) {
            if (!isInt(x)) {
                return false;
            }
        }
        return true;
    }

    static void rangeCall(boolean fut, PartIntentKind kind, PartitionableList<Integer> x, int[] cells, int g, int... ends)
            throws Exception {
        int nParts = ends.length / 2;
        long lo = Long.MAX_VALUE, hi = Long.MIN_VALUE;
        var end = new long[nParts];
        for (int p = 0; p < nParts; p++) {
            end[p] = Math.max(ends[2 * p], ends[2 * p + 1]);
            lo = Math.min(lo, ends[2 * p]);
            hi = Math.max(hi, end[p]);
        }
        final long lo_ = lo, hi_ = hi;
        boolean overlap = nParts == 2 && Math.max(ends[0], ends[2]) < Math.min(end[0], end[1])
                && ends[0] < end[0] && ends[2] < end[1];
        var what = name(fut ? "Fut" : "", kind, "ends", ends, "ghosts", g);
        var written = new BitSet[nParts];
        CompletableFuture<Void> f;
        try {
            f = call(fut, kind, ranges(ends), g, x, v -> {
                int p = v.partitionNum();
                try {
                    var a = accountant(x);
                    check(kind == PartIntentKind.WriteOnly || isExactly(reads(a), sat(lo_ - g), sat(hi_ + g)),
                          what, "holds another read range");
                    check(kind == PartIntentKind.ReadOnly || lo_ == hi_ || isExactly(writes(a), (int) lo_, (int) hi_),
                          what, "holds another write range");
                } catch (ReflectiveOperationException e) {
                    throw new AssertionError(e);
                }
                written[p] = checkView(v, cells, ends[2 * p], end[p], g, exactPart(lo_, hi_, ends[2 * p], end[p], g), what);
            });
        } catch (IllegalArgumentException e) {
            check(overlap && kind != PartIntentKind.ReadOnly, what, "rejected:", e.getMessage());
            return;
        }
        await(f);
        check(!overlap || kind == PartIntentKind.ReadOnly, what, "not rejected");
        check(nParts < 2 || !written[0].intersects(written[1]), what, "two parts write one cell");
        check(TestPartitionedRelease.heldRanges(x) == 0, what, "not released");
    }

    static void onePartEdges() throws Exception {
        for (int n : new int[] {8, MAX}) {
            var x = new PartitionableList<>(new Cells(n));
            var cells = probed(n);
            for (int b : EDGES) {
                for (int e : EDGES) {
                    for (int g : EDGES) {
                        for (var kind : KINDS) {
                            // The two call forms by turns: they differ only in what a part returns
                            rangeCall(((b ^ e ^ g) & 1) == 0, kind, x, cells, g, b, e);
                        }
                    }
                }
            }
        }
    }

    static void twoPartEdges() throws Exception {
        var x = new PartitionableList<>(new Cells(8));
        var cells = probed(8);
        int[] ends = {MIN, -1, 0, 3, 8, MAX};
        // The two call forms by turns. The number of turns per choice of ends is odd, so that each kind and ghost count
        // meets both forms.
        int turn = 0;
        for (int b : ends) {
            for (int e : ends) {
                for (int b2 : ends) {
                    for (int e2 : ends) {
                        turn++;
                        for (int g : new int[] {MIN, 0, 1, MAX}) {
                            for (var kind : KINDS) {
                                rangeCall((turn++ & 1) == 0, kind, x, cells, g, b, e, b2, e2);
                            }
                        }
                    }
                }
            }
        }
    }

    // partIndex, exactly.
    static BigInteger index(int part, int numParts, int size, int g) {
        var ws = BigInteger.valueOf(size).subtract(BigInteger.valueOf(g).shiftLeft(1));
        var qr = ws.divideAndRemainder(BigInteger.valueOf(numParts));
        return qr[0].multiply(BigInteger.valueOf(part)).add(qr[1].min(BigInteger.valueOf(part))).add(BigInteger.valueOf(g));
    }

    static long[] chunkStarts(int nChunks, int n, int g) {
        var at = new long[nChunks + 1];
        for (int p = 0; p <= nChunks; p++) {
            at[p] = index(p, nChunks, n, g).longValueExact();
        }
        return at;
    }

    static boolean exactChunks(long[] at, int n, int g) {
        return isInt(2L * g) && isInt(n - 2L * g) && Arrays.stream(at).allMatch(TestPartitionedWrap::isInt);
    }

    static void chunkEdges() throws Exception {
        int turn = 0;
        for (int n : EDGES) {
            if (n < 0) {
                continue;
            }
            var x = new PartitionableList<>(new Cells(n));
            var cells = probed(n);
            for (int g : EDGES) {
                turn++;
                for (int nChunks : new int[] {1, 2, 3, 7, 8, 9, 16, 40}) {
                    var at = chunkStarts(nChunks, n, g);
                    boolean exact = exactChunks(at, n, g);
                    for (var kind : KINDS) {
                        int forms = kind == PartIntentKind.ReadOnly ? 3 : 2;
                        if (nChunks > 9) {
                            // The forms by turns, for the time that they take
                            chunkCall((turn + nChunks / 40) % forms, kind, x, n, cells, g, at, exact);
                            continue;
                        }
                        for (int form = 0; form < forms; form++) {
                            chunkCall(form, kind, x, n, cells, g, at, exact);
                        }
                    }
                }
            }
        }
    }

    static void chunkCall(int form, PartIntentKind kind, PartitionableList<Integer> x, int n, int[] cells, int g, long[] at,
                          boolean exact) throws Exception {
        int nChunks = at.length - 1;
        var what = name("form", form, kind, "size", n, "chunks", nChunks, "ghosts", g);
        var written = new BitSet[nChunks];
        Consumer<PartListView<Integer>> body = v -> {
            int p = v.partitionNum();
            written[p] = checkView(v, cells, at[p], at[p + 1], g,
                                   exact && exactPart(at[0], at[nChunks], at[p], at[p + 1], g), what);
        };
        if (form == 2) {
            await(x.reducePartitioned(nChunks, g, v -> {
                try {
                    // Not the last reduction, over the parts' results
                    if (VIEW_LIST.get(v) instanceof Cells) {
                        body.accept(v);
                    }
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
                return CompletableFuture.completedFuture(0);
            }));
        } else {
            await(call(form == 1, kind, nChunks, g, x, body));
        }
        var all = new BitSet();
        for (var w : written) {
            check(!all.intersects(w), what, "two parts write one cell");
            all.or(w);
        }
        check(TestPartitionedRelease.heldRanges(x) == 0, what, "not released");
    }

    static void partIndexEdges() {
        for (int numParts : EDGES) {
            for (int part : EDGES) {
                if (part < 0 || part > numParts || numParts == 0) {
                    continue;
                }
                for (int size : EDGES) {
                    for (int g : EDGES) {
                        if (size < 0) {
                            continue;
                        }
                        int got = PartitionableList.partIndex(part, numParts, size, g);
                        int want = sat(index(part, numParts, size, g).longValueExact());
                        check(got == want, "partIndex of", part, numParts, size, g, "is", got, "not", want);
                    }
                }
            }
        }
    }

    static BitSet checkChunk(PartListView<Integer> v, int n, int[] cells, int g, long[] at, Object what) {
        int p = v.partitionNum(), last = at.length - 1;
        return checkView(v, cells, at[p], at[p + 1], g,
                         exactChunks(at, n, g) && exactPart(at[0], at[last], at[p], at[p + 1], g), what);
    }

    static void released(Object what, PartitionableList<?>... lists) {
        for (var x : lists) {
            check(TestPartitionedRelease.heldRanges(x) == 0, what, "not released");
        }
    }

    static void twoListEdges() throws Exception {
        for (int n : new int[] {0, 8, MAX}) {
            for (int n2 : new int[] {1, 9, BIG}) {
                var x = new PartitionableList<>(new Cells(n));
                var y = new PartitionableList<>(new Cells(n2));
                int[] cells = probed(n), cells2 = probed(n2);
                for (int g : EDGES) {
                    for (int nChunks : new int[] {1, 2, 5}) {
                        long[] at = chunkStarts(nChunks, n, g), at2 = chunkStarts(nChunks, n2, g);
                        var what = name("sizes", n, n2, "chunks", nChunks, "ghosts", g);
                        var written = new BitSet[nChunks];
                        await(PartitionableList.runPartitioned(nChunks, g, x.read(), y.write(), (v, w) -> {
                            checkChunk(v, n, cells, g, at, what);
                            written[w.partitionNum()] = checkChunk(w, n2, cells2, g, at2, what);
                        }));
                        var all = new BitSet();
                        for (var w : written) {
                            check(!all.intersects(w), what, "two parts write one cell");
                            all.or(w);
                        }
                        await(PartitionableListExt.runPartitionedFut(nChunks, g, x.read(), x.read(), (v, w) -> {
                            checkChunk(v, n, cells, g, at, what);
                            checkChunk(w, n, cells, g, at, what);
                            return CompletableFuture.completedFuture(null);
                        }));
                        released(what, x, y);
                    }
                }
            }
        }
        var x = new PartitionableList<>(new Cells(8));
        var y = new PartitionableList<>(new Cells(9));
        int[] cells = probed(8), cells2 = probed(9);
        for (int b : EDGES) {
            for (int e : EDGES) {
                long end = Math.max(b, e);
                for (int g : EDGES) {
                    boolean exact = exactPart(b, end, b, end, g);
                    var what = name("two lists, ends", b, e, "ghosts", g);
                    await(PartitionableListExt.runPartitionedFut(ranges(b, e), g, x.read(), y.write(), (v, w) -> {
                        checkView(v, cells, b, end, g, exact, what);
                        checkView(w, cells2, b, end, g, exact, what);
                        return CompletableFuture.completedFuture(null);
                    }));
                    await(PartitionableList.runPartitioned(ranges(b, e), g, x.read(), x.read(), (v, w) -> {
                        checkView(v, cells, b, end, g, exact, what);
                        checkView(w, cells, b, end, g, exact, what);
                    }));
                    released(what, x, y);
                }
            }
        }
    }

    static void resizedLists() throws Exception {
        int[] sizes = {0, 1, 4, 8, 9, 20};
        for (int before : sizes) {
            for (int after : sizes) {
                for (int nChunks : new int[] {1, 2, 3, 8}) {
                    // The list has room for the ghosts at the call
                    for (int g = 0; g <= 2 && 2 * g <= before; g++) {
                        for (var kind : KINDS) {
                            resizedCall(0, kind, before, after, nChunks, g);
                            resizedCall(1, kind, before, after, nChunks, g);
                        }
                        resizedCall(2, PartIntentKind.ReadOnly, before, after, nChunks, g);
                        resizedCall(3, PartIntentKind.WriteOnly, before, after, nChunks, g);
                    }
                }
            }
        }
    }

    /**
     * A call of nChunks parts on a list whose size changes before the parts run. The test holds the list's guard while
     * it makes the call and changes the size, so the call is not admitted before. (Another call that holds the list
     * would not do for this: an empty range conflicts with nothing.) Forms: 0 and 1, runPartitioned and
     * runPartitionedFut on one list; 2, reducePartitioned; 3, runPartitioned that reads a list of a constant size and
     * writes the resized one.
     */
    static void resizedCall(int form, PartIntentKind kind, int before, int after, int nChunks, int g) throws Exception {
        var what = name("form", form, kind, "size", before, "then", after, "chunks", nChunks, "ghosts", g);
        var data = new Cells(before);
        var x = new PartitionableList<>(data);
        var constant = new PartitionableList<>(new Cells(9));
        // The cells that the list has when the parts run
        var cells = java.util.stream.IntStream.range(0, after).toArray();
        var at = chunkStarts(nChunks, before, g);
        var written = new AtomicReferenceArray<BitSet>(nChunks);
        var ran = new AtomicInteger();
        Consumer<PartListView<Integer>> body = v -> {
            ran.incrementAndGet();
            written.set(v.partitionNum(), checkChunk(v, before, cells, g, at, what));
        };
        var letGo = TestPartitionedRelease.holdGuard(x);
        CompletableFuture<?> call;
        if (form == 2) {
            call = x.reducePartitioned(nChunks, g, v -> {
                try {
                    // Not the last reduction, over the parts' results
                    if (VIEW_LIST.get(v) == data) {
                        body.accept(v);
                    }
                } catch (IllegalAccessException e) {
                    throw new AssertionError(e);
                }
                return CompletableFuture.completedFuture(0);
            });
        } else if (form == 3) {
            call = PartitionableList.runPartitioned(nChunks, g, constant.read(), x.write(), (u, v) -> body.accept(v));
        } else {
            call = call(form == 1, kind, nChunks, g, x, body);
        }
        check(ran.get() == 0, what, "a part ran before the size changed");
        data.size = after;
        letGo.countDown();
        await(call);
        check(ran.get() == nChunks, what, ran.get(), "parts ran");
        var all = new BitSet();
        for (int p = 0; p < nChunks; p++) {
            check(!all.intersects(written.get(p)), what, "two parts write one cell");
            all.or(written.get(p));
        }
        released(what, x, constant);
    }

    interface Case {
        void run() throws Exception;
    }

    public static void main(String[] args) throws Exception {
        Test.requireAssert();
        Case[] cases = {TestPartitionedWrap::accountantGhosts, TestPartitionedWrap::viewIndices,
            TestPartitionedWrap::ghostRace, TestPartitionedWrap::invertedRace, TestPartitionedWrap::emptyPartRace,
            TestPartitionedWrap::accountantEdges, TestPartitionedWrap::onePartEdges, TestPartitionedWrap::twoPartEdges,
            TestPartitionedWrap::chunkEdges, TestPartitionedWrap::partIndexEdges,
            TestPartitionedWrap::twoListEdges, TestPartitionedWrap::resizedLists};
        long failed = 0, total = 0;
        for (int k = 0; k < cases.length; k++) {
            if (args.length > 0 && Integer.parseInt(args[0]) != k) {
                continue;
            }
            checks = failures = 0;
            long t = System.nanoTime();
            try {
                cases[k].run();
            } catch (Throwable e) {
                check(false, "case", k, "threw", e);
            }
            System.out.println("case " + k + ": " + checks + " checks, " + failures + " failures, "
                               + (System.nanoTime() - t) / 1000000 + " ms");
            total += checks;
            failed += failures;
        }
        if (failed > 0) {
            throw new AssertionError(failed + " of " + total + " checks failed");
        }
        System.out.println("TestPartitionedWrap: " + total + " checks passed");
        System.exit(0);
    }
}
