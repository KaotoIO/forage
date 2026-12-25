# Test Plan: Route Policy Provisioning

## Overview

End-to-end verification that Forage discovers route policy providers (flip, schedule) via ServiceLoader, creates policy instances from properties-based configuration, and applies them to Camel routes so that active/passive flipping and time-based scheduling work out of the box.

Users write a `forage-policy.properties` file with `forage.route.policy.*` settings and Camel YAML routes. On `camel run`, the Forage plugin discovers enabled policies via `DefaultCamelForageRoutePolicyFactoryBean`, resolves per-route policy names from `forage.route.policy.<routeId>.name`, and delegates to the matching `RoutePolicyProvider` (flip or schedule) which configures and attaches a `RoutePolicy` to each route.

Every step is fully automatable.

### Dependency resolution

The Route Policy factory and its policies (flip, schedule) are in the Forage catalog, so the Forage plugin adds the modules from the properties alone, with no `--dep` flag: any `forage.route.policy.*` property adds `forage-policy-factory`, and each policy named in `forage.route.policy.<routeId>.name` adds its module (`flip` adds `forage-policy-flip`, `schedule` adds `forage-policy-schedule`). This applies to `camel run`, `camel forage run` and `camel forage export` on every runtime. Phases 1 to 4 rely on it at run time; Phase 5 checks the exported projects.

## Prerequisites

### Required tools

| Tool | Minimum version | Verify command |
|------|-----------------|----------------|
| `java` | 17+ | `java -version` |
| `camel` (JBang) | 4.16+ | `camel version` |
| Forage plugin | — | `camel plugin list` |

No Docker is required. All tests use Camel timer routes and log output verification.

If Camel JBang or the Forage plugin is not installed, see [common/forage-run.md](common/forage-run.md).

### Prerequisite check script

```bash
FAIL=0

for CMD in java camel; do
  if ! command -v "${CMD}" > /dev/null 2>&1; then
    echo "FAIL: ${CMD} is not installed"
    FAIL=1
  else
    echo "PASS: ${CMD} found at $(command -v ${CMD})"
  fi
done

if command -v camel > /dev/null 2>&1 && ! camel plugin list | grep -q forage; then
  echo "FAIL: the Forage plugin is not installed"
  FAIL=1
fi

if [ "${FAIL}" -ne 0 ]; then
  echo ""
  echo "FAIL: one or more prerequisites missing"
  exit 1
fi

echo ""
echo "PASS: all prerequisites met"
```

---

## Phase 0: Prerequisites

### Test 0.1: Verify tools

```bash
FAIL=0

for CMD in java camel; do
  if ! command -v "${CMD}" > /dev/null 2>&1; then
    echo "FAIL: ${CMD} is not installed"
    FAIL=1
  else
    echo "PASS: ${CMD} found"
  fi
done

if command -v camel > /dev/null 2>&1 && ! camel plugin list | grep -q forage; then
  echo "FAIL: the Forage plugin is not installed"
  FAIL=1
fi

if [ "${FAIL}" -ne 0 ]; then
  echo "FAIL: prerequisites not met"
  exit 1
fi
echo "PASS: all prerequisites met"
```

---

## Phase 1: Flip Route Policy — Active/Passive

Verify that when a flip policy is configured, only the initially-active route runs. The paired (passive) route should be stopped at startup.

### Step 1.1: Create project directory

```bash
PROJECT_DIR=$(mktemp -d)

cat > "${PROJECT_DIR}/forage-policy.properties" <<'PROPS'
forage.route.policy.enabled=true

forage.route.policy.route-primary.name=flip
forage.route.policy.route-primary.flip.initially-active=true
forage.route.policy.route-primary.flip.paired-route=route-secondary

forage.route.policy.route-secondary.name=flip
forage.route.policy.route-secondary.flip.initially-active=false
forage.route.policy.route-secondary.flip.paired-route=route-primary
PROPS

cat > "${PROJECT_DIR}/route.camel.yaml" <<'ROUTE'
- route:
    id: route-primary
    from:
      uri: timer
      parameters:
        timerName: primary
        period: "2000"
      steps:
        - log:
            message: "PRIMARY is running"
- route:
    id: route-secondary
    from:
      uri: timer
      parameters:
        timerName: secondary
        period: "2000"
      steps:
        - log:
            message: "SECONDARY is running"
ROUTE

echo "PASS: project directory created at ${PROJECT_DIR}"
```

### Step 1.2: Run Camel in background

```bash
camel run "${PROJECT_DIR}"/* > "${PROJECT_DIR}/output.log" 2>&1 &
CAMEL_PID=$!
echo "Camel started with PID ${CAMEL_PID}"
```

