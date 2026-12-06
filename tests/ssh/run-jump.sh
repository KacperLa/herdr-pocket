#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORK="$(mktemp -d)"
PID=""
trap 'if [[ -n "$PID" ]]; then kill "$PID" 2>/dev/null || true; fi; rm -rf -- "$WORK"' EXIT
umask 077
cd "$WORK"
python="${HERDR_FIXTURE_PYTHON:-python3}"
"$python" -c 'from importlib.metadata import version; assert version("paramiko")=="5.1.0"'
for key in relay-host destination-host client; do
    ssh-keygen -q -t ed25519 -N '' -f "$key"
done
"$python" "$ROOT/tests/ssh/jump_fixture.py" &
PID=$!
for ((i=0;i<100;i++)); do [[ -s jump-info ]] && break; sleep 0.1; done
[[ -s jump-info ]]
HERDR_JUMP_FIXTURE="$WORK" "${HERDR_GRADLE:-gradle}" -p "$ROOT" :app:testDebugUnitTest --rerun-tasks \
    --tests dev.kaspy.herdr.SshJumpIntegrationTest
wait "$PID"
PID=""
