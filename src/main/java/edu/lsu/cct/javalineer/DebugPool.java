package edu.lsu.cct.javalineer;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executor;

/**
 * A single-threaded, deterministic executor, for reproducing an ordering bug: every task runs on a thread that submits
 * one, and the next task to run is picked from those waiting by a pseudorandom generator with a printed seed
 * (JAVALINEER_DEBUG_POOL_SEED), so a run with the same seed repeats the same order.
 * <p>
 * <b>Where a task runs.</b> A submission made outside a guarded body, with no loop of this pool running, starts the
 * loop on the submitting thread: it runs the task and every task submitted meanwhile, then returns. A submission made
 * while the loop runs only joins the waiting tasks. A submission made inside a guarded body also only waits, even with
 * no loop running: the loop starts when the outermost acquisition that ran inline on that thread returns
 * ({@link Pool#drainDeferred}, called by {@link Guard}), after that acquisition has released its guards and run its
 * successors. The release of a multi-guard acquisition counts as part of its body, since it submits a successor while
 * its later guards are still held. So no task runs nested in the body that submitted it, with the body's guards held,
 * as on a pool whose workers take tasks from a queue: the release of a nested acquisition hands its successor to the
 * pool to keep it off the enclosing body's guards (GuardTask.free_, releaseAll), and code that completes a future
 * through the pool to keep the future's continuations off a guard (a channel's receive in Guardian) relies on it. A
 * loop thus never starts while its thread holds a guard.
 * <p>
 * Only the pool known to {@link Pool} (chosen by JAVALINEER_POOL or given to setPool) waits like this. A DebugPool
 * used directly as an executor, or behind a wrapper given to setPool, runs a submission made in a body at once, as no
 * hook would start its loop. A setPool call made inside a body after a submission in that body leaves that
 * submission with no hook.
 * <p>
 * <b>Threads.</b> One loop runs at a time. A program with threads of its own may submit from several threads: the
 * waiting list and the loop's flag are kept under this object's monitor (never held while a task runs), and a task
 * submitted while another thread runs the loop is run by that thread. The order is deterministic only when one thread
 * submits.
 */
public class DebugPool implements Executor {

    String seed;

    public DebugPool() {
        seed = System.getProperty("JAVALINEER_DEBUG_POOL_SEED", null);

        // The seed is printed so that a run with a random seed can be reproduced.
        if (seed == null) {
            seed = "" + RANDOM.nextInt();
            System.out.println("JAVALINEER_DEBUG_POOL_SEED was unset; using random seed: " + seed);
        } else {
            System.out.println("Using JAVALINEER_DEBUG_POOL_SEED: " + seed);
        }
        System.out.flush();

        try {
            RANDOM.setSeed(Integer.parseInt(seed));
        } catch (NumberFormatException e) {
            throw new RuntimeException("Invalid JAVALINEER_DEBUG_POOL_SEED: '" + seed + "'", e);
        }
    }

    /**
     * Retrieves the seed which determines the order in which tasks run. If JAVALINEER_DEBUG_POOL_SEED was unset, this
     * is the randomly chosen seed; set JAVALINEER_DEBUG_POOL_SEED to it to reproduce a run.
     *
     * @return The seed.
     */
    public String getSeed() {
        return seed;
    }

    public String toString() {
        return "DebugPool(" + seed + ")";
    }

    /** The waiting tasks. Under this object's monitor. */
    private final List<Runnable> tasks = new ArrayList<>();

    final static Random RANDOM = new Random();

    public void run(Runnable command) {
        execute(command);
    }

    /** Whether a loop runs (on any thread). Under this object's monitor. */
    private boolean running = false;

    @Override
    public void execute(Runnable command) {
        // Read before taking the monitor: the thread's own count of bodies. Only the pool drained by the hook defers
        // (see the class comment).
        boolean inBody = Pool.isDebugPool(this) && GuardTask.Trampoline.inBody();
        synchronized (this) {
            tasks.add(command);
            // While the loop runs, or inside a guarded body: the task waits (see the class comment).
            if (running || inBody) {
                return;
            }
            running = true;
        }
        drain();
    }

    /**
     * Runs the waiting tasks if this thread is outside every guarded body and no loop runs: called when an acquisition
     * that ran inline returns, so that the tasks submitted inside its body run then.
     */
    void drainDeferred() {
        if (GuardTask.Trampoline.inBody()) {
            return;
        }
        synchronized (this) {
            if (running || tasks.isEmpty()) {
                return;
            }
            running = true;
        }
        drain();
    }

    /**
     * The loop, started by a caller that set running: runs waiting tasks, in the seeded random order, until none is
     * left, and then clears running in the same step that finds the list empty, so no submission is left waiting.
     */
    private void drain() {
        while (true) {
            Runnable task;
            synchronized (this) {
                if (tasks.isEmpty()) {
                    running = false;
                    return;
                }
                task = tasks.remove(RANDOM.nextInt(tasks.size()));
            }
            try {
                task.run();
            } catch (Throwable t) {
                Pool.handleUncaught(t);
            }
        }
    }
}
