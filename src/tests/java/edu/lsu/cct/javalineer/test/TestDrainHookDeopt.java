package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.DebugPool;
import edu.lsu.cct.javalineer.Guard;
import edu.lsu.cct.javalineer.Pool;

/**
 * Pool.drainDeferred is an empty method handle behind a SwitchPoint until a DebugPool first becomes the executor, and
 * the JIT compiles it to nothing. This test installs a DebugPool with setPool inside a guarded body, while compiled
 * frames of the enclosing acquisition (with the hook compiled away) are live, and submits a task from that body. The
 * task must run once, on this thread, after the body: the invalidation has to discard the compiled code, live frames
 * included.
 * <p>
 * The body calls its step through a call site that sees three classes during the warm-up, so the JIT keeps that call
 * out of line and the fourth class (the step that calls setPool) causes no deoptimization of its own before setPool.
 * Check with -Xlog:deoptimization=debug -XX:+PrintCompilation: spin and Guard.runGuarded are made not entrant as
 * "marked for deoptimization" at the setPool call, with no uncommon trap in spin or in the body before it.
 */
public class TestDrainHookDeopt {
    static long count;
    static int ran;
    static boolean inBody;
    static boolean ranInBody;
    static boolean ranEarly;

    static final Runnable[] STEPS = {
        () -> count += 1,
        () -> count += 2,
        () -> count += 3,
        () -> count += 1,
    };

    static final Runnable INSTALL = () -> {
        Pool.setPool(new DebugPool());
        Pool.execute(() -> {
            ran++;
            ranInBody = inBody;
        });
        ranEarly = ran != 0;
    };

    static Runnable step = STEPS[0];

    static final Runnable BODY = () -> {
        inBody = true;
        step.run();
        inBody = false;
    };

    static void spin(Guard g, int n) {
        for (int i = 0; i < n; i++) {
            step = STEPS[i & 3];
            g.runGuarded(BODY);
        }
    }

    public static void main(String[] args) throws Exception {
        Guard g = new Guard();
        for (int r = 0; r < 40; r++) {
            spin(g, 100_000);
        }
        Thread.sleep(500);
        for (int r = 0; r < 5; r++) {
            spin(g, 100_000);
        }
        STEPS[0] = INSTALL;
        spin(g, 1);
        boolean ok = ran == 1 && !ranInBody && !ranEarly;
        System.out.println("pool " + Pool.getPool() + " ran=" + ran + " inside the body=" + (ranInBody || ranEarly));
        if (!ok) {
            throw new AssertionError("a task submitted in a body after setPool(new DebugPool()) ran " + ran
                                     + " time(s), inside the body: " + (ranInBody || ranEarly));
        }
        System.out.println("TestDrainHookDeopt passed");
        System.exit(0);
    }
}
