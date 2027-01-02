#!/bin/sh
# Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
#
# Wrapper entrypoint that mounts the FUSE3 disk-fault-fs over /restate-data
# backed by /restate-data-backing/data, persisting telemetry at /restate-data-backing/stats.json
# so counters survive container crashes/restarts.

set -eu

BACKING="/restate-data-backing/data"
MOUNT="/restate-data"
CONTROL="/run/disk-fault/config"
STATS="/restate-data-backing/stats.json"
PIDFILE="/run/disk-fault/pid"

mkdir -p "${BACKING}" "${MOUNT}" /run/disk-fault /run/clock-skew
: > "${CONTROL}"
printf 'offset_ms=0\n' > /run/clock-skew/config

/opt/fault-tools/disk-fault-fs "${BACKING}" "${CONTROL}" "${STATS}" "${MOUNT}" -f -o allow_other,default_permissions >/tmp/disk-fault-fs.log 2>&1 &
FUSE_PID=$!
echo "${FUSE_PID}" > "${PIDFILE}"

ready=0
for _ in $(seq 1 50); do
  if grep -q " ${MOUNT} fuse" /proc/mounts 2>/dev/null; then
    ready=1
    break
  fi
  if ! kill -0 "${FUSE_PID}" 2>/dev/null; then
    echo "disk-fault-fs exited unexpectedly:" >&2
    cat /tmp/disk-fault-fs.log >&2 || true
    exit 1
  fi
  sleep 0.1
done

if [ "${ready}" -ne 1 ]; then
  echo "Timed out waiting for disk-fault-fs mount on ${MOUNT}" >&2
  cat /tmp/disk-fault-fs.log >&2 || true
  exit 1
fi

if [ -f /opt/fault-tools/libclockskew.so ]; then
  exec env LD_PRELOAD=/opt/fault-tools/libclockskew.so /usr/local/bin/restate-server "$@"
else
  exec /usr/local/bin/restate-server "$@"
fi
