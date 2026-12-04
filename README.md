# Odo Rides: Daily Driver Settlement

The end-of-day job that reads the day's trip logs and totals what each driver earned,
at different shares for standard (80%) and pool (70%) rides, so drivers can be paid.

The starter version passed casual use but was wrong under load: totals came out short
on every multithreaded run, workers crashed, and log readers were never closed.
This repository holds the diagnosis, the fixes and the evidence. **Start with
[DIAGNOSIS.md](DIAGNOSIS.md).**

| Measure (`stress 200 16`, 5 repeats) | Starter | Now |
|---|---|---|
| Correct runs | 0 / 1000 | **1000 / 1000** |
| Runs with a crashed worker | 226 | **0** |
| Log readers closed | 0 of 30,000 | **30,000 of 30,000** |

## Running it

Plain Java, JDK 21, no runtime dependencies. Sample data is in `data/`.

```bash
javac --release 21 -d target/classes src/main/java/*.java

# run the job once and print the driver earnings
java -cp target/classes BatchTally run

# stress harness: runs the job many times and compares each result with
# data/EXPECTED.txt (default 200 runs on 16 threads)
java -cp target/classes BatchTally stress
java -cp target/classes BatchTally stress 500 8     # runs, then threads

# regenerate the sample data (optional; rewrites data/ and the expected answer)
java -cp target/classes BatchTally generate
```

Or with Maven: `mvn test` runs the regression suite (57 tests), and `mvn package` builds
`target/odo-rides.jar` (`java -jar target/odo-rides.jar run`; run it from the project
root so it finds `data/`).

### When a settlement fails

`run` never prints a partial result. If any file cannot be read, any line is malformed,
a trip type is unknown, or a trip id appears twice, it prints

```
SETTLEMENT FAILED, do not pay out: <file>:<line>: <reason>
```

to stderr and exits with status **1**. Fix the data (or the code, for a new trip type)
and rerun. A short payout is never reported as a success.

## Reproducing the evidence

```bash
scripts/evidence.sh after      # 5x stress 200x16, thread sweep, cold runs vs reference
```

The output lands in `evidence/<label>/`. `evidence/before/` holds the same runs against
the unmodified starter. `evidence/after/NN_*.txt` holds the stress run after each fix.

## Layout

```
src/main/java/
  BatchTally.java          CLI (run / stress / generate) and settle() orchestration
  Trip.java                sealed trip kinds: Standard, Pool (records)
  TripParser.java          log line -> Trip; the only place type codes are read
  Tariff.java              driver share per kind, pool note wording
  TripLogs.java            list and read log files (readers always closed)
  Ledger.java              thread-safe tallies + duplicate-trip guard
  SettlementReport.java    immutable result, printed in the original format
  SettlementException.java "this settlement must not be paid"
src/test/java/             JUnit 5 regression suite (incl. concurrency tests)
data/                      sample trip logs and EXPECTED.txt
evidence/                  before/after stress output, reference report
scripts/evidence.sh        regenerates the evidence
DIAGNOSIS.md               defects, root causes, ranking, fixes, design notes
```

## Adding a new trip type (e.g. deliveries)

1. Add `record Delivery(...) implements Trip` and list it in `Trip`'s `permits`.
2. Add `DELIVERY` to `TripParser.Code`.
3. Compile. The build fails at **every** place that must decide how deliveries are
   parsed, paid and reported (`TripParser`, `Tariff`, `Ledger`). Handle each one.
4. Add the expected numbers to the tests and the generator.

**Never add a `default` branch** to those switches. It would silently swallow the next
trip type, which is the bug this design exists to prevent.

## Branching

`main` only receives `--no-ff` merges from short-lived branches, one concern each:
`docs/diagnosis` (merged before any code change), `fix/reader-leak`,
`fix/shared-state-races`, `fix/executor-lifecycle`, `refactor/sealed-trip-types`,
`feature/duplicate-trip-guard`, `test/regression-suite`,
`docs/evidence-and-design-notes`.
