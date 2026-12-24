<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo/ticksnick-logo-dark.svg">
  <img src="docs/logo/ticksnick-logo-light.svg" alt="TickSnick logo: a rabbit biting a tree trunk marked like a ruler" width="120">
</picture>

# TickSnick

A profiler for the JVM that measures ops you name, down to a few nanoseconds each, and says how
much each one costs and where its parent's time went.

You wrap the code you care about in a label. A labelled op can be a 100 ns hash lookup called
half a billion times, or a 30-second batch. TickSnick reports, per label:

- **its share of the time and its cost per call**, by sampling, not by timing each call. A label costs
  about 2 ns, so the cheapest ops can carry one.
- **for longer ops, every execution timed**: counts, percentiles, the slowest executions, and
  a tree of which op ran inside which, across threads.
- **how far to trust each number**: how much the runs differ, GC pauses, the CPU clock, threads that
  waited rather than ran.

Apache-2.0. Java 21 or later. Its only dependency is the Kotlin standard library.

```kotlin
dependencies { implementation("com.ticksnick:ticksnick:0.9.0") }
```

## Quick start

```kotlin
import com.ticksnick.Profiler
import com.ticksnick.Profile
import com.ticksnick.op
import java.nio.file.Path

// Once, at startup: register each op and keep the handle.
val BATCH = Profiler.registerCoarse("batch")   // long: every execution timed
val PARSE = Profiler.registerFine("parse")     // short: sampled

fun main() {
    Profiler.start()
    repeat(3) {
        op(BATCH) {
            for (line in input) op(PARSE) { parse(line) }
        }
    }
    Profiler.stop().save(Path.of("profiles", "baseline"))   // a new run in the folder

    println(Profile.load(Path.of("profiles", "baseline")).render())
}
```

After a change, save the next runs into a new folder, then compare the two folders:

```kotlin
val before = Profile.load(Path.of("profiles", "baseline"))
val after = Profile.load(Path.of("profiles", "presized"))
println(Profile.diff(before, after))
```

[docs/output.md](docs/output.md) explains every part of the report.

## Fine and coarse labels

There are two kinds of label, and you choose one when you register the op. Wrapping code looks
the same for both: `op(X) { ... }`.

**Fine** (`registerFine`) is for short ops, from about 50 ns up on a fast machine. Entering a fine label writes
its id to a slot of the current thread. A sampling thread reads every thread's slot once a
millisecond and counts what it finds. The share of samples is the share of time. Per call cost comes
from the time and an exact call count. No call is timed, so the label costs about as much as a field
write.

**Coarse** (`registerCoarse`) is for ops of a few microseconds or more: a request, a batch, a
phase of an algorithm. Each execution is timed at both ends, about 50 ns. You get exact counts,
percentiles and a tree of which op ran inside which. A coarse op also shows which fine
labels its own time went to, and how many times each was called per execution.

Below its floor a fine label is a visible part of what it measures. The report says so and names the
label. The floors are counted in bodies, a fixed piece of CPU work that TickSnick times once a second
during the run, so they follow the machine and its clock: a fine label needs 2 bodies, about 50 ns on a
fast machine, and a coarse one 100 bodies, about 2.5 us, a little more for each registered fine label and
with `Allocated`. Label the enclosing loop instead, and pass the number of ops inside:

```kotlin
op(LOOKUP, times = keys.size) { for (k in keys) table.find(k) }
```

### Families and keys

```kotlin
// One row per index, or per enum constant.
val LEVEL = Profiler.registerCoarse("level", arity = 6)
for (depth in 0..5) op(LEVEL[depth]) { expand(depth) }

val RESOLVE = Profiler.registerCoarse<Kind>("resolve")
op(RESOLVE[kind]) { resolve(root, kind) }

// Keep the slowest executions with a key, so the report can name them (with the Latency lens open).
op(REQUEST, key = { request.id }) { handle(request) }

// In the middle of a chain, with Kotlin's `let`: only the block is labelled.
list.let { xs -> op(FILTER) { xs.filter { it.valid } } }
    .let { xs -> op(SORT) { xs.sorted() } }
```

