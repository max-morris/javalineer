package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.Guard;
import edu.lsu.cct.javalineer.Pool;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The release of a multi-guard acquisition counts as part of its body (Guard.runGuarded): it submits a successor to
 * the pool while its later guards are still held, so code run synchronously by that submission is inside a hold. Here
 * the executor's own execute method acquires a guard (probe), with a successor queued behind that acquisition. The
 * successor must go to the pool, not run on the releasing thread (claims review F5 (b): no successor runs on this
 * thread until every guard of the acquisition is released). Before the count covered the release, free_ saw no body
 * and ran the successor inline, while the release still held c.
 */
public class TestExecutorAcquires {
    static volatile boolean armed = false;

    public static void main(String[] args) throws Exception {
        Test.requireAssert();
        var inner = Executors.newFixedThreadPool(2, r -> {
            var t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        var probe = new Guard();
        var succInline = new CompletableFuture<Boolean>();
        Pool.setPool(r -> {
            if (armed) {
                armed = false;
                Thread me = Thread.currentThread();
                probe.runGuarded(() -> probe.runGuarded(() -> succInline.complete(Thread.currentThread() == me)));
            }
            inner.execute(r);
        }, false);

        var a = new Guard();
        var b = new Guard();
        var c = new Guard();
        // Successors on a and b: the release keeps a's and submits b's while c is still held.
        var all = Guard.runGuarded(() -> {
            a.runGuarded(() -> { });
            b.runGuarded(() -> { });
            armed = true;
        }, a, b, c);
        all.get(10, TimeUnit.SECONDS);

        boolean inline = succInline.get(10, TimeUnit.SECONDS);
        System.out.println("probe successor ran inline in execute: " + inline);
        if (inline) {
            throw new AssertionError("FAILED: a successor ran on the thread of a multi-guard release that still held "
                                     + "a guard");
        }
        System.out.println("TestExecutorAcquires passed");
    }
}
