#!/usr/bin/env node
/**
 * Local GCS XML (+ minimal JSON) API emulator for Restate Jepsen testing.
 *
 * Implements the exact GCS XML API contract used by Apache Arrow `object_store::gcp`
 * (used by Restate's metadata store and partition snapshots):
 *   - Strict atomic `x-goog-if-generation-match` conditional writes (`0` = create-only,
 *     `<gen>` = CAS update, returning HTTP 412 PreconditionFailed on mismatch)
 *   - Monotonic `x-goog-generation`, MD5 `ETag`, `Last-Modified`, and byte-range GET/HEAD
 *   - Multipart uploads (`POST ?uploads`, `PUT ?uploadId&partNumber`, `POST ?uploadId`, `DELETE ?uploadId`)
 *   - ListObjectsV2 (`GET /{bucket}?list-type=2&prefix=...&delimiter=...`)
 *   - Bucket create/check (`POST /storage/v1/b`, `GET /storage/v1/b/{bucket}`) and
 *     JSON object read (`GET /storage/v1/b/{bucket}/o/{key}[?alt=media]`)
 */

import { createHash, randomUUID } from "node:crypto";
import http from "node:http";

const PORT = Number(process.env.GCS_PORT ?? "4443");

interface StoredObject {
  key: string;
  body: Buffer;
  etag: string;
  generation: string;
  lastModified: string;
  contentType: string;
  extraHeaders: Record<string, string>;
}

interface MultipartUpload {
  bucket: string;
  key: string;
  contentType: string;
  extraHeaders: Record<string, string>;
  parts: Map<number, { body: Buffer; etag: string }>;
}

function extractPreservedHeaders(headers: http.IncomingHttpHeaders): Record<string, string> {
  const out: Record<string, string> = {};
  for (const [k, v] of Object.entries(headers)) {
    if (v === undefined) continue;
    const lk = k.toLowerCase();
    if (
      lk === "content-encoding" ||
      lk === "content-disposition" ||
      lk === "cache-control" ||
      lk.startsWith("x-goog-meta-")
    ) {
      out[lk] = Array.isArray(v) ? v.join(",") : v;
    }
  }
  return out;
}

const buckets = new Map<string, Map<string, StoredObject>>();
const multiparts = new Map<string, MultipartUpload>();
let nextGen = 1000n;

function xmlEscape(s: string): string {
  return s
    .replace(/&/g, "&amp;")
    .replace(/</g, "&lt;")
    .replace(/>/g, "&gt;")
    .replace(/"/g, "&quot;")
    .replace(/'/g, "&apos;");
}

function md5Etag(buf: Buffer): string {
  return `"${createHash("md5").update(buf).digest("hex")}"`;
}

function readBody(req: http.IncomingMessage): Promise<Buffer> {
  return new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    req.on("data", (c) => chunks.push(Buffer.from(c)));
    req.on("end", () => resolve(Buffer.concat(chunks)));
    req.on("error", reject);
  });
}

function sendXmlError(res: http.ServerResponse, status: number, code: string, message: string) {
  const xml = `<?xml version="1.0" encoding="UTF-8"?><Error><Code>${xmlEscape(code)}</Code><Message>${xmlEscape(message)}</Message></Error>`;
  res.writeHead(status, {
    "content-type": "application/xml",
    "content-length": Buffer.byteLength(xml),
  });
  res.end(xml);
}

function sendJson(res: http.ServerResponse, status: number, payload: unknown) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    "content-type": "application/json",
    "content-length": Buffer.byteLength(body),
  });
  res.end(body);
}

function splitBucketAndKey(rawPathname: string): { bucket: string; key: string } {
  const trimmed = rawPathname.replace(/^\/+/, "");
  const slash = trimmed.indexOf("/");
  if (slash === -1) {
    return { bucket: decodeURIComponent(trimmed), key: "" };
  }
  return {
    bucket: decodeURIComponent(trimmed.slice(0, slash)),
    key: decodeURIComponent(trimmed.slice(slash + 1)),
  };
}

