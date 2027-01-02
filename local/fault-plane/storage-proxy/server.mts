/*
 * Copyright (c) 2023-2026 - Restate Software, Inc., Restate GmbH
 *
 * This file is part of the Restate Jepsen test suite,
 * which is released under the MIT license.
 *
 * You can find a copy of the license in file LICENSE in the root
 * directory of this repository or package, or at
 * https://github.com/restatedev/jepsen/blob/main/LICENSE
 */

/**
 * Programmable L7 Storage Chaos Proxy for S3 (VersityGW) and DynamoDB Local.
 *
 * Sits transparently in front of local storage emulators and injects AWS FIS / grey-failure
 * semantics scoped by backend, source node/AZ IP prefix, HTTP method, and key prefix:
 *   - error: authentic S3 XML (503 SlowDown / 500 InternalError) or DynamoDB JSON (400/500/429)
 *   - delay: latency + jitter injection before forwarding
 *   - blackhole: hold open until timeout or DELETE /rules heal, then destroy socket
 *   - reset: immediate TCP reset before forwarding
 *   - commit_then_drop: forward & drop client socket ONLY when upstream returns 2xx (confirmed commit)
 *   - truncate: flush partial upstream response bytes, then destroy client socket
 */

import http from "node:http";

type Backend = "s3" | "dynamodb" | "gcs" | "azure";
type FaultAction = "error" | "delay" | "blackhole" | "reset" | "commit_then_drop" | "truncate";

interface FaultRule {
  id?: string;
  backend?: Backend | "*";
  source_ips?: string[];
  methods?: string[];
  path_prefix?: string;
  path_suffix?: string;
  amz_target?: string;
  probability?: number;
  action: FaultAction;
  status?: number;
  error_code?: string;
  delay_ms?: number;
  jitter_ms?: number;
  hang_ms?: number;
}

const s3UpstreamHost = process.env.S3_UPSTREAM_HOST ?? "10.99.0.10";
const s3UpstreamPort = Number(process.env.S3_UPSTREAM_PORT ?? "7070");
const ddbUpstreamHost = process.env.DDB_UPSTREAM_HOST ?? "10.99.0.11";
const ddbUpstreamPort = Number(process.env.DDB_UPSTREAM_PORT ?? "8000");
const gcsUpstreamHost = process.env.GCS_UPSTREAM_HOST ?? "10.99.0.14";
const gcsUpstreamPort = Number(process.env.GCS_UPSTREAM_PORT ?? "4443");
const azureUpstreamHost = process.env.AZURE_UPSTREAM_HOST ?? "10.99.0.15";
const azureUpstreamPort = Number(process.env.AZURE_UPSTREAM_PORT ?? "10000");

const s3ListenPort = Number(process.env.S3_LISTEN_PORT ?? "7070");
const ddbListenPort = Number(process.env.DDB_LISTEN_PORT ?? "8000");
const gcsListenPort = Number(process.env.GCS_LISTEN_PORT ?? "4443");
const azureListenPort = Number(process.env.AZURE_LISTEN_PORT ?? "10000");
const controlPort = Number(process.env.CONTROL_PORT ?? "9990");

let rules: FaultRule[] = [];
let statsGen = 0;
let ruleGen = 0;
const activeBlackholes = new Set<() => void>();

function freshStats() {
  return {
    proxied: 0,
    faulted: 0,
    committed_and_dropped: 0,
    by_backend: { s3: 0, dynamodb: 0, gcs: 0, azure: 0 } as Record<Backend, number>,
    by_action: {} as Record<string, number>,
    by_source_ip: {} as Record<string, number>,
  };
}

let stats = freshStats();

function bumpStat(reqGen: number, fn: () => void) {
  if (reqGen === statsGen) {
    fn();
  }
}

function bumpFaultStat(reqGen: number, reqRuleGen: number, fn: () => void) {
  if (reqGen === statsGen && reqRuleGen === ruleGen) {
    fn();
  }
}

function cancelActiveBlackholes() {
  for (const cancel of activeBlackholes) {
    cancel();
  }
  activeBlackholes.clear();
}

function normalizeIp(remoteAddress: string | undefined): string {
  if (!remoteAddress) return "unknown";
  return remoteAddress.startsWith("::ffff:") ? remoteAddress.slice(7) : remoteAddress;
}

