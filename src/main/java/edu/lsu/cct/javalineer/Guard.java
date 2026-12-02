package edu.lsu.cct.javalineer;

import edu.lsu.cct.javalineer.functionalinterfaces.*;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/**
 * A guard: mutual exclusion with an implicit task queue.
 * <p>
 * Exceptions: every task given to {@code runGuarded} or {@code runCondition} runs through {@link Pool#runCapturing},
 * {@link CondTask#runCapturing} or, for a single-guard {@code runGuarded}, the same capture in its own task node
 * ({@code GuardTask}, which is the future returned), so a task which throws completes its future exceptionally
 * instead of propagating the exception to whoever happened to run it (which, for an uncontended guard, is the caller
 * of {@code runGuarded}). The guards are released whether or not the task throws, and tasks queued behind it still
 * run. The failure is reported to the handler set by {@link Pool#setTaskFailureHandler}, if any. A conditional task
 * which throws is finished: it is not retried.
 */
@SuppressWarnings("unused")
public class Guard implements Comparable<Guard> {
    /**
     * The next guard's id. Guards are acquired in ascending id order, and deadlock freedom rests on that order being
     * total, so ids must never repeat and the comparison must never wrap. With 64 bits the counter would take
     * nearly 300 years to wrap at a billion guards a second; a 32-bit counter wrapped after 2^32 guards, and its
     * comparison by subtraction stopped being transitive once two live guards' ids were 2^31 apart (36 minutes at a
     * million guards a second, with one guard made at startup still alive).
     */
    final static AtomicLong nextId = new AtomicLong(0);
    /**
     * Whether a task holds this guard: a diagnostic, for assertions and toString only. Nothing in the queue protocol
     * reads it (mutual exclusion and the ordering between a task and its successor come from the queue's own
     * atomic steps on the tail and on each task's next), so it is set and cleared only inside assert statements:
     * with assertions enabled every acquisition still checks that the guard was free and every release that it was
     * held; without, the two atomic read-modify-writes per task that maintained it are gone. They were the running
     * task's only writes to the guard's line, which the issuers' getAndSet on the tail, allocated next to it, kept
     * taking away until the tail was padded (see next, and proof/notes/guards-slowdown-bisect.md, 6.10). Without
     * assertions it stays false.
     */
    final AtomicBoolean locked = new AtomicBoolean(false);
    final long id = nextId.getAndIncrement();

    public String toString() {
        return "g[" + id + "," + (locked.get() ? "T" : "F") + "]";
    }

    public int compareTo(Guard g) {
        return Long.compare(this.id, g.id);
    }

    @Override
    public boolean equals(Object o) {
        if (o == null || getClass() != o.getClass()) return false;
        Guard guard = (Guard) o;
        return id == guard.id;
    }

    @Override
    public int hashCode() {
        return Long.hashCode(id);
    }

    /**
     * The tail of this guard's task queue (the last task enqueued), or null if no task was ever enqueued. Every
     * issuer writes it (getAndSet), so its cache line is under constant write traffic while the guard is contended.
     * As a plain separate object it would not stay off the guard's line: the constructor allocates the guard, then
     * locked, then the tail, contiguously, so a 16-byte AtomicReference usually shares a line with the guard object
     * (read on every operation: next, the cached one-guard set) and with locked (measured: on the guard's or
     * locked's line in about 98% of allocations; proof/notes/guards-slowdown-bisect.md, 6.10). It is therefore a
     * GuardTail, padded so that no other object shares its value's line, at 152 bytes per guard instead of 16.
     */
    final GuardTail next = new GuardTail();

    /**
     * Runs r while holding this guard.
     *
     * @param r The task.
     * @return A future which completes when r returns, or completes exceptionally if r throws. When r was queued
     *         behind another holder of the guard, it is the task's queue node itself (a package-private
     *         {@code GuardTask}), so no separate future is allocated. When r ran inline in this call (the guard was
     *         free, or its last holder was released before the link), it is already complete when the call returns; with inline completion (IC, the default) it is
     *         then a new future, whose result was written by a release-mode store, not by a volatile write: hand it to
     *         another thread only by a safe publication (a volatile or final field, a lock, a concurrent collection,
     *         a task submission). A thread that reads it through a data race may see it incomplete, and is ordered
     *         after r only if it sees it complete. Either way each call
     *         returns a future of its own, whose identity and class are otherwise unspecified.
     */
    public CompletableFuture<Void> runGuarded(Runnable r) {
        return runGuarded_(self(), r);
    }