### Threads

A thread does work. Work that runs on another thread, or waits for a reply on none, gets a **strand** of its
own: one line of work, made where it starts, under the op the thread is inside. A thread's work goes to a
strand only while the strand is mounted on it, from `s.mount()` to `s.unmount()`; outside any strand it is
the thread's own. A task handed to a pool runs in its strand with `mount`:

```kotlin
op(BATCH) {
    roots.map { root ->
        val s = strand()                                   // under BATCH, made on this thread
        pool.submit(Callable { s.mount { op(RESOLVE) { resolve(root) } } })
    }.forEach { it.get() }
}
```

The op waits for its tasks inside its block. The first op a strand opens is a **fork** of the op the strand was
made under: it runs beside that op, not in it, so the report shows it under that op, marked `>`, with no
share of its time. A strand that opens no coarse op of its own has a row
for each fine op it ran, marked `>` too.

A strand is on one thread at a time, so each part of work in parallel needs a strand of its own. A thread that
mounts a strand made by `strand()` that another thread has takes it over: a reply's callback may run before the
block that sent the request has ended. The thread it left goes on in what it ran below the strand, and an op it
opens or closes in the strand while the other thread has it fails the run.

A request that waits for its reply marks its ops from any thread:

```kotlin
val request = strand()                   // under the op this thread is inside
request.open(QUERY)                      // the query is out; this thread goes on with its own work
client.send(query).whenComplete { rows, _ ->
    request.close(QUERY)                 // on whatever thread runs the callback
    request.mount { toJson(rows) }       // the ops inside toJson go to the request
}
```

`s.open` and `s.close` take coarse ops only. They mark a step of the strand from any thread and put it on no
thread, so the calling thread goes on with its own work; a thread that has the strand mounted, and waits there
for the reply, is in the op until the close. `s.mount { }` mounts the strand for the block, for code with
ops inside it: without it, the ops in `toJson` would go to the callback thread's own work. `s.op(QUERY) { }`
is `op(QUERY) { }` inside `s.mount { }`. `s.opAsync(QUERY) { client.send(query) }` is the open, the call and
the close when the reply comes, and returns a future that completes after the close; the work in the callbacks
is not in the op, so a callback mounts the strand for it.
`strand()` reads the op the calling thread is inside, so call it there; `strand(parent)` takes a parent
from `currentExecution()` read elsewhere, and `strand(null)` places the strand under nothing.

A bare `op`, `enter` or `exit` acts on the line of work on the thread now: the strand mounted there, or the
thread's own work. `currentStrand()` is the strand mounted, or null. It reads this thread only, so it does not
follow a strand to another thread: code that hands work over reads it before the hand-over and carries the strand
into the callback. Every op follows one rule: **an op closes as the last one open in
its own line of work**. An op closed anywhere else fails the run, and one left open at `stop()` is named there.

**Coroutines:** add the module `com.ticksnick:ticksnick-co`, in the same version, and put `TickSnick` in the
scope's context. Each coroutine started in that scope is then a strand of its own, and an op may hold suspend calls:

```kotlin
import com.ticksnick.co.TickSnick

runBlocking(Dispatchers.Default + TickSnick) {
    op(BATCH) {
        urls.map { url -> launch { op(FETCH) { client.get(url) } } }.joinAll()   // each FETCH a fork of BATCH
    }
}
```

While a coroutine is suspended its op waits on no thread, and the report shows that time as `- off thread`.
Without `TickSnick` in the context, keep suspend calls out of `op { }`. Keep them out of `mount { }` always: its
block begins and ends on one thread.

A thread's slot is freed when the thread ends. `Profiler.release()` frees it at once.

