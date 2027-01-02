---
name: ticksnick
description: Measure where the time goes in a JVM program (Java, Kotlin) with the TickSnick profiler - label operations down to 50 ns, see their wall time, calls, parallel tasks and waiting, and compare two versions. Use when making JVM code faster, when asked about TickSnick, or when code uses com.ticksnick.
---

# TickSnick

A JVM profiler. It measures the operations you label, **ops**, and not methods. Needs Java 17. Everything is in `com.ticksnick`.
This page has facts only: how to call it, when a figure is false, what the report's words mean, what it cannot see. It is all you need: the
README and `docs/report.md`, which the report names, say the same at length, for people.

Gradle: `implementation("com.ticksnick:ticksnick:0.11.0")`.

## Two kinds of op

| | coarse | fine |
|---|---|---|
| how it is measured | every execution is timed | calls are counted, time is sampled once a millisecond |
| shortest op it measures well | about 2.5 us | about 50 ns |
| what the label costs | about 50 ns | under 2 ns |
| gives | wall time, percentiles, the tree of ops, forks | exact number of calls, mean cost of a call |
| limits | 64 ops, 16 levels | 256 ops, 7 levels |

Ops nest: coarse in coarse, fine in coarse, fine in fine. A coarse op inside a fine one does not appear under it.

## Calls

| | Java | Kotlin |
|---|---|---|
| register once, keep the handle | `static final int LOAD = Profiler.registerCoarse("load");` `static final int FIND = Profiler.registerFine("find");` | the same, with `val` |
| coarse op | `try (var c = Profiler.coarse(LOAD)) { ... }` | `op(LOAD) { ... }` |
| fine op | `try (var f = Profiler.fine(FIND)) { ... }` | `op(FIND) { ... }` |
| a loop of n ops too short for a label each | `try (var f = Profiler.fine(FIND, n)) { loop }` | `op(FIND, times = n) { loop }` |
| start and end in different methods | `Profiler.enterCoarse(LOAD)`, `Profiler.exitCoarse(LOAD)`; `enterFine`, `exitFine` | `enter(LOAD)`, `exit(LOAD)`; `enterFine`, `exitFine` |
| name the slowest executions | `Profiler.coarse(LOAD, key)` | `op(LOAD, key = { id }) { ... }` |

In Java both handles are `int`: a fine handle given to a coarse call is not noticed and gives false figures.

## Strands: work that is not one line on one thread

A **strand** is a logical thread: one line of work, one step after another. Every thread has one of its own, without a call, and the ops on it
nest. Where the lines of work are not the threads, make them with `strand()`. How many threads there are does not matter.

**No `strand()`:**

- **Plain code,** and a server where one thread does one request from start to end.
- **A background thread with its own queue,** a log writer say: a line of its own, which nobody waits for. Label what it does.
- **Virtual threads:** TickSnick follows them by itself.

**Work split into parts, and this thread does some of them.** A strand for each part, whoever does it. Made by the thread that is inside the op
that splits the work, before the part is handed out.

```
main:    split [part 1] [part 3] wait
worker:        [part 2]
```

```java
try (var f = Profiler.coarse(FRAME)) {
    for (Part p : parts) p.strand = Profiler.strand();       // all of them, also those this thread will do
    parts.forEach(queue::add);
    for (Part p; (p = queue.poll()) != null; ) run(p);       // this thread helps
    done.await();
}
void run(Part p) {                                           // on any thread
    try (var m = p.strand.mount(); var o = Profiler.coarse(PART)) { p.compute(); }
    done.countDown();                                        // after the part's op is closed
}
```

Tell that a part is done only after its op is closed: otherwise `FRAME` may end before its last part does.

Without a strand a part is nested in `FRAME` if this thread does it, and a root op if a worker does. One strand for a worker's whole life does
not do: it does not say which frame the worker helped.

**A request whose reply comes on another thread.** One strand for the whole request. `open` and `close` work from any thread; `mount` is for the
code that runs in between.

```
thread 1:  [send]
thread 2:          ....wait....  [handle the reply]
```

```java
var s = Profiler.strand();
s.open(REQUEST);
try (var m = s.mount()) { send(); }                          // ops in here are in REQUEST
s.open(REMOTE);                                              // waits on no thread
client.call().whenComplete((reply, error) -> {
    s.close(REMOTE);
    try (var m = s.mount()) { handle(reply); }
    s.close(REQUEST);
});
```

**Many jobs taking turns on one thread,** an event loop. A strand for each job, mounted for each of its turns.

```
loop:    [A][B][A][C][B]
job A:   [A]....[A]......
```