    /**
     * The one-guard set of this guard, which every single-guard task holds, built on first use instead of once
     * per task. A plain field with a benign race: GuardSet is immutable (final fields only), so a thread which
     * sees the reference sees a complete set, and two threads racing on the first use at worst build two equal
     * sets, either of which is correct.
     */
    private GuardSet self;

    private GuardSet self() {
        GuardSet s = self;
        if (s == null) {
            s = GuardSet.ofUnshared(this);
            self = s;
        }
        return s;
    }

    private CompletableFuture<Void> runGuarded_(GuardSet guardsHeld, Runnable r) {
        GuardTask gTask = new GuardTask(this, r, guardsHeld);
        assert gTask.isUserTask();
        var prev = next.getAndSet(gTask);
        if (prev == null || !prev.link(gTask)) {
            // The guard was free, or the predecessor was released before the link: the task runs here, inline.
            if (GuardTask.IC) {
                // IC: no other thread can hold the task as a future yet, so it is not completed; the call returns a
                // future made complete instead (one CAS fewer per inline acquisition). runOwn releases and drains
                // as run does.
                Throwable failure = gTask.runOwn();
                // Under the debug pool, tasks submitted inside the body run now, after the release (see DebugPool).
                Pool.drainDeferred();
                return GuardTask.doneNow(failure);
            }
            gTask.run();
            // Under the debug pool, tasks submitted inside the body run now, after the release (see DebugPool).
            Pool.drainDeferred();
        }
        // A task linked behind a live node is returned and completed by whoever runs it.
        return gTask;
    }

    void dummyRunGuarded(GuardTask gTask) {
        assert gTask.isDummyTask();
        var prev = next.getAndSet(gTask);
        if (prev == null) {
            gTask.run();
        } else {
            if (!prev.link(gTask)) {
                gTask.run();
            }
        }
    }

    // Single guard
    public static CompletableFuture<Void> runGuarded(final Guard g1, Runnable r) {
        return g1.runGuarded(r);
    }

    // Multiple guards
    public static CompletableFuture<Void> runGuarded(Runnable r, final Guard... guards) {
        if (guards.length == 0) {
            var done = new CompletableFuture<Void>();
            Pool.runCapturing(r, done);
            return done;
        } else if (guards.length == 1) {
            return guards[0].runGuarded(r);
        } else {
            return runGuarded(GuardSet.of(guards), r);
        }
    }

    /**
     * Runs r while holding every guard of gs.
     *
     * @return A future which completes when r returns, or completes exceptionally if r throws. When r ran inside this
     *         call, it is already complete when the call returns; with inline completion (IC, the default) its
     *         result was then written by a release-mode store, not by a volatile write: hand it to another thread
     *         only by a safe publication (a volatile or final field, a lock, a concurrent collection, a task
     *         submission). A thread that reads it through a data race may see it incomplete, and is ordered after r
     *         only if it sees it complete. Each call returns a future of its own,
     *         whose identity and class are otherwise unspecified.
     */
    public static CompletableFuture<Void> runGuarded(GuardSet gs, Runnable r) {
        if (gs.size() == 0) {
            var done = new CompletableFuture<Void>();
            Pool.runCapturing(r, done);
            return done;
        } else if (gs.size() == 1) {
            return runGuarded(gs.get(0), r);
        }

        if (GuardTask.SM) {
            // Round four SM: one acquisition object (also the future), an array of nodes, no lambdas; and IC.
            return GuardTask.Multi.acquire(gs, r);
        }

        var done = new CompletableFuture<Void>();
        assert gs.size() > 1;

        // Every node of a multi-guard acquisition is a dummy task: a free_ loop which hands a guard to one of them
        // runs it and stops, leaving the guard held, and run() does not free it. The last one runs the body and then
        // releases every guard itself (GuardTask.releaseAll), so its successors never run on this thread before all
        // of the guards are free (claims review F5 (b)).
        List<GuardTask> guardTasks = new ArrayList<>();
        for (Guard guard : gs) {
            guardTasks.add(new GuardTask(guard, gs));
        }

        int last = gs.size() - 1;
        assert guardTasks.size() == gs.size();

        // Set up the ultimate task: it holds every guard when it runs
        guardTasks.get(last).setRun(() -> {
            // As in GuardTask.run_, the guards held before the body are restored when it ends (HS: written only when
            // they change; see run_).
            var tr = GuardTask.Trampoline.current();
            GuardSet outerHeld = tr.enterHeld(gs);
            GuardTask.assertLocked(gs);

            // Never throws, so the guards below are always released. Counted as a body, as run_ counts a user
            // task's, so that a single-guard acquisition nested in it defers its successors (GuardTask.free_). The
            // count stays up over the release too, which submits a successor while later guards are still held:
            // code that runs there (the debug pool, an executor that acquires guards) must treat it as a body.
            tr.bodies++;
            try {
                try {
                    Pool.runCapturing(r, done);
                } finally {
                    tr.exitHeld(outerHeld);
                }
                // HS: the release is counted in bodies but holds no set; held() reads the enclosing body's.
                if (GuardTask.HS) {
                    tr.releases++;
                }
                try {
                    GuardTask.releaseAll(guardTasks);
                } finally {
                    if (GuardTask.HS) {
                        tr.releases--;
                    }
                }
            } finally {
                tr.bodies--;
            }
        });

        // Prior tasks, each calls the next
        for (int i = 0; i < last; i++) {
            final int next = i + 1;
            final var guardTask = guardTasks.get(i);
            final var guardNext = gs.get(next);
            final var guardTaskNext = guardTasks.get(next);
            guardTask.setRun(() -> {
                guardNext.dummyRunGuarded(guardTaskNext);
            });
        }
        
        // Kick the whole thing off
        gs.get(0).dummyRunGuarded(guardTasks.get(0));
        // Under the debug pool, tasks submitted inside the body, if it ran here, run now, after the release (see
        // DebugPool).
        Pool.drainDeferred();
        
        return done;
    }

