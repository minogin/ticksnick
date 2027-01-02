<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/logo/ticksnick-logo-dark.svg">
  <img src="docs/logo/ticksnick-logo-light.svg" alt="TickSnick logo: a rabbit biting a tree trunk marked like a ruler" width="120">
</picture>

# TickSnick

> **Are you an AI agent?** Read [skills/ticksnick/SKILL.md](skills/ticksnick/SKILL.md) instead: it is short and has all you need. This
> README is for people.

**Make your JVM application fast.** TickSnick is a profiler that shows which of your operations takes the time, and why.

> I had an in-memory graph: operations of tens of nanoseconds, run millions of times, inside coroutines. My profiler
> could not tell me which of them made it slow. So I wrote TickSnick.

## Why TickSnick

- **Your operations, not methods.** You see `parse` or `load user`, the names you gave, not `HashMap.get`.
- **Nanosecond operations, every call counted.** An operation can be as short as 50 ns. The count is exact, and marking
  a call costs under 2 ns.
- **Concurrency.** You see what ran in parallel, what waited, and for which operation: with threads, virtual threads,
  callbacks or coroutines.
- **Figures you can act on.** Compare two versions, and TickSnick says whether the change is real or just noise. If
  TickSnick finds that a mistake in the labels made the figures false, the run fails instead of showing them.

## How you use it

An **op** is an operation in your program that you gave a label.

1. Label the big steps of your program.
2. Run it and read the report: which step takes the time, and is it working or waiting?
3. Label inside the heavy step. Repeat until you see what to fix.
4. Fix it, run again and compare: did it get faster?

**What a report can tell you:**

| you see | so you |
|---|---|
| a cheap op called 5 million times | call it less often |
| an op that is slow every time | look inside it, with more labels |
| an op that is fast, but sometimes very slow | look at those few executions |
| threads that wait for a lock | hold the lock for a shorter time |
| requests that wait one after the other | send them together |
| long pauses for garbage collection | allocate less |