A fine op stays in one strand: no other strand may come onto its thread while it is open, by `mount`, and
the run fails if one does.

### A boundary that is not a block

Where an op starts in one place and ends in another - a library's "before" and "after" callbacks, or two
methods of your own - `enter` and `exit` mark a coarse op, and `enterFine` and `exitFine` a fine one:

```kotlin
override fun ruleAttempted(event: RuleAttemptedEvent) {
    if (event.isBefore) enterFine(RULE) else exitFine(RULE)
}

Profiler.expectBalanced()   // where no label should be open
```

**`enterFine` and `exitFine` are not for normal use.** They keep a stack per thread, look the thread up twice
and check the close, so they cost about three times `op(RULE) { }`: nothing beside a library's callback, which
costs more itself, but a fine op that is one block takes `op { }`.

`enter` and `exit` have no `finally`, nor have `enterFine` and `exitFine`, so an exception between them leaves
the label set. TickSnick finds such a leak when a label around it closes, at an `exit` that names another label,
at the end of a `unmount()` for a fine label, and at `expectBalanced()`. It stops
the session there: every sample after it would be charged to the wrong op. An `exit` with nothing open
is ignored, as a library's "after" callback without its "before" is harmless; but when its label is
still open in another thread at `stop()`, it was entered in one thread and exited in another, and the run
fails: across threads, `open` and `close` it on a strand. The run has failed: its report says why and shows no figures, and a profile
leaves it out. TickSnick never reports figures it knows are false, so there is no switch to profile
anyway. A label still open at `stop()` is a warning instead. Where the labels are in code you cannot
fix, label one level up, where a `finally` fits.

### Settings

`Profiler.start()` takes:

- `tickMillis` (1.0): the time between ticks, a tick being one wake-up of the sampler. Sampling every
  thread takes a few microseconds, so it is set by how many threads there are, not by the resolution
  you want.
- `wait` (`SPIN` with 4 or more processors, `PARK` below): how the sampler waits between samples.
  `SPIN` takes a core and keeps the tick exact. `PARK` and `SLEEP` leave the core free, and the tick
  grows longer and less regular. The `Setup` line names the one that ran, and the `Sampling` line
  says what it cost.
- `jitter` (0.5): each tick moves at random by up to this fraction of a tick either way, so sampling
  does not fall in step with a loop in the program. Each tick moves on its own, so the ticks keep to
  `tickMillis` apart on average over any stretch, and a sample counts the time its tick actually
  stood for, so no figure depends on where the ticks fell.
- `sampleState` (true): record whether each sampled thread was running or blocked, for `Running` and
  `Blocked` in the Parallelism lens.
- `allocations` (false): count the bytes allocated under each coarse op, for the report's `Allocated`
  columns (the Memory lens, `--lens memory`). It adds about 30 ns to each coarse execution. It needs a JVM
  that reports them, as HotSpot and OpenJ9 do; on one that does not, the session runs without and the report
  says so. Work on a virtual thread is not counted: the rows it ran under, and every row above them, read `?`,
  and a warning says so.
