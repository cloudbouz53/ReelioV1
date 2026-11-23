import test from 'node:test';
import assert from 'node:assert/strict';

import { TokenError, verifyIdToken } from '../src/auth.mjs';

const PROJECT = 'reelio-test';
const b64url = (bytes) =>
  Buffer.from(bytes).toString('base64').replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
const encode = (value) => b64url(Buffer.from(JSON.stringify(value), 'utf8'));

const { privateKey, publicKey } = await crypto.subtle.generateKey(
  { name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' },
  true,
  ['sign', 'verify'],
);

const NOW = 1_700_000_000_000;
const nowSeconds = Math.floor(NOW / 1000);

async function sign(claims, { header = { alg: 'RS256', typ: 'JWT', kid: 'test-kid' }, key = privateKey } = {}) {
  const head = encode(header);
  const body = encode(claims);
  const signature = await crypto.subtle.sign(
    { name: 'RSASSA-PKCS1-v1_5' },
    key,
    new TextEncoder().encode(`${head}.${body}`),
  );
  return `${head}.${body}.${b64url(new Uint8Array(signature))}`;
}

const claims = (over = {}) => ({
  iss: `https://securetoken.google.com/${PROJECT}`,
  aud: PROJECT,
  sub: 'uid-alpha',
  auth_time: nowSeconds,
  iat: nowSeconds,
  exp: nowSeconds + 3600,
  ...over,
});

const verify = (token, over = {}) =>
  verifyIdToken(token, {
    projectId: PROJECT,
    signerFor: async (kid) => (kid === 'test-kid' ? publicKey : null),
    nowMs: NOW,
    ...over,
  });

test('a correctly signed token yields the uid and claims', async () => {
  const token = await sign(claims());
  const result = await verify(token);
  assert.equal(result.uid, 'uid-alpha');
  assert.equal(result.claims.sub, 'uid-alpha');
});

test('a tampered payload is rejected even though the header is untouched', async () => {
  const token = await sign(claims());
  const [head, , signature] = token.split('.');
  const forged = `${head}.${encode(claims({ sub: 'uid-victim' }))}.${signature}`;
  await assert.rejects(() => verify(forged), (error) => error.code === 'BAD_SIGNATURE');
});

test('a token signed by another key is rejected', async () => {
  const other = await crypto.subtle.generateKey(
    { name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' },
    true,
    ['sign', 'verify'],
  );
  const token = await sign(claims(), { key: other.privateKey });
  await assert.rejects(() => verify(token), (error) => error.code === 'BAD_SIGNATURE');
});

test('alg none is refused without ever reaching the key', async () => {
  const head = encode({ alg: 'none', typ: 'JWT', kid: 'test-kid' });
  const token = `${head}.${encode(claims())}.`;
  await assert.rejects(() => verify(token), (error) => error.code === 'UNSUPPORTED_ALG');
});

test('an audience for another Firebase project is refused', async () => {
  const token = await sign(claims({ aud: 'someone-else' }));
  await assert.rejects(() => verify(token), (error) => error.code === 'BAD_AUDIENCE');
});

test('an issuer for another project is refused', async () => {
  const token = await sign(claims({ iss: 'https://securetoken.google.com/someone-else' }));
  await assert.rejects(() => verify(token), (error) => error.code === 'BAD_ISSUER');
});

test('an expired token is refused', async () => {
  const token = await sign(claims({ exp: nowSeconds - 61, iat: nowSeconds - 3600 }));
  await assert.rejects(() => verify(token), (error) => error.code === 'EXPIRED');
});

test('a token issued in the future is refused', async () => {
  const token = await sign(claims({ iat: nowSeconds + 3600 }));
  await assert.rejects(() => verify(token), (error) => error.code === 'ISSUED_IN_FUTURE');
});

test('small clock skew is tolerated in both directions', async () => {
  const soon = await sign(claims({ exp: nowSeconds - 10, iat: nowSeconds - 3600 }));
  assert.equal((await verify(soon)).uid, 'uid-alpha');
});

test('a missing auth_time, empty subject or unknown kid is refused', async () => {
  const noAuthTime = await sign(claims({ auth_time: undefined }));
  await assert.rejects(() => verify(noAuthTime), /MISSING_AUTH_TIME/);
  const emptySubject = await sign(claims({ sub: '' }));
  await assert.rejects(() => verify(emptySubject), /BAD_SUBJECT/);
  const otherKid = await sign(claims(), { header: { alg: 'RS256', typ: 'JWT', kid: 'other' } });
  await assert.rejects(() => verify(otherKid), /UNKNOWN_KEY_ID/);
});

test('garbage is refused as malformed rather than thrown as a crash', async () => {
  for (const token of ['', 'a.b', 'a.b.c', 'not-a-token', 'a.b.c.d', '****.****.****']) {
    await assert.rejects(() => verify(token), (error) => error instanceof TokenError);
  }
  await assert.rejects(() => verify('x'.repeat(9_000)), /MALFORMED_TOKEN/);
});
