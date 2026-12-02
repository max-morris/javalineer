package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.Guard;
import edu.lsu.cct.javalineer.GuardSet;
import edu.lsu.cct.javalineer.Pool;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;

/**
 * A pool that refuses the successor handed back by a trampoline loop (the J1 flush) must not stop or nest the loop: the
 * successor becomes the loop's next item, with a fresh budget, and the loop tries the pool again when that is spent.
 * <p>
 * Every case runs a chain: the body of one acquisition of two guards issues n more acquisitions of them (the items).
 * Its release submits a loop, and the loop runs the items one after another. The pool decides about each submission,
 * and records how many items had run when it was made.
 */
public class TestLoopFlushRejected {
    static final long TIMEOUT_SECONDS = 30;
    static int failures = 0;

    static void check(boolean ok, String what) {
        if (!ok) {
            failures++;
        }
        System.out.println((ok ? "ok: " : "FAIL: ") + what);
    }

    static long stackDepth() {
        return StackWalker.getInstance().walk(s -> s.count());
    }

    /** A chain of n items on two guards of its own. */
    static class Chain {
        final String name;
        final int n;
        final Guard a = new Guard();
        final Guard b = new Guard();
        final AtomicInteger ran = new AtomicInteger();
        final AtomicInteger inside = new AtomicInteger();
        /** Written only while the guards are held. */
        final int[] runs;
        boolean overlap = false;
        boolean outOfOrder = false;
        long minDepth = Long.MAX_VALUE;
        long maxDepth = 0;
        /** Called by each item's body with the item's number, from 1. */
        IntConsumer hook = i -> {};

        Chain(String name, int n) {
            this.name = name;
            this.n = n;
            this.runs = new int[n + 1];
        }

        void item(int i) {
            overlap |= inside.incrementAndGet() != 1;
            try {
                outOfOrder |= i != ran.get() + 1;
                runs[i]++;
                long d = stackDepth();
                minDepth = Math.min(minDepth, d);
                maxDepth = Math.max(maxDepth, d);
                hook.accept(i);
                ran.incrementAndGet();
            } finally {
                // In a finally: an item cut short (a stack overflow) must not make every later one report an overlap.
                inside.decrementAndGet();
            }
        }

        /** Runs the chain on pool with drain bound bound, and checks the items. */
        void run(Executor pool, ExecutorService real, int bound) throws Exception {
            int oldBound = Pool.getDrainBound();
            Pool.setPool(pool, false);
            Pool.setDrainBound(bound);
            boolean done = true;
            try {
                var items = new ArrayList<CompletableFuture<Void>>();
                Guard.runGuarded(GuardSet.of(a, b), () -> {
                    for (int i = 1; i <= n; i++) {
                        int item = i;
                        items.add(Guard.runGuarded(GuardSet.of(a, b), () -> item(item)));
                    }
                });
                try {
                    CompletableFuture.allOf(items.toArray(new CompletableFuture<?>[0]))
                                     .get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
                } catch (Exception e) {
                    done = false;
                    System.out.println(name + ": " + e);
                }
                // The last release ends before the loop's pool task does.
                real.shutdown();
                done &= real.awaitTermination(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } finally {
                Pool.setPool(Executors.newCachedThreadPool(), false);
                Pool.setDrainBound(oldBound);
            }
            boolean once = true;
            for (int i = 1; i <= n; i++) {
                once &= runs[i] == 1;
            }
            check(done, name + ": all " + n + " items end (ran " + ran + ")");
            check(once, name + ": every body runs exactly once");
            check(!overlap, name + ": mutual exclusion");
            check(!outOfOrder, name + ": queue order");
            check(isFree(a) && isFree(b), name + ": every guard is free at the end");
        }

        void checkDepth() {
            check(maxDepth <= minDepth + 10, name + ": stack depth is bounded (from " + minDepth + " to " + maxDepth
                                             + " frames)");
        }
    }

    /** Whether g is free: a task on it runs at once, on this thread. */
    static boolean isFree(Guard g) {
        var ranOn = new Thread[1];
        g.runGuarded(() -> ranOn[0] = Thread.currentThread());
        return ranOn[0] == Thread.currentThread();
    }

    /** One worker. Submission k (from 0) is accepted if accept says so; records chain.ran at each submission. */
    static class Scripted implements Executor {
        final ExecutorService real = Executors.newFixedThreadPool(1);
        final Chain chain;
        final IntPredicate accept;
        final List<Integer> attempts = new ArrayList<>();

        Scripted(Chain chain, IntPredicate accept) {
            this.chain = chain;
            this.accept = accept;
        }

        public synchronized void execute(Runnable r) {
            int k = attempts.size();
            attempts.add(chain.ran.get());
            if (!accept.test(k)) {
                throw new RejectedExecutionException("rejected submission " + k);
            }
            real.execute(r);
        }
    }

    static void checkAttempts(Chain c, List<Integer> got, List<Integer> expected) {
        check(got.equals(expected), c.name + ": submissions after " + start(expected) + " items (got " + start(got) + ")");
    }

    static String start(List<Integer> l) {
        return l.size() > 12 ? l.subList(0, 12) + "..." : l.toString();
    }

    /** 0, then every bound + 1 items, while an item is left to hand back. */
    static List<Integer> every(int bound, int n) {
        var l = new ArrayList<Integer>();
        for (int i = 0; i < n; i += bound + 1) {
            l.add(i);
        }
        return l;
    }

