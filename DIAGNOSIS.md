# DIAGNOSIS: Odo Rides daily settlement (`BatchTally`)

Written **before any code change**, from running the starter as delivered
(commit `chore: import Odo Rides settlement starter as delivered`). Line numbers
refer to the original `src/main/java/BatchTally.java`. Raw output is in
[`evidence/before/`](evidence/before).

Environment: Windows 11, JDK 21 (javac/java 21 and 25 behave the same), 150 log files × 60 trips,
expected answer from `data/EXPECTED.txt`: grand total **31,961,066** pesewas, pool fares
**2,916,834**, **662** pool settlement notes.

---

## 1. What I observed

### 1.1 Stress harness, as delivered (`stress 200 16`, repeated 5 times)

| Repeat | Wrong runs | Runs with a crashed worker | Correct | Readers opened / closed |
|-------:|-----------:|---------------------------:|--------:|------------------------:|
| 1 | 200 / 200 | 32 | 0 | 30,000 / 0 |
| 2 | 200 / 200 | 44 | 0 | 30,000 / 0 |
| 3 | 200 / 200 | 42 | 0 | 30,000 / 0 |
| 4 | 200 / 200 | 41 | 0 | 30,000 / 0 |
| 5 | 200 / 200 | 67 | 0 | 30,000 / 0 |

Typical wrong runs (see `stress_200x16_repeated.txt`):

```
run 0: grand 27757018 (expected 31961066), pool fares 2548019 (expected 2916834), pool settlement notes 549 (expected 662), a worker thread crashed
run 2: grand 31830948 (expected 31961066), pool fares 2916834 (expected 2916834), pool settlement notes 495 (expected 662)
```

### 1.2 Thread sweep (`stress 100 N`)

| Threads | Wrong | Crashed-worker runs | Correct |
|--------:|------:|--------------------:|--------:|
| 1  | 0   | 0  | 100 |
| 2  | 100 | 7  | 0 |
| 4  | 100 | 13 | 0 |
| 8  | 100 | 26 | 0 |
| 16 | 100 | 23 | 0 |
| 32 | 100 | 28 | 0 |

**With one thread the job is always right; with two or more it is always wrong.**
The parsing and arithmetic are correct. The defects are in how threads share state.

### 1.3 `run` (the real job, 8 threads), repeated 5 times

| Run | Total paid to drivers | Pool fares | Pool trips | `ConcurrentModificationException`s on stderr |
|----:|----------------------:|-----------:|-----------:|------------------:|
| 1 | 23,575,693 | 2,250,053 | 439 | ~60 |
| 2 | 23,278,475 | 2,257,997 | 444 | ~55 |
| 3 | 22,280,072 | 2,100,380 | 401 | ~70 |
| 4 | 23,980,308 | 2,330,383 | 473 | ~52 |
| 5 | 24,022,253 | 2,187,583 | 436 | ~53 |

Expected 31,961,066. A cold single run **underpays drivers by 25–30%**, prints a
plausible-looking report, and **exits with status 0**. Thread names reach
`pool-1-thread-79` on an 8-thread pool, because each crashed worker is quietly
replaced by a new one.

### 1.4 File-handle probe

A probe (opening a log the way `openLog` does and never closing it) showed that on
Windows the leaked reader **locks the file**: `Files.delete` fails with *"The process
cannot access the file because it is being used by another process"*, and succeeds
once the reader is closed.

### 1.5 Classification

| Failure | Kind | Notes |
|---|---|---|
| Driver totals too low | **Under load (any concurrency), size varies run to run** | Always wrong with ≥2 threads; the amount lost changes every run |
| Pool settlement notes too low | **Under load, size varies** | Every multithreaded run |
| Worker thread crashes (`ConcurrentModificationException`) | **Intermittent** | 15–35% of warm stress runs; ~every cold `run` |
| Pool fares wrong | **Intermittent** | Mostly when a worker crashed, sometimes from a lost update |
| Readers never closed (30,000 / 0) | **Deterministic** | Every file, every run; only *hurts* once handles run out, so the symptom shows up "after a while" |
| Silent exit 0 with wrong totals | **Deterministic** | Nothing marks the run as failed |
| Unknown trip type ignored | **Deterministic (latent)** | No such type in today's data; turns into a silent loss on the day deliveries launch |

