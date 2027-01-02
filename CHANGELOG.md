# Changelog

Versions 0.1.0 to 0.4.0 are on Maven Central. This file starts with 0.5.0.

## Unreleased

- **A view for an AI agent:** `--view ai`, `render(view = View.AI)`, the same on `Profile.diff`. Every lens at once, a line an op, each fact
  by its name, with no tables and no columns left empty. What is small or usual is left out by rules the report says on top. A diff writes
  only what moved. It is several times shorter than the full view.
- **A diff no longer calls a change unknown when a figure fell to practically 0:** `Blocked time 5.20s -> <100ms` reads `-96..-100%` and not `?`.
  One that grew from practically 0 has no percentage.
- **A fine op with other fine ops inside it shows its whole time,** in the wall table, with a row for each of them under it. So a
  step too short to be coarse has its total. It showed only its own time, and the ops inside it stood beside it. In the own table its
  row is still its own time, and is marked `*`. Nothing changes in the code that labels. Fine ops are followed 7 deep, and a warning
  says when they went deeper. A saved run from before has them side by side, as it did.
- **An op inside another fine op has no `Executions` and no `Mean` in the wall table:** its calls are counted by coarse op. They are in the
  own table.
- **A fine label costs up to 0.6 ns more,** under 2 ns in all.
- **A sort for each table:** `render(sort = Sort.by("wall.mean", "own.calls"))`, the same on `Profile.diff`, and the CLI's `--sort
  wall.mean`. In a diff `change(wall.time)` puts what changed most first. In the tree the ops under one parent op are sorted.
- **The wall table without the tree:** `render(wallFlat = true)`, `--wall-flat`. One row for each op, summed over every place it ran in, so
  that a sort ranks all of them.
- **A filter takes every column of both tables,** and its key names the table: `own.calls >= 1000`, `wall.p99 >= 5ms`. **`wall >= 100ms` is
  now `wall.time >= 100ms`, and `change(wall)` is `change(wall.time)`**; the old ones are refused, with a hint. A filter's column is shown even if
  its lens is closed.
- **The report says when threads had to wait for a core:** the `Cores` line gives the share of the time, and a warning names the ops, from 5% on.
  Threads that wait for a reply, a lock or a sleep want no core and do not count.
- **Tasks of a few microseconds on several threads are sampled right.** Their time in the own table read up to a fifth too low, and ops that
  never overlap could show a `Concurrent` of up to 2, and a `Wall` too small by as much. All threads are now read at nearly one moment.
- **An op whose thread runs another strand meanwhile waits, and the report says so:** in `- off thread`, and in `Waiting` if nothing else under the op
  runs. That time was in no row, and `Waiting` was too low: for an op that waits for its tasks and runs another's meanwhile.
- **How the work of an op's forks was shared out:** `Fork work` and `Busiest thread` in the Parallelism lens, for one execution on average. Measured,
  not sampled, so they hold for phases of microseconds too.
- **`(no op)` is split by what the threads did last:** a row ``- after `task` `` under it is the time without a label on threads whose last coarse op was
  `task`. So it says where in the code to put the next label. The three largest and the rest in one row; all in the full view. Not in a diff.
- **How long the threads of an op ran, and how long they waited:** `Running time` and `Blocked time` in the Parallelism lens of the own table, the two
  parts of `Thread-time`. `--sort own.runningTime` puts first what keeps the processors busy.
- **No warning about too short calls for a fine op with under 1% of all thread-time.** An op closed as soon as it is opened, to count how often a
  branch was taken, no longer fills the warnings. What the labels cost together is still warned about.
- **Labels can stay in the code at no cost:** started with `-Dticksnick=off`, every call returns at once and the JIT leaves it out. `start()` prints a
  line that says so, and `save` writes nothing. Kotlin code must be compiled again for it.
- `Profile.render` and `Profile.diff` have two more parameters, `sort` and `wallFlat`. Java callers are unaffected; Kotlin code compiled against
  0.11.0 must be compiled again.

## 0.11.0 - 2026-12-27

- **Java 17 is enough,** where 21 was needed: the same artifacts, for `ticksnick` and `ticksnick-co` alike.
- **A virtual thread that waits is `- off thread`,** as a suspended coroutine is, with a strand mounted on it or none. It read as
  `Blocked`, though it holds no platform thread. A fine op that waits on one is a new warning: its row has the time it ran, and the
  wait is in the coarse op's `- off thread`. One that waits for a free core is `- off thread` too. From Java 24 on that takes the flag
  `--add-opens java.base/java.lang=ALL-UNNAMED`: without it such a wait reads `Running`, and a warning gives its share. Before Java 24
  one that waits inside `synchronized` keeps its platform thread, and is `Blocked`.
- **A virtual thread is under the op that started it,** with no `strand()`: its ops are forks of that op, and were at the top of the
  report. One started with `inheritInheritableThreadLocals(false)` is still at the top; there, and on the platform threads of a pool,
  `strand()` places the work as before.
- **Virtual threads are followed however many there are,** up to about a million at once. They took a platform thread's place each, 1,024 in
  all, and the rest were missing from the report. Short ones are counted too. The 1,024 places are for platform threads alone.
- **On Java 25 the JDK's common pool no longer uses up the 1,024 places.** It wipes its threads' thread-locals after every task, and TickSnick
  took a new place for the next one: after about a thousand tasks, of `CompletableFuture.supplyAsync` say, no new thread was sampled.
- **Fine calls are not lost when another thread takes a strand over** before the `mount { }` that ran them has ended: they are counted in the
  op they ran in. They went to the op the strand had come to since, or to none.
- **An op still open at `stop()` is no longer reported for a strand** that only stands under it and has opened none itself.
- **The first late tick of a session is gone** on some Javas: `start()` loads the JDK's compile-time bean too.

## 0.10.0 - 2026-12-25

- **The README is written anew,** for Java as well as Kotlin: labels, the report, threads, async calls and coroutines, runs and
  comparison, and what to do about what you find.
- **`docs/output.md` is now `docs/report.md`,** a reference to look things up in: every row, column and warning, each with what it
  means. The last line of a report names it.
- **`ticksnick-co`, a module that follows coroutines:** `TickSnick` in a scope's context makes each coroutine started there
  a strand of its own, so a coarse op may hold suspend calls; its time suspended is `- off thread`. A fine op may not: a
  coroutine that suspends inside one fails the run, and so does a strand unmounted inside a fine `op { }`. The failure says
  so, where it blamed a missed `exitFine`.
- **The own table has no `Pool` column.** It counted every thread that ever ran the op, and read as the size of a pool: on
  a coroutine dispatcher limited to 4 it read 36, since a coroutine may run on any of the shared threads. `Peak threads` stays:
  the most at once.
- **`> unlabelled`, a row of the wall table:** the work of an op's forks outside any op, as of a coroutine a library starts inside
  your op. The op's `Thread load` counted it and no row said where it came from. In the own table it stays in `(no op)`.
- **The notes under the tables are a list,** a report's and a diff's: a line for each form of a figure, each mark of a row and each column the table
  shows, and none for what it does not show. The wall table's columns are grouped by whose work they hold: the op's own
  executions, with its child ops, or with its forks too. The old note said that times include forks; they do not, since a fork
  runs beside its op. `HOW TO READ THIS` leaves out what the lists say. A diff's list has the forms of its changes too.
- **`Sequential` is `Wait efficiency`, the other way round:** 100% less what it read. 100% is the best, when an op's forks
  all waited together; two waits one after the other read 50%, five 20%. The old name did not say that a high figure was
  the bad one, nor that it was about waiting.
- **`Threads` is `Thread load`,** in both tables. The figure is an average over the op's time, 0.3 for an op that mostly waits, and
  its name read as a count of threads. `Running` and `Blocked` still split it. `Peak threads` keeps its name: it is a count.
- **A small figure is written as its limit,** `<1%`, `<0.01`, `<13ms`: one all of which is under 1% of the whole it is a
  part of - the parent op's Wall, the op's own time, one thread, or the run's active time. One rule for every column, the
  header's pauses and a diff's sides. Such a figure read `?` or a loose range whenever its runs differed, though each of
  them had it at about 0. `Thread load`, `Running` and `Blocked` of the wall table have a second place under 0.1. Changes in a
  diff are judged as before.
- **The Concurrency lens has no `Working` column.** It was 100% less `Waiting`, and it read as the op's own work,
  though it only said that something under the op ran. `Waiting` stays: the share of an op's time when nothing
  under it ran.
- **Every op is a row of the own table.** An op called and never sampled was named in a line under the table, four
  of them at most, and so were an op never called and a coarse op with no own time. Now each is a row at the bottom:
  its calls with `?` for its time, 0 calls, or a time of 0. The two lines are gone. In a diff, an op no longer called
  reads -100%.
- **The wall table shows a fork's fine op.** A strand that opened no coarse op of its own had its fine ops in the own
  table only. Now each is a row under the op the strand was made under, marked `>`, with its calls and no share of it.
- **`- paused`, a row of the wall table:** the pauses in an op's own time. Wall is timed with them inside and the other
  `-` rows are sampled without them, so the rows fell short of the Wall by the pauses.
- **`- unlabelled` is a row also when it is an op's only one.** It was left out there, as the op's own time again.
- **A late tick credits each execution the time it was open.** A tick's samples stand for the time since the tick
  before, and that time went whole to whatever was open when the sampler got there. When the sampler woke late,
  every execution opened in the gap read the whole gap as its own, and those closed in it lost it: a hundred
  queries opened together late in a 10 ms gap read up to 10 ms each too much. A tick half a step or more late
  now stands for the moments that were due in its gap, and each execution gets the ones it was open at: from
  its start, which it keeps, to its end, which a close notes while the sampler is behind. A coarse close checks
  that with one load and one compare, under 1 ns. A tick on time counts as before. A thread is in one strand at a
  time: in such a tick, an execution counts on a thread only from the last close there of an execution not under
  it, and before that as waiting on no thread. So a pool thread that runs one coroutine's op to its end and takes
  up another's, open since before the gap, counts its time once, and `Peak threads` counts it as one thread.
- **A strand that moves while the sampler reads the threads counts once.** A strand a thread let go of after the
  sampler read the waiting strands, and before it reached that thread, was counted nowhere that tick; one taken up
  in that time was counted both waiting and on its thread. On their own time the two evened out, but the count of
  executions open lost the first: 64 strands handed between 8 threads in turns of 50 us read 2.2% fewer open at
  once, and so a fork's `Wall`, its time over that count, read longer than the op it ran in. Now the sampler reads
  the threads' new lines once more after the walk and counts a strand it missed as waiting, and one it found on a
  thread is not counted waiting too.
- **A registered fine label costs a coarse execution almost nothing,** where it cost about 0.6 ns: with 20 labels an execution
  is about 10 ns cheaper. At each start and end of a coarse op every registered label was gone through; now only when a fine op
  was called since the last.
- **`Allocated` raises the coarse floor by 29 bodies,** not 25.6: it adds up to 1.45 bodies to a coarse execution, about 36 ns.
- **An op keeps its own time while its forks work.** A strand that moved while the sampler read the threads was taken for
  counted when a fork of it had been found on a thread, and the op lost its own time for that tick: 8 queries, each with a
  fork at work, handed between 2 threads in turns of 50 us read 6% short, on a thread and `- off thread` together.
- **A session that stops while its sampler is late counts the time since its last tick.** That time was dropped, so the
  last op of a short program could read short by as long as the sampler was kept off a core.
- **An op that never suspends no longer reads time off thread.** A coroutine could wait at the tick, be resumed while the
  sampler was still reading the threads, and open its next op: that op was counted as waiting for the whole tick. An op opened
  after the tick is not counted in it now. And a thread that let a coroutine go just as another took it up could wipe the
  other's mark, so an op opened there read off thread until it closed; the mark now comes off in one step.
- **A sampler kept off a core is no longer called a pause.** Late ticks that the JVM's collections did not explain
  read `Paused: 282ms of pauses ... are counted as work`, though the program ran on meanwhile. Now the warning is
  `Sampler: it ran late for 282ms`, with what to do: leave it a core.
- **No warning for a fork that outlives its origin in an op of its own.** A coroutine launched in `batch` and not
  joined read `49.8% of the coarse time, mostly `batch`'s, came from tasks still working within it after it ended`,
  though its own op's row holds all its time. Now only work in no op of its own is said to be left out, and from 1%
  of the coarse time on.