function handleListV2(
  res: http.ServerResponse,
  bucketName: string,
  bucket: Map<string, StoredObject>,
  params: URLSearchParams,
) {
  const prefix = params.get("prefix") ?? "";
  const delimiter = params.get("delimiter") ?? "";
  const startAfter = params.get("start-after") ?? params.get("continuation-token") ?? "";
  const maxKeys = Math.max(1, Number(params.get("max-keys") ?? "1000"));

  const allKeys = Array.from(bucket.keys())
    .filter((k) => k.startsWith(prefix) && (!startAfter || k > startAfter))
    .sort();

  const contents: StoredObject[] = [];
  const commonPrefixes = new Set<string>();

  for (const k of allKeys) {
    if (delimiter) {
      const rest = k.slice(prefix.length);
      const idx = rest.indexOf(delimiter);
      if (idx !== -1) {
        commonPrefixes.add(prefix + rest.slice(0, idx + delimiter.length));
        continue;
      }
    }
    const obj = bucket.get(k);
    if (obj) contents.push(obj);
  }

  const sliced = contents.slice(0, maxKeys);
  const isTruncated = contents.length > maxKeys;
  const nextToken = isTruncated ? sliced[sliced.length - 1].key : "";

  const contentsXml = sliced
    .map(
      (o) =>
        `<Contents>` +
        `<Key>${xmlEscape(o.key)}</Key>` +
        `<Generation>${o.generation}</Generation>` +
        `<LastModified>${new Date(o.lastModified).toISOString()}</LastModified>` +
        `<ETag>${xmlEscape(o.etag)}</ETag>` +
        `<Size>${o.body.length}</Size>` +
        `</Contents>`,
    )
    .join("");

  const prefixesXml = Array.from(commonPrefixes)
    .sort()
    .map((p) => `<CommonPrefixes><Prefix>${xmlEscape(p)}</Prefix></CommonPrefixes>`)
    .join("");

  const xml =
    `<?xml version="1.0" encoding="UTF-8"?>` +
    `<ListBucketResult xmlns="http://doc.s3.amazonaws.com/2006-03-01">` +
    `<Name>${xmlEscape(bucketName)}</Name>` +
    `<Prefix>${xmlEscape(prefix)}</Prefix>` +
    `<KeyCount>${sliced.length}</KeyCount>` +
    `<MaxKeys>${maxKeys}</MaxKeys>` +
    `<IsTruncated>${isTruncated}</IsTruncated>` +
    (nextToken ? `<NextContinuationToken>${xmlEscape(nextToken)}</NextContinuationToken>` : "") +
    contentsXml +
    prefixesXml +
    `</ListBucketResult>`;

  res.writeHead(200, {
    "content-type": "application/xml",
    "content-length": Buffer.byteLength(xml),
  });
  res.end(xml);
}