### Test 1.3: Verify PRIMARY route is running

```bash
for i in $(seq 1 30); do
  grep -q "PRIMARY is running" "${PROJECT_DIR}/output.log" 2>/dev/null && break
  sleep 1
done

grep -q "PRIMARY is running" "${PROJECT_DIR}/output.log"
if [ $? -eq 0 ]; then
  echo "PASS: PRIMARY route is running"
else
  echo "FAIL: PRIMARY route log message not found"
  cat "${PROJECT_DIR}/output.log"
fi
```

### Test 1.4: Verify SECONDARY route is NOT running

The secondary route is configured with `initially-active=false`, so it should be stopped by the flip policy at startup.

```bash
sleep 5

if grep -q "SECONDARY is running" "${PROJECT_DIR}/output.log"; then
  echo "FAIL: SECONDARY route should NOT be running (it is the passive route)"
else
  echo "PASS: SECONDARY route is correctly stopped (passive)"
fi
```

### Test 1.5: Verify the flip policy was resolved from the properties

The policy factory logs each policy it applies; the log line proves that the plugin added `forage-policy-factory` and `forage-policy-flip` without any `--dep` flag.

```bash
if grep -q "Applied route policy 'flip' to route 'route-primary'" "${PROJECT_DIR}/output.log" &&
   grep -q "Applied route policy 'flip' to route 'route-secondary'" "${PROJECT_DIR}/output.log"; then
  echo "PASS: flip policy applied to both routes"
else
  echo "FAIL: flip policy not applied (are forage-policy-factory and forage-policy-flip on the classpath?)"
  cat "${PROJECT_DIR}/output.log"
fi
```

### Step 1.6: Cleanup

```bash
kill "${CAMEL_PID}" 2>/dev/null || true
wait "${CAMEL_PID}" 2>/dev/null || true
rm -rf "${PROJECT_DIR}" || true
echo "PASS: Phase 1 cleanup complete"
```

---

## Phase 2: Schedule Route Policy — Within Active Window

Verify that a route with a schedule policy runs when the current time falls within the configured start/stop window.

### Step 2.1: Create project directory

```bash
PROJECT_DIR=$(mktemp -d)

cat > "${PROJECT_DIR}/forage-policy.properties" <<'PROPS'
forage.route.policy.enabled=true
forage.route.policy.scheduled-route.name=schedule
forage.route.policy.scheduled-route.schedule.start-time=00:00
forage.route.policy.scheduled-route.schedule.stop-time=23:59
PROPS

cat > "${PROJECT_DIR}/route.camel.yaml" <<'ROUTE'
- route:
    id: scheduled-route
    from:
      uri: timer
      parameters:
        timerName: scheduled
        period: "2000"
      steps:
        - log:
            message: "SCHEDULED is running"
ROUTE

echo "PASS: project directory created at ${PROJECT_DIR}"
```

### Step 2.2: Run Camel in background

```bash
camel run "${PROJECT_DIR}"/* > "${PROJECT_DIR}/output.log" 2>&1 &
CAMEL_PID=$!
echo "Camel started with PID ${CAMEL_PID}"
```

### Test 2.3: Verify scheduled route is running

```bash
for i in $(seq 1 30); do
  grep -q "SCHEDULED is running" "${PROJECT_DIR}/output.log" 2>/dev/null && break
  sleep 1
done

grep -q "SCHEDULED is running" "${PROJECT_DIR}/output.log"
if [ $? -eq 0 ]; then
  echo "PASS: SCHEDULED route is running within active window"
else
  echo "FAIL: SCHEDULED route log message not found"
  cat "${PROJECT_DIR}/output.log"
fi
```

### Test 2.4: Verify the schedule policy was resolved from the properties

```bash
if grep -q "Applied route policy 'schedule' to route 'scheduled-route'" "${PROJECT_DIR}/output.log"; then
  echo "PASS: schedule policy applied"
else
  echo "FAIL: schedule policy not applied (are forage-policy-factory and forage-policy-schedule on the classpath?)"
  cat "${PROJECT_DIR}/output.log"
fi
```

### Step 2.5: Cleanup

```bash
kill "${CAMEL_PID}" 2>/dev/null || true
wait "${CAMEL_PID}" 2>/dev/null || true
rm -rf "${PROJECT_DIR}" || true
echo "PASS: Phase 2 cleanup complete"
```

---

## Phase 3: Schedule Route Policy — Outside Active Window

Verify that a route with a schedule policy does NOT run when the current time falls outside the configured start/stop window. Uses a narrow one-minute window at 03:00-03:01 which is unlikely to overlap with test execution.