How to find each of these is in [Making your application fast](#making-your-application-fast).

**What if I can't change the code?** Then you can't make it faster either. But if it's a library you call, you can
change how you use it: put the label around your call, or in the callbacks the library offers.

## How it works

- **Short operations are counted and sampled.** The label counts the call and notes what the thread is doing. A separate
  thread looks at all of them once per millisecond. With 4 or more processors, it keeps one of them busy while you
  profile.
- **Long operations, from about 2.5 µs, are timed one by one,** so you also see percentiles and the slowest ones.
- **An operation belongs to a line of work, not to a thread.** A request can wait, or move to another thread, and its time
  still goes to the right place. TickSnick follows virtual threads by itself, and coroutines with `ticksnick-co`. Other
  such work you mark.

## Contents

- [Installation](#installation) and [Quick start](#quick-start)
- [Labels](#labels): coarse or fine, ops inside ops, families, naming the slowest executions
- [The report](#the-report): the two tables, warnings, lenses, filtering, sorting
- [Parallelism](#parallelism): many threads, tasks in a pool
- [Concurrency](#concurrency): strands, async calls, virtual threads, coroutines
- [Runs and comparison](#runs-and-comparison): in short, why several runs, a good measurement, saving runs, comparing
  two versions
- [Making your application fast](#making-your-application-fast): what to look for, one round from start to end
- [Good to know](#good-to-know): what it costs, what it does not do
- [Reference](#reference): settings, Java, command line, API, words

## Installation

TickSnick is one library for Kotlin and Java, on Maven Central. It needs Java 17 or later; versions up to 0.10.0 need
Java 21. The Kotlin standard library comes with it automatically, so a Java project needs nothing else from Kotlin.

**Gradle**
```kotlin
implementation("com.ticksnick:ticksnick:0.11.0")
```

**Maven**
```xml
<dependency>
    <groupId>com.ticksnick</groupId>
    <artifactId>ticksnick</artifactId>
    <version>0.11.0</version>
</dependency>
```

Java has its own form of every call: see [From Java](#from-java).

### Kotlin coroutines

If your code uses coroutines, take `ticksnick-co` instead: it brings `ticksnick` with it. It needs kotlinx-coroutines
1.7.0 or later.

**Gradle**
```kotlin
implementation("com.ticksnick:ticksnick-co:0.11.0")
```

## Quick start

A long operation is called **coarse**, a short one **fine**. Here one coarse `batch` parses the lines of a text, and
each line is a fine `parse`. `lines` and `parse` stand for your own data and your own code.

**Kotlin**
```kotlin
import com.ticksnick.Profile
import com.ticksnick.Profiler
import com.ticksnick.op
import java.nio.file.Path

// Once, at startup: register each op and keep the handle.
val BATCH = Profiler.registerCoarse("batch")   // long: every execution timed
val PARSE = Profiler.registerFine("parse")     // short: counted and sampled

fun main() {
    Profiler.start()                              // start measuring
    op(BATCH) {                                   // the whole batch is one coarse op
        for (line in lines) {
            op(PARSE) {                           // each line is one call of the fine op
                parse(line)
            }
        }
    }
    val run = Profiler.stop()                     // stop measuring
    run.save(Path.of("profiles", "baseline"))     // write the run to a new file in this folder

    // Read the folder and print the report.
    println(Profile.load(Path.of("profiles", "baseline")).render())
}
```

**Java**
```java
import com.ticksnick.Profile;
import com.ticksnick.Profiler;
import java.nio.file.Path;

// Once, at startup: register each op and keep the handle.
static final int BATCH = Profiler.registerCoarse("batch");   // long: every execution timed
static final int PARSE = Profiler.registerFine("parse");     // short: counted and sampled

public static void main(String[] args) {
    Profiler.start();                                 // start measuring
    try (var b = Profiler.coarse(BATCH)) {            // the whole batch is one coarse op
        for (var line : lines) {
            try (var p = Profiler.fine(PARSE)) {      // each line is one call of the fine op
                parse(line);
            }
        }
    }
    var run = Profiler.stop();                        // stop measuring
    run.save(Path.of("profiles", "baseline"));        // write the run to a new file in this folder

    // Read the folder and print the report.
    System.out.println(Profile.load(Path.of("profiles", "baseline")).render());
}
```

The heart of the report, for 5 million lines:

```text
-------------------------------+--------+----------+-------------------------+-------
NESTED WALL TIME               |  Time  |  Share   |          Work           |  Cost
Op                             | Wall v | % parent | Executions   Per parent |   Mean
-------------------------------+--------+----------+-------------------------+-------
batch                          |  702ms |          |          1              |  702ms
  - parse                      |  403ms |      57% |  5,000,000    5,000,000 | 80.6ns
  - unlabelled                 |  293ms |      42% |                         |
  - paused                     | <7.1ms |      <1% |                         |
-------------------------------+--------+----------+-------------------------+-------
```

- `parse` takes 57% of the batch: 5 million calls, 80.6 ns each.
- `unlabelled` is the batch's own time outside `parse`. Here it is the loop that splits the text into lines, and it
  takes 42%: worth a label too.
- `paused` is the time garbage collection stopped the program.

This is only a first look. For figures you can trust, let the program warm up and run longer, see [A good
measurement](#a-good-measurement).

This is also only one run, and the next one may be faster or slower. Make at least three, each in a JVM of its own,
saved into the same folder: each figure is then their mean, and the report shows how far to trust it.

After a change, save the next runs into a new folder, then compare the two folders:

**Kotlin**
```kotlin
val before = Profile.load(Path.of("profiles", "baseline"))
val after = Profile.load(Path.of("profiles", "faster-parser"))
println(Profile.diff(before, after))
```

**Java**
```java
var before = Profile.load(Path.of("profiles", "baseline"));
var after = Profile.load(Path.of("profiles", "faster-parser"));
System.out.println(Profile.diff(before, after));
```

[docs/report.md](docs/report.md) explains every part of the report.

## Labels

From here on, the examples leave out what the quick start already showed: the imports, all from `com.ticksnick`, and how
an op is registered. An op is coarse unless the text says that it is fine.

### Fine or coarse?

Start with coarse labels on the big steps. Then put fine labels on the short ops inside the heavy ones. You choose the
kind when you register the op, `registerCoarse` or `registerFine`. Wrapping code looks the same for both: `op(X) { ...
}`. The block returns its value, so you can write `val user = op(LOAD_USER) { loadUser(id) }`.

| | coarse | fine |
|---|---|---|
| for | a request, a batch, a phase of an algorithm | a lookup, a check, parsing a line |
| recommended length | from about 2.5 µs * | from about 50 ns * |
| how it is measured | each execution is timed | calls are counted, time is sampled |
| what you get | percentiles, the slowest executions, which ops ran inside | the number of calls, the cost of one |
| what a label costs | about 50 ns | under 2 ns |

\* On a recent CPU with turbo on. With turbo off, the same one needs about 125 ns and 6 µs. You do not have to work this
out: TickSnick measures how fast your CPU is during the run, and warns you about ops that are too short for it. See [The
recommended limits](docs/report.md#the-recommended-limits).

If an op is shorter than that, its label is a visible part of its time. The report then names the op and the limit on
your machine. Label the loop around it instead, and say how many ops it holds:

**Kotlin**
```kotlin
// One label around the whole loop. It counts as keys.size lookups.
op(LOOKUP, times = keys.size) {
    for (key in keys) {
        table.find(key)
    }
}
```

**Java**
```java
// One label around the whole loop. It counts as keys.size() lookups.
try (var l = Profiler.fine(LOOKUP, keys.size())) {
    for (var key : keys) {
        table.find(key);
    }
}
```

### Ops inside ops

Ops can be nested. An op that runs inside another one is its **child op**, and the report shows the tree:

```text
request
  load user
  render
    - template
```

- The time of a child op is part of its parent's time. So `% parent` says which part of `request` went to `render`.
- What is left is the parent's own time, most of it in the row `- unlabelled`.
- The same op can run inside different parents. It then has a row under each of them.
- A fine op, marked `-`, can have other fine ops inside it. Its row is then its whole time, with a row for each of them
  under it. So a step that is too short to be coarse still shows its total:

  ```text
  - handle message
    - parse
    - look up
    - unlabelled
  ```

  The calls of `handle message` are counted. Those of `parse` and `look up` are not split by the fine op around them: their
  number is in the own table. Fine ops are followed 7 deep.
- Do not put a coarse op inside a fine one: it does not appear under it, and its time goes to the fine op too.
- The tree is followed 16 levels deep.

An op that runs beside another one, as a task on another thread, is not its child but its **fork**: see [Child ops and
forks](#child-ops-and-forks).

### Families of labels

Sometimes one op has several kinds, and you want a row for each: one per HTTP method, or one per database shard.
Register a family, and pick the member by an enum constant or a number.

**Kotlin**
```kotlin
// By an enum: the rows are request[GET], request[POST] and so on.
enum class Method { GET, POST, DELETE }
val REQUEST = Profiler.registerCoarse<Method>("request")

op(REQUEST[request.method]) {
    handle(request)
}

// By a number: the rows are shard[0] to shard[3].
val SHARD = Profiler.registerCoarse("shard", arity = 4)

op(SHARD[shardNumber]) {
    queryShard(shardNumber)
}
```

**Java**
```java
// By an enum: the rows are request[GET], request[POST] and so on.
enum Method { GET, POST, DELETE }
static final CoarseEnumOps<Method> REQUEST = Profiler.registerCoarse("request", Method.class);

try (var r = Profiler.coarse(REQUEST.get(request.method()))) {
    handle(request);
}

// By a number: the rows are shard[0] to shard[3].
static final CoarseOps SHARD = Profiler.registerCoarse("shard", 4);

try (var s = Profiler.coarse(SHARD.get(shardNumber))) {
    queryShard(shardNumber);
}
```

### Naming the slowest executions

An op can be fast on average and still have a few very slow executions. Give it a key, such as the request's id, and the
report names the slowest ones, so you know which requests to look at. They are shown with the Latency lens open: a
[lens](#lenses) is a group of columns that the report shows only when you ask for it, here with `render(lenses =
setOf(Lens.LATENCY))`.

**Kotlin**
```kotlin
val REQUEST = Profiler.registerCoarse("request")

// The key is any object that tells this request from the others. The report prints it as text.
op(REQUEST, key = { request.id }) {
    handle(request)
}
```

**Java**
```java
static final int REQUEST = Profiler.registerCoarse("request");

// The key is any object that tells this request from the others. The report prints it as text.
try (var r = Profiler.coarse(REQUEST, request.id())) {
    handle(request);
}
```

A member of a family takes a key in the same way: `op(REQUEST[request.method], key = { request.id })`.

### An op that starts and ends in different places

Where an op starts in one place and ends in another - a library's "before" and "after" callbacks, or two methods of your
own - `enter` and `exit` mark a coarse op, and `enterFine` and `exitFine` a fine one:

**Kotlin**
```kotlin
// A database library calls these two methods before and after each query.
override fun beforeQuery() {
    enter(QUERY)
}

override fun afterQuery() {
    exit(QUERY)
}

// Between two requests, where this thread should have no op open: fails the run if it has.
Profiler.expectBalanced()
```

**Java**
```java
// A database library calls these two methods before and after each query.
@Override
public void beforeQuery() {
    Profiler.enterCoarse(QUERY);
}

@Override
public void afterQuery() {
    Profiler.exitCoarse(QUERY);
}

// Between two requests, where this thread should have no op open: fails the run if it has.
Profiler.expectBalanced();
```

- **Prefer `op { }` wherever the op is one block.** It always closes, even when the code throws, and for a fine op it is
  about three times cheaper.
- **Make sure the end is always reached.** If an exception skips the `exit`, the op stays open, and the time after it
  would go to the wrong op.
- **Call `Profiler.expectBalanced()`** where no op should be open, for example between two requests. It finds an op left
  open.
- **If the end comes on another thread,** use a strand: see [Async calls](#async-calls).

When TickSnick finds such a mistake, it [fails the run](#warnings-and-failed-runs). An op still open at `stop()` only
gives a warning.

## The report

A report has two tables, and above them the warnings and the run's setup. [docs/report.md](docs/report.md) explains
every line and every column.

### The two tables

**`NESTED WALL TIME`** is the tree of ops: which op ran inside which, and how long each one took. Start here, and follow
the largest `Wall` down. This is the table shown in the [Quick start](#quick-start).

- `Wall` is the op's part of the time that passed. Executions that ran at the same time share that time, so they do not
  add up. `% parent` is its share of the op it ran in.
- `Executions` is how many times it ran, `Per parent` how many times for each run of the op around it, and `Mean` how
  long one took on average.
- A row under another one, moved to the right, is an [op inside that op](#ops-inside-ops).
- A row marked `-` is a part of the time of the op above it: a fine op, or `unlabelled`, the time under no label inside it. Pauses
  and waiting on no thread have such rows too.
- A row marked `>` is work the op started that runs beside it, as a task on another thread: a
  [fork](#child-ops-and-forks).

**`OWN THREAD-TIME`** has one row for each op, wherever it ran, without the ops inside it. It answers which op is the
most expensive over the whole program. For the same run:

```text
---------------------------+---------------+--------------+-----------+---------------------
OWN THREAD-TIME            |     Time      |    Share     |   Work    |         Cost
Op                         | Thread-time v | Thread-time% |     Calls | Thread-time per call
---------------------------+---------------+--------------+-----------+---------------------
parse                      |         403ms |        57.9% | 5,000,000 |               80.6ns
batch *                    |         293ms |        42.1% |         1 |                293ms
---------------------------+---------------+--------------+-----------+---------------------
```

- `Thread-time` is summed over threads: 8 threads inside an op for one second make 8 seconds. It includes waiting on a
  thread, so it is not CPU time.
- A `*` marks a coarse op. Here it has only its own time; its whole time is in the first table.

### Warnings and failed runs

**A warning** says how to read the figures: one that may be off, a limit on the whole run, a label in the wrong place.
It comes before the tables and says what to do. The figures are still a result.

**A failed run** has no figures. When a label is closed in the wrong place, time would go to the wrong op, so TickSnick
stops measuring. Your program goes on. The report opens with `FAILED` and says what went wrong, and the profile leaves
the run out. There is no switch to show the figures anyway, because they would be false.

**A few mistakes TickSnick cannot find:** see [What it does not do](#what-it-does-not-do).

### Lenses

The tables always show the **basis**, four groups of columns:

| group | the question | first table | second table |
|---|---|---|---|
| Time | how long? | `Wall` | `Thread-time` |
| Share | which part dominates? | `% parent` | `Thread-time%` |
| Work | how many times? | `Executions`, `Per parent` | `Calls` |
| Cost | how long does one take? | `Mean` | `Thread-time per call` |

A **lens** adds the columns for one kind of problem. Open it when you have that problem:

- **Concurrency**, for work that waits: how many executions ran at once, and how much of an op's time everything under
  it only waited, for a reply, a free thread or a lock. [Example](#what-the-concurrency-lens-shows)
- **Parallelism**, for work spread over threads: how many threads were inside an op, running or blocked.
  [Example](#what-the-parallelism-lens-shows)
- **Memory**: what an op allocated, and the garbage collector's pauses in it. What it allocated is counted only with
  `allocations = true`, see [Settings](#settings). [Example](#what-the-memory-lens-shows)
- **Latency**: the percentiles, the longest execution, and the keys of the slowest.
  [Example](#what-the-latency-lens-shows)

**Kotlin**
```kotlin
profile.render(lenses = setOf(Lens.LATENCY))
```

**Java**
```java
profile.render(false, View.BRIEF, Set.of(Lens.LATENCY));   // false: plain ASCII, no Unicode
```

### What the Latency lens shows

A program answers 1,000 requests, one after another. Each request loads its data and renders a page. The key of
`request` is the customer, see [Naming the slowest executions](#naming-the-slowest-executions):

```text
-------------------------------+--------+----------+-------------------------+--------+----------------------------------
NESTED WALL TIME               |  Time  |  Share   |          Work           |  Cost  |              Latency
Op                             | Wall v | % parent | Executions   Per parent |   Mean |    p50      p90      p99      Max
-------------------------------+--------+----------+-------------------------+--------+----------------------------------
request                        |  4.25s |          |      1,000              | 4.25ms | 3.56ms   4.55ms   13.6ms   76.2ms
  slowest:    76.2ms  customer-277
              69.5ms  customer-877
              67.6ms  customer-677
              65.6ms  customer-477
              62.8ms  customer-77
  load                         |  2.40s |      56% |      1,000            1 | 2.40ms | 2.00ms   2.01ms   8.06ms   71.6ms
    - unlabelled               |  2.40s |     100% |                         |        |
    - paused                   |  <24ms |      <1% |                         |        |
  render                       |  1.83s |      43% |      1,000            1 | 1.83ms | 1.55ms   2.36ms   6.88ms   15.5ms
    - unlabelled               |  1.77s |      97% |                         |        |
    - paused                   |  <19ms |      <1% |                         |        |
  - unlabelled                 |  <43ms |      <1% |                         |        |
  - paused                     |  <43ms |      <1% |                         |        |
-------------------------------+--------+----------+-------------------------+--------+----------------------------------
```

- **`p50`, `p90` and `p99`:** half of the requests took no longer than 3.56 ms, 90% no longer than 4.55 ms, and 99% no
  longer than 13.6 ms. **`Max`** is the longest one.
- **The average hides the problem.** `Mean` is 4.25 ms, but the longest request took 76.2 ms.
- **`slowest` says which requests they were.** All five customers have a number ending in 77, so the next question is
  what is special about them.
- **`load` is where it happens:** its `Max` is 71.6 ms, that of `render` only 15.5 ms.

### What the Memory lens shows

The same run, with `allocations = true`:

```text
-------------------------------+--------+----------+-------------------------+--------+-----------------------------------
NESTED WALL TIME               |  Time  |  Share   |          Work           |  Cost  |               Memory
Op                             | Wall v | % parent | Executions   Per parent |   Mean | Paused   Allocated   Per execution
-------------------------------+--------+----------+-------------------------+--------+-----------------------------------
request                        |  4.25s |          |      1,000              | 4.25ms |  <43ms     7.45 GB         7.63 MB
  load                         |  2.40s |      56% |      1,000            1 | 2.40ms |  <24ms      <77 MB            17 B
    - unlabelled               |  2.40s |     100% |                         |        |
    - paused                   |  <24ms |      <1% |                         |        |
  render                       |  1.83s |      43% |      1,000            1 | 1.83ms |  <19ms     7.45 GB         7.63 MB
    - unlabelled               |  1.77s |      97% |                         |        |
    - paused                   |  <19ms |      <1% |                         |        |
  - unlabelled                 |  <43ms |      <1% |                         |        |
  - paused                     |  <43ms |      <1% |                         |        |
-------------------------------+--------+----------+-------------------------+--------+-----------------------------------
```

- **`Allocated`** is how many bytes the op allocated in all, and **`Per execution`** how many in one execution. It is
  not how much memory the program holds: most of it is garbage soon after.
- **`render` allocates 7.63 MB for each request,** and `load` almost nothing.
- **`Paused`** is how long garbage collection stopped the program during the op. Here it is under 1% of the time, so the
  pauses are not the problem in this program. If it were high, `render` would be the op to change.

### Brief and full view

A report is **brief** by default: the basis and the lenses you open, and a diff with one line a row. You look for the
culprit, and with few columns you find it quickly.

The **full** view has every lens and every interval: `render(view = View.FULL)`, in Java `render(false, View.FULL)`. It
is very verbose, so it is hard to spot the culprit there. Use it when you already know where to look and want every
detail.

There is a third one, **for an AI agent**: `--view ai`, `render(view = View.AI)`. It has every lens too, but as plain text, several
times shorter than the full view, and its diff writes only what moved. What it leaves out and when, it says on top.

With several runs, the way a figure is written in the brief view says how sure it is:

- `6.34s`: certain, its interval is within 20% of it.
- `370..560ms`: loose, the true value is somewhere in this range.
- `?`: unknown. More runs may tell.
- `<1%`: small, practically 0.

### Filtering rows

A report shows every op you labelled. For fewer rows, give it a filter:

**Kotlin**
```kotlin
profile.render(filter = Filter.of("wall.time >= 100ms"))
Profile.diff(before, after, filter = Filter.of("change(wall.time) <= -5%"))   // ops that may have got faster by 5% or more
```

**Java**
```java
profile.render(false, View.BRIEF, Set.of(), Filter.of("wall.time >= 100ms"));
Profile.diff(before, after, false, View.BRIEF, Set.of(), Filter.of("change(wall.time) <= -5%"));
```

A condition is a key, a comparison and a bound. The key names the table, `wall` for the first one or `own` for the
second, and its column:

| key | column |
|---|---|
| `wall.time`, `own.time` | the main one of each table: `Wall`, `Thread-time` |
| `wall.share`, `own.share` | `% parent`, `Thread-time%` |
| `own.perCall` | `Thread-time per call` |
| `wall.mean`, `wall.waitEfficiency`, `own.calls`, ... | any other: its heading, written as one word |
| `change(wall.time)`, ... | in a diff, the change of a column |

The bound has the unit of the column: `ns`, `us`, `ms` or `s` for a time, `B`, `KB`, `MB`, `GB` or `TB` for memory, `%` for a
share, and none for a number, `own.calls >= 1000`. A change is in `%` of before, and the change of a share in points, `pp`.

The comparisons are `>=`, `<=`, `>` and `<`. With several conditions on a table, a row must pass all of them:
`Filter.of("wall.time >= 100ms", "change(wall.time) <= -5%")`. More on it is in [docs/report.md](docs/report.md#filters).

A row is shown when it may pass: either end of its interval, or either side of a diff. Every row left out is named under
its parent op, with the number of rows below it, or at the end of a table that has no tree. A condition on one table leaves
the other as it is.

### Sorting rows

Each table is sorted by its time. To sort it by another column, use the same keys, one for each table:

**Kotlin**
```kotlin
profile.render(sort = Sort.by("wall.mean", "own.calls"))
Profile.diff(before, after, sort = Sort.by("change(wall.time)"))         // what changed most first, up or down
```

**Java**
```java
profile.render(false, View.BRIEF, Set.of(), Filter.NONE, Sort.by("wall.mean", "own.calls"));
Profile.diff(before, after, false, View.BRIEF, Set.of(), Filter.NONE, Sort.by("change(wall.time)"));
```

The largest is always first. The first table is a tree, so a sort puts the ops under one parent op in order, and the op that
ran most often may still be deep in some branch. `render(wallFlat = true)` prints that table **without the tree**: one row
for each op, summed over every place it ran in. With a sort it ranks all your ops:

**Kotlin**
```kotlin
profile.render(sort = Sort.by("wall.executions"), wallFlat = true)
```

**Java**
```java
profile.render(false, View.BRIEF, Set.of(), Filter.NONE, Sort.by("wall.executions"), true);
```

There is an example in [docs/report.md](docs/report.md#the-flat-wall-table).

## Parallelism

Many threads work at the same time. How many of them are busy, and how many are blocked?

### Ops on several threads

Nothing to do. Label the code as usual, and the report adds up all the threads.

### Tasks started inside an op

An op hands tasks to a pool. The tasks run on other threads, so TickSnick cannot know which op started them, and shows
them at the top of the report. To see them under their op, make a `strand()` for each task, and run the task inside
`mount { }`:

**Kotlin**
```kotlin
op(BATCH) {
    val tasks = chunks.map { chunk ->             // the work is cut into chunks, to run in parallel
        val s = strand()                          // in the caller, not in the task: one strand for each task
        pool.submit(Callable {
            s.mount {                             // on the pool's thread: from here on, it works for this strand
                op(PROCESS_CHUNK) {
                    process(chunk)
                }
            }                                     // and here it no longer does
        })
    }
    for (task in tasks) {                         // wait for all the tasks, still inside BATCH
        task.get()
    }
}
```

**Java**
```java
try (var b = Profiler.coarse(BATCH)) {
    var tasks = new ArrayList<Future<?>>();
    for (var chunk : chunks) {                    // the work is cut into chunks, to run in parallel
        var s = Profiler.strand();                // in the caller, not in the task: one strand for each task
        tasks.add(pool.submit(() -> {
            try (var m = s.mount()) {             // on the pool's thread: from here on, it works for this strand
                try (var p = Profiler.coarse(PROCESS_CHUNK)) {
                    process(chunk);
                }
            }                                     // and here it no longer does
        }));
    }
    for (var task : tasks) {                      // wait for all the tasks, still inside BATCH
        task.get();
    }
}
```

A **strand** ties the task to the op that started it. Call `strand()` on the thread that is inside that op, and make one
for each task. That is all you need here. What a strand is, and what else it can do, is in [Concurrency](#concurrency).

**If the thread that hands the tasks out does some of them itself,** give those a strand too. Otherwise its tasks are inside
`batch`, and the tasks of the other threads are beside it.

If each task runs on a virtual thread of its own, you need no `strand()` at all: see [Virtual threads](#virtual-threads).

### Child ops and forks

A task is not a [child op](#ops-inside-ops) but a **fork**: it runs beside the op that started it, not inside it.

| | child op | fork |
|---|---|---|
| runs | inside its parent op, on the same strand | beside the op that started it, on a strand of its own |
| its time | is part of the parent's time | is not part of it |
| in the report | under its parent, with `% parent` | under the op that started it, marked `>`, without `% parent` |

### What the Parallelism lens shows

This is the example above, with 1,000 chunks on a pool of 4 threads. Processing a chunk uses a cache behind a lock:

```text
-------------------------------+--------+----------+-------------------------+--------+---------------------------------------------------------------
NESTED WALL TIME               |  Time  |  Share   |          Work           |  Cost  |                          Parallelism
Op                             | Wall v | % parent | Executions   Per parent |   Mean | Thread load   [Running   Blocked]   Fork work   Busiest thread
-------------------------------+--------+----------+-------------------------+--------+---------------------------------------------------------------
batch                          |  1.53s |          |          1              |  1.53s |         5.0        3.0        2.0       6.08s            1.52s
  - unlabelled                 |  1.53s |     100% |                         |        |         1.0      <0.01        1.0
  > process chunk              |  1.53s |          |      1,000        1,000 | 6.08ms |         4.0        3.0        1.0
    - unlabelled               |  1.52s |     100% |                         |        |         1.0        0.7        0.3
  > unlabelled                 | 8.30ms |          |                         |        |         1.0        1.0        0.0
-------------------------------+--------+----------+-------------------------+--------+---------------------------------------------------------------
```

- **`Thread load`** is how many threads were inside the op at once, on average, for one execution of the op above it. A
  row marked `-` counts them for one execution of its own op. `Running` and `Blocked` split it.
- **`Wall` is 1.53 s for 1,000 chunks of 6.08 ms,** because four of them ran at a time.
- **`process chunk` has 4.0 threads, but only 3.0 of them run.** One of the four is always blocked: it waits for the
  lock. A larger pool would not help here, a better cache would.
- **`batch` has one thread more,** its own. It is blocked the whole time, because it waits for the tasks.
- **`Fork work` and `Busiest thread` say how the work was shared out.** The tasks took 6.08 s in all, which is 1.52 s for each
  of 4 threads, and the busiest thread had just that: an even share. Were it 3 s, the others would have waited for it.
- **`>` marks the tasks,** the forks of `batch`.

The lens adds columns to the second table too: `Running time` and `Blocked time` split an op's `Thread-time`. To see first
what keeps the processors busy, sort by `own.runningTime`.

## Concurrency

Work often waits: for a reply from a database, from another service, or for a free thread. With async calls and
coroutines, thousands of such pieces of work can wait at once, while hardly any thread is busy. What do they wait for,
and could they wait less?

**A blocking call on a platform thread is different.** While the thread waits in a socket read, as in a blocking database
call, the JVM says that it runs. So `Waiting` does not show this wait. Label the call, and look at its `Mean`. On a
[virtual thread](#virtual-threads) the same wait is shown.

### What a strand is

A **strand** is a logical thread: one line of work, done step by step. Take a server with two requests. Thread A sends a
query for each of them. The replies arrive later, on thread B:

```text
thread A     [1 sends] [2 sends]
thread B                                   [1 reply] [2 reply]

request 1    [ sends ]...... waits ........[ reply ]
request 2              [ sends ]...... waits ........[ reply ]
```

The threads see four pieces of work that have nothing to do with each other. You see two requests, each with a
beginning, a wait and an end. Each request is a strand.

Often a line of work is simply what one thread does, and then there is nothing to mark: every thread has a strand of its
own. You need `strand()` where the two are not the same:

| what your program does | what you do |
|---|---|
| one thread does one request, from start to end | nothing |
| a background thread works off its own queue, and nobody waits for it | nothing, label what it does |
| each task has a virtual thread of its own | nothing, see [Virtual threads](#virtual-threads) |
| coroutines | nothing but the setup of `ticksnick-co`, see [Coroutines](#coroutines) |
| an op cuts its work into tasks for a pool | a strand for each task, see [Tasks started inside an op](#tasks-started-inside-an-op) |
| a request is sent on one thread, and its reply comes on another | a strand for each request, see [Async calls](#async-calls) |
| one thread does many jobs in turn, a step of each | a strand for each job, see [Jobs that take turns](#jobs-that-take-turns-on-one-thread) |

How many threads there are does not matter: one thread can work on many strands in turn, and one strand can move over
many threads.

To mark a strand:

1. **Make** a strand **in the caller**, before you hand the work over: `val s = strand()`. It remembers the coarse op
   the caller is in, and the report shows its work under that op. **Do not make it inside the task or the callback:**
   that code runs on another thread, which is not in your op, so the strand would not know where it belongs.
2. **Say when a thread works on it:** `s.mount { ... }`. The ops inside the block belong to the strand.
3. **Or mark an op that waits:** `s.open(QUERY)` when the request goes out, `s.close(QUERY)` when the reply arrives.

The next section shows this in code.

### Async calls

A server sends a query on one thread, and the reply arrives on another. In between, no thread works on the request. Make
a strand for the request, and mark where its ops start and end. `open` and `close` work from any thread. Here `REQUEST`,
`QUERY` and `RENDER` are coarse ops:

**Kotlin**
```kotlin
val request = strand()                    // in the caller, before sending: one strand for this request
request.open(REQUEST)                     // the whole request starts
request.open(QUERY)                       // and in it, the query

client.send(query)                        // returns at once, and this thread goes on with other work
    .whenComplete { rows, error ->        // later, on another thread: the reply is here
        request.close(QUERY)              // the query ends
        try {
            if (error == null) {
                request.mount {           // this thread now works for the request
                    op(RENDER) {          // so this op belongs to the request too
                        render(rows)
                    }
                }
            }
        } finally {
            request.close(REQUEST)        // the whole request ends, also if something failed
        }
    }
```

**Java**
```java
var request = Profiler.strand();          // in the caller, before sending: one strand for this request
request.open(REQUEST);                    // the whole request starts
request.open(QUERY);                      // and in it, the query

client.send(query)                        // returns at once, and this thread goes on with other work
    .whenComplete((rows, error) -> {      // later, on another thread: the reply is here
        request.close(QUERY);             // the query ends
        try {
            if (error == null) {
                try (var m = request.mount()) {               // this thread now works for the request
                    try (var r = Profiler.coarse(RENDER)) {   // so this op belongs to the request too
                        render(rows);
                    }
                }
            }
        } finally {
            request.close(REQUEST);       // the whole request ends, also if something failed
        }
    });
```

The report shows the request with its two steps, and `- off thread` for the time it waited on no thread:

```text
request
  query
    - off thread
  render
```

- Mount the strand in the callback, as here, if the code there has ops of its own. Without `mount`, `render` would not
  appear under `request`.
- If you make the strand inside another op, the request appears under that op. If the op ends earlier than the request,
  the report still shows the whole request, so it can be longer than the op above it.
- `open` and `close` take coarse ops only.

If the call returns a `CompletableFuture`, there is a shorter form. It opens the op, makes the call, and closes the op
when the reply arrives:

**Kotlin**
```kotlin
request.opAsync(QUERY) { client.send(query) }
```

**Java**
```java
request.opAsync(QUERY, () -> client.send(query));
```

### Jobs that take turns on one thread

An event loop does a step of one job, then a step of another. Each job is a strand. Open its op when the job starts, mount
the strand for each step, and close the op when the job ends:

**Kotlin**
```kotlin
job.strand = strand(null)                 // null: the job is under no op
job.strand.open(JOB)

job.strand.mount { op(STEP) { job.step() } }    // on the loop's thread, for each step

job.strand.close(JOB)
```

**Java**
```java
job.strand = Profiler.strand(null);       // null: the job is under no op
job.strand.open(JOB);

try (var m = job.strand.mount(); var s = Profiler.coarse(STEP)) {    // on the loop's thread, for each step
    job.step();
}

job.strand.close(JOB);
```

Here 40 jobs have 5 steps each:

```text
Op                             | Wall v | % parent | Executions   Per parent |   Mean
-------------------------------+--------+----------+-------------------------+-------
job                            |  201ms |          |         40              |  182ms
  - off thread                 |  196ms |      97% |                         |
  step                         | 5.55ms |       3% |        200            5 | 1.00ms
```

A job has 5 ms of work and takes 182 ms: the rest of the time the thread was busy with the other jobs.

### Virtual threads

There is nothing to mark but the ops. A virtual thread is a strand by itself, and its ops are forks of the op that
started it. Here a page asks for two replies at once, with plain blocking calls:

**Kotlin**
```kotlin
op(PAGE) {
    Executors.newVirtualThreadPerTaskExecutor().use { tasks ->
        tasks.submit { op(USER) { client.load(userQuery) } }         // each task is a virtual thread, started inside PAGE
        tasks.submit { op(ORDERS) { client.load(ordersQuery) } }
    }                                                                // waits for both, still inside PAGE
}
```

**Java**
```java
try (var p = Profiler.coarse(PAGE); var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
    tasks.submit(() -> {                                  // each task is a virtual thread, started inside PAGE
        try (var u = Profiler.coarse(USER)) {
            client.load(userQuery);
        }
    });
    tasks.submit(() -> {
        try (var o = Profiler.coarse(ORDERS)) {
            client.load(ordersQuery);
        }
    });
}                                                         // waits for both, still inside PAGE
```

```text
page
  > user
    - off thread
  > orders
    - off thread
```

- **A virtual thread that waits is `- off thread`:** for a reply, a lock or a free core. It holds no platform thread
  meanwhile. A blocking network call is shown this way too.
- **From Java 24 on, add a flag:** `--add-opens java.base/java.lang=ALL-UNNAMED`. Without it, TickSnick cannot see that a
  virtual thread waits for a free core, and counts that time as `Running`. A warning says when this matters.
- **Before Java 24, a wait inside `synchronized` is `Blocked`,** because there the virtual thread keeps its platform thread.
- **A fine op should not wait.** If it does, the wait is in the `- off thread` row of the coarse op around it, and a
  warning names the fine op. Register it as coarse.
- **Many are fine:** about a million at once. See [What it costs](#what-it-costs).
- **A thread started with `inheritInheritableThreadLocals(false)`** does not know which op started it, so its ops are at the
  top of the report. Make a `strand()` for it, as for [a task in a pool](#tasks-started-inside-an-op).

### Coroutines

This needs `ticksnick-co`, see [Installation](#kotlin-coroutines). Put `TickSnick` in the scope's context, and each
coroutine started in that scope gets a strand of its own:

```kotlin
import com.ticksnick.co.TickSnick

runBlocking(Dispatchers.Default + TickSnick) {   // the only change: TickSnick in the context
    op(BATCH) {
        val jobs = urls.map { url ->
            launch {                             // each coroutine is a strand, started inside BATCH
                op(FETCH) {
                    client.get(url)              // may suspend, and continue on another thread
                }
            }
        }
        jobs.joinAll()                           // wait for all of them, still inside BATCH
    }
}
```

- A coarse op may hold suspend calls. While the coroutine is suspended, the report shows the time as `- off thread`.
- In code that a framework calls, such as a server's handler, put `withContext(TickSnick) { ... }` around the work.
- A fine op must not hold a suspend call, and neither must `mount { }`. With `TickSnick` in the context, the run fails.
- Without `TickSnick` in the context, keep suspend calls out of `op { }` altogether. Otherwise the figures can be wrong,
  and nothing may tell you.

### What the Concurrency lens shows

A page needs two replies, and asks for each when the previous one is there:

**Kotlin**
```kotlin
op(PAGE) {
    // Ask for the user, and wait for the reply.
    val user = strand().opAsync(USER) { client.send(userQuery) }
    user.join()

    // Only then ask for the orders, and wait again.
    val orders = strand().opAsync(ORDERS) { client.send(ordersQuery) }
    orders.join()
}
```

**Java**
```java
try (var p = Profiler.coarse(PAGE)) {
    // Ask for the user, and wait for the reply.
    var user = Profiler.strand().opAsync(USER, () -> client.send(userQuery));
    user.join();

    // Only then ask for the orders, and wait again.
    var orders = Profiler.strand().opAsync(ORDERS, () -> client.send(ordersQuery));
    orders.join();
}
```

The report of 20 pages, where each reply takes about 60 ms:

```text
-------------------------------+--------+----------+-------------------------+--------+---------------------------------------
NESTED WALL TIME               |  Time  |  Share   |          Work           |  Cost  |              Concurrency
Op                             | Wall v | % parent | Executions   Per parent |   Mean | Concurrent   Waiting   Wait efficiency
-------------------------------+--------+----------+-------------------------+--------+---------------------------------------
page                           |  2.49s |          |         20              |  124ms |        1.0      100%               51%
  - unlabelled                 |  2.49s |     100% |                         |        |
  > orders                     |  1.25s |          |         20            1 | 62.3ms |        1.0      100%
    - off thread               |  1.24s |     100% |                         |        |
  > user                       |  1.24s |          |         20            1 | 61.9ms |        1.0      100%
    - off thread               |  1.24s |     100% |                         |        |
-------------------------------+--------+----------+-------------------------+--------+---------------------------------------
```

- **`Waiting` 100%:** nothing worked for the page, everything only waited. A faster CPU would not help.
- **`Wait efficiency` 51%:** the two requests waited one after the other. Waiting together, they would take about half
  the time. So send both, and then wait for both. At 100% there is nothing to gain this way.
- **`Concurrent`** is how many executions were open at once, on average, under one execution of the op above.
- **`- off thread`** is the time an op waited on no thread.
- **`- unlabelled` 100%:** `page` has no labels in its own time, and here it only waits for its two forks. To see what it
  waits for, look at the rows marked `>`.

A low `Wait efficiency` is a hint, not a proof: one request may need the result of the other.

### The rules of strands

You need these only when something does not fit the examples above.

- **An op closes as the last one open in its own strand.** If another op was opened after it and is still open, or if
  other ops are open in the strand but not this one, the run fails. If nothing is open in the strand, the close is
  ignored. An op still open at `stop()` gives a warning.
- **A strand is on one thread at a time.** If a second thread mounts it, that thread takes it over: a reply may arrive
  before the block that sent the request has ended. If the first thread then goes on with a coarse `op`, `enter` or
  `exit` in that strand, the run fails. `s.open` and `s.close` are fine from any thread.
- **A fine op stays in its strand.** While it is open, no strand may be mounted on its thread or taken off it.
- **`strand()` looks at the thread that calls it.** To start a strand elsewhere, read `currentExecution()` inside the op
  and pass it on: `strand(parent)`. `strand(null)` puts the strand under no op.
- **`currentStrand()`** is the strand mounted on this thread, or null. It does not follow the work to another thread, so
  read it before you hand the work over. A virtual thread is a strand without being mounted, so there it is null too.
- **A strand made under an op, without a coarse op of its own,** has a row for each fine op it ran, marked `>` too.
- **A platform thread takes one of 1,024 places** and keeps it until about a second after it ends. `Profiler.release()`
  frees its place at once. Virtual threads take none of these places.

## Runs and comparison

### In short

1. **Warm up.** In each run, do the work about 3 times before `Profiler.start()`.
2. **Measure the old code.** Make 3 runs, each in its own JVM, and save them all to one folder, such as
   `profiles/before`.
3. **Read the report:** `Profile.load(folder).render()`. Find what takes the time, and why.
4. **Change one thing** in your code.
5. **Measure the new code.** Make 3 runs in the same way, and save them to another folder, such as `profiles/after`.
6. **Compare:** `Profile.diff(before, after)` shows what got faster, what got slower, and what it cannot tell.
7. **Repeat** from step 3 with the new report.

The rest of this section explains each step.

### Why several runs

**One run gives you a number, but not how far to trust it.** Runs differ even when nothing was changed: the CPU clock,
the JIT and the heap are never quite the same. If an op took 100 ms in one run, would it take 100 ms again, or 150?

**Several runs answer that.** From how much they differ, TickSnick works out an **interval** for each figure: the range
where its true value lies, with 95% certainty. For example, with a mean of 100 ms:

- `98..102ms`: the runs agree, and you can rely on the figure.
- `60..140ms`: the runs differ a lot. Make more of them before you decide anything.

The same goes for a comparison. Only the intervals can tell a real improvement from two runs that happened to differ.

**If an interval stays wide,** first make 5 runs instead of 3, and longer ones. If that does not help, something is
wrong with the measurement. Look for the cause:

- **The CPU got hot and slowed down.** Compare the `CPU clock` of the runs, at the top of the report. Turning turbo off
  keeps it steady.
- **The system moved your threads between fast and slow cores.** Many recent CPUs have both. Bind the program to the
  fast ones, with `taskset` on Linux or `start /affinity` on Windows.
- **Something else was running:** a virus scan, an update, a build, your browser.
- **The power plan changed,** or the computer runs on battery.
- **The warm-up was too short,** so some runs still include the JIT compiling your code.
- **The work itself differs from run to run:** other data, a cold cache, a slow server on the other side.

To keep the report easy to read, a figure with a narrow interval is shown as one number, and only a wide one as a range.
See [Brief and full view](#brief-and-full-view).

A **run** is one measurement. A **profile** is several runs of the same code, with the same workload and the same setup.
On disk it is a folder with a file for each run.

### A good measurement

**Warm up first.** The JVM starts slowly: it runs your code in a slow mode, and compiles the busy parts while the
program runs. If you measure from the first second, you measure that too. So run the work a few times before `start()`:

**Kotlin**
```kotlin
// Warm up: run the work a few times without measuring.
repeat(3) {
    runBatch()
}

// Then measure.
Profiler.start(tags = mapOf("warmups" to 3))
runBatch()
Profiler.stop().save(Path.of("profiles", "baseline"))
```

**Java**
```java
// Warm up: run the work a few times without measuring.
for (int i = 0; i < 3; i++) {
    runBatch();
}

// Then measure.
Profiler.start();
Profiler.tag("warmups", 3);
runBatch();
Profiler.stop().save(Path.of("profiles", "baseline"));
```

If you care about the start of the program itself, do not warm up: then the slow start is what you want to see.

**Measure long enough.** TickSnick looks at each thread once per millisecond, so an op needs time to be seen. Ten
seconds is a good start. In that time, an op that takes 1% of the time on one thread is seen about 100 times, which
gives its time to within about 20%. The number of calls is exact in any case.

**Measure on a quiet machine.** Close other heavy programs, and leave one core free for the sampler. A CPU gets slower
when it gets hot. If its clock moved much during the run, the report warns about it.

A **session** is the time between `Profiler.start()` and `Profiler.stop()`.

**In a server,** start and stop the session while it is under load, for example from two admin endpoints:

1. Send it a steady load, and let it warm up.
2. Call `Profiler.start()`.
3. Wait for ten seconds or more.
4. Call `Profiler.stop()` and save the run.
5. Restart the server and do the same again, until you have at least three runs.

Requests still open at `stop()` are left out of their ops' figures, and a warning says how many. In a server that is
normal: a few open requests among thousands change nothing. Only one session can run at a time.

### Labels that stay in the code

Without a session there is no sampler and no report, but each label still costs up to what [What it costs](#what-it-costs)
says: under 2 ns for a fine one, about 50 ns for a coarse one. To turn all of it off, start the program with

```
java -Dticksnick=off ...
```

Every call of TickSnick then returns at once, and the JIT leaves it out of the compiled code. `Profiler.start()` prints a line
that says so, and `save` writes nothing. So one build is enough: with the flag to run fast, without it to profile.

The flag is read once, as the program starts.

### Saving runs

- `Profiler.stop()` returns the run, and `save(folder)` writes it to a new `.tsr` file named by the time. It never
  overwrites another run.
- **Make at least 3 runs, each in its own JVM.** One run has no intervals, and the report warns about it. More runs
  usually make the intervals narrower.
- **Keep one profile in a folder.** If the code, the workload or the setup changed, save to a new folder. To leave a run
  out, move its file away.
- `Profile.load(folder).render()` prints the report. Each figure is the mean of the runs.

### Comparing two versions

`Profile.diff(before, after)` prints the times before and after, and the change. For `Mean` and the counts it prints
only the change, unless you open the full view. There is an example in [One round, from start to
end](#one-round-from-start-to-end). The change is written like this:

- `-40%`: it went down by about that much.
- `-8.2..-62%`: it went down, by an amount somewhere in this range. If one end is a little above zero, as in
  `0.3..-23%`, it went down most likely.
- `=`: it did not move, or by less than 5% and in no clear direction.
- `?`: unknown, the change may be only noise. More runs may tell.

With one run on a side there is only the plain change, and nothing says whether it is real.

If the difference is small, make the runs of both versions in turns: before, after, before, after. Then both sides get
the same conditions.

Change one thing at a time: the code, the workload or the setup. If two of them differ, the diff cannot say which one
made the change.

### Tags and setup

Each run saves its **setup**: the Java version, the JVM, the OS, the CPU, the heap, the garbage collector, and the most
common JVM flags that change how it runs. It saves no other flags, so no path or secret gets in.

TickSnick cannot see what your program was asked to do. Say it with **tags**:

**Kotlin**
```kotlin
// Known at the start:
Profiler.start(tags = mapOf("warmups" to 2, "input" to "orders-2026.csv"))

// Known later, while the session runs:
Profiler.tag("threads", threadCount)
```

**Java**
```java
Profiler.start();

// At any time while the session runs:
Profiler.tag("warmups", 2);
Profiler.tag("input", "orders-2026.csv");
Profiler.tag("threads", threadCount);
```

The report prints both. If the runs in a folder differ in a tag or in the setup, a warning says so. A diff shows what
differs between its two sides. Tags are saved in the file, so keep secrets out of them.

## Making your application fast

### What to look for

Follow the largest `Wall` down the first table until you reach an op whose time is mostly its own. Then ask why it takes
so long:

| what you see | where | what to try | but check first |
|---|---|---|---|
| `Executions` is huge, `Mean` is small | always shown | call it less often: skip, cache, or do many at once | does each caller need its own call? |
| `Mean` is large, and most of it is `- unlabelled` | always shown | label the steps inside it, and run again | is the thread only waiting for work it started, the rows marked `>`? Then look at those rows |
| `Max` or `p99` is far above `p50` | Latency lens | [name the slowest executions](#naming-the-slowest-executions), and look at what is special about them | a garbage collection may have hit just these |
| `Blocked` is high | Parallelism lens | hold the lock for a shorter time, or share less between threads | does it wait for a lock at all? It may wait for the tasks it started, for a reply, or for new work |
| `Running` is far below the number of threads in the pool | Parallelism lens | cut the work into more, equal pieces | is `Blocked` high? Then the threads wait, see the row above. If not: is there enough work at all? |
| `Wait efficiency` is low | Concurrency lens | send the requests together | does one need the result of another? |
| `Waiting` is high, `Wait efficiency` too | Concurrency lens | make the other side faster, or ask it less often | the work may be waiting for a free thread, not for a reply |
| `Paused` is high | Memory lens | allocate less. Run with `allocations = true`, and follow the largest `Allocated` down the tree | a pause stops every op, not only the one that caused it |

**Blocking network calls on platform threads do not show as waiting,** see [What it does not
do](#what-it-does-not-do). If your program makes many, label each call and look at its `Mean`.

A large share does not promise a large saving. Removing an op can also remove work it causes elsewhere, or only move
that work to another op. So always measure again.

### One round, from start to end

**The old code.** A page needs two replies, the user and the user's orders:

**Kotlin**
```kotlin
op(PAGE) {
    // Ask for the user, and wait for the reply.
    val user = strand().opAsync(USER) { client.send(userQuery) }
    user.join()

    // Only then ask for the orders, and wait again.
    val orders = strand().opAsync(ORDERS) { client.send(ordersQuery) }
    orders.join()
}
```

**Java**
```java
try (var p = Profiler.coarse(PAGE)) {
    // Ask for the user, and wait for the reply.
    var user = Profiler.strand().opAsync(USER, () -> client.send(userQuery));
    user.join();

    // Only then ask for the orders, and wait again.
    var orders = Profiler.strand().opAsync(ORDERS, () -> client.send(ordersQuery));
    orders.join();
}
```

**What the report says.** A page takes 124 ms, and its `Wait efficiency` is 51%: the two requests wait one after the
other. Does the second one need the result of the first? No, the orders do not need the user.

**The new code.** So we send both requests at once:

**Kotlin**
```kotlin
op(PAGE) {
    // Send both requests.
    val user = strand().opAsync(USER) { client.send(userQuery) }
    val orders = strand().opAsync(ORDERS) { client.send(ordersQuery) }

    // Then wait for both replies.
    user.join()
    orders.join()
}
```

**Java**
```java
try (var p = Profiler.coarse(PAGE)) {
    // Send both requests.
    var user = Profiler.strand().opAsync(USER, () -> client.send(userQuery));
    var orders = Profiler.strand().opAsync(ORDERS, () -> client.send(ordersQuery));

    // Then wait for both replies.
    user.join();
    orders.join();
}
```

**The comparison.** We make three runs of the old code and three of the new one, in turns, each version into its own
folder, and compare them with the Concurrency lens open:

```text
-------------------------------+-----------------------+-----------------+-------------------------+-------+-----------------------------------------------------
NESTED WALL TIME               |         Time          |      Share      |          Work           | Cost  |                     Concurrency
Op                             |                Wall v |        % parent | Executions   Per parent |  Mean |    Concurrent           Waiting      Wait efficiency
-------------------------------+-----------------------+-----------------+-------------------------+-------+-----------------------------------------------------
page                           | 2.48s -> 1.24s   -50% |                 |          =              |  -50% | 1.0 -> 1.0  =   100% -> 100%  =   51% -> 100%  +49pp
  - unlabelled                 | 2.48s -> 1.24s   -50% | 100% -> 100%  = |                         |       |
  > user                       | 1.23s -> 1.23s      = |                 |          =            = |     = | 1.0 -> 1.0  =   100% -> 100%  =
    - off thread               | 1.23s -> 1.23s      = | 100% -> 100%  = |                         |       |
  > orders                     | 1.25s -> 1.23s  -1.0% |                 |          =            = | -1.0% | 1.0 -> 1.0  =   100% -> 100%  =
    - off thread               | 1.25s -> 1.23s  -1.0% | 100% -> 100%  = |                         |       |
-------------------------------+-----------------------+-----------------+-------------------------+-------+-----------------------------------------------------
```

- **`page` takes half the time:** `2.48s -> 1.24s`, a change of `-50%`.
- **`Wait efficiency` went from 51% to 100%.** That is the reason: the two requests now wait together.
- **`user` takes as long as before, and `orders` nearly so:** 1% less. The requests did not get faster, the page only
  stopped waiting for them in turn.

There is nothing more to gain from the order of the requests. The next round starts with the other side: why does one
reply take 60 ms?

## Good to know

### What it costs

Measured on a recent CPU with turbo on. With turbo off, the labels cost about 2.5 times as much.

| what | costs about | limit by design |
|---|---|---|
| a fine label, a call | 1.6 ns | 2.5 ns |
| a fine label with `times = n` | the same as one call | |
| `enterFine` and `exitFine` | 3.5 ns | |
| a coarse label, an execution | 45-55 ns and 72 bytes | 100 ns |
| ... with `Allocated` | 33 ns more | 36 ns |
| ... for each registered fine label | 0.1-0.4 ns more | 0.6 ns |
| `s.mount { }` | 11 ns | |
| `s.open` and `s.close` | 65 ns | |
| a coroutine: launch | 60 ns more, and 110 bytes while it waits | |
| a coroutine: suspend and resume | 20 ns more, 40 ns with a coarse op open | |
| a virtual thread: start | 13-21 ns more, and 1 KB while it has coarse ops open | |
| a virtual thread: a coarse label | 5-10 ns more than on a platform thread, up to 18 ns with many threads | 100 ns in all |

- **The sampler keeps one core busy** for the whole session, if there are 4 or more processors. A program that leaves a
  core free loses nothing. One that uses every core loses that core. `wait = PARK` frees it, but then it samples less
  often, on Windows about every 14 ms instead of every 1 ms, and does not measure pauses.
- **Many threads slow the sampler down.** It needs about 0.6 µs for each thread, so 1,024 threads take about 0.64 ms of
  each 1 ms tick. If it cannot keep up, the ticks get longer, and the `Sampling` line shows it. A virtual thread that
  waits costs less: 10,000 of them take about 0.25 ms of a tick. With 100,000 a tick comes about every 6 ms.
- **A coarse label is mostly two `System.nanoTime()` calls.** Where `nanoTime` is slow, as on some VMs, it costs more.
- **What it adds to your program** depends on how often a label is entered: a fine label adds about 3% to a 50 ns op.
  The report says so when the labels may add more than 1% to the work inside them. That is not an error. With many ops
  of about 50 ns you will see it even if they follow the recommended length.

### What it does not do

- **It sees only what you label.** Time outside every label is the row `(no op)`. A thread that never used a label is
  not in the report at all.
- **A blocking network call on a platform thread looks busy.** While the thread waits in a socket read, the JVM says that
  it runs. So this wait counts as `Running`, not as `Blocked` or `Waiting`. Label the call, and you see how long it takes.
  On a virtual thread it is `- off thread`.
- **A share is not a saving.** Removing an op that takes 40% of the time can save more, if it also causes work
  elsewhere. It can save less, if the work moves somewhere else.
- **It follows coroutines only with `TickSnick` in their context,** see [Coroutines](#coroutines). Without it, a
  coroutine that suspends inside `op { }` and continues on another thread fails the run. If it continues on the same
  thread, after other coroutines ran there, their time can go to the wrong op, and often nothing tells you.
- **It does not notice every mistake in Java.** A fine scope you never close, or a fine handle passed to a coarse call,
  can give wrong figures without a word, see [From Java](#from-java).
- **From Java 24 on it needs a flag** to tell a virtual thread that runs from one that waits for a free core, see [Virtual
  threads](#virtual-threads).
- **It has limits:** 256 fine ops, followed 7 deep inside each other, 64 coarse ops, 1,024 platform threads at once and about a million virtual ones. The
  report says so when a thread was left out.
- **On macOS it does not record the CPU clock,** because that needs root. On Windows and Linux it does.
- **GraalVM Native Image is not supported.** GraalVM as an ordinary JVM is fine.

## Reference

Every line and column of the report is in [docs/report.md](docs/report.md), and what changed in each version in the
[changelog](CHANGELOG.md).

### Settings

`Profiler.start()` takes:

| setting | default | what it does |
|---|---|---|
| `tickMillis` | 1.0 | the time between two samples. Raise it for very many threads |
| `wait` | `SPIN` with 4 or more processors, else `PARK` | how the sampler waits. `SPIN` keeps a core busy and the tick exact. `PARK` and `SLEEP` leave the core free, and the tick is longer and less regular |
| `jitter` | 0.5 | moves each sample at random by up to this part of a tick, so that sampling does not fall in step with a loop in your program |
| `sampleState` | true | records whether each thread was running or blocked, for `Running`, `Blocked` and `Waiting`, and whether a virtual thread waits |
| `allocations` | false | counts the bytes allocated in each coarse op, for the Memory lens |
| `tags` | none | see [Tags and setup](#tags-and-setup) |

`allocations` needs a JVM that can count bytes per thread, as HotSpot and OpenJ9 can. On another one the report says
that it is missing. Work on virtual threads is not counted: the ops it ran in read `?`.

### From Java

Java uses the same library, and the examples above show the usual forms. Three things to know:

- **Every handle is an `int`,** for fine and for coarse ops, so the compiler does not notice if you mix them up. Pass a
  fine op only to `fine`, `enterFine` and `exitFine`, and a coarse op only to the coarse calls. Otherwise the report
  shows the wrong op.
- **Open every scope in a `try ( )`.** If you forget to close one, its op stays open. For a coarse op a warning says so,
  for a fine one nothing does.
- **Optional arguments go by position,** from the left:

```java
Profiler.start(1.0, WaitStrategy.PARK);
profile.render(false, View.FULL);                                      // the full view
Profile.diff(before, after, false, View.BRIEF, Set.of(Lens.LATENCY));  // the brief one, with a lens open
```

### Command line

Reports and diffs from the command line, with the jar and the Kotlin standard library on the classpath. Both are on
Maven Central:

```
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli render profiles/baseline
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli diff profiles/baseline profiles/faster-parser
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli --lens latency render profiles/baseline
java -cp ticksnick.jar:kotlin-stdlib.jar com.ticksnick.Cli --view full render profiles/baseline
```

On Windows, put `;` between the two jars instead of `:`. In a clone of this repository: `./gradlew cli --args="render
profiles/baseline"`.

The options go before `render` or `diff`, in any order:

| option | what it does |
|---|---|
| `--view brief\|full\|ai` | the [view](#brief-and-full-view), brief by default |
| `--lens concurrency\|parallelism\|memory\|latency` | opens a [lens](#lenses); repeat it for each lens |
| `--filter "wall.time >= 100ms"` | shows only some [rows](#filtering-rows); repeat it for each condition |
| `--sort wall.mean` | [sorts](#sorting-rows) a table; once for each table |
| `--wall-flat` | the first table [without the tree](#sorting-rows), one row for each op |
| `--unicode` | prints [Unicode symbols](#unicode-output) |

### Unicode output

Reports are ASCII. `render(unicode = true)` and `diff(before, after, unicode = true)` print `±`, `µs`, `→`, `—`, `…` and
`×` instead, for output that is read as Unicode; the CLI takes `--unicode`. On Windows, output through a pipe (Gradle, a
script) is written in the platform's charset unless the JVM has `-Dstdout.encoding=UTF-8`.

### API

Everything is in `com.ticksnick`. In the tables, `FINE` is a fine op, `COARSE` a coarse one, and `s` a strand. Arguments
in `[ ]` are optional.

**Register ops,** once, at startup. For fine ops it is `registerFine`, with the same arguments:

| Kotlin | Java | what it does |
|---|---|---|
| `Profiler.registerCoarse("name")` | the same | registers one op |
| `Profiler.registerCoarse("name", arity = 4)` | `Profiler.registerCoarse("name", 4)` | a [family](#families-of-labels) by number |
| `Profiler.registerCoarse<Kind>("name")` | `Profiler.registerCoarse("name", Kind.class)` | a family by enum |

**Mark ops:**

| Kotlin | Java | what it does |
|---|---|---|
| `op(COARSE) { }` | `try (var c = Profiler.coarse(COARSE)) { }` | the block is one execution of the op |
| `op(COARSE, key = { id }) { }` | `try (var c = Profiler.coarse(COARSE, id)) { }` | the same, with a [key](#naming-the-slowest-executions) |
| `op(FINE[, times]) { }` | `try (var f = Profiler.fine(FINE[, times])) { }` | the block is one call of the op, or `times` calls |
| `enter(COARSE)`, `exit(COARSE[, key])` | `Profiler.enterCoarse(COARSE)`, `Profiler.exitCoarse(COARSE[, key])` | the op [starts and ends in different places](#an-op-that-starts-and-ends-in-different-places) |
| `enterFine(FINE[, times])`, `exitFine(FINE)` | `Profiler.enterFine(FINE[, times])`, `Profiler.exitFine(FINE)` | the same for a fine op |
| `Profiler.expectBalanced()` | the same | fails the run if this thread has not closed every op it entered |

Close an op the way you opened it: an `exit` inside the `op { }` block of the same op fails the run.

**Strands,** see [Concurrency](#concurrency):

| Kotlin | Java | what it does |
|---|---|---|
| `strand()` | `Profiler.strand()` | makes a strand under the op this thread is in |
| `strand(parent)` | `Profiler.strand(parent)` | makes it under another execution, or under none with `null` |
| `currentExecution()` | `Profiler.currentExecution()` | the execution this thread is in, or null |
| `currentStrand()` | `Profiler.currentStrand()` | the strand mounted on this thread, or null |
| `s.mount { }` | `try (var m = s.mount()) { }` | this thread works for `s` during the block |
| `s.op(COARSE) { }`, `s.op(FINE) { }` | `mount` and the op, one in the other | mounts `s` and marks the op in one step |
| `s.mount()`, `s.unmount()` | the same | the same as the block, for two different places |
| `s.open(COARSE)`, `s.close(COARSE[, key])` | the same | opens and closes an op in `s`, from any thread |
| `s.opAsync(COARSE) { call }` | `s.opAsync(COARSE, () -> call)` | opens the op, makes the call, and closes the op when its `CompletableFuture` completes |

**Measure,** the same in both languages:

| call | what it does |
|---|---|
| `Profiler.start([settings])` | starts a session, see [Settings](#settings) |
| `Profiler.tag(name, value)` | adds a [tag](#tags-and-setup) to the run |
| `Profiler.stop()` | ends the session and returns the `Run` |
| `run.save(folder)` | writes the run to a new file in the folder |
| `Profiler.release()` | frees the place of this platform thread among the 1,024. Optional, for a thread that is done with its ops |

**Read,** the same in both languages:

| call | what it does |
|---|---|
| `Profile.load(folder)` | reads all runs of a folder |
| `profile.render([unicode, view, lenses, filter, sort, wallFlat])` | the report, as text |
| `Profile.diff(before, after[, unicode, view, lenses, filter, sort, wallFlat])` | the diff, as text |
| `Filter.of("wall.time >= 100ms", ...)` | a [filter](#filtering-rows) of one or more conditions |
| `Sort.by("wall.mean", ...)` | a [sort](#sorting-rows), one key for each table |

### Words

Every column of the report is explained in [docs/report.md](docs/report.md).

**Ops**
- **op** - something your program does, marked with a **label**.
- **coarse op** - each execution is timed. **Fine op** - calls are counted, time is sampled. See [Fine or
  coarse?](#fine-or-coarse)
- **execution** - a coarse op running once. **Call** - a fine op running once.
- **parent op, child op, fork** - see [Child ops and forks](#child-ops-and-forks). A fork's **origin** is the op that
  started it.
- **root op** - an op inside no other op.
- **strand** - a logical thread: one line of work, done step by step, on whatever threads it runs. See [What a strand is](#what-a-strand-is).

**Time**
- **wall time** - time as a clock on the wall measures it. **Active time** - wall time without the pauses.
- **thread-time** - the time of all threads added up, running or blocked. It is not CPU time.
- **own time** - an op's time without its child ops. The time of its forks was never part of it.
- **off thread** - an op is open, but no thread works on it: it waits for a reply, or for a free thread.
- **tick** - one look of the sampler at all threads, and the time until the next: 1 ms by default.

**Runs**
- **run** - one measurement, from `start()` to `stop()`. **Profile** - several runs of the same thing, in one folder.
  See [Why several runs](#why-several-runs).
- **interval** - the range where the true value lies, with 95% certainty.
- **certain, loose, unknown, small** - how a figure is written, see [Brief and full view](#brief-and-full-view).
- **diff** - two profiles compared, see [Comparing two versions](#comparing-two-versions).
- **tag** - a name and a value you set on a run, see [Tags and setup](#tags-and-setup).

**The report**
- **wall table, own table** - see [The two tables](#the-two-tables).
- **basis** - the columns that are always there: time, share, how many times, the cost of one.
- **lens** - more columns, for one kind of problem. See [Lenses](#lenses).
- **view, filter, sort** - which columns and which rows you see, and in which order. See [Brief and full view](#brief-and-full-view),
  [Filtering rows](#filtering-rows) and [Sorting rows](#sorting-rows).
- **warning, failure** - a figure may be off; the run is no result. See [Warnings and failed
  runs](#warnings-and-failed-runs).

## Contribution

Pull requests are not accepted. Bug reports and ideas are welcome in Issues.

## Licence

Apache License 2.0. See [LICENSE](LICENSE).
