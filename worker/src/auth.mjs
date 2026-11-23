/**
 * Firebase ID token verification, server side, with no Admin SDK and no service-account secret.
 *
 * The Worker is a public endpoint holding an R2 binding; it must never accept a client's word for who
 * the caller is. Google documents the local verification contract for ID tokens (RS256, Google's
 * published certificates, issuer = securetoken.google.com/<project>, audience = <project>), and that is
 * what this module implements. `signerFor` is injected so tests can sign with a locally generated key
 * and production can use the cached certificate resolver.
 */

const SEGMENT = /^[A-Za-z0-9_-]+$/;
export const CLOCK_SKEW_MS = 60_000;
export const MAX_TOKEN_LENGTH = 8_192;

export class TokenError extends Error {
  constructor(code) {
    super(code);
    this.code = code;
  }
}

function decodeSegment(segment) {
  if (!SEGMENT.test(segment)) throw new TokenError('MALFORMED_TOKEN');
  const padded = segment.replace(/-/g, '+').replace(/_/g, '/');
  const binary = atob(padded + '='.repeat((4 - (padded.length % 4)) % 4));
  return Uint8Array.from(binary, (c) => c.charCodeAt(0));
}

function decodeJson(segment) {
  try {
    return JSON.parse(new TextDecoder().decode(decodeSegment(segment)));
  } catch {
    throw new TokenError('MALFORMED_TOKEN');
  }
}

/**
 * @param {string} token  `Authorization: Bearer ...` value without the prefix.
 * @param {object} options
 * @param {string} options.projectId  Firebase project the token must belong to.
 * @param {(kid: string) => Promise<CryptoKey>} options.signerFor
 * @returns {Promise<{uid: string, claims: object}>}
 */
export async function verifyIdToken(token, { projectId, signerFor, nowMs = Date.now(), clockSkewMs = CLOCK_SKEW_MS }) {
  if (typeof token !== 'string' || token.length === 0 || token.length > MAX_TOKEN_LENGTH) {
    throw new TokenError('MALFORMED_TOKEN');
  }
  const parts = token.split('.');
  if (parts.length !== 3) throw new TokenError('MALFORMED_TOKEN');
  const [rawHeader, rawPayload, rawSignature] = parts;

  const header = decodeJson(rawHeader);
  // `alg: none` and HMAC downgrades are the classic JWT confusions; only RS256 is accepted.
  if (header?.alg !== 'RS256') throw new TokenError('UNSUPPORTED_ALG');
  if (typeof header.kid !== 'string' || header.kid.length === 0) throw new TokenError('MISSING_KEY_ID');

  const claims = decodeJson(rawPayload);
  if (claims?.iss !== `https://securetoken.google.com/${projectId}`) throw new TokenError('BAD_ISSUER');
  if (claims?.aud !== projectId) throw new TokenError('BAD_AUDIENCE');
  if (typeof claims.sub !== 'string' || claims.sub.length === 0 || claims.sub.length > 128) {
    throw new TokenError('BAD_SUBJECT');
  }
  if (typeof claims.exp !== 'number' || claims.exp * 1000 <= nowMs - clockSkewMs) throw new TokenError('EXPIRED');
  if (typeof claims.iat !== 'number' || claims.iat * 1000 > nowMs + clockSkewMs) throw new TokenError('ISSUED_IN_FUTURE');
  if (typeof claims.auth_time !== 'number') throw new TokenError('MISSING_AUTH_TIME');

  const key = await signerFor(header.kid);
  if (!key) throw new TokenError('UNKNOWN_KEY_ID');
  const signed = new TextEncoder().encode(`${rawHeader}.${rawPayload}`);
  const valid = await crypto.subtle.verify({ name: 'RSASSA-PKCS1-v1_5' }, key, decodeSegment(rawSignature), signed);
  if (!valid) throw new TokenError('BAD_SIGNATURE');

  return { uid: claims.sub, claims };
}
