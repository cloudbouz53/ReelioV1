/**
 * Phase A.1 acceptance entry point — the *only* file that differs from the deployed Worker.
 *
 * It imports the real Worker and does nothing except hand it a token the real Worker can verify:
 * when the Auth Emulator's unsigned token arrives, the same claims are re-signed with the acceptance
 * key (standing in for Google's signer) before the request is delegated. `src/index.mjs`, `src/auth.mjs`
 * and `src/keys.mjs` are byte-for-byte the files that ship.
 *
 * This module is never referenced by `wrangler.toml`, so `wrangler deploy` cannot accidentally serve it.
 */
import worker from '../../src/index.mjs';
import { upgrade } from './tokens.mjs';

/**
 * Rebuilds a request with one extra header, keeping the body stream and its declared length.
 *
 * workerd refuses an unknown-length request stream, so a declared `content-length` is re-announced
 * through `FixedLengthStream`. A chunked upload (no declared length) is buffered instead; the app's
 * OkHttp client always declares one, so the buffering branch is only reachable by a hand-written client.
 */
async function withAuthorization(request, token) {
  const headers = new Headers(request.headers);
  headers.set('authorization', `Bearer ${token}`);
  const declared = request.headers.get('content-length');
  if (!request.body) return new Request(request.url, { method: request.method, headers });
  if (declared !== null && /^\d{1,12}$/.test(declared)) {
    const { readable, writable } = new FixedLengthStream(Number(declared));
    request.body.pipeTo(writable);
    return new Request(request.url, { method: request.method, headers, body: readable, duplex: 'half' });
  }
  const buffered = await request.arrayBuffer();
  headers.set('content-length', String(buffered.byteLength));
  return new Request(request.url, { method: request.method, headers, body: buffered, duplex: 'half' });
}

export default {
  async fetch(request, env, ctx) {
    const header = request.headers.get('authorization') ?? '';
    const match = /^Bearer ([^\s]+)$/.exec(header);
    if (!match) return worker.fetch(request, env, ctx);
    const signed = await upgrade(match[1], env);
    if (signed === null) return worker.fetch(request, env, ctx);
    return worker.fetch(await withAuthorization(request, signed), env, ctx);
  },
};
