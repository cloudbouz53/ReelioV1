import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

import { handle } from '../src/index.mjs';
import { ownerScope } from '../src/scope.mjs';

const UID = 'uid-alice';
const OTHER = 'uid-mallory';
const digest = (value) => createHash('sha256').update(value).digest('hex');

/** Minimal stand-in for an R2 bucket binding: only the three members the Worker uses. */
function fakeBucket() {
  const objects = new Map();
  return {
    objects,
    async put(key, body, options) {
      const bytes = new Uint8Array(await new Response(body).arrayBuffer());
      objects.set(key, { bytes, ...options });
      return { size: bytes.length, key };
    },
    async get(key) {
      const stored = objects.get(key);
      if (!stored) return null;
      return {
        size: stored.bytes.length,
        httpMetadata: stored.httpMetadata,
        customMetadata: stored.customMetadata,
        body: new Response(stored.bytes).body,
        httpEtag: `"etag-${key}"`,
      };
    },
    async delete(key) {
      objects.delete(key);
    },
  };
}

/**
 * A fixture binds one fake bucket + one fake token verifier, so each test gets a private world and can
 * only exercise the Worker's real decision surfaces (auth, ownership, validation, storage).
 */
async function fixture() {
  const bucket = fakeBucket();
  const env = { BUCKET: bucket, FIREBASE_PROJECT_ID: 'reelio-test' };
  const deps = {
    verifyToken: async (token) => {
      if (token === 'token-alice') return { uid: UID };
      if (token === 'token-mallory') return { uid: OTHER };
      throw Object.assign(new Error('bad signature'), { code: 'BAD_SIGNATURE' });
    },
  };

  const send = (path, { method = 'GET', token = 'token-alice', body, headers = {} } = {}, overrideEnv = env) =>
    handle(
      new Request(`https://r2.reelio.test/${path}`, {
        method,
        headers: { ...(token ? { authorization: `Bearer ${token}` } : {}), ...headers },
        ...(body === undefined ? {} : { body }),
      }),
      overrideEnv,
      deps,
    );

  const upload = (path, body, { token, mime = 'video/mp4', sha, headers = {} } = {}) =>
    send(path, {
      method: 'PUT',
      token,
      body,
      headers: {
        'content-type': mime,
        'x-reelio-sha256': sha ?? digest(body),
        ...headers,
      },
    });

  return { bucket, env, deps, send, upload, scope: await ownerScope(UID), otherScope: await ownerScope(OTHER) };
}

test('health is public', async () => {
  const { send } = await fixture();
  const response = await send('healthz', { token: null });
  assert.equal(response.status, 200);
  assert.deepEqual(await response.json(), { ok: true });
});

test('an upload is accepted, readable by its owner and deleted only when enabled', async () => {
  const { send, upload, scope, env } = await fixture();
  const key = `u/${scope}/video/reel-1.mp4`;
  const body = new Uint8Array([1, 2, 3, 4, 5]);

  const created = await upload(key, body);
  assert.equal(created.status, 200);
  const receipt = await created.json();
  assert.equal(receipt.objectKey, key);
  assert.equal(receipt.sizeBytes, 5);
  assert.equal(receipt.mime, 'video/mp4');
  assert.equal(receipt.sha256, digest(body));

  const downloaded = await send(key);
  assert.equal(downloaded.status, 200);
  assert.equal(downloaded.headers.get('content-type'), 'video/mp4');
  assert.equal(downloaded.headers.get('x-reelio-sha256'), digest(body));
  // Private objects are never cacheable by an intermediary, and no bearer URL is ever handed out.
  assert.match(downloaded.headers.get('cache-control'), /no-store/);
  assert.deepEqual(new Uint8Array(await downloaded.arrayBuffer()), body);

  // Deletion is disabled by default (fail closed; see the gate test below).
  assert.equal((await send(key, { method: 'DELETE' })).status, 403);
  assert.equal((await send(key)).status, 200);

  const enabled = { ...env, ALLOW_REMOTE_DELETE: 'true' };
  assert.equal((await send(key, { method: 'DELETE' }, enabled)).status, 204);
  // Deleting twice is a success: a retried tombstone sweep must converge.
  assert.equal((await send(key, { method: 'DELETE' }, enabled)).status, 204);
  assert.equal((await send(key)).status, 404);
});

test('remote deletion is refused unless the deployment explicitly enables it', async () => {
  const { send, upload, scope, env } = await fixture();
  const key = `u/${scope}/video/delete-gate.mp4`;
  await upload(key, new Uint8Array([4]));

  const refused = await send(key, { method: 'DELETE' });
  assert.equal(refused.status, 403);
  assert.equal((await refused.json()).error, 'REMOTE_DELETE_DISABLED');
  // The object is untouched, so retention cannot be silently destroyed by an un-reviewed deployment.
  assert.equal((await send(key)).status, 200);

  // Ownership is checked before the gate: a foreign owner still gets the same 403 for a foreign key,
  // and enabling the route never widens it.
  const enabled = { ...env, ALLOW_REMOTE_DELETE: 'true' };
  assert.equal((await send(key, { method: 'DELETE', token: 'token-mallory' }, enabled)).status, 403);
});

test('re-uploading the same key is idempotent', async () => {
  const { upload, scope, bucket } = await fixture();
  const key = `u/${scope}/image/thumb-1.jpg`;
  const body = new Uint8Array([9, 9, 9]);
  for (let attempt = 0; attempt < 3; attempt += 1) {
    assert.equal((await upload(key, body, { mime: 'image/jpeg' })).status, 200);
  }
  assert.equal(bucket.objects.size, 1);
  assert.equal(bucket.objects.get(key).bytes.length, 3);
});