    public static CondContext<CondTask0> newCondition(GuardSet guards) {
        return CondContext.newCond(guards);
    }

    public static CondContext<CondTask0> newCondition(Guard... guards) {
        return CondContext.newCond(guards);
    }

    public static CompletableFuture<Void> runCondition(final CondContext<CondTask0> ctx, final CondCheck0 c) {
        return Guard.runCondition(ctx, new CondTask0(c));
    }

    public static <T> CompletableFuture<Void> runCondition(final CondContext<CondTask0> ctx,
                                                           final CondTask0 c) {
        return ctx.runCondition(c);
    }

    public static <T> CondContext<CondTask1<T>> newCondition(final GuardVar<T> gv1) {
        return CondContext.newCond(gv1);
    }

    public static <T> CompletableFuture<Void> runCondition(final CondContext<CondTask1<T>> ctx,
                                                           final CondCheck1<T> c) {
        return Guard.runCondition(ctx, new CondTask1<>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T> CompletableFuture<Void> runCondition(final CondContext<CondTask1<T>> ctx,
                                                           final CondTask1<T> c) {
        c.set1((Var<T>) ctx.getVar(0));
        return ctx.runCondition(c);
    }

    public static <T> CompletableFuture<Void> runGuarded(final GuardVar<T> g, final GuardTask1<T> c) {
        return g.runGuarded(() -> c.run(g.var));
    }

    public static boolean has(Guard g) {
        GuardSet gs = GuardTask.GUARDS_HELD.get();
        if (gs == null) {
            return false;
        }
        return gs.contains(g);
    }

    public static boolean has(Collection<Guard> guards) {
        GuardSet gs = GuardTask.GUARDS_HELD.get();
        if (gs == null) {
            return false;
        }
        return guards.stream().allMatch(Guard::has);
    }

    /**
     * Calls {@code call} on a fresh stack and returns what it returns, as a plain call would, with no hooks. See
     * {@link #callOnFreshStack(Supplier, Runnable, Runnable)}.
     */
    public static <T> T callOnFreshStack(Supplier<T> call) {
        return FreshStack.call(call, null, null);
    }

    /**
     * Calls {@code call} on a fresh stack, another thread's, while this thread waits for it, and returns what it
     * returns, or throws what it throws. To {@code call}, and to every guard operation it makes, this is a plain
     * call: it runs with this thread's guard state, the object itself lent for the call, so {@link #has}, a nested
     * acquisition (which runs inline if its guards are free and queues if one is held below it), and the release of
     * a guard (whose successor goes where it would have gone from here) all behave as they would on this thread's own
     * stack, and whatever the call left in that state is this thread's when it returns. Nothing else runs on this
     * thread meanwhile. Its use is a deep chain of calls, each completing inside the one below, which would overflow
     * one stack: past some depth the caller makes the next call through this, and the chain goes on with a whole
     * stack ({@link #freshStackSize()}) to spare.
     * <p>
     * <b>Order and memory.</b> Everything this thread did before the call happens before the call, and everything the
     * call did happens before this method returns, as with a thread's start and join. The handoff is a volatile write
     * and read each way.
     * <p>
     * <b>Failure.</b> A {@link Throwable} that {@code call} throws, an {@link Error} or {@link StackOverflowError}
     * included, is rethrown here as the same object, unwrapped and unreported (a plain call reports nothing either:
     * Javalineer's task failure handler hears of it if it escapes a task's body, as from an inline call). Being the
     * same object, it carries the stack trace it was made with, the fresh stack's: this thread's frames, below the
     * call, are not in it, as they would be had the call run inline. (They aren't added as a suppressed throwable
     * either: that would change the object, and an exception object thrown again and again would collect one per
     * throw. A caller that wants them can catch and add its own.) If no fresh stack can be started (the JVM or the OS
     * refuses a thread), {@code call} does not run, the guard state is untouched, and an {@link OutOfMemoryError}
     * saying so is thrown, with the refusal as its cause: never a fallback to running {@code call} on this stack,
     * which would lose the guarantee without a sign. If this thread itself fails while it waits (a
     * {@link StackOverflowError} above all, since the caller is deep by design), it still waits for {@code call} to
     * end, busy-waiting from then on (a spin that makes no call, since the stack may have no room for one), so it
     * holds a processor for the rest of {@code call}, plus up to 10 seconds if the failure kept the helper from being
     * woken. Only then does it throw its own throwable, with the one {@code call} threw, if any, added as
     * suppressed; {@code call}'s result, if it returned one, is discarded. This method never returns or throws while
     * {@code call} may still run on this thread's guard state.
     * <p>
     * <b>Resources.</b> Each fresh stack is a helper thread whose whole stack ({@link #freshStackSize()}, 256 MB by
     * default) is reserved as address space while it lives; only the pages a call touches use memory. Helpers are
     * reused, and one idle for 10 seconds ends. A chain of nested calls holds one helper per level of nesting, so its
     * reservation grows by the stack size a level: under a limit on address space ({@code ulimit -v}), or with strict
     * overcommit ({@code vm.overcommit_memory=2}), where a reservation counts fully against the commit limit, the
     * number of nested calls at once is bounded, and the call past the bound fails with the
     * {@link OutOfMemoryError} above.
     * <p>
     * <b>Hooks</b>, for the caller's own thread-local state, which Javalineer can't know: {@code enter} runs on the
     * fresh stack after the guard state is installed and before {@code call}, and {@code exit} runs there after
     * {@code call} returns or throws, before the guard state is removed. Either may be null. If {@code enter} throws,
     * neither {@code call} nor {@code exit} runs, and its throwable is rethrown here. If {@code exit} throws, its
     * throwable is rethrown here, or, if {@code call} threw, added to that one as suppressed. Typically the caller
     * captures its thread-local objects before the call, {@code enter} sets them on the fresh stack's thread, and
     * {@code exit} removes them there: lend, as Javalineer does its own.
     * <p>
     * <b>Also lent:</b> the context class loader, and the interrupt status (set on the fresh stack if this thread's
     * was set; set here on return if the call left it set). An interrupt of this thread while it waits is remembered
     * and set again on return, as {@link Thread#join} would leave it to a plain call's caller. <b>Not lent:</b> the
     * thread's identity ({@link Thread#currentThread()}, its name, its other thread-locals), monitors and locks it
     * holds, and a class initialization it is in the middle of.
     * <p>
     * <b>Premise: {@code call} never waits</b>, neither for pool work nor for this thread. It holds this thread for its
     * whole length, as a plain call would, so waiting on pool work is no less safe than from the caller itself (and,
     * like that, deadlocks if the caller is the pool's only free worker). Waiting for something this thread holds by
     * its identity (a monitor or lock it holds, a class it is initializing) deadlocks here though it wouldn't inline.
     * {@link Pool#join} on a fresh stack, when it would wait, throws {@link IllegalStateException}; nothing else is
     * detected.
     *
     * @param call  The call. Not null.
     * @param enter Run on the fresh stack before {@code call}, or null.
     * @param exit  Run on the fresh stack after {@code call}, or null.
     * @return What {@code call} returned.
     */
    public static <T> T callOnFreshStack(Supplier<T> call, Runnable enter, Runnable exit) {
        return FreshStack.call(call, enter, exit);
    }

    /**
     * The size of the stack each {@link #callOnFreshStack} call gets, in bytes, as requested of the JVM:
     * JAVALINEER_FRESH_STACK_SIZE, 256 MB by default (bytes, or with a suffix k, m or g). A caller counting its
     * depth to decide when to take a fresh stack can scale its bound on one by this against its own stack's size.
     *
     * @return The size, in bytes.
     */
    public static long freshStackSize() {
        return FreshStack.SIZE;
    }

    /*
     * The guards of the body running on this thread, which runGuardedEtAl acquires together with more. Outside a
     * guarded body there are none (GUARDS_HELD is null, as on a pool thread between tasks, or after an inline body
     * has ended), and runGuardedEtAl is a misuse: it fails here rather than with a NullPointerException.
     */
    static GuardSet heldForEtAl() {
        GuardSet gs = GuardTask.GUARDS_HELD.get();
        if (gs == null) {
            throw new IllegalStateException("runGuardedEtAl called outside a guarded body");
        }
        return gs;
    }

    public long getId() {
        return id;
    }

// region Generated by mkguards.py

    public static <T1, T2> CondContext<CondTask2<T1, T2>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2) {
        return CondContext.newCond(gv1, gv2);
    }

    public static <T1, T2> CompletableFuture<Void> runCondition(
            final CondContext<CondTask2<T1, T2>> ctx,
            final CondCheck2<T1, T2> c) {
        return Guard.runCondition(ctx, new CondTask2<T1, T2>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2> CompletableFuture<Void> runCondition(
            final CondContext<CondTask2<T1, T2>> ctx,
            final CondTask2<T1, T2> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        return ctx.runCondition(c);
    }

    public static <T1, T2> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardTask2<T1, T2> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2), () -> c.run(gv1.var, gv2.var));
    }

