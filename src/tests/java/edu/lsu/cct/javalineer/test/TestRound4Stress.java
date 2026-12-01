package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.Guard;
import edu.lsu.cct.javalineer.Pool;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Stress for round four (IC, HS, SM), adapted from the round-four review's R4ReviewStress (Guardian proof notes
 * reviews/2026-11-12-guards-perf-r4-review.md, finding 10), so that the paths where inline completion and the held
 * set meet fresh stacks, completions and failures are in the suite. Random single and multi-guard acquisitions (some
 * single-guard futures dropped by the caller), nested up to two levels, some issued or continued on fresh
 * stacks, some failing. Checks: exclusion per guard; the exact held set in every body, after every nested call, in
 * dependents run inside a completion, on fresh stacks, and outside bodies; a future is never done before its body
 * ended; every future ends with its body's outcome; every body runs once; failures are reported once each.
 */
public class TestRound4Stress {
    static final int NG = Integer.getInteger("ng", 5);
    static final Guard[] gs = new Guard[NG];
    static final AtomicInteger[] inside = new AtomicInteger[NG];
    static final AtomicLong checks = new AtomicLong();
    static final List<String> failures = java.util.Collections.synchronizedList(new ArrayList<>());
    static final AtomicLong issued = new AtomicLong(), ran = new AtomicLong(), failing = new AtomicLong();
    static final AtomicLong doneOnReturn = new AtomicLong(), futs = new AtomicLong(), inCompletion = new AtomicLong();
    static final AtomicLong fresh = new AtomicLong();
    static final ConcurrentLinkedQueue<Op> all = new ConcurrentLinkedQueue<>();

    static void check(boolean b, String what) {
        checks.incrementAndGet();
        if (!b && failures.size() < 50) {
            failures.add(what);
        }
    }

    static final class Boom extends RuntimeException {
        Boom() {
            super("boom", null, false, false);
        }
    }

    static final class Op {
        final int mask;
        final Boom boom;
        volatile boolean bodyDone;
        final AtomicInteger runs = new AtomicInteger();
        volatile Thread attacher;
        volatile Thread runner;
        CompletableFuture<Void> f;

        Op(int mask, boolean fail) {
            this.mask = mask;
            this.boom = fail ? new Boom() : null;
        }
    }

    static void heldIs(int mask, String where) {
        for (int k = 0; k < NG; k++) {
            boolean want = ((mask >> k) & 1) == 1;
            if (Guard.has(gs[k]) != want) {
                check(false, "held set wrong " + where + ": guard " + k + " want " + want + " mask " + mask);
                return;
            }
        }
        check(true, where);
    }

    static Guard[] guardsOf(int mask) {
        Guard[] r = new Guard[Integer.bitCount(mask)];
        int n = 0;
        for (int k = 0; k < NG; k++) {
            if (((mask >> k) & 1) == 1) {
                r[n++] = gs[k];
            }
        }
        return r;
    }

    /** Issues one random acquisition from a context that holds outerMask (0 outside a body). */
    static Op issue(SplittableRandom rnd, int depth, int outerMask) {
        int n = 1 + (rnd.nextInt(4) == 0 ? 1 + rnd.nextInt(2) : 0);
        if (rnd.nextInt(3) == 0) {
            n = 2 + rnd.nextInt(2);
        }
        int mask = 0;
        while (Integer.bitCount(mask) < n) {
            mask |= 1 << rnd.nextInt(NG);
        }
        boolean fail = rnd.nextInt(16) == 0;
        // A future dropped by the caller (in place of the void form used by the review's test).
        boolean dropped = n == 1 && rnd.nextInt(4) == 0;
        boolean onFresh = rnd.nextInt(12) == 0;
        long seed = rnd.nextLong();
        Op op = new Op(mask, fail);
        int m = mask;
        issued.incrementAndGet();
        if (fail) {
            failing.incrementAndGet();
        }
        Runnable body = () -> {
            check(op.runs.incrementAndGet() == 1, "a body ran twice");
            for (int k = 0; k < NG; k++) {
                if (((m >> k) & 1) == 1) {
                    check(inside[k].incrementAndGet() == 1, "exclusion on guard " + k);
                }
            }
            heldIs(m, "in a body");
            var r2 = new SplittableRandom(seed);
            if (depth < 2) {
                int nested = r2.nextInt(4) == 0 ? 1 + r2.nextInt(2) : 0;
                for (int i = 0; i < nested; i++) {
                    issue(r2, depth + 1, m);
                    heldIs(m, "after a nested call");
                }
            }
            if (r2.nextInt(16) == 0) {
                fresh.incrementAndGet();
                Guard.callOnFreshStack(() -> {
                    heldIs(m, "on a fresh stack inside a body");
                    if (depth < 2 && r2.nextInt(2) == 0) {
                        issue(r2, depth + 1, m);
                        heldIs(m, "after a nested call on a fresh stack");
                    }
                    return null;
                });
                heldIs(m, "after a fresh-stack call");
            }
            for (int k = 0; k < NG; k++) {
                if (((m >> k) & 1) == 1) {
                    inside[k].decrementAndGet();
                }
            }
            ran.incrementAndGet();
            op.runner = Thread.currentThread();
            op.bodyDone = true;
            if (op.boom != null) {
                throw op.boom;
            }
        };
        Guard[] g = guardsOf(mask);
        if (dropped) {
            g[0].runGuarded(body);
            heldIs(outerMask, "after a call whose future is dropped");
            return null;
        }
        CompletableFuture<Void> f;
        if (onFresh) {
            fresh.incrementAndGet();
            f = Guard.callOnFreshStack(() -> {
                var ff = g.length == 1 ? g[0].runGuarded(body) : Guard.runGuarded(body, g);
                heldIs(outerMask, "after a call made on a fresh stack");
                return ff;
            });
        } else {
            f = g.length == 1 ? g[0].runGuarded(body) : Guard.runGuarded(body, g);
        }
        heldIs(outerMask, "after a call");
        futs.incrementAndGet();
        if (f.isDone()) {
            doneOnReturn.incrementAndGet();
            check(op.bodyDone, "a future was done before its body ended");
        }
        op.f = f;
        op.attacher = Thread.currentThread();
        f.whenComplete((v, t) -> {
            check(op.bodyDone, "a dependent ran before the body ended");
            if (op.attacher != Thread.currentThread() && op.runner == Thread.currentThread()) {
                // Run by the completing thread, inside the completion: the body's guards are still held. (A thread
                // waiting in get() can also run a dependent, from its own postComplete, outside the body; and the
                // attaching thread runs it itself if the future is already complete.)
                inCompletion.incrementAndGet();
                heldIs(m, "in a dependent run inside the completion");
            }
        });
        op.attacher = null;
        heldIs(outerMask, "after attaching a dependent");
        all.add(op);
        return op;
    }

