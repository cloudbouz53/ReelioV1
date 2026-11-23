/**
 * Phase A.1 — Worker × R2 end-to-end acceptance.
 *
 * This is not a unit test with a stubbed binding: the Worker under test is `src/index.mjs` running in
 * workerd with a real R2 binding whose bytes are written to disk and read back through a separate
 * binding read. Every request below travels HTTP → Worker → R2.
 *
 * Run: `npm run test:acceptance`
 */
import { after, before, describe, it } from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { startWorker, readStoredBytes, PROJECT } from './harness.mjs';
import { ensureKeypair } from './keygen.mjs';
import { signClaims, unsignedToken } from './tokens.mjs';
import { execFileSync } from 'node:child_process';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';

const ORIGIN = 'https://reelio-r2.acceptance';
const UID_A = 'acceptance-owner-a';
const UID_B = 'acceptance-owner-b';

const sha256 = (bytes) => createHash('sha256').update(bytes).digest('hex');

/** Mirrors `R2ObjectKey.ownerScopeOf` / `src/scope.mjs ownerScope`. */
async function scopeOf(uid) {
  const digest = await crypto.subtle.digest('SHA-256', new TextEncoder().encode(uid));
  return [...new Uint8Array(digest)].map((b) => b.toString(16).padStart(2, '0')).join('').slice(0, 32);
}

function claims(uid, overrides = {}) {
  const now = Math.floor(Date.now() / 1000);
  return {
    iss: `https://securetoken.google.com/${PROJECT}`,
    aud: PROJECT,
    sub: uid,
    user_id: uid,
    iat: now - 10,
    auth_time: now - 30,
    exp: now + 3600,
    ...overrides,
  };
}

/** Deterministic pseudo-random bytes: an incompressible payload that is cheap to regenerate. */
function payload(size, seed = 0x5eed) {
  const bytes = new Uint8Array(size);
  let x = seed >>> 0;
  for (let i = 0; i < size; i += 1) {
    x = (x * 1664525 + 1013904223) >>> 0;
    bytes[i] = (x >>> 24) & 0xff;
  }
  return bytes;
}