function ipv4ToUint32(ip: string): number | null {
  const parts = ip.split(".");
  if (parts.length !== 4) return null;
  let acc = 0;
  for (const p of parts) {
    if (!/^\d+$/.test(p)) return null;
    const n = Number(p);
    if (n < 0 || n > 255) return null;
    acc = ((acc << 8) | n) >>> 0;
  }
  return acc;
}

function ipMatches(sourceIp: string, patterns: string[] | undefined): boolean {
  if (!patterns || patterns.length === 0) return true;
  const srcInt = ipv4ToUint32(sourceIp);
  return patterns.some((p) => {
    if (p === "*") return true;
    const slash = p.indexOf("/");
    if (slash !== -1 && srcInt !== null) {
      const netInt = ipv4ToUint32(p.slice(0, slash));
      const bits = Number(p.slice(slash + 1));
      if (netInt !== null && Number.isInteger(bits) && bits >= 0 && bits <= 32) {
        if (bits === 0) return true;
        const mask = (0xffffffff << (32 - bits)) >>> 0;
        return (srcInt & mask) === (netInt & mask);
      }
    }
    if (p.endsWith(".")) return sourceIp.startsWith(p);
    return sourceIp === p;
  });
}

function safeDecodePath(p: string): string {
  try {
    return decodeURIComponent(p);
  } catch {
    return p;
  }
}

/**
 * Distinguishes operations that actually commit/publish an object from staging or initiation
 * calls (S3/GCS multipart initiation or UploadPart, Azure StageBlock ?comp=block).
 */
function isCommitOperation(backend: Backend, method: string, urlPath: string, amzTarget: string): boolean {
  const qIdx = urlPath.indexOf("?");
  const rawPath = qIdx === -1 ? urlPath : urlPath.slice(0, qIdx);
  const params = new URLSearchParams(qIdx === -1 ? "" : urlPath.slice(qIdx + 1));

  if (backend === "s3") {
    if (method === "PUT") return !params.has("uploadId") && !params.has("partNumber");
    if (method === "POST") return params.has("uploadId") && !params.has("uploads");
    return false;
  }
  if (backend === "gcs") {
    if (rawPath.startsWith("/upload/storage/v1/")) return method === "POST" || method === "PUT";
    if (method === "PUT") return !params.has("uploadId") && !params.has("partNumber");
    if (method === "POST") return params.has("uploadId") && !params.has("uploads");
    if (method === "PATCH") return true;
    return false;
  }
  if (backend === "azure") {
    if (method === "PUT") {
      const comp = (params.get("comp") ?? "").toLowerCase();
      // PutBlob (no comp) or PutBlockList (comp=blocklist) commit the blob; comp=block only stages.
      return comp === "" || comp === "blocklist";
    }
    return false;
  }
  if (backend === "dynamodb") {
    return method === "POST" && /(PutItem|UpdateItem|DeleteItem|TransactWriteItems|BatchWriteItem)/.test(amzTarget);
  }
  return false;
}

function matchRule(
  backend: Backend,
  sourceIp: string,
  method: string,
  urlPath: string,
  amzTarget: string,
): FaultRule | undefined {
  const rawPathOnly = urlPath.split("?")[0];
  const decodedPathOnly = safeDecodePath(rawPathOnly);
  for (const rule of rules) {
    if (rule.backend && rule.backend !== "*" && rule.backend !== backend) continue;
    if (!ipMatches(sourceIp, rule.source_ips)) continue;
    if (rule.methods && rule.methods.length > 0 && !rule.methods.includes("*") && !rule.methods.includes(method)) {
      continue;
    }
    if (rule.action === "commit_then_drop" && !isCommitOperation(backend, method, urlPath, amzTarget)) {
      continue;
    }
    if (rule.path_prefix && !rawPathOnly.startsWith(rule.path_prefix) && !decodedPathOnly.startsWith(rule.path_prefix)) {
      continue;
    }
    if (rule.path_suffix && !rawPathOnly.endsWith(rule.path_suffix) && !decodedPathOnly.endsWith(rule.path_suffix)) {
      continue;
    }
    if (rule.amz_target && !amzTarget.includes(rule.amz_target)) continue;
    const prob = rule.probability ?? 1.0;
    if (prob < 1.0 && Math.random() >= prob) continue;
    return rule;
  }
  return undefined;
}

