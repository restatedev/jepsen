#!/bin/sh
# Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
#
# Fail-closed network fault actuator running inside a Restate node's shared network namespace.
# Always scopes faults to the mesh interface (10.99.0.0/16) and never swallows inspection errors.

set -eu

MESH_PREFIX="${MESH_PREFIX:-10.99.}"

find_mesh_iface() {
  ip -o -4 addr show | awk -v p="${MESH_PREFIX}" '$4 ~ ("^" p) {print $2; exit}'
}

# Returns 0 if chain exists, 1 if chain definitely does not exist, and exits non-zero
# immediately on any real iptables inspection/permission/kernel error (fail closed).
chain_exists() {
  err="$(iptables -S "$1" 2>&1 >/dev/null)" && return 0
  case "${err}" in
    *"No chain/target/match"*|*"Chain 'JEPSEN_"*"' does not exist"*)
      return 1
      ;;
    *)
      echo "iptables inspection failed for chain $1: ${err}" >&2
      exit 1
      ;;
  esac
}

ensure_chains() {
  if ! chain_exists JEPSEN_IN; then
    iptables -N JEPSEN_IN
  fi
  if ! chain_exists JEPSEN_OUT; then
    iptables -N JEPSEN_OUT
  fi
  if ! iptables -C INPUT -j JEPSEN_IN >/dev/null 2>&1; then
    iptables -I INPUT 1 -j JEPSEN_IN
  fi
  if ! iptables -C OUTPUT -j JEPSEN_OUT >/dev/null 2>&1; then
    iptables -I OUTPUT 1 -j JEPSEN_OUT
  fi
}

cmd="${1:-status}"
shift || true

case "${cmd}" in
  status)
    iface="$(find_mesh_iface)"
    [ -n "${iface}" ] || { echo "mesh interface not found" >&2; exit 1; }
    echo "mesh_iface=${iface}"
    tc -s qdisc show dev "${iface}"
    if chain_exists JEPSEN_IN; then
      iptables -L JEPSEN_IN -n -v -x
    fi
    if chain_exists JEPSEN_OUT; then
      iptables -L JEPSEN_OUT -n -v -x
    fi
    ;;

  reset)
    iface="$(find_mesh_iface)"
    [ -n "${iface}" ] || { echo "mesh interface not found" >&2; exit 1; }
    # Capture tc output first so real tc failures abort under set -e instead of being masked by a pipe.
    qdisc_out="$(tc qdisc show dev "${iface}")"
    if printf '%s\n' "${qdisc_out}" | grep -qE 'qdisc (netem|prio) '; then
      tc qdisc del dev "${iface}" root
    fi
    if chain_exists JEPSEN_IN; then
      iptables -F JEPSEN_IN
    fi
    if chain_exists JEPSEN_OUT; then
      iptables -F JEPSEN_OUT
    fi
    ;;

  drop)
    cidr="${1:?usage: net-fault drop <cidr> [both|egress|ingress] [drop|reject]}"
    dir="${2:-both}"
    mode="${3:-drop}"
    iface="$(find_mesh_iface)"
    [ -n "${iface}" ] || { echo "mesh interface not found" >&2; exit 1; }
    ensure_chains

    if [ "${mode}" = "reject" ]; then
      if [ "${dir}" = "both" ] || [ "${dir}" = "egress" ]; then
        iptables -A JEPSEN_OUT -o "${iface}" -d "${cidr}" -p tcp -j REJECT --reject-with tcp-reset
        iptables -A JEPSEN_OUT -o "${iface}" -d "${cidr}" -j REJECT
      fi
      if [ "${dir}" = "both" ] || [ "${dir}" = "ingress" ]; then
        iptables -A JEPSEN_IN -i "${iface}" -s "${cidr}" -p tcp -j REJECT --reject-with tcp-reset
        iptables -A JEPSEN_IN -i "${iface}" -s "${cidr}" -j REJECT
      fi
    else
      if [ "${dir}" = "both" ] || [ "${dir}" = "egress" ]; then
        iptables -A JEPSEN_OUT -o "${iface}" -d "${cidr}" -j DROP
      fi
      if [ "${dir}" = "both" ] || [ "${dir}" = "ingress" ]; then
        iptables -A JEPSEN_IN -i "${iface}" -s "${cidr}" -j DROP
      fi
    fi
    ;;

  netem)
    delay_ms="${1:-0}"
    jitter_ms="${2:-0}"
    loss_pct="${3:-0}"
    corrupt_pct="${4:-0}"
    rate_kbit="${5:-0}"
    iface="$(find_mesh_iface)"
    [ -n "${iface}" ] || { echo "mesh interface not found" >&2; exit 1; }

    args=""
    if [ "${delay_ms}" != "0" ]; then
      if [ "${jitter_ms}" != "0" ]; then
        args="${args} delay ${delay_ms}ms ${jitter_ms}ms distribution normal"
      else
        args="${args} delay ${delay_ms}ms"
      fi
    fi
    if [ "${loss_pct}" != "0" ]; then
      args="${args} loss ${loss_pct}%"
    fi
    if [ "${corrupt_pct}" != "0" ]; then
      args="${args} corrupt ${corrupt_pct}%"
    fi
    if [ "${rate_kbit}" != "0" ]; then
      args="${args} rate ${rate_kbit}kbit"
    fi
    [ -n "${args}" ] || { echo "no netem parameters specified" >&2; exit 1; }

    # shellcheck disable=SC2086
    tc qdisc replace dev "${iface}" root netem ${args}
    ;;

  netem-to)
    cidr="${1:?usage: net-fault netem-to <cidr> <delay_ms> [jitter_ms] [loss_pct]}"
    delay_ms="${2:-100}"
    jitter_ms="${3:-0}"
    loss_pct="${4:-0}"
    iface="$(find_mesh_iface)"
    [ -n "${iface}" ] || { echo "mesh interface not found" >&2; exit 1; }

    qdisc_out="$(tc qdisc show dev "${iface}")"
    if printf '%s\n' "${qdisc_out}" | grep -qE 'qdisc (netem|prio) '; then
      tc qdisc del dev "${iface}" root
    fi
    tc qdisc add dev "${iface}" root handle 1: prio bands 3 priomap 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0 0
    args=""
    if [ "${delay_ms}" != "0" ]; then
      if [ "${jitter_ms}" != "0" ]; then
        args="${args} delay ${delay_ms}ms ${jitter_ms}ms"
      else
        args="${args} delay ${delay_ms}ms"
      fi
    fi
    if [ "${loss_pct}" != "0" ]; then
      args="${args} loss ${loss_pct}%"
    fi
    # shellcheck disable=SC2086
    tc qdisc add dev "${iface}" parent 1:3 handle 30: netem ${args}
    tc filter add dev "${iface}" protocol ip parent 1:0 prio 3 u32 match ip dst "${cidr}" flowid 1:3
    ;;

  *)
    echo "Unknown command: ${cmd}" >&2
    exit 2
    ;;
esac
