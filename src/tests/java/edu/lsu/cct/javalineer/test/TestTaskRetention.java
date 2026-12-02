package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.Guard;
import edu.lsu.cct.javalineer.GuardVar;
import edu.lsu.cct.javalineer.Pool;

import java.lang.ref.WeakReference;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * The future returned by a single-guard runGuarded is the task's queue node. Keeping it must not keep alive what
 * its task captured, nor the tasks queued on the guard after it (the node's link to its successor), or a program
 * that keeps one early future would keep the whole later history of the guard's queue.
 * <p>
 * Also (the round-four review's retention probe, finding 1): once a pool worker has run a body on a GuardVar and gone
 * idle, and the program drops every reference to the GuardVar, nothing keeps it (or its value) alive: not the worker's
 * record of the guards its last body held, nor the guard's queue.
 * <p>
 * Also: a kept multi-guard future keeps no guard of its set alive once it has completed.
 */
public class TestTaskRetention {
    static final int LATER = 5;

    static boolean cleared(WeakReference<?> w) throws InterruptedException {
        for (int i = 0; i < 50 && w.get() != null; i++) {
            System.gc();
            Thread.sleep(20);
        }
        return w.get() == null;
    }

    /** Submits a task on g which captures a fresh object, a weak reference to which is left in ref[0]. */
    static CompletableFuture<Void> submitCapturing(Guard g, WeakReference<?>[] ref) {
        int[] captured = new int[1000];
        ref[0] = new WeakReference<>(captured);
        return g.runGuarded(() -> captured[0]++);
    }

    /** A GuardVar with a large value, used by one body on a pool worker, then dropped; is it collected? */
    static WeakReference<Object> usedOnWorker() throws Exception {
        var gv = new GuardVar<>(new byte[8 << 20]);
        var ref = new WeakReference<Object>(gv);
        Pool.run(() -> gv.runGuarded(v -> v.get()[0]++)).get(10, TimeUnit.SECONDS);
        return ref;
    }

    static boolean idleWorkerKeepsNothing() throws Exception {
        return cleared(usedOnWorker());
    }

    /** Kept until the end of main. */
    static CompletableFuture<Void> keptMulti;

    /**
     * A multi-guard acquisition queued behind a holder of one of its guards, whose future is kept after it completed,
     * while the guards are dropped; is the GuardVar among them collected?
     */
    static WeakReference<Object> usedByKeptMulti() throws Exception {
        var gv = new GuardVar<>(new byte[8 << 20]);
        var other = new Guard();
        var holding = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        var holder = Pool.run(() -> gv.runGuarded(v -> {
            holding.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }));
        if (!holding.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError("FAILED: the holder never started");
        }
        keptMulti = Guard.runGuarded(() -> { }, gv, other);
        if (keptMulti.isDone()) {
            throw new AssertionError("FAILED: the multi-guard acquisition was not queued");
        }
        go.countDown();
        holder.get(10, TimeUnit.SECONDS);
        keptMulti.get(10, TimeUnit.SECONDS);
        return new WeakReference<>(gv);
    }

    public static void main(String[] args) throws Exception {
        Test.requireAssert();
        var g = new Guard();
        var started = new CountDownLatch(1);
        var go = new CountDownLatch(1);
        // Hold g on a pool thread, so that the tasks below queue behind one another (each linked to the next).
        Pool.run(() -> g.runGuarded(() -> {
            started.countDown();
            try {
                go.await();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }));
        if (!started.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError("FAILED: the blocking task never started");
        }

        var capturedRef = new WeakReference[1];
        CompletableFuture<Void> first = submitCapturing(g, capturedRef);
        var second = new WeakReference<CompletableFuture<Void>>(g.runGuarded(() -> { }));
        CompletableFuture<Void> last = null;
        for (int i = 0; i < LATER; i++) {
            last = g.runGuarded(() -> { });
        }
        go.countDown();
        last.get(10, TimeUnit.SECONDS);
        first.get(10, TimeUnit.SECONDS);
        // The guard's tail still refers to the last task, so do one more operation to move it on.
        last = null;
        g.runGuarded(() -> { }).get(10, TimeUnit.SECONDS);

        if (!cleared(capturedRef[0])) {
            throw new AssertionError("FAILED: a kept future keeps what its task captured");
        }
        if (!cleared(second)) {
            throw new AssertionError("FAILED: a kept future keeps the task queued after it");
        }
        if (!first.isDone()) {
            throw new AssertionError("FAILED: first not done");
        }
        if (!idleWorkerKeepsNothing()) {
            throw new AssertionError("FAILED: an idle pool worker keeps the GuardVar of its last body alive");
        }
        if (!cleared(usedByKeptMulti())) {
            throw new AssertionError("FAILED: a kept multi-guard future keeps its guards alive");
        }
        System.out.println("TestTaskRetention: ok");
    }
}