### Step 3.1: Create project directory

```bash
PROJECT_DIR=$(mktemp -d)

cat > "${PROJECT_DIR}/forage-policy.properties" <<'PROPS'
forage.route.policy.enabled=true
forage.route.policy.off-hours-route.name=schedule
forage.route.policy.off-hours-route.schedule.start-time=03:00
forage.route.policy.off-hours-route.schedule.stop-time=03:01
PROPS

cat > "${PROJECT_DIR}/route.camel.yaml" <<'ROUTE'
- route:
    id: off-hours-route
    from:
      uri: timer
      parameters:
        timerName: offhours
        period: "2000"
      steps:
        - log:
            message: "OFF-HOURS should not run"
ROUTE

echo "PASS: project directory created at ${PROJECT_DIR}"
```

### Step 3.2: Run Camel in background

```bash
camel run "${PROJECT_DIR}"/* > "${PROJECT_DIR}/output.log" 2>&1 &
CAMEL_PID=$!
echo "Camel started with PID ${CAMEL_PID}"
```

### Test 3.3: Verify route does NOT produce log messages

Wait for the schedule policy's initial check (runs immediately on start, then every 60 seconds). Give it 15 seconds — if the schedule check works correctly, the route should be stopped and no log messages should appear.

```bash
sleep 15

if grep -q "OFF-HOURS should not run" "${PROJECT_DIR}/output.log"; then
  echo "FAIL: OFF-HOURS route should NOT be running (outside schedule window)"
  echo "Note: This test assumes execution is NOT between 03:00-03:01 local time"
else
  echo "PASS: OFF-HOURS route correctly stopped (outside schedule window)"
fi
```

### Test 3.4: Verify schedule policy logged its decision

```bash
if grep -q "exiting schedule window\|not active on\|schedule check" "${PROJECT_DIR}/output.log"; then
  echo "PASS: schedule policy log messages found"
else
  echo "INFO: no schedule policy log messages found (may need DEBUG log level)"
fi
```

### Step 3.5: Cleanup

```bash
kill "${CAMEL_PID}" 2>/dev/null || true
wait "${CAMEL_PID}" 2>/dev/null || true
rm -rf "${PROJECT_DIR}" || true
echo "PASS: Phase 3 cleanup complete"
```

---

## Phase 4: Policy Disabled

Verify that when `forage.route.policy.enabled=false`, no policies are applied and all routes run normally regardless of flip/schedule configuration.

### Step 4.1: Create project directory

```bash
PROJECT_DIR=$(mktemp -d)

cat > "${PROJECT_DIR}/forage-policy.properties" <<'PROPS'
forage.route.policy.enabled=false
forage.route.policy.route-primary.name=flip
forage.route.policy.route-primary.flip.paired-route=route-secondary
forage.route.policy.route-primary.flip.initially-active=true
forage.route.policy.route-secondary.name=flip
forage.route.policy.route-secondary.flip.paired-route=route-primary
forage.route.policy.route-secondary.flip.initially-active=false
PROPS

cat > "${PROJECT_DIR}/route.camel.yaml" <<'ROUTE'
- route:
    id: route-primary
    from:
      uri: timer
      parameters:
        timerName: primary
        period: "2000"
      steps:
        - log:
            message: "PRIMARY is running"
- route:
    id: route-secondary
    from:
      uri: timer
      parameters:
        timerName: secondary
        period: "2000"
      steps:
        - log:
            message: "SECONDARY is running"
ROUTE

echo "PASS: project directory created at ${PROJECT_DIR}"
```

### Step 4.2: Run Camel in background

```bash
camel run "${PROJECT_DIR}"/* > "${PROJECT_DIR}/output.log" 2>&1 &
CAMEL_PID=$!
echo "Camel started with PID ${CAMEL_PID}"
```

### Test 4.3: Verify BOTH routes are running

With policies disabled, no flip policy is applied, so both routes should run normally.

```bash
for i in $(seq 1 30); do
  grep -q "PRIMARY is running" "${PROJECT_DIR}/output.log" 2>/dev/null && \
  grep -q "SECONDARY is running" "${PROJECT_DIR}/output.log" 2>/dev/null && break
  sleep 1
done

PASS_COUNT=0

grep -q "PRIMARY is running" "${PROJECT_DIR}/output.log"
if [ $? -eq 0 ]; then
  echo "PASS: PRIMARY route is running"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "FAIL: PRIMARY route log message not found"
fi

grep -q "SECONDARY is running" "${PROJECT_DIR}/output.log"
if [ $? -eq 0 ]; then
  echo "PASS: SECONDARY route is running"
  PASS_COUNT=$((PASS_COUNT + 1))
else
  echo "FAIL: SECONDARY route log message not found"
fi

if [ "${PASS_COUNT}" -eq 2 ]; then
  echo "PASS: both routes running with policies disabled"
else
  echo "FAIL: expected both routes to run when policies are disabled"
  cat "${PROJECT_DIR}/output.log"
fi
```