- **A wait closed with `s.close` can no longer stay counted to the end of the session.** The close told the sampler
  only if the strand was still listed as waiting, and the thread that opened it could drop it from its list at that
  moment. It was rare, with many waits opened on one thread and closed on others: `- off thread` and `Concurrent`
  read too high.
- **A collection that stops the sampler while it reads the threads is a pause.** The sampler took the delay for its own
  slowness, and the pause counted as work. The more threads, the likelier.
- **`start()` loads the classes a session needs.** The JVM loaded some of them at their first use, in the
  middle of a session, and with the program's threads busy it took up to 74 ms to load one. The sampler sat
  that long in the middle of a tick, and what the program opened meanwhile read as open for the whole tick: a
  hundred coroutines on a pool read up to 1.7% over their time in the first session of a fresh JVM. Now none
  of ten runs stalls, and they read within 0.05%.
- **A fine op's start and end in two places take `enterFine` and `exitFine`**, in Kotlin as in Java. Breaking: the fine
  `enter` and `exit` are renamed, and their KDoc says they are not for normal use. They keep a stack per thread
  and look the thread up twice; a fine op that is one block takes `op { }`, or `try (var f = Profiler.fine(op))`
  in Java. The stack is one array, a long a level, and `exitFine` checks that the last `enterFine` opened its op:
  an `exitFine(X)` inside `op(X) { }`, or inside a scope of `X`, fails the run.
