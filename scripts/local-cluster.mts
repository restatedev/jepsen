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
 * Local Docker Compose infrastructure provider for fast single-machine Jepsen runs.
 *
 * Implements the 4-verb infra lifecycle hook (`up`, `reset`, `collect`, `down`) and emits
 * a typed TopologyManifest (`local/cluster.json`) that decouples infrastructure setup
 * (Docker Compose, CDK, alchemy.run, Service Catalog) from the Jepsen test runner.
 */

import { execFileSync } from "node:child_process";
import { createHash, createHmac } from "node:crypto";
import { chmodSync, existsSync, mkdirSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import { createConnection } from "node:net";
import { dirname, join, resolve } from "node:path";
import { setTimeout as delay } from "node:timers/promises";

const repoRoot = resolve(dirname(new URL(import.meta.url).pathname), "..");
const composeFile = join(repoRoot, "local", "docker-compose.yml");
const clusterId = process.env.JEPSEN_LOCAL_CLUSTER_ID ?? "restate-jepsen-local";
function defaultMeshPrefix(id: string): string {
  if (id === "restate-jepsen-local") return "10.99";
  const hash = createHash("sha256").update(id).digest();
  // Map non-default cluster IDs deterministically to 10.100..10.250 so parallel clusters never collide on 10.99.0.0/16.
  const secondOctet = 100 + (hash[0] % 151);
  return `10.${secondOctet}`;
}
const meshPrefix = process.env.JEPSEN_MESH_PREFIX ?? defaultMeshPrefix(clusterId);
const manifestPath =
  process.env.JEPSEN_MANIFEST_PATH ??
  join(repoRoot, "local", clusterId === "restate-jepsen-local" ? "cluster.json" : `cluster-${clusterId}.json`);

const accessKeyId = process.env.JEPSEN_AWS_ACCESS_KEY_ID ?? "jepsen";
const secretAccessKey = process.env.JEPSEN_AWS_SECRET_ACCESS_KEY ?? "jepsen-secret";
const region = process.env.JEPSEN_AWS_REGION ?? "us-east-1";
const s3Port = Number(process.env.JEPSEN_S3_PORT ?? "29000");
const ddbPort = Number(process.env.JEPSEN_DDB_PORT ?? "28000");
const gcsPort = Number(process.env.JEPSEN_GCS_PORT ?? "29443");
const azurePort = Number(process.env.JEPSEN_AZURE_PORT ?? "29100");
const servicesPort = Number(process.env.JEPSEN_SERVICES_PORT ?? "29080");
const witnessPort = Number(process.env.JEPSEN_WITNESS_PORT ?? "29090");
const faultProxyPort = Number(process.env.JEPSEN_FAULT_PROXY_PORT ?? "29990");
const ingressPortBase = Number(process.env.JEPSEN_INGRESS_PORT_BASE ?? "28080");
const adminPortBase = Number(process.env.JEPSEN_ADMIN_PORT_BASE ?? "29070");
const bucketName = process.env.JEPSEN_S3_BUCKET ?? "restate-jepsen";
const gcsBucketName = process.env.JEPSEN_GCS_BUCKET ?? "restate-jepsen";
const azureContainerName = process.env.JEPSEN_AZURE_CONTAINER ?? "restate-jepsen";
const azureAccountName = process.env.JEPSEN_AZURE_ACCOUNT_NAME ?? "devstoreaccount1";
const azureAccountKey =
  process.env.JEPSEN_AZURE_ACCOUNT_KEY ??
  "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==";
const tableName = process.env.JEPSEN_DDB_TABLE ?? "restate-jepsen-metadata";
const nodeCount = Number(process.env.JEPSEN_LOCAL_NODES ?? "3");
const netAgentImage = "restate-jepsen-net-agent:local";
const diskFaultImage = "restate-jepsen-disk-fault:local";
const faultToolsVolume = `${clusterId}-fault-tools`;
const meshNetwork = `${clusterId}-mesh`;
const mgmtNetwork = `${clusterId}-mgmt`;

function detectDaemonFuse(): boolean {
  if (process.env.JEPSEN_DISK_FAULT === "false") return false;
  try {
    execFileSync(
      "docker",
      [
        "run", "--rm",
        "--device", "/dev/fuse",
        "--cap-add", "SYS_ADMIN",
        "--security-opt", "apparmor=unconfined",
        "alpine:3.22",
        "test", "-c", "/dev/fuse",
      ],
      { cwd: repoRoot, stdio: "ignore", timeout: 15000 },
    );
    return true;
  } catch {
    return false;
  }
}

let enableDiskFault = false;

interface NodeSpec {
  id: string;
  node_id: number;
  zone: string;
  zone_cidr: string;
  roles: string[];
  container_name: string;
  net_agent_container: string;
  mesh_ip: string;
  internal_addr: string;
  ingress_url: string;
  admin_url: string;
  ingress_port: number;
  admin_port: number;
}

interface TopologyManifest {
  version: 1;
  provider: "local-docker";
  cluster_id: string;
  networks: {
    mesh: string;
    mgmt: string;
  };
  service_url: string;
  nodes: NodeSpec[];
  backends: {
    s3: {
      bucket: string;
      endpoint: string;
      direct_endpoint: string;
      region: string;
      allow_http: boolean;
      access_key_id: string;
      secret_access_key: string;
    };
    dynamodb: {
      table: string;
      endpoint: string;
      direct_endpoint: string;
      region: string;
      access_key_id: string;
      secret_access_key: string;
    };
    gcs: {
      bucket: string;
      endpoint: string;
      direct_endpoint: string;
      skip_signature: boolean;
    };
    azure: {
      container: string;
      endpoint: string;
      direct_endpoint: string;
      account_name: string;
      account_key: string;
    };
  };
  fault_plane: {
    storage_proxy_url: string;
    storage_proxy_ip: string;
    witness_url: string;
    services_container: string;
    net_agent_image: string;
    disk_fault_tools_volume: string;
    disk_fault_enabled: boolean;
    zones: Record<string, string>;
  };
}

function sha256Hex(data: string | Buffer): string {
  return createHash("sha256").update(data).digest("hex");
}

function hmac(key: string | Buffer, data: string): Buffer {
  return createHmac("sha256", key).update(data).digest();
}

function awsSignedFetch(opts: {
  method: string;
  url: string;
  service: "s3" | "dynamodb";
  body?: string;
  headers?: Record<string, string>;
}): Promise<Response> {
  const parsed = new URL(opts.url);
  const body = opts.body ?? "";
  const now = new Date();
  const amzDate = now.toISOString().replace(/[:-]|\.\d{3}/g, "");
  const dateStamp = amzDate.slice(0, 8);
  const payloadHash = sha256Hex(body);

  const lowerHeaders: Record<string, string> = {
    host: parsed.host,
    "x-amz-content-sha256": payloadHash,
    "x-amz-date": amzDate,
  };
  for (const [k, v] of Object.entries(opts.headers ?? {})) {
    lowerHeaders[k.toLowerCase()] = v.trim();
  }

  const sortedKeys = Object.keys(lowerHeaders).sort();
  const canonicalHeaders = sortedKeys.map((k) => `${k}:${lowerHeaders[k]}\n`).join("");
  const signedHeaders = sortedKeys.join(";");
  const canonicalQuery = [...parsed.searchParams.entries()]
    .sort(([a], [b]) => a.localeCompare(b))
    .map(([k, v]) => `${encodeURIComponent(k)}=${encodeURIComponent(v)}`)
    .join("&");

  const canonicalRequest = [
    opts.method,
    parsed.pathname,
    canonicalQuery,
    canonicalHeaders,
    signedHeaders,
    payloadHash,
  ].join("\n");

  const credentialScope = `${dateStamp}/${region}/${opts.service}/aws4_request`;
  const stringToSign = ["AWS4-HMAC-SHA256", amzDate, credentialScope, sha256Hex(canonicalRequest)].join("\n");

  const kDate = hmac(`AWS4${secretAccessKey}`, dateStamp);
  const kRegion = hmac(kDate, region);
  const kService = hmac(kRegion, opts.service);
  const kSigning = hmac(kService, "aws4_request");
  const signature = createHmac("sha256", kSigning).update(stringToSign).digest("hex");

  const authorization = `AWS4-HMAC-SHA256 Credential=${accessKeyId}/${credentialScope}, SignedHeaders=${signedHeaders}, Signature=${signature}`;

  const fetchHeaders: Record<string, string> = {
    ...lowerHeaders,
    authorization,
  };
  delete fetchHeaders.host;

  return fetch(opts.url, {
    method: opts.method,
    headers: fetchHeaders,
    body: opts.method === "GET" || opts.method === "HEAD" ? undefined : body,
    signal: AbortSignal.timeout(10000),
  });
}

function runDocker(args: string[], ignoreError = false): string {
  try {
    return execFileSync("docker", args, {
      cwd: repoRoot,
      encoding: "utf8",
      stdio: ["ignore", "pipe", "pipe"],
    });
  } catch (err) {
    if (ignoreError) return "";
    throw err;
  }
}

function ensureServicesBundle() {
  const bundle = join(repoRoot, "services", "dist", "services.js");
  const src = join(repoRoot, "services", "src", "app.ts");
  const pkg = join(repoRoot, "services", "package-lock.json");
  const needsRebuild =
    !existsSync(bundle) ||
    (existsSync(src) && statSync(src).mtimeMs > statSync(bundle).mtimeMs) ||
    (existsSync(pkg) && statSync(pkg).mtimeMs > statSync(bundle).mtimeMs);
  if (!needsRebuild) return;
  console.log("Building SDK services bundle...");
  if (!existsSync(join(repoRoot, "services", "node_modules"))) {
    execFileSync("npm", ["clean-install"], { cwd: join(repoRoot, "services"), stdio: "inherit" });
  }
  execFileSync("npm", ["run", "bundle"], { cwd: join(repoRoot, "services"), stdio: "inherit" });
}

async function waitForHttp(name: string, fn: () => Promise<boolean>, timeoutMs = 30000) {
  const deadline = Date.now() + timeoutMs;
  let lastError: unknown = null;
  while (Date.now() < deadline) {
    try {
      if (await fn()) return;
    } catch (err) {
      lastError = err;
    }
    await delay(250);
  }
  throw new Error(`Timed out waiting for ${name} to become ready (${String(lastError)})`);
}

async function ensureS3Bucket() {
  const bucketUrl = `http://127.0.0.1:${s3Port}/${bucketName}`;
  await waitForHttp("S3 (VersityGW)", async () => {
    const res = await awsSignedFetch({ method: "HEAD", url: bucketUrl, service: "s3" });
    if (res.status === 200) return true;
    if (res.status === 404) {
      const createRes = await awsSignedFetch({ method: "PUT", url: bucketUrl, service: "s3" });
      return createRes.status === 200 || createRes.status === 409;
    }
    return false;
  });
}

async function ensureDynamoDbTable() {
  const ddbUrl = `http://127.0.0.1:${ddbPort}/`;
  await waitForHttp("DynamoDB Local", async () => {
    const descRes = await awsSignedFetch({
      method: "POST",
      url: ddbUrl,
      service: "dynamodb",
      headers: {
        "content-type": "application/x-amz-json-1.0",
        "x-amz-target": "DynamoDB_20120810.DescribeTable",
      },
      body: JSON.stringify({ TableName: tableName }),
    });
    if (descRes.status === 200) return true;

    const createRes = await awsSignedFetch({
      method: "POST",
      url: ddbUrl,
      service: "dynamodb",
      headers: {
        "content-type": "application/x-amz-json-1.0",
        "x-amz-target": "DynamoDB_20120810.CreateTable",
      },
      body: JSON.stringify({
        TableName: tableName,
        AttributeDefinitions: [{ AttributeName: "pk", AttributeType: "S" }],
        KeySchema: [{ AttributeName: "pk", KeyType: "HASH" }],
        BillingMode: "PAY_PER_REQUEST",
      }),
    });
    if (createRes.status === 200) return true;
    if (createRes.status === 400) {
      const errBody = await createRes.text();
      if (errBody.includes("ResourceInUseException")) {
        const recheck = await awsSignedFetch({
          method: "POST",
          url: ddbUrl,
          service: "dynamodb",
          headers: {
            "content-type": "application/x-amz-json-1.0",
            "x-amz-target": "DynamoDB_20120810.DescribeTable",
          },
          body: JSON.stringify({ TableName: tableName }),
        });
        return recheck.status === 200;
      }
    }
    return false;
  });
}

async function waitForServices() {
  await waitForHttp("Restate SDK services", async () => {
    return await new Promise<boolean>((resolve) => {
      const socket = createConnection({ host: "127.0.0.1", port: servicesPort });
      socket.setTimeout(1000);
      socket.once("connect", () => {
        socket.destroy();
        resolve(true);
      });
      socket.once("timeout", () => {
        socket.destroy();
        resolve(false);
      });
      socket.once("error", () => {
        socket.destroy();
        resolve(false);
      });
    });
  });
}

async function waitForStorageProxy() {
  await waitForHttp("Storage Chaos Proxy", async () => {
    const res = await fetch(`http://127.0.0.1:${faultProxyPort}/health`, {
      signal: AbortSignal.timeout(2000),
    });
    if (res.status !== 200) return false;
    await fetch(`http://127.0.0.1:${faultProxyPort}/rules`, {
      method: "DELETE",
      signal: AbortSignal.timeout(2000),
    });
    return true;
  });
}

async function waitForWitness() {
  await waitForHttp("External Witness", async () => {
    const res = await fetch(`http://127.0.0.1:${witnessPort}/health`, {
      signal: AbortSignal.timeout(2000),
    });
    return res.status === 200;
  });
}

async function ensureGcsBucket() {
  const baseUrl = `http://127.0.0.1:${gcsPort}`;
  await waitForHttp("GCS emulator bucket", async () => {
    const check = await fetch(`${baseUrl}/storage/v1/b/${encodeURIComponent(gcsBucketName)}`, {
      signal: AbortSignal.timeout(2000),
    });
    if (check.status === 200) return true;
    const create = await fetch(`${baseUrl}/storage/v1/b?project=jepsen-local`, {
      method: "POST",
      headers: { "content-type": "application/json" },
      body: JSON.stringify({ name: gcsBucketName }),
      signal: AbortSignal.timeout(2000),
    });
    return create.status === 200 || create.status === 409;
  });
}

function azureSharedKeyAuth(opts: {
  method: string;
  resourcePath: string;
  queryParams: Record<string, string>;
  xMsDate: string;
  xMsVersion: string;
}): string {
  const canonicalHeaders = `x-ms-date:${opts.xMsDate}\nx-ms-version:${opts.xMsVersion}\n`;
  const canonicalQuery = Object.keys(opts.queryParams)
    .sort()
    .map((k) => `\n${k.toLowerCase()}:${opts.queryParams[k]}`)
    .join("");
  const canonicalResource = `/${azureAccountName}${opts.resourcePath}${canonicalQuery}`;
  const stringToSign = [
    opts.method,
    "", // Content-Encoding
    "", // Content-Language
    "", // Content-Length (empty for 0)
    "", // Content-MD5
    "", // Content-Type
    "", // Date
    "", // If-Modified-Since
    "", // If-Match
    "", // If-None-Match
    "", // If-Unmodified-Since
    "", // Range
    `${canonicalHeaders}${canonicalResource}`,
  ].join("\n");
  const sig = createHmac("sha256", Buffer.from(azureAccountKey, "base64"))
    .update(stringToSign, "utf8")
    .digest("base64");
  return `SharedKey ${azureAccountName}:${sig}`;
}

async function ensureAzureContainer() {
  const baseUrl = `http://127.0.0.1:${azurePort}/${azureAccountName}`;
  await waitForHttp("Azurite Blob container", async () => {
    const xMsDate = new Date().toUTCString();
    const xMsVersion = "2023-11-03";
    const auth = azureSharedKeyAuth({
      method: "PUT",
      resourcePath: `/${azureAccountName}/${azureContainerName}`,
      queryParams: { restype: "container" },
      xMsDate,
      xMsVersion,
    });
    const res = await fetch(`${baseUrl}/${encodeURIComponent(azureContainerName)}?restype=container`, {
      method: "PUT",
      headers: {
        "x-ms-date": xMsDate,
        "x-ms-version": xMsVersion,
        authorization: auth,
      },
      signal: AbortSignal.timeout(2000),
    });
    return res.status === 201 || res.status === 409;
  });
}

function ensureFaultPlaneImages() {
  const netAgentDir = join(repoRoot, "local", "fault-plane", "net-agent");
  const diskFaultDir = join(repoRoot, "local", "fault-plane", "disk-fault-fs");

  // Always invoke docker build so source updates are never masked by stale tags;
  // Docker layer caching keeps no-op rebuilds sub-second.
  execFileSync("docker", ["build", "-q", "-t", netAgentImage, netAgentDir], {
    cwd: repoRoot,
    stdio: ["ignore", "ignore", "inherit"],
  });
  if (enableDiskFault) {
    execFileSync("docker", ["build", "-q", "-t", diskFaultImage, diskFaultDir], {
      cwd: repoRoot,
      stdio: ["ignore", "ignore", "inherit"],
    });
    runDocker(["volume", "create", "--label", `restate.jepsen.cluster=${clusterId}`, faultToolsVolume]);
    runDocker(["run", "--rm", "-v", `${faultToolsVolume}:/target`, diskFaultImage]);
  }
}

function buildManifest(): TopologyManifest {
  const zones = ["az-a", "az-b", "az-c"];
  const zoneCidrs: Record<string, string> = {
    "az-a": `${meshPrefix}.1.0/24`,
    "az-b": `${meshPrefix}.2.0/24`,
    "az-c": `${meshPrefix}.3.0/24`,
  };
  const nodes: NodeSpec[] = [];
  for (let i = 1; i <= nodeCount; i++) {
    const azOctet = ((i - 1) % zones.length) + 1;
    const zone = zones[(i - 1) % zones.length];
    const hostOctet = 10 + i;
    const meshIp = `${meshPrefix}.${azOctet}.${hostOctet}`;
    const ingressPort = ingressPortBase + i;
    const adminPort = adminPortBase + i;
    nodes.push({
      id: `n${i}`,
      node_id: i,
      zone,
      zone_cidr: zoneCidrs[zone],
      roles: ["restate"],
      container_name: `${clusterId}-n${i}`,
      net_agent_container: `${clusterId}-n${i}-net`,
      mesh_ip: meshIp,
      internal_addr: `http://${meshIp}:5122`,
      ingress_url: `http://127.0.0.1:${ingressPort}`,
      admin_url: `http://127.0.0.1:${adminPort}`,
      ingress_port: ingressPort,
      admin_port: adminPort,
    });
  }

  return {
    version: 1,
    provider: "local-docker",
    cluster_id: clusterId,
    networks: {
      mesh: meshNetwork,
      mgmt: mgmtNetwork,
    },
    service_url: `http://${meshPrefix}.0.12:9080`,
    nodes,
    backends: {
      s3: {
        bucket: bucketName,
        endpoint: `http://${meshPrefix}.0.20:7070`,
        direct_endpoint: `http://127.0.0.1:${s3Port}`,
        region,
        allow_http: true,
        access_key_id: accessKeyId,
        secret_access_key: secretAccessKey,
      },
      dynamodb: {
        table: tableName,
        endpoint: `http://${meshPrefix}.0.20:8000`,
        direct_endpoint: `http://127.0.0.1:${ddbPort}`,
        region,
        access_key_id: accessKeyId,
        secret_access_key: secretAccessKey,
      },
      gcs: {
        bucket: gcsBucketName,
        endpoint: `http://${meshPrefix}.0.20:4443`,
        direct_endpoint: `http://127.0.0.1:${gcsPort}`,
        skip_signature: true,
      },
      azure: {
        container: azureContainerName,
        endpoint: `http://${meshPrefix}.0.20:10000/${azureAccountName}`,
        direct_endpoint: `http://127.0.0.1:${azurePort}/${azureAccountName}`,
        account_name: azureAccountName,
        account_key: azureAccountKey,
      },
    },
    fault_plane: {
      storage_proxy_url: `http://127.0.0.1:${faultProxyPort}`,
      storage_proxy_ip: `${meshPrefix}.0.20`,
      witness_url: `http://127.0.0.1:${witnessPort}`,
      services_container: `${clusterId}-services`,
      net_agent_image: netAgentImage,
      disk_fault_tools_volume: faultToolsVolume,
      disk_fault_enabled: enableDiskFault,
      zones: zoneCidrs,
    },
  };
}

function removeRestateContainers() {
  for (const role of ["net-agent", "restate-node"]) {
    const existing = runDocker(
      [
        "ps", "-a",
        "--filter", `label=restate.jepsen.cluster=${clusterId}`,
        "--filter", `label=restate.jepsen.role=${role}`,
        "--format", "{{.Names}}",
      ],
      true,
    )
      .split("\n")
      .map((s) => s.trim())
      .filter(Boolean);
    if (existing.length > 0) {
      runDocker(["rm", "-f", ...existing], true);
    }
  }
  const vols = runDocker(
    [
      "volume", "ls",
      "--filter", `label=restate.jepsen.cluster=${clusterId}`,
      "--filter", "label=restate.jepsen.role=restate-data",
      "--format", "{{.Name}}",
    ],
    true,
  )
    .split("\n")
    .map((s) => s.trim())
    .filter(Boolean);
  if (vols.length > 0) {
    runDocker(["volume", "rm", "-f", ...vols], true);
  }
}

function sourceDigest(filePath: string, includeInode = false): string {
  if (!existsSync(filePath)) return "missing";
  const digest = createHash("sha256").update(readFileSync(filePath)).digest("hex").slice(0, 16);
  return includeInode ? `${digest}-${statSync(filePath).ino}` : digest;
}

function composeEnv(): NodeJS.ProcessEnv {
  return {
    ...process.env,
    JEPSEN_MESH_PREFIX: meshPrefix,
    // Include inode for services.js because `npm run bundle` removes & recreates services/dist/.
    JEPSEN_SERVICES_HASH: sourceDigest(join(repoRoot, "services", "dist", "services.js"), true),
    JEPSEN_STORAGE_PROXY_HASH: sourceDigest(join(repoRoot, "local", "fault-plane", "storage-proxy", "server.mts")),
    JEPSEN_GCS_EMULATOR_HASH: sourceDigest(join(repoRoot, "local", "fault-plane", "gcs-emulator", "server.mts")),
    JEPSEN_WITNESS_HASH: sourceDigest(join(repoRoot, "local", "fault-plane", "witness", "server.mts")),
  };
}

async function up() {
  enableDiskFault = detectDaemonFuse();
  ensureServicesBundle();
  ensureFaultPlaneImages();
  execFileSync("docker", ["compose", "-p", clusterId, "-f", composeFile, "up", "-d"], {
    cwd: repoRoot,
    env: composeEnv(),
    stdio: "inherit",
  });
  // Ensure the mgmt network exists even though compose only attaches services to mesh.
  runDocker(["network", "inspect", mgmtNetwork], true) ||
    runDocker(["network", "create", mgmtNetwork]);

  await Promise.all([
    ensureS3Bucket(),
    ensureDynamoDbTable(),
    ensureGcsBucket(),
    ensureAzureContainer(),
    waitForStorageProxy(),
    waitForWitness(),
    waitForServices(),
  ]);

  const manifest = buildManifest();
  mkdirSync(dirname(manifestPath), { recursive: true });
  writeFileSync(manifestPath, `${JSON.stringify(manifest, null, 2)}\n`, { mode: 0o600 });
  chmodSync(manifestPath, 0o600);
  console.log(`Local cluster ready (disk-fault=${enableDiskFault}). Manifest written to ${manifestPath}`);
}

async function reset() {
  removeRestateContainers();
  if (!existsSync(manifestPath)) {
    await up();
    return;
  }
  await Promise.all([
    ensureS3Bucket(),
    ensureDynamoDbTable(),
    ensureGcsBucket(),
    ensureAzureContainer(),
    waitForStorageProxy(),
    waitForWitness(),
    waitForServices(),
  ]);
  console.log("Local Restate nodes reset; backing stores, chaos proxy, and SDK services kept warm.");
}

function collect(outDir: string) {
  mkdirSync(outDir, { recursive: true });
  const manifest = existsSync(manifestPath)
    ? (JSON.parse(readFileSync(manifestPath, "utf8")) as TopologyManifest)
    : buildManifest();
  const containers = [
    ...manifest.nodes.map((n) => n.container_name),
    `${clusterId}-services`,
    `${clusterId}-witness`,
    `${clusterId}-storage-proxy`,
    `${clusterId}-s3`,
    `${clusterId}-dynamodb`,
    `${clusterId}-gcs`,
    `${clusterId}-azurite`,
  ];
  for (const name of containers) {
    const logs = runDocker(["logs", "--timestamps", name], true);
    if (logs) {
      writeFileSync(join(outDir, `${name}.log`), logs);
    }
  }
  console.log(`Collected container logs into ${outDir}`);
}

function down() {
  removeRestateContainers();
  execFileSync("docker", ["compose", "-p", clusterId, "-f", composeFile, "down", "-v", "--remove-orphans"], {
    cwd: repoRoot,
    env: composeEnv(),
    stdio: "inherit",
  });
  runDocker(["network", "rm", mgmtNetwork], true);
  runDocker(["volume", "rm", "-f", faultToolsVolume], true);
  rmSync(manifestPath, { force: true });
  console.log("Local cluster torn down.");
}

const [cmd, ...rest] = process.argv.slice(2);
switch (cmd) {
  case "up":
    await up();
    break;
  case "reset":
    await reset();
    break;
  case "collect":
    collect(rest[0] ?? join(repoRoot, "store", "local-logs"));
    break;
  case "down":
    down();
    break;
  default:
    console.error("Usage: node --experimental-strip-types scripts/local-cluster.mts <up|reset|collect [dir]|down>");
    process.exit(2);
}