function sendStorageError(backend: Backend, urlPath: string, res: http.ServerResponse, rule: FaultRule) {
  const status = rule.status ?? (backend === "dynamodb" ? 500 : 503);
  if (backend === "s3") {
    const code = rule.error_code ?? (status === 503 ? "SlowDown" : "InternalError");
    const xml =
      `<?xml version="1.0" encoding="UTF-8"?>` +
      `<Error><Code>${code}</Code><Message>Injected storage fault (${code})</Message></Error>`;
    res.writeHead(status, {
      "content-type": "application/xml",
      "content-length": Buffer.byteLength(xml),
      "x-jepsen-fault": `error:${code}`,
    });
    res.end(xml);
  } else if (backend === "gcs") {
    const isJsonApi = urlPath.startsWith("/storage/v1/") || urlPath.startsWith("/upload/storage/v1/");
    if (isJsonApi) {
      const code = rule.error_code ?? (status === 429 ? "rateLimitExceeded" : "backendError");
      const body = JSON.stringify({
        error: {
          code: status,
          message: `Injected GCS fault (${code})`,
          errors: [{ domain: "global", reason: code, message: `Injected GCS fault (${code})` }],
        },
      });
      res.writeHead(status, {
        "content-type": "application/json",
        "content-length": Buffer.byteLength(body),
        "x-jepsen-fault": `error:${code}`,
      });
      res.end(body);
    } else {
      const code = rule.error_code ?? (status === 429 ? "SlowDown" : "InternalError");
      const xml =
        `<?xml version="1.0" encoding="UTF-8"?>` +
        `<Error><Code>${code}</Code><Message>Injected GCS XML fault (${code})</Message></Error>`;
      res.writeHead(status, {
        "content-type": "application/xml",
        "content-length": Buffer.byteLength(xml),
        "x-jepsen-fault": `error:${code}`,
      });
      res.end(xml);
    }
  } else if (backend === "azure") {
    const code = rule.error_code ?? (status === 503 ? "ServerBusy" : "InternalError");
    const xml =
      `<?xml version="1.0" encoding="utf-8"?>` +
      `<Error><Code>${code}</Code><Message>Injected Azure Blob fault (${code})</Message></Error>`;
    res.writeHead(status, {
      "content-type": "application/xml",
      "content-length": Buffer.byteLength(xml),
      "x-ms-error-code": code,
      "x-jepsen-fault": `error:${code}`,
    });
    res.end(xml);
  } else {
    const code = rule.error_code ?? (status === 400 ? "ThrottlingException" : "InternalServerError");
    const body = JSON.stringify({
      __type: `com.amazonaws.dynamodb.v20120810#${code}`,
      message: `Injected DynamoDB fault (${code})`,
    });
    res.writeHead(status, {
      "content-type": "application/x-amz-json-1.0",
      "content-length": Buffer.byteLength(body),
      "x-jepsen-fault": `error:${code}`,
    });
    res.end(body);
  }
}

function readBody(req: http.IncomingMessage): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    req.on("data", (chunk: Buffer) => chunks.push(chunk));
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

