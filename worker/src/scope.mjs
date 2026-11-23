/**
 * The owner-scope half of the R2 object key.
 *
 * This MUST stay byte-for-byte identical to `R2ObjectKey.ownerScopeOf` in the Android app, because the
 * scope is the only thing that proves ownership without trusting a client: the app writes
 * `u/<scope>/...` into Firestore, and this Worker recomputes `<scope>` from the *verified token's* uid
 * and refuses any key that does not match. If the two derivations ever diverged, every legitimate
 * request would 403 (loud) or, worse, a cross-user read could pass (silent) — so the Kotlin side pins
 * the same formula in `R2ObjectKeyScopeTest`.
 */

export const MAX_UID_LENGTH = 128;

const encoder = new TextEncoder();

function toHex(buffer) {
  return [...new Uint8Array(buffer)].map((b) => b.toString(16).padStart(2, '0')).join('');
}

/** First 32 hex characters of SHA-256(uid): 128 bits, short enough to embed, not reversible to a uid. */
export async function ownerScope(uid) {
  if (typeof uid !== 'string' || uid.length === 0 || uid.length > MAX_UID_LENGTH) {
    throw new Error('INVALID_OWNER');
  }
  return toHex(await crypto.subtle.digest('SHA-256', encoder.encode(uid))).slice(0, 32);
}

/** Closed set of object classes; a key can never name a class the app does not own. */
export const KINDS = Object.freeze({
  video: { mimes: { 'video/mp4': 'mp4', 'video/quicktime': 'mov', 'video/webm': 'webm' } },
  audio: {
    mimes: {
      'audio/mpeg': 'mp3',
      'audio/mp4': 'm4a',
      'audio/aac': 'aac',
      'audio/wav': 'wav',
      'audio/webm': 'weba',
    },
  },
  image: {
    mimes: { 'image/jpeg': 'jpg', 'image/png': 'png', 'image/webp': 'webp', 'image/gif': 'gif' },
  },
  pdf: { mimes: { 'application/pdf': 'pdf' } },
  transcript: { mimes: { 'text/plain': 'txt', 'application/json': 'json' } },
  content: { mimes: { 'text/plain': 'txt', 'application/json': 'json' } },
});

export const MAX_KEY_LENGTH = 256;
export const MAX_OBJECT_BYTES = 268_435_456; // 256 MiB, mirrors KnowledgeSyncPolicy.MAX_OBJECT_BYTES

const KEY_PATTERN =
  /^u\/([0-9a-f]{32})\/(video|audio|image|pdf|transcript|content)\/([A-Za-z0-9_-]{1,64})(?:\.([a-z0-9]{1,5}))?$/;

/**
 * Parses an object key from the request path. Rejects everything that is not a canonical key, so a
 * hostile path can never introduce a traversal, a second extension, a bucket name or a signed query.
 */
export function parseKey(value) {
  if (typeof value !== 'string') return null;
  if (value.length < 7 || value.length > MAX_KEY_LENGTH) return null;
  if (value.startsWith('/') || value.includes('//') || value.includes('?') || value.includes('#')) return null;
  const match = KEY_PATTERN.exec(value);
  if (!match) return null;
  const [, scope, kind, id, extension] = match;
  return { value, scope, kind, id, extension: extension ?? null };
}

/** A key's extension must be the one its MIME type implies, never a client-chosen filename suffix. */
export function extensionMatches(kind, mime, extension) {
  const expected = KINDS[kind]?.mimes?.[mime];
  if (expected === undefined) return false;
  return (extension ?? null) === expected;
}

/** Content-addressed object ids carry their own integrity claim, which the Worker can check cheaply. */
export const CONTENT_ADDRESSED = /^[0-9a-f]{64}$/;
