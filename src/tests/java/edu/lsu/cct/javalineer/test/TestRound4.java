package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.Guard;
import edu.lsu.cct.javalineer.GuardSet;
import edu.lsu.cct.javalineer.GuardVar;
import edu.lsu.cct.javalineer.Pool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The round-four paths (Guardian proof notes design-guards-perf-round4.md), under whatever knobs the JVM runs with
 * (-Djl.r4.ic=off, -Djl.r4.hs=false, -Djl.r4.sm=false):
 * <ul>
 * <li>IC: an acquisition whose body runs inline in its issuer's call returns a future that is already complete when
 * the call returns, normally or with the body's exception (reported once to the failure handler); an acquisition
 * queued behind a held guard returns a future that completes only after its body runs. Single and multi-guard, at top
 * level and nested in a body. Every call returns its own future: obtrude* on one changes no other.</li>
 * <li>HS: the held guards seen by Guard.has are the running body's, the enclosing body's again after a nested body,
 * and none outside a body, on the issuing thread and on pool threads.</li>
 * <li>SM: a multi-guard acquisition holds every guard, excludes the others, and releases them all, under contention
 * from several issuers mixing single and multi-guard acquisitions, some with their futures dropped; every future
 * completes.</li>
 * </ul>
 */
public class TestRound4 {
    static final long TIMEOUT_SECONDS = 60;
    static final AtomicInteger checks = new AtomicInteger();
    static final List<String> failures = java.util.Collections.synchronizedList(new ArrayList<>());

    static void check(boolean b, String what) {
        checks.incrementAndGet();
        if (!b) {
            failures.add(what);
        }
    }

    static final class Boom extends RuntimeException {
        Boom(String m) {
            super(m, null, false, false);
        }
    }

    /**
     * Runs r on a thread of its own, for a body that blocks until the test lets it go: on a pool thread it would block
     * a single-threaded pool (the debug pool) and the test with it.
     */
    static void hold(Runnable r) {
        var t = new Thread(r, "holder");
        t.setDaemon(true);
        t.start();
    }

    static Throwable cause(CompletableFuture<Void> f) {
        try {
            f.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            return null;
        } catch (ExecutionException e) {
            return e.getCause();
        } catch (Exception e) {
            return e;
        }
    }

    public static void main(String[] args) throws Exception {
        Test.requireAssert();
        var reports = new ConcurrentLinkedQueue<Throwable>();
        Pool.setTaskFailureHandler(reports::add);
        try {
            single(reports);
            multi(reports);
            held();
            distinct();
            stress();
        } finally {
            Pool.setTaskFailureHandler(null);
        }
        if (!failures.isEmpty()) {
            for (String f : failures) {
                System.out.println("FAIL: " + f);
            }
            System.out.println("TestRound4: " + failures.size() + " of " + checks.get() + " checks failed");
            System.exit(1);
        }
        System.out.println("TestRound4: all " + checks.get() + " checks passed");
        System.exit(0);
    }

    /** IC, single guard: inline futures complete before the call returns; queued ones only after their body. */
    static void single(ConcurrentLinkedQueue<Throwable> reports) throws Exception {
        var g = new Guard();
        int[] n = new int[1];
        var f = g.runGuarded(() -> n[0]++);
        check(f.isDone() && !f.isCompletedExceptionally(), "an uncontended single-guard future is done on return");
        check(n[0] == 1, "its body ran");
        check(f.thenApply(x -> 7).getNow(0) == 7, "a dependent attached after return runs at once");

        reports.clear();
        var boom = new Boom("single");
        var ff = g.runGuarded(() -> {
            throw boom;
        });
        check(ff.isDone() && ff.isCompletedExceptionally(), "an uncontended failing body's future is failed on return");
        check(cause(ff) == boom, "with the body's exception");
        check(reports.size() == 1 && reports.peek() == boom, "reported once to the failure handler");

        // Queued behind a held guard: the futures are returned before their bodies run, and complete after.
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        hold(() -> g.runGuarded(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }));
        started.await();
        List<CompletableFuture<Void>> queued = new ArrayList<>();
        int[] order = new int[1];
        for (int i = 0; i < 5; i++) {
            int k = i;
            queued.add(g.runGuarded(() -> check(order[0]++ == k, "queued bodies run in order")));
        }
        reports.clear();
        var qboom = new Boom("queued");
        var qf = g.runGuarded(() -> {
            throw qboom;
        });
        for (var q : queued) {
            check(!q.isDone(), "a future queued behind a held guard is not done on return");
        }
        check(!qf.isDone(), "a queued failing body's future is not done on return");
        release.countDown();
        for (var q : queued) {
            check(cause(q) == null, "a queued future completes normally after its body");
        }
        check(cause(qf) == qboom, "a queued failing body's future fails with its exception");
        check(reports.size() == 1, "and is reported once");
        check(order[0] == 5, "every queued body ran");

