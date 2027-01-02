#!/bin/sh
# Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
#
# Atomically updates /run/clock-skew/config inside a Restate container and reads
# live CLOCK_REALTIME skew telemetry from /restate-data-backing/clock-stats.json.

set -eu

CONTROL="/run/clock-skew/config"
STATS="/restate-data-backing/clock-stats.json"
TMP="/run/clock-skew/config.tmp.$$"
mkdir -p /run/clock-skew

write_cfg() {
  printf '%s\n' "$1" > "${TMP}"
  mv -f "${TMP}" "${CONTROL}"
}

cmd="${1:-status}"
shift || true

case "${cmd}" in
  status)
    if [ -f "${CONTROL}" ]; then
      cat "${CONTROL}"
    else
      echo "offset_ms=0"
    fi
    ;;
  set)
    offset_ms="${1:?offset_ms required}"
    write_cfg "offset_ms=${offset_ms}"
    ;;
  reset)
    write_cfg "offset_ms=0"
    ;;
  stats)
    # Give restate-server's next CLOCK_REALTIME call a short window to flush stats.
    for _ in $(seq 1 10); do
      if [ -f "${STATS}" ]; then
        break
      fi
      sleep 0.02
    done
    if [ -f "${STATS}" ]; then
      cat "${STATS}"
    else
      echo '{"offset_ms":0,"realtime_calls":0,"skewed_calls":0}'
    fi
    ;;
  *)
    echo "Usage: clock-skew-ctl <status|set <offset_ms>|reset|stats>" >&2
    exit 2
    ;;
esac
