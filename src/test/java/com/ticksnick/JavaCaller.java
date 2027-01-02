package com.ticksnick;

import java.nio.file.Path;
import java.util.Set;

/**
 * The public API as a Java caller writes it. It is here to compile: a Kotlin change that makes a call
 * unreachable from Java stops this file compiling. {@code JavaCallerTest} runs it.
 */
public final class JavaCaller {
    enum Kind { PARSE, CHECK }

    static final int PLAN = Profiler.registerCoarse("java:plan");
    static final int RULE = Profiler.registerFine("java:rule");
    static final int LOOKUP = Profiler.registerFine("java:lookup");
    static final CoarseOps LEVEL = Profiler.registerCoarse("java:level", 2);
    static final FineOps SLOT = Profiler.registerFine("java:slot", 2);
    static final CoarseEnumOps<Kind> PHASE = Profiler.registerCoarse("java:phase", Kind.class);
    static final FineEnumOps<Kind> STEP = Profiler.registerFine("java:step", Kind.class);

    static long sink;
    static volatile byte[] held;

    private JavaCaller() {
    }

    /** One session through every Java form, {@code plans} times over. */
    static Run run(int plans) {
        Profiler.start(1.0, WaitStrategy.PARK);
        Profiler.tag("plans", plans);
        for (int i = 0; i < plans; i++) {
            try (var plan = Profiler.coarse(PLAN)) {
                try (var rule = Profiler.fine(RULE)) {
                    sink += i;
                }
                // The pair a callback places, with the finally a block needs.
                Profiler.enterFine(RULE);
                try {
                    sink += i;
                } finally {
                    Profiler.exitFine(RULE);
                }
                try (var lookup = Profiler.fine(LOOKUP, 10)) {
                    for (int k = 0; k < 10; k++) sink += k;
                }
                Profiler.enterFine(LOOKUP, 5);
                Profiler.exitFine(LOOKUP);
                try (var level = Profiler.coarse(LEVEL.get(1))) {
                    try (var slot = Profiler.fine(SLOT.get(0))) {
                        sink++;
                    }
                }
                Profiler.enterCoarse(PHASE.get(Kind.CHECK));
                try (var step = Profiler.fine(STEP.get(Kind.CHECK))) {
                    sink++;
                }
                Profiler.exitCoarse(PHASE.get(Kind.CHECK));
            }
        }
        if (!Profiler.expectBalanced()) throw new AssertionError("a label was left open");
        return Profiler.stop();
    }

    /** Three plans named by a key, one of which throws, and one with a null key, which names none. */
    static Run keyed() throws Exception {
        Profiler.start(1.0, WaitStrategy.PARK);
        for (int i = 0; i < 3; i++) {
            try (var plan = Profiler.coarse(PLAN, "request-" + i)) {
                Thread.sleep(2);
                if (i == 1) throw new IllegalStateException("a failed request");
            } catch (IllegalStateException e) {
                sink++;
            }
        }
        try (var level = Profiler.coarse(LEVEL.get(0), null)) {
            Thread.sleep(2);
        }
        return Profiler.stop();
    }

    /** The setting from Java, through a scope and a pair: 1 MB in the plan and 2 MB in a level inside it. */
    static Run allocating(int plans) {
        Profiler.start(1.0, WaitStrategy.PARK, 0.25, true, true);
        for (int i = 0; i < plans; i++) {
            try (var plan = Profiler.coarse(PLAN)) {
                held = new byte[1 << 20];
                Profiler.enterCoarse(LEVEL.get(0));
                held = new byte[2 << 20];
                Profiler.exitCoarse(LEVEL.get(0));
            }
        }
        return Profiler.stop();
    }

    /**
     * Work handed to other threads by hand: a strand made under the plan for a task on a pool, one for a
     * label entered on one thread and exited on another, and one for an async call timed by {@code opAsync}.
     */
    static Run handOff() throws Exception {
        Profiler.start(1.0, WaitStrategy.PARK);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            try (var plan = Profiler.coarse(PLAN)) {
                Strand task = Profiler.strand();
                pool.submit(() -> {
                    try (var p = task.mount(); var level = Profiler.coarse(LEVEL.get(0))) {
                        sink++;
                    }
                }).get();
                Strand request = Profiler.strand(Profiler.currentExecution());
                request.open(PHASE.get(Kind.PARSE));
                pool.submit(() -> request.close(PHASE.get(Kind.PARSE))).get();
                try (var p = request.mount()) {
                    sink++;
                }
                Strand call = Profiler.strand(Profiler.currentExecution());
                call.opAsync(PHASE.get(Kind.CHECK), () -> java.util.concurrent.CompletableFuture.supplyAsync(() -> 1, pool)).join();
            }
        } finally {
            pool.shutdown();
        }
        return Profiler.stop();
    }

    /** The calls with no block: a strand under nothing, put on and taken off by hand, and an end with a key in each form. */
    static Run primitives() throws Exception {
        Profiler.start();
        Strand s = Profiler.strand(null);
        s.mount();
        if (Profiler.currentStrand() != s) throw new AssertionError("the strand mounted is not the current one");
        Profiler.enterCoarse(LEVEL.get(0));
        Thread.sleep(2);
        Profiler.exitCoarse(LEVEL.get(0), "by exit");
        s.unmount();
        if (Profiler.currentStrand() != null) throw new AssertionError("a strand is still mounted");
        s.open(LEVEL.get(1));
        Thread.sleep(2);
        s.close(LEVEL.get(1), "by close");
        var worker = new Thread(() -> {
            try (var plan = Profiler.coarse(PLAN)) {
                sink++;
            }
            Profiler.release();
        });
        worker.start();
        worker.join();
        return Profiler.stop();
    }

    /** The folder's report and its diff against itself with every argument given. */
    static String reportWithArguments(Run run, Path folder) {
        run.save(folder);
        Profile runs = Profile.load(folder);
        Filter filter = Filter.of("wall.time >= 1ns");
        Sort sort = Sort.by("wall.mean", "own.calls");
        return runs.render(false, View.BRIEF, Set.of(Lens.LATENCY), filter, sort, true)
            + Profile.diff(runs, runs, false, View.BRIEF, Set.of(Lens.LATENCY), filter, sort, true);
    }

    /** Saves {@code profile} into {@code folder} and renders the folder, alone and against itself. */
    static String report(Run profile, Path folder) {
        profile.save(folder);
        Profile runs = Profile.load(folder);
        return runs.render() + Profile.diff(runs, runs);
    }
}
