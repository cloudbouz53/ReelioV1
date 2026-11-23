/**
 * Workerd-safe token helpers for the Phase A.1 acceptance entry point.
 *
 * It runs *inside* workerd, so it uses WebCrypto only — no `node:crypto`, no dependency.
 *
 * The `upgrade` function is the acceptance-only bridge that stands in for Google's signer: the Auth
 * Emulator mints unsigned (`alg: "none"`) tokens, and this re-signs the *same claims* with the
 * acceptance key so that the unmodified Worker can verify them for real. It refuses to do anything
 * unless the deployment is explicitly flagged as an acceptance deployment **and** the Firebase project
 * is a demo project, so it cannot become a production bypass.
 */

const SEGMENT = /^[A-Za-z0-9_-]+$/;

function b64urlToBytes(segment) {
  if (!SEGMENT.test(segment)) throw new Error('MALFORMED_SEGMENT');
  const padded = segment.replace(/-/g, '+').replace(/_/g, '/');
  return Uint8Array.from(atob(padded + '='.repeat((4 - (padded.length % 4)) % 4)), (c) => c.charCodeAt(0));
}

function bytesToB64url(bytes) {
  let binary = '';
  for (const b of bytes) binary += String.fromCharCode(b);
  return btoa(binary).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function decodeJson(segment) {
  return JSON.parse(new TextDecoder().decode(b64urlToBytes(segment)));
}

let cachedKey = null;
let cachedPem = null;

/** PKCS#8 PEM → raw DER bytes. Handles CRLF and base64 padding, which `*=+$` would otherwise reject. */
function pemToDer(pem) {
  const body = pem
    .replace(/-----BEGIN PRIVATE KEY-----/g, '')
    .replace(/-----END PRIVATE KEY-----/g, '')
    .replace(/\s+/g, '')
    .replace(/=+$/, '');
  const binary = atob(body.replace(/-/g, '+').replace(/_/g, '/'));
  return Uint8Array.from(binary, (c) => c.charCodeAt(0));
}

async function signingKey(pem) {
  if (cachedKey && cachedPem === pem) return cachedKey;
  cachedKey = await crypto.subtle.importKey('pkcs8', pemToDer(pem), { name: 'RSASSA-PKCS1-v1_5', hash: 'SHA-256' }, false, ['sign']);
  cachedPem = pem;
  return cachedKey;
}

/** Signs `claims` as an RS256 JWT whose `kid` matches the certificate the Worker resolves. */
export async function signClaims(claims, { privateKeyPem, kid }) {
  const header = bytesToB64url(new TextEncoder().encode(JSON.stringify({ alg: 'RS256', typ: 'JWT', kid })));
  const payload = bytesToB64url(new TextEncoder().encode(JSON.stringify(claims)));
  const signed = `${header}.${payload}`;
  const signature = await crypto.subtle.sign(
    { name: 'RSASSA-PKCS1-v1_5' },
    await signingKey(privateKeyPem),
    new TextEncoder().encode(signed),
  );
  return `${signed}.${bytesToB64url(new Uint8Array(signature))}`;
}

/** Builds the unsigned shape the Firebase Auth Emulator actually emits, for tests that must prove refusal. */
export function unsignedToken(claims) {
  const header = bytesToB64url(new TextEncoder().encode(JSON.stringify({ alg: 'none', typ: 'JWT' })));
  const payload = bytesToB64url(new TextEncoder().encode(JSON.stringify(claims)));
  return `${header}.${payload}.`;
}

/**
 * Re-signs an Auth Emulator token so the real Worker can verify it.
 *
 * @returns {Promise<string|null>} the RS256 token, or `null` when the token is already signed (it is
 *   then passed through untouched, so normal verification applies and is never bypassed).
 * @throws when the token is unsigned but this deployment is not a demo-project acceptance deployment.
 */
export async function upgrade(token, env) {
  const parts = token.split('.');
  if (parts.length !== 3) return null;
  let header;
  try {
    header = decodeJson(parts[0]);
  } catch {
    return null;
  }
  if (header?.alg !== 'none') return null; // already signed: let the real verifier decide.

  // Fail closed. Two independent conditions, both required, neither present in any deploy config.
  if (env.REELIO_ACCEPTANCE !== '1') throw new Error('ACCEPTANCE_SIGNING_NOT_ENABLED');
  if (typeof env.FIREBASE_PROJECT_ID !== 'string' || !env.FIREBASE_PROJECT_ID.startsWith('demo-')) {
    throw new Error('ACCEPTANCE_REQUIRES_DEMO_PROJECT');
  }
  if (typeof env.REELIO_ACCEPTANCE_KEY !== 'string' || typeof env.REELIO_ACCEPTANCE_KID !== 'string') {
    throw new Error('ACCEPTANCE_SIGNING_KEY_MISSING');
  }

  const claims = decodeJson(parts[1]);
  const expectedIssuer = `https://securetoken.google.com/${env.FIREBASE_PROJECT_ID}`;
  if (claims.iss !== expectedIssuer) throw new Error('ACCEPTANCE_ISSUER_MISMATCH');
  claims.aud = env.FIREBASE_PROJECT_ID;
  return signClaims(claims, { privateKeyPem: env.REELIO_ACCEPTANCE_KEY, kid: env.REELIO_ACCEPTANCE_KID });
}