---

## 2. Defects, root causes and why they are intermittent

### D1. Lost updates on the per-driver totals (`HashMap`, line 19, 49, 51)

**Mechanism.** `totals.put(key, totals.getOrDefault(key, 0L) + share)` is a
*read-modify-write* on a plain `HashMap` shared by every worker. Two workers paying
the same driver both read 2,000, both add their share, and both write; one
trip's earnings vanish. `HashMap` is also not safe for concurrent structural change:
a resize running while another thread `put`s can lose entries outright (and on
some JDKs it corrupts the bins). `final` only freezes the *reference*. The map behind it
is still mutable and unguarded (the comment on line 18 is wrong).

**Why it varies / why under load.** It only goes wrong when two threads interleave
inside the few instructions between `get` and `put` for the *same driver*. With 12
drivers and 9,000 trips, collisions happen on every run with ≥2 threads, but how
many happen depends on OS scheduling, core count and JIT state, so the shortfall is
different every run (31.73M, 31.78M, 31.83M …). With one thread nothing can
interleave, which is why the sweep shows a perfect 100/100 at 1 thread.

**Business risk.** Drivers are **underpaid, silently**, on every busy day. No error,
no exception, plausible numbers. This is the exact symptom finance is spot-checking for.

### D2. Unsafe shared `ArrayList` of pool notes, with an O(n) check-then-act (line 21, 61–67)

**Mechanism.** `addWarning` iterates the shared `ArrayList` and then `add`s:
- iteration while another thread `add`s → `ConcurrentModificationException`, which
  **kills the worker mid-file**;
- two concurrent `add`s can write the same slot / lose a `size++` → notes lost
  (495–615 instead of 662), and in rarer interleavings `ArrayIndexOutOfBoundsException`
  during the internal grow;
- the "already seen?" scan and the `add` are not atomic, so the de-duplication
  doesn't hold under concurrency either.

The scan is also O(n) per pool trip (O(n²) per day). As the list grows through the
day, each scan takes longer, so the window in which another thread can modify the
list **grows with load**.

**Why intermittent.** A crash needs another thread to `add` *during* an in-flight
iteration. That window is widest when code is still interpreted (cold JVM). So a cold
`run` crashes dozens of times, while the warm, JIT-compiled stress loop crashes in only
15–35% of runs (and its first runs, 0 and 1, are the ones that crash). Bigger days
mean longer lists, longer scans and more crashes.

**Business risk.** The pool report is wrong. Worse, each crash drops **every remaining
trip in that file** for every driver (see D3). This is how one run loses 25–30% of the
day's earnings.

### D3. Worker failures are swallowed; the job reports success (line 56–58, 72–74, 147)

**Mechanism.**
- Work is handed over with `execute(Runnable)`. An exception thrown in a worker goes to
  the thread's uncaught-exception handler; the executor replaces the thread and
  carries on. `tally` never learns that a file was only half-read.
- `IOException` is caught and turned into a `println`, then that file is skipped.
- `awaitTermination(1, MINUTES)`'s boolean result is ignored. If a busy day takes
  longer than a minute, `tally` sums `totals` **while workers are still writing**, and
  the stragglers' trips are left out.
- `runOnce` always exits 0.

**Why intermittent.** This defect is deterministic; it hides the intermittent ones.
It turns any transient failure (a crash from D2, a file that can't be opened because of
D4, a slow disk) into a smaller total instead of a failed run.

**Business risk.** High. Missing money is reported as a successful settlement, so
the payout goes out. This is why the founder "can't pin it down": the job never
says it failed.

### D4. Log readers are never closed (line 40, 88–96)

**Mechanism.** `processFile` opens a `BufferedReader` and never calls `close()`;
there is no try-with-resources. The OS handle is released only if and when the GC
happens to run the `FileInputStream` cleaner. The stress counter proves it:
**30,000 opened, 0 closed**.

