#!/usr/bin/env bash
#
# Starts every runnable service of the reference solutions once, the way participants run them
# (spring-boot:run: the module's runtime classpath, no test dependencies), and fails if one does not
# come up. Unit and process tests cannot catch a dependency that is missing at runtime: they run on
# the test classpath, where test-scoped dependencies (e.g. cibseven-engine) can hide the gap.
#
#   check-service-startup.sh
#
# Run it from the repository root after ./mvnw verify (or install): it needs target/classes.
# Each engine host starts on :8080 with an in-memory H2. A logistics service needs a running engine,
# so it starts next to the engine host of its exercise and must deploy its sendWelcomeKit model there.
# Not started: services/process-application (the starter has @SpringBootApplication commented out;
# check-load-solution.sh starts its loaded states) and templates/ (dormant starters).
# STARTUP_TIMEOUT (seconds, default 180) bounds each start.
#
set -euo pipefail

REPO_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)
STARTUP_TIMEOUT=${STARTUP_TIMEOUT:-180}
ENGINE_REST=http://localhost:8080/engine-rest
JAVA=java
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then JAVA="$JAVA_HOME/bin/java"; fi

LOG_DIR=$(mktemp -d "${RUNNER_TEMP:-${TMPDIR:-/tmp}}/service-startup.XXXXXX")
RUNNING_PIDS=()

log() { printf '\n==> %s\n' "$*"; }
die() {
    if [ -n "${GITHUB_ACTIONS:-}" ]; then echo "::error::$*" >&2; else echo "ERROR: $*" >&2; fi
    exit 1
}

stop_services() {
    local pid
    for pid in ${RUNNING_PIDS[@]+"${RUNNING_PIDS[@]}"}; do
        kill "$pid" 2>/dev/null || true
        wait "$pid" 2>/dev/null || true
    done
    RUNNING_PIDS=()
}
trap 'stop_services; rm -rf "$LOG_DIR"' EXIT

main_class_of() { # module
    local source
    source=$(grep -rl '^@SpringBootApplication' "$REPO_ROOT/$1/src/main/java") \
        || die "$1: no @SpringBootApplication class"
    source=${source#"$REPO_ROOT/$1/src/main/java/"}
    source=${source%.java}
    echo "${source//\//.}"
}

start_service() { # module [extra args...]: starts it in the background and waits for "Started <Main>"
    local module=$1 main logfile pid i
    shift
    main=$(main_class_of "$module")
    logfile="$LOG_DIR/${module//\//_}.log"
    log "Starting $module ($main)"
    [ -d "$REPO_ROOT/$module/target/classes" ] || die "$module: no target/classes, run ./mvnw verify first"
    : >"$logfile"
    "$JAVA" -Dspring.devtools.restart.enabled=false \
        -cp "$REPO_ROOT/$module/target/classes:$(cat "$REPO_ROOT/$module/target/runtime-classpath.txt")" \
        "$main" "$@" >"$logfile" 2>&1 &
    pid=$!
    RUNNING_PIDS+=("$pid")
    for ((i = 0; i < STARTUP_TIMEOUT; i += 2)); do
        if grep -q "Started ${main##*.} in" "$logfile"; then
            echo "    OK: started after ~${i}s"
            return
        fi
        kill -0 "$pid" 2>/dev/null || break
        grep -q 'APPLICATION FAILED TO START\|Application run failed' "$logfile" && break
        sleep 2
    done
    echo "----- last 100 lines of the $module log -----" >&2
    tail -n 100 "$logfile" >&2
    die "$module did not start (no 'Started ${main##*.}' within ${STARTUP_TIMEOUT}s); log tail above"
}

check_engine_host() { # module
    start_service "$1" --server.port=8080 "--spring.datasource.url=jdbc:h2:mem:startup;DB_CLOSE_DELAY=-1"
}

check_with_logistics_service() { # engine host module, logistics service module
    local i
    check_engine_host "$1"
    start_service "$2" --server.port=0
    # The model may be deployed just after "Started" (ApplicationReadyEvent), so wait for it.
    for ((i = 0; i < STARTUP_TIMEOUT; i += 2)); do
        if curl -fsS "$ENGINE_REST/process-definition/count?key=sendWelcomeKit" | grep -q '"count":[1-9]'; then
            echo "    OK: sendWelcomeKit deployed to the engine"
            return
        fi
        sleep 2
    done
    die "$2 started, but did not deploy sendWelcomeKit to the engine within ${STARTUP_TIMEOUT}s"
}

cd "$REPO_ROOT"
log "Resolving the runtime classpath of every module"
./mvnw -B -ntp -q dependency:build-classpath -Dmdep.includeScope=runtime \
    -Dmdep.outputFile=target/runtime-classpath.txt

for exercise in 01 02 03 04 05 06; do
    check_engine_host "solutions/exercise-$exercise"
    stop_services
done
for task in exercise-07 extra-task-1; do
    check_with_logistics_service "solutions/$task/process-application" "solutions/$task/logistics-service"
    stop_services
done

log "All services started"
