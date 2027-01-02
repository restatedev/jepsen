import { randomUUID } from "node:crypto";
import * as restate from "@restatedev/restate-sdk";

const SERVICES_BOOT_ID = randomUUID();

const get = async (ctx: restate.ObjectContext) => {
  return await ctx.get("value");
};

const set = async (ctx: restate.ObjectContext, value: object) => {
  ctx.console.log({
    msg: "Set value",
    newValue: value,
  });
  ctx.set("value", value);
};

const clear = async (ctx: restate.ObjectContext) => {
  ctx.clear("value");
};

const cas = async (ctx: restate.ObjectContext, request: { expected: object; newValue: object }) => {
  const currentValue = await ctx.get("value");
  if (currentValue === request.expected) {
    ctx.console.log({
      msg: "Compare-and-Set value",
      oldValue: currentValue,
      expected: request.expected,
      newValue: request.newValue,
    });
    ctx.set("value", request.newValue);
  } else {
    ctx.console.log({ msg: "Compare-and-Set precondition failed", currentValue, expected: request.expected });
    throw new restate.TerminalError("Precondition failed", { errorCode: 412 });
  }
};

const add = async (ctx: restate.ObjectContext, value: number) => {
  ctx.console.log({
    msg: "Append entry",
    value,
  });
  let stored = (await ctx.get("value") ?? []) as number[];
  let set = new Set(stored);
  if (!set.has(value)) {
    stored.push(value);
    ctx.set("value", stored);
  }
};

const WITNESS_URL = process.env.WITNESS_URL ?? "http://10.99.0.13:9090";

async function postWitness(path: string, body: Record<string, unknown>): Promise<Record<string, unknown>> {
  const res = await fetch(`${WITNESS_URL}${path}`, {
    method: "POST",
    headers: { "content-type": "application/json" },
    body: JSON.stringify(body),
  });
  if (!res.ok) {
    throw new Error(`Witness ${path} failed with HTTP ${res.status}`);
  }
  return (await res.json()) as Record<string, unknown>;
}

const exclusiveGet = async (ctx: restate.ObjectContext) => {
  return (await ctx.get<number>("seq")) ?? 0;
};

const exclusiveIncrement = async (ctx: restate.ObjectContext, opId: string) => {
  const invocationId = ctx.request().id;
  const attemptId = randomUUID();
  const before = (await ctx.get<number>("seq")) ?? 0;
  await postWitness("/enter", {
    key: ctx.key,
    invocation_id: invocationId,
    attempt_id: attemptId,
    boot_id: SERVICES_BOOT_ID,
    seq_before: before,
  });
  try {
    // Hold the critical section briefly so concurrent dual-leader VO execution is caught.
    await new Promise((resolve) => setTimeout(resolve, 25));
    const after = before + 1;
    ctx.set("seq", after);
    return { opId, invocationId, before, after };
  } finally {
    await postWitness("/exit", {
      key: ctx.key,
      invocation_id: invocationId,
      attempt_id: attemptId,
    });
  }
};

const idemExecute = async (ctx: restate.Context, opId: string) => {
  const invocationId = ctx.request().id;
  const effect = await ctx.run("witness-effect", async () => {
    const out = await postWitness("/side-effect", {
      op_id: opId,
      invocation_id: invocationId,
    });
    return { effectSeq: Number(out.effect_seq) };
  });
  return { opId, invocationId, effectSeq: effect.effectSeq };
};

restate
  .endpoint()
  .bind(
    restate.object({
      name: "Register",
      handlers: { get, set, cas, clear },
    }),
  )
  .bind(
    restate.object({
      name: "Set",
      handlers: { get, set, add, clear },
    }),
  )
  .bind(
    restate.object({
      name: "ExclusiveCounter",
      handlers: { get: exclusiveGet, increment: exclusiveIncrement },
    }),
  )
  .bind(
    restate.service({
      name: "IdemWorker",
      handlers: { execute: idemExecute },
    }),
  )
  .listen(9080);