function forwardRequest(
  upstreamHost: string,
  upstreamPort: number,
  req: http.IncomingMessage,
  body: Buffer,
  res: http.ServerResponse,
  opts: { commitThenDrop?: boolean; truncate?: boolean; reqStatsGen?: number; reqRuleGen?: number } = {},
) {
  const reqGen = opts.reqStatsGen ?? statsGen;
  const reqRuleGen = opts.reqRuleGen ?? ruleGen;
  const upstreamReq = http.request(
    {
      hostname: upstreamHost,
      port: upstreamPort,
      method: req.method,
      path: req.url,
      headers: req.headers,
    },
    (upstreamRes) => {
      const status = upstreamRes.statusCode ?? 502;

      if (opts.commitThenDrop) {
        // Only drop when upstream genuinely committed (2xx). Forward 412/4xx/5xx normally so
        // precondition failures are never miscounted as ambiguous commits.
        if (status >= 200 && status < 300) {
          let settled = false;
          const finishDrop = (countCommit: boolean) => {
            if (settled) return;
            settled = true;
            if (countCommit) {
              bumpFaultStat(reqGen, reqRuleGen, () => {
                stats.faulted++;
                stats.committed_and_dropped++;
                stats.by_action["commit_then_drop"] = (stats.by_action["commit_then_drop"] ?? 0) + 1;
              });
            }
            if (!req.socket.destroyed) req.socket.destroy();
          };
          upstreamRes.resume();
          upstreamRes.on("end", () => finishDrop(true));
          upstreamRes.on("aborted", () => finishDrop(false));
          upstreamRes.on("error", () => finishDrop(false));
          return;
        }
        res.writeHead(status, upstreamRes.headers);
        upstreamRes.pipe(res);
        return;
      }

      if (opts.truncate) {
        res.writeHead(status, upstreamRes.headers);
        res.flushHeaders();
        let truncated = false;
        upstreamRes.on("data", (chunk: Buffer) => {
          if (!truncated && chunk.length > 0) {
            truncated = true;
            bumpFaultStat(reqGen, reqRuleGen, () => {
              stats.faulted++;
              stats.by_action["truncate"] = (stats.by_action["truncate"] ?? 0) + 1;
            });
            const half = Math.max(1, Math.floor(chunk.length / 2));
            upstreamRes.destroy();
            res.write(chunk.subarray(0, half), () => {
              if (!req.socket.destroyed) req.socket.destroy();
            });
          }
        });
        upstreamRes.on("end", () => {
          if (!truncated && !res.writableEnded) res.end();
        });
        upstreamRes.on("aborted", () => {
          if (!truncated && !res.writableEnded) res.destroy();
        });
        upstreamRes.on("error", () => {
          if (!truncated && !res.writableEnded) res.destroy();
        });
        return;
      }

      res.writeHead(status, upstreamRes.headers);
      upstreamRes.pipe(res);
    },
  );

  upstreamReq.setTimeout(10000, () => {
    upstreamReq.destroy(new Error("Upstream request timed out"));
  });

  upstreamReq.on("error", (err) => {
    if (!res.headersSent) {
      res.writeHead(502, { "content-type": "text/plain" });
      res.end(`Upstream error: ${err.message}`);
    } else {
      res.destroy();
    }
  });

  if (body.length > 0) {
    upstreamReq.write(body);
  }
  upstreamReq.end();
}

function createProxyServer(backend: Backend, upstreamHost: string, upstreamPort: number): http.Server {
  return http.createServer(async (req, res) => {
    const reqGen = statsGen;
    const reqRuleGen = ruleGen;
    const sourceIp = normalizeIp(req.socket.remoteAddress);
    const method = (req.method ?? "GET").toUpperCase();
    const urlPath = req.url ?? "/";

    bumpStat(reqGen, () => {
      stats.proxied++;
      stats.by_backend[backend]++;
      stats.by_source_ip[sourceIp] = (stats.by_source_ip[sourceIp] ?? 0) + 1;
    });

    let body: Buffer;
    try {
      body = await readBody(req);
    } catch {
      return;
    }

    const amzTarget = String(req.headers["x-amz-target"] ?? "");
    const rule = matchRule(backend, sourceIp, method, urlPath, amzTarget);
    if (!rule) {
      forwardRequest(upstreamHost, upstreamPort, req, body, res, { reqStatsGen: reqGen, reqRuleGen });
      return;
    }

    switch (rule.action) {
      case "error":
        bumpFaultStat(reqGen, reqRuleGen, () => {
          stats.faulted++;
          stats.by_action["error"] = (stats.by_action["error"] ?? 0) + 1;
        });
        sendStorageError(backend, urlPath, res, rule);
        return;

      case "reset":
        bumpFaultStat(reqGen, reqRuleGen, () => {
          stats.faulted++;
          stats.by_action["reset"] = (stats.by_action["reset"] ?? 0) + 1;
        });
        req.socket.destroy();
        return;

      case "blackhole": {
        bumpFaultStat(reqGen, reqRuleGen, () => {
          stats.faulted++;
          stats.by_action["blackhole"] = (stats.by_action["blackhole"] ?? 0) + 1;
        });
        const hangMs = rule.hang_ms ?? 15000;
        let timer: ReturnType<typeof setTimeout> | undefined;
        const cancel = () => {
          if (timer) clearTimeout(timer);
          activeBlackholes.delete(cancel);
          if (!req.socket.destroyed) req.socket.destroy();
        };
        activeBlackholes.add(cancel);
        req.socket.once("close", () => {
          if (timer) clearTimeout(timer);
          activeBlackholes.delete(cancel);
        });
        timer = setTimeout(cancel, hangMs);
        return;
      }

      case "delay": {
        bumpFaultStat(reqGen, reqRuleGen, () => {
          stats.faulted++;
          stats.by_action["delay"] = (stats.by_action["delay"] ?? 0) + 1;
        });
        const base = rule.delay_ms ?? 250;
        const jitter = rule.jitter_ms ?? 0;
        const waitMs = Math.max(0, Math.round(base + (Math.random() * 2 - 1) * jitter));
        await new Promise<void>((resolve) => setTimeout(resolve, waitMs));
        if (req.socket.destroyed) return;
        forwardRequest(upstreamHost, upstreamPort, req, body, res, { reqStatsGen: reqGen, reqRuleGen });
        return;
      }

      case "commit_then_drop":
        forwardRequest(upstreamHost, upstreamPort, req, body, res, {
          commitThenDrop: true,
          reqStatsGen: reqGen,
          reqRuleGen,
        });
        return;

      case "truncate":
        forwardRequest(upstreamHost, upstreamPort, req, body, res, {
          truncate: true,
          reqStatsGen: reqGen,
          reqRuleGen,
        });
        return;
    }
  });
}

