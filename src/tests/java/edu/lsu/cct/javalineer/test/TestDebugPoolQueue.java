package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.Guard;
import edu.lsu.cct.javalineer.GuardVar;
import edu.lsu.cct.javalineer.Pool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

/**
 * A task given to the pool from inside a guarded body never runs inside that body, on any pool: it runs after the
 * body has released its guards, or on another thread. Under JAVALINEER_POOL=debug, a submission made inside a body
 * that ran inline on a thread outside the debug pool's own loop used to run at once, nested in the body, with the
 * body's guards held. Guardian's channel completes a decided receive this way (Pool.execute from the channel's body),
 * and its design property B1 (no user code runs inside a hold) failed there. So did the Nest1 rule: the successor of
 * a nested acquisition, which free_ hands to the pool because the enclosing body still holds its guards, ran inline
 * under them.
 * <p>
 * "Under the guard" is tracked per thread (a thread-local flag set for the length of the body), so a task that a
 * queuing pool runs on another worker while the body still runs is not counted as under it.
 */
public class TestDebugPoolQueue {
    static final ThreadLocal<Boolean> IN_G = ThreadLocal.withInitial(() -> false);
    static int checks = 0;
    static final List<String> failures = new ArrayList<>();

    // Called from inside bodies and tasks, where an exception would only fail a future: record and check later.
    static synchronized void check(boolean b, String what) {
        checks++;
        if (!b) {
            failures.add(what);
        }
    }

    static boolean underG() {
        return IN_G.get();
    }

    // Runs body under g with the thread's flag set for its length.
    static CompletableFuture<Void> underG(Guard g, Runnable body) {
        return g.runGuarded(() -> {
            IN_G.set(true);
            try {
                body.run();
            } finally {
                IN_G.set(false);
            }
        });
    }

    public static void main(String[] args) throws Exception {
        Test.requireAssert();
        System.out.println("pool: " + Pool.getPool());

        // 1. Channel's pattern: a body decides an answer and hands the completion of a future to the pool; the
        //    future's continuation (the receiver's code) must not run under the channel's guard.
        {
            var g = new Guard();
            var fut = new CompletableFuture<Integer>();
            var cont = fut.thenApply(v -> {
                boolean under = underG();
                System.out.println("1: continuation ran=true under the guard=" + under);
                check(!under, "1: a continuation completed by a pool task ran under the guard");
                return v + 1;
            });
            underG(g, () -> Pool.execute(() -> fut.complete(41)));
            check(Pool.join(cont) == 42, "1: the continuation's value");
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
            Pool.join(inner);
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
            check(!Pool.join(ran), "3: a task given to Pool.run inside a body ran under the guard");
        }

        // 4. Nest1: a body under g acquires a free h inline; inside that nested body a second task is queued on h.
        //    When the nested body ends, free_ finds the successor and, since the body under g still runs, hands it
        //    to the pool. It must not run under g.
        {
            var g = new Guard();
            var h = new Guard();
            var succ = new CompletableFuture<Boolean>();
            underG(g, () -> h.runGuarded(() -> h.runGuarded(() -> succ.complete(underG()))));
            check(!Pool.join(succ), "4: the successor of a nested acquisition ran under the enclosing guard");
        }

        // 5. A multi-guard acquisition nested in a body under g, with a successor queued on one of its guards: its
        //    release (releaseAll) offers the successor to the pool, which must not run it under g.
        {
            var g = new Guard();
            var a = new Guard();
            var b = new Guard();
            var succ = new CompletableFuture<Boolean>();
            underG(g, () -> Guard.runGuarded(() -> a.runGuarded(() -> succ.complete(underG())), a, b));
            check(!Pool.join(succ), "5: the successor of a nested multi-guard acquisition ran under the enclosing "
                                    + "guard");
        }

        // 6. A task given to the pool inside a body does not hold the body's guards: Guard.has, and through it Var.get's
        //    check, must say no. Run inside the body, the task saw them as held, and an unguarded read passed the check.
        {
            var gv = new GuardVar<>(0);
            var sawHeld = new CompletableFuture<Boolean>();
            Guard.runGuarded(gv, v -> Pool.run(() -> sawHeld.complete(Guard.has(gv))));
            check(!Pool.join(sawHeld), "6: a task given to the pool inside a body saw the body's guard as held");
        }

        // 7. A submission outside any body still runs (under the debug pool, before execute returns, as before).
        {
            var ran = new CompletableFuture<Boolean>();
            Pool.execute(() -> ran.complete(underG()));
            check(!Pool.join(ran), "7: a task given outside a body ran under a guard");
        }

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