- `tags` (none): what the run cannot say by itself, see [Tags and setup](#tags-and-setup).

### From Java

The same jar. In Java a handle is an `int`, and a block is a try-with-resources:

```java
static final int BATCH = Profiler.registerCoarse("batch");
static final int PARSE = Profiler.registerFine("parse");

Profiler.start();
try (var b = Profiler.coarse(BATCH)) {
    for (var line : input) try (var p = Profiler.fine(PARSE)) { parse(line); }
}
Profiler.stop().save(Path.of("profiles", "baseline"));
System.out.println(Profile.load(Path.of("profiles", "baseline")).render());
// The full view, and the brief one with a lens open:
System.out.println(Profile.load(Path.of("profiles", "baseline")).render(false, View.FULL));
System.out.println(Profile.diff(before, after, false, View.BRIEF, Set.of(Lens.LATENCY)));
```

- A fine and a coarse handle are both `int`, so Java cannot tell them apart. The calls name the
  kind instead: `fine` and `coarse`, `enterFine`/`exitFine` and `enterCoarse`/`exitCoarse`. Passing
  one kind to the other's call compiles and reports the wrong op, or throws, for a fine handle
  past the coarse ones.
- A fine scope is made for each call, and the JIT removes it where the `try` is compiled, so a hot block
  allocates nothing. Open every scope in a `try`: a scope never closed leaves its op set, and TickSnick does not
  find it. A coarse scope is one per op, made at startup; a coarse execution is an object of its own.
- Strands: `Strand s = Profiler.strand();` (`com.ticksnick.Strand`), then `s.open(QUERY)` and
  `s.close(QUERY)` from any thread, and `try (var m = s.mount()) { parse(); }` to mount it on a thread:
  closing `m` is `s.unmount()`. `Profiler.currentStrand()` is the strand mounted on this thread, or null,
  and `Profiler.currentExecution()` the execution the thread is inside.
- Keys: `s.close(QUERY, request.id)`, or `Profiler.exitCoarse(QUERY, key)`, keeps the key of a slow execution.
- `Profiler.fine(LOOKUP, keys.size())` is `op(LOOKUP, times = keys.size) { }`.
- Families: `LEVEL.get(depth)`, and `Profiler.registerCoarse("resolve", Kind.class)` for an enum.
- Settings by position, from the left: `Profiler.start(1.0, WaitStrategy.PARK)`.
- Tags with `Profiler.tag("warmups", 2)` after `start`.
- `enterFine` and `exitFine` are for a start and an end in two places, as in Kotlin, and not for normal use;
  a block takes `fine`.

## Runs and profiles

A **profile** is how a program behaves: same code, same workload, same setup. A **run** is one
measurement of it, what one session leaves behind. One JVM differs from the next: the CPU clock, the
JIT and the heap layout all vary, and one run cannot say how much. So a profile is built from several
runs, and on disk it is a folder of them.

- `Profiler.stop()` returns the run. `save(folder)` writes it as a new `.tsr` file in the folder,
  named by the time. A save never overwrites another run.
- **A folder holds one profile.** Save a run that differs in code, workload or setup to a new folder.
  If a run should not count, move it out of the folder. Each run should come from its own JVM.
- `Profile.load(folder).render()` reports the profile: each figure is the mean of the runs, with its
  95% interval.
- `Profile.diff(before, after)` compares two profiles and judges each change on its 95% interval.
  Which of code, workload or setup differs between the two is the question it answers.

**A report is brief by default**: its tables show the basis - each op's time, its share, how many
times it ran and the price of one; a certain figure is written without its interval, and a diff is one
line a row; each table names what it leaves out. The rest are lenses, each a kind of problem, opened one
by one:

- **Concurrency** - how many executions ran at once, and how much of an op's time something under it ran
  or everything only waited: for a reply, a free thread or a lock. For work that waits.
- **Parallelism** - how many threads were inside an op, running or blocked. For work spread over threads.
- **Memory** - what an op allocated, and the collector's pauses charged to it.
- **Latency** - the percentiles, the slowest execution, and the keys of the slowest.

`render(lenses = setOf(Lens.LATENCY))` opens one, the same on `diff`, the CLI's `--lens latency`. `render(view = View.FULL)` and `diff(before, after, view = View.FULL)` show every lens
with every interval; the CLI takes `--view full`. [docs/output.md](docs/output.md), "Two views".

**A report shows every op you labelled.** For fewer rows, give it a filter: `render(filter =
Filter.of("wall >= 100ms"))`, `diff(before, after, filter = Filter.of("change(wall) <= -5%"))`, the CLI's
`--filter "wall >= 100ms"`. A row is shown when it may pass - either end of its interval, either side of a diff -
and every row left out is named under its parent op. [docs/output.md](docs/output.md), "Filtering the rows".

Reports are ASCII. `render(unicode = true)` and `diff(before, after, unicode = true)` print `±`, `µs`,
`→`, `—`, `…` and `×` instead, for output that is read as Unicode; the CLI takes `--unicode`. On Windows,
output through a pipe (Gradle, a script) is written in the platform's charset unless the JVM has
`-Dstdout.encoding=UTF-8`.

A single run renders as a report of its own. It warns that its figures have no interval: one run cannot say
how sure any of them is. Save at least 3 runs to tell.

## What it costs

On a fast current machine, where a body (TickSnick's unit of CPU work) takes about 25 ns:

- **The sampler takes a core.** With 4 or more processors it spins between samples, so one core is
  busy for the whole session. A program that leaves a core free loses nothing to it; one that uses
  every core loses that core. `wait = PARK` frees it and samples less exactly.
- **A tick holds every thread TickSnick samples.** The sampler reads each thread in about 620 ns a tick
  (measured with 8), and its work must end within the tick, 1 ms at the default: a tick due before
  the work ends runs when it ends, and counts the time it stood for. At the ceiling of 1,024 threads that is about 0.64 ms. Strands waiting off
  thread add to it: 21 million of them (10^6 requests with 20 statements each) took 240-290 us a tick.
  Past the tick the tick slips: the `Sampling` line names the tick achieved, and nothing warns yet.
- **A fine label:** about 1 ns a call on its own, about 1.5 ns from Java's `try`, at most 2.5 ns by design. In
  real code it depends on the code around it: beside other work it is often hidden altogether, behind a wrapper a
  few ns. A batch label, `op(X, times = n)`, costs one call for its n. `enterFine` and `exitFine`, for a start and
  an end in two places, cost about 3 ns, and are held to no budget.
- **A coarse label:** about 45-55 ns an execution, at most 100 ns, and 64 bytes for the execution, which
  `Allocated` leaves out. Most of it is two `System.nanoTime()` calls, so it costs more where
  `nanoTime` is slow, as on some VMs.
  `Allocated` adds about 30 ns, and each registered fine label about 0.5 ns.
- **A strand:** `strand()` makes one object, and `s.mount { }` costs about 10 ns. An op opened with
  `s.open` and closed with `s.close` costs about 65 ns, about 20 ns more than in `op { }`.
- **A coroutine:** with `TickSnick` in its context, about 20 ns more for each suspension and resume, about 40 ns with a
  coarse op open; about 60 ns more to launch one, and about 110 bytes while it waits.
- **In the background:** a body timed once a second, under 0.1% of a core; the CPU clock read from the
  OS once a second, on Windows by a `typeperf` process; and a few ms at `stop()`.
- **On your program** the cost is per label entered, not per second of work: a fine label on a 50 ns
  op is about 5% of it. The report warns where a label is under its floor, and when the hooks
  may add more than 1% to the work inside labels, with the most they can add to the wall time.

## Tags and setup

A run reads its own setup at `start`: the Java version, the JVM, the OS, the CPU, the processors, the
heap, the collector and the JVM flags that change how it runs: heap, thread stacks, collector,
processors, memory pages and compiler, and no others, so no path or secret. It cannot see what the program did before `start`,
or which workload it was given. Tags say that:

```kotlin
Profiler.start(tags = mapOf("warmups" to 2, "batches" to 3, "roots" to "org.apache.*"))
Profiler.tag("threads", pool.size)   // known later, or from Java
```

A report prints both under its warnings. TickSnick warns but does not refuse: when the runs of a
folder differ in a tag or in the setup, the report lists the values, `warmups: 1, 2; batches: 3..10`,
and one warning names them. A diff shows what differs between its two profiles, and warns only
when one of them is mixed. Tags and setup are saved in the `.tsr` file, so nothing secret belongs in a
tag.

The same from the command line, with the jar and the Kotlin standard library on the classpath:

```
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli render profiles/baseline
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli diff profiles/baseline profiles/presized
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli --lens latency render profiles/baseline
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli --view full render profiles/baseline
```

In a clone of this repository: `./gradlew cli --args="render profiles/baseline"`. Before the verb,
`--unicode`, `--view brief|full` and `--lens concurrency|parallelism|memory|latency`, once for each lens, in
any order.

## What it does not do

- **It sees only what you label.** Time outside every label shows as `(no op)`, with no
  breakdown. Use a stack profiler first to find where to put labels.
- **A share is not a saving.** An op that takes 40% of the time can be worth far more than
  40% if removing it would also remove work it causes elsewhere. It can also be worth less, if the
  work moves somewhere else.
- **It follows coroutines only with `TickSnick` in their scope's context** (see Threads). Without it, a suspend call
  inside `op { }` that resumes on another thread fails the run; resumed on the same thread, after other coroutines
  ran there, their time can go to the wrong op unnoticed.
- **A virtual thread is followed as a thread of its own**, with a slot of its own, which costs memory when
  there are many.
- Up to 256 fine and 64 coarse ops, and up to 1024 threads at once. A thread past that is not sampled, and the
  report says so; a request it sets down to wait still counts.
- The CPU clock is recorded on Windows and Linux. On macOS it needs root, so the report says it was
  not measured.
- **GraalVM Native Image is not supported.** It compiles the program ahead of time, and much of the
  JVM's management interface, which TickSnick reads its checks from, is missing or limited there.
  GraalVM in its usual JIT mode is HotSpot.

## API

A few functions of the API cannot be written with each other: they are the primitives. Every other form is
written with them, for convenience. All of them are in `com.ticksnick`, and each is one function: an optional
argument is a default, never a second function.

### Primitives

| primitive | what it does |
|---|---|
| `strand(parent = currentExecution())` | makes a strand under an execution, or under nothing |
| `currentStrand()` | the strand mounted on this thread, or null |
| `currentExecution()` | the execution this thread is inside |
| `s.mount()`, `s.unmount()` | mount strand `s` on this thread, and take it off: the work between goes to `s` |
| `s.open(X)`, `s.close(X, key = null)`, `X` coarse | open and close `X` in strand `s` from any thread, putting `s` on none; `key` as in `exit` |
| `enter(X)`, `X` coarse | opens the coarse op `X` in the line of work on this thread |
| `exit(X, key = null)`, `X` coarse | closes it; keeps `key` if the execution is among the slowest, for the report to name |
| `enterFine(X, times = 1)`, `exitFine(X)` | open and close the fine op `X` on this thread, counted `times` times: for a start and an end in two places, not for normal use |

### Convenient forms

Each is defined by a spelling in primitives, and records what that spelling records; it is only written
shorter, for speed:

| form | defined as |
|---|---|
| `op(X, key = { null }) { body }`, `X` coarse | `enter(X); try { body } finally { exit(X, key()) }`; `key` is read only for the slowest |
| `op(X, times = 1) { body }`, `X` fine | `enterFine(X, times); try { body } finally { exitFine(X) }` |
| `s.mount { body }` | `s.mount(); try { body } finally { s.unmount() }` |
| `s.op(X) { body }` | `s.mount { op(X) { body } }` |
| `s.opAsync(X) { call }`, `X` coarse | `s.open(X); val reply = try { call } catch (e: Throwable) { s.close(X); throw e }; reply.whenComplete { _, _ -> s.close(X) }` |

A block is stricter than its definition in two cases: an `exit(X)` inside `op(X) { }`, or an `exitFine(X)` for a
fine `X`, fails the run, where the definition would close `X` early; and a mount that is refused leaves `s.mount { }` with nothing
to unmount, where the definition would unmount.

Registering ops, `start` and `stop` are in `Profiler`, which also carries the Java form of every top-level call
above; a strand's own calls are members of `Strand`.

## Words

The words the report and the API use, each with one meaning. Every column is explained in
[docs/output.md](docs/output.md).

**Runs**
- **profile** - how a program behaves: same code, same workload, same setup. On disk, one folder of
  runs; the report averages them.
- **run** - one measurement of a profile, from `start()` to `stop()`, saved as one `.tsr` file. Each
  run needs its own JVM.
- **diff** - two profiles compared: each figure before and after, and the change.
- **tag** - a name and a value you set on a run, `warmups: 2`, for what TickSnick cannot see.

**Ops**
- **op** - something your program does that you labelled. A **label** is its name in the code.
- **coarse op** - an op timed at each execution, from its start to its end: a request, a query.
- **fine op** - an op whose calls are counted and whose time is sampled: a lookup, a check.
- **execution** - one time a coarse op runs. It has a time of its own.
- **call** - one time a fine op runs. It is counted and has no time of its own.
- **parent op** - of an op, the op it ran in directly.
- **child op** - of an op, an op that ran in it directly.
- **root op** - an op with no parent op and no origin.
- **fork** - the first op of a strand made under another op: it runs beside that op, its **origin**, not
  in it. The wall table shows it under its origin, marked `>`, with no
  `% parent`.
- **strand** - a line of work that is not a thread's own: made by `strand()` for a request or a task, on a
  thread while mounted there, and on none while it waits.
- **line of work** - a strand, or a thread's work outside any strand. An op nests, and closes, in its line
  of work.
- **off thread** - a strand on no thread with an op open: a request waiting for its reply, or for a free
  thread.
- **primitive** - a function of the API that no other can be written with. Every
  other form is a **convenient form**: defined by a spelling in primitives, and written shorter. See [API](#api).

**Time**
- **wall time** - time as a clock on the wall measures it.
- **active time** - wall time less the pauses.
- **own time** - an op's time outside its child ops, on its own line of work. Its forks take none of it.
- **thread-time** - time summed over threads, from samples. It is not CPU time.
- **tick** - one wake-up of the sampler, and the time between two of them: 1 ms by default.

**Figures**
- **figure** - a value the report prints: `5.49s`, `100%`, `5,262`. Over several runs, it is their mean.
- **interval** - a figure's 95% interval: where its true value lies, 95% sure. It comes from how much
  the runs differ, so a single run has none.
- **change** - in a diff, a figure after against before: `-24%` for a time, `+5.3pp` for a share.
- **certain, loose, unknown** - how sure a figure is, by the width of its interval against the figure:
  up to 20% it is certain and written plain, `6.34s`; up to 100% it is loose and written as its range,
  `370..560ms`; past that it is unknown, `?`.
- **small** - a figure all of which is under 1% of the whole it is a part of. It is practically 0, however well it is
  known, and is written as its limit: `<1%`, `<0.01`, `<13ms`.

**The report**
- **view** - what a report shows: **brief**, the default, shows the basis and the lenses you open;
  **full** shows everything.
- **basis** - what every view shows: time, share, how many times, the cost of one.
- **lens** - a group of columns you open when it is the problem: Concurrency, Parallelism, Memory, Latency.
- **filter** - which rows a report shows, by conditions you give, `wall >= 100ms`. Without one, every op is shown.
- **wall table** - `NESTED WALL TIME`: the tree of ops, in wall time.
- **own table** - `OWN THREAD-TIME`: each op's own time, in thread-time.
- **warning** - how to read a result: a figure that may be off, a limit on the whole run, a label in
  the wrong place.
- **failure** - a run whose numbers are not a result. The report opens with a banner that says so.

## Contribution

Pull requests are not accepted. Bug reports and ideas are welcome in Issues.

## Licence

Apache License 2.0. See [LICENSE](LICENSE).
