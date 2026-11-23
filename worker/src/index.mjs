/**
 * ReelioV1 R2 object service.
 *
 * Design decisions, all of them deliberate:
 *
 *  - **The Worker proxies the bytes.** It never mints a presigned URL. A presigned URL is a bearer
 *    capability that outlives the request that created it, gets logged and gets pasted into bug
 *    reports; proxying keeps the only credential (the R2 binding) inside the Worker and lets every
 *    single request be re-authorised against a freshly verified token.
 *  - **Ownership is recomputed, never trusted.** The path's scope must equal `ownerScope(uid)` for the
 *    uid in the verified token. There is no client-supplied owner field to spoof, and no "admin" path.
 *  - **Keys are typed.** The key names one of a closed set of object classes, and the request's MIME
 *    type must be legal for that class with the extension that class implies.
 *  - **Uploads are idempotent.** PUT to a deterministic key replaces the object; a retry of the same
 *    upload converges on the same bytes instead of creating a second copy. Content-addressed object ids
 *    (`<sha256>`) additionally force the client's declared digest to match the key it is writing.
 *  - **Integrity is verified where it can be paid for.** Below `VERIFY_MAX_BYTES` the Worker hashes
 *    the received bytes itself and refuses a mismatch, so the stored digest is server-verified. Above
 *    that cap the bytes are streamed straight to R2 (a Worker that buffered 256 MiB would be killed long
 *    before it finished) and the object is admitted with `integrity: client-declared` — a label that is
 *    stored as object metadata and echoed on every download. The two cases are never conflated: a
 *    client-declared digest is not evidence, and callers can tell which one they hold. Streaming
 *    SHA-256 over a 256 MiB upload was rejected: pure-JS hashing cannot finish inside a Worker's CPU
 *    budget, and Web Crypto has no incremental API. See README "Integrity boundary".
 *  - **No cross-owner leak on 404.** A missing object and another owner's object are indistinguishable
 *    to the caller: the ownership check runs first, so existence is never disclosed across owners.
 */

import { verifyIdToken } from './auth.mjs';
import { createCertResolver } from './keys.mjs';
import {
  CONTENT_ADDRESSED,
  KINDS,
  MAX_OBJECT_BYTES,
  extensionMatches,
  ownerScope,
  parseKey,
} from './scope.mjs';

const NO_STORE = 'private, no-store, max-age=0';

/** Bounded buffering cap for server-side digest verification. 8 MiB by default, env-overridable. */
export const DEFAULT_VERIFY_MAX_BYTES = 8 * 1024 * 1024;

export const INTEGRITY_VERIFIED = 'server-verified';
export const INTEGRITY_CLIENT = 'client-declared';

function toHex(buffer) {
  return [...new Uint8Array(buffer)].map((b) => b.toString(16).padStart(2, '0')).join('');
}

/**
 * Reads at most `cap` bytes from a stream.
 *
 * Returns `{bytes}` when the stream ended inside the cap (so the caller can hash the whole object and
 * still store it verbatim), or `{stream}` when it did not — a stream that first replays everything
 * already consumed and then continues with the untouched remainder. Peak memory is the cap plus one
 * chunk, which is what keeps a 256 MiB upload from being buffered in a Worker.
 */
async function readPrefix(body, cap) {
  const reader = body.getReader();
  const chunks = [];
  let total = 0;
  for (;;) {
    const { done, value } = await reader.read();
    if (done) return { bytes: concat(chunks, total) };
    total += value.byteLength;
    if (total > cap) {
      const replay = new ReadableStream({
        start(controller) {
          for (const chunk of chunks) controller.enqueue(chunk);
          controller.enqueue(value);
        },
        async pull(controller) {
          const next = await reader.read();
          if (next.done) controller.close();
          else controller.enqueue(next.value);
        },
        cancel(reason) {
          return reader.cancel(reason);
        },
      });
      return { stream: replay };
    }
    chunks.push(value);
  }
}

function concat(chunks, total) {
  if (chunks.length === 1) return chunks[0];
  const joined = new Uint8Array(total);
  let offset = 0;
  for (const chunk of chunks) {
    joined.set(chunk, offset);
    offset += chunk.byteLength;
  }
  return joined;
}

function json(body, status = 200, headers = {}) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': NO_STORE, ...headers },
  });
}

function fail(code, status) {
  return json({ error: code }, status);
}

