package edu.lsu.cct.javalineer;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A node of a guard's task queue. A user task (one single-guard {@link Guard#runGuarded(Runnable)}) is also the
 * future that call returns: run_ completes it when the task's runnable returns, or completes it exceptionally if the
 * runnable throws, before the guard is released. That saves the separate future and the capturing wrapper which
 * would otherwise be allocated per operation and kept alive in the queue. The queue machinery reads only r, next,
 * guard, guardsHeld and isDummyTask, never the future's state, so a caller who completes, cancels or obtrudes the
 * returned future changes only what the future reports, as with a separate future. Dummy tasks (the nodes of a
 * multi-guard acquisition) are never completed; the multi-guard list form returns a future of its own, and with SM the block is the future. With IC (round
 * four, {@link #IC}) a user task that runs inline in its issuer's call is not completed either: the call returns a
 * future made complete instead ({@link #runOwn}).
 * <p>
 * Not public API: the class, its constructors, {@link #run()} and {@link #setRun(Runnable)} are package-private, so
 * code outside this package sees a task only as the {@code CompletableFuture<Void>} that runGuarded returns. It
 * cannot name the class, so it cannot cast the future back to a task and run it, or give it a new runnable: a
 * task runs once, and only when the queue hands it its guard (runGuarded_, free_, handOff_). Only the future's
 * own methods are reachable, and those affect only what the future reports (above).
 * <p>
 * Not final for the sake of {@link Dummy}, the node of a slim multi-guard acquisition (round four, {@link #SM}), its
 * only subclass; the queue machinery treats a Dummy exactly as any dummy task, and run_ tells it apart by a class
 * test.
 */
class GuardTask extends CompletableFuture<Void> {
    /**
     * The link to the successor: null, then the successor or {@link #DONE}, then DONE for good. Every write goes
     * through {@link #NEXT}: the enqueuer's compareAndSet from null to the successor ({@link #link}), the release's
     * compareAndSet from null to DONE when it finds no successor, and its setRelease of DONE over a successor it
     * found ({@link #takeNext}). The plain reads are volatile reads: link's check for DONE before its CAS, and
     * takeNext's read of a linked successor (and its read again after a failed CAS), each of which synchronizes with
     * the write it sees (see there); also toString. A field of the task itself rather than a separate
     * AtomicReference, so the queue costs one object (and one cache line) less per task.
     */
    private volatile GuardTask next;
    private static final VarHandle NEXT;

    static {
        try {
            NEXT = MethodHandles.lookup().findVarHandle(GuardTask.class, "next", GuardTask.class);
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    final static GuardTask DONE = new GuardTask(null, () -> {
        assert false : "DONE should not be executed";
    }, null);


    /**
     * The guards held by the body running on this thread, or null outside a body. Kept in the thread's
     * {@link Trampoline}, not in a ThreadLocal of its own: a ThreadLocal's set writes its map entry, a small object
     * that GC compaction may place on the same cache line as other threads' hot state, and every task sets it twice.
     * The trampoline is padded (see there), and one lookup serves both.
     */
    static final class Held {
        GuardSet get() {
            return Trampoline.current().held();
        }

    }

    final static Held GUARDS_HELD = new Held();

    /*
     * Round-four knobs (Guardian proof notes design-guards-perf-round4.md). Each is a static final read once at class
     * initialization, so the JIT folds away the branch it does not take; each is on by default, and a knob turns its
     * mechanism off so that it can be measured apart. None changes a step of the queue protocol (the tail's
     * getAndSet, the link, the release, the hand-off, the drains and their flush points).
     *
     *   -Djl.r4.ic=off    IC off: an acquisition whose body runs inline in its issuer's call completes its node by a
     *                     CAS, as before round four. On: it returns a new future made already complete instead (see
     *                     runOwn).
     *   -Djl.r4.hs=false  HS off: write the thread's held set into its trampoline before every body and restore it
     *                     after, as before round four. On: write it only when it changes, and clear it when a pool
     *                     task or a trampoline loop ends outside any body (Trampoline.idle), so that an idle pool
     *                     thread keeps no guard set reachable. A thread keeps its last set until its next body, the end of
     *                     its pool task or trampoline loop, or its next wait in Pool.join outside a body: so a
     *                     thread outside the pool that does none of these, and a pool task that blocks or goes on
     *                     after its last body, keep one set meanwhile.
     *   -Djl.r4.sm=false  SM off: build a multi-guard acquisition as before round four (a list of nodes, one lambda
     *                     per node, a separate future), without IC. On: one acquisition object, which is also the
     *                     future, an array of nodes, no lambdas (Multi).
     */
    static final boolean IC = !knobOff("jl.r4.ic");
    static final boolean HS = !knobOff("jl.r4.hs");
    static final boolean SM = !knobOff("jl.r4.sm");

    /** Whether the round-four knob {@code name} is set to "off" or "false"; any other value leaves it on. */
    private static boolean knobOff(String name) {
        String v = System.getProperty(name);
        return "off".equals(v) || "false".equals(v);
    }

    /**
     * IC: the future of an acquisition whose body ran inline in its issuer's call and has ended. No other thread can
     * hold it yet, so it is made complete before anyone sees it: its constructor writes the result with a
     * release-mode store, with no CAS. The failure, if any, was reported already. It is allocated after the body ran
     * and the guards were released: a throwable raised here (out of memory, stack overflow) reaches the caller of
     * runGuarded, whose body has run (a fault, outside the contract).
     */
    static CompletableFuture<Void> doneNow(Throwable failure) {
        if (failure != null) {
            return CompletableFuture.failedFuture(failure);
        }
        return CompletableFuture.completedFuture(null);
    }

    final Guard guard;
    final GuardSet guardsHeld;

    private final boolean isDummyTask;
    private Runnable r;

    GuardTask(Guard g, GuardSet guardsHeld) {
        this.guard = g;
        this.isDummyTask = true;
        this.guardsHeld = guardsHeld;
    }

    GuardTask(Guard g, Runnable r, GuardSet guardsHeld) {
        this.guard = g;
        this.isDummyTask = false;
        this.r = r;
        this.guardsHeld = guardsHeld;
    }

    void setRun(Runnable r) {
        assert this.r == null;
        this.r = r;
    }

    /**
     * Asserts that every guard of {@code gs} is locked. Guard.locked is written only inside assertions in this class, so
     * it must also be read under this class's assertion status: a read in another class could run with assertions
     * enabled there and disabled here (per-class -ea flags), see the flag never set, and fail an acquisition that is
     * in fact held.
     */
    static void assertLocked(GuardSet gs) {
        for (Guard g : gs)
            assert g.locked.get();
    }

    private void run_() {
        run_(false);
    }

    /**
     * Runs this task's runnable. For a user task: the body, with the held guards and the body count of the thread's
     * trampoline set around it, and the completion of this task as a future.
     *
     * @param own IC: true when this is the issuer's own task, run inline in its runGuarded call before the call
     *            returns, so that no other thread can hold this task as a future yet. Then the task is not
     *            completed: the call returns a future made complete ({@link #doneNow}), and the failure, if any, is
     *            reported and returned.
     * @return The body's failure when {@code own}, else null.
     */
    private Throwable run_(boolean own) {
        // Guard.locked is a diagnostic, kept only when assertions are enabled (see there).
        assert guard.locked.compareAndSet(false, true) : String.format("%s %d %d", this, ThreadID.get(), guardsHeld.size());
        // The guards held by whatever this thread was running: a body this one is nested in, or none. Restored when
        // the body ends, so that an enclosing body goes on seeing its own guards, and a thread that runs no body sees
        // none.
        if (isUserTask()) {
            // One thread-local lookup for the held guards and the body count.
            Trampoline tr = Trampoline.current();
            GuardSet outerHeld = tr.enterHeld(guardsHeld);
            assertLocked(guardsHeld);
            // The task is its own future (as Pool.runCapturing does for a separate one): completed normally if r
            // returns, exceptionally (after reporting to the failure handler) if r throws. Either way nothing
            // escapes, and the future's dependents run here, on this thread, while the guard is still held.
            // The runnable and the completion (with the dependents it runs) are the body: counted, so that free_
            // knows when it runs inside one (as the separate future's completion was, inside the runnable).
            tr.bodies++;
            Throwable ownFailure = null;
            try {
                Throwable failure = null;
                try {
                    r.run();
                } catch (Throwable t) {
                    failure = t;
                }
                // A caller may keep the future (this task) long after it ran; it must not keep r and what r
                // captured. run_ runs once per task, so r is never read again. (IC: an own task is never handed out
                // as a future, but the queue's tail may keep it until the guard's next acquisition.)
                r = null;
                try {
                    if (own) {
                        // IC: nobody holds this task as a future, and nobody will (runGuarded_ returns doneNow's
                        // future instead), so it has no dependents and is not completed.
                        if (failure != null) {
                            Pool.reportTaskFailure(failure);
                            ownFailure = failure;
                        }
                    } else if (failure == null) {
                        complete(null);
                    } else {
                        Pool.reportTaskFailure(failure);
                        completeExceptionally(failure);
                    }
                } catch (Throwable t) {
                    // Not expected (complete runs dependents but captures what they throw); see below.
                    Pool.reportTaskFailure(t);
                }
            } finally {
                tr.bodies--;
                // After the completion, so that the future's dependents, which run inside it, still see the body's
                // guards.
                tr.exitHeld(outerHeld);
            }
            return ownFailure;
        }
        runDummy_();
        return null;
    }

    /** Runs a dummy task: a node of a multi-guard acquisition. Out of run_, to keep the user task's path small. */
    private void runDummy_() {
        if (SM && this instanceof Dummy) {
            // SM: a node of a slim multi-guard acquisition has no runnable; it advances its acquisition. Protocol
            // code and a captured body (Multi.runBody), so it does not throw; the catch is the same safety net as
            // below.
            try {
                ((Dummy) this).advance();
            } catch (Throwable t) {
                Pool.reportTaskFailure(t);
            }
            return;
        }
        try {
            r.run();
        } catch (Throwable t) {
            // An exception must never escape from here: it would skip free_(), leaving the guard locked, or
            // break the hand-off loop in free_(), stranding every task queued behind this one. It would also
            // propagate into whatever unrelated code happens to be running this task. A dummy task's runnable
            // enqueues the next node, or runs a multi-guard body through Pool.runCapturing, so this is only a
            // safety net.
            Pool.reportTaskFailure(t);
        }
    }

    void run() {
        run_();
        if (isUserTask())
            free_();
    }

    /**
     * IC: runs this user task, the issuer's own, inline in its runGuarded call (the guard was free, or its
     * predecessor was released before the link), then releases it and drains as {@link #run()} does. The task is not
     * completed as a future: the call returns {@link #doneNow}'s future instead, made complete before anyone sees it.
     *
     * @return The body's failure (already reported), or null.
     */
    Throwable runOwn() {
        Throwable failure = run_(true);
        free_();
        return failure;
    }

    /**
     * Releases this dummy task's guard, part of the release of a multi-guard acquisition (see
     * {@link #releaseAll(List)}): clears the guard and CASes next from null to DONE, as {@link #free_()} does,
     * but does not run the successor.
     *
     * @return The successor linked behind this task, which this thread alone must now run (or hand to the pool),
     *         or null if there is none.
     */
    private GuardTask release() {
        assert isDummyTask : "Calling GuardTask.release() on a user task.";
        assert guard.locked.compareAndSet(true, false);
        return takeNext();
    }

    /**
     * The enqueuer's step on next (Guard.runGuarded_, Guard.dummyRunGuarded): links succ behind this task, its
     * predecessor, by a CAS of next from null to succ. If it fails, this task has already been released (next is
     * DONE) and the enqueuer must run succ itself.
     */
    boolean link(GuardTask succ) {
        // DONE is final: once released, next never changes again, so a read that sees it is the CAS's failure
        // without the atomic step (an uncontended acquisition finds its predecessor released). The read
        // synchronizes with the release's CAS from null to DONE, as the failed CAS would. A release which found a
        // successor also writes DONE, but then no enqueuer is left to call link on this task.
        if (next == DONE) {
            return false;
        }
        return NEXT.compareAndSet(this, null, succ);
    }

    /**
     * The release's step on next, after the guard is cleared: sets next to DONE and returns what it held. If that
     * was null, there was no successor, and an enqueuer which later finds this task as its predecessor fails its
     * CAS from null and runs its own task. Otherwise a successor had linked itself behind this task, and this thread
     * alone must now run it (or hand it on).
     * <p>
     * The step is a read first, and an atomic step only when the read finds no successor. A successor, once linked,
     * is there for good: the only enqueuer ever given this task as its predecessor has finished with next, and only
     * this release writes next after it. So a read that finds one has the same effect as the getAndSet(DONE) it
     * replaces, and the happens-before from the enqueuer comes from the read (a volatile read of the value its CAS
     * wrote). When the read finds null, a CAS from null to DONE decides the race with an enqueuer, as the getAndSet
     * did; if it fails, the enqueuer's CAS won and its node is the successor. Overwriting a found successor with DONE
     * is invisible to the queue, since no one reads next again; it drops the link, so that a caller keeping this
     * task's future does not keep alive every task queued on the guard after it. That write is a release store, not
     * an atomic step: with a backlog behind the guard, the drainer's release of each task needs no atomic
     * read-modify-write (the completion of the task's future is its only one).
     *
     * @return The successor, or null if there is none.
     */
    private GuardTask takeNext() {
        GuardTask succ = next;
        if (succ == null) {
            if (NEXT.compareAndSet(this, null, DONE)) {
                return null;
            }
            succ = next;
        }
        assert succ != DONE : "A task was released twice.";
        NEXT.setRelease(this, DONE);
        return succ;
    }

    /**
     * Releases every guard of a finished multi-guard acquisition, whose tasks (all dummies, one per guard, in guard
     * order) are given. No successor runs on this thread until every guard is released: the release of an
     * acquisition must not wait for the work queued behind one of its guards, which may never end (a queue whose
     * every task enqueues another on the same guard), while its later guards are still held (claims review F5 (b)).
     * The first successor found is then offered to this thread's {@link Trampoline}; any other is handed to the
     * pool.
     */
    static void releaseAll(GuardTask[] acquisition) {
        GuardTask kept = null;
        for (int i = 0; i < acquisition.length; i++) {
            GuardTask succ = acquisition[i].release();
            if (succ != null) {
                if (kept == null) {
                    kept = succ;
                } else {
                    Trampoline.submit(succ);
                }
            }
        }
        if (kept != null) {
            Trampoline.offer(kept, acquisition);
        }
    }

    /** {@link #releaseAll(GuardTask[])} for the list form of a multi-guard acquisition (SM off). */
    static void releaseAll(List<GuardTask> acquisition) {
        GuardTask kept = null;
        for (int i = 0; i < acquisition.size(); i++) {
            GuardTask succ = acquisition.get(i).release();
            if (succ != null) {
                if (kept == null) {
                    kept = succ;
                } else {
                    Trampoline.submit(succ);
                }
            }
        }
        if (kept != null) {
            Trampoline.offer(kept, acquisition);
        }
    }

    /**
     * SM: a node of a slim multi-guard acquisition ({@link Multi}). It has no runnable: run_ calls {@link #advance},
     * which enqueues the acquisition's next node on the next guard (as the per-node lambda of the list form does),
     * or, at the last guard, runs the body and releases every guard (as the list form's last lambda does). The queue
     * treats it exactly as a dummy task.
     */
    static final class Dummy extends GuardTask {
        final Multi acq;
        final int index;

        Dummy(Guard g, Multi acq, int index) {
            super(g, acq.gs);
            this.acq = acq;
            this.index = index;
        }

        void advance() {
            Multi m = acq;
            // Read before the swap or link that leads to the next node, so every read of nodes precedes runBody,
            // which clears it.
            GuardTask[] nodes = m.nodes;
            int nx = index + 1;
            if (nx < nodes.length) {
                nodes[nx].guard.dummyRunGuarded(nodes[nx]);
            } else {
                m.runBody();
            }
        }
    }

    /**
     * SM: one multi-guard acquisition, which is also the future that runGuarded returns (as a single-guard task is
     * its own future). It replaces the list form's list of nodes, one lambda per node and separate future: one
     * object, one array, and the nodes. The steps are the list form's: every node is allocated before the first swap
     * publishes any (I12), each node reaching its guard enqueues the next on the next guard, the last runs the body
     * and releases every guard before running any successor (releaseAll), and the first successor found is offered
     * to the trampoline.
     */
    static final class Multi extends CompletableFuture<Void> {
        private GuardSet gs;
        private Runnable r;
        /** The nodes, one per guard in ascending order; null once released, so a kept future keeps none of them. */
        private GuardTask[] nodes;
        /**
         * IC: the issuer's trampoline, that is, its logical thread (null with IC off). A kept future (the queued
         * case) keeps it reachable after the issuer has ended. Compared, never dereferenced, by the body: if the
         * issuer is gone and another thread's trampoline had its address (a runtime that frees by ownership),
         * inCall, cleared when the issuer's call returned, still sends the body to the ordinary completion.
         */
        private Trampoline issuer;
        /**
         * IC: true while the issuer is inside the kick-off of its runGuarded call. Plain: written only by the issuer's
         * logical thread, and read only by a body running on a thread whose trampoline is the issuer's, so always in
         * program order (or across a fresh-stack lend, whose hand-over and give-back synchronize). If the kick-off
         * left by a throwable (a fault), the flag would stay set; nobody holds this future then, since the call
         * returned none.
         */
        private boolean inCall;
        /**
         * IC: the body ran inside the issuer's call; the call returns doneNow's future, and this is never completed.
         * Written by the body under inCall, read by the issuer after the kick-off.
         */
        private boolean ranInline;
        private Throwable inlineFailure;

        private Multi(GuardSet gs, Runnable r, Trampoline issuer) {
            this.gs = gs;
            this.r = r;
            this.issuer = issuer;
        }

        static CompletableFuture<Void> acquire(GuardSet gs, Runnable r) {
            int n = gs.size();
            Multi m = new Multi(gs, r, IC ? Trampoline.current() : null);
            // Every node is allocated before the first swap publishes any (I12).
            GuardTask[] nodes = new GuardTask[n];
            for (int i = 0; i < n; i++) {
                nodes[i] = new Dummy(gs.get(i), m, i);
            }
            m.nodes = nodes;
            if (IC) {
                m.inCall = true;
            }
            // Kick the whole thing off.
            gs.get(0).dummyRunGuarded(nodes[0]);
            if (IC) {
                m.inCall = false;
            }
            // Under the debug pool, tasks submitted inside the body, if it ran here, run now, after the release (see
            // DebugPool).
            Pool.drainDeferred();
            if (IC && m.ranInline) {
                return doneNow(m.inlineFailure);
            }
            return m;
        }

        /**
         * Runs the body with every guard held, completes the acquisition (IC: unless it runs inside the issuer's
         * call), and releases every guard.
         */
        void runBody() {
            // As in run_, the guards held before the body are restored when it ends (HS: written only when they
            // change).
            Trampoline tr = Trampoline.current();
            GuardSet gs = this.gs;
            GuardSet outerHeld = tr.enterHeld(gs);
            assertLocked(gs);
            // Counted as a body, as run_ counts a user task's, so that a single-guard acquisition nested in it defers
            // its successors (free_). The completion is inside the count. The count stays up over the release too,
            // which submits a successor while later guards are still held: code that runs there (the debug pool, an
            // executor that acquires guards) must treat it as a body.
            tr.bodies++;
            try {
                try {
                    Throwable failure = null;
                    try {
                        r.run();
                    } catch (Throwable t) {
                        failure = t;
                    }
                    r = null;
                    try {
                        if (failure != null) {
                            Pool.reportTaskFailure(failure);
                        }
                        if (IC && issuer == tr && inCall) {
                            // IC: the issuer's own call is still on this stack, so nobody holds this future yet.
                            ranInline = true;
                            inlineFailure = failure;
                        } else if (failure == null) {
                            complete(null);
                        } else {
                            completeExceptionally(failure);
                        }
                    } catch (Throwable t) {
                        Pool.reportTaskFailure(t);
                    }
                } finally {
                    tr.exitHeld(outerHeld);
                }
                GuardTask[] ns = nodes;
                nodes = null;
                // A kept future keeps neither its guards nor its issuer's trampoline.
                this.gs = null;
                issuer = null;
                // HS: the release is counted in bodies but holds no set; held() reads the enclosing body's.
                if (HS) {
                    tr.releases++;
                }
                try {
                    releaseAll(ns);
                } finally {
                    if (HS) {
                        tr.releases--;
                    }
                }
            } finally {
                tr.bodies--;
            }
        }
    }

    /**
     * A per-thread loop which runs, one at a time and without growing the stack, the successors left by the
     * releases of multi-guard acquisitions. In a convoy of acquisitions of the same guards, the release of each
     * finds the next one queued behind it. Running that inline at the release would nest every acquisition's body
     * inside the previous one's (unbounded recursion), and handing each to the pool costs a pool hop per
     * acquisition. Instead a loop runs one handoff at a time; the release of the acquisition which that handoff
     * started (on the same thread, before the handoff returns) puts its own successor in the loop's slot, so the
     * convoy runs on one thread at one pool hop per run of the loop, not per acquisition.
     * <p>
     * A loop only ever runs at the bottom of a pool task. Started inline, at a release with no loop on the thread,
     * it would run below whatever called that code: a task which called runGuarded, its acquisition having run
     * inline, would not return while the convoy (or a self-perpetuating queue) behind the acquisition went on, and
     * that task's guards would stay held.
     */
    /**
     * Padding before a {@link Trampoline}'s fields: an int (filling the gap after the object header, so that no
     * subclass field can be placed there) and eight longs, 68 bytes. Superclass fields come first in the layout.
     */
    abstract static class TrampolinePad {
        int pi;
        long p0, p1, p2, p3, p4, p5, p6, p7;
    }

    /**
     * A thread's guard state, written by that thread on every task it runs (bodies twice; held twice, or with HS only
     * when it changes): between {@link TrampolinePad} and the longs of {@link Trampoline}, so that no other object
     * shares a cache line with these fields, whatever a GC compaction puts next to the trampoline (other threads' trampolines, their
     * thread-local maps). Without the padding a 40-byte trampoline next to another thread's state is false sharing
     * between whichever threads hold guards in turn.
     */
    abstract static class TrampolineState extends TrampolinePad {
        /** The successor this loop is running, or null if no loop runs on this thread. */
        GuardTask running;
        /** The successor this loop runs next, or null. */
        GuardTask slot;
        /**
         * The number of bodies running on this thread (nested acquisitions run their bodies inline inside their
         * caller's), counting the release of a multi-guard acquisition as part of its body (Guard.runGuarded). Positive
         * means that whatever runs now runs inside the body of a task that holds guards, or inside a release that
         * still holds some.
         */
        int bodies;
        /**
         * HS: how many of the {@link #bodies} are the release of a multi-guard acquisition (Guard.runGuarded), not a
         * body. Written only with HS on, where {@link Trampoline#held()} needs it: the release counts in bodies but
         * holds no set of its own.
         */
        int releases;
        /**
         * The guards held by the body running on this thread (see {@link GuardTask#GUARDS_HELD}). Read it through
         * {@link Trampoline#held()}: with HS the field may keep a stale set while no body runs.
         */
        GuardSet held;
        /**
         * How many fresh stacks this trampoline is lent to ({@link Trampoline#lend}): positive only while a call made
         * by {@link Guard#callOnFreshStack} runs, and then only the innermost such call's stack can touch it.
         */
        int lent;
    }

    static final class Trampoline extends TrampolineState {
        private static final ThreadLocal<Trampoline> CURRENT = ThreadLocal.withInitial(Trampoline::new);

        /** Padding after the fields (see {@link TrampolineState}). */
        long q0, q1, q2, q3, q4, q5, q6, q7;

        /** This thread's trampoline. */
        static Trampoline current() {
            return CURRENT.get();
        }

        /**
         * The guards held by the body running on this thread, or null outside a body. With HS the field is written
         * only when it changes and is not cleared when the outermost body ends, so it means something only while a
         * body runs: while bodies counts more than releases. (A release of a multi-guard acquisition is counted in
         * bodies, for the debug pool and free_, but it restores the guards held before its body first, so a release
         * nested in no body holds none, as before HS.)
         */
        GuardSet held() {
            return HS ? (bodies > releases ? held : null) : held;
        }

        /**
         * Makes gs the held set for a body about to start on this thread. HS: writes the field only when it changes;
         * outside a body it may keep a stale set, which held() ignores, so a thread that runs tasks of one guard, or of
         * one multi-guard set, writes no reference into its long-lived trampoline and pays no GC write barrier per task.
         *
         * @return The set to give back to {@link #exitHeld} when the body ends: the enclosing body's, or null.
         */
        GuardSet enterHeld(GuardSet gs) {
            GuardSet outer = held();
            if (!HS || held != gs) {
                held = gs;
            }
            return outer;
        }

        /**
         * Ends {@link #enterHeld}. HS: a nested body gives the enclosing body its guards back; where there is none
         * the field is left as it is, stale, and ignored by held().
         */
        void exitHeld(GuardSet outer) {
            if (!HS || (outer != null && held != outer)) {
                held = outer;
            }
        }

        /**
         * HS: forgets the held set if no body runs on this trampoline, so that a thread leaving guarded work (a pool
         * task or a trampoline loop ending) keeps no guard set, and no {@code GuardVar}'s value, reachable while it
         * idles. A null store, needing no G1 post-barrier, once per pool task or loop and not per guarded task. A
         * thread keeps its last set until its next body, the end of its pool task or trampoline loop, or its next
         * wait in {@code Pool.join} outside a body: so a thread outside the pool that does none of these, and a pool
         * task that blocks or goes on after its last body, keep one set meanwhile.
         */
        void clearIdleHeld() {
            if (HS && bodies == 0 && held != null) {
                held = null;
            }
        }

        /** HS: {@link #clearIdleHeld} for this thread's trampoline; called by Pool when a pool task ends. */
        static void idle() {
            if (HS) {
                CURRENT.get().clearIdleHeld();
            }
        }

        /**
         * Makes tr, the trampoline of a thread now waiting in {@link Guard#callOnFreshStack}, this thread's for the
         * call (see {@link FreshStack}): this thread is a fresh stack's helper, between calls, with no trampoline of
         * its own in use. The object itself is lent, not a copy, so everything the call does to it (a body's held
         * guards, the count of bodies, a successor offered to the slot) is there for the caller when the call
         * returns, exactly as if the call had run on the caller's own stack.
         */
        static void lend(Trampoline tr) {
            CURRENT.set(tr);
            tr.lent++;
        }

        /** Ends {@link #lend}: the helper no longer has tr, which goes back to its waiting owner. */
        static void giveBack(Trampoline tr) {
            // The check fires after the trampoline is given back, never instead of it: an assertion that left lent
            // counted would make every later Pool.join of the owner refuse to wait.
            try {
                assert CURRENT.get() == tr : "a fresh stack's trampoline was replaced during the call";
            } finally {
                tr.lent--;
                CURRENT.remove();
            }
        }

        /**
         * Whether this thread is running a call on a fresh stack (see {@link Pool#join}). Here rather than in
         * {@link FreshStack}, so that a check needn't initialize that class (and read its stack size setting).
         */
        static boolean onFreshStack() {
            return CURRENT.get().lent > 0;
        }

        /**
         * Whether this thread is running the body of a guarded task, or the release of a multi-guard acquisition (see
         * {@link GuardTask#free_()}).
         */
        static boolean inBody() {
            return CURRENT.get().bodies > 0;
        }

        /**
         * Runs succ, a successor left by the release of the acquisition whose tasks are given, after that release.
         * If this thread is running a trampoline loop, the loop's current successor started this acquisition (so
         * that handoff returns to the loop as soon as this release does: a free_ loop stops after a dummy task),
         * and the loop's slot is free, succ goes into the slot. Otherwise succ goes to the pool, as a loop of its
         * own: this thread may have nothing to return to (no loop), or a user task's handoff, which can go on for
         * as long as tasks keep being queued on its guard.
         */
        static void offer(GuardTask succ, GuardTask[] acquisition) {
            Trampoline tr = CURRENT.get();
            if (tr.running != null && tr.slot == null && contains(acquisition, tr.running)) {
                tr.slot = succ;
            } else {
                submit(succ);
            }
        }

        private static boolean contains(GuardTask[] acquisition, GuardTask t) {
            for (int i = 0; i < acquisition.length; i++) {
                if (acquisition[i] == t) {
                    return true;
                }
            }
            return false;
        }

        /** {@link #offer(GuardTask, GuardTask[])} for the list form of a multi-guard acquisition (SM off). */
        static void offer(GuardTask succ, List<GuardTask> acquisition) {
            Trampoline tr = CURRENT.get();
            if (tr.running != null && tr.slot == null && contains(acquisition, tr.running)) {
                tr.slot = succ;
            } else {
                submit(succ);
            }
        }

        private static boolean contains(List<GuardTask> acquisition, GuardTask t) {
            for (int i = 0; i < acquisition.size(); i++) {
                if (acquisition.get(i) == t) {
                    return true;
                }
            }
            return false;
        }

        /** Hands succ to the pool, as a trampoline loop of its own. */
        static void submit(GuardTask succ) {
            try {
                Pool.run(() -> start(succ));
            } catch (RejectedExecutionException e) {
                // The pool was shut down or swapped, or refused the task (a bounded queue). Running the successor
                // inline is always safe; when this is called from releaseAll it only delays the release of the
                // acquisition's remaining guards until the successor's chain of handoffs ends. Skipping it would
                // strand every task queued on its guard.
                // Unbounded (no J1 flush): the pool has just refused. The loop's own flush doesn't come here (see
                // trySubmit): a refusal there leaves the successor to the loop.
                succ.handOff_(Long.MAX_VALUE);
            }
        }

        /** The pool task of a submitted successor: runs a trampoline loop from succ. */
        private static void start(GuardTask succ) {
            Trampoline tr = CURRENT.get();
            if (tr.running == null) {
                tr.loop(succ);
            } else {
                // An executor which runs a submission synchronously can run this inside another loop on the
                // same thread (MyPool.runOne called inside a task; not DebugPool, which runs a submission
                // synchronously only where no body and no loop of its own is on the thread). Unbounded (no J1
                // flush): a flush here would submit synchronously again, one level deeper per flush.
                succ.handOff_(Long.MAX_VALUE);
            }
        }

        /**
         * The submission made by a loop's flush. It holds the successor until someone takes it: the pool task, or the
         * loop if the pool refuses. Only the taker runs it.
         */
        private static final class Flush extends AtomicReference<GuardTask> implements Runnable {
            Flush(GuardTask succ) {
                super(succ);
            }

            @Override
            public void run() {
                GuardTask succ = getAndSet(null);
                if (succ != null) {
                    start(succ);
                }
            }
        }

        /**
         * Hands succ to the pool, as {@link #submit} does, but leaves it to the caller if the pool refuses.
         * <p>
         * The task's own exceptions never reach the catch (Pool.run captures them). An executor that runs queued tasks
         * on the submitting thread can let another task's RejectedExecutionException out after it accepted this one;
         * taking succ back keeps it from running twice. Such an executor is still outside what Javalineer supports:
         * Pool.join's accounting counts that submission as finished twice.
         *
         * @return Whether the pool took succ; if not, the caller alone must run it.
         */
        private static boolean trySubmit(GuardTask succ) {
            Flush flush = new Flush(succ);
            try {
                Pool.run(flush);
                return true;
            } catch (RejectedExecutionException e) {
                return flush.getAndSet(null) == null;
            }
        }

        /**
         * The trampoline loop. With bounded drains on (J1, {@link Pool#setDrainBound(int)}), the loop and the handoffs
         * it runs share one budget of B + 1 task runs, counting every run_ the loop starts: its own first item (which
         * therefore always runs) and at most B successors after it. Once the budget is spent, a successor still
         * pending, found by a handoff ({@link #handOff_(long)}) or left in the slot, is handed back to the pool and the
         * loop returns. So, where the flush gate ({@link Pool#flushGate()}) asks for a flush as soon as the budget is
         * spent, and the pool accepts it, every drain runs its own item plus at most B successors, here as in the
         * top-level drain of {@link #free_()}. If the pool refuses the successor left in the slot, the loop runs on with it as the next
         * item, at the same stack depth, with a fresh budget, and tries the pool again when that is spent. A successor
         * found by a handoff and refused still runs inline, without a bound (see {@link #submit}); the slot is then
         * empty and the loop returns.
         */
        private void loop(GuardTask succ) {
            // B + 1: the loop's own item, then at most B successors.
            long left = Pool.loopBudget();
            try {
                while (succ != null) {
                    running = succ;
                    slot = null;
                    left = succ.handOff_(left);
                    succ = slot;
                    if (succ != null && left <= 0 && (left = Pool.flushGate()) == 0) {
                        // J1 flush point (loop): the budget is spent and the slot holds the next successor.
                        slot = null;
                        if (trySubmit(succ)) {
                            succ = null;
                        } else {
                            // succ is the next item, the first of the new budget.
                            left = Pool.loopBudget();
                        }
                    }
                }
            } finally {
                running = null;
                slot = null;
            }
        }
    }

    /**
     * Runs this task, which has been handed its guard by the release of its predecessor, and continues the
     * {@link #free_()} handoff loop from it, running at most {@code left} tasks in all (J1, bounded drains). If the
     * budget runs out while a successor is pending, the successor is handed to the pool (a trampoline loop of its
     * own) and this returns.
     *
     * @param left The number of task runs this drain may still make; {@code Long.MAX_VALUE} for unbounded.
     * @return What is left of the budget.
     */
    private long handOff_(long left) {
        GuardTask gt = this;
        while (true) {
            gt.run_();
            left--;
            if (gt.isDummyTask()) {
                return left;
            }
            assert gt.guard.locked.compareAndSet(true, false);
            gt = gt.takeNext();
            if (gt == null) {
                return left;
            }
            if (left <= 0 && (left = Pool.flushGate()) == 0) {
                // J1 flush point (handoff): released, successor found, budget spent.
                Trampoline.submit(gt);
                return left;
            }
        }
    }

    /**
     * Releases this single-guard user task's guard and runs the tasks queued behind it, one after the other, until
     * the queue is empty or it reaches a dummy task. Called only by {@link #run()}, that is, where runGuarded ran this
     * task inline on its caller's thread.
     * <p>
     * If that caller is itself the body of a guarded task (an acquisition nested inside another), the successor is
     * not run here but handed to the pool, where it starts a {@link Trampoline} loop: the caller's guards are held
     * until it returns, and the queue behind this guard may never end (each of its tasks enqueuing another on the
     * same guard), so running it here could hold them forever (Nest1, the single-guard form of claims review
     * F5 (b)). The rule is the trampoline's: successors run inline only at the bottom of a pool task, or at top
     * level, where no guard is held below them. At top level (no body on this thread) the loop is unchanged, so a
     * convoy on one guard still runs inline; the nested acquisition itself still ran inline, and only the run of
     * its successor moves, and only when there is one.
     */
    private void free_() {
        assert guard.locked.compareAndSet(true, false);
        GuardTask gt = takeNext();
        if (gt == null) {
            return;
        }
        if (Trampoline.inBody()) {
            Trampoline.submit(gt);
            return;
        }
        // J1: this drain runs at most B successors inline after the caller's own task (whose run_ preceded this call
        // and is not counted), then hands the next one back to the pool, so that a caller of runGuarded returns after
        // its own body plus at most B successors.
        long left = Pool.drainBudget();
        do {
            gt.run_();
            left--;
            if (gt.isDummyTask()) {
                return;
            }
            assert gt.guard.locked.compareAndSet(true, false);
            gt = gt.takeNext();
            if (gt != null && left <= 0 && (left = Pool.flushGate()) == 0) {
                // J1 flush point (top-level free_): released, successor found, budget spent.
                Trampoline.submit(gt);
                return;
            }
        } while (gt != null);
    }

    public String toString() {
        // An identity hash, not a sequence number: a global counter would be one more cache line that every
        // issuing core writes on every operation, for the sake of this method alone.
        return "gt[" + Integer.toHexString(System.identityHashCode(this)) + "," + guard + "," + next + "]";
    }

    boolean isUserTask() {
        return !isDummyTask;
    }

    boolean isDummyTask() {
        return isDummyTask;
    }
}