```java
job.strand = Profiler.strand(null);  job.strand.open(JOB);   // when it starts; null: under no op
try (var m = job.strand.mount()) { job.step(); }             // each turn
job.strand.close(JOB);                                       // when it ends
```

Coroutines are this case. The artifact `ticksnick-co`, with `TickSnick` in their context, makes their strands.

No fine op may be open on a thread when a strand is mounted on it or taken off it.

## A session, a profile, a diff

```java
Profiler.start();                                  // one session at a time
work();
Profiler.stop().save(Path.of("profiles", "a"));    // a new file in the folder, never overwrites
```

A folder of runs of the same code and load is a profile. Without a session a label still costs what the table says.

```
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli [options] render profiles/a
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli [options] diff profiles/a profiles/b
```

| option, before `render` or `diff` | |
|---|---|
| `--lens concurrency`, `parallelism`, `memory`, `latency` | more columns; repeat it for several |
| `--view full` | every column and every interval |
| `--filter "wall.time >= 10ms"`, `--filter "change(own.time) <= -5%"` | fewer rows; `wall` is the first table, `own` the second |
| `--sort own.calls` | another order; one for each table |
| `--wall-flat` | the first table without the tree, one row for each op |

The same from code: `Profile.load(folder).render()`, `Profile.diff(before, after)`. `Profiler.start` takes settings; in Kotlin
`Profiler.start(allocations = true)` counts allocated bytes, for the memory lens.

## When a figure is false or worth little

- **One run has no intervals, two have very wide ones.** From three on, each in a JVM of its own, they are of use.
- **A fine op under about 50 ns:** its time holds the label's own. Its number of calls is exact. The report names such ops.
- **An op with little time in all** is seen in few samples: 100 samples give +-20%.
- **The JIT** is in the figures if the session starts before the code is warm.
- **Labels slow the program.** The report warns when they may add more than 1% to the work inside them.
- **The sampler keeps one core busy** when there are 4 processors or more.
- **More threads that want to run than cores:** a thread that waits for a core looks like one that works, so times are too long. The `Cores` line
  gives the share of the time it was so, and a warning names the ops.
- **`FAILED`:** an op was closed in the wrong place. Such a run has no figures.

## The report

**`NESTED WALL TIME`,** the tree:

| row | |
|---|---|
| `op` | a coarse op, inside the op above it |
| `- op` | a fine op, a part of the time of the op above it |
| `> op` | a fork: it ran beside the op above, on another strand. Not a part of that op's time |
| `- unlabelled` | the op's own time on a thread, under no other label. A platform thread that only waits is here too |
| `- off thread` | the op waited on no thread, or its thread was in another strand: a part it did itself, or one of another op |
| `- paused` | the JVM had stopped every thread, mostly for GC |

**How long one execution takes is `Mean`,** from its start to its end, with its waiting. `Wall` is the op's part of the time that passed:
executions that ran at once share it, so `Wall` divided by `Executions` is less than `Mean`. `% parent` is its share of the op above. A fine op with
fine ops inside has its whole time; the rows inside it have no count there, see `Calls` in the other table.

**`OWN THREAD-TIME`,** one row for each op, wherever it ran: its time without the ops inside it, summed over threads. It includes waiting on a
thread, so it is not CPU time. `*` marks an op whose whole time is in the first table. `(no op)` is the time of known threads under no label.

| figure | |
|---|---|
| `6.34s` | the 95% interval is within 20% of it |
| `370..560ms` | the two ends of a wider interval |
| `?` | unknown: too few samples, or runs that differ too much |
| `<1%` | practically 0 |
| in a diff: `-40%`, `-8..-62%`, `=`, `?` | changed by this much; by something in this range; did not change; unknown |

| lens | |
|---|---|
| parallelism | `Running`, `Blocked`: threads inside the op, working or waiting for a lock, a task or a sleep. A thread that spins is `Running` |
| concurrency | `Concurrent`: how many executions were open at once under one execution of the op above, on average over the time when at least one was. Over the whole of the op above it is less: `Mean` x `Per parent` / the `Mean` of the op above. `Waiting`: the share of the op's time when nothing under it ran. `Wait efficiency`: under 100%, forks waited one after another |
| memory | `Paused`; `Allocated` with `allocations = true` |
| latency | `p50` to `Max`, the slowest executions by key |

## What it does not know

- **Code without a label.** Inside an op it is `- unlabelled`; a thread that never used a label is nowhere in the report.
- **Why an op is dear.** It gives the time, the calls and the waiting, not the reason.
- **What a change would save.** A share is where the time went. The work may move elsewhere, or take other work with it.
- **A blocking network call on a platform thread:** it counts as `Running`.