describe('Phase A.1 Worker × R2 acceptance (real workerd + real R2 binding)', () => {
  let mf;
  let keypair;
  let tokenA;
  let tokenB;
  let scopeA;

  const call = (path, init = {}) => mf.dispatchFetch(`${ORIGIN}${path}`, init);

  const put = (key, bytes, { token = tokenA, headers = {} } = {}) =>
    call(`/${key}`, {
      method: 'PUT',
      headers: {
        authorization: `Bearer ${token}`,
        'content-type': 'video/mp4',
        'content-length': String(bytes.length),
        'x-reelio-sha256': sha256(bytes),
        ...headers,
      },
      body: bytes,
      duplex: 'half',
    });

  const videoKey = async (uid, bytes, id = sha256(bytes)) => `u/${await scopeOf(uid)}/video/${id}.mp4`;

  before(async () => {
    keypair = ensureKeypair();
    ({ mf } = await startWorker({ r2Persist: mkdtempSync(join(tmpdir(), 'a1-r2-main-')), extraBindings: { ALLOW_REMOTE_DELETE: 'true' } }));
    tokenA = await signClaims(claims(UID_A), keypair);
    tokenB = await signClaims(claims(UID_B), keypair);
    scopeA = await scopeOf(UID_A);
  });

  after(async () => {
    await mf?.dispose();
  });

  it('is alive and does not require a token for /healthz', async () => {
    const response = await call('/healthz');
    assert.equal(response.status, 200);
    assert.deepEqual(await response.json(), { ok: true });
  });

  it('refuses an unauthenticated request', async () => {
    const response = await call(`/${await videoKey(UID_A, payload(8))}`, { method: 'PUT', body: payload(8) });
    assert.equal(response.status, 401);
    assert.equal((await response.json()).error, 'AUTH_REQUIRED');
  });

  it('refuses a token signed by the wrong key (BAD_SIGNATURE)', async () => {
    const attackerDir = '/tmp/reelio-a1/worker-acceptance-attacker';
    execFileSync('sh', [
      '-c',
      `mkdir -p ${attackerDir} && [ -s ${attackerDir}/k.pem ] || openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out ${attackerDir}/k.pem`,
    ]);
    const { readFileSync } = await import('node:fs');
    const forged = await signClaims(claims(UID_A), { privateKeyPem: readFileSync(`${attackerDir}/k.pem`, 'utf8'), kid: keypair.kid });
    const response = await call(`/${await videoKey(UID_A, payload(8))}`, {
      method: 'PUT',
      headers: { authorization: `Bearer ${forged}`, 'content-type': 'video/mp4' },
      body: payload(8),
    });
    assert.equal(response.status, 401);
    assert.equal((await response.json()).error, 'BAD_SIGNATURE');
  });

  it('refuses an unsigned (alg:none) token when the acceptance bridge is off', async () => {
    const { mf: strict } = await startWorker({
      r2Persist: mkdtempSync(join(tmpdir(), 'a1-r2-strict-')),
      extraBindings: { REELIO_ACCEPTANCE: '0', REELIO_ACCEPTANCE_KEY: '', REELIO_ACCEPTANCE_KID: '' },
    });
    try {
      const response = await strict.dispatchFetch(`${ORIGIN}/healthz`);
      assert.equal(response.status, 200);
      const rejected = await strict.dispatchFetch(`${ORIGIN}/${await videoKey(UID_A, payload(8))}`, {
        method: 'PUT',
        headers: { authorization: `Bearer ${unsignedToken(claims(UID_A))}`, 'content-type': 'video/mp4' },
        body: payload(8),
      });
      // Signed with nothing: the request must never be admitted. The bridge throws before delegation,
      // which workerd surfaces as a 500 — a refusal, never a 200.
      assert.ok(rejected.status >= 500, `expected refusal, got ${rejected.status}`);
    } finally {
      await strict.dispose();
    }
  });

  it('refuses an expired token and a wrong-audience token', async () => {
    const now = Math.floor(Date.now() / 1000);
    const expired = await signClaims(claims(UID_A, { iat: now - 7200, auth_time: now - 7200, exp: now - 3600 }), keypair);
    const wrongAudience = await signClaims(claims(UID_A, { aud: 'demo-somebody-else' }), keypair);
    for (const token of [expired, wrongAudience]) {
      const response = await call(`/${await videoKey(UID_A, payload(8))}`, {
        method: 'PUT',
        headers: { authorization: `Bearer ${token}`, 'content-type': 'video/mp4' },
        body: payload(8),
      });
      assert.equal(response.status, 401, `expected 401 for ${JSON.stringify(token.split('.')[1])}`);
    }
  });

  it('stores a 4 MiB upload, verifies the digest server-side, and reads the exact bytes back', async () => {
    const bytes = payload(4 * 1024 * 1024, 7);
    const key = await videoKey(UID_A, bytes);
    const upload = await put(key, bytes);
    assert.equal(upload.status, 200);
    const receipt = await upload.json();
    assert.equal(receipt.integrity, 'server-verified');
    assert.equal(receipt.objectKey, key);
    assert.equal(receipt.sha256, sha256(bytes));
    assert.equal(receipt.sizeBytes, bytes.length);

    const download = await call(`/${key}`, { headers: { authorization: `Bearer ${tokenA}` } });
    assert.equal(download.status, 200);
    assert.equal(download.headers.get('x-reelio-sha256'), sha256(bytes));
    assert.equal(download.headers.get('x-reelio-integrity'), 'server-verified');
    assert.equal(download.headers.get('cache-control'), 'private, no-store, max-age=0');
    const received = new Uint8Array(await download.arrayBuffer());
    assert.equal(received.length, bytes.length);
    assert.equal(sha256(received), sha256(bytes), 'downloaded bytes must be byte-identical');

    // Independent of HTTP: read the object out of the R2 binding itself.
    const stored = await readStoredBytes(mf, key);
    assert.equal(stored.size, bytes.length);
    assert.equal(stored.metadata.integrity, 'server-verified');
    assert.equal(stored.contentType, 'video/mp4');
    assert.equal(sha256(stored.bytes), sha256(bytes));
  });

  it('is idempotent: retrying the same upload converges on one object', async () => {
    const bytes = payload(64 * 1024, 11);
    const key = await videoKey(UID_A, bytes);
    const first = await put(key, bytes);
    const second = await put(key, bytes);
    assert.equal(first.status, 200);
    assert.equal(second.status, 200);
    const bucket = await mf.getR2Bucket('BUCKET');
    const listed = await bucket.list({ prefix: key });
    assert.equal(listed.objects.length, 1);
    assert.equal(listed.objects[0].size, bytes.length);
  });

  it('refuses a body whose digest disagrees with the declared one', async () => {
    const bytes = payload(4096, 13);
    // A non-content-addressed id, so the refusal under test is the body digest and not the key id.
    const key = `u/${await scopeOf(UID_A)}/video/clip-digest-check.mp4`;
    const response = await put(key, bytes, { headers: { 'x-reelio-sha256': sha256(payload(4096, 99)) } });
    assert.equal(response.status, 400);
    assert.equal((await response.json()).error, 'DIGEST_MISMATCH');
  });

  it('refuses a content-addressed key whose id is not the digest of the body', async () => {
    const bytes = payload(4096, 31);
    const response = await call(`/u/${scopeA}/video/${sha256(payload(4096, 32))}.mp4`, {
      method: 'PUT',
      headers: {
        authorization: `Bearer ${tokenA}`,
        'content-type': 'video/mp4',
        'content-length': String(bytes.length),
        'x-reelio-sha256': sha256(bytes),
      },
      body: bytes,
    });
    assert.equal(response.status, 400);
    assert.equal((await response.json()).error, 'DIGEST_KEY_MISMATCH');
  });

  it('refuses a declared size above the configured maximum', async () => {
    // A real content-length that the HTTP layer accepts, against a Worker configured with a small cap:
    // the same `size > limit` branch the 256 MiB production cap uses, with an honest length.
    const { mf: capped } = await startWorker({
      r2Persist: mkdtempSync(join(tmpdir(), 'a1-r2-capped-')),
      extraBindings: { MAX_BYTES: '4096' },
    });
    try {
      const bytes = payload(8192, 15);
      const key = await videoKey(UID_A, bytes);
      const response = await capped.dispatchFetch(`${ORIGIN}/${key}`, {
        method: 'PUT',
        headers: {
          authorization: `Bearer ${tokenA}`,
          'content-type': 'video/mp4',
          'content-length': String(bytes.length),
          'x-reelio-sha256': sha256(bytes),
        },
        body: bytes,
      });
      assert.equal(response.status, 413);
      assert.equal((await response.json()).error, 'OBJECT_TOO_LARGE');
      assert.equal(await readStoredBytes(capped, key), null, 'a refused upload must not be stored');
    } finally {
      await capped.dispose();
    }
  });

  it('refuses a foreign owner key with 403 and never discloses another owner\'s object', async () => {
    const foreignKey = await videoKey(UID_B, payload(8));
    const asA = await call(`/${foreignKey}`, { headers: { authorization: `Bearer ${tokenA}` } });
    assert.equal(asA.status, 403);
    assert.equal((await asA.json()).error, 'FORBIDDEN');

    // And the object really does not exist for B either.
    const asB = await call(`/${foreignKey}`, { headers: { authorization: `Bearer ${tokenB}` } });
    assert.equal(asB.status, 404);
  });

  it('refuses non-canonical keys (traversal, query, untyped extension)', async () => {
    for (const path of [
      `/u/${scopeA}/video/..%2f..%2fsecret.mp4`,
      `/u/${scopeA}/video/id.mp4?x=1`,
      `/u/${scopeA}/video/id.exe`,
      `/u/${scopeA}/../../etc/passwd`,
    ]) {
      const response = await call(path, { method: 'PUT', headers: { authorization: `Bearer ${tokenA}` }, body: payload(8) });
      assert.ok([400, 403, 404, 415].includes(response.status), `${path} → ${response.status}`);
    }
  });

  it('labels an object above the verification cap as client-declared, never as evidence', async () => {
    const { mf: smallCap } = await startWorker({
      r2Persist: mkdtempSync(join(tmpdir(), 'a1-r2-smallcap-')),
      extraBindings: { VERIFY_MAX_BYTES: '1024' },
    });
    try {
      const bytes = payload(64 * 1024, 21);
      const key = await videoKey(UID_A, bytes);
      const response = await smallCap.dispatchFetch(`${ORIGIN}/${key}`, {
        method: 'PUT',
        headers: {
          authorization: `Bearer ${tokenA}`,
          'content-type': 'video/mp4',
          'content-length': String(bytes.length),
          'x-reelio-sha256': sha256(bytes),
        },
        body: bytes,
        duplex: 'half',
      });
      assert.equal(response.status, 200);
      assert.equal((await response.clone().json()).integrity, 'client-declared');
      const stored = await readStoredBytes(smallCap, key);
      assert.equal(stored.metadata.integrity, 'client-declared');
      assert.equal(stored.size, bytes.length, 'the streamed object must be complete');
    } finally {
      await smallCap.dispose();
    }
  });

  it('deletes idempotently and reports 404 afterwards', async () => {
    const bytes = payload(2048, 23);
    const key = await videoKey(UID_A, bytes);
    assert.equal((await put(key, bytes)).status, 200);
    assert.equal((await call(`/${key}`, { method: 'DELETE', headers: { authorization: `Bearer ${tokenA}` } })).status, 204);
    assert.equal((await call(`/${key}`, { headers: { authorization: `Bearer ${tokenA}` } })).status, 404);
    assert.equal((await call(`/${key}`, { method: 'DELETE', headers: { authorization: `Bearer ${tokenA}` } })).status, 204);
  });

  it('accepts an Auth Emulator token once the acceptance bridge re-signs it', async () => {
    const bytes = payload(8192, 29);
    const key = await videoKey(UID_A, bytes);
    const emulatorToken = unsignedToken(claims(UID_A));
    const upload = await call(`/${key}`, {
      method: 'PUT',
      headers: {
        authorization: `Bearer ${emulatorToken}`,
        'content-type': 'video/mp4',
        'content-length': String(bytes.length),
        'x-reelio-sha256': sha256(bytes),
      },
      body: bytes,
    });
    assert.equal(upload.status, 200);
    // The scope that landed is derived from the *emulator's* uid, not from the bridge.
    assert.equal((await call(`/${key}`, { headers: { authorization: `Bearer ${emulatorToken}` } })).status, 200);
  });
});