const controlServer = http.createServer(async (req, res) => {
  const method = (req.method ?? "GET").toUpperCase();
  const parsedUrl = new URL(req.url ?? "/", "http://localhost");
  const path = parsedUrl.pathname;

  const json = (status: number, payload: unknown) => {
    const body = JSON.stringify(payload);
    res.writeHead(status, { "content-type": "application/json", "content-length": Buffer.byteLength(body) });
    res.end(body);
  };

  try {
    if (path === "/health" && method === "GET") {
      return json(200, { ok: true, rules: rules.length, stats });
    }
    if (path === "/rules" && method === "GET") {
      return json(200, { rules, stats });
    }
    if (path === "/stats/reset" && method === "POST") {
      statsGen++;
      stats = freshStats();
      return json(200, { ok: true, stats });
    }
    if (path === "/rules" && method === "DELETE") {
      ruleGen++;
      rules = [];
      cancelActiveBlackholes();
      if (parsedUrl.searchParams.get("reset_stats") === "1") {
        statsGen++;
        stats = freshStats();
      }
      return json(200, { ok: true, rules, stats });
    }
    if (path === "/rules" && (method === "PUT" || method === "POST")) {
      const raw = (await readBody(req)).toString("utf8");
      const parsed = JSON.parse(raw) as FaultRule | { rules: FaultRule[] };
      const incoming = "rules" in parsed && Array.isArray(parsed.rules) ? parsed.rules : [parsed as FaultRule];
      ruleGen++;
      if (method === "PUT") {
        rules = incoming;
      } else {
        rules = [...rules, ...incoming];
      }
      return json(200, { ok: true, rules });
    }
    return json(404, { error: "not found" });
  } catch (err) {
    return json(400, { error: err instanceof Error ? err.message : String(err) });
  }
});

createProxyServer("s3", s3UpstreamHost, s3UpstreamPort).listen(s3ListenPort, "0.0.0.0", () => {
  console.log(`Storage chaos proxy S3 listening on :${s3ListenPort} -> ${s3UpstreamHost}:${s3UpstreamPort}`);
});

createProxyServer("dynamodb", ddbUpstreamHost, ddbUpstreamPort).listen(ddbListenPort, "0.0.0.0", () => {
  console.log(`Storage chaos proxy DynamoDB listening on :${ddbListenPort} -> ${ddbUpstreamHost}:${ddbUpstreamPort}`);
});

createProxyServer("gcs", gcsUpstreamHost, gcsUpstreamPort).listen(gcsListenPort, "0.0.0.0", () => {
  console.log(`Storage chaos proxy GCS listening on :${gcsListenPort} -> ${gcsUpstreamHost}:${gcsUpstreamPort}`);
});

createProxyServer("azure", azureUpstreamHost, azureUpstreamPort).listen(azureListenPort, "0.0.0.0", () => {
  console.log(`Storage chaos proxy Azure Blob listening on :${azureListenPort} -> ${azureUpstreamHost}:${azureUpstreamPort}`);
});

controlServer.listen(controlPort, "0.0.0.0", () => {
  console.log(`Storage chaos proxy control API listening on :${controlPort}`);
});