function bearer(request) {
  const header = request.headers.get('authorization') ?? '';
  const match = /^Bearer ([^\s]+)$/.exec(header);
  return match ? match[1] : null;
}

async function authenticate(request, env, deps) {
  const token = bearer(request);
  if (!token) return { error: fail('AUTH_REQUIRED', 401) };
  try {
    const verify = deps.verifyToken ?? ((value) => verifyIdToken(value, {
      projectId: env.FIREBASE_PROJECT_ID,
      signerFor: deps.signerFor ?? createCertResolver(deps.fetchImpl ? { fetchImpl: deps.fetchImpl } : {}),
    }));
    const { uid } = await verify(token);
    return { uid };
  } catch (error) {
    // A verification failure is never a 500: it is the caller's problem and must not page anyone.
    return { error: fail(error?.code ?? 'INVALID_TOKEN', 401) };
  }
}

/**
 * @param {Request} request
 * @param {{BUCKET: object, FIREBASE_PROJECT_ID?: string, MAX_BYTES?: string}} env
 * @param {object} deps  test seams: `verifyToken`, `signerFor`, `fetchImpl`, `now`
 */
export async function handle(request, env, deps = {}) {
  const url = new URL(request.url);

  if (url.pathname === '/healthz') {
    if (request.method !== 'GET') return fail('METHOD_NOT_ALLOWED', 405);
    return json({ ok: true });
  }
  if (url.search.length > 0) return fail('QUERY_NOT_ALLOWED', 400);

  const key = parseKey(url.pathname.replace(/^\//, ''));
  if (!key) return fail('UNKNOWN_ROUTE', 404);

  const auth = await authenticate(request, env, deps);
  if (auth.error) return auth.error;

  const scope = await ownerScope(auth.uid);
  // Ownership first, so a foreign key is answered identically to a missing one.
  if (key.scope !== scope) return fail('FORBIDDEN', 403);

  const limit = Number(env.MAX_BYTES ?? MAX_OBJECT_BYTES);
  if (!Number.isSafeInteger(limit) || limit <= 0) return fail('MISCONFIGURED', 500);
  const verifyLimit = Number(env.VERIFY_MAX_BYTES ?? DEFAULT_VERIFY_MAX_BYTES);
  if (!Number.isSafeInteger(verifyLimit) || verifyLimit <= 0) return fail('MISCONFIGURED', 500);

  switch (request.method) {
    case 'PUT':
      return upload(request, env, key, {
        uid: auth.uid,
        scope,
        limit,
        verifyLimit,
        now: deps.now ?? Date.now,
        // The only Workers-runtime global this Worker needs. It is resolved like `verifyToken` so a
        // host that does not provide it (plain Node in the unit tests) can supply an equivalent.
        fixedLengthStream: deps.fixedLengthStream ?? ((length) => new globalThis.FixedLengthStream(length)),
      });
    case 'GET':
      return download(env, key);
    case 'DELETE':
      // Fail closed: remote object deletion is disabled unless the deployment explicitly enables it.
      // The reviewed candidate has no production purge caller, and historical clients are not
      // inventoried. An owner-authorised DELETE has no reference authority, so a historical binary
      // could destroy an object another reel or a recovery copy still references. Retention therefore
      // cannot be relied upon while that route is open. Enabling it requires the server-side
      // reference/retention design and atomic deletion fence (Phase I B7), not a flag flip alone.
      if (env.ALLOW_REMOTE_DELETE !== 'true') return fail('REMOTE_DELETE_DISABLED', 403);
      return remove(env, key);
    default:
      return fail('METHOD_NOT_ALLOWED', 405);
  }
}

async function upload(request, env, key, { scope, limit, verifyLimit, now, fixedLengthStream }) {
  const mime = (request.headers.get('content-type') ?? '').split(';')[0].trim().toLowerCase();
  const allowed = KINDS[key.kind].mimes;
  if (!(mime in allowed)) return fail('UNSUPPORTED_MIME', 415);
  if (!extensionMatches(key.kind, mime, key.extension)) return fail('MIME_KEY_MISMATCH', 400);

  const declared = request.headers.get('content-length');
  let size = null;
  if (declared !== null) {
    if (!/^\d{1,12}$/.test(declared)) return fail('BAD_LENGTH', 400);
    size = Number(declared);
    if (size <= 0) return fail('BAD_LENGTH', 400);
    if (size > limit) return fail('OBJECT_TOO_LARGE', 413);
  }

  const sha256 = (request.headers.get('x-reelio-sha256') ?? '').toLowerCase();
  if (!CONTENT_ADDRESSED.test(sha256)) return fail('DIGEST_REQUIRED', 400);
  // A content-addressed key states its own digest: a mismatch means the client is describing two
  // different objects, which is a bug or an attack, never something to store.
  if (CONTENT_ADDRESSED.test(key.id) && key.id !== sha256) return fail('DIGEST_KEY_MISMATCH', 400);

  if (!request.body) return fail('EMPTY_BODY', 400);

  // Verification must never depend on a client-supplied length: a client that omits or understates
  // content-length would otherwise skip the hash entirely. Read at most [verifyLimit] bytes, then
  // decide. If the body fits, the digest is computed from the exact bytes that will be stored. If it
  // does not, the already-read chunks are replayed ahead of the rest of the stream so the object is
  // still stored — labelled `client-declared`, never as evidence. Buffering is bounded by the cap.
  let payload = request.body;
  let integrity = INTEGRITY_CLIENT;
  const prefix = await readPrefix(request.body, verifyLimit);
  if (prefix.bytes) {
    const bytes = prefix.bytes;
    if (size !== null && bytes.length !== size) return fail('SIZE_MISMATCH', 400);
    if (bytes.length > limit) return fail('OBJECT_TOO_LARGE', 413);
    const actual = toHex(await crypto.subtle.digest('SHA-256', bytes));
    if (actual !== sha256) return fail('DIGEST_MISMATCH', 400);
    payload = bytes;
    integrity = INTEGRITY_VERIFIED;
  } else {
    // Above the verification cap the bytes are streamed, and R2 refuses a stream whose length it cannot
    // know — so the length the client declared is re-announced through FixedLengthStream. A client that
    // declares nothing cannot be streamed at all: buffering it to find out is the 256 MiB allocation
    // this cap exists to avoid, so it is refused instead of guessed.
    if (size === null) return fail('LENGTH_REQUIRED', 411);
    const fixed = fixedLengthStream(size);
    void prefix.stream.pipeTo(fixed.writable).catch(() => {});
    payload = fixed.readable;
  }

  const stored = await env.BUCKET.put(key.value, payload, {
    httpMetadata: { contentType: mime },
    customMetadata: { sha256, ownerScope: scope, integrity, uploadedAtMs: String(now()) },
  });
  // R2 reports the bytes it actually committed. A truncated, inflated or unannounced-length stream
  // lands here, and the object is removed: a partial object under a valid key is worse than none.
  if (stored?.size !== undefined) {
    if (stored.size <= 0) {
      await env.BUCKET.delete(key.value);
      return fail('EMPTY_BODY', 400);
    }
    if (size !== null && stored.size !== size) {
      await env.BUCKET.delete(key.value);
      return fail('SIZE_MISMATCH', 400);
    }
    if (stored.size > limit) {
      await env.BUCKET.delete(key.value);
      return fail('OBJECT_TOO_LARGE', 413);
    }
    size = stored.size;
  }
  return json({ objectKey: key.value, mime, sizeBytes: size, sha256, integrity, storedAtMs: now() });
}

async function download(env, key) {
  const object = await env.BUCKET.get(key.value);
  if (!object) return fail('NOT_FOUND', 404);
  const headers = new Headers({
    'content-type': object.httpMetadata?.contentType ?? 'application/octet-stream',
    'content-length': String(object.size),
    'cache-control': NO_STORE,
    etag: object.httpEtag ?? object.etag ?? '',
  });
  const sha256 = object.customMetadata?.sha256;
  // The digest travels back so the client can verify what it received before publishing it locally,
  // together with how the server came to trust it.
  if (typeof sha256 === 'string' && CONTENT_ADDRESSED.test(sha256)) headers.set('x-reelio-sha256', sha256);
  headers.set('x-reelio-integrity', object.customMetadata?.integrity === INTEGRITY_VERIFIED ? INTEGRITY_VERIFIED : INTEGRITY_CLIENT);
  return new Response(object.body, { status: 200, headers });
}

async function remove(env, key) {
  // Idempotent by contract: deleting a key that is already gone is a success, so a retried tombstone
  // sweep cannot fail forever.
  await env.BUCKET.delete(key.value);
  return new Response(null, { status: 204, headers: { 'cache-control': NO_STORE } });
}

export default {
  fetch: (request, env) => handle(request, env),
};
