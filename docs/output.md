# Reading the report

TickSnick prints three kinds of report:

- **One run**: `Profile.load(folder).render()` on a folder that holds one saved run.
- **Several runs**: the same call on a folder of several runs. Each figure is the mean of the runs,
  with its 95% interval.
- **A diff**: `Profile.diff(before, after)` on two folders.

Each is brief by default; "Two views" below.

**A cell holds a figure, `?` or nothing.** `?` is a figure that exists but TickSnick does not know:
it could not measure it, or measured too little of it to say - a p90 with under 10 executions, a label
never sampled where it was called, a figure whose interval is as wide as the figure itself, long calls
within the noise, `Allocated` on a diff's side that did not count it. More runs, more executions or another setup would give it. A blank cell holds nothing:
the column does not apply to the row, as a root op's `Per parent` or a coarse op's `Long calls`. A 0 is a
figure that is zero for certain: `Paused` 0 where no pause fell, `Blocked` 0.0 where no thread was
blocked, `Long calls` 0 where no call was long. A usual figure prints too: `Per parent` 1, `Concurrent` 1.0.

The examples come from a program that resolves Java classpaths over the Maven Central dependency
graph, for the 30,931 roots of `org.apache`. It runs three batches of about 18 s each. A batch hands each
root to a pool of four threads, where it runs beside the batch, as a fork. Its coarse labels are `runBatch`,
`resolveRoot`, `resolve`, `select`, `via` and `reach`; the rest are fine labels.

## Two views

Every report comes in two views of the same figures:

- **Brief**, the default: the everyday look. The tables show the basis - each op's time, its
  share, how many times it ran and the price of one - and the lenses opened, and name the ones left out.
  A lens is opened by name: `render(lenses = setOf(Lens.LATENCY))`, the same on `Profile.diff`, or
  `--lens latency` on the command line, once for each lens.
- **Full**: every lens and every interval, and a diff three lines a row. `render(view = View.FULL)`,
  `Profile.diff(before, after, view = View.FULL)`, or `--view full` on the command line.

A view only leaves out, so the brief view never says what the full one contradicts. The brief one drops a
certain figure's interval, the header lines' included, and writes a certain or small change as one value;
nothing else differs. The sections after this one show the full view, since it has every column.

The brief view of a report over three runs:

```
NESTED WALL TIME - Each execution is timed from its start to its end, with the child ops that ran in it. An op is placed under its parent op. A pause counts in every op it interrupted. Each figure is the mean of the runs, with its 95% interval
Lenses not shown: Concurrency, Parallelism, Memory, Latency - open one with --lens; --view full shows every lens and every interval
-----------------------------------+--------+----------+--------------------------+-------
NESTED WALL TIME                   |  Time  |  Share   |           Work           |  Cost
Op                                 | Wall v | % parent |  Executions   Per parent |   Mean
-----------------------------------+--------+----------+--------------------------+-------
runBatch                           |  53.9s |          |           3              |  18.0s
  > resolveRoot                    |  53.9s |          |      92,793       30,931 | 2.32ms
    resolve                        |  53.9s |     100% |     278,379            3 |  772us
      select                       |  28.5s |      53% |     278,379            1 |  408us
        - merge                    |  9.62s |      34% | 199,202,004          716 |  193ns
        - onCentral (3 parents)    |  8.00s |      28% | 200,648,304          721 |  159ns
        - visit (3 parents)        |  4.71s |      17% | 199,202,004          716 | 94.3ns
        - passedOn (3 parents)     |  1.62s |       6% |  77,573,094          279 | 83.1ns
        - dependencies (3 parents) |  1.20s |       4% |  77,573,094          279 | 61.5ns
        - unlabelled               |  858ms |       3% |                          |
      via                          |  18.0s |      33% |     278,379            1 |  258us
```

