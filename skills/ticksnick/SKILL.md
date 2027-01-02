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
| count without timing: how often a branch was taken | `try (var f = Profiler.fine(TAKEN)) { }`, for n at once `Profiler.fine(TAKEN, n)`; read `Calls` | `op(TAKEN) { }`, `op(TAKEN, times = n) { }` |
| start and end in different methods | `Profiler.enterCoarse(LOAD)`, `Profiler.exitCoarse(LOAD)`; `enterFine`, `exitFine` | `enter(LOAD)`, `exit(LOAD)`; `enterFine`, `exitFine` |
| name the slowest executions | `Profiler.coarse(LOAD, key)` | `op(LOAD, key = { id }) { ... }` |

`enterFine` and `exitFine` cost twice what the block does, and are for a start and an end in different methods. If the code inside declares a variable that is
needed after it, declare it before the block. For a coarse op both forms cost the same.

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

- `strand()` gives a `com.ticksnick.Strand`, started under the op open here; `strand(null)`, under none.
- A strand may be mounted over another one. The one below waits until it comes off, and then goes on.
- A strand may hold several ops, one after another: one strand for a thread's whole share of the parts is as good as one for each part.
- No fine op may be open on a thread when a strand is mounted on it or taken off it.

## A session, a profile, a diff

```java
Profiler.start();                                  // one session at a time
work();
Profiler.stop().save(Path.of("profiles", "a"));    // a new file in the folder, never overwrites
```

A folder of runs of the same code and load is a profile. Without a session a label still costs what the table says.

**`-Dticksnick=off` turns every call off,** labels, strands and the session: the JIT leaves them out of the compiled code, `start()` prints a line
that says so, and `save` writes nothing. So the labels can stay in the project: one build, with the flag to time the program itself, without it to
profile. It is read once, as the JVM starts.

```
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli [options] render profiles/a
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli [options] diff profiles/a profiles/b
```

| option, before `render` or `diff` | |
|---|---|
| `--lens parallelism`, `concurrency`, `latency`, `memory` | the columns for one more question, see Lenses; repeat it for several |
| `--view ai` | every lens at once, each fact by its name on the op's line, no tables to read; a diff of what moved only. What a row does not say is small or usual, by the rules on top of it |
| `--view full` | every column and every interval, in wide tables |
| `--filter "wall.time >= 10ms"`, `--filter "change(own.time) <= -5%"` | fewer rows; `wall` is the first table, `own` the second |
| `--sort own.calls` | another order; one for each table |
| `--wall-flat` | the first table without the tree, one row for each op |

The same from code: `Profile.load(folder).render()`, `Profile.diff(before, after)`. `Profiler.start` takes settings; in Kotlin
`Profiler.start(allocations = true)` counts allocated bytes, for the memory lens.

## When a figure is false or worth little

- **One run has no intervals, two have very wide ones.** From three on, each in a JVM of its own, they are of use.
- **A fine op under about 50 ns:** its time holds the label's own. Its number of calls is exact. The report names such ops if they have 1% of all thread-time or more.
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
| `> unlabelled` | a fork's work under no op of its own: between its mount and its op, say |
| `- unlabelled` | the op's own time on a thread, under no other label. A platform thread that only waits is here too |
| `- off thread` | the op waited on no thread, or its thread was in another strand: a part it did itself, or one of another op |
| `- paused` | the JVM had stopped every thread, mostly for GC |

**How long one execution takes is `Mean`,** from its start to its end, with its waiting. `Wall` is the op's part of the time that passed:
executions that ran at once share it, so `Wall` divided by `Executions` is less than `Mean`. `% parent` is its share of the op above. A fine op with
fine ops inside has its whole time; the rows inside it have no count there, see `Calls` in the other table.

**`OWN THREAD-TIME`,** one row for each op, wherever it ran: its time without the ops inside it, summed over threads. It includes waiting on a
thread, so it is not CPU time. `*` marks an op whose whole time is in the first table. `(no op)` is the time of known threads under no label;
``- after `task` `` under it is the part on threads whose last coarse op was `task`, until their next one: the code to look at is what follows `task`. Shown from 5% of all thread-time on.

