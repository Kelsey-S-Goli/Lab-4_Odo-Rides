#!/usr/bin/env bash
# Rebuilds the job from source and records the stress evidence into evidence/<label>/.
# Usage: scripts/evidence.sh [label]      (default label: after)
# Runs: 5 x stress 200 16, a thread sweep (1..32), and 5 cold 'run's diffed against
# evidence/expected_report.txt. Takes a few minutes.
set -euo pipefail
cd "$(dirname "$0")/.."
label="${1:-after}"
out="evidence/$label"
mkdir -p "$out"
rm -rf target/classes
javac --release 21 -d target/classes src/main/java/*.java

{ for i in 1 2 3 4 5; do echo "### repeat $i: stress 200 16"; java -cp target/classes BatchTally stress 200 16 2>&1; done; } \
  > "$out/stress_200x16_repeated.txt"
{ for t in 1 2 4 8 16 32; do echo "### stress 100 $t"; java -cp target/classes BatchTally stress 100 "$t" 2>&1 | tail -2; done; } \
  > "$out/stress_thread_sweep.txt"
{ for i in 1 2 3 4 5; do
    echo "### run $i"
    if java -cp target/classes BatchTally run 2>&1 | diff --strip-trailing-cr -q - evidence/expected_report.txt >/dev/null; then
      echo "identical to evidence/expected_report.txt"
    else
      echo "DIFFERS from evidence/expected_report.txt"
    fi
  done; } > "$out/run_repeated.txt"

grep -h -- "---" "$out/stress_200x16_repeated.txt"
cat "$out/stress_thread_sweep.txt" "$out/run_repeated.txt"