test('a foreign owner can neither read, write nor delete', async () => {
  const { send, upload, scope } = await fixture();
  const key = `u/${scope}/video/reel-1.mp4`;
  await upload(key, new Uint8Array([1]));

  assert.equal((await send(key, { token: 'token-mallory' })).status, 403);
  assert.equal((await upload(key, new Uint8Array([2]), { token: 'token-mallory' })).status, 403);
  assert.equal((await send(key, { method: 'DELETE', token: 'token-mallory' })).status, 403);
});

test('a missing object and a foreign object are distinguishable only by ownership', async () => {
  const { send, scope, otherScope } = await fixture();
  assert.equal((await send(`u/${scope}/video/absent.mp4`)).status, 404);
  // Ownership is checked before storage, so a foreign key can never disclose whether it exists.
  assert.equal((await send(`u/${otherScope}/video/present.mp4`)).status, 403);
});

test('authentication is required for every object route', async () => {
  const { send, scope } = await fixture();
  const key = `u/${scope}/content/note-1.txt`;
  for (const method of ['PUT', 'GET', 'DELETE']) {
    assert.equal((await send(key, { method, token: null })).status, 401, method);
  }
  assert.equal((await send(key, { headers: { authorization: 'Basic abc' } })).status, 401);
});

test('a rejected token never reaches the bucket', async () => {
  const { upload, scope, bucket } = await fixture();
  assert.equal((await upload(`u/${scope}/video/reel-1.mp4`, new Uint8Array([1]), { token: 'token-forged' })).status, 401);
  assert.equal(bucket.objects.size, 0);
});

test('MIME type and key extension must agree with the object class', async () => {
  const { upload, scope } = await fixture();
  const video = `u/${scope}/video/reel-1.mp4`;
  assert.equal((await upload(video, new Uint8Array([1]), { mime: 'text/html' })).status, 415);
  assert.equal((await upload(video, new Uint8Array([1]), { mime: 'image/png' })).status, 415);
  // Right MIME, wrong extension: the key would then lie about the object's type.
  assert.equal((await upload(`u/${scope}/video/reel-1.mov`, new Uint8Array([1]), { mime: 'video/mp4' })).status, 400);
});

test('an upload larger than the declared limit is refused and not left behind', async () => {
  const { send, scope, bucket, env } = await fixture();
  const tiny = { ...env, MAX_BYTES: '4' };
  const response = await send(
    `u/${scope}/video/reel-1.mp4`,
    { method: 'PUT', body: new Uint8Array([1, 2, 3, 4, 5]), headers: { 'content-type': 'video/mp4', 'x-reelio-sha256': digest('x') } },
    tiny,
  );
  assert.equal(response.status, 413);
  assert.equal(bucket.objects.size, 0);
});

test('a declared content length above the limit is refused before the body is stored', async () => {
  const { send, scope, bucket, env } = await fixture();
  const tiny = { ...env, MAX_BYTES: '4' };
  const response = await send(
    `u/${scope}/video/reel-1.mp4`,
    {
      method: 'PUT',
      body: new Uint8Array([1]),
      headers: { 'content-type': 'video/mp4', 'x-reelio-sha256': digest('x'), 'content-length': '999999' },
    },
    tiny,
  );
  assert.equal(response.status, 413);
  assert.equal(bucket.objects.size, 0);
});

test('the digest header is mandatory and must match a content-addressed key', async () => {
  const { upload, scope } = await fixture();
  const body = new Uint8Array([7, 7, 7]);
  const sha = digest(body);
  const addressed = `u/${scope}/content/${sha}.txt`;

  assert.equal((await upload(addressed, body, { mime: 'text/plain', sha: 'not-a-digest' })).status, 400);
  assert.equal((await upload(addressed, body, { mime: 'text/plain', sha: digest('other') })).status, 400);
  assert.equal((await upload(addressed, body, { mime: 'text/plain', sha })).status, 200);
});

test('routing refuses unknown paths, query strings and unsupported methods', async () => {
  const { send, scope } = await fixture();
  assert.equal((await send('nope/nope')).status, 404);
  assert.equal((await send('reelio/legacy/x.mp4')).status, 404);
  assert.equal((await send(`u/${scope}/video/a.mp4?X-Amz-Signature=dead`)).status, 400);
  assert.equal((await send(`${scope}/video/a.mp4`, { method: 'POST', body: 'x' })).status, 404);
  assert.equal((await send('healthz', { method: 'POST', body: 'x' })).status, 405);
  assert.equal((await send(`u/${scope}/video/a.mp4`, { method: 'POST', body: 'x' })).status, 405);
});

test('a misconfigured byte limit fails closed instead of accepting everything', async () => {
  const { send, scope, env } = await fixture();
  const response = await send(
    `u/${scope}/video/reel-1.mp4`,
    { method: 'PUT', body: new Uint8Array([1]), headers: { 'content-type': 'video/mp4', 'x-reelio-sha256': digest('x') } },
    { ...env, MAX_BYTES: 'not-a-number' },
  );
  assert.equal(response.status, 500);
});

test('an empty upload is refused rather than stored as a zero-byte object', async () => {
  const { send, scope, bucket } = await fixture();
  const response = await send(`u/${scope}/content/empty.txt`, {
    method: 'PUT',
    headers: { 'content-type': 'text/plain', 'content-length': '0', 'x-reelio-sha256': digest('') },
  });
  assert.equal(response.status, 400);
  assert.equal(bucket.objects.size, 0);
});