**Why "after a while" / under load.** Each run leaks one handle per file. A long-lived
process, a big day, or several runs back to back pile up handles until the OS limit
(e.g. `ulimit -n` 1024 on Linux) is hit. From then on every `open` fails with
*Too many open files*. How quickly that happens depends on GC timing, which is
nondeterministic. On Windows an open handle also **locks the file** (probe above), so
the uploader cannot replace or rotate a log while the job holds it. Combined with D3,
an unreadable file is just a `println` and the day's totals come out short.

**Business risk.** Explains "after a while it starts failing to read new trip
files". Whole files of trips go unpaid, and eventually the job fails every run.

### D5. Lost updates on `poolFares` (line 20, 52)

**Mechanism.** `poolFares = poolFares + value` on a plain `long` field is a non-atomic
read-add-write from many threads, so updates are lost the same way as in D1. (`long`
writes are not even guaranteed atomic by the JLS §17.7 without `volatile`.)
No happens-before edge covers it except the implicit one from `awaitTermination`,
and that one is lost when the timeout in D3 is hit.

**Why intermittent.** Only ~1 in 14 trips is a pool trip, so collisions are rarer
than in D1. Most wrong pool-fare figures come from crashes (D2), the rest from
genuine lost updates.

**Business risk.** The pool fares report doesn't reconcile with revenue, so finance
can't trust the pool numbers.

### D6. Unknown trip types are silently ignored (line 48–54)

**Mechanism.** `if STANDARD … else if POOL …` has no `else`. A record of any other
type, such as `DELIVERY` next month or a typo like `Pool`, contributes **nothing**
and raises nothing. A malformed line (missing field, non-numeric fare) throws
`ArrayIndexOutOfBoundsException` / `NumberFormatException`, which kills the worker and
drops the rest of the file (D3).

**Why it matters now.** Deterministic, and latent today because the data only holds the
two known types. It is exactly the failure the founder described: "the last time a new
trip type was bolted on, the totals silently went wrong for a week". Business rules
live as string comparisons scattered through the code, and the compiler cannot
point to the places that need a new case.

**Business risk.** On the day deliveries launch, every delivery driver is paid 0
for deliveries until someone notices by hand.

### D7. Smaller issues

- `FileReader` uses the platform default charset (line 90). It is harmless for today's
  ASCII logs, but it is environment-dependent. → use `Files.newBufferedReader(path, UTF_8)`.
- The executor is not shut down on the error path, so a thrown exception leaks threads.
- Mutable result fields (`totals`, `poolFares`, `warnings`) are read by the harness and
  the report straight from the shared object. There is no immutable snapshot of a finished run.
- Share arithmetic `fare * 80 / 100` truncates per trip (integer pesewas). This is
  **the reported behaviour and the expected answer is computed the same way**, so it
  must be kept exactly, but the rule should live in one place.

---

## 3. Ranking by risk to the business

| Rank | Defect | Why this rank |
|---:|---|---|
| **1** | **D1 lost updates on driver totals** | **Most dangerous here.** It happens on *every* run with more than one thread, it is silent, and it corrupts the exact number used to pay drivers. Odo's whole value to a driver is being paid correctly. Underpaying with no error is the fastest way to lose drivers, and finance can only catch it by hand. |
| 2 | D3 failures swallowed / exit 0 | Turns every other fault into a "successful" wrong payout, and is the reason nobody could pin the problem down. With D2 it loses 25–30% of a day in one run. |
| 3 | D2 unsafe pool-notes list (crashes) | The crash source. Each crash drops the rest of a file's trips for every driver. It grows with load, so the busiest days are worst. |
| 4 | D4 reader leak | Slower burn: once handles run out the job can't read new files at all, and through D3 each unreadable file is unpaid. It also locks files on Windows. |
| 5 | D6 unknown types ignored | Latent today, certain to bite on delivery launch, silent when it does. |
| 6 | D5 pool-fares lost update | Wrong pool report; it doesn't change what drivers are paid. |
| 7 | D7 smaller issues | Correctness hygiene. |

---

## 4. Plan (to be filled in as fixes land)

Fixes go on separate branches, one defect family each, each followed by a stress
run recorded in `evidence/after/`. The rule: correct under load **without**
serialising the work (no global `synchronized` around `processFile`), and
**byte-for-byte the same report**.

<!-- Everything above this line is the diagnosis as committed before any code change. -->

---