- **Java's block takes a key:** `try (var r = Profiler.coarse(REQUEST, request.id()))` names the execution in the report if it is
  among the slowest, as Kotlin's `op(REQUEST, key = { request.id })` does. It took `enterCoarse` and `exitCoarse` before.
- **Java's `fine(op)` costs what Kotlin's block costs.** It closed through `exitFine`, with its stack and a second
  look-up of the thread. Now its scope keeps what the thread was inside, as Kotlin's block keeps it in a local,
  and `close()` puts it back. A scope is made for each call, and the JIT removes it where the `try` is compiled.
  `close()` fails the run with another op open on top, is ignored and counted on another thread, as `exitFine`
  there is, and does nothing a second time. A scope never closed is not found.
- **Each table's name stands in its top-left corner**, over `Op`: `NESTED WALL TIME` or `OWN THREAD-TIME`, in a
  report and in a diff. The two tables share their groups of columns, and the name only stood in the line above.
  A rule above the header sets each table off from its notice.
- **A row marked `-` read up to 2% over its parent op's Wall shows that Wall, 100%.** The row is sampled and the
  Wall timed; executions that begin and end together keep their ends' error in the sum, and a hundred waits of
  200 ms read 101%. Further over, the row shows what was read.
- **The own table's heading says "summed over all known threads":** a thread
  counts from its first call to TickSnick for as long as it lives, and a thread that never calls it does not count.
  It said "all threads".

## 0.9.0 - 2026-12-16

- **A thread is not a strand.** A thread's work goes to a strand only while the strand is mounted on it, from
  `s.mount()` to `s.unmount()`; outside any strand the work is the thread's own, and no other thread can mount
  it. `currentStrand()` is the strand mounted on the thread, or null: it gave the thread's own strand, which
  failed the run once a reply came on another thread. `s.mount()` returns a scope whose `close()` is
  `unmount()`, for try-with-resources in Java. `s.open(op)` and `s.close(op)` open and close a coarse op in a
  strand from any thread, and put the strand on no thread: a thread that has it mounted may wait inside the op
  for the reply that closes it. Breaking: `s.proceed { }` is `s.mount { }`, `s.enter` and `s.exit` are
  `s.open` and `s.close`, and the coarse `enter` and `exit` are primitives.
- **`s.opAsync(op) { call }` times an async call in a strand:** the op is open from the call to the reply, no
  thread is held, and the future returned completes after the close. A throw from the call is thrown on after the
  close. Defined as `s.open`, the call, and `s.close` in `whenComplete`.
- **An `s.close` from a callback that finds a later op still open names two steps at once first:** the failure
  says the two ops most likely ran at once, and that work in parallel needs a strand for each part; a missed
  close comes second. On a thread, and in a strand mounted there, it still says an `exit` was missed.
- **A mount takes a strand over from another thread.** A reply's callback that mounts the strand before the
  block that sent the request has ended no longer fails the run, at random. The thread it left goes on in what it
  ran below the strand, and the sampler counts it there; an op it opens or closes in the strand while the other
  thread has it fails the run, since the strand would run on two threads at once.
- **One package, one function for one thing.** Everything is in `com.ticksnick`; `com.ticksnick.core` is gone.
  An optional argument is a default of its function, never a second function: `strand(parent =
  currentExecution())`, `exit(op, key = null)`, `s.close(op, key = null)`, the fine `enter(op, times = 1)`,
  `op(op, key = { null }) { }` and `op(op, times = 1) { }`; Java keeps its overloads. Breaking: imports from
  `com.ticksnick.core` are imports from `com.ticksnick`.
- **A sample counts the time its tick stood for:** the time since the tick before, less a pause in it.
  Counted 1 each and turned into time by the mean step, a stretch where ticks fell closer together than the
  mean read long, and a stretch where they fell further apart read short: an op waiting on no thread could
  read above 100% of its parent. A run file is format 4; format 3 still reads, its samples counted as before.
- **The ticks keep to a grid:** tick k is due k ticks after the first, moved at random by up to `jitter` of a
  tick either way, each move its own. Each tick's jitter carried over to the next, so the ticks wandered from
  the mean over a stretch. `jitter` is 0.5 by default, so a tick can fall anywhere in its step.
- **The first tick is taken before `start()` returns.** Its walk is slow, and work begun right after
  `start()` was counted from it.
- **A pause is what the JVM confirms, at the late tick.** A tick late by a step or more reads the JVM's
  collection count then: what it confirms comes out of that tick's time, and the rest - the sampler's core
  taken while the threads ran on - stays that tick's time, where it was spread over the whole run. A tick
  late only because the tick before ran long is not late.

## 0.8.0 - 2026-12-11

- **Primitives apart from what is written with them.** `com.ticksnick.core` holds the functions no other can
  be written with: `strand(parent)`, `currentStrand()` (new: the strand on this thread now), `currentExecution()`,
  the `Strand` class with `s.enter`, `s.exit(op, key)` and `s.proceed()`, and the fine `enter` and `exit`. Every
  other form - `op { }`, a bare coarse `enter` and `exit`, `strand()`, `s.proceed { }`, `s.op { }`, `s.exit(op)` -
  is in `com.ticksnick` or kept a member for Java, its KDoc opens with the spelling in primitives that defines it,
  and a test holds it to that spelling. The README lists both.
- **A key from an `exit`:** `s.exit(op, key)`, a bare `exit(op, key)` and Java's `Profiler.exitCoarse(op, key)`
  keep the key of a slow execution, as `op(op, key = { }) { }` does, so a request closed in a callback, and any
  op in Java, can be named among the slowest. A null key keeps none, in `op(op, key = { }) { }` too, which kept it as
  `null`. In Kotlin a bare `enter(op)` and `exit(op)` are top-level, as `op` is; Java
  keeps one class, `Profiler`, with `currentStrand()` added. A thread's own strand marked from another thread
  fails the run. Breaking: `Strand` is imported from `com.ticksnick.core`, and `s.proceed { }` and `s.op { }`
  are extensions, imported from `com.ticksnick`.