- **The basis** is four groups of columns, each a question: **Time** (`Wall`, `Thread-time`), how long;
  **Share** (`% parent`, `Thread-time%`), which part dominates; **Work** (`Executions`, `Per parent`,
  `Calls`), how many times; and **Cost** (`Mean`, `Thread-time per call`), the price of one. The other
  groups are **lenses**, each a kind of problem: Concurrency (how many ran at once, how much of the time
  something ran or everything only waited, and how well its forks' waits overlap), Parallelism (threads, running or blocked), Memory (pauses and allocation) and Latency (percentiles, `Max`, long calls). Each table says right under its heading what its view leaves
  out and what the full view is: `Lenses not shown: ... - open one with --lens; the full view, every lens
  and every interval, is --view full`; with every lens open, `All lenses shown; ...`; in the full view,
  `This is the full view, ...`, with the way back. In both views each group is named over its columns,
  and the groups come in this order, the basis first. The table's own name, `NESTED WALL TIME` or
  `OWN THREAD-TIME`, stands in the corner over `Op`: the two tables share their groups, and the corner says which
  one the columns belong to.
- **A certain figure is written without its interval:** `53.9s`, where the full view writes `53.9s
  +-7.5%`, in the tables and on the header lines alike: `Wall time 77.0s = ...`. It is usable as
  one value. A loose figure keeps its range, as `resolveRoot *`'s `Thread-time per call`, `570..960ns`, and an
  unknown one is `?`, as in the full view.
  So the form alone says how sure a figure is: plain is certain, a range loose, `?` unknown. A figure
  written `<1%` or `<13ms` is small, practically 0 ("Several runs"). One run prints plain too, so the line over each
  table says it may not be certain, and the list under it has no line for a certain figure; two runs get a line of their own ("Several runs").
- **Left out with the lenses:** the `slowest:` lists, which Latency opens, and the lines on their columns in
  the list under a table.
- **The list under each table** explains what the table shows and nothing else: each form its figures are written in,
  each mark of its rows, each column, a line for each.

The brief view of a diff is one line a row, here on the same workload, before and after a change to the
code:

```
OWN THREAD-TIME - Each op's own time, in thread-time. An op is matched between the sides by its name, and the rows are sorted by the change. Each side is the mean of its runs, and each change has its 95% interval
Lenses not shown: Concurrency, Parallelism, Latency - open one with --lens; --view full shows every lens and every interval
---------------------------+-----------------------------+------------------------------+-------+---------------------
OWN THREAD-TIME            |            Time             |            Share             | Work  |         Cost
Op                         |               Thread-time v |                 Thread-time% | Calls | Thread-time per call
---------------------------+-----------------------------+------------------------------+-------+---------------------
onCentral                  |  73.5s -> 0           -100% |  28.0% -> 0%           -28pp | -100% |
dependencies               |  14.0s -> 30.3s    90..140% |  5.35% -> 15.7%        +10pp |     = |             90..140%
runBatch *                 |  49.5s -> 35.7s   -20..-36% |  18.9% -> 18.5%       -0.4pp |     = |            -20..-36%
merge                      |  38.4s -> 39.4s           ? |  14.6% -> 20.4%   4.4..7.2pp |     = |                    ?
passedOn                   |  15.9s -> 16.4s           ? |  6.04% -> 8.50%   1.8..3.1pp |     = |                    ?
resolve *                  |  3.36s -> 2.98s   0.3..-23% |  1.28% -> 1.54%   0.1..0.4pp |     = |            0.3..-23%
---------------------------+-----------------------------+------------------------------+-------+---------------------
  Figures
    3.4                    certain: its 95% interval is within 20% of it
  Changes
    -40%                   certain: its 95% interval is within 20% of it; or small: under 5% of before
    -20..-36%              it moved: the two ends of its 95% interval, the least first
    =                      it did not move: the same, or within 5% of before
    ?                      unknown: within the noise between runs; more runs would show it
    pp                     percentage points, for a share: from 14% to 20% is 6pp
  Rows
    op *                   a coarse op: only its own time; its whole time is in the wall table above
  Columns
    Thread-time            time threads spent in the op, running or blocked, summed over them, pauses left out; it is NOT CPU time
    Thread-time%           the op's share of all thread-time
    Calls                  how many times the op was called
    Thread-time per call   thread-time of one call, on average
```

- **Time and Share** read `before -> after` and the change, the two sides aligned on the arrow, and so do
  an open lens's columns: they are levels, how parallel or how long the tail, and `Peak threads 2 -> 4`
  says what `+100%` alone does not. **Work and Cost**, the change only. A side is written as any figure is. A
  row on one side only has no arrow: its side alone, in its place; a blank side has no arrow either.
- **A change that moved is one value when it is certain or small:** `+10pp`, `-0.4pp`, with `--unicode`
  `↑10pp` and `↓-0.4pp`, its middle where the full view writes its range. How much exactly changes no
  decision about something under 5% of before. Otherwise it keeps its range, `-20..-36%`. `=` did not
  move and `?` is unknown, as in the full view ("The diff"). A diff's tables end with a key to their
  figures and one to their changes.
- **Every heading is right-aligned** over its column, a `before -> after` column's too.

## One run

```
Runs          1 run of 'naive'. A single run gives no figure an interval

WARNINGS
  Runs: only 1 in 'naive', so no figure has an interval - run at least 3 times
  Thread-time%: may be off by up to 1.56pp - some Runnable time inside labels may have been waiting
      Of that time, 22.6% waited for a free core - run fewer threads; 77.4% waited in I/O, native calls or other programs - label the wait
  CPU clock: ran at 155%..216% during the run - times change with the clock, shares do not; turning turbo off keeps the clock steady
  The labels, mostly `onCentral`, may add as much as 1.91% to the work inside them and 6.10% to the wall time - fewer, larger labels cost less

Tags          step: naive; prefix: org.apache; warmups: 1; batches: 3; threads: 4
Setup         Java: 21.0.12.1; JVM: OpenJDK 64-Bit Server VM; OS: Windows 11 amd64; CPU: Intel64 Family 6 Model 197 Stepping 2, GenuineIntel; Processors: 6; Heap: 18.0 GB; GC: G1; Flags: -Xms18g -Xmx18g -XX:ActiveProcessorCount=6 -XX:ConcGCThreads=1 -XX:G1ConcRefinementThreads=1; Sampling: 1.00ms; Wait: SPIN
              run  file                          wall time   CPU clock
              1    2026-12-10T18-44-35.tsr           74.8s        188%
Wall time     74.8s = 62.5s active + 12.2s paused (16.4% of the wall time, in 54 pauses, the longest 1.95s)
Cores         Of 6 processors, on average 2.70 ran the profiled threads and 2.31 ran everything else: GC 1.41 (0.98 of it in pauses), the sampler 0.83, JIT 0.08
Sampling      A sample every 1.0ms. To hold that pace, the sampler occupies one of the 6 processors
```

### WARNINGS

Every warning is in this one section, right under the report's first line, worst first. If there is
none, the section is absent. At most ten are listed, and the rest are counted.

Each warning says what happened, why it matters and what to do: **its subject, a colon, what
happened, a dash, what it means or what to do**. The subject is a name the report shows (a label in
backticks, a column such as `Thread-time%`, a line such as `Runs` or `CPU clock`), or there is none.
A second line, further in, gives the cause.

The common ones:

- `Runs: only 1 in 'naive', so no figure has an interval` - one JVM cannot say how much the next one will differ. Save at
  least 3 runs into the same folder: two give an interval too wide to say much. A line right over each
  table says the same.
- `CPU clock: ran at 140%..230% during the run` (or `across the runs`) - the CPU's frequency changed, so
  durations drift with it. Shares are not affected. Turbo off holds it still.
- ``The labels, mostly `visit`, may add as much as P to the work inside them and W to the wall time`` - every
  fine call and coarse execution at its budget, against the time the labels hold, and against the run's
  wall time: the most the wall can grow, where the labels sit on the run's critical path. Said above
  1% of the work. Fewer, larger labels cost less.
- `` `visit`: its calls are shorter than the recommended 50ns `` - the label is a visible part of what it
  measures. Label the loop around it, with `op(handle, times = n) { }`. The floor is 2 bodies at the
  run's body, rounded up.
- `` `request`: its executions, 1.20us on average, are shorter than the recommended 3.0us `` - the op is too short
  for a coarse label. Register it fine; the `op` calls stay the same. What raises the floor is named.
- `` `parse`: entered and not exited before `stop()` `` - a label set with `enter` was still open when the
  session stopped, so the time after its missed `exit` may have gone to it. Put `exit` in a `finally`.
- `Thread-time%: may be off by up to 1.10pp` and the `Runnable` warnings - some time inside labels read
  as Runnable may have been waiting, so a share of time may differ from a share of CPU. The second line
  splits it: waiting for a free core (run fewer threads) or in I/O, native calls or other programs
  (label the wait).
- `Paused: 1.85s of pauses, 2.10% of the run, are counted as work in the times below` - GC pauses
  TickSnick could not tell from work.
- `Sampler: it ran late for 282ms, 16.1% of the run` - TickSnick's sampling thread missed its ticks and no GC
  explains it, so it most likely waited for a free core while the program ran on. That time is still counted, from
  fewer samples, so how it splits between ops is less exact. Leave a core free: run fewer threads.
- `Runs: they differ in Heap, so each mean mixes runs that are not alike` - the runs of a folder disagree on a tag
  or the setup, so they are not one profile. Split the folder. It is
  always the last warning.
- `Runs: 2 of 4 shared a JVM` - two sessions of one JVM are not independent, so every interval is too narrow.
- `` `fetch` opened 120 times at the top of a coroutine pool thread, in coroutines TickSnick does not follow `` -
  the figures are right, but each execution sits at the top instead of under the label that started its
  coroutine. Put `TickSnick`, from ticksnick-co, in the context of the scope that starts those coroutines.

Warnings go up. A report over several runs shows each run's own warnings, and the same warning from
several runs is one line ending in `(2 of 4 runs)`, its figures as ranges, `1.04pp..1.29pp`. A diff
shows the warnings of both its profiles, `(2 of 4 runs in 'naive')`.

A run that **failed** is not a warning: a label closed while it was not the last one open in its own
strand, a label left open when its strand ended, a fine op left open while another strand came onto
its thread or its strand left it, a strand worked on from two threads at once, or an error in the sampler
stopped it, since its figures would be false.
The README's Threads section has the rules. It is saved and left out of its profile, and the report opens with a `FAILED`
banner naming it; when no run is left, the banner is the whole report.

### Tags and Setup

```
Tags          step: naive; prefix: org.apache; warmups: 1; batches: 3; threads: 4
Setup         Java: 21.0.12.1; JVM: OpenJDK 64-Bit Server VM; OS: Windows 11 amd64; CPU: Intel64 Family 6 Model 197 Stepping 2, GenuineIntel; Processors: 6; Heap: 18.0 GB; GC: G1; Flags: -Xms18g -Xmx18g -XX:ActiveProcessorCount=6 -XX:ConcGCThreads=1 -XX:G1ConcRefinementThreads=1; Sampling: 1.00ms; Wait: SPIN
```

**Tags** are what the program said about the run. **Setup** is what the run read by itself, and how it
measured. When runs differ, each name lists its values: `warmups: 1, 2; batches: 3..10`. A run with no
value for a name shows `?`, except `Allocated`, which a run leaves out when it did not count: `not counted`.

### The header

**Wall time** is the length of the session: **active** time plus **paused** time. Paused time is
when every thread was stopped, mostly by GC: ticks where the sampler woke a whole tick late and
the JVM confirms a collection. No samples are taken in a pause, so the own table covers active time
only. The wall table is timed, so an execution's time includes any pause inside it.

**Cores** is how many cores were busy on average, and with what: the threads that entered a label,
the rest of the process (GC, the sampler, the JIT) and its parts. Here four workers kept 2.70 cores
busy, while GC took 1.41.

**Sampling** is how often a sample was taken, and what the sampler cost the program. With 4 or more
processors it spins on one of them to hold the pace, as here. With fewer it sleeps between samples,
which leaves the processor to the program and makes the tick longer and less regular:

```
Sampling      A sample every 1.6ms (1.0ms asked). The sampler sleeps between samples, so it takes no processor
```

A sampler told to spin on fewer than 4 processors gets the remedy at the end of the line:
`start(wait = PARK) to free it`.

The CPU's clock is recorded through the run, as a share of its base frequency, or in MHz where the OS
gives no base. The run list gives each run's mean; `WARNINGS` says when it moved during a run or across
the runs.

### Nested wall time

```
NESTED WALL TIME - Each execution is timed from its start to its end, with the child ops that ran in it. An op is placed under its parent op. A pause counts in every op it interrupted
1 run: the figures below have no interval, so any of them may be loose or unknown - run at least 3 times to find out
The full view shows every lens and every interval; --view brief shows the basis, and --lens adds a lens to it
-----------------------------------+--------+----------+--------------------------+--------+----------------------------------------+-----------------------------------+--------+---------------------------------
NESTED WALL TIME                   |  Time  |  Share   |           Work           |  Cost  |              Concurrency               |            Parallelism            | Memory |             Latency
Op                                 | Wall v | % parent |  Executions   Per parent |   Mean | Concurrent   Waiting   Wait efficiency | Thread load   [Running   Blocked] | Paused |    p50      p90      p99     Max
-----------------------------------+--------+----------+--------------------------+--------+----------------------------------------+-----------------------------------+--------+---------------------------------
runBatch                           |  52.0s |          |           3              |  17.3s |        1.0        0%                   |         5.0        4.0        1.0 |  6.00s |  17.8s        ?        ?   17.8s
  > resolveRoot                    |  52.1s |          |      92,793       30,931 | 2.24ms |        4.0        0%                   |         4.0        4.0        0.0 |  4.24s |  371us   4.55ms   34.9ms   352ms
    resolve                        |  52.0s |     100% |     278,379            3 |  746us |        1.0        0%                   |         1.0        1.0        0.0 |  4.24s | 90.6us   1.56ms   11.1ms   327ms
      select                       |  27.6s |      53% |     278,379            1 |  395us |        1.0        0%                   |         1.0        1.0        0.0 |  4.06s | 38.7us    782us   6.91ms   320ms
      via                          |  17.3s |      33% |     278,379            1 |  248us |        1.0        0%                   |         1.0        1.0        0.0 |  3.27s | 29.3us    518us   3.39ms   317ms
      reach                        |  6.29s |      12% |     278,379            1 | 90.2us |        1.0        0%                   |         1.0        1.0        0.0 |  1.10s | 16.8us    218us    963us   175ms
  - unlabelled                     |  47.8s |      92% |                          |        |                                        |         1.0      <0.01        1.0 |        |
```

The table is a tree: each op sits under its parent op, and its figures cover the
executions at that place in the tree only. The same label in two places is two rows. The fine rows are left out
here, all but `runBatch`'s `- unlabelled`. `> resolveRoot` is a fork (below): it runs on the pool beside the batch,
so it has no `% parent`. `runBatch`'s own time is its main thread waiting for the pool, blocked: its
`- unlabelled` row, 92%.

The columns come in groups, each named over its columns and each a question, in the same order as in
the own table below: **Time**, **Share**, **Work** and **Cost**, then the lenses **Concurrency**,
**Parallelism**, **Memory** and **Latency**. The Concurrency lens is shown in the non-blocking example below.

- **Wall** (Time) - the part of its root op's wall time the op took: its durations summed, then
  divided by how many ran at a time, at its level and above. The table is sorted by it (`v`).
- **% parent** (Share) - Wall as a share of the parent op's Wall. What the child ops leave out of 100% is
  time the parent op spent outside them.
- **Executions** (Work) - how many times it ran at this place. Measured, not sampled.
- **Per parent** (Work) - executions per execution of the parent op: 30,931 `resolveRoot` per
  `runBatch`, three `resolve` per `resolveRoot`, one `select` per `resolve`. Blank on a root op, which
  has no parent op.
- **Mean** (Cost) - measured per execution.
- **Concurrent** (Concurrency) - how many of its executions were open at the same time under one execution
  of the parent op, on a thread or not - a request whose strand is off every thread, waiting for a reply,
  counts: what Wall is divided by. `1.0` when they ran one at a time; a sampled figure under 1.1
  reads 1.0 too, since a tenth over one is noise. `?` where no sample caught the op open. Read it beside
  `Per parent`: 30,931 `resolveRoot` per `runBatch` at 4.0 is 30,931 started, four at a time; 10 at 1.0 would
  be ten, one after another. An op nested in another runs one execution at a time in it, so the figure goes
  past 1.0 only on a root op and on a fork (`>`, below).
- **Waiting** (Concurrency) - the share of its time when nothing under it ran: the op, its child ops and its forks
  all waited, for a reply, a timer, a lock or a free thread. A thread blocked on a join waits too.
- **Wait efficiency** (Concurrency) - the shortest its forks' waiting on no thread could be, had they all waited
  together, against what it was: the most one fork waited, as a share of the time any of them waited. 100% is the
  best: they all waited together. Two waiting one after the other read 50%, five read 20%, since together they
  would wait as long as one. A fork's own waits, split by its work, never overlap each other, so the most one fork
  waited is the floor. It counts waiting whatever ran meanwhile, and names no cause: forks started one after the
  other, or forks queued for a free thread - the Parallelism lens tells which, a pool's threads all running for the
  second. **100% may be out of reach:** a fork that needs another's result cannot wait with it, and TickSnick does not
  know which do. A hint, then: the fork rows give the time it is a share of. Blank on a row with no fork waiting.
- **Thread load** (Parallelism) - how many threads were inside its executions at once, on average over their time: 1.0 is
  one thread all the time. Its child ops' and forks' threads are included, and a caller waiting on them, which holds its
  own thread. `runBatch` reads 5.0: four workers, and the main thread waiting for them. Each row's load is over its own time, so a
  short child op can read more than its parent op: 1.0 inside an op that reads 0.3, since that one mostly waits.
- **Running** and **Blocked**, in brackets after Thread load - they split it by the thread's state: runnable, or
  parked, blocked or waiting. The two add up to Thread load. `runBatch`'s 1.0 blocked is its main thread. A
  runnable thread may still wait for a core, or inside a native call, so Running is an upper bound on work.
- **Paused** (Memory) - GC pauses that fell inside its executions, its child ops' included; those in its own time are
  its `- paused` row. A pause is charged to every execution it interrupted, not to the one that caused it.
- **p50, p90, p99, Max** (Latency) - measured per execution. Percentiles are exact up to 2,624
  executions and within 0.8% after. A p90 needs 10 executions and a p99 100; with fewer, a row run
  once included, it shows `?`.

**Whose work a figure holds** depends on the column, and the list under the table groups them so. `Executions`, `Per parent` and
`Concurrent` count the op's own executions. The times, `Wall`, `% parent`, `Mean`, the percentiles, `Max` and `Paused`, include its
child ops, and not its forks, which run beside it. `Waiting`, `Wait efficiency`, `Thread load`, `Allocated` and `Per execution`
include its forks too, so a parent op shows the threads that worked for it without going deeper. What
the op did itself is in its rows marked `-`: a parent that waited on no thread while its forks worked reads their
threads, and its own wait is its `- off thread` row. A
non-blocking program shows the difference. A `batch` starts ten `request`s on an event loop of two threads and waits
for them, blocked. Each request sends three `statement`s and waits for their replies on no thread. Each request and
each statement runs in a strand of its own. Here is its brief view, with the Concurrency and Parallelism lenses open:

```
NESTED WALL TIME - Each execution is timed from its start to its end, with the child ops that ran in it. An op is placed under its parent op
1 run: the figures below have no interval, so any of them may be loose or unknown - run at least 3 times to find out
Lenses not shown: Memory, Latency - open one with --lens; --view full shows every lens and every interval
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
  Figures
    <1%               small, practically 0: under 1% of what it is a part of
  Rows
    > op              a fork: it runs beside the op above it, so it has no % parent
    - unlabelled      the op's own time on a thread, in no child op, coarse or fine
    - off thread      the op's own time on no thread: it waited for a reply or for a free thread
  Columns, the op's own executions
    Executions        how many times the op ran at this place
    Per parent        executions per execution of the parent op
    Concurrent        executions open at once under one execution of the parent op, on average, on a thread or not
  Columns, with its child ops
    Wall              how long at least one execution of the op was open
    % parent          the op's share of its parent op's Wall
    Mean              length of one execution, on average
  Columns, with its child ops and forks
    Waiting           share of the op's time when nothing under it ran: it, its child ops and its forks all waited
    Wait efficiency   100%: its forks all waited together; less: some waited in turn, perhaps because one needed another's result
    Thread load       threads inside the op at once, on average: Running + Blocked. It is NOT a speedup. On a row marked -, during that part only
    Running           of those threads, the ones that ran or were ready to
    Blocked           of those threads, the ones that waited or were blocked
```

- `request` is 10 per batch and 7.5 concurrent: the ten requests of a batch are open together, not one after
  another. Waiting 85%: most of a request's time nothing under it runs. Thread load 1.1: few threads serve 7.5
  requests at once.
- `statement` is 3 per request and 2.9 concurrent: a request sends its three together. Waiting 98%.
- `request` is 100% wait efficient: a request sends its three statements at once, and they wait together.
- `batch` is Waiting 41%: in the other 59% of its time something under it ran, the requests' work on the loop. Its thread load
  of 2.1 is 1.1 running on the loop, and its own thread, 1.0 blocked: its `- unlabelled` row says the batch
  held a thread for its whole time only to wait for the requests.
- `batch` is 85% wait efficient: had its requests all waited together, their waiting would take 85% of the time it took. The
  loop of two threads starts them two at a time, each after 2 ms of work, so their waits begin up to about 10 ms
  apart: a request queued for a free thread.

**A row marked `>` is a fork:** the first op of a strand made under another op with `strand()`, so it runs
beside that op, not inside it. It sits under the op it was started
under, its **origin**, which it worked for, and the origin's `Thread load`, `Running`, `Blocked`, `Waiting`
and `Allocated` include it. No part of its time is the origin's, so its `% parent` is blank, and so is `% root` from
there down. The ops nested in a fork are its child ops, as anywhere. A task that opens no coarse op of its own has
a `>` row for each fine op it ran: its Wall is the time at least one of the origin's tasks ran it. The task's work
outside any op is the row `> unlabelled`, as when a library starts a coroutine inside your op; in the own table it is `(no op)`.
Work TickSnick cannot tie to an op, as a library's plain task on a pool, is in `(no op)` alone.

**The row `- off thread`** is the op's own time on no thread: an execution waiting for a reply or for a free
thread. **The row `- paused`** is the pauses in it, every thread stopped by the JVM, as for GC: Wall is timed with them
inside, and the other rows are sampled without them. With `- unlabelled` and the fine ops, the `-` rows add up to the
op's own time. Each of the three is there when the op had any such time. A `statement` waits 98% of
its time. A `request` waits 91% of its time on its own: its statements are forks, which run beside it and do not
change its own time. A caller parked on a join is its own time too, on a thread: `batch`'s `- unlabelled`, 1.0
blocked.

**The `-` rows under an op** are the fine ops in its own time, outside its coarse child ops. Here in the brief view,
where they read best:

```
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

- **Executions** - the label's calls at this place, counted. **Per parent** - calls per execution of
  its parent op: 340 `rule` per `plan`. It does not depend on how many plans the run made, so it
  can be compared between runs of different sizes.
- **Wall, % parent** - its time, sampled, and its share of its parent op's Wall, as a coarse child op's is.
  The parent's Wall is timed, and a sampled time is up to a step off at each end of an execution, so a row read
  up to 2% over its parent's Wall shows that Wall, 100%: a hundred waits that begin and end together would read
  101%. Further over, it shows what was read, since something is wrong.
- **Mean** - its own time per call: `visit` is 206 us under `plan` and 1.00 ms under `cleanup`.
- A label called at a place and never sampled there still has its row, with `?` for its time:
  `rare` ran once per `cleanup`, too briefly to be caught.
- `unlabelled` is time under no fine label. Under an op with no fine op it is all of the op's time on a thread.
- **Every fact about a row is in one parenthesis on its name:** `(2 parents)` when an op has
  more than one parent op, with a row under each and its part there, and `(2 of 3 runs)` when some
  runs do not have it. A diff writes the same with `->` where the sides differ: `(3 parents, 3 -> 0
  runs)`.
- **Under multiple parents**, right under the tree and above the keys, has each such op, coarse or
  fine, over all of its rows: `visit` 306 ms and 1,100 calls, under `plan` and `cleanup` together. It is
  sorted by Wall, so a label spread over three rows ranks by its whole, and not by its largest part. Its
  heading names only what it shows, in the same places, and `% root` stands where `% parent` does: the share
  of its root op's Wall, `batch` here (of all root ops together when there are several), since an op over all
  its parent ops has no one parent op to be a share of.
- **Every op you labelled has its row**, however small: `tiny` at under 1% of `plan` too. TickSnick does not
  decide which ops matter - a row that is missing would read as never called. For fewer rows, use a filter
  ("Filtering the rows", below).

A diff has these same columns, names and forms. It shows `Allocated` when a side counted it, and warns
when only one did.

A coarse label suits an op from 100 bodies, about 2.5 us on a fast machine, with no fine label
registered: under it the part of
TickSnick's hook that runs inside the execution makes its share of the samples read high, and a very short
one loses samples. A body is a fixed piece of CPU work that TickSnick times once a second during the
run, so the floor follows the machine and its clock. The hook is mostly its two `System.nanoTime()`
calls, so where `nanoTime` is slow the floor rises with it. Counting the calls at each place adds 0.48
bodies to the floor for every registered fine label, and `Allocated` 25.6 bodies: at 25 ns a body, about
2.7 us with 20 fine labels, 3.4 us with `Allocated` too, 5.5 us with 250 labels, before rounding up. An op under the floor is still
measured; a warning says it is under the recommended floor, rounded up, and what raises it.

**`Allocated`** and **Per execution**, in the Memory group after `Paused`, appear only in a run started with
`allocations = true`: the bytes allocated under the op, with its coarse child ops and every thread that ran
under it, counted, not sampled. **Allocated** is all its executions together, so it follows the tree as `Wall`
does: a parent op's is its own and its child ops', exactly. **Per execution** is that over `Executions`, which
compares runs of different sizes, as `Mean` does. It is bytes allocated, not memory held: an op can
allocate gigabytes and hold none of it. What it measures is the collector's work - a young collection comes
every time the young generation fills - and not how much memory the program needs. Work on a virtual thread is
not counted: the ops it ran under, and every op above them, read `?`, and a warning says so. The label's own
object, one per execution, is left out, so an execution that allocates nothing reads 0; the first execution
at a place still includes a few KB of the label's own, which matters only for an op that allocates very
little. A thread counts from its first coarse boundary in the session, so an execution already open at `start`
misses what it allocates up to there, and one still open at `stop` misses what came after its last.

**`slowest:`** appears under an op opened with a key (`op(X, key = { id }) { }`): its
longest executions at that place, with their keys.

### Own thread-time

```
OWN THREAD-TIME - Each op's own time, in thread-time, out of 254s of thread-time, summed over all known threads in 62.5s of active time
1 run: the figures below have no interval, so any of them may be loose or unknown - run at least 3 times to find out
The full view shows every lens and every interval; --view brief shows the basis, and --lens adds a lens to it
---------------------------+---------------+--------------+-------------+----------------------+-------------+--------------------------------------------------------------+---------------------------------
OWN THREAD-TIME            |     Time      |    Share     |    Work     |         Cost         | Concurrency |                         Parallelism                          |             Latency
Op                         | Thread-time v | Thread-time% |       Calls | Thread-time per call |  Off thread | Wall-time   Thread load   [Running   Blocked]   Peak threads | Long calls   Long time   Longest
---------------------------+---------------+--------------+-------------+----------------------+-------------+--------------------------------------------------------------+---------------------------------
onCentral                  |         69.2s |        27.3% | 569,400,873 |                121ns |             |     39.5s          1.75       1.75       0.00              4 |          ?           ?         ?
runBatch *                 |         47.8s |        18.8% |           3 |                15.9s |           0 |     47.8s          1.00      <0.01       1.00              1 |
merge                      |         37.5s |        14.8% | 199,202,004 |                188ns |             |     27.3s          1.37       1.37       0.00              4 |          8      <630ms    11.0ms
visit                      |         36.2s |        14.3% | 563,093,343 |               64.3ns |             |     27.1s          1.33       1.33       0.00              4 |          ?           ?         ?
passedOn                   |         15.5s |        6.13% | 222,261,777 |               69.9ns |             |     13.7s          1.13       1.13       0.00              4 |          5      <630ms    31.0ms
(no op)                    |         15.1s |        5.97% |             |                      |             |     15.0s          1.01       1.00       0.01                |
```

One row per op, across the whole run, in its **own** time: time inside it and outside its child ops. Every op
has its row, at the bottom when there is little to show:
- a coarse op whose every sample fell in its child ops reads 0;
- an op called and never sampled has its calls, and `?` for its time: it ran too briefly or too rarely to be caught;
- an op never called has 0 calls and a time of 0, and the other columns are blank.

A row marked `*` is a coarse op's own time; its whole time is in the wall table
above. `(no op)` is time on known threads under no label. A thread is known from its first call to TickSnick,
in the session or before it, for as long as it lives, idle or not; a thread that never calls it is in no row, however
long it runs or waits. So to miss nothing, make sure TickSnick knows every thread.

The groups are the wall table's, in the same order. **Time, Share, Work, Cost** - what the time went to.

- **Thread-time** (Time) and **Thread-time%** (Share) - the same figure in seconds, summed across
  threads, and as a share of all samples. It is time inside the label, running or waiting, not CPU time.
  The share is of all thread-time, the figure in the table's heading: summed over every thread, it is more than
  the active time whenever more than one thread ran. Compare the seconds between runs. The table is sorted by the
  seconds.
- **Calls** (Work) - exact, counted by the label.
- **Thread-time per call** (Cost) - thread-time divided by calls: the cost of one call, measured
  without timing any.

**Concurrency** - what waited, apart from threads.

- **Off thread** - a coarse op's own time on no thread, summed over its executions and over every place it ran:
  its wall table's `- off thread` rows, added up per op. It is not thread-time, as `Wall-time` is not: a strand
  waiting on no thread holds none. An op that only waited - a query sent and answered elsewhere - is a row with
  no thread-time and its time here. Blank on a fine op, which never
  leaves its thread, and on `(no op)`. With the lens closed and something waiting on no thread, the line under
  the heading says so: `Concurrency (ops waited on no thread; ...)`.

**Parallelism** - how the time was spread over threads.

- **Wall-time** - clock time with at least one thread inside the label. Not summed across threads.
- **Thread load** - Thread-time / Wall-time: how many threads were inside at once, on average, while any was.
  Inside is not running: two threads asleep in the same label read 2. The wall table's `Thread load` means the same
  over its own kind of time: the whole time an execution was open, child ops included and waiting on no thread
  too. This one is over the op's own time on threads only. Ten requests one after another, each waiting 60% of
  its time on no thread, read 0.4 there and 1.0 here; `runBatch` reads 5.0 there, its workers included, and 1.0
  here, its own main thread.
- **Running** and **Blocked**, in brackets after Thread load - they split it by the thread's state, as in
  the wall table. Eight threads queued on one lock read 1.0 running and 7.0 blocked: a queue. `runBatch`'s
  own time is its main thread, blocked while the workers run.
- **Peak threads** - the most threads seen inside at one tick. A lower bound, since overlaps between ticks
  are not seen.

`(no op)` has its Wall-time and its thread load too, over the ticks a thread was in no op: Running says it
was work nobody labelled, Blocked that it was threads with nothing to do. A strand waiting on no thread holds
no thread, so it is in no Parallelism figure of this table; its time is `Off thread`, above. An op never on a
thread has no thread load: its `Thread load`, `Running`, `Blocked` and `Peak threads` are blank.

**Latency** - calls of the label that lasted over a sampling tick: how many (**Long calls**), the time
they held (**Long time**), and the **Longest**. A fine call is counted and not timed, so this is what
stands in for the wall table's percentiles, and a coarse row is blank there: the columns do not apply to
it. A short op with a few long calls is usually a rehash, a lock or a GC pause. `0` means no call was
long. `?` means the long calls hold no more than preemption and pauses alone would explain, so TickSnick
cannot tell the op's own from the noise; `Long time`'s line under the table says
how much that is.

### Sampled

```
Sampled       253,515 samples: one sample of each thread at each tick, from 62,489 ticks 1.001ms apart on average (the interval is jittered) and 5 threads
```

How many samples the own table is made of: the ticks, the mean time between them, and the threads
read on each. An op's share of them carries an error of about `1/sqrt(samples)` from sampling alone: 96
samples is 10%, 100,000 is 0.3%.

## Several runs

A folder is one profile: same code, same workload, same setup. Each file in it is one run, one JVM.
One run is a folder of one, so a report prints the same lines however many runs are behind it.
With two runs or more, each figure is the mean of the runs, with its 95% interval:

```
Runs          3 runs of 'naive', each in its own JVM. Every figure below is the mean of the 3 runs, with a 95% interval that comes from how much the runs differ (Student's t, 2 degrees of freedom)
              run  file                          wall time   CPU clock
              1    2026-12-10T18-44-35.tsr           74.8s        188%
              2    2026-12-10T18-48-26.tsr           79.0s        169%
              3    2026-12-10T18-52-27.tsr           77.4s        172%
Wall time     77.0s +-6.8% = 64.4s +-6.8% active + 12.6s +-7.0% paused (16.4% of the wall time, in 55 pauses, the longest 2.11s)
Cores         Of 6 processors, on average 2.71 ran the profiled threads and 2.28 ran everything else: GC 1.37 (0.98 of it in pauses), the sampler 0.83, JIT 0.08

NESTED WALL TIME - Each execution is timed from its start to its end, with the child ops that ran in it. An op is placed under its parent op. A pause counts in every op it interrupted. Each figure is the mean of the runs, with its 95% interval
The full view shows every lens and every interval; --view brief shows the basis, and --lens adds a lens to it
-----------------------------------+--------------+---------------+---------------------------+---------------+-----------------------------------------+----------------------------------------+--------------+------------------------------------------------------------
NESTED WALL TIME                   |     Time     |     Share     |           Work            |     Cost      |               Concurrency               |              Parallelism               |    Memory    |                           Latency
Op                                 |       Wall v |      % parent |  Executions    Per parent |          Mean |  Concurrent   Waiting   Wait efficiency | Thread load      [Running     Blocked] |       Paused |           p50             p90            p99            Max
-----------------------------------+--------------+---------------+---------------------------+---------------+-----------------------------------------+----------------------------------------+--------------+------------------------------------------------------------
runBatch                           | 53.9s +-7.5% |               |           3               |  18.0s +-7.5% |         1.0        0%                   | 5.0 +-<0.1%   4.0 +-<0.1%   1.0 +-0.1% |    2.6..7.2s |  17.9s +-3.6%               ?              ?   18.6s +-9.1%
  > resolveRoot                    | 53.9s +-7.5% |               |      92,793        30,931 | 2.32ms +-7.5% | 4.0 +-<0.1%        0%                   | 4.0 +-<0.1%   4.0 +-<0.1%          0.0 | 4.34s +-5.3% |  379us +-5.4%   4.73ms +-8.7%   37.0ms +-13%   367ms +-9.7%
    resolve                        | 53.9s +-7.5% | 100% +-<0.1pp |     278,379             3 |  772us +-7.5% |         1.0        0%                   |         1.0           1.0          0.0 | 4.34s +-5.3% | 92.3us +-4.2%   1.62ms +-7.7%   11.7ms +-12%    342ms +-10%
      select                       | 28.5s +-7.1% |   53% +-0.4pp |     278,379             1 |  408us +-7.1% |         1.0        0%                   |         1.0           1.0          0.0 | 4.10s +-6.5% | 39.5us +-4.9%     818us +-10%   7.29ms +-11%   330ms +-6.4%
```

**Each run is one sample.** Batches inside one JVM share its compiled code, its heap and the CPU
clock of the moment, so they are not independent. The interval comes from how much whole runs
differ. With three runs t is 4.30, with four 3.18: few runs give a wide interval.

- **The run list** shows each run's wall time and its clock. A run that stands out is visible here
  before it widens every interval below.
- **% parent** is the op's share of its parent op's Wall, taken in each run, with its interval in percentage points. The
  run's speed cancels out, so it shows whether the structure held while the whole run got faster or
  slower.
- **Every figure has an interval**, each a mean over the runs: the basis's and every lens's, the
  percentiles, Max, the counts. How a figure is written depends first on its size, and then on how wide its
  interval is against it:
  - **small, all of it under 1% of the whole it is a part of:** its limit, `<1%`, `<0.01`, `<13ms`. It is practically 0, however
    well it is known, with one run or many. The whole is clock time, never a sum over threads: the parent op's Wall for
    `Wall`, the op's own time for a share of it, one thread for `Thread load`, `Running` and `Blocked`, the run's active time for
    `Thread-time`. A figure that is a part of nothing, as `Mean` or a root op's `Wall`, is never small;
  - **up to 20%, certain:** the figure and its interval, `408us +-7.1%`, the interval a percent of the
    figure; a percentage takes points, `53% +-0.4pp`;
  - **over 20%, loose:** the interval's two ends, `2.6..7.2s`; a percentage's stop at 100%;
  - **as wide as the figure or more, unknown**, so that it would reach 0: `?`, measured too little to say.

  A number that is not 0 but rounds to 0 at the places it is written in, a figure, an interval or a change,
  is written below one unit of its last place, with its sign: `20.0% +-<0.1pp`, `-<0.1pp`, `-<0.1..3.0pp`,
  `<1`, never `0.0`, which would read as a measured nothing. A real 0 is `0`.

  One run has no interval: the figure alone, `52%`. It prints as a certain one would, so a line right
  over each table says it may not be: `1 run: the figures below have no interval, so any of them may be loose or unknown -
  run at least 3 times to find out`. Two runs have an interval, but at 12.7 times their spread over the square root
  of two it leaves most figures loose or `?`, and a line says why: `2 runs: the interval is too wide to say
  much - run at least 3 times to find out`.
- **A percentile is the mean of the runs' percentiles, and Max the mean of the runs' largest:** the
  largest of all runs would grow with how many runs there are. One run's collection moves its largest,
  so Max is often `?`.
- **Counted figures** - Executions, Per parent, Calls, Allocated - are figures like any other.
  Runs that agree give an interval of 0, and the count prints plainly; runs that differ give it an
  interval, written by the same rule.
- **A row missing from some runs** says in how many it appears, `rare (2 of 3 runs)`, and its figures
  cover those runs. A fine label that was called in a run but never sampled counts as 0 in that
  run.

## The diff

`Profile.diff(before, after)` compares two profiles, every run of one folder with every run of the
other: each figure is the mean of its side's runs, and the change has a 95% interval by Welch's t,
which does not assume the two sides vary alike.

What differs between the two is shown and is not a warning, because it is the question the diff
answers. `Tags` lists every tag; `Setup` lists only what differs, and is absent here, where nothing does:

```
Tags          step: naive -> centralEdges; prefix: org.apache =; warmups: 1 =; batches: 3 =; threads: 4 =
```

A warning about either profile is repeated here, and that includes a profile whose runs are mixed.

```
Diff          naive (3 runs) -> centralEdges (3 runs)
Wall time     77.0s +-6.8% -> 62.1s +-6.5%  -10..-20s              -13..-26%
  Active      64.4s +-6.8% -> 50.1s +-6.3%  -10..-18s              -16..-28%
  Paused      12.6s +-7.0% -> 12.0s +-7.1%  0.27..-1.6s            2.1..-12%

NESTED WALL TIME - Each execution is timed from its start to its end, with the child ops that ran in it. An op is matched between the sides by its place in the tree: its parent op, that op's parent op, up to the root op. Each side is the mean of its runs, and each change has its 95% interval
The full view shows every lens and every interval; --view brief shows the basis, and --lens adds a lens to it
---------------------------------------------+--------------+---------------+---------------------------+---------------+------------------------------------------+------------------------------------------+--------------+-------------------------------------------------------------
NESTED WALL TIME                             |     Time     |     Share     |           Work            |     Cost      |               Concurrency                |               Parallelism                |    Memory    |                           Latency
Op                                           |       Wall v |      % parent |  Executions    Per parent |          Mean |   Concurrent   Waiting   Wait efficiency |  Thread load       [Running     Blocked] |       Paused |           p50             p90             p99            Max
---------------------------------------------+--------------+---------------+---------------------------+---------------+------------------------------------------+------------------------------------------+--------------+-------------------------------------------------------------
      select                                 | 28.5s +-7.1% |   53% +-0.4pp |     278,379             1 |  408us +-7.1% |          1.0        0%                   |          1.0            1.0          0.0 | 4.10s +-6.5% | 39.5us +-4.9%     818us +-10%    7.29ms +-11%   330ms +-6.4%
                                             | 23.1s +-3.8% |   58% +-0.3pp |     278,379             1 |  331us +-3.8% |          1.0        0%                   |          1.0            1.0          0.0 |  3.97s +-11% | 32.7us +-2.4%           651us   5.80ms +-2.8%              ?
                                             |    -11..-27% |    4.6..5.3pp |           =             = |     -11..-27% |            =         =                   |            =              =            = |            ? |     -12..-23%       -10..-30%      -9.1..-32%              ?

OWN THREAD-TIME - Each op's own time, in thread-time. An op is matched between the sides by its name, and the rows are sorted by the change. Each side is the mean of its runs, and each change has its 95% interval
The full view shows every lens and every interval; --view brief shows the basis, and --lens adds a lens to it
---------------------------+---------------+-----------------+-------------+----------------------+-------------+-------------------------------------------------------------------------+----------------------------------------
OWN THREAD-TIME            |     Time      |      Share      |    Work     |         Cost         | Concurrency |                               Parallelism                               |                 Latency
Op                         | Thread-time v |    Thread-time% |       Calls | Thread-time per call |  Off thread |    Wall-time    Thread load       [Running      Blocked]   Peak threads | Long calls   Long time          Longest
---------------------------+---------------+-----------------+-------------+----------------------+-------------+-------------------------------------------------------------------------+----------------------------------------
onCentral                  |   73.5s +-13% |   28.0% +-1.6pp | 569,400,873 |          129ns +-13% |             |  41.5s +-11%    1.77 +-2.8%    1.77 +-2.8%          0.00              4 |          ?      <650ms   5.00ms +-<0.1%
                           |             0 |              0% |           0 |                      |             |                                                                         |
                           |    -87..-100% |      -26..-30pp |       -100% |                      |             |                                                                         |
dependencies               |  14.0s +-8.9% |   5.35% +-0.1pp | 222,261,777 |        63.2ns +-8.9% |             | 12.6s +-8.9%    1.12 +-0.2%    1.12 +-0.2%          0.00       2.2..5.1 |       3..6      <650ms                ?
                           |   30.3s +-11% |   15.7% +-1.1pp | 222,261,777 |          137ns +-11% |             | 21.7s +-8.8%    1.40 +-2.5%    1.40 +-2.5%          0.00              4 |          ?           ?                ?
                           |      90..140% |       9.3..11pp |           = |             90..140% |             |      59..85%        22..29%        22..29%             =              ? |          ?           ?                ?
merge                      |  38.4s +-5.7% |   14.6% +-0.3pp | 199,202,004 |         193ns +-5.7% |             | 28.1s +-5.9%    1.37 +-0.7%    1.37 +-0.7%          0.00              4 |          ?      <650ms                ?
                           |  39.4s +-2.1% |   20.4% +-1.3pp | 199,202,004 |         198ns +-2.1% |             | 25.2s +-1.6%    1.56 +-3.0%    1.56 +-3.0%          0.00              4 |          ?      <510ms                ?
                           |             ? |      4.4..7.2pp |           = |                    ? |             |   -4.1..-16%        11..18%        11..18%             =              = |          ?           ?                ?
```

A diff has everything a report has, with the same names and forms. In the full view a row is three lines:
before, after, and the change, so a diff is as wide as a report and every number sits above the one it
compares with. The brief view's row is one line ("Two views").
`Cores`, `Sampling` and `Sampled` are a line per side, `slowest:` is before's list and then after's.
The list under each table explains the changes too.

- **A change is judged on its own interval**, by three things:
  - its **direction** is certain when at most 20% of its interval lies on the other side of zero, so a
    range a hair across zero still went up or down: `-0.1..1.5pp` went up;
  - it is **small** when its whole interval stays within 5% of before: of the time before, or for a
    share its points against the share before;
  - it is **certain** when its interval is within 20% of it, which says how precisely it is known how
    much it moved.

  With a certain direction it **moved**, and is written as its range; with none it **did not move**,
  `=`, when small, and is **unknown**, `?`, when not, as `merge`'s time above, and more runs would
  narrow it. A change from or to a figure that is `?` is `?` too, and two equal sides are `=`. The brief
  view writes a change that moved as one value when it is certain or small ("Two views").
- **Every number is its real value**, and a range runs from the end nearer zero, the least it moved
  first: `-11..-27%` is between 11 and 27% less, `4.6..5.3pp` more of the whole, and `2.1..-12%` down by up
  to 12%, perhaps 2.1% up. A range shows its direction by its order, so it takes no `+`; one value carries
  its sign, `+1.0pp`. With `--unicode` an arrow comes before every change that moved, `↓-11..-27%`,
  `↑4.6..5.3pp`, `↓-40%`: it repeats what the numbers say, for reading a column at a glance. A decrease
  stops at -100%.
- **The rules hold everywhere:** every figure with an interval and every change, in the tables, on the
  header lines and in the headings, in both views. A header line's sides are figures like any other: `117s
  +-0.4%` certain, a loose one as its range, `?` unknown; the brief view leaves out a certain one's `+-`.
  A figure with no interval, or a range of figures one per run (`CPU clock: ran at 140%..230%`), keeps
  its form.
- **Calls and Executions are the check.** `=` means both sides did the same work, so a change in
  time is a change in the code. Two different counts mean different work.
- **A row on one side only** is blank on the other and has no change: `- onCentral
  (3 parents, 3 -> 0 runs)` in the wall table was removed. In the own table an op no longer called has 0 calls and a time of 0, so
  it reads -100%. In the brief view it has no arrow, only its side, in its place.
- **One run on a side** gives the change with no interval: one signed value, `-24%`, with no arrow. A
  warning says so, and a line right over each table names the side: `1 run before: the changes below have no
  interval, so any of them may be loose or unknown - run at least 3 times on each side to find out` (`1 run after`, `1
  run on each side`). The tables' headings then claim no interval. **Two runs on a side** get a line
  too, `2 runs after: the intervals from two runs are too wide to say much - run at least 3 times on each side`,
  unless the other side has one run, whose line says more. A change whose sides each agree across their
  runs is known exactly: one value, with its arrow.
- **`CPU clock`** under the header is each side's mean. When the two differ, a warning says by how
  much: times are then not comparable, while shares still are.

## Filtering the rows

A report shows every op. A **filter** shows only the rows you ask for: conditions, each a key, a comparison and a
bound, every one of which must hold.

```
--filter "wall >= 100ms"                  # the CLI, once for each condition
render(filter = Filter.of("wall >= 100ms"))           # the API; Profile.diff takes the same
Profile.diff(before, after, filter = Filter.of("change(wall) <= -5%"))
```

- **The keys so far:** `wall`, the Wall column, a time in `ns`, `us`, `ms` or `s`; and in a diff `change(wall)`,
  its change in % of before.
- **A row is shown when it may pass.** A figure passes when either end of its interval does: `wall >= 5ms`
  shows `2..6ms` and hides `2..4ms` (`>=` and `>` test the upper end, `<=` and `<` the lower one, whatever
  order the range is printed in). In a diff a row passes when either side does: `2ms -> 6ms` is shown,
  `2ms -> 4ms` is not. `change(wall)` tests the change's own interval, so a change that may be under -5% is
  shown; an op on one side only has no change, and does not pass.
- **A parent op stays while one of its child ops passes**, so the tree still reads; a note under the table says
  so when it happens.
- **Nothing goes unseen.** Under each table's heading a line says the filter and how many rows it left out:
  `Filter: wall >= 100ms. 6 rows are not shown; each is named under its parent op`. Each parent op ends with
  the rows it hides, `not shown: dependencies`, and a hidden op's own rows go with it,
  `not shown: via (with 5 rows below it)`. A condition a table cannot test leaves that table as it is, and its
  line says why: `Filter: wall >= 100ms is not applied here: this table has no Wall` for the own table,
  `a profile has no change` for `change(wall)` in a report.
- **A loose filter keeps an uncertain change.** A `?` change's interval is wide, so one of its ends passes almost
  any bound: `change(wall) <= -5%` keeps it.

## The foot

Every report and diff ends with the two things its tables' lists do not say:

```
HOW TO READ THIS
  a share is where time went, NOT what removing the op would save
  every column explained: docs/output.md
```

The line on shares matters most. A share says where the time went. It does not say what removing the
op would save: an op can create work for everything else as well as doing its own, and
removing it removes that work too. The two numbers answer different questions, and they can be far
apart.