    /** The loop's own submission is accepted and every flush refused. */
    static void refuseAll(int bound, int n) throws Exception {
        var c = new Chain("refuse all, B=" + bound, n);
        var pool = new Scripted(c, k -> k == 0);
        c.run(pool, pool.real, bound);
        checkAttempts(c, pool.attempts, every(bound, n));
        c.checkDepth();
    }

    /** Two flushes are refused and every later one is accepted. */
    static void acceptLater(int bound, int n) throws Exception {
        var c = new Chain("accept later, B=" + bound, n);
        var pool = new Scripted(c, k -> k == 0 || k > 2);
        c.run(pool, pool.real, bound);
        checkAttempts(c, pool.attempts, every(bound, n));
        c.checkDepth();
    }

    /** The bound changes from 2 while the loop runs its first budget; every flush is refused. */
    static void changeBound(int to, List<Integer> expected) throws Exception {
        var c = new Chain("bound 2 to " + to, 12);
        c.hook = i -> {
            if (i == 2) {
                Pool.setDrainBound(to);
            }
        };
        var pool = new Scripted(c, k -> k == 0);
        c.run(pool, pool.real, 2);
        checkAttempts(c, pool.attempts, expected);
    }

    /** A thread pool with a bounded queue, whose queue and workers gate the flush: it refuses while its queue is full. */
    static void fullQueue() throws Exception {
        var c = new Chain("full queue", 20);
        var refused = new ArrayList<Integer>();
        var waiterRan = new ArrayList<Integer>();
        var pool = new ThreadPoolExecutor(1, 1, 0, TimeUnit.SECONDS, new LinkedBlockingQueue<>(2), (r, p) -> {
            refused.add(c.ran.get());
            throw new RejectedExecutionException("full");
        });
        c.hook = i -> {
            if (i == 1) {
                Pool.execute(() -> {});
                Pool.execute(() -> waiterRan.add(c.ran.get()));
            } else if (i == 8) {
                // Room for one submission.
                pool.getQueue().poll();
            }
        };
        c.run(pool, pool, 2);
        check(refused.equals(List.of(3, 6)), c.name + ": refused after 3 and 6 items (got " + refused + ")");
        check(waiterRan.equals(List.of(9)), c.name + ": the loop goes back to the pool after 9 items (got " + waiterRan
                                            + ")");
        c.checkDepth();
    }

    /** An executor that runs every submission at once, on the submitting thread. */
    static void synchronous() throws Exception {
        var c = new Chain("synchronous", 50);
        var unused = Executors.newFixedThreadPool(1);
        c.run(Runnable::run, unused, 2);
    }

    /**
     * An executor that accepts every submission, but lets a RejectedExecutionException thrown by another task out of
     * its execute, once, at the loop's first flush. That is no refusal: the submitted successor must not run twice.
     */
    static void notARefusal() throws Exception {
        var c = new Chain("not a refusal", 20);
        var real = Executors.newFixedThreadPool(1);
        var count = new AtomicInteger();
        var waiting = new ArrayDeque<Runnable>();
        Executor pool = r -> {
            if (count.getAndIncrement() == 1) {
                // Accepted: r runs later. The task run meanwhile throws.
                real.execute(r);
                waiting.add(() -> {
                    throw new RejectedExecutionException("thrown by another task");
                });
                waiting.remove().run();
            } else {
                real.execute(r);
            }
        };
        c.run(pool, real, 2);
    }

    /** As notARefusal, but another worker runs the accepted successor to its end before execute throws. */
    static void takenBeforeTheThrow() throws Exception {
        var c = new Chain("taken before the throw", 20);
        var real = Executors.newFixedThreadPool(2);
        var count = new AtomicInteger();
        Executor pool = r -> {
            if (count.getAndIncrement() == 1) {
                var ended = new CountDownLatch(1);
                real.execute(() -> { try { r.run(); } finally { ended.countDown(); } });
                try { ended.await(); } catch (InterruptedException e) { throw new Error(e); }
                throw new RejectedExecutionException("thrown after another thread ran it");
            }
            real.execute(r);
        };
        c.run(pool, real, 2);
    }

    /** The executor runs the loop's first flush on the submitting thread, and then execute throws. */
    static void ranThenThrew() throws Exception {
        var c = new Chain("ran, then threw", 20);
        var real = Executors.newFixedThreadPool(1);
        var count = new AtomicInteger();
        Executor pool = r -> {
            if (count.getAndIncrement() == 1) {
                r.run();
                throw new RejectedExecutionException("thrown after running");
            }
            real.execute(r);
        };
        c.run(pool, real, 2);
    }

    public static void main(String[] args) throws Exception {
        Test.requireAssert();

        for (int bound = 1; bound <= 3; bound++) {
            refuseAll(bound, 300);
            acceptLater(bound, 300);
        }
        // Off: no further flush. 1 and 5: the next budget, of 2 and 6 items, starts at the refusal after 3.
        changeBound(0, List.of(0, 3));
        changeBound(1, List.of(0, 3, 5, 7, 9, 11));
        changeBound(5, List.of(0, 3, 9));
        fullQueue();
        synchronous();
        // Long enough to overflow the stack if each refusal nested the next item.
        refuseAll(1, 50_000);
        // Last: a successor that runs twice breaks its guards.
        notARefusal();
        takenBeforeTheThrow();
        ranThenThrew();

        System.out.println("TestLoopFlushRejected: " + (failures == 0 ? "passed" : failures + " failures"));
        System.exit(failures == 0 ? 0 : 1);
    }
}