const server = http.createServer(async (req, res) => {
  try {
    const method = (req.method ?? "GET").toUpperCase();
    const rawUrl = req.url ?? "/";
    const qIdx = rawUrl.indexOf("?");
    const rawPathname = qIdx === -1 ? rawUrl : rawUrl.slice(0, qIdx);
    const params = new URLSearchParams(qIdx === -1 ? "" : rawUrl.slice(qIdx + 1));

    if (method === "GET" && rawPathname === "/health") {
      return sendJson(res, 200, { ok: true, buckets: Array.from(buckets.keys()) });
    }

    // Minimal JSON API endpoints for bucket setup and direct object verification.
    if (rawPathname === "/storage/v1/b" && method === "POST") {
      const body = await readBody(req);
      const parsed = JSON.parse(body.toString("utf8") || "{}") as { name?: string };
      const name = parsed.name ?? "";
      if (!name) return sendJson(res, 400, { error: { code: 400, message: "missing bucket name" } });
      if (buckets.has(name)) return sendJson(res, 409, { error: { code: 409, message: "bucket exists" } });
      buckets.set(name, new Map());
      return sendJson(res, 200, { kind: "storage#bucket", id: name, name });
    }

    const jsonBucketMatch = rawPathname.match(/^\/storage\/v1\/b\/([^/]+)$/);
    if (jsonBucketMatch && method === "GET") {
      const name = decodeURIComponent(jsonBucketMatch[1]);
      if (!buckets.has(name)) return sendJson(res, 404, { error: { code: 404, message: "not found" } });
      return sendJson(res, 200, { kind: "storage#bucket", id: name, name });
    }

    const jsonObjMatch = rawPathname.match(/^\/storage\/v1\/b\/([^/]+)\/o\/(.+)$/);
    if (jsonObjMatch && method === "GET") {
      const bName = decodeURIComponent(jsonObjMatch[1]);
      const objKey = decodeURIComponent(jsonObjMatch[2]);
      const bucket = buckets.get(bName);
      const obj = bucket?.get(objKey);
      if (!obj) return sendJson(res, 404, { error: { code: 404, message: "not found" } });
      if (params.get("alt") === "media") {
        res.writeHead(200, {
          "content-type": obj.contentType,
          "content-length": obj.body.length,
          etag: obj.etag,
          "x-goog-generation": obj.generation,
        });
        res.end(obj.body);
        return;
      }
      return sendJson(res, 200, {
        kind: "storage#object",
        bucket: bName,
        name: obj.key,
        generation: obj.generation,
        size: String(obj.body.length),
        etag: obj.etag,
      });
    }

    // GCS XML API: /{bucket} or /{bucket}/{key}
    const { bucket: bucketName, key } = splitBucketAndKey(rawPathname);
    if (!bucketName) {
      return sendXmlError(res, 400, "InvalidBucketName", "Bucket name required");
    }

    if (!key) {
      if (method === "PUT") {
        if (!buckets.has(bucketName)) buckets.set(bucketName, new Map());
        res.writeHead(200);
        res.end();
        return;
      }
      const bucket = buckets.get(bucketName);
      if (!bucket) return sendXmlError(res, 404, "NoSuchBucket", `Bucket ${bucketName} not found`);
      if (method === "GET") {
        return handleListV2(res, bucketName, bucket, params);
      }
      if (method === "HEAD") {
        res.writeHead(200);
        res.end();
        return;
      }
      return sendXmlError(res, 405, "MethodNotAllowed", `Unsupported bucket method ${method}`);
    }

    const bucket = buckets.get(bucketName);
    if (!bucket) {
      return sendXmlError(res, 404, "NoSuchBucket", `Bucket ${bucketName} not found`);
    }

    // Multipart upload initiate: POST /{bucket}/{key}?uploads
    if (method === "POST" && params.has("uploads")) {
      await readBody(req);
      const uploadId = randomUUID();
      multiparts.set(uploadId, {
        bucket: bucketName,
        key,
        contentType: String(req.headers["content-type"] ?? "application/octet-stream"),
        extraHeaders: extractPreservedHeaders(req.headers),
        parts: new Map(),
      });
      const xml =
        `<?xml version="1.0" encoding="UTF-8"?>` +
        `<InitiateMultipartUploadResult>` +
        `<Bucket>${xmlEscape(bucketName)}</Bucket>` +
        `<Key>${xmlEscape(key)}</Key>` +
        `<UploadId>${xmlEscape(uploadId)}</UploadId>` +
        `</InitiateMultipartUploadResult>`;
      res.writeHead(200, { "content-type": "application/xml", "content-length": Buffer.byteLength(xml) });
      res.end(xml);
      return;
    }

    // Multipart upload complete: POST /{bucket}/{key}?uploadId=...
    if (method === "POST" && params.has("uploadId")) {
      const uploadId = params.get("uploadId")!;
      await readBody(req);
      const mp = multiparts.get(uploadId);
      if (!mp) return sendXmlError(res, 404, "NoSuchUpload", "Multipart upload not found");
      const sortedParts = Array.from(mp.parts.entries())
        .sort(([a], [b]) => a - b)
        .map(([, p]) => p.body);
      const fullBody = Buffer.concat(sortedParts);
      const generation = String(++nextGen);
      const etag = md5Etag(fullBody);
      const lastModified = new Date().toUTCString();
      bucket.set(key, {
        key,
        body: fullBody,
        etag,
        generation,
        lastModified,
        contentType: mp.contentType,
        extraHeaders: mp.extraHeaders,
      });
      multiparts.delete(uploadId);
      const xml =
        `<?xml version="1.0" encoding="UTF-8"?>` +
        `<CompleteMultipartUploadResult>` +
        `<Bucket>${xmlEscape(bucketName)}</Bucket>` +
        `<Key>${xmlEscape(key)}</Key>` +
        `<ETag>${xmlEscape(etag)}</ETag>` +
        `</CompleteMultipartUploadResult>`;
      res.writeHead(200, {
        "content-type": "application/xml",
        "content-length": Buffer.byteLength(xml),
        etag,
        "x-goog-generation": generation,
      });
      res.end(xml);
      return;
    }

    // Multipart part upload: PUT /{bucket}/{key}?partNumber=...&uploadId=...
    if (method === "PUT" && params.has("uploadId") && params.has("partNumber")) {
      const uploadId = params.get("uploadId")!;
      const partNumber = Number(params.get("partNumber")!);
      const mp = multiparts.get(uploadId);
      if (!mp) return sendXmlError(res, 404, "NoSuchUpload", "Multipart upload not found");
      const body = await readBody(req);
      const etag = md5Etag(body);
      mp.parts.set(partNumber, { body, etag });
      res.writeHead(200, { etag, "content-length": 0 });
      res.end();
      return;
    }

    // Multipart abort: DELETE /{bucket}/{key}?uploadId=...
    if (method === "DELETE" && params.has("uploadId")) {
      multiparts.delete(params.get("uploadId")!);
      res.writeHead(204);
      res.end();
      return;
    }

    // Object PUT (including x-goog-if-generation-match CAS and x-goog-copy-source)
    if (method === "PUT") {
      const body = await readBody(req);
      const ifGenMatch = req.headers["x-goog-if-generation-match"];
      const existing = bucket.get(key);
      if (ifGenMatch !== undefined) {
        const expected = String(Array.isArray(ifGenMatch) ? ifGenMatch[0] : ifGenMatch).trim();
        const current = existing ? existing.generation : "0";
        if (expected !== current) {
          return sendXmlError(
            res,
            412,
            "PreconditionFailed",
            `x-goog-if-generation-match ${expected} did not match current generation ${current}`,
          );
        }
      }

      let finalBody = body;
      const copySource = req.headers["x-goog-copy-source"];
      if (copySource) {
        const src = String(Array.isArray(copySource) ? copySource[0] : copySource);
        const { bucket: srcBucketName, key: srcKey } = splitBucketAndKey(src);
        const srcObj = buckets.get(srcBucketName)?.get(srcKey);
        if (!srcObj) return sendXmlError(res, 404, "NoSuchKey", "Copy source not found");
        finalBody = Buffer.from(srcObj.body);
      }

      const generation = String(++nextGen);
      const etag = md5Etag(finalBody);
      const lastModified = new Date().toUTCString();
      const contentType = String(req.headers["content-type"] ?? "application/octet-stream");
      const extraHeaders = extractPreservedHeaders(req.headers);
      bucket.set(key, {
        key,
        body: finalBody,
        etag,
        generation,
        lastModified,
        contentType,
        extraHeaders,
      });
      res.writeHead(200, {
        etag,
        "x-goog-generation": generation,
        "last-modified": lastModified,
        "content-length": 0,
      });
      res.end();
      return;
    }

    // Object GET / HEAD
    if (method === "GET" || method === "HEAD") {
      const obj = bucket.get(key);
      if (!obj) {
        return sendXmlError(res, 404, "NoSuchKey", `Object ${key} not found`);
      }

      const rangeHeader = req.headers["range"];
      if (method === "GET" && rangeHeader) {
        const m = String(rangeHeader).match(/^bytes=(\d+)-(\d*)$/);
        if (m) {
          const start = Number(m[1]);
          const end = m[2] ? Math.min(Number(m[2]), obj.body.length - 1) : obj.body.length - 1;
          if (start >= obj.body.length || start > end) {
            return sendXmlError(res, 416, "InvalidRange", "Requested range not satisfiable");
          }
          const slice = obj.body.subarray(start, end + 1);
          res.writeHead(206, {
            ...obj.extraHeaders,
            "content-type": obj.contentType,
            "content-length": slice.length,
            "content-range": `bytes ${start}-${end}/${obj.body.length}`,
            etag: obj.etag,
            "x-goog-generation": obj.generation,
            "last-modified": obj.lastModified,
          });
          res.end(slice);
          return;
        }
      }

      res.writeHead(200, {
        ...obj.extraHeaders,
        "content-type": obj.contentType,
        "content-length": obj.body.length,
        etag: obj.etag,
        "x-goog-generation": obj.generation,
        "last-modified": obj.lastModified,
      });
      res.end(method === "HEAD" ? undefined : obj.body);
      return;
    }

    // Object DELETE
    if (method === "DELETE") {
      if (!bucket.has(key)) {
        return sendXmlError(res, 404, "NoSuchKey", `Object ${key} not found`);
      }
      bucket.delete(key);
      res.writeHead(204);
      res.end();
      return;
    }

    return sendXmlError(res, 405, "MethodNotAllowed", `Unsupported method ${method}`);
  } catch (err) {
    return sendXmlError(res, 500, "InternalError", err instanceof Error ? err.message : String(err));
  }
});

server.listen(PORT, "0.0.0.0", () => {
  console.log(`GCS XML+JSON emulator listening on 0.0.0.0:${PORT}`);
});
