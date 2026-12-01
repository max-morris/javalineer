package edu.lsu.cct.javalineer.test;

import edu.lsu.cct.javalineer.Guard;
import edu.lsu.cct.javalineer.Pool;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * The held set seen during the release of a multi-guard acquisition. The release counts as part of its body (for the
 * debug pool and free_), but it restores the guards held before its body first: during a top-level release
 * Guard.has reports none, and during a release nested in a body it reports that body's guards. With the round-four
 * HS knob on, the trampoline's field still names the acquisition's set there, and Trampoline.held must not report it.
 * Seen here through the executor: its execute method runs while the release submits a successor.
 */
public class TestHeldInRelease {
    static volatile boolean armed = false;
    static final List<String> seen = new ArrayList<>();
    static Guard a, b, c, d, probe;

    static void record(String where) {
        seen.add(where + ": a=" + Guard.has(a) + " b=" + Guard.has(b) + " c=" + Guard.has(c) + " d=" + Guard.has(d)
                 + " probe=" + Guard.has(probe));
    }

    public static void main(String[] args) throws Exception {
        Test.requireAssert();
        var inner = Executors.newFixedThreadPool(2, r -> {
            var t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        a = new Guard();
        b = new Guard();
        c = new Guard();
        d = new Guard();
        probe = new Guard();
        Pool.setPool(r -> {
            if (armed) {
                armed = false;
                record("in execute");
                // A body run synchronously by execute sees its own guard, and the release's view again after it.
                probe.runGuarded(() -> record("in a body in execute"));
                record("after that body");
            }
            inner.execute(r);
        }, false);

        // Top level: successors on a and b; the release submits b's while c is still held.
        Guard.runGuarded(() -> {
            a.runGuarded(() -> { });
            b.runGuarded(() -> { });
            armed = true;
        }, a, b, c).get(10, TimeUnit.SECONDS);
        // Nested in d's body: the release's view is d's guards. Fresh guards, so that the nested acquisition is free
        // and runs inline on this thread (the successors above may still hold a and b on pool threads).
        a = new Guard();
        b = new Guard();
        c = new Guard();
        var nestedDone = new CountDownLatch(1);
        d.runGuarded(() -> {
            Guard.runGuarded(() -> {
                a.runGuarded(() -> { });
                b.runGuarded(() -> { });
                armed = true;
            }, a, b, c);
            record("in d's body after the nested call");
        }).get(10, TimeUnit.SECONDS);
        // The guards are free once every queued body has run.
        Guard.runGuarded(nestedDone::countDown, a, b, c, d);
        if (!nestedDone.await(10, TimeUnit.SECONDS)) {
            throw new AssertionError("FAILED: the guards were not free at the end");
        }

        String none = "a=false b=false c=false d=false probe=false";
        String[] expected = {
            "in execute: " + none,
            "in a body in execute: a=false b=false c=false d=false probe=true",
            "after that body: " + none,
            "in execute: a=false b=false c=false d=true probe=false",
            "in a body in execute: a=false b=false c=false d=false probe=true",
            "after that body: a=false b=false c=false d=true probe=false",
            "in d's body after the nested call: a=false b=false c=false d=true probe=false",
        };
        boolean ok = seen.size() == expected.length;
        for (int i = 0; ok && i < expected.length; i++) {
            ok = expected[i].equals(seen.get(i));
        }
        for (String s : seen) {
            System.out.println(s);
        }
        if (!ok) {
            throw new AssertionError("FAILED: the held set during a multi-guard release is not the one expected");
        }
        System.out.println("TestHeldInRelease passed");
    }
}
