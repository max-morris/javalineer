#!/bin/bash
# Runs every test program (each class under src/tests with a main method), one JVM at a time, under each option set
# given, with -ea. Build first: ./gradlew compileJava compileTestsJava.
#
# Usage: scripts/run-tests.sh OUTDIR [OPTION_SET ...]
#   OPTION_SET  JVM options for one pass over the suite, as one argument (for example "-DJAVALINEER_POOL=debug
#               -DJAVALINEER_DEBUG_POOL_SEED=1"). With none given, one pass with no options.
# Environment:
#   JAVA        the java launcher (default: java)
#   HEAP        the heap option (default: -Xmx1g)
#   LIMIT       seconds allowed per program (default: 300)
#   LOCK        a lock file: every JVM runs under flock on it, so that runs on a shared machine take turns
#   TESTS       a space-separated list of programs to run instead of all
#   CLASSES     the build's class directory (default: build/classes/java under the repository)
# Prints one PASS or FAIL line per run and a final "runs=N failures=F" line; the exit status is 1 if any run failed.
set -u
here=$(cd "$(dirname "$0")/.." && pwd)
out=${1:?usage: run-tests.sh OUTDIR [OPTION_SET ...]}
shift
[ $# -eq 0 ] && set -- ""
classes=${CLASSES:-$here/build/classes/java}
cp=$classes/main:$classes/tests
src=$here/src/tests/java/edu/lsu/cct/javalineer/test
if [ -n "${TESTS:-}" ]; then
    tests=$TESTS
else
    tests=$(grep -l 'public static void main' "$src"/*.java | xargs -n1 basename | sed 's/\.java$//' | sort)
fi
lock=()
[ -n "${LOCK:-}" ] && lock=(flock "$LOCK")
mkdir -p "$out"
n=0
fail=0
for opt in "$@"; do
    tag=$(printf '%s' "$opt" | tr -c 'A-Za-z0-9=\n' '_')
    for t in $tests; do
        n=$((n + 1))
        log=$out/$t.${tag:-default}.out
        start=$SECONDS
        # shellcheck disable=SC2086
        if "${lock[@]}" timeout "${LIMIT:-300}" "${JAVA:-java}" -ea ${HEAP:--Xmx1g} $opt -cp "$cp" \
                edu.lsu.cct.javalineer.test.$t >"$log" 2>&1 </dev/null; then
            echo "PASS [$opt] $t ($((SECONDS - start))s)"
        else
            echo "FAIL($?) [$opt] $t ($((SECONDS - start))s)"
            fail=$((fail + 1))
        fi
    done
done
echo "runs=$n failures=$fail"
[ $fail -eq 0 ]
