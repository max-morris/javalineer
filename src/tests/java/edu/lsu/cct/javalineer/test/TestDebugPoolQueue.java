package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.DebugPool;
import edu.lsu.cct.javalineer.Guard;
import edu.lsu.cct.javalineer.GuardVar;
import edu.lsu.cct.javalineer.Pool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * A task given to the pool from inside a guarded body never runs inside that body, on any pool: it runs after the
 * body has released its guards, or on another thread. Under JAVALINEER_POOL=debug, a submission made inside a body
 * that ran inline on a thread outside the debug pool's own loop used to run at once, nested in the body, with the
 * body's guards held. Guardian's channel completes a decided receive this way (Pool.execute from the channel's body),
 * and its design property B1 (no user code runs inside a hold) failed there. So did the Nest1 rule: the successor of
 * a nested acquisition, which free_ hands to the pool because the enclosing body still holds its guards, ran inline
 * under them.
 * <p>
 * The cases run twice: on the pool chosen by the command line, and then on a DebugPool installed with setPool, so that
 * the debug pool's hooks are tested whatever the command line chooses. Every wait has a time limit, so a task left
 * with no hook to run it fails a check instead of hanging the test.
 * <p>
 * "Under the guard" is tracked per thread (a thread-local flag set for the length of the body), so a task that a
 * queuing pool runs on another worker while the body still runs is not counted as under it.
 */
public class TestDebugPoolQueue {
    static final long TIMEOUT_SECONDS = 10;
    static final ThreadLocal<Boolean> IN_G = ThreadLocal.withInitial(() -> false);
    static int checks = 0;
    static final List<String> failures = new ArrayList<>();
    static String pass = "";

    // Called from inside bodies and tasks, where an exception would only fail a future: record and check later.
    static synchronized void check(boolean b, String what) {
        checks++;
        if (!b) {
            failures.add(pass + ": " + what);
        }
    }

    // The future's value, or null (with a failed check) if it does not complete within the time limit.
    static <T> T await(CompletableFuture<T> fut, String what) throws Exception {
        try {
            return fut.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            check(false, what + ": not done within " + TIMEOUT_SECONDS + " s");
            return null;
        }
    }

    static boolean underG() {
        return IN_G.get();
    }

    // Runs body with the thread's flag set for its length.
    static Runnable flagged(Runnable body) {
        return () -> {
            IN_G.set(true);
            try {
                body.run();
            } finally {
                IN_G.set(false);
            }
        };
    }

    static CompletableFuture<Void> underG(Guard g, Runnable body) {
        return g.runGuarded(flagged(body));
    }

    static boolean isDebugPool() {
        return Pool.getPool().toString().startsWith("DebugPool(");
    }

    // 1. Channel's pattern: a body decides an answer and hands the completion of a future to the pool; the future's
    //    continuation (the receiver's code) must not run under the channel's guard. Run on g twice: a guard's first
    //    acquisition and a later one take different inline branches of runGuarded, each with its own hook.
    static void channelPattern(Guard g, String which) throws Exception {
        var fut = new CompletableFuture<Integer>();
        var cont = fut.thenApply(v -> {
            boolean under = underG();
            System.out.println(pass + ", 1 (" + which + "): continuation ran=true under the guard=" + under);
            check(!under, "1 (" + which + "): a continuation completed by a pool task ran under the guard");
            return v + 1;
        });
        underG(g, () -> Pool.execute(() -> fut.complete(41)));
        Integer v = await(cont, "1 (" + which + "): the continuation");
        check(v == null || v == 42, "1 (" + which + "): the continuation's value");
    }

    static void runCases() throws Exception {
        System.out.println(pass + ": pool " + Pool.getPool());

        {
            var g = new Guard();
            channelPattern(g, "first acquisition");
            channelPattern(g, "a later acquisition");
        }

        // 2. The same with the continuation re-entering the guard: a nested acquisition of the guard which the body
        //    still holds. It must neither deadlock nor run inside the body.
        {
            var g = new Guard();
            var fut = new CompletableFuture<Void>();
            var order = new ArrayList<String>();
            var inner = fut.thenCompose(v -> underG(g, () -> {
                synchronized (order) {
                    order.add("reentry");
                }
            }));
            underG(g, () -> {
                Pool.execute(() -> fut.complete(null));
                synchronized (order) {
                    order.add("body end");
                }
            });
            await(inner, "2: the re-entering body");
            synchronized (order) {
                check(order.equals(List.of("body end", "reentry")), "2: the re-entering body ran after the first: "
                                                                   + order);
            }
        }

        // 3. Pool.run from inside a body: the task itself runs off the guard.
        {
            var g = new Guard();
            var ran = new CompletableFuture<Boolean>();
            underG(g, () -> Pool.run(() -> ran.complete(underG())));
            check(Boolean.FALSE.equals(await(ran, "3")), "3: a task given to Pool.run inside a body ran under the "
                                                         + "guard");
        }

        // 4. Nest1: a body under g acquires a free h inline; inside that nested body a second task is queued on h.
        //    When the nested body ends, free_ finds the successor and, since the body under g still runs, hands it
        //    to the pool. It must not run under g.
        {
            var g = new Guard();
            var h = new Guard();
            var succ = new CompletableFuture<Boolean>();
            underG(g, () -> h.runGuarded(() -> h.runGuarded(() -> succ.complete(underG()))));
            check(Boolean.FALSE.equals(await(succ, "4")), "4: the successor of a nested acquisition ran under the "
                                                          + "enclosing guard");
        }

        // 5. A multi-guard acquisition nested in a body under g, with a successor queued on one of its guards: its
        //    release (releaseAll) offers the successor to the pool, which must not run it under g.
        {
            var g = new Guard();
            var a = new Guard();
            var b = new Guard();
            var succ = new CompletableFuture<Boolean>();
            underG(g, () -> Guard.runGuarded(() -> a.runGuarded(() -> succ.complete(underG())), a, b));
            check(Boolean.FALSE.equals(await(succ, "5")), "5: the successor of a nested multi-guard acquisition ran "
                                                          + "under the enclosing guard");
        }

        // 6. A task given to the pool inside a body does not hold the body's guards: Guard.has, and through it
        //    Var.get's check, must say no. Run inside the body, the task saw them as held, and an unguarded read
        //    passed the check.
        {
            var gv = new GuardVar<>(0);
            var sawHeld = new CompletableFuture<Boolean>();
            Guard.runGuarded(gv, v -> Pool.run(() -> sawHeld.complete(Guard.has(gv))));
            check(Boolean.FALSE.equals(await(sawHeld, "6")), "6: a task given to the pool inside a body saw the "
                                                             + "body's guard as held");
        }

        // 7. A submission outside any body still runs (under the debug pool, before execute returns, as before).
        {
            var ran = new CompletableFuture<Boolean>();
            Pool.execute(() -> ran.complete(underG()));
            check(Boolean.FALSE.equals(await(ran, "7")), "7: a task given outside a body ran under a guard");
        }

        // 8. A multi-guard body at top level gives a task to the pool: the hook after the multi-guard kickoff runs it.
        {
            var a = new Guard();
            var b = new Guard();
            var ran = new CompletableFuture<Boolean>();
            Guard.runGuarded(flagged(() -> Pool.execute(() -> ran.complete(underG()))), a, b);
            check(Boolean.FALSE.equals(await(ran, "8")), "8: a task given to the pool inside a top-level multi-guard "
                                                         + "body ran under its guards");
        }

        // 9. A three-guard acquisition at top level with successors queued on a and b: its release submits b's
        //    successor while c is still held. A task given to the pool by the body must find c free under the debug
        //    pool (on a queuing pool another worker may run it while c is still held, so there it only must run).
        {
            var a = new Guard();
            var b = new Guard();
            var c = new Guard();
            var cFree = new CompletableFuture<Boolean>();
            Guard.runGuarded(() -> {
                a.runGuarded(() -> { });
                b.runGuarded(() -> { });
                Pool.execute(() -> {
                    boolean[] ran = {false};
                    c.runGuarded(() -> ran[0] = true); // runs inline exactly when c is free
                    cFree.complete(ran[0]);
                });
            }, a, b, c);
            Boolean free = await(cFree, "9");
            if (isDebugPool()) {
                check(Boolean.TRUE.equals(free), "9: a task given to the debug pool by a multi-guard body ran while "
                                                 + "its release still held c");
            }
        }

        // 10. A DebugPool that Pool does not know (used directly as an executor) runs a submission made in a body at
        //     once, as no hook would run it later.
        {
            var dp = new DebugPool();
            var g = new Guard();
            var ran = new CompletableFuture<Boolean>();
            g.runGuarded(() -> CompletableFuture.runAsync(() -> ran.complete(true), dp));
            check(Boolean.TRUE.equals(await(ran, "10")), "10: a task given in a body to a DebugPool unknown to Pool "
                                                         + "never ran");
        }
    }

    public static void main(String[] args) throws Exception {
        Test.requireAssert();

        pass = "command-line pool";
        runCases();

        // The second pass: a DebugPool installed after startup, so that its hooks are tested in the routine suite.
        pass = "setPool(new DebugPool())";
        Pool.setPool(new DebugPool());
        runCases();

        System.out.println("checks: " + checks);
        if (!failures.isEmpty()) {
            for (var f : failures) {
                System.out.println("FAILED: " + f);
            }
            throw new AssertionError(failures.size() + " check(s) failed");
        }
        System.out.println("TestDebugPoolQueue passed");
    }
}
