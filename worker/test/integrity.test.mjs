import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

import { handle, DEFAULT_VERIFY_MAX_BYTES } from '../src/index.mjs';
import { ownerScope } from '../src/scope.mjs';

/**
 * Integrity boundary tests.
 *
 * The Worker makes exactly two promises, and these tests pin which one applies where:
 *  - below the verification cap the digest is computed from the received bytes, so a mismatch is
 *    refused and nothing is stored;
 *  - above it the object is admitted with an explicit `client-declared` label that is stored as object
 *    metadata and echoed on download. A client-declared digest must never be presented as evidence.
 */

const UID = 'uid-alice';
const digest = (value) => createHash('sha256').update(value).digest('hex');

function fakeBucket() {
  const objects = new Map();
  return {
    objects,
    async put(key, body, options) {
      // R2 refuses a stream whose length it cannot know. Modelling that here is what makes the unit
      // suite able to catch a regression the real binding would reject with a 500 at runtime.
      if (body instanceof ReadableStream && body.__knownLength === undefined) {
        throw new TypeError('Provided readable stream must have a known length (request/response body or readable half of FixedLengthStream)');
      }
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

async function fixture(envOverrides = {}) {
  const bucket = fakeBucket();
  const env = { BUCKET: bucket, FIREBASE_PROJECT_ID: 'reelio-test', ...envOverrides };
  // Node has no `FixedLengthStream`; this is the same contract (an identity pipe that carries a known
  // length) so the streaming branch is exercised without a Workers runtime.
  const fixedLengthStream = (length) => {
    const transform = new TransformStream();
    const readable = transform.readable;
    readable.__knownLength = length;
    return { readable, writable: transform.writable };
  };
  const deps = { verifyToken: async () => ({ uid: UID }), fixedLengthStream };
  const scope = await ownerScope(UID);

  const send = (path, { method = 'GET', body, headers = {} } = {}) =>
    handle(
      new Request(`https://r2.reelio.test/${path}`, {
        method,
        headers: { authorization: 'Bearer token-alice', ...headers },
        ...(body === undefined ? {} : { body }),
      }),
      env,
      deps,
    );

  const upload = (path, body, { mime = 'text/plain', sha = digest(body), headers = {} } = {}) =>
    send(path, {
      method: 'PUT',
      body,
      headers: { 'content-type': mime, 'x-reelio-sha256': sha, ...headers },
    });

  return { bucket, env, send, upload, scope };
}

test('a small upload is hashed by the server and stored as server-verified', async () => {
  const { upload, send, scope, bucket } = await fixture();
  const body = new Uint8Array([1, 2, 3, 4, 5, 6, 7]);
  const key = `u/${scope}/content/reel-integrity.txt`;

  const created = await upload(key, body);
  assert.equal(created.status, 200);
  const receipt = await created.json();
  assert.equal(receipt.integrity, 'server-verified');
  assert.equal(receipt.sha256, digest(body));
  assert.equal(bucket.objects.get(key).customMetadata.integrity, 'server-verified');

  const downloaded = await send(key);
  assert.equal(downloaded.status, 200);
  assert.equal(downloaded.headers.get('x-reelio-integrity'), 'server-verified');
  assert.equal(downloaded.headers.get('x-reelio-sha256'), digest(body));
  assert.deepEqual(new Uint8Array(await downloaded.arrayBuffer()), body);
});

test('a digest that does not match the received bytes is refused and nothing is stored', async () => {
  const { upload, scope, bucket } = await fixture();
  const body = new Uint8Array([9, 9, 9, 9]);
  const response = await upload(`u/${scope}/content/mismatch.txt`, body, { sha: digest('something else') });
  assert.equal(response.status, 400);
  assert.equal((await response.json()).error, 'DIGEST_MISMATCH');
  assert.equal(bucket.objects.size, 0);
});

test('a body that contradicts its declared length is refused before storage', async () => {
  const { send, scope, bucket } = await fixture();
  const body = new Uint8Array([1, 2, 3]);
  const response = await send(`u/${scope}/content/liar.txt`, {
    method: 'PUT',
    body,
    headers: { 'content-type': 'text/plain', 'content-length': '1024', 'x-reelio-sha256': digest(body) },
  });
  assert.equal(response.status, 400);
  assert.equal((await response.json()).error, 'SIZE_MISMATCH');
  assert.equal(bucket.objects.size, 0);
});

test('above the verification cap the object is admitted but labelled client-declared', async () => {
  // A 2-byte cap forces the streaming path for an 8-byte body, with a digest that is deliberately wrong.
  const { upload, send, scope, bucket } = await fixture({ VERIFY_MAX_BYTES: '2' });
  const body = new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8]);
  const key = `u/${scope}/video/too-big-to-verify.mp4`;
  // A declared length is part of the streaming contract: R2 refuses a stream whose length it cannot
  // know, so the Worker re-announces this value through `FixedLengthStream` (see the next test).
  const declared = { 'content-length': String(body.length) };

  const created = await upload(key, body, { mime: 'video/mp4', sha: digest('unverified claim'), headers: declared });
  assert.equal(created.status, 200);
  const receipt = await created.json();
  assert.equal(receipt.integrity, 'client-declared');
  assert.equal(bucket.objects.get(key).customMetadata.integrity, 'client-declared');

  // The label must survive a round trip: a caller can never mistake this for verified content.
  const downloaded = await send(key);
  assert.equal(downloaded.status, 200);
  assert.equal(downloaded.headers.get('x-reelio-integrity'), 'client-declared');
});

test('above the cap an undeclared length is refused instead of buffered to find out', async () => {
  // R2 rejects an unknown-length stream ("Provided readable stream must have a known length"), so the
  // only honest answer for a chunked upload above the cap is 411 — never a silent full-body buffer.
  const { upload, scope, bucket } = await fixture({ VERIFY_MAX_BYTES: '2' });
  const body = new Uint8Array([1, 2, 3, 4, 5, 6, 7, 8]);
  const response = await upload(`u/${scope}/video/no-length.mp4`, body, { mime: 'video/mp4' });
  assert.equal(response.status, 411);
  assert.equal((await response.json()).error, 'LENGTH_REQUIRED');
  assert.equal(bucket.objects.size, 0);
});

test('the streaming path announces the declared length and stores exactly those bytes', async () => {
  const { upload, bucket, scope } = await fixture({ VERIFY_MAX_BYTES: '2' });
  const body = new Uint8Array([9, 8, 7, 6, 5, 4, 3, 2, 1]);
  const key = `u/${scope}/video/streamed.mp4`;
  const response = await upload(key, body, { mime: 'video/mp4', headers: { 'content-length': String(body.length) } });
  assert.equal(response.status, 200);
  assert.deepEqual(bucket.objects.get(key).bytes, body);
});

test('the default cap is bounded, not unbounded buffering', () => {
  assert.equal(DEFAULT_VERIFY_MAX_BYTES, 8 * 1024 * 1024);
});

test('a misconfigured verification cap fails closed', async () => {
  const { upload, scope } = await fixture({ VERIFY_MAX_BYTES: 'not-a-number' });
  const response = await upload(`u/${scope}/content/x.txt`, new Uint8Array([1]));
  assert.equal(response.status, 500);
  assert.equal((await response.json()).error, 'MISCONFIGURED');
});

test('a content-addressed key still requires the key digest to match the declared digest', async () => {
  const { upload, scope, bucket } = await fixture();
  const body = new Uint8Array([4, 4, 4]);
  const sha = digest(body);
  const response = await upload(`u/${scope}/content/${sha}.txt`, body, { sha: digest('other') });
  assert.equal(response.status, 400);
  assert.equal((await response.json()).error, 'DIGEST_KEY_MISMATCH');
  assert.equal(bucket.objects.size, 0);
});

test('legacy-style non-content-addressed keys stay compatible', async () => {
  const { upload, send, scope } = await fixture();
  const body = new Uint8Array([1, 2]);
  const key = `u/${scope}/video/legacy-object.mp4`;
  assert.equal((await upload(key, body, { mime: 'video/mp4' })).status, 200);
  assert.equal((await send(key)).status, 200);
  // Remote deletion is fail-closed by deployment policy; the enabled path is covered in handler.test.mjs.
  assert.equal((await send(key, { method: 'DELETE' })).status, 403);
  assert.equal((await send(key)).status, 200);
});