    public static void main(String[] args) throws Exception {
        int issuers = Integer.getInteger("issuers", 8), ops = Integer.getInteger("ops", 20000);
        int plain = Integer.getInteger("plain", 2);
        var reports = new AtomicLong();
        Pool.setTaskFailureHandler(t -> {
            if (t instanceof Boom) {
                reports.incrementAndGet();
            } else {
                check(false, "an unexpected failure report: " + t);
            }
        });
        for (int k = 0; k < NG; k++) {
            gs[k] = new Guard();
            inside[k] = new AtomicInteger();
        }
        var end = new CountDownLatch(issuers + plain);
        for (int p = 0; p < issuers + plain; p++) {
            long seed = 1000003L * (p + 1) + Long.getLong("seed", 0L);
            Runnable loop = () -> {
                try {
                    var rnd = new SplittableRandom(seed);
                    for (int i = 0; i < ops; i++) {
                        heldIs(0, "outside a body");
                        Op o = issue(rnd, 0, 0);
                        if (o != null && Boolean.getBoolean("wait")) {
                            try {
                                o.f.get(60, TimeUnit.SECONDS);
                            } catch (ExecutionException e) {
                                // a failing body
                            }
                        }
                    }
                } catch (Throwable t) {
                    check(false, "an issuer threw: " + t);
                    t.printStackTrace();
                } finally {
                    end.countDown();
                }
            };
            if (p < issuers) {
                Pool.getPool().execute(loop);
            } else {
                new Thread(loop, "plain-" + p).start();
            }
        }
        check(end.await(240, TimeUnit.SECONDS), "the issuers ended");
        // Nested operations are added inside bodies; wait until every issued body has run, then read the queue.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(120);
        while (ran.get() < issued.get() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        check(ran.get() == issued.get(), "every body ran once: " + ran.get() + " of " + issued.get());
        Thread.sleep(200);
        long n = 0;
        for (Op op : all) {
            n++;
            Throwable c = null;
            try {
                op.f.get(60, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                c = e.getCause();
            } catch (Exception e) {
                c = e;
            }
            check(c == op.boom, "a future ended with " + c + ", its body with " + op.boom);
        }
        check(n == futs.get(), "every future was read: " + n + " of " + futs.get());
        var probe = new CountDownLatch(1);
        Guard.runGuarded(probe::countDown, gs);
        check(probe.await(60, TimeUnit.SECONDS), "the guards are free at the end");
        check(reports.get() == failing.get(), "failure reports " + reports.get() + ", failing bodies " + failing.get());
        System.out.println("issued " + issued.get() + ", futures " + futs.get() + ", done on return " + doneOnReturn.get()
                + ", dependents inside a completion " + inCompletion.get() + ", fresh-stack calls " + fresh.get()
                + ", failing " + failing.get());
        if (!failures.isEmpty()) {
            for (String f : failures) {
                System.out.println("FAIL: " + f);
            }
            System.out.println("TestRound4Stress: FAILED, " + failures.size() + " kinds shown of " + checks.get() + " checks");
            System.exit(1);
        }
        System.out.println("TestRound4Stress: all " + checks.get() + " checks passed");
        System.exit(0);
    }
}
