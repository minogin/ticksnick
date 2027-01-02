# The report, part by part

This is a reference: look up here what one part of a report means. How to use TickSnick, with examples, is in the
[README](../README.md), and what to do about what you find is in [Making your application
fast](../README.md#making-your-application-fast).

- [The wall table](#the-wall-table): its rows, its columns, ops with several parents
- [The own table](#the-own-table): its rows, its columns
- [How figures are written](#how-figures-are-written): certain, loose, unknown, small, with one run and with two
- [The diff](#the-diff): how changes are written, what else is different
- [Warnings](#warnings): each one, and what to do
- [Failed runs](#failed-runs)
- [The lines above the tables](#the-lines-above-the-tables)
- [Views](#views), [filters](#filters), [sorts](#sorts)

Columns come in groups. **Time, Share, Work** and **Cost** are always shown. **Concurrency, Parallelism, Memory** and
**Latency** are [lenses](../README.md#lenses): you see them when you open them, or in the full view.

Under each table the report has a list that explains, in one line each, every column, mark and form of figure in it.

## The wall table

`NESTED WALL TIME` is a tree. Each op stands under the op it ran in, and its figures cover only the executions at that
place. An op that ran in two places has two rows. The table is sorted by `Wall`, marked `v`.

In this example a `batch` starts ten `request`s and waits for them. Each request sends three `statement`s to a database
and waits for the replies on no thread:

```text
-------------------------------+--------+----------+-------------------------+--------+----------------------------------------+----------------------------------
NESTED WALL TIME               |  Time  |  Share   |          Work           |  Cost  |              Concurrency               |            Parallelism
Op                             | Wall v | % parent | Executions   Per parent |   Mean | Concurrent   Waiting   Wait efficiency | Thread load   [Running   Blocked]
-------------------------------+--------+----------+-------------------------+--------+----------------------------------------+----------------------------------
batch                          |  1.25s |          |         20              | 62.6ms |        1.0       41%               85% |         2.1        1.1        1.0
  - unlabelled                 |  1.25s |     100% |                         |        |                                        |         1.0      <0.01        1.0
  > request                    |  1.24s |          |        200           10 | 46.4ms |        7.5       85%              100% |         1.1        1.1        0.0
    > statement                |  1.13s |          |        600            3 | 41.4ms |        2.9       98%                   |        0.07       0.07        0.0
      - off thread             |  1.10s |      98% |                         |        |                                        |
      - unlabelled             | 27.2ms |       2% |                         |        |                                        |         1.0        1.0        0.0
    - off thread               |  1.13s |      91% |                         |        |                                        |
    - unlabelled               |  109ms |       9% |                         |        |                                        |         1.0        1.0        0.0
-------------------------------+--------+----------+-------------------------+--------+----------------------------------------+----------------------------------
```

### Its rows

| row | what it is |
|---|---|
| `op` | a coarse op. Under another op: a child op, which ran inside it |
| `- op` | a fine op that ran inside the op above it, coarse or fine |
| `> op` | a [fork](../README.md#child-ops-and-forks): it ran beside the op above it, on a strand of its own |
| `- unlabelled` | the op's own time on a thread, in no child op. Under a fine op: its time in none of the fine ops inside it |
| `- off thread` | the op's own time on no thread: it waited for a reply, for a free thread, or for its thread to come back from another strand mounted over it |
| `- paused` | the op's own time while the JVM had stopped every thread, mostly for garbage collection |
| `> unlabelled` | what the op's forks did in no op, such as a coroutine that a library started inside your op |
| `x, deeper than 16, not followed` | the tree is followed 16 levels deep. Deeper executions of `x` are gathered here, at the top of the tree |
| `slowest:` | the longest executions with their [keys](../README.md#naming-the-slowest-executions), at most 5. Latency lens |

- **The rows marked `-` right under a coarse op add up to its own time,** the time outside its coarse child ops. They are sampled and
  `Wall` is timed, so the sum may be a few percent off.
- **A platform thread that waits is `- unlabelled`, not `- off thread`.** In the example, `batch` holds its thread the whole time
  only to wait for the requests: its `- unlabelled` row has 1.0 `Blocked`.
- **A virtual thread that waits is `- off thread`,** like a coroutine: for a reply, or for a free core. Before Java 24 one that
  waits inside `synchronized` keeps its platform thread, and reads `Blocked`.
- **A fork without a coarse op** has a `>` row for each fine op it ran.
- **Every op you labelled has its row,** however small. For fewer rows, use a [filter](#filters).
- **Text in brackets after the name** is a fact about the row: `(2 parents)` means that the op has two rows in the tree,
  mostly because it ran in two ops. An op that also calls itself counts in the same way. `(2 of 3 runs)` means that only
  two of the runs have this row, and its figures come from those two. For a fine op in this table, the third run counts
  as 0.

### Its columns

**Always shown**

| column | what it is |
|---|---|
| `Wall` | the op's part of its root op's wall time. Executions that ran at the same time share that time, here and in the ops above |
| `% parent` | `Wall` as a share of the parent op's `Wall`. Empty for a root op and for a fork |
| `Executions` | how many times the op ran at this place. For a fine op, its calls. Counted, not sampled |
| `Per parent` | executions for each execution of the op above. Use it to compare runs of different length |
| `Mean` | the length of one execution, on average |

**Concurrency lens**

| column | what it is |
|---|---|
| `Concurrent` | how many executions were open at once, on average, under one execution of the op above, on a thread or not. Under 1.1 it reads 1.0 |
| `Waiting` | the share of the op's time when nothing under it ran: the op, its child ops and its forks all waited |
| `Wait efficiency` | 100%: the forks all waited together. Less: some waited one after another. Two in turn read 50%, five 20%. Empty if no fork waited |

- **`Wait efficiency` is the longest wait of one fork, divided by the time when any of them waited.** It cannot know
  whether one fork needs the result of another, so 100% may be out of reach.
- **It does not say why forks waited in turn.** Either your code started them one after another, or they stood in line
  for a free thread. If all threads of the pool are `Running`, see the Parallelism lens, it is the second.

**Parallelism lens**

| column | what it is |
|---|---|
| `Thread load` | how many threads were inside the op at once, on average over its time: `Running` and `Blocked` together |
| `Running` | of those, the threads that ran or were ready to run |
| `Blocked` | of those, the threads that waited: for a lock, for another task, in a sleep |
| `Fork work` | how long threads worked in the ops of the op's forks, added up over the threads, for one execution on average. Its own work is not in it. `?` if more than 1% of the forks waited on no thread, changed threads, had another strand mounted over them, or were still open when the op closed |
| `Busiest thread` | of `Fork work`, the part of the thread that did the most, found in each execution. Near `Mean`: that thread is what the op waited for. Far over `Fork work` / the number of threads: the work was shared out unevenly |

- **`Thread load` is not a speedup.** It also counts threads that only wait.
- **On a row marked `-`** it is for one execution, during that part only. So a fork that has 4.0, because four
  executions ran at a time, can have a `- unlabelled` row with 1.0.
- **`Running` may be too high.** For the JVM, a thread that waits for a free core or inside a native call, such as a
  socket read, is running too. A warning says how far off it can be.

**Memory lens**

| column | what it is |
|---|---|
| `Paused` | how long the JVM stopped every thread while the op was open. A pause counts in every op it interrupted, not in the one that caused it |
| `Allocated` | the bytes that all executions of the op allocated |
| `Per execution` | the bytes for one execution, on average |

- **`Allocated` and `Per execution` need `allocations = true`,** see [Settings](../README.md#settings).
- **Allocated is not held.** An op can allocate gigabytes and keep none of it. What it costs is the work of the garbage
  collector.
- **`?`** means that some of the work ran on a virtual thread, where the JVM does not count.
- The first execution at a place includes a few KB of TickSnick's own. That matters only for an op that allocates very
  little.
- An execution that was open at `start()` or at `stop()` misses a part of what it allocated.

**Latency lens**

| column | what it is |
|---|---|
| `p50` | half of the executions took no longer than this. Needs 2 executions in a run |
| `p90` | 90% of the executions took no longer. Needs 10 |
| `p99` | 99% of the executions took no longer. Needs 100 |
| `Max` | the longest execution |

Percentiles are exact up to 2,624 executions, and within 0.8% above that. With several runs, each is the mean of the
runs' percentiles, and `Max` the mean of the runs' longest.

### Whose work a column holds

| columns | hold |
|---|---|
| `Executions`, `Per parent`, `Concurrent` | the op's own executions |
| `Wall`, `% parent`, `Mean`, `Paused`, `p50` to `Max` | the op with its child ops |
| `Fork work`, `Busiest thread` | the op's forks alone |
| `Waiting`, `Wait efficiency`, `Thread load`, `Running`, `Blocked`, `Allocated`, `Per execution` | the op with its child ops and its forks |

So in the example, `batch` has a `Thread load` of 2.1: its own thread, which waits, and on average 1.1 threads that work
on its requests.

### Fine ops in this table

- Their calls are counted, but their time is sampled. `?` for the time means that the op was called here, but too
  briefly to be seen.
- Their `Mean` is the time divided by the calls. No single call was timed.
- **A fine op with others inside it has its whole time,** and a row under it for each of them:

```text
time steps                     |  1.91s |          |          2              |  957ms
  - move agents                |  1.26s |      66% |    420,000      210,000 | 3.00us
  - events after step          |  648ms |      34% |    420,000      210,000 | 1.54us
    - event to text            |  260ms |      40% |                         |
    - handle events            |  200ms |      31% |                         |
    - unlabelled               | 95.2ms |      15% |                         |
    - wait for events          | 92.7ms |      14% |                         |
```

- The rows under it add up to it, and `% parent` is their share of it. `- unlabelled` is its own time.
- Calls are counted by coarse op, not by the fine op around them. So a row inside a fine op has no `Executions` and no
  `Mean`: see `Calls` in the own table. An op that ran both inside another fine op and outside it has `?` in its outer row.
- An op that calls itself is one row. Fine ops are followed 7 deep.

### Ops with several parents

An op that ran in more than one op is summed up once more under the table:

```text
-------------------------------+--------+----------+-------------------------+-------
NESTED WALL TIME               |  Time  |  Share   |          Work           |  Cost
Op                             | Wall v | % parent | Executions   Per parent |   Mean
-------------------------------+--------+----------+-------------------------+-------
batch                          |  1.14s |          |          1              |  1.14s
  plan                         |  986ms |      87% |         10           10 | 98.6ms
    - rule                     |  680ms |      69% |      3,400          340 |  200us
    - visit (2 parents)        |  206ms |      21% |      1,000          100 |  206us
    - rare (2 parents)         | 99.3ms |      10% |        500           50 |  199us
    - tiny                     | <9.9ms |      <1% |         20            2 |  201us
    - unlabelled               | <9.9ms |      <1% |                         |
  cleanup                      |  150ms |      13% |         10           10 | 15.0ms
    - visit (2 parents)        |  100ms |      67% |        100           10 | 1.00ms
    - unlabelled               | 47.1ms |      31% |                         |
    - rare (2 parents)         |      ? |        ? |         10            1 |      ?
-------------------------------+--------+----------+-------------------------+-------
Under multiple parents - each op here is summed over all its parent ops
Op                             | Wall v |   % root | Executions              |   Mean
  - visit                      |  306ms |      27% |      1,100              |  278us
  - rare                       | 99.3ms |       9% |        510              |  195us
-------------------------------+--------+----------+-------------------------+-------
```

`visit` took 206 ms in `plan` and 100 ms in `cleanup`, 306 ms in all. `% root` is its share of the root op, here
`batch`. If there are several root ops, it is the share of all of them together.

### The flat wall table

`render(wallFlat = true)`, or `--wall-flat`, prints the wall table without the tree: one row for each op, summed over every
place it ran in, as in the block above. This is the same run, sorted with `--sort wall.executions`:

```text
-------------------------------+--------+--------+--------------+-------
WALL TIME                      |  Time  | Share  |     Work     |  Cost
Op                             |   Wall | % root | Executions v |   Mean
-------------------------------+--------+--------+--------------+-------
- rule                         |  680ms |    60% |        3,400 |  200us
- visit                        |  306ms |    27% |        1,100 |  278us
- rare                         | 99.3ms |     9% |          510 |  195us
- tiny                         |  <11ms |    <1% |           20 |  201us
plan                           |  986ms |    87% |           10 | 98.6ms
cleanup                        |  150ms |    13% |           10 | 15.0ms
batch                          |  1.14s |        |            1 |  1.14s
-------------------------------+--------+--------+--------------+-------
```

- **The rows do not add up.** The time of `rule` is in `plan` too, and the time of `plan` in `batch`.
- `op` is a coarse op and `- op` a fine one. There are no rows for the time in no op, such as `- unlabelled`: see the tree.
- `% root` stands in place of `% parent`. It is empty for a root op, and for an op that ran in a fork.
- There is no `Per parent` and no `Concurrent`: both are about one parent op.
- **An op inside another fine op has its `Executions` and `Mean` here,** which the tree cannot give.
- In a diff an op is matched by its name.

## The own table

`OWN THREAD-TIME` has one row for each op, wherever it ran, with only its **own** time: without its child ops and
without its forks. The time is summed over all threads, and the table is sorted by it. There is an example in [The two
tables](../README.md#the-two-tables).

### Its rows

| row | what it is |
|---|---|
| `op` | a fine op |
| `op *` | a coarse op, or a fine op with other fine ops inside it. Its whole time is in the wall table |
| `(no op)` | the time of threads that were in no op |
| ``- after `op` `` | the part of `(no op)` on threads whose last coarse op was this one, until their next. Summed over the threads, as every time in this table |

- **TickSnick knows a thread from its first op or strand on,** until the thread ends. A thread that never calls
  TickSnick is in no row, not even in `(no op)`.
- **The rows under `(no op)` say where in your code to look:** 1.2 s after `task` is what threads did between the end of a `task` and their next
  coarse op. The three with the most time have a row each and the others share one; `--view full` has them all. With `(no op)` under 5% of the time
  there are none. `after no coarse op` is for threads that have closed none yet, or that use only fine ops.
- **`(no op)` with much `Running`** is work that you have not labelled. With much `Blocked`, it is threads that have
  nothing to do.
- **0** for an op marked `*` means that all of its time was in child ops, or that it only waited on no thread. **`?`** means
  that the op was called, but never seen in a sample. An op that was never called has 0 calls.

### Its columns

**Always shown**

| column | what it is |
|---|---|
| `Thread-time` | the time that threads spent in the op, running or blocked, without pauses. It is not CPU time |
| `Thread-time%` | its share of the thread-time of all threads |
| `Calls` | how many times the op was called. Counted, not sampled |
| `Thread-time per call` | `Thread-time` divided by `Calls` |

**Concurrency lens**

| column | what it is |
|---|---|
| `Off thread` | how long the op's executions were on no thread, summed over them. Only for coarse ops |

**Parallelism lens**

| column | what it is |
|---|---|
| `Wall-time` | how long at least one thread was in the op |
| `Thread load` | how many threads were in it at once, on average, while there was any |
| `Running`, `Blocked` | the two parts of `Thread load`, as in the wall table |
| `Peak threads` | the most threads that one sample saw in the op. There may have been more between two samples |
| `Running time`, `Blocked time` | the two parts of `Thread-time`. Sort by `own.runningTime` to see first what keeps the processors busy |

**`Thread load` can differ between the two tables.** The wall table takes it over the whole time an execution was open,
with child ops, forks and waiting on no thread. This table takes it only over the op's own time on a thread.

**Latency lens,** only for fine ops

| column | what it is |
|---|---|
| `Long calls` | how many calls took longer than one tick, 1 ms by default |
| `Long time` | the thread-time in those calls |
| `Longest` | the longest of them |

A short op with a few long calls often has a lock, a growing table or a pause in it. `?` means that there were so few
that pauses and the system's scheduling could explain them all.

### The line `Sampled`

Under the table a line says how many samples its times come from. Sampling alone makes a figure uncertain by about one
divided by the square root of its samples: 100 samples give 10%, 10,000 give 1%. That is one standard error. The range
that holds the true value with 95% certainty is twice as wide.

## How figures are written

The interval is explained in [Why several runs](../README.md#why-several-runs). How wide it is decides how a figure is
written:

| | brief view | full view | when |
|---|---|---|---|
| **certain** | `408us` | `408us +-7.1%` | the interval is within 20% of the figure |
| **loose** | `2.6..7.2s` | the same | it is wider: the two ends of the interval |
| **unknown** | `?` | the same | it is as wide as the figure itself, or too little was measured |
| **small** | `<1%`, `<13ms` | the same | all of it is under 1% of what it is a part of. It is practically 0 |

- **Small** is measured against the whole that the figure is a part of, such as the parent op's `Wall` or `Allocated`,
  the op's own time, one thread, or the active time of the run. A figure that is not a part of anything, such as `Mean`,
  is never small.
- **An empty cell** means that the column says nothing about this row. **0** is a real zero.
- **For a percentage** the interval is in percentage points: `53% +-0.4pp`.
- **`+-<0.1%`** is an interval that is not 0, but too narrow to print. In the full view, a figure without an interval is
  the same in every run.

**With one run** no figure has an interval. All of them look certain, so a line above each table says that they may not
be. **With two runs** the intervals are so wide that most figures are loose or unknown, and a line says that too. From
three runs on they become useful.

The interval is a 95% interval by Student's t, and each run counts as one sample.

## The diff

A diff has the same tables, rows and columns. In the wall table an op is matched by its place in the tree, in the own
table by its name. The own table is sorted by the change. A [sort](#sorts) changes the order of either.

In the brief view, a row is one line, as in [One round, from start to end](../README.md#one-round-from-start-to-end). In
the full view it is three: before, after, and the change:

```text
-------------------------------+--------------+--------------+-------------------------+---------------
NESTED WALL TIME               |     Time     |    Share     |          Work           |     Cost
Op                             |       Wall v |     % parent | Executions   Per parent |          Mean
-------------------------------+--------------+--------------+-------------------------+---------------
page                           | 2.48s +-0.3% |              |         20              |  124ms +-0.3%
                               | 1.24s +-1.4% |              |         20              | 61.8ms +-1.4%
                               |    -49..-51% |              |          =              |     -49..-51%
```

### How changes are written

| form | what it means |
|---|---|
| `-40%` | it moved, by about this much |
| `-20..-36%` | it moved, by something in this range. The end that is nearer to zero comes first |
| `0.3..-23%` | it went down, most likely. One end is a little above zero |
| `=` | it did not move: the sides are equal, or the interval has zero in it and is within 5% of before |
| `?` | unknown: it may be only noise, or one side is `?` itself. More runs may tell |
| empty | the op has no such figure on one side, or before was practically 0, and no percentage says how much more it is |
| `+10pp` | percentage points, for a column that is a share: from 14% to 20% is 6pp |

- **A change counts as moved** when at most 20% of its interval is on the other side of zero, however small the change
  is. So `-1.0%` is a real change, but one that hardly matters.
- **The brief view writes one number** if the interval is within 20% of the change, or if the whole interval is within
  5% of before.
- **With one run on a side** a change has no interval. A line above each table says so.
- **The interval of a change** is a 95% interval by Welch's t.

### What to check in a diff

- **`Executions` and `Calls` should be `=`.** Then both sides did the same work, and a change in time comes from the
  code.
- **`CPU clock`** is the mean of each side. If the two differ by more than 15%, a warning says so: then the times cannot
  be compared, but the shares can.
- **`Tags`** lists every tag, with `=` where the sides agree. **`Setup`** lists only what differs.
- **A row that only one side has** shows that side, and no change. `(3 parents, 3 -> 0 runs)` means that all three runs
  before had it, and none after. In the own table, an op that is no longer called has `Calls` at -100%.

## Warnings

Warnings stand at the top of the report, the worst first. After ten, the report only says how many more there are. Each
one says what happened and what to do. With several runs, `(2 of 4 runs)` at the end says how many of them have it.

### Figures that are missing or wrong

| warning | why | what to do |
|---|---|---|
| `entered and not exited before stop()` | an `enterFine` had no `exitFine`, so the time after it went to that op | put the `exitFine` in a `finally` |
| `threads were not sampled` | there were more than 1,024 platform threads at once, or very many short ones: a place becomes free about a second after its thread ends. The time and the executions of the others are missing | use fewer threads, or call `Profiler.release()` on a thread that is done with its ops |
| `executions were still open at stop()` | they are left out of the op's figures | stop after the work is done. In a running server a few are normal |
| `came from tasks still working within an op after it ended` | the op did not wait for its tasks, and their time after its end is left out | wait for the tasks inside the op |
| `Allocated: not shown` | this JVM cannot count bytes per thread | use HotSpot |
| `virtual threads read as running, they only waited for a free core` | this Java does not say which virtual threads have a core, so `Running`, `Thread load` and `Peak threads` are too high | start the program with the flag it names |
| `Allocated: not counted on virtual threads` | the JVM does not count there | run that work on platform threads |

### Limits of the whole run

| warning | why | what to do |
|---|---|---|
| `Runs: only 1` | without a second run no figure has an interval | make at least 3 runs |
| `Runs: ... shared a JVM` | such runs are too much alike, so the intervals are too narrow | start a new JVM for each run |
| `Runs: they differ in ...` | the folder mixes runs with different tags or setup | put them into separate folders |
| `CPU clock: ran at 155%..216%` | the CPU changed its speed, and the times with it. Shares are still right | turn turbo off, or see [Why several runs](../README.md#why-several-runs) |
| `CPU clock: not measured` | the system does not give it, as on macOS | compare several runs |
| `Cores: too few for ...` | more of your threads wanted to run than there are cores, less the one the sampler keeps busy. A thread that waits for a core looks like one that works, so times are too long. Threads that wait for a reply or a lock do not count | run fewer threads, or read only the ops it does not name |
| `Thread-time%: may be off by up to ...` | some threads that the JVM calls running waited for a free core, or in a native call | run fewer threads, or label the wait. The second line says which |
| `of its Runnable time was not on a CPU` | the op waits in a native call, such as a socket read | label that call |
| `Runnable time: not checked against CPU time` | the CPU time could not be read, so `Running` may include waiting | |
| `Paused: ... are counted as work` | some pauses could not be told from work | |
| `Paused: not measured with wait = ...` | only `SPIN` can tell a pause from a late tick | start with `wait = SPIN` |
| `Sampler: it ran late` | the sampler found no free core, so times are less exact | leave it a core: run fewer threads |
| `The labels ... may add as much as ...` | the labels themselves cost more than 1% of the work inside them | use fewer labels, around larger pieces of work |

### Labels in the wrong place

| warning | why | what to do |
|---|---|---|
| `its calls are shorter than the recommended 50ns` | the label is a visible part of the op's time. Only for an op with 1% of all thread-time or more | label the loop around the calls, with `times = n`, or remove the label |
| `its executions ... are shorter than the recommended 3.0us` | the op is too short to be timed one by one | register it fine |
| `timing its executions costs ... of the run` | they are too short and too many | register it fine, or label a batch of them |
| `it waited on virtual threads for ...` | a fine op waited, for a lock or a reply. The wait is in the `- off thread` row of the coarse op around it, not in the fine op's | register it coarse |
| `of its time is in calls longer than ...` | a fine op has long calls, and its time per call hides them | register it coarse |
| `of the fine ops' time ... ran inside no coarse op` | often a task on another thread that TickSnick cannot tie to your op | make a [strand](../README.md#tasks-started-inside-an-op) for the task. If no coarse op should be there, it is fine |
| `caught inside more fine ops than ...` | fine ops are followed 7 deep. Deeper than that, the outermost ones miss the time | nest fewer fine ops |
| `at the top of a coroutine pool thread` | a coroutine was started without `TickSnick` in its context | add it, see [Coroutines](../README.md#coroutines) |
| `runs both nested in ... and as a fork of it` | the op was started in two ways, so it has two rows | if it is the same work, start it in the same way |
| `has no row in the wall table` | a bug in TickSnick | please report it |

### Only in a diff

| warning | why | what to do |
|---|---|---|
| `CPU clock: ... between the sides` | a change in time may come from the CPU and not from your code | make the runs of both sides again, in turns |
| `Allocated: counted on one side only` | counting makes that side a little slower | count on both sides, or on neither |

### The recommended limits

The limits depend on how fast your CPU runs, so TickSnick measures them during the run, in **bodies**: a body is a small
fixed piece of work. It takes about 25 ns on a recent CPU with turbo on.

- **A fine op** should take at least 2 bodies.
- **A coarse op** should take at least 100 bodies. Each registered fine op adds 0.48 bodies to that, and `allocations =
  true` adds 29. Where `System.nanoTime()` is slow, the limit is higher.
- The limit in a warning is rounded up. An op below it is still measured. A fine op is only named if it was called often
  enough to be sure.

## Failed runs

A run fails when a label was closed in the wrong place, or when the sampler broke, because its figures would be false.
The report opens with `FAILED` and says what went wrong. The run is saved, but its profile leaves it out. If no run is
left, there is nothing else in the report.

The usual causes:

- an op was closed that was not the last one open in its strand;
- a fine op was still open when its strand left the thread;
- a fine op was open while a strand came onto its thread or left it, such as a suspend call in a fine op;
- two threads worked on one strand at the same time.

See [The rules of strands](../README.md#the-rules-of-strands).

## The lines above the tables

```text
Setup         Java: 21.0.12.1; JVM: OpenJDK 64-Bit Server VM; OS: Windows 11 amd64; CPU: Intel64 Family 6 Model 197 Stepping 2, GenuineIntel; Processors: 16; Heap: 512 MB; GC: G1; Flags: -Xmx512m; Sampling: 1.00ms; Wait: SPIN; Allocated: counted
              run  file                          wall time   CPU clock
              1    2026-12-25T16-17-44.tsr           4.26s        197%
Wall time     4.26s = 4.22s active + <43ms paused (<1% of the wall time, in 30 pauses, the longest 8.41ms)
Cores         Of 16 processors, on average 0.92 ran the profiled threads and 1.01 ran everything else: the sampler 0.97, JIT 0.03, GC 0.01 (0.01 of it in pauses); threads waited for a core 0% of the time
Sampling      A sample every 1.0ms. To hold that pace, the sampler occupies one of the 16 processors
```

| line | what it says |
|---|---|
| `Runs` | how many runs there are, and the name of their folder |
| `Tags` | what you said about the run, see [Tags and setup](../README.md#tags-and-setup) |
| `Setup` | what TickSnick read by itself. Where the runs differ, their values |
| the list of runs | each run's file, wall time and CPU clock. A run that stands out makes every interval wider |
| `Wall time` | the length of the session: active time, and the time the JVM had stopped every thread |
| `Cores` | how many cores were busy on average: with the threads that use your labels, and with everything else in the process. Then how much of the time more of those threads wanted a core than there were cores for them, so that some waited. Missing in a very short run |
| `Sampling` | how often samples were taken, and what the sampler needs for that |
| `Diff` | in a diff, the two folders. The other lines then have both sides, and `Wall time` has `Active` and `Paused` below it |

- **`CPU clock`** is a share of the CPU's base speed. With turbo it is over 100%. `?` means that it could not be read,
  as in a very short run. Some systems give it in MHz.
- **`Sampling`:** with 4 or more processors the sampler keeps one of them busy, to be on time. With fewer it sleeps
  between two samples, which makes the ticks longer and less regular. The setting is `wait`, see
  [Settings](../README.md#settings).

## Views

What the views are for is in [Brief and full view](../README.md#brief-and-full-view). They show the same figures.
The brief view leaves out:

- the lenses you did not open, with the `slowest:` rows of the Latency lens. A line above each table names them;
- the interval of a certain figure;
- in a diff, the three lines for each row. It has one instead.

In the brief view of a diff, `Time`, `Share` and the lenses show `before -> after` and the change. `Work` and `Cost`
show only the change.

With `unicode = true` the report uses `±`, `µs` and `→`, and in a diff an arrow up or down stands before each change
that moved.

### The view for an AI agent

`--view ai` has the figures of every lens, without tables. An op is one line: its main figures, always in the same order, and
after them the facts that are not usual, each after its name in lower case:

```
put  8.20s +-5.0%  20.5%  10,000,000  820ns +-5.0%   blocked time 5.20s  thread load 1.90
```

What it leaves out follows rules, so a missing fact is an answer too:

- **`blocked time`, `off thread`, `paused`, `waiting`:** under 1% of this op's own time.
- **`p50`, `p90`, `p99`, `max`:** within 2x of the op's mean, or the op ran too few times for one.
- **`thread load`, `concurrent`:** 1.
- **A whole row:** its time is under 1% of its parent op's, or in the own table of the active time. Such rows are one line with
  their names and counts.

The words it used are explained on top. `Per parent`, `Wall-time` and `Peak threads` are only in the full view. A filter and a sort work
as in the other views; the lenses do not apply.

Its diff writes what moved and the ops around it. Ops that did not are named in one line, and an op that is gone or new says so.

## Filters

The conditions are in [Filtering rows](../README.md#filtering-rows). In detail:

- **A figure passes when either end of its interval does.** `wall.time >= 5ms` shows `2..6ms` and hides `2..4ms`.
- **In a diff, a row passes when either side does.** `wall.time >= 5ms` shows `2ms -> 6ms`.
- **`change(wall.time)` looks at the interval of the change.** So an unknown change, `?`, passes if one end of its interval
  does, and it is often wide enough. An op that only one side has does not pass.
- **An op stays while one of its child ops passes,** so that you can still read the tree.
- **Nothing disappears silently.** A line above the table says how many rows are left out, not counting those below
  them, and each op ends with the names of the rows it hides: `not shown: via (with 5 rows below it)`. The own table and the
  flat wall table name them at the end.
- **A condition is for the table it names.** The other one stays as it is, and its line says so. So does a table that does
  not have the column, such as `Allocated` in a run that did not count it.
- **The column of a condition is shown** even if its lens is closed. So is the column of a sort.

## Sorts

The keys are those of the filters, one for each table: see [Sorting rows](../README.md#sorting-rows). In detail:

- **The largest is first,** and `v` marks the column. An unknown figure, `?`, comes after the known ones, and an empty cell
  last. A loose figure counts by its middle.
- **In the tree** the rows under one op are sorted. In the own table and the flat wall table, all rows are.
- **In a diff** a column is sorted by its figure after, or before for an op that is gone.
- **`change(wall.time)` sorts by how much it changed,** up or down, in time and not in percent: `1s -> 2s` comes before
  `1ms -> 5ms`. An op that only one side has counts with its whole figure.
- **A sort that a table cannot do** leaves it as it is, and a line above the table says why.