- **Strands, for work on another thread and work that waits.** `strand()` makes a line of work of its own under
  the op the calling thread is inside, `strand(parent)` under another; Java calls `Profiler.strand()`.
  `s.enter(op)` and `s.exit(op)` open and close a coarse op in it from any thread and leave the thread in its own
  strand. `s.proceed { }` puts the strand on the thread for a block, `try (var p = s.proceed()) { }` in Java, and
  `s.op(op) { }` is the three in one. The `propagating()` wrappers are gone: a pool task runs in `s.proceed { }`
  of a strand made where it is handed over. The failures name "the strand made by `strand()`", and where a
  coroutine is the cause they say what to do: keep suspend calls out of `op { }` and `proceed { }`, and `enter`
  and `exit` the op on a strand around them. A fine op exited on another thread is told to become coarse.
- **An execution left open in a strand waiting on no thread is reported at `stop()`,** as one a thread holds is:
  "`query`: 1 execution was still open at `stop()` and is left out of its figures". A missed `exit` on a strand
  made by hand was reported nowhere. The warning's remedy adds "and `exit` every op you `enter`".
- **The README names every lens** and what each is for, Concurrency among them; output.md says "strand" where
  it said "context".
- **The line under the wall table on a fork names its origin,** the op it sits under, not its "parent op": a
  parent op is the one an op is nested in. **The line on `% root` is left out where the block "Under multiple
  parents" shows no `% root`,** as when every op there sits under a fork.
- **A fine op on a fork that opens no coarse op of its own is only in the own table.** Its calls went to the
  origin's row while its time did not, so the wall table showed it under the origin as `?`, "called but never
  sampled". Its time and calls are now both left out of the origin's own time, by one rule: work is an
  execution's own only on its own strand. Its bytes still count for the origin.
- **Work on a fork with no op open is `(no op)`, not its origin's own time.** A fork caught between being put on
  a thread and opening its op counted as the origin's own time, so the origin's own row could read `Peak threads 2`
  beside `Pool 1`.
- **A Concurrency lens, for non-blocking work** (`Lens.CONCURRENCY`, `--lens concurrency`): what waited, apart
  from threads. `In flight` is `Concurrent`, moved here from Parallelism: how many of the op's executions were
  open at once. `Working` is the share of an op's time when something under it ran on a thread, and `Waiting` the
  rest. `Sequential` is how much shorter its forks' waiting on no thread could be, at most, had they all waited
  together: 50% for two queries awaited one after the other, 0 when they wait together. The Parallelism lens
  keeps `Threads`, `Running` and `Blocked`.
- **In the own table `Concurrency` is `Threads`,** the word now the Concurrency lens's. Its heading gives the
  thread-time the shares are of, summed over all threads, beside the active time: "out of 4.02s of thread-time,
  summed over all threads in 2.01s of active time". It read "out of 2.01s of active time", which was never the
  base of `Thread-time%`.
- **The own table's Concurrency lens has `Off thread`:** a coarse op's own time on no thread, its wall table
  `- off thread` rows summed per op. An op that only waited on no thread is a row, with no thread-time, where it
  was listed as called but never sampled.
- **A fork is no part of its parent op's time.** An op started in a strand of its own, made by
  `strand()`, runs beside the op it was started under, not inside it. It still sits under
  that op in the wall table, marked `>` as in `> query`, but its `% parent` is blank, and so is `% root` from there down;
  `Threads` and `Allocated` of the op above still include it, since it worked for that op. A
  `query` sent before a batch's own 500 ms of work read 61% of a batch that never waited for it, and workers
  read 100% of a caller parked on their join whatever the caller did meanwhile. Only a child op nested in the
  op, in its own strand, is a share of it. An op both nested in a row and forked from it has two rows there,
  and a warning says so.
- **An op's own time is all of its own strand's time outside its child ops,** waiting included: a caller
  parked on a join, or waiting on no thread while its forks run, reads that time as its own `- unlabelled` or
  `- off thread`. Before, it was left to the forks. Work in a fork outside any op of its own is no longer the
  op's own time.
- **No `- unlabelled` row alone under an op with no child ops.** It was the op's own time again, 100% of it,
  and said nothing the op's row did not. Beside a fine op or a child op it stays.
- **A cell shows one of three marks: a figure, `?` or blank.** A 0 is a figure that is zero for certain, and it
  prints: `Paused` 0 and `Blocked` 0.0 were blank. `?` is a figure that exists and TickSnick does not know.
  Blank is only a column that does not apply to the row: a root op's `Per parent` and `% parent`, a coarse op's
  `Long calls`. `Long calls`, `Long time` and `Longest` are 0 on a fine op with no long call, and `?` where its
  long calls are within the noise, since its own cannot be told from those of preemption and pauses; both were
  blank. `Per parent` is `?` where no run gives it, as on a split row of a run saved without own time. In a diff
  whose one side did not count allocations, that side's `Allocated` and `Per execution` are `?`, and so is the
  change; they were blank.
- **The Parallelism lens says where the threads are.** In the wall table, `Parallel` is `In flight`, and columns
  follow it: `Threads`, the threads inside the op's executions at once, its child ops' and a caller waiting on
  them included; and `Running` and `Blocked`, which split it by the thread's state. `In flight` counts the op's
  own executions, and the other columns include its child ops; a line under the table says so.
- **A row `- off thread` holds an op's own time on no thread:** an execution waiting for a reply or for a
  free thread. The `-` rows of a request that waits 80 of its 100 ms read 80% `off thread` and 20% on its
  thread, where the 80% was in no row before.
- **The Waiting lens is gone, into Parallelism.** In the own table `Concurrency` splits into `Running` and
  `Blocked`, as counts: eight threads queued on one lock read 1.0 running and 7.0 blocked. `Workers` is `Peak
  threads`. A fine op's row in the wall table reads its threads at once in one execution under `Threads`, split
  the same way. `Lens.WAITING` and `--lens waiting` are removed.
- **A run saved before this** reads a fine op's `Running` and `Blocked` as `?`.

- **Reading starts from `Profile`:** `TickSnick.load(folder)` is `Profile.load(folder)`, and `TickSnick.diff(before,
  after)` is `Profile.diff(before, after)`, the same from Java. Recording starts from `Profiler`, and reading from the
  type it gives: a profiler makes profiles. The `TickSnick` object is removed.
- **The chain form `x.op(L) { }` is removed.** As an extension on every type it showed up on every object, and on
  a strand it read as "this op in this strand" while it opened the op on the current thread, the strand
  ignored. In a chain, Kotlin's `let` places a label: `list.let { xs -> op(FILTER) { xs.filter { it.valid } } }`.

- **A fine op stays on one thread.** One open when another strand comes onto its thread, by `proceed`, fails
  the run: the other work would have been billed to it. A fine label entered inside `proceed` and still open at
  its end fails as left open.
- **A warning for coroutines that are not followed:** a coarse label opened at the top of a coroutine pool
  thread by a coroutine TickSnick does not follow is named, with how many times, since it is not under the
  label that started the coroutine.
