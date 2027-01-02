#!/bin/sh
# Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
#
# Atomically updates /run/disk-fault/config inside a Restate container and reads
# synchronized telemetry from /restate-data-backing/stats.json (awaiting flush_ack).

set -eu

CONTROL="/run/disk-fault/config"
STATS="/restate-data-backing/stats.json"
PIDFILE="/run/disk-fault/pid"
TMP="/run/disk-fault/config.tmp.$$"
mkdir -p /run/disk-fault

write_cfg() {
  printf '%s\n' "$1" > "${TMP}"
  mv -f "${TMP}" "${CONTROL}"
}

read_flush_ack() {
  if [ -f "${STATS}" ]; then
    sed -n 's/.*"flush_ack":\([0-9]*\).*/\1/p' "${STATS}" | head -n 1
  fi
}

flush_stats() {
  if [ ! -f "${PIDFILE}" ]; then
    echo "disk-fault-fs pidfile missing: ${PIDFILE}" >&2
    return 1
  fi
  pid="$(cat "${PIDFILE}")"
  if ! kill -0 "${pid}" 2>/dev/null; then
    echo "disk-fault-fs process is not running (pid=${pid})" >&2
    return 1
  fi
  before="$(read_flush_ack)"
  before="${before:-0}"
  kill -USR1 "${pid}"
  for _ in $(seq 1 50); do
    after="$(read_flush_ack)"
    after="${after:-0}"
    if [ "${after}" -gt "${before}" ]; then
      return 0
    fi
    sleep 0.02
  done
  echo "Timed out waiting for disk-fault-fs stats flush_ack" >&2
  return 1
}

cmd="${1:-status}"
shift || true

case "${cmd}" in
  status)
    if [ -f "${CONTROL}" ]; then
      cat "${CONTROL}"
    else
      echo "(healthy)"
    fi
    ;;
  stats)
    flush_stats
    if [ -f "${STATS}" ]; then
      cat "${STATS}"
    else
      echo "stats file not found: ${STATS}" >&2
      exit 1
    fi
    ;;
  reset)
    write_cfg "pause=0"
    ;;
  pause)
    prefix="${1:-}"
    if [ -n "${prefix}" ]; then
      write_cfg "$(printf 'pause=1\npath_prefix=%s' "${prefix}")"
    else
      write_cfg "pause=1"
    fi
    ;;
  slow)
    fsync_ms="${1:-200}"
    io_ms="${2:-25}"
    prefix="${3:-}"
    if [ -n "${prefix}" ]; then
      write_cfg "$(printf 'delay_ms=%s\nfsync_delay_ms=%s\npath_prefix=%s' "${io_ms}" "${fsync_ms}" "${prefix}")"
    else
      write_cfg "$(printf 'delay_ms=%s\nfsync_delay_ms=%s' "${io_ms}" "${fsync_ms}")"
    fi
    ;;
  eio)
    prob="${1:-100}"
    write_cfg "$(printf 'error_errno=5\nerror_prob=%s\nerror_reads=1' "${prob}")"
    ;;
  enospc)
    prob="${1:-100}"
    write_cfg "$(printf 'error_errno=28\nerror_prob=%s\nerror_reads=0' "${prob}")"
    ;;
  readonly)
    write_cfg "read_only=1"
    ;;
  lazyfs)
    fsync_ms="${1:-0}"
    prefix="${2:-}"
    if [ -n "${prefix}" ]; then
      write_cfg "$(printf 'lazyfs=1\nfsync_delay_ms=%s\npath_prefix=%s' "${fsync_ms}" "${prefix}")"
    else
      write_cfg "$(printf 'lazyfs=1\nfsync_delay_ms=%s' "${fsync_ms}")"
    fi
    ;;
  *)
    echo "Usage: disk-fault-ctl <status|stats|reset|pause [prefix]|slow [fsync_ms] [io_ms] [prefix]|eio [prob]|enospc [prob]|readonly|lazyfs [prefix]>" >&2
    exit 2
    ;;
esac