    public static <T1, T2> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardTask2<T1, T2> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2)), () -> c.run(gv1.var, gv2.var));
    }

    public static <T1, T2, T3> CondContext<CondTask3<T1, T2, T3>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3) {
        return CondContext.newCond(gv1, gv2, gv3);
    }

    public static <T1, T2, T3> CompletableFuture<Void> runCondition(
            final CondContext<CondTask3<T1, T2, T3>> ctx,
            final CondCheck3<T1, T2, T3> c) {
        return Guard.runCondition(ctx, new CondTask3<T1, T2, T3>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3> CompletableFuture<Void> runCondition(
            final CondContext<CondTask3<T1, T2, T3>> ctx,
            final CondTask3<T1, T2, T3> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardTask3<T1, T2, T3> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3), () -> c.run(gv1.var, gv2.var, gv3.var));
    }

    public static <T1, T2, T3> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardTask3<T1, T2, T3> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3)), () -> c.run(gv1.var, gv2.var, gv3.var));
    }


    public static <T1, T2, T3, T4> CondContext<CondTask4<T1, T2, T3, T4>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4) {
        return CondContext.newCond(gv1, gv2, gv3, gv4);
    }

    public static <T1, T2, T3, T4> CompletableFuture<Void> runCondition(
            final CondContext<CondTask4<T1, T2, T3, T4>> ctx,
            final CondCheck4<T1, T2, T3, T4> c) {
        return Guard.runCondition(ctx, new CondTask4<T1, T2, T3, T4>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4> CompletableFuture<Void> runCondition(
            final CondContext<CondTask4<T1, T2, T3, T4>> ctx,
            final CondTask4<T1, T2, T3, T4> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardTask4<T1, T2, T3, T4> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var));
    }

    public static <T1, T2, T3, T4> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardTask4<T1, T2, T3, T4> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var));
    }


    public static <T1, T2, T3, T4, T5> CondContext<CondTask5<T1, T2, T3, T4, T5>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5);
    }

    public static <T1, T2, T3, T4, T5> CompletableFuture<Void> runCondition(
            final CondContext<CondTask5<T1, T2, T3, T4, T5>> ctx,
            final CondCheck5<T1, T2, T3, T4, T5> c) {
        return Guard.runCondition(ctx, new CondTask5<T1, T2, T3, T4, T5>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5> CompletableFuture<Void> runCondition(
            final CondContext<CondTask5<T1, T2, T3, T4, T5>> ctx,
            final CondTask5<T1, T2, T3, T4, T5> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardTask5<T1, T2, T3, T4, T5> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var));
    }

    public static <T1, T2, T3, T4, T5> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardTask5<T1, T2, T3, T4, T5> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var));
    }


    public static <T1, T2, T3, T4, T5, T6> CondContext<CondTask6<T1, T2, T3, T4, T5, T6>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6);
    }

    public static <T1, T2, T3, T4, T5, T6> CompletableFuture<Void> runCondition(
            final CondContext<CondTask6<T1, T2, T3, T4, T5, T6>> ctx,
            final CondCheck6<T1, T2, T3, T4, T5, T6> c) {
        return Guard.runCondition(ctx, new CondTask6<T1, T2, T3, T4, T5, T6>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6> CompletableFuture<Void> runCondition(
            final CondContext<CondTask6<T1, T2, T3, T4, T5, T6>> ctx,
            final CondTask6<T1, T2, T3, T4, T5, T6> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardTask6<T1, T2, T3, T4, T5, T6> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var));
    }

    public static <T1, T2, T3, T4, T5, T6> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardTask6<T1, T2, T3, T4, T5, T6> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7> CondContext<CondTask7<T1, T2, T3, T4, T5, T6, T7>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7);
    }

    public static <T1, T2, T3, T4, T5, T6, T7> CompletableFuture<Void> runCondition(
            final CondContext<CondTask7<T1, T2, T3, T4, T5, T6, T7>> ctx,
            final CondCheck7<T1, T2, T3, T4, T5, T6, T7> c) {
        return Guard.runCondition(ctx, new CondTask7<T1, T2, T3, T4, T5, T6, T7>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7> CompletableFuture<Void> runCondition(
            final CondContext<CondTask7<T1, T2, T3, T4, T5, T6, T7>> ctx,
            final CondTask7<T1, T2, T3, T4, T5, T6, T7> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardTask7<T1, T2, T3, T4, T5, T6, T7> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardTask7<T1, T2, T3, T4, T5, T6, T7> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8> CondContext<CondTask8<T1, T2, T3, T4, T5, T6, T7, T8>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8> CompletableFuture<Void> runCondition(
            final CondContext<CondTask8<T1, T2, T3, T4, T5, T6, T7, T8>> ctx,
            final CondCheck8<T1, T2, T3, T4, T5, T6, T7, T8> c) {
        return Guard.runCondition(ctx, new CondTask8<T1, T2, T3, T4, T5, T6, T7, T8>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8> CompletableFuture<Void> runCondition(
            final CondContext<CondTask8<T1, T2, T3, T4, T5, T6, T7, T8>> ctx,
            final CondTask8<T1, T2, T3, T4, T5, T6, T7, T8> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardTask8<T1, T2, T3, T4, T5, T6, T7, T8> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardTask8<T1, T2, T3, T4, T5, T6, T7, T8> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9> CondContext<CondTask9<T1, T2, T3, T4, T5, T6, T7, T8, T9>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9> CompletableFuture<Void> runCondition(
            final CondContext<CondTask9<T1, T2, T3, T4, T5, T6, T7, T8, T9>> ctx,
            final CondCheck9<T1, T2, T3, T4, T5, T6, T7, T8, T9> c) {
        return Guard.runCondition(ctx, new CondTask9<T1, T2, T3, T4, T5, T6, T7, T8, T9>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9> CompletableFuture<Void> runCondition(
            final CondContext<CondTask9<T1, T2, T3, T4, T5, T6, T7, T8, T9>> ctx,
            final CondTask9<T1, T2, T3, T4, T5, T6, T7, T8, T9> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardTask9<T1, T2, T3, T4, T5, T6, T7, T8, T9> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardTask9<T1, T2, T3, T4, T5, T6, T7, T8, T9> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> CondContext<CondTask10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> CompletableFuture<Void> runCondition(
            final CondContext<CondTask10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10>> ctx,
            final CondCheck10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> c) {
        return Guard.runCondition(ctx, new CondTask10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> CompletableFuture<Void> runCondition(
            final CondContext<CondTask10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10>> ctx,
            final CondTask10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardTask10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardTask10<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> CondContext<CondTask11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> CompletableFuture<Void> runCondition(
            final CondContext<CondTask11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11>> ctx,
            final CondCheck11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> c) {
        return Guard.runCondition(ctx, new CondTask11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> CompletableFuture<Void> runCondition(
            final CondContext<CondTask11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11>> ctx,
            final CondTask11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        c.set11((Var<T11>) ctx.getVar(10));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardTask11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardTask11<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> CondContext<CondTask12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> CompletableFuture<Void> runCondition(
            final CondContext<CondTask12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12>> ctx,
            final CondCheck12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> c) {
        return Guard.runCondition(ctx, new CondTask12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> CompletableFuture<Void> runCondition(
            final CondContext<CondTask12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12>> ctx,
            final CondTask12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        c.set11((Var<T11>) ctx.getVar(10));
        c.set12((Var<T12>) ctx.getVar(11));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardTask12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardTask12<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> CondContext<CondTask13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> CompletableFuture<Void> runCondition(
            final CondContext<CondTask13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13>> ctx,
            final CondCheck13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> c) {
        return Guard.runCondition(ctx, new CondTask13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> CompletableFuture<Void> runCondition(
            final CondContext<CondTask13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13>> ctx,
            final CondTask13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        c.set11((Var<T11>) ctx.getVar(10));
        c.set12((Var<T12>) ctx.getVar(11));
        c.set13((Var<T13>) ctx.getVar(12));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardTask13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardTask13<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> CondContext<CondTask14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> CompletableFuture<Void> runCondition(
            final CondContext<CondTask14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14>> ctx,
            final CondCheck14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> c) {
        return Guard.runCondition(ctx, new CondTask14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> CompletableFuture<Void> runCondition(
            final CondContext<CondTask14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14>> ctx,
            final CondTask14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        c.set11((Var<T11>) ctx.getVar(10));
        c.set12((Var<T12>) ctx.getVar(11));
        c.set13((Var<T13>) ctx.getVar(12));
        c.set14((Var<T14>) ctx.getVar(13));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardTask14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardTask14<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> CondContext<CondTask15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> CompletableFuture<Void> runCondition(
            final CondContext<CondTask15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15>> ctx,
            final CondCheck15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> c) {
        return Guard.runCondition(ctx, new CondTask15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> CompletableFuture<Void> runCondition(
            final CondContext<CondTask15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15>> ctx,
            final CondTask15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        c.set11((Var<T11>) ctx.getVar(10));
        c.set12((Var<T12>) ctx.getVar(11));
        c.set13((Var<T13>) ctx.getVar(12));
        c.set14((Var<T14>) ctx.getVar(13));
        c.set15((Var<T15>) ctx.getVar(14));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardTask15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardTask15<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16> CondContext<CondTask16<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16> CompletableFuture<Void> runCondition(
            final CondContext<CondTask16<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16>> ctx,
            final CondCheck16<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16> c) {
        return Guard.runCondition(ctx, new CondTask16<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16> CompletableFuture<Void> runCondition(
            final CondContext<CondTask16<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16>> ctx,
            final CondTask16<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        c.set11((Var<T11>) ctx.getVar(10));
        c.set12((Var<T12>) ctx.getVar(11));
        c.set13((Var<T13>) ctx.getVar(12));
        c.set14((Var<T14>) ctx.getVar(13));
        c.set15((Var<T15>) ctx.getVar(14));
        c.set16((Var<T16>) ctx.getVar(15));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardTask16<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var, gv16.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardTask16<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var, gv16.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17> CondContext<CondTask17<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardVar<T17> gv17) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16, gv17);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17> CompletableFuture<Void> runCondition(
            final CondContext<CondTask17<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17>> ctx,
            final CondCheck17<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17> c) {
        return Guard.runCondition(ctx, new CondTask17<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17> CompletableFuture<Void> runCondition(
            final CondContext<CondTask17<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17>> ctx,
            final CondTask17<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        c.set11((Var<T11>) ctx.getVar(10));
        c.set12((Var<T12>) ctx.getVar(11));
        c.set13((Var<T13>) ctx.getVar(12));
        c.set14((Var<T14>) ctx.getVar(13));
        c.set15((Var<T15>) ctx.getVar(14));
        c.set16((Var<T16>) ctx.getVar(15));
        c.set17((Var<T17>) ctx.getVar(16));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardVar<T17> gv17,
            final GuardTask17<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16, gv17), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var, gv16.var, gv17.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardVar<T17> gv17,
            final GuardTask17<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16, gv17)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var, gv16.var, gv17.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18> CondContext<CondTask18<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardVar<T17> gv17,
            final GuardVar<T18> gv18) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16, gv17, gv18);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18> CompletableFuture<Void> runCondition(
            final CondContext<CondTask18<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18>> ctx,
            final CondCheck18<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18> c) {
        return Guard.runCondition(ctx, new CondTask18<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18> CompletableFuture<Void> runCondition(
            final CondContext<CondTask18<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18>> ctx,
            final CondTask18<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        c.set11((Var<T11>) ctx.getVar(10));
        c.set12((Var<T12>) ctx.getVar(11));
        c.set13((Var<T13>) ctx.getVar(12));
        c.set14((Var<T14>) ctx.getVar(13));
        c.set15((Var<T15>) ctx.getVar(14));
        c.set16((Var<T16>) ctx.getVar(15));
        c.set17((Var<T17>) ctx.getVar(16));
        c.set18((Var<T18>) ctx.getVar(17));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardVar<T17> gv17,
            final GuardVar<T18> gv18,
            final GuardTask18<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16, gv17, gv18), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var, gv16.var, gv17.var, gv18.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardVar<T17> gv17,
            final GuardVar<T18> gv18,
            final GuardTask18<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16, gv17, gv18)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var, gv16.var, gv17.var, gv18.var));
    }


    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19> CondContext<CondTask19<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19>> newCondition(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardVar<T17> gv17,
            final GuardVar<T18> gv18,
            final GuardVar<T19> gv19) {
        return CondContext.newCond(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16, gv17, gv18, gv19);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19> CompletableFuture<Void> runCondition(
            final CondContext<CondTask19<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19>> ctx,
            final CondCheck19<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19> c) {
        return Guard.runCondition(ctx, new CondTask19<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19>(c));
    }

    @SuppressWarnings("unchecked")
    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19> CompletableFuture<Void> runCondition(
            final CondContext<CondTask19<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19>> ctx,
            final CondTask19<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19> c) {
        c.set1((Var<T1>) ctx.getVar(0));
        c.set2((Var<T2>) ctx.getVar(1));
        c.set3((Var<T3>) ctx.getVar(2));
        c.set4((Var<T4>) ctx.getVar(3));
        c.set5((Var<T5>) ctx.getVar(4));
        c.set6((Var<T6>) ctx.getVar(5));
        c.set7((Var<T7>) ctx.getVar(6));
        c.set8((Var<T8>) ctx.getVar(7));
        c.set9((Var<T9>) ctx.getVar(8));
        c.set10((Var<T10>) ctx.getVar(9));
        c.set11((Var<T11>) ctx.getVar(10));
        c.set12((Var<T12>) ctx.getVar(11));
        c.set13((Var<T13>) ctx.getVar(12));
        c.set14((Var<T14>) ctx.getVar(13));
        c.set15((Var<T15>) ctx.getVar(14));
        c.set16((Var<T16>) ctx.getVar(15));
        c.set17((Var<T17>) ctx.getVar(16));
        c.set18((Var<T18>) ctx.getVar(17));
        c.set19((Var<T19>) ctx.getVar(18));
        return ctx.runCondition(c);
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19> CompletableFuture<Void> runGuarded(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardVar<T17> gv17,
            final GuardVar<T18> gv18,
            final GuardVar<T19> gv19,
            final GuardTask19<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19> c) {
        return Guard.runGuarded(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16, gv17, gv18, gv19), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var, gv16.var, gv17.var, gv18.var, gv19.var));
    }

    public static <T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19> CompletableFuture<Void> runGuardedEtAl(
            final GuardVar<T1> gv1,
            final GuardVar<T2> gv2,
            final GuardVar<T3> gv3,
            final GuardVar<T4> gv4,
            final GuardVar<T5> gv5,
            final GuardVar<T6> gv6,
            final GuardVar<T7> gv7,
            final GuardVar<T8> gv8,
            final GuardVar<T9> gv9,
            final GuardVar<T10> gv10,
            final GuardVar<T11> gv11,
            final GuardVar<T12> gv12,
            final GuardVar<T13> gv13,
            final GuardVar<T14> gv14,
            final GuardVar<T15> gv15,
            final GuardVar<T16> gv16,
            final GuardVar<T17> gv17,
            final GuardVar<T18> gv18,
            final GuardVar<T19> gv19,
            final GuardTask19<T1, T2, T3, T4, T5, T6, T7, T8, T9, T10, T11, T12, T13, T14, T15, T16, T17, T18, T19> c) {
        var held = heldForEtAl();
        return Guard.runGuarded(held.union(GuardSet.ofUnshared(gv1, gv2, gv3, gv4, gv5, gv6, gv7, gv8, gv9, gv10, gv11, gv12, gv13, gv14, gv15, gv16, gv17, gv18, gv19)), () -> c.run(gv1.var, gv2.var, gv3.var, gv4.var, gv5.var, gv6.var, gv7.var, gv8.var, gv9.var, gv10.var, gv11.var, gv12.var, gv13.var, gv14.var, gv15.var, gv16.var, gv17.var, gv18.var, gv19.var));
    }

// endregion

}