        // Nested: a single-guard acquisition of a free guard inside a body runs inline and is done on return.
        var h = new Guard();
        g.runGuarded(() -> {
            var nf = h.runGuarded(() -> check(Guard.has(h) && !Guard.has(g), "a nested body holds only its guard"));
            check(nf.isDone(), "a nested inline future is done on return");
            check(Guard.has(g) && !Guard.has(h), "the enclosing body holds its guard again");
        }).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }

    /** IC with SM, multi-guard: the same as single, with every guard held by the body. */
    static void multi(ConcurrentLinkedQueue<Throwable> reports) throws Exception {
        var a = new Guard();
        var b = new Guard();
        var c = new Guard();
        var abc = GuardSet.of(a, b, c);
        var f = Guard.runGuarded(abc, () -> check(Guard.has(a) && Guard.has(b) && Guard.has(c), "a multi body holds every guard"));
        check(f.isDone() && !f.isCompletedExceptionally(), "an uncontended multi-guard future is done on return");
        check(!Guard.has(a) && !Guard.has(b), "no guard is held after the multi body, outside a body");

        reports.clear();
        var boom = new Boom("multi");
        var ff = Guard.runGuarded(() -> {
            throw boom;
        }, a, c);
        check(ff.isDone() && cause(ff) == boom, "an uncontended failing multi body's future is failed on return");
        check(reports.size() == 1, "reported once");

        // Queued behind a held guard (b, the middle one): not done on return, done after.
        var release = new CountDownLatch(1);
        var started = new CountDownLatch(1);
        hold(() -> b.runGuarded(() -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }));
        started.await();
        int[] ran = new int[1];
        var q = Guard.runGuarded(abc, () -> ran[0]++);
        reports.clear();
        var qboom = new Boom("multi queued");
        var qf = Guard.runGuarded(() -> {
            throw qboom;
        }, a, b);
        check(!q.isDone() && !qf.isDone(), "a multi future queued behind a held guard is not done on return");
        release.countDown();
        check(cause(q) == null && ran[0] == 1, "it completes after its body");
        check(cause(qf) == qboom && reports.size() == 1, "a queued failing multi body fails its future, reported once");

        // Nested multi inside a single-guard body: inline, done on return, guards restored after. Fresh guards: the
        // queued acquisitions above may still be releasing a, b and c on another thread after their futures complete
        // (a body completes its future before its release), and a nested acquisition of a guard still held queues.
        var a2 = new Guard();
        var b2 = new Guard();
        var c2 = new Guard();
        var d = new Guard();
        var e = new Guard();
        d.runGuarded(() -> {
            var nf = Guard.runGuarded(() -> check(Guard.has(a2) && Guard.has(b2) && !Guard.has(d), "the nested multi body holds a2 and b2 only"), a2, b2);
            check(nf.isDone(), "a nested inline multi future is done on return");
            check(Guard.has(d) && !Guard.has(a2), "the enclosing body holds d again");
            // A multi nested in a multi.
            Guard.runGuarded(() -> {
                Guard.runGuarded(() -> check(Guard.has(e) && Guard.has(c2) && !Guard.has(a2), "multi in multi holds its own"), c2, e);
                check(Guard.has(a2) && Guard.has(b2) && !Guard.has(e), "the outer multi holds its own again");
            }, a2, b2);
        }).get(TIMEOUT_SECONDS, TimeUnit.SECONDS);

        // GuardVar forms (Guardian's path).
        var v1 = new GuardVar<>(1);
        var v2 = new GuardVar<>(2);
        int[] sum = new int[1];
        var vf = Guard.runGuarded(v1, v2, (x, y) -> sum[0] = x.get() + y.get());
        check(vf.isDone() && sum[0] == 3, "a GuardVar pair runs inline and is done on return");
    }

    /** HS: Guard.has outside, inside, and after bodies, on this thread and on pool threads. */
    static void held() throws Exception {
        var g = new Guard();
        var h = new Guard();
        check(!Guard.has(g), "nothing held before any body");
        g.runGuarded(() -> check(Guard.has(g), "held in the body"));
        check(!Guard.has(g), "nothing held after the body (the stale field is ignored)");
        g.runGuarded(() -> {
            h.runGuarded(() -> check(Guard.has(h) && !Guard.has(g), "the nested body"));
            check(Guard.has(g) && !Guard.has(h), "restored after the nested body");
            h.runGuarded(() -> check(Guard.has(h), "a second nested body"));
            check(Guard.has(g), "restored again");
        });
        check(!Guard.has(g) && !Guard.has(h), "nothing held after nested bodies");
        // On pool threads, between and after bodies.
        int tasks = 64;
        var done = new CountDownLatch(tasks);
        for (int i = 0; i < tasks; i++) {
            Pool.getPool().execute(() -> {
                check(!Guard.has(g), "a pool task outside a body holds nothing");
                g.runGuarded(() -> check(Guard.has(g), "a pool task's body holds its guard"));
                check(!Guard.has(g), "a pool task holds nothing after its body");
                done.countDown();
            });
        }
        check(done.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the pool tasks ended");
    }

    /** IC: every inline call returns a future of its own (the rejected shared mode returned one for all). */
    static void distinct() {
        var g = new Guard();
        var f1 = g.runGuarded(() -> { });
        var f2 = g.runGuarded(() -> { });
        check(f1 != f2, "two inline calls return two futures");
        f1.obtrudeException(new Boom("obtruded"));
        check(f1.isCompletedExceptionally() && !f2.isCompletedExceptionally(), "obtrude on one future changes no other");
        var f3 = Guard.runGuarded(() -> { }, new Guard(), new Guard());
        var f4 = Guard.runGuarded(() -> { }, new Guard(), new Guard());
        check(f3 != f4 && f3.isDone() && f4.isDone(), "two inline multi-guard calls return two completed futures");
    }

    /** SM, IC, HS together under contention: exclusion per guard, every body once, every future completes. */
    static void stress() throws Exception {
        int issuers = 8, ops = 20_000;
        Guard[] gs = {new Guard(), new Guard(), new Guard()};
        AtomicInteger[] inside = {new AtomicInteger(), new AtomicInteger(), new AtomicInteger()};
        long[] count = new long[3];
        var total = new AtomicLong();
        var nested = new AtomicLong();
        var futures = new ConcurrentLinkedQueue<CompletableFuture<Void>>();
        var end = new CountDownLatch(issuers);
        for (int p = 0; p < issuers; p++) {
            int seed = p;
            Pool.getPool().execute(() -> {
                var rnd = new java.util.Random(seed);
                for (int i = 0; i < ops; i++) {
                    int kind = rnd.nextInt(5);
                    int x = rnd.nextInt(3), y = (x + 1 + rnd.nextInt(2)) % 3;
                    Runnable one = () -> {
                        check(inside[x].incrementAndGet() == 1, "exclusion on guard " + x);
                        count[x]++;
                        total.incrementAndGet();
                        inside[x].decrementAndGet();
                    };
                    Runnable two = () -> {
                        check(inside[x].incrementAndGet() == 1 && inside[y].incrementAndGet() == 1, "exclusion on a pair");
                        count[x]++;
                        count[y]++;
                        total.incrementAndGet();
                        inside[x].decrementAndGet();
                        inside[y].decrementAndGet();
                    };
                    CompletableFuture<Void> f = null;
                    if (kind == 0) {
                        f = gs[x].runGuarded(one);
                    } else if (kind == 1) {
                        // The future dropped by the caller.
                        gs[x].runGuarded(one);
                    } else if (kind == 2) {
                        f = Guard.runGuarded(two, gs[x], gs[y]);
                    } else if (kind == 3) {
                        f = Guard.runGuarded(GuardSet.of(gs), () -> {
                            check(Guard.has(gs[0]) && Guard.has(gs[1]) && Guard.has(gs[2]), "all three held");
                            for (int k = 0; k < 3; k++) {
                                check(inside[k].incrementAndGet() == 1, "exclusion on all three");
                            }
                            count[0]++;
                            count[1]++;
                            count[2]++;
                            total.incrementAndGet();
                            for (int k = 0; k < 3; k++) {
                                inside[k].decrementAndGet();
                            }
                        });
                    } else {
                        f = gs[x].runGuarded(() -> {
                            // A nested acquisition (Nest1): inline when free, deferred otherwise.
                            nested.incrementAndGet();
                            futures.add(gs[y].runGuarded(() -> {
                                check(inside[y].incrementAndGet() == 1, "exclusion, nested");
                                count[y]++;
                                total.incrementAndGet();
                                inside[y].decrementAndGet();
                            }));
                        });
                    }
                    if (f != null) {
                        futures.add(f);
                    }
                }
                end.countDown();
            });
        }
        check(end.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the issuers ended");
        for (var f : futures) {
            check(cause(f) == null, "every future completes normally");
        }
        // Every nested acquisition's future was added inside its body, which has run, so all are in the queue now.
        for (var f : futures) {
            check(cause(f) == null, "every future completes normally (nested included)");
        }
        // A nested-kind operation counts only its nested body.
        long expected = (long) issuers * ops;
        var probe = new CountDownLatch(1);
        Guard.runGuarded(GuardSet.of(gs), probe::countDown);
        check(probe.await(TIMEOUT_SECONDS, TimeUnit.SECONDS), "the guards are free at the end");
        check(total.get() == expected, "every body ran once: " + total.get() + " of " + expected);
    }
}