## 5. Fix log, each tied to its evidence

Each row is one branch merged into `main` with `--no-ff`, followed by a
`stress 200 16` whose raw output is in `evidence/after/`. After every fix, `run` was
diffed against [`evidence/expected_report.txt`](evidence/expected_report.txt), the
original program's own output with one thread, where no race is possible. It matched
`EXPECTED.txt` and stayed byte-for-byte identical.

| # | Branch | Defect | Fix (tool) | Stress 200×16 after it | Evidence |
|--:|---|---|---|---|---|
| 0 | (none) | (as delivered) | (none) | **200 wrong**, 32–67 crashed, readers 30000/**0** | `before/stress_200x16_repeated.txt` |
| 1 | `fix/reader-leak` | D4 | try-with-resources; explicit UTF-8 | 200 wrong, 39 crashed, readers 30000/**30000** | `after/01_reader_leak.txt` |
| 2a | `fix/shared-state-races` | D1 | `ConcurrentHashMap.merge(driver, share, Long::sum)` | 200 wrong, but grand total now right on every run with no crash | `after/02a_totals_concurrent_map.txt` |
| 2b | 〃 | D5 | `LongAdder` for pool fares | 200 wrong, 19 crashed (only notes still racing) | `after/02b_pool_fares_longadder.txt` |
| 2c | 〃 | D2 | `ConcurrentHashMap.newKeySet()` for pool notes | **0 wrong, 0 crashed, 200 correct** | `after/02c_pool_notes_concurrent_set.txt` |
| 3 | `fix/executor-lifecycle` | D3, D6 (runtime) | `submit` + `Future.get()`; no timeout guess; executor in try-with-resources; bad lines and unknown types throw with `file:line`; exit 1 | 200 correct; failure paths exit 1 with a clear message | `after/03_executor_lifecycle.txt`, `after/03_failure_paths.txt` |
| 4 | `refactor/sealed-trip-types` | D6 (compile time), D7 | sealed `Trip` + records + exhaustive switches; immutable `SettlementReport` | 200 correct | `after/04_sealed_refactor.txt`, `after/05_new_trip_type_compile_check.txt` |
| 5 | `feature/duplicate-trip-guard` | improvement (§7) | `putIfAbsent` claim per trip id | 200 correct | `after/06_duplicate_guard_*.txt` |
| 6 | `test/regression-suite` | (proof) | JUnit 5: 57 tests incl. latch-started concurrency tests | 57/57 pass; the concurrency test fails 10/10 with the old `HashMap` put back | `after/07_regression_tests.txt` |

### Before and after, the same commands (`scripts/evidence.sh`)

| Measure | Before | After |
|---|---|---|
| `stress 200 16`, 5 repeats | 1000 / 1000 **wrong**, 226 runs with a crashed worker | 1000 / 1000 **correct**, 0 crashed |
| Thread sweep 1, 2, 4, 8, 16, 32 | correct **only** at 1 thread | correct at **every** thread count |
| Log readers opened / closed | 30,000 / **0** | 30,000 / **30,000** |
| Cold `run` ×5 | 22.3M–24.0M paid (expected 31.96M), exit 0 | identical to reference every time |
| Soak `stress 2000 16` | (not run) | **2000 / 2000 correct**, 300,000 / 300,000 readers closed |
| Unknown type / bad fare / unreadable file | silently ignored, worker crash, or `println` + skip; exit 0 | `SETTLEMENT FAILED, do not pay out: <file>:<line>: …`, exit 1 |
| Same log uploaded twice | paid twice (32,180,103), exit 0 | refused, names every duplicate, exit 1 |

**Not fixed by serialising.** `stress 200 N` wall-clock on the fixed code:
1 thread 13.2 s → 2 threads 7.8 s → 4 threads 5.7 s → 8 threads 4.7 s
(`after/throughput_by_threads.txt`, 8-CPU machine). A global `synchronized` around
`processFile` would also have made the numbers right, but it would have flattened this
curve to the 1-thread time.

---

## 6. Design notes

### 6.1 Concurrency: the right tool for each piece of shared state

| State | Access pattern | Chosen | Rejected and why |
|---|---|---|---|
| Earnings per driver | many writers, same few keys, read once at the end | `ConcurrentHashMap.merge(..., Math::addExact)` | `synchronized` / `Collections.synchronizedMap`: correct, but one lock for all 12 drivers serialises every worker. `get` + `put` on a CHM: still a check-then-act race. `merge` is the atomic read-modify-write. |
| Pool fares | one hot counter, read once | `LongAdder` | `AtomicLong` is correct too, but every writer CASes the same cell and retries under contention. `LongAdder` stripes per thread, and we only need `sum()` at the end. `volatile long` is *not* atomic for `+=`. |
| Pool notes | add-if-absent, count at end | `ConcurrentHashMap.newKeySet()` | `CopyOnWriteArrayList`: copies the array on every add, and it is still check-then-act for de-duplication. `synchronized` list + scan: O(n²) under a lock. |
| Trip ids (improvement) | first one wins | `ConcurrentHashMap.putIfAbsent` | `contains` then `add`: two copies read at the same instant would both pass. |
| Worker outcome | each task: success or failure | `submit` + `Future.get()` | `execute` loses exceptions to the uncaught handler. `awaitTermination(timeout)` alone guesses a time and gives no per-task result. |
| Executor lifetime | always shut down | `ExecutorService` in try-with-resources (Java 19+) | manual `shutdown()` is skipped on the exception path. |

`Future.get()` on every task gives the happens-before edge that makes every worker's
writes visible to `Ledger.snapshot()`. Visibility no longer depends on an
`awaitTermination` result that was ignored.

**Alternative considered: thread confinement + reduce.** Each worker could fill its
own private `HashMap` and return it, and the main thread would merge them. This is
also correct and lock-free. I chose the concurrent accumulators because (a) the
`Ledger` reads as "what is being tallied" with one obvious tool per tally, (b) the
duplicate guard *needs* a view shared across files (a re-uploaded copy is by definition
in a different file), and (c) the measured scaling above shows no contention problem
at this size. If the driver base grows to the point where `merge` contention shows up in
profiling, switching `Ledger` to per-task partials is a change local to one class.

**Immutability.** `final` on the old fields froze only the references (the starter's
own comment was the trap). Results now leave the concurrent world as a
`SettlementReport` record whose compact constructor takes an unmodifiable sorted
**copy**, so a report cannot be changed by the ledger, the caller, or a later run.
`Trip` records are immutable, so handing them between threads needs no locks.

**Failing loudly.** For a payout job, a settlement that is *short* is worse than one
that *fails*: a failure gets looked at, a short payout gets paid. Every failure (bad file,
bad line, unknown type, duplicate, worker exception, interrupt) aborts the whole
settlement, prints **no** report, and exits 1. Overflow uses `addExact` /
`multiplyExact` for the same reason.

**Kept unchanged on purpose.** The per-trip truncating arithmetic
(`fare * 80 / 100`), the report text, the CLI commands and the stress harness's
output format. The harness gained one thing: a settlement that now *throws*
instead of silently losing a worker is counted as a crashed run, so the harness
cannot be fooled by the new error handling. `generate` keeps its own arithmetic as
an independent oracle, deliberately not reusing `Tariff`.

### 6.2 Making the delivery launch impossible to get silently wrong

The last new trip type went wrong silently because the type was a **string**
compared in an `if / else if` chain with no `else`. A new string matched nothing,
contributed nothing and raised nothing. Two layers now prevent that.

**Compile time: a closed set of kinds.**

```java
public sealed interface Trip permits Trip.Standard, Trip.Pool { ... }
record Standard(String driver, String tripId, long fare) implements Trip
record Pool    (String driver, String tripId, long fare) implements Trip
```

Every place that treats kinds differently uses an **exhaustive `switch` with no
`default`**:

| Place | Decides |
|---|---|
| `TripParser.parse` (switch over `TripParser.Code`) | which record a log code becomes |
| `Tariff.driverShare` (switch over `Trip`) | the driver's share |
| `Ledger.record` (switch over `Trip`) | what the kind adds to the reports |

To add deliveries, a developer adds `record Delivery(...)` to `permits` and `DELIVERY`
to `TripParser.Code`. **The build then fails at exactly those three places**
(`evidence/after/05_new_trip_type_compile_check.txt`):

```
Ledger.java:53:     error: the switch statement does not cover all possible input values
Tariff.java:20:     error: the switch expression does not cover all possible input values
TripParser.java:38: error: the switch expression does not cover all possible input values
```

Nothing compiles, so nothing ships, until each place says what a delivery does.
The rule for the next engineer, written in `Trip`'s Javadoc: **never add a `default`
branch to these switches**. A `default` would swallow the next kind and bring back the
original bug.

**Runtime: unknown data fails loudly.** If the logs start containing `DELIVERY`
before the code knows about it (deliveries go live before the settlement release),
`TripParser` throws `unknown trip type 'DELIVERY'` with file and line, and the whole
settlement fails with exit 1. A week of silently wrong totals becomes one failed run
on the first morning.

**Why a sealed hierarchy + switches rather than an abstract `driverShare()` method on
each record?** Polymorphic methods are also compiler-checked, but only for the methods
the interface declares. The things that vary per kind are more than one behaviour:
the share, the pool report, and soon a delivery report. They are business policy that
finance changes independently of the shape of a log line. Keeping the data
(records) separate from the rules (`Tariff`, `Ledger`) puts each rule in one place,
and each exhaustive switch is a checklist the compiler enforces. **Why records?** They
are immutable, have value equality (used by the tests), and validate themselves in
compact constructors (no blank driver/trip id, no negative fare).

**Why an enum for the codes?** `Code.valueOf` turns "is this a known code?" into one
call that rejects typos such as `Pool`. The exhaustive switch from `Code` to the record
makes adding a code without a record a compile error, as well as the reverse.

### 6.3 Structure

| File | Responsibility |
|---|---|
| `BatchTally` | CLI (`run` / `stress` / `generate`), `settle()` orchestration |
| `Trip` | sealed trip kinds (records) |
| `TripParser` | the one place log codes are mapped to kinds |
| `Tariff` | settlement rules (shares, note wording) |
| `TripLogs` | listing / reading files, readers always closed |
| `Ledger` | thread-safe tallies + duplicate guard for one settlement |
| `SettlementReport` | immutable result, prints the original format |
| `SettlementException` | "this settlement must not be paid" |

The classes stay in the default package so the README's original commands
(`java -cp target/classes BatchTally stress`) still work unchanged.

---

## 7. One improvement beyond the brief: refuse to settle a day with a duplicated trip

**What.** Every trip id is claimed once per settlement with
`ConcurrentHashMap.putIfAbsent`. If any id appears twice, nothing is paid. The job
names each duplicate and the two files it came from, and exits 1:

```
SETTLEMENT FAILED, do not pay out: 60 duplicate trip id(s), refusing to settle:
T042-01 (in trips_042_h17 (1).log and trips_042_h17.log), T042-02 (...), ...
```

**Why it matters to Odo.** The logs are "split across many files", which is the shape
that produces duplicates in real life: a retried upload, a phone that re-sends a
batch, someone copying a file back into the folder. The original job paid the copied
file **twice** (32,180,103 instead of 31,961,066, i.e. 219,037 pesewas of overpayment
from one file) and exited 0. Its pool-note de-duplication even kept the pool-trip
count at a believable 662, so the totals looked fine to a spot check
(`evidence/after/06_duplicate_guard_demo.txt`). Overpaying is the mirror image of the
bug the founder came in with. Clawing money back from drivers is as damaging to trust
as underpaying them, and finance's hand spot-checks would not have caught it.

**Why refuse rather than skip the copy.** Silently dropping the second copy would
produce the right total today, but it would hide a data problem: two *different* trips
sharing an id, which is a bug upstream that someone needs to see. The job's new rule
is consistent: if it can't be sure, it doesn't pay.

**Cost.** One map entry per trip (~9,000 a day), atomic and lock-free, no change to
the report for clean data, 200/200 stress runs still correct.

**Also for the next engineer: a regression suite.** `mvn test` runs 57 JUnit 5 tests,
including a latch-started 16-thread test of the ledger. With the original
`HashMap` put back, that test fails **10/10** (`expected 60000000 but was 6405400`),
so the race cannot come back unnoticed.
