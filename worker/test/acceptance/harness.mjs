/**
 * Boots the *real* Worker inside workerd (via Miniflare) with a real R2 binding on local disk.
 *
 * Everything the Worker can see is real: workerd, the R2 binding, the object bytes, the certificate
 * resolver. The single stand-in is the certificate endpoint — Google's published X.509 URL is answered
 * by the locally generated acceptance certificate, because the Auth Emulator cannot sign.
 */
import { Miniflare } from 'miniflare';
import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { join } from 'node:path';
import { ensureKeypair, scratchDir } from './keygen.mjs';

/** Must equal `googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com` in keys.mjs. */
export const CERT_HOST = 'www.googleapis.com';
export const CERT_PATH = '/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com';

export const PROJECT = 'demo-reelio-stage5';

/**
 * @param {{r2Persist?: string, extraBindings?: Record<string, unknown>}} [options]
 */
export async function startWorker({ r2Persist, extraBindings = {} } = {}) {
  const { privateKeyPem, certPem, kid } = ensureKeypair();
  const scriptPath = new URL('./entry.mjs', import.meta.url);
  const mf = new Miniflare({
    modules: true,
    scriptPath: scriptPath.pathname,
    script: undefined,
    compatibilityDate: '2025-01-01',
    bindings: {
      FIREBASE_PROJECT_ID: PROJECT,
      REELIO_ACCEPTANCE: '1',
      REELIO_ACCEPTANCE_KEY: privateKeyPem,
      REELIO_ACCEPTANCE_KID: kid,
      ...extraBindings,
    },
    r2Buckets: { BUCKET: 'reelio-phase-a1' },
    r2Persist: r2Persist ?? join(scratchDir(), 'r2'),
    // Every outbound fetch is either the certificate endpoint or an error: the Worker must never
    // reach the network in acceptance, and a silent pass-through would hide a real dependency.
    outboundService: async (request) => {
      const url = new URL(request.url);
      if (url.hostname === CERT_HOST && url.pathname === CERT_PATH) {
        return new Response(JSON.stringify({ [kid]: certPem }), {
          status: 200,
          headers: { 'content-type': 'application/json', 'cache-control': 'public, max-age=3600' },
        });
      }
      return new Response(JSON.stringify({ error: 'OUTBOUND_BLOCKED', url: request.url }), { status: 502 });
    },
  });
  await mf.ready;
  return { mf, kid, certPem };
}

/** Convenience: read an object straight out of the R2 binding, bypassing HTTP, to prove it landed. */
export async function readStoredBytes(mf, key) {
  const bucket = await mf.getR2Bucket('BUCKET');
  const object = await bucket.get(key);
  if (!object) return null;
  return {
    bytes: new Uint8Array(await object.arrayBuffer()),
    metadata: object.customMetadata ?? {},
    contentType: object.httpMetadata?.contentType ?? null,
    size: object.size,
  };
}

export { readFileSync, pathToFileURL };
