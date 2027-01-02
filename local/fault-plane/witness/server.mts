#!/usr/bin/env node
/**
 * External append-only Witness HTTP service for non-idempotent Restate Jepsen invariants:
 *   1. Virtual Object strict mutual exclusion: tracks active leases by unique attempt_id
 *      and services process boot_id (auto-evicting leases from dead prior process boots
 *      after SIGKILL while catching BOTH distinct-invocation and same-invocation concurrent
 *      execution overlaps).
 *   2. Idempotent ingress & durable ctx.run side-effect ledger: records every individual
 *      (op_id, invocation_id, effect_seq) so clients can reconcile every acknowledged
 *      response against Witness ground truth.
 */

import http from "node:http";

const PORT = Number(process.env.WITNESS_PORT ?? "9090");

interface ActiveLease {
  attempt_id: string;
  invocation_id: string;
  boot_id: string;
  entered_at: number;
  seq_before: number;
}

interface OverlapRecord {
  key: string;
  active_invocation_id: string;
  active_attempt_id: string;
  incoming_invocation_id: string;
  incoming_attempt_id: string;
  same_invocation: boolean;
  ts: number;
}

interface SideEffectRecord {
  invocation_id: string;
  effect_seq: number;
  ts: number;
}

interface SideEffectEntry {
  count: number;
  invocation_ids: Set<string>;
  records: SideEffectRecord[];
}

let activeByKey = new Map<string, Map<string, ActiveLease>>();
let overlaps: OverlapRecord[] = [];
let totalEnters = 0;
let totalExits = 0;
let sideEffects = new Map<string, SideEffectEntry>();
let totalSideEffects = 0;
let nextEffectSeq = 1;

function resetState() {
  activeByKey = new Map();
  overlaps = [];
  totalEnters = 0;
  totalExits = 0;
  sideEffects = new Map();
  totalSideEffects = 0;
  nextEffectSeq = 1;
}

function readJson(req: http.IncomingMessage): Promise<Record<string, unknown>> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    req.on("data", (c) => chunks.push(Buffer.from(c)));
    req.on("end", () => {
      try {
        const text = Buffer.concat(chunks).toString("utf8").trim();
        resolve(text ? (JSON.parse(text) as Record<string, unknown>) : {});
      } catch (err) {
        reject(err);
      }
    });
    req.on("error", reject);
  });
}

function sendJson(res: http.ServerResponse, status: number, payload: unknown) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    "content-type": "application/json",
    "content-length": Buffer.byteLength(body),
  });
  res.end(body);
}

const server = http.createServer(async (req, res) => {
  try {
    const url = new URL(req.url ?? "/", "http://127.0.0.1");

    if (req.method === "GET" && url.pathname === "/health") {
      return sendJson(res, 200, { ok: true });
    }

    if (req.method === "POST" && url.pathname === "/reset") {
      resetState();
      return sendJson(res, 200, { ok: true });
    }

    if (req.method === "POST" && url.pathname === "/enter") {
      const body = await readJson(req);
      const key = String(body.key ?? "");
      const invocationId = String(body.invocation_id ?? "");
      const attemptId = String(body.attempt_id ?? `${invocationId}-${Date.now()}-${totalEnters}`);
      const bootId = String(body.boot_id ?? "default");
      const seqBefore = Number(body.seq_before ?? 0);
      totalEnters += 1;

      let keyLeases = activeByKey.get(key);
      if (!keyLeases) {
        keyLeases = new Map();
        activeByKey.set(key, keyLeases);
      }

      // Evict stale leases from a dead prior services process boot (e.g., after kill-services).
      for (const [aid, lease] of keyLeases.entries()) {
        if (lease.boot_id !== bootId) {
          keyLeases.delete(aid);
        }
      }

      for (const existing of keyLeases.values()) {
        if (existing.attempt_id !== attemptId) {
          overlaps.push({
            key,
            active_invocation_id: existing.invocation_id,
            active_attempt_id: existing.attempt_id,
            incoming_invocation_id: invocationId,
            incoming_attempt_id: attemptId,
            same_invocation: existing.invocation_id === invocationId,
            ts: Date.now(),
          });
        }
      }

      keyLeases.set(attemptId, {
        attempt_id: attemptId,
        invocation_id: invocationId,
        boot_id: bootId,
        entered_at: Date.now(),
        seq_before: seqBefore,
      });
      return sendJson(res, 200, { ok: true });
    }

    if (req.method === "POST" && url.pathname === "/exit") {
      const body = await readJson(req);
      const key = String(body.key ?? "");
      const attemptId = String(body.attempt_id ?? "");
      totalExits += 1;

      const keyLeases = activeByKey.get(key);
      if (keyLeases) {
        keyLeases.delete(attemptId);
        if (keyLeases.size === 0) activeByKey.delete(key);
      }
      return sendJson(res, 200, { ok: true });
    }

    if (req.method === "POST" && url.pathname === "/side-effect") {
      const body = await readJson(req);
      const opId = String(body.op_id ?? "");
      const invocationId = String(body.invocation_id ?? "");
      const effectSeq = nextEffectSeq++;
      totalSideEffects += 1;

      let entry = sideEffects.get(opId);
      if (!entry) {
        entry = { count: 0, invocation_ids: new Set(), records: [] };
        sideEffects.set(opId, entry);
      }
      entry.count += 1;
      entry.invocation_ids.add(invocationId);
      entry.records.push({ invocation_id: invocationId, effect_seq: effectSeq, ts: Date.now() });

      return sendJson(res, 200, { ok: true, op_id: opId, effect_seq: effectSeq });
    }

    if (req.method === "GET" && url.pathname === "/report") {
      const duplicateInvocations: Array<{ op_id: string; invocation_ids: string[]; count: number }> = [];
      const multipleExecutions: Array<{ op_id: string; invocation_ids: string[]; count: number }> = [];
      const sideEffectRecords: Record<string, SideEffectRecord[]> = {};
      for (const [opId, entry] of sideEffects.entries()) {
        const ids = Array.from(entry.invocation_ids);
        sideEffectRecords[opId] = entry.records;
        if (ids.length > 1) {
          duplicateInvocations.push({ op_id: opId, invocation_ids: ids, count: entry.count });
        }
        if (entry.count > 1) {
          multipleExecutions.push({ op_id: opId, invocation_ids: ids, count: entry.count });
        }
      }
      const activeList: Array<ActiveLease & { key: string }> = [];
      for (const [k, leases] of activeByKey.entries()) {
        for (const lease of leases.values()) {
          activeList.push({ key: k, ...lease });
        }
      }
      return sendJson(res, 200, {
        total_enters: totalEnters,
        total_exits: totalExits,
        active_keys: activeList,
        overlaps,
        total_side_effects: totalSideEffects,
        unique_ops: sideEffects.size,
        duplicate_invocations_for_op: duplicateInvocations,
        multiple_executions_for_op: multipleExecutions,
        side_effect_records: sideEffectRecords,
      });
    }

    return sendJson(res, 404, { error: "not_found" });
  } catch (err) {
    return sendJson(res, 500, { error: err instanceof Error ? err.message : String(err) });
  }
});

server.listen(PORT, "0.0.0.0", () => {
  console.log(`witness listening on 0.0.0.0:${PORT}`);
});
