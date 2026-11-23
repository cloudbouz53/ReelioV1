/**
 * ReelioV1 Phase I isolated-staging PAUSE Worker (I3/I8).
 *
 * Deploy this *in place of* the live R2 worker to stop admission without opening public storage and
 * without weakening the canonical verifier. Unlike `src/index.mjs`, it has:
 *
 *  - no R2 binding, no object routing, no token verification, no PUT/GET/DELETE;
 *  - a single `/healthz` that reports `paused: true` (so an operator can confirm the pause is live);
 *  - an explicit `503 STAGING_PAUSED` for every other path.
 *
 * This is the "stop traffic" half of the incident pause (the other half is the write-paused Firestore
 * rules in `firebase/firestore.phase-i-paused.rules`). It is reviewed at A3 as part of the rollback
 * packet, and exercised live only under the authorized I8 drill. It deliberately couples to nothing in
 * `index.mjs`, so the pause path cannot accidentally inherit a mutation function.
 */

const NO_STORE = 'private, no-store, max-age=0';

function json(body, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': NO_STORE },
  });
}

export default {
  async fetch(request) {
    const url = new URL(request.url);
    if (url.pathname === '/healthz') {
      if (request.method !== 'GET') return json({ error: 'METHOD_NOT_ALLOWED' }, 405);
      return json({ ok: true, paused: true });
    }
    return json({ error: 'STAGING_PAUSED' }, 503);
  },
};