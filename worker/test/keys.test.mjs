import test from 'node:test';
import assert from 'node:assert/strict';

import { createCertResolver, spkiFromCertificate } from '../src/keys.mjs';

// --- minimal DER writer, so a certificate-shaped blob can be built without a certificate library ----

function tlv(tag, content) {
  const length = content.length;
  let header;
  if (length < 0x80) header = Uint8Array.of(tag, length);
  else if (length < 0x100) header = Uint8Array.of(tag, 0x81, length);
  else header = Uint8Array.of(tag, 0x82, length >> 8, length & 0xff);
  const out = new Uint8Array(header.length + length);
  out.set(header, 0);
  out.set(content, header.length);
  return out;
}

const concat = (...parts) => {
  const total = parts.reduce((sum, part) => sum + part.length, 0);
  const out = new Uint8Array(total);
  let offset = 0;
  for (const part of parts) {
    out.set(part, offset);
    offset += part.length;
  }
  return out;
};

const sequence = (...parts) => tlv(0x30, concat(...parts));
const integer = (value) => tlv(0x02, Uint8Array.of(value));
const explicitVersion = (value) => tlv(0xa0, integer(value));

/** X.509 shape: SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue }. */
function fakeCertificate(spki, { withVersion = true } = {}) {
  const tbs = sequence(
    ...(withVersion ? [explicitVersion(2)] : []),
    integer(0x01), // serialNumber
    sequence(), // signature
    sequence(), // issuer
    sequence(), // validity
    sequence(), // subject
    spki, // subjectPublicKeyInfo
  );
  return sequence(tbs, sequence(), tlv(0x03, Uint8Array.of(0x00, 0xaa)));
}

const pem = (der) =>
  `-----BEGIN CERTIFICATE-----\n${Buffer.from(der).toString('base64').match(/.{1,64}/g).join('\n')}\n-----END CERTIFICATE-----`;

const { privateKey, publicKey } = await crypto.subtle.generateKey(
  { name: 'RSASSA-PKCS1-v1_5', modulusLength: 2048, publicExponent: new Uint8Array([1, 0, 1]), hash: 'SHA-256' },
  true,
  ['sign', 'verify'],
);
const spki = new Uint8Array(await crypto.subtle.exportKey('spki', publicKey));

test('the subject public key is lifted out of the certificate structure', () => {
  for (const withVersion of [true, false]) {
    const extracted = spkiFromCertificate(fakeCertificate(spki, { withVersion }));
    assert.deepEqual(new Uint8Array(extracted), spki, `withVersion=${withVersion}`);
  }
});

test('a malformed certificate is refused rather than half-parsed', () => {
  assert.throws(() => spkiFromCertificate(new Uint8Array(0)), /MALFORMED_CERTIFICATE/);
  assert.throws(() => spkiFromCertificate(Uint8Array.of(0x31, 0x00)), /MALFORMED_CERTIFICATE/);
  // Truncated just before the SPKI: the walk runs off the end instead of inventing bytes.
  const truncated = fakeCertificate(spki).slice(0, 24);
  assert.throws(() => spkiFromCertificate(truncated), /MALFORMED_CERTIFICATE/);
});

test('a cached certificate verifies a real signature and survives reuse', async () => {
  const certificate = pem(fakeCertificate(spki));
  let fetches = 0;
  let now = 1_000_000;
  const signerFor = createCertResolver({
    now: () => now,
    fetchImpl: async () => {
      fetches += 1;
      return new Response(JSON.stringify({ 'rotated-kid': certificate }), {
        headers: { 'cache-control': 'public, max-age=3600' },
      });
    },
  });

  const message = new TextEncoder().encode('reelio');
  const signature = await crypto.subtle.sign({ name: 'RSASSA-PKCS1-v1_5' }, privateKey, message);
  const key = await signerFor('rotated-kid');
  assert.equal(await crypto.subtle.verify({ name: 'RSASSA-PKCS1-v1_5' }, key, signature, message), true);

  // A second lookup inside the TTL must not re-fetch: certificate rotation is rare and this is a hot path.
  await signerFor('rotated-kid');
  assert.equal(fetches, 1);

  // An unknown kid forces exactly one refresh, then gives up rather than trusting the caller.
  assert.equal(await signerFor('nobody'), null);
  assert.equal(fetches, 2);
});

test('a failed certificate fetch is an error, never an empty key set', async () => {
  const signerFor = createCertResolver({
    fetchImpl: async () => new Response('{}', { status: 200 }),
  });
  await assert.rejects(() => signerFor('any'), /CERT_FETCH_FAILED/);

  const broken = createCertResolver({
    fetchImpl: async () => new Response('nope', { status: 503 }),
  });
  await assert.rejects(() => broken('any'), /CERT_FETCH_FAILED/);
});