### Test 4.4: Verify policy factory logged as disabled

```bash
if grep -q "Route policy factory is disabled" "${PROJECT_DIR}/output.log"; then
  echo "PASS: policy factory correctly reports disabled"
else
  echo "INFO: disabled message not found (may need INFO log level)"
fi
```

### Step 4.5: Cleanup

```bash
kill "${CAMEL_PID}" 2>/dev/null || true
wait "${CAMEL_PID}" 2>/dev/null || true
rm -rf "${PROJECT_DIR}" || true
echo "PASS: Phase 4 cleanup complete"
```

---

## Phase 5: Exported Projects Declare the Policy Modules

Verify that `camel forage export` adds the policy factory and every policy named in the properties to the exported project, on each runtime. The policy modules have no runtime-specific variant, so the same artifacts are expected everywhere.

### Step 5.1: Create project directory

```bash
PROJECT_DIR=$(mktemp -d)

cat > "${PROJECT_DIR}/forage-policy.properties" <<'PROPS'
forage.route.policy.route-primary.name=flip
forage.route.policy.route-primary.flip.paired-route=route-secondary
forage.route.policy.route-secondary.name=flip
forage.route.policy.route-secondary.flip.paired-route=route-primary
forage.route.policy.route-secondary.flip.initially-active=false
forage.route.policy.scheduled-route.name=schedule
forage.route.policy.scheduled-route.schedule.start-time=00:00
forage.route.policy.scheduled-route.schedule.stop-time=23:59
PROPS

cat > "${PROJECT_DIR}/route.camel.yaml" <<'ROUTE'
- route:
    id: route-primary
    from:
      uri: timer:primary?period=2000
      steps:
        - log:
            message: "PRIMARY is running"
- route:
    id: route-secondary
    from:
      uri: timer:secondary?period=2000
      steps:
        - log:
            message: "SECONDARY is running"
- route:
    id: scheduled-route
    from:
      uri: timer:scheduled?period=2000
      steps:
        - log:
            message: "SCHEDULED is running"
ROUTE

echo "PASS: project directory created at ${PROJECT_DIR}"
```

### Test 5.2: Export to every runtime and check the POM

```bash
FAIL=0

for RUNTIME in camel-main spring-boot quarkus; do
  EXPORT_DIR="${PROJECT_DIR}/export-${RUNTIME}"
  camel forage export "${PROJECT_DIR}/forage-policy.properties" "${PROJECT_DIR}/route.camel.yaml" \
    --runtime="${RUNTIME}" --gav=org.example:route-policies:1.0.0 --directory="${EXPORT_DIR}" \
    > "${PROJECT_DIR}/export-${RUNTIME}.log" 2>&1

  for ARTIFACT in forage-policy-factory forage-policy-flip forage-policy-schedule; do
    if grep -q "<artifactId>${ARTIFACT}</artifactId>" "${EXPORT_DIR}/pom.xml" 2>/dev/null; then
      echo "PASS: ${RUNTIME} export declares ${ARTIFACT}"
    else
      echo "FAIL: ${RUNTIME} export does not declare ${ARTIFACT}"
      FAIL=1
    fi
  done
done

if [ "${FAIL}" -ne 0 ]; then
  for LOG in "${PROJECT_DIR}"/export-*.log; do
    echo "--- ${LOG}"
    cat "${LOG}"
  done
fi
```

### Test 5.3: Verify the export reported no property validation warnings

```bash
if grep -q "Forage Property Validation Warnings" "${PROJECT_DIR}"/export-*.log; then
  echo "FAIL: route policy properties reported as unknown"
  grep -h -A4 "\[UNKNOWN" "${PROJECT_DIR}"/export-*.log
else
  echo "PASS: route policy properties validated without warnings"
fi
```

### Step 5.4: Cleanup

```bash
rm -rf "${PROJECT_DIR}" || true
echo "PASS: Phase 5 cleanup complete"
```

---

## Phase 6: Combine schedule and flip on one route

Leave the schedule window unrestricted so the test works at any time of day. Check the policies' actual startup callbacks in order. The factory can log both names even when only the last policy runs.