| figure | |
|---|---|
| `6.34s` | the 95% interval is within 20% of it |
| `370..560ms` | the two ends of a wider interval |
| `?` | unknown: too few samples, or runs that differ too much |
| `<1%` | practically 0 |
| in a diff: `-40%`, `-8..-62%`, `=`, `?` | changed by this much; by something in this range; did not change; unknown |

**Lenses.** Without one, both tables show how long an op took, its share, how often it ran and what one execution cost. Each lens adds columns to both that
answer another question:

| lens | the question | columns |
|---|---|---|
| `parallelism` | did the threads work or wait, how many at once, and how was the work shared out | `Thread load`: threads in the op at once, `Running` + `Blocked`. `Running`: worked, spun in a loop, or were ready to run. `Blocked`: waited for a lock, a task or a sleep. `Fork work`: what threads worked in the parts of one execution, added up. `Busiest thread`: the most one of them did of it. `Peak threads`. In the second table `Running time` and `Blocked time`, the two parts of `Thread-time` |
| `concurrency` | what ran or waited at the same time, on a thread or not | `Concurrent`: executions open at once under one execution of the op above, over the time when at least one was. `Waiting`: the share of the op's time when nothing under it ran. `Wait efficiency`: under 100%, forks waited one after another. `Off thread` |
| `latency` | are all executions alike, or are a few slow | `p50`, `p90`, `p99`, `Max`, the slowest executions by key; for a fine op `Long calls`, over 1 ms |
| `memory` | what did it allocate, and how long did the JVM stop every thread | `Paused`; `Allocated`, `Per execution` with `allocations = true` |

- `Running` and `Blocked` are numbers of threads, not times: `Running` 1.93 of `Thread load` 1.93 worked all the time, 0.01 of 1.00 slept.
  The times are in OWN THREAD-TIME: `Running time` is close to the processor time of the op, its waits for a core included. `--sort own.runningTime` puts first
  what keeps the processors busy; an op whose threads slept is then at the end. GC and JIT are in no op, see the `Cores` line.
- `Fork work` and `Busiest thread` compare with `Mean` on the row. `?`: parts waited on no thread, or ended after the op.
- Over the whole of the op above, fewer executions are open at once than `Concurrent`: `Mean` x `Per parent` / the `Mean` of the op above.

**Where the time of an op that splits its work goes,** from its row in the parallelism lens, for one execution. Say `Mean` 21.3us, `Fork work` 49.7us,
`Busiest thread` 18.2us, and 4 threads:

| | | |
|---|---|---|
| the work, shared out evenly | `Fork work` / threads | 12.4us |
| lost to an uneven share | `Busiest thread` - that | 5.8us |
| handing out, waiting, the op's own work | `Mean` - `Busiest thread` | 3.1us |

The number of threads is from the code, TickSnick does not know it: those that may take a part of this op, this thread too if it does parts, and no more
than there are parts. A pool of 3 and this thread are 4; a pool of 8 with 2 parts is 2.

An op is never shorter than its longest part, however the work is shared: see `p90` to `Max` of the part in the latency lens.

**Work apart from spinning.** A thread that asks in a loop whether its work is there keeps a processor busy and is `Running`; without a label its time is in
`(no op)`. Give the loop an op of its own, and the sleep after it another one:

```java
try (var o = Profiler.coarse(WORKER_SPINS)) { while (round == last && spins-- > 0) Thread.onSpinWait(); }
try (var o = Profiler.coarse(WORKER_SLEEPS)) { while (round == last) LockSupport.park(this); }
```

In OWN THREAD-TIME the `Running time` of `worker spins` is then the processor time that did nothing, and the work's own rows are the rest. The op goes around the whole
wait, not around one turn of the loop. Where one call both asks for work and does it, close the op before the call that finds work, or the work is counted
as spinning. Many waits shorter than about 2.5 us read short.

## What it does not know

- **Code without a label.** Inside an op it is `- unlabelled`; a thread that never used a label is nowhere in the report.
- **Why an op is dear.** It gives the time, the calls and the waiting, not the reason.
- **What a change would save.** A share is where the time went. The work may move elsewhere, or take other work with it.
- **A blocking network call on a platform thread:** it counts as `Running`.