- **A failure names a virtual thread without a name by its id,** `virtual thread #57`.
- **An execution waiting on no thread counts in `In flight`, and so in `Wall`.** A strand taken off its thread
  with a label open in it - a request waiting for its reply in non-blocking code, a coroutine suspended - is in
  flight, and the sampler counts it. Before, only executions a thread was inside counted, so a row of requests
  that mostly wait read a `Wall` many times the run.
- **Work still running within an op after it ended no longer fails the run.** It was always left out of every
  figure, so nothing printed was false, and its share of the threads' time inside ops is small in non-blocking
  code, where a few samples crossed the 1% that failed it. A warning says how much was left out and whose:
  ``0.3% of the coarse time, mostly `db`'s, came from tasks still working within it after it ended; that time is
  left out - wait for them inside the block that starts them``.

- **No label is singled out as the program's batch.** The run list shows each run's file, wall time and
  clock, without a column of the heaviest root operation's executions; the header has no `runBatch 6.34s
  per execution` line, in a report or a diff. That operation's `Mean` is in the wall table, as every
  operation's is. Gone with them: the warning that a diff's root operation ran a different number of times
  on each side, and a mixed folder by how many times it ran. Runs that differ in their batches still show
  as mixed when they are tagged (`tags = mapOf("batches" to 3)`).
- **Every text in the report is rewritten in plain words**: headings, notes under the tables, keys,
  header lines and warnings. Each sentence has a verb, and each `it` points to one thing. The report
  says **op**, not operation, and always with its noun: **root op**, **parent op**, **child op**. The
  column head `Operation` is `Op`, and the row of time under no label is `(no op)`. The tables' headings
  say what they show: `NESTED WALL TIME - Each execution is timed from its start to its end, with the
  child ops that ran in it. An op is placed under its parent op`, and `OWN THREAD-TIME - Each op's own
  time, in thread-time`. The warning about mixed runs no longer says the run list shows which run has
  what, which it never did.
- **The README ends with Words**: every term the report uses, with its one meaning.
- **A filter for the rows**: `render(filter = Filter.of("wall >= 100ms"))`, the same on `TickSnick.diff`, and the
  CLI's `--filter "wall >= 100ms"`, once for each condition. The keys so far are `wall`, a time, and in a diff
  `change(wall)`, in % of before. A row is shown when it may pass - either end of its interval, either side of a
  diff -, a parent op stays while a child op of it passes, and every row left out is named under its parent op:
  `not shown: dependencies`. A line under each table's heading says the filter and how many rows it left out.
- **Every op is a row.** The fold of small fine ops into `and N more` (under 0.5% of their parent op, or past six
  rows) is gone: a row that is missing reads as never called. A filter is the way to fewer rows.
- **Kotlin code compiled against 0.7.0 must be recompiled:** `render` and `TickSnick.diff` take a new parameter,
  `filter`. Java callers are unaffected.
- **One rule for every label: it closes as the last one open in its own strand**, a thread's own or one made
  by `strand()`. Every way to break it fails the run, with a sentence that names the labels and the cause. New:
  an `op` block is checked at its close too - closed while a label opened after it is still open, which is a
  missed `exit` or a coroutine that suspended in between, or ended on another thread than it began on; a strand
  that closes the execution it was made under; one strand on two threads at once. An `exit` with nothing open
  is still ignored, but when its label is still open in another thread at `stop()`, the run fails: it was
  entered in one thread and exited in another. `exit(B)` with `A` open on top no longer closes `A`, and
  `expectBalanced()` in a strand checks only what the strand opened.
- **Breaking: `captureCoarse()` and `withCoarse()` are gone, and `CoarseContext` is `Execution`.**
  `Profiler.currentExecution()` does what it did, and `withCoarse(parent) { }` is `strand(parent).proceed { }`.
  An execution takes 64 bytes, was 56: it remembers the strand that opened it.
- **The failure for tasks still running after their execution ended says tasks**, not tasks an execution handed
  off: `...came from tasks still working within it after it ended - wait for them inside the block that
  starts them`.
- **A blank cell holds nothing: a column that does not apply to the row, or a zero.** A usual figure prints:
  `Per parent` 1 on every row with a parent op, and `Parallel` 1.0 where the executions ran one at a time.
  `Parallel` under 1.1 reads 1.0, the figure Wall is divided by. A diff prints both sides' 1s, and a `Parallel`
  of 1.0 on both is `=`. Still blank: a root op's `Per parent` and `% parent`, `Paused` 0, `Waiting` where
  nothing waited, and `Long calls` within the noise. A `Parallel` no sample caught is unknown, and reads `?`.

## 0.7.0 - 2026-11-17

### Two views: brief by default

- **A report and a diff are brief by default.** The tables show the basis: each operation's time
  (`Wall`, `Thread-time`), its share (`% parent`, `Thread-time%`), how many times it ran (`Executions`,
  `Per parent`, `Calls`) and the price of one (`Mean`, `Thread-time per call`). Right under each table's
  heading, the line `Lenses not shown: Parallelism, Waiting, Memory, Latency - open one with --lens; the
  full view, every lens and every interval, is --view full` names what it leaves out.
- **A certain figure is written without its interval** in the brief view (`6.34s`), a loose one as its
  range, an unknown one `?`, on the header lines too (`runBatch 6.34s per execution`).
- **A brief diff is one line a row:** Time and Share as `before -> after` and the change, the sides aligned
  on the arrow, Work and Cost the change only; a change that moved as one value when it is certain or
  small, `-94%`, `↓-94%` in Unicode; a row on one side only with no arrow.
- **Under each brief table, first, the key to its forms**, a diff's with a second to its changes; none with
  one run. No `slowest:` lists unless Latency is open, and only the notes on what is shown.
- **Lenses open one by one:** `render(lenses = setOf(Lens.LATENCY))`, the same on `TickSnick.diff`, and
  the CLI's `--lens latency`, once for each. An open lens's columns follow the basis; in a brief diff they
  read `before -> after` and the change, as Time and Share. The line under each table's heading then names
  only the lenses still closed, or says `All lenses shown`.
- **Kotlin code compiled against 0.6.0 must be recompiled:** `render` and `TickSnick.diff` take new
  parameters, `view` and `lenses`, and a Kotlin call with defaults goes through a method whose shape changed.
  Java callers are unaffected.
- **`render(view = View.FULL)`, `TickSnick.diff(before, after, view = View.FULL)` and the CLI's `--view
  full`** give every lens and every interval, a diff three lines a row; its tables say `This is the full
  view, every lens and every interval`, and how to go back.
- **Every figure has an interval**, the lenses' too: the percentiles, `Max`, `Parallel`, `Wall-time`,
  `Concurrency`, `Workers`, `Pool`, `Long calls`, `Long time`, `Longest`, and the counts. `Max` and
  `Longest` are the mean of the runs' largest, no longer the largest of all runs. A count the runs differ
  in has its interval instead of a `~` and its mean.
- **Every `|` between groups is drawn**, an empty cell's too, and the columns of a group are three spaces
  apart. Each column is as wide as its widest cell, in both views.
- **A number that is not 0 but rounds to 0** at its places is written below its last place, with its sign:
  `+-<0.1%`, `-<0.1pp`, `<1`, never `0.0` or `-0.0`.
- **The change key says why a change is unknown:** `? is unknown: the change is within its sides' run-to-run
  noise, and more runs would tell`.

### How a figure is written

- A cell holds a figure, `?` or nothing. `?` is a figure that could not be measured, or was measured too
  little to say: a percentile with too few executions, a label never sampled where it was called, `Allocated`
  on a virtual thread, a run without a tag's value (a run that did not count `Allocated` reads `not counted`),
  an unknown CPU clock, an execution missing from the run list. It was `-`, which reads as zero in many
  tables. A blank cell has nothing to look at: the column's usual value or a column that does not apply to the
  row.
- `Paused` 0 is blank, not `-`; `unlabelled` has no `Executions` (was `own`); `(no operation)` shows only
  its time; `Long calls` within the noise is blank; a row on one side of a diff is blank on the other.
- In a diff, `Per parent` 1 and `Paused` 0 print where the other side has a figure, and the header's
  `Paused` line is left out when neither side paused.
- A note under the wall table, with the Latency lens open, says what a percentile's `?` needs: p50, p90
  and p99 need 2, 10 and 100 executions in a run.
- **A figure is written by how sure it is**, the same in a report and a diff, everywhere: the tables, the
  header lines and the headings. Up to 20% of the figure, the figure and its interval relative to it:
  `6.34s +-5.0%`, a percentage in points, `63% +-9.2pp`. Wider, the interval's two ends: `370..560ms`, a
  share's stopping at 100%. As wide as the figure or more, so that it would reach 0: `?`. A diff's header
  lines printed each side as its plain mean, now by this rule too (`117s +-0.4% -> 91.6s +-1.8%`), and the
  own table's heading its active time. The forms `35 +-3s` and `63 +-9.2%` are gone.
- **A change in a diff is judged on its own interval**, in the tables and the header alike. Its
  direction is certain when at most 20% of its interval lies across zero; it is small when its whole
  interval stays within 5% of before (a share's points against the share before). With a certain
  direction it moved; with none it did not move, `=`, when small, and is `?` when not. A change from or to
  a figure that is `?` is `?` too. A share that moved by less than a diff prints is no longer `=` by that
  alone.
- **A change that moved is written by its real values**, the end nearer zero first: `-18..-30%`,
  `4.7..5.9pp`, `-3.7..-5.7s` in the header, and across zero `1.3..-35%`. A range takes no `+`; one value
  carries its sign, `+1.0pp`. In Unicode an arrow comes first, `↓-18..-30%`, `↑4.7..5.9pp`. A decrease
  stops at -100%.
- **An interval's ends have at most two significant digits each**, a figure's range and a change's:
  `0.15..2.4s`, `7.3..11%`, `180..300%`; never more places than the column writes (a change's tenths,
  `-0.3..-0.7pp`). A certain figure keeps three digits on its one value, `6.34s +-5.0%`.
- **`Waiting` replaces `Runnable / Waiting`**: the part of a row's time spent waiting, blank where
  nothing waited. Runnable was 100% less it. `HOW TO READ THIS` says that waiting is a part of the
  thread-time beside it, not added to it.
- The warning on runs that shared a JVM says `every interval is too narrow`; it said `the +- is too
  narrow`.

### The two tables

- Each table is named by the time it shows: `NESTED WALL TIME`, each row its whole span under its
  parent, was `COARSE OPERATIONS`; `OWN THREAD-TIME`, each operation outside the operations inside it,
  was `COARSE AND FINE OPERATIONS`. Both hold coarse and fine operations, and the first column of both
  is `Operation`; the wall table's was `Coarse operation`.
- **The columns go by what they answer.** Each group is named over its columns, and the groups come in
  one order in both tables and both views: Time (`Wall`, `Thread-time`), Share (`% parent`,
  `Thread-time%`), Work (`Executions`, `Per parent`, `Calls`), Cost (`Mean`, `Thread-time per call`),
  then Parallelism (`Parallel`; `Wall-time`, `Concurrency`, `Workers`, `Pool`), Waiting, Memory
  (`Paused`, `Allocated`, `Per execution`) and Latency (the percentiles and `Max`; `Long calls`, `Long
  time`, `Longest`). They were `Load`, `Allocated`, `Long` and `Spread`. Allocated's `Total` is
  `Allocated`, the own table's `Time` under `Long` is `Long time`, and the note under the own table
  starts `Long calls:`.
- **One run is said right over each table**, since its figures print plain, as certain ones do: `1 run:
  no interval, so any figure below may be loose or unknown - run at least 3 times to tell`. A diff names
  the side, `1 run before`, `1 run after` or `1 run on each side`, and its headings no longer claim an
  interval then. The `Runs: 1` warning asks for 3 runs too; it said `shares hold, durations need a second
  run`. Two runs get a line too, `2 runs: the interval is too wide to say much - run at least 3 times to
  tell`, unless the other side of a diff has one run, whose line is then the only one.

### The own table

- `Thread-time` comes first and `Thread-time%` second, in a report and a diff, and a report is sorted by
  `Thread-time`: a diff is read by how much time changed. In one run the two sort the same. A diff
  marks `Thread-time` with `v` too, its rows sorted by the change in it.

### The wall table

- `Under multiple parents` has a heading of its own, in the table's places, naming only the columns it
  shows, and a `% root` column where `% parent` stands: each operation's share of the root's Wall.

## 0.6.0 - 2026-11-12

### How a figure is written

- A unit sticks to its figure, and the one space is between a value and its interval: `3.27s +-77%`,
  `57 +-0.3%`, `-2.46 +-6.17s`, `+5.3 +-0.6pp`.
- A change that could be noise has its `?` on the value: `-27? +-67%`, `+5.3? +-0.6pp`.
- `Profile.render(unicode = true)`, `TickSnick.diff(before, after, unicode = true)` and the CLI's
  `--unicode` print `±`, `µs`, `→`, `—`, `…` and `×` in place of `+-`, `us`, `->`, ` - `, `...` and `x`.
  ASCII stays the default.

### Runs and profiles

- `Profiler.stop()` returns a `Run`, which was `Profile`. `TickSnick.load(folder)` returns a `Profile`,
  which was `ProfileRuns`. A profile is how a program behaves, and a run is one measurement of it.
- Saved runs are `.tsr` files and start with `ticksnick-run 3`. Older files are refused.
- `Profiler.start(stepMillis = ...)` is now `tickMillis`.
- `op` is inline, so code that calls it must be compiled against this version.
- A missing folder says so, `no profile at 'runs/x': no such folder`, and every message quotes its path.

### Tags and setup

- `Profiler.start(tags = mapOf("warmups" to 2))` and `Profiler.tag(name, value)` say what a run cannot
  say by itself.
- A run saves its setup: Java version, JVM, OS, CPU, processors, heap, collector, the JVM flags that
  change how it runs (heap, collector, processors and memory pages, compiler) and no others, and the
  JVM's identity.
- Every report prints `Tags` and `Setup` lines under its warnings. A diff prints every tag and what
  differs in the setup.
- A folder whose runs differ in a tag, the setup, the tick, the wait strategy or `allocations` gets one
  warning, last and never cut by the cap of ten, and runs of one JVM get another.

### One set of tables

- A report and a diff have the same columns, names and forms, however many runs are behind them. The
  report over runs gains `Per parent`, `Parallel`, `Paused`, `Max`, `Runnable / Waiting`, the `-` rows
  under coarse rows, and the fine table's other columns.
- A report prints the same lines however many runs are behind it. One run gains `Runs`, the run list and
  its root row; several gain `Cores`, `Sampling` and `Sampled`.
- A diff has everything a report has. A row is three lines: before, after, and the change.
- `and N more` is a row, with the time of the rows it folds: what adds up. Their calls, of different
  operations, are left blank.
- Fine-label time under no coarse row, a label not in the tree, a closed execution and `on a CPU` over
  what the CPU allows are warnings now, so they reach a report of several runs and a diff.
- The coarse table has groups, `Load` and `Long`, as the fine table has. `Runnable / Waiting` moved into
  `Load`, before `Mean`.
- The fine table has no `Trust` group: `Hits` and `Noise` are gone. The `Sampled` line says how many
  samples there are.
- `Execs` is `Long calls`, and `Per call` is `Thread-time per call` in every table.
- The line under the fine table names both kinds of label it leaves out: `2 operations called but never
  sampled: parse, visit; 1 never called: emit`.
- `+-` is on what says how much, `Runnable / Waiting` included, and not on percentiles, `Max`, or the
  `Long` and `Spread` groups. `Allocated` is counted and has none: the mean of the runs, plainly.
- `faster`, `slower` and `unclear` are gone. A change that could be noise is marked `?`, held to 5%
  divided by the number of changes in the diff, with a note under the table.

### Warnings

- A report of several runs and a diff show each run's own warnings, as a report of one run did. The
  same warning from several runs is one line that says how many, its figures as ranges: `Paused:
  1.20s..1.45s of pauses, 3.10%..3.60% of the run, is counted as work in the times below (2 of 3 runs)`.
- A diff shows the warnings of both its profiles, each naming its profile.
- The warnings are a `WARNINGS` section under a heading, each two spaces in and a cause line further
  in, in place of `CAREFUL` on every line. Every warning is reworded to say what happened, why it matters
  and what to do, for someone new to TickSnick; its subject is a name the report shows, and code is in
  backticks: `` `visit`: 12.0% of its time is in calls over 1.00ms, which its per-call time hides -
  register it coarse, `registerCoarse("visit")` ``. Several became one: the pause warnings, the
  one-run warnings of a report and a diff, the checks of Runnable against CPU time, the clock moving
  during a run and across runs. A root operation run a different number of times is named among what
  the runs differ in. Two are gone: threads that ran a label one at a time, which the `Workers` and
  `Pool` columns show, and CPU clock readings dropped for going backwards.
- A label still open at `stop()` is named, `` `parse`: entered and never exited by `stop()` ``, and so
  is a coarse execution still open; a run saves their names.
- A failed run, stopped by a leaked label, a crossed `exit`, work billed to a closed execution or an
  error in the sampler, is left out of its profile: the report opens with `FAILED: 1 of 4 runs, left
  out of the profile` and each failed run's file and failure. When every run failed there is no
  profile, and the report is that banner alone; so is a diff with such a side. A failure is not a warning, and is not repeated as one.
- `Profiler.start(strict = false)` is gone: a leaked label, a crossed `exit` and work billed to closed
  executions always fail the run, since its figures would be false.
- The floors are recommended limits, rounded up to two digits, the second 0 or 5, and the check uses
  the rounded figure: `` `request`: its executions, 1.20us, are under the recommended 3.5us (Allocated
  adds 650ns) ``. The coarse floor is 100 bodies, about 2.5 us; each registered fine label and counting
  allocated bytes raise it, and the warning names what raised it.
- The run list's `clock` and a diff's `Clock` line are `CPU clock`.

### Callable from Java

- `Profiler` and `TickSnick` are called statically: `Profiler.start()`, not `Profiler.INSTANCE`.
  `start` has overloads that drop arguments from the right.
- Handles are `int` in Java. `registerFine`, `registerCoarse` and the families' `get` return one.
- `enterFine`, `exitFine`, `enterCoarse` and `exitCoarse` are `enter` and `exit` under Java names.
  `enterFine(op, times)` is new, in Kotlin `enter(op, times)`.
- `Profiler.fine(op)`, `fine(op, times)` and `coarse(op)` enter and return a `FineScope` or a
  `CoarseScope` for try-with-resources. `close()` exits. Nothing is allocated.
- `registerFine(name, Kind.class)` and `registerCoarse(name, Kind.class)` register an enum family.
- Calling from Java changes nothing in Kotlin.

### The sampler on small machines

- With fewer than 4 processors the sampler parks between samples by default instead of spinning,
  which held one of them. `wait = WaitStrategy.SPIN` still spins.
- The report has a `Sampling` line: the tick achieved, and whether the sampler held a processor or
  left it free. A spinning sampler on fewer than 4 processors is named with the remedy.

### Fine calls per coarse execution

- Fine calls are counted on the coarse path they ran under. A `-` row shows its calls in
  `Executions`, its calls per execution of the row in `Per parent`, and its own time per call in
  `Mean`. A label called on a path and never sampled there gets a row with its calls, and `-` for its
  time; in a run where it was not sampled it counts at 0 in `Mean`, as in `Wall`.
- `x parent` is now `Per parent`, and its figures have no `x`: `5,262`, and `3` for what was `x3.0`.
- `in all, under N operations` is gone. A row on more than one parent says `(3 parents)`, and its whole
  is a row of `Under multiple parents` right under the tree, coarse and fine sorted together by Wall. A
  recursive operation counts once there, its nested executions inside its whole.
- Diffs show the `-` rows under coarse rows, and a `Per parent` column. What a diff shows has the
  name and form it has in the report.
- Each coarse execution costs a little more for every registered fine label, and the coarse floor
  check takes the number of fine labels into account.

### Bytes allocated per coarse execution

- `Profiler.start(allocations = true)` counts the bytes allocated under each coarse path, on every
  thread that runs under it. Off by default.
- Every report and diff gains an `Allocated` group in the coarse table: `Total`, the row's coarse
  children and every thread under it included, which adds up down the tree, and `Per execution`.
  Without the setting the tables are unchanged.
- Each coarse execution costs more with it on, and the coarse floor check takes that into account.
  A diff warns when only one side counted.
- On a JVM that cannot report allocated bytes the session runs without them and the report says so.
  On a virtual thread, where the JVM gives none, a row and every row above it read `-`, never 0, and
  a warning says why.
- `Allocated` counts the program's bytes only: the label's own context, one per execution, is left
  out, and an execution under a context borrowed by `propagating()` adds nothing of TickSnick's. An
  execution that allocates nothing reads 0.

### Floors that follow the machine

- A body, a fixed piece of CPU work, is timed once a second during a session, and `System.nanoTime()`
  against it once at `stop()`. Both are saved with the run.
- The fine floor is 2 bodies and the coarse floor 100 bodies, read at the run's body: about 50 ns and
  2.5 us on a fast machine, more on a slower one or at a lower clock. The coarse floor rises with a
  slow `nanoTime`. A session too short to time a body is read at 25 ns a body.
- A label under its floor in several runs of a profile is one warning, its floor a range where the runs
  differ: `` `visit`: its calls are under the recommended 60ns..70ns ... (2 of 3 runs) ``.
- ``The labels, mostly `parse`, may add up to P to the work inside them and W to the wall time - fewer,
  larger labels cost less`` warns when the hooks, at their budgets and the run's body, may add more than
  1% to the work inside labels; W is the most they can add to the wall time, all on the run's critical
  path. A batch label counts as one hook entry for its n calls; a run saves how many times each fine
  hook ran.
- The README says what TickSnick costs: the sampler's core, each label, a hand-off, and what runs in the
  background.

### Fixed

- Calls made right after `Profiler.start()` are counted. `start()` returns once the sampler has
  taken its starting counts; a session shorter than the sampler thread's start-up counted no calls.
- A long operation name no longer pushes its row out of line. Each table's name column grows to the
  longest name in it, and the rules grow with it. Names are not cut.
- A fine label no longer shows in a coarse row's own time where it never ran. The sampler read a
  thread's fine label and its coarse execution one after the other, and a thread that closed both in
  between was charged to the parent: a row with no calls, and an extra parent in `(N parents)`. The
  two are now read as one instant.
- The check of `Runnable` against CPU time reads a thread from when it is first seen. When another
  thread had labelled before `start()`, a thread that started labelling after it was left out for up to
  a second, so a shorter session checked only the earlier, idle thread.
- `expectBalanced()` judges only labels placed with `enter`. A lexical `op` around it, or a context a
  task borrowed with `propagating()`, read as a leak. A leak is named by the label `enter` opened.
- Hand-placed labels nest to any depth: past 64, `exit` no longer undoes the wrong level. An `exit`
  with no label open is ignored.
- With `wait = PARK` or `SLEEP`, no pause is counted, charged to a row or taken out of the wall time:
  the sampler's lateness is the scheduler's, and the report says pauses were not measured.
- No `Thread-time%` bound where nothing is labelled fine, or where every labelled sample waited.
- An error in the sampler fails the run; it ended sampling and left a run that read as whole.
- `stop()` on an interrupted thread finishes the session. `start()` refuses a `tickMillis` of 0 or
  less and a `jitter` of 1 or more.
- A batch label, `op(x, times = n)`, is judged against the floor per entry, as its hook runs.
- `Runnable / Waiting` leaves out a run that did not read the state or never caught the row. A diff's
  change from 0 is blank, not `+Infinity%`.
- `stop()` no longer throws `NullPointerException` while another thread is inside a coarse operation
  opened with a key.
- A coarse operation that hands work to other threads is no longer told it is too short to time: the
  1% check counts each execution once, not once per thread inside it. One under the floor is told so,
  whatever its share.
- No warning that fine-label time is under no coarse row in a run that uses no coarse label.
- The `Thread-time%` bound sets each thread's samples against its CPU time over the same windows.
- Work billed to a closed execution fails a run shorter than a second, or in its last second, as it
  fails a longer one.
- A damaged run file is refused with a message.

## 0.5.0 - 2026-10-27

### Runs are saved to folders and read as a set

- `Profile.save(folder)` writes the run as a new file in the folder, named by the time, and returns
  the file. Two runs saved in the same second, from two threads or two JVMs, get two files.
- `TickSnick.load(folder).render()` reports every run in the folder as one. Each figure is the mean
  of the runs with its 95% interval (Student's t), with one sample per run. The report lists the
  runs with their wall time, clock and the durations of the root operation.
- `TickSnick.diff(before, after)` compares two folders. Each change has a 95% interval (Welch's t).
  A row says `faster` or `slower` only when the whole interval is on one side of zero, and
  `unclear` otherwise.
- A folder of one run renders as a single report, with a warning that its times have no interval.
- In the report over runs, a fine label that was called in a run but never sampled counts as 0 in
  that run, not as missing.

### Breaking changes from 0.4.0

- `Profile.save(path)` is now `Profile.save(folder)`. Use `TickSnick.load` and `TickSnick.diff` in
  place of `Profile.load`, `Profile.render`, `diffFrom` and `diffAgainstLatest`.
- The public API is what a user calls:
  - `Profiler`: `start`, `stop`, `registerFine`, `registerCoarse`, `enter`, `exit`,
    `expectBalanced` and `release`.
  - `op`, `captureCoarse`, `withCoarse` and the `propagating` wrappers.
  - `TickSnick`, `ProfileRuns.render` and `WaitStrategy`.
  - `Profile`, whose only member is `save`.

  Everything else is internal.
- The command line takes folders: `render <folder>` and `diff <before> <after>`.
- Profiles are saved in format 2. Files saved by 0.4.0 and earlier are refused, not misread.

### The report

- All warnings are in one `CAREFUL` section under the report's first line, worst first. Each has the
  same shape: what it is about, what happened, and what it means or what to do.
- The logo is printed once per JVM and is not part of any report.
- Percentiles are exact up to 2,624 executions of an operation. Past that they are within 0.8%.
- A GC pause on a row run by several threads is counted once, not once per thread.
- Past 30 degrees of freedom, the interval uses the t distribution, not 1.96.

### Fixes

- A report taken while an operation recorded its 2,625th execution could lose that operation's
  durations.
- The command line prints a message and exits with code 2 on a bad argument, an empty folder or a
  file of another format, with no stack trace.
