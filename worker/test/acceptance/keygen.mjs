/**
 * Phase A.1 acceptance key material.
 *
 * Production ID tokens are RS256-signed by Google with keys published at
 * `googleapis.com/robot/v1/metadata/x509/securetoken@system.gserviceaccount.com`. The Firebase **Auth
 * Emulator cannot reproduce that**: it mints `{"alg":"none"}` tokens because it has no signer at all.
 *
 * So the acceptance harness manufactures the one thing an emulator cannot: a real RSA keypair and a
 * real self-signed X.509 certificate. The certificate is served at the *documented* Google certificate
 * URL (see `serve.mjs`/`worker-e2e.spec.mjs` `outboundService`), which means `src/keys.mjs` and
 * `src/auth.mjs` run unmodified and perform the genuine DER walk and RS256 verification. Nothing in
 * `src/` knows this harness exists.
 *
 * The only simulated link is Google's signature.
 */
import { execFileSync } from 'node:child_process';
import { chmodSync, existsSync, mkdirSync, readFileSync } from 'node:fs';
import { join } from 'node:path';

export const KID = 'phase-a1-acceptance-cert';

/** Disposable scratch directory; never inside the repository, never committed. */
export function scratchDir() {
  const dir = process.env.REELIO_A1_SCRATCH ?? '/tmp/reelio-a1/worker-acceptance';
  mkdirSync(dir, { recursive: true });
  return dir;
}

/**
 * Generates (once, cached on disk) the acceptance keypair and its self-signed certificate.
 * @returns {{privateKeyPem: string, certPem: string, kid: string}}
 */
export function ensureKeypair() {
  const dir = scratchDir();
  const keyPath = join(dir, 'signing-key.pem');
  const certPath = join(dir, 'signing-cert.pem');
  if (!existsSync(keyPath) || !existsSync(certPath)) {
    execFileSync('openssl', ['genpkey', '-algorithm', 'RSA', '-pkeyopt', 'rsa_keygen_bits:2048', '-out', keyPath], {
      stdio: 'pipe',
    });
    execFileSync(
      'openssl',
      ['req', '-x509', '-new', '-key', keyPath, '-days', '2', '-subj', '/CN=securetoken.reelio.acceptance', '-out', certPath],
      { stdio: 'pipe' },
    );
    chmodSync(keyPath, 0o600);
  }
  return { privateKeyPem: readFileSync(keyPath, 'utf8'), certPem: readFileSync(certPath, 'utf8'), kid: KID };
}
