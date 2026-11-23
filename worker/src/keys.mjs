/**
 * Google's public ID-token certificates, cached for the Worker isolate.
 *
 * The endpoint returns `{ "<kid>": "<PEM certificate>" }`. Workerd cannot import a certificate
 * directly, so the SubjectPublicKeyInfo is lifted out of the DER structure here — that is the only
 * thing WebCrypto needs. Everything is pure byte-walking: no ASN.1 library, no dependency, no network
 * call beyond the documented certificate URL.
 */

const CERT_URL = 'https://www.googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com';
const DEFAULT_TTL_MS = 60 * 60 * 1000; // Google's certs rotate slowly; never cache past an hour.
const MIN_TTL_MS = 5 * 60 * 1000;

function pemToDer(pem) {
  const body = pem
    .replace(/-----BEGIN CERTIFICATE-----/, '')
    .replace(/-----END CERTIFICATE-----/, '')
    .replace(/\s+/g, '');
  const binary = atob(body);
  return Uint8Array.from(binary, (c) => c.charCodeAt(0));
}

function readTlv(bytes, offset) {
  const start = offset;
  const tag = bytes[offset];
  offset += 1;
  let length = bytes[offset];
  offset += 1;
  if (length & 0x80) {
    const count = length & 0x7f;
    if (count === 0 || count > 4) throw new Error('MALFORMED_CERTIFICATE');
    length = 0;
    for (let i = 0; i < count; i += 1) length = (length << 8) | bytes[offset + i];
    offset += count;
  }
  if (offset + length > bytes.length) throw new Error('MALFORMED_CERTIFICATE');
  return { tag, valueStart: offset, valueEnd: offset + length, end: offset + length, start };
}

/**
 * X.509 ::= SEQUENCE { tbsCertificate, signatureAlgorithm, signatureValue }
 * tbsCertificate ::= SEQUENCE { version [0] EXPLICIT OPTIONAL, serialNumber, signature, issuer,
 *                               validity, subject, subjectPublicKeyInfo, ... }
 *
 * The SPKI is the seventh child of `tbs` (sixth when the default v1 version is omitted), which is why
 * the version tag is skipped explicitly rather than by fixed index.
 */
export function spkiFromCertificate(der) {
  const certificate = readTlv(der, 0);
  if (certificate.tag !== 0x30) throw new Error('MALFORMED_CERTIFICATE');
  const tbs = readTlv(der, certificate.valueStart);
  if (tbs.tag !== 0x30) throw new Error('MALFORMED_CERTIFICATE');
  let cursor = tbs.valueStart;
  const first = readTlv(der, cursor);
  if (first.tag === 0xa0) cursor = first.end; // explicit version
  for (let skipped = 0; skipped < 5; skipped += 1) cursor = readTlv(der, cursor).end;
  const spki = readTlv(der, cursor);
  if (spki.tag !== 0x30) throw new Error('MALFORMED_CERTIFICATE');
  return der.slice(spki.start, spki.end);
}

async function importSigner(der) {
  return crypto.subtle.importKey(
    'spki',
    spkiFromCertificate(der),
    { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' },
    false,
    ['verify'],
  );
}

/**
 * @param {object} options
 * @param {typeof fetch} [options.fetchImpl]
 * @param {() => number} [options.now]
 */
export function createCertResolver({ fetchImpl = fetch, now = Date.now } = {}) {
  let cache = { keys: new Map(), expiresAt: 0 };
  let inFlight = null;

  async function refresh() {
    const response = await fetchImpl(CERT_URL);
    if (!response.ok) throw new Error('CERT_FETCH_FAILED');
    const body = await response.json();
    const maxAge = /max-age=(\d+)/.exec(response.headers.get('cache-control') ?? '');
    const ttl = Math.max(MIN_TTL_MS, Math.min(DEFAULT_TTL_MS, maxAge ? Number(maxAge[1]) * 1000 : DEFAULT_TTL_MS));
    const keys = new Map();
    for (const [kid, pem] of Object.entries(body)) {
      if (typeof pem === 'string') keys.set(kid, await importSigner(pemToDer(pem)));
    }
    if (keys.size === 0) throw new Error('CERT_FETCH_FAILED');
    cache = { keys, expiresAt: now() + ttl };
    return cache.keys;
  }

  return async function signerFor(kid) {
    if (now() >= cache.expiresAt) {
      inFlight ??= refresh().finally(() => {
        inFlight = null;
      });
      await inFlight;
    }
    const key = cache.keys.get(kid);
    if (key) return key;
    // A rotated kid may arrive before our cache expires; refresh once before refusing the token.
    if (now() < cache.expiresAt) {
      cache = { ...cache, expiresAt: 0 };
      await refresh();
    }
    return cache.keys.get(kid) ?? null;
  };
}