Run the steps in the same shell. If a check fails, it prints the log and cleans up before exiting with a nonzero status.

### Step 6.1: Create the project and start Camel

```bash
cleanup_phase6() {
  [ -n "${PROJECT_DIR:-}" ] || return 0
  rm -rf "${PROJECT_DIR}" 2>/dev/null || true
  if [ -d "${PROJECT_DIR}" ]; then
    echo "FAIL: could not remove ${PROJECT_DIR}" >&2
    return 1
  fi
  unset PROJECT_DIR
}

PROJECT_DIR=$(mktemp -d) || exit 1
cat > "${PROJECT_DIR}/application.properties" <<'PROPS'
forage.route.policy.orders.name=schedule,flip
forage.route.policy.orders.schedule.timezone=UTC
forage.route.policy.orders.flip.paired-route=standby
forage.route.policy.orders.flip.initially-active=true
PROPS

cat > "${PROJECT_DIR}/route.camel.yaml" <<'ROUTE'
- route:
    id: orders
    from:
      uri: "timer:orders?delay=500&repeatCount=1"
      steps:
        - log:
            message: "Processed an order"
- route:
    id: standby
    autoStartup: false
    from:
      uri: "timer:standby?delay=500&repeatCount=1"
      steps:
        - log:
            message: "Standby took over"
ROUTE

if (cd "${PROJECT_DIR}" && camel run application.properties route.camel.yaml --max-seconds=5) > "${PROJECT_DIR}/output.log" 2>&1; then
  echo "PASS: Camel exited successfully"
else
  echo "FAIL: Camel could not run the project"
  cat "${PROJECT_DIR}/output.log"
  cleanup_phase6
  exit 1
fi
```

### Test 6.2: Verify both policies start and standby takes over

```bash
if awk '
  /Starting schedule route policy for route orders/ { schedule = NR }
  /Starting flip route policy for route orders/ { flip = NR }
  /Exchange completed on route .*orders.*flipping to paired route .*standby/ { switched = NR }
  /Standby took over/ { standby = NR }
  END { exit !(schedule && schedule < flip && flip < switched && switched < standby) }
' "${PROJECT_DIR}/output.log"; then
  echo "PASS: schedule and flip started in order and standby took over"
else
  echo "FAIL: missing or out-of-order policy callbacks or handover"
  cat "${PROJECT_DIR}/output.log"
  cleanup_phase6
  exit 1
fi
```

### Step 6.3: Cleanup

```bash
cleanup_phase6 || exit 1
echo "PASS: no Phase 6 temporary directory remains"
```

---

## Phase 7: Cleanup

Final cleanup in case any earlier phase was interrupted.

### Step 7.1: Kill any remaining Camel process

```bash
if [ -n "${CAMEL_PID}" ]; then
  kill "${CAMEL_PID}" 2>/dev/null || true
  wait "${CAMEL_PID}" 2>/dev/null || true
  echo "PASS: Camel process stopped"
else
  echo "PASS: no Camel process to stop"
fi
```

### Step 7.2: Remove temporary directory

```bash
if [ -n "${PROJECT_DIR}" ] && [ -d "${PROJECT_DIR}" ]; then
  rm -rf "${PROJECT_DIR}" || true
  echo "PASS: temporary directory removed"
else
  echo "PASS: no temporary directory to remove"
fi
```

---

## Summary Matrix

| Phase | Test ID | Test Name | Priority |
|-------|---------|-----------|----------|
| 0 | 0.1 | Verify prerequisites (java, camel, Forage plugin) | High |
| 1 | 1.3 | PRIMARY route runs (flip policy, initially-active=true) | Critical |
| 1 | 1.4 | SECONDARY route stopped (flip policy, initially-active=false) | Critical |
| 1 | 1.5 | Flip policy applied without `--dep` flags | Critical |
| 2 | 2.3 | Scheduled route runs within active window (00:00-23:59) | Critical |
| 2 | 2.4 | Schedule policy applied without `--dep` flags | Critical |
| 3 | 3.3 | Off-hours route stopped outside schedule window (03:00-03:01) | Critical |
| 3 | 3.4 | Schedule policy logs its decision | Low |
| 4 | 4.3 | Both routes run when policies disabled | Critical |
| 4 | 4.4 | Policy factory logs disabled status | Low |
| 5 | 5.2 | Exports to camel-main, spring-boot and quarkus declare the policy modules | Critical |
| 5 | 5.3 | Route policy properties validate without warnings | High |
| 6 | 6.2 | Both policies start in order and standby takes over | Critical |
| 7 | 7.1-7.2 | Final cleanup | High |
