/**
 * Serves the acceptance Worker on a real HTTP port so the Android app can reach it.
 *
 * `wrangler dev` cannot inject the certificate URL override the acceptance certificate needs, so the
 * Worker is hosted by Miniflare and a thin byte-moving HTTP front door is put in front of
 * `dispatchFetch`. The front door adds no behaviour: it copies the method, headers and body in, and the
 * status, headers and body out. Every request still executes inside workerd against the real R2 binding.
 *
 * Ctrl-C to stop. Prints `ACCEPTANCE_WORKER_READY <port>` once listening.
 */
import { createServer } from 'node:http';
import { Readable } from 'node:stream';
import { mkdtempSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { startWorker } from './harness.mjs';

const port = Number(process.env.REELIO_A1_WORKER_PORT ?? 8787);
if (!Number.isSafeInteger(port) || port < 1 || port > 65535) {
  console.error('INVALID_PORT');
  process.exit(1);
}

const { mf } = await startWorker({ r2Persist: process.env.REELIO_A1_R2_DIR ?? mkdtempSync(join(tmpdir(), 'a1-r2-served-')) });

function toHeaders(raw) {
  const headers = new Headers();
  for (const [name, value] of Object.entries(raw)) {
    if (value === undefined) continue;
    headers.set(name, Array.isArray(value) ? value.join(', ') : value);
  }
  return headers;
}

const server = createServer(async (request, response) => {
  try {
    const url = `http://127.0.0.1:${port}${request.url}`;
    const hasBody = request.method !== 'GET' && request.method !== 'HEAD';
    const dispatched = await mf.dispatchFetch(url, {
      method: request.method,
      headers: toHeaders(request.headers),
      ...(hasBody ? { body: Readable.toWeb(request), duplex: 'half' } : {}),
    });
    response.statusCode = dispatched.status;
    // One line per exchange: the acceptance evidence for what actually reached the Worker.
    console.log(
      `${request.method} ${request.url} type=${request.headers['content-type'] ?? '-'} ` +
        `len=${request.headers['content-length'] ?? '-'} -> ${dispatched.status}`,
    );
    dispatched.headers.forEach((value, name) => {
      // Miniflare's own transport marker; forwarding it would describe an encoding this proxy has
      // already undone.
      if (name.toLowerCase() === 'mf-content-encoding') return;
      response.setHeader(name, value);
    });
    if (!dispatched.body) {
      response.end();
      return;
    }
    Readable.fromWeb(dispatched.body)
      .on('error', () => response.destroy())
      .pipe(response);
  } catch (error) {
    // A transport-level failure is reported, never silently turned into a 200.
    response.statusCode = 502;
    response.setHeader('content-type', 'application/json');
    response.end(JSON.stringify({ error: 'ACCEPTANCE_PROXY_FAILED', detail: String(error?.message ?? error) }));
  }
});

server.listen(port, '127.0.0.1', () => console.log(`ACCEPTANCE_WORKER_READY ${port}`));

for (const signal of ['SIGINT', 'SIGTERM']) {
  process.once(signal, async () => {
    server.close();
    await mf.dispose();
    process.exit(0);
  });
}
