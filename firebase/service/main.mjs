import { createAcceptanceService } from './acceptance.mjs';
// Fixed by default because the Android harness reserves 8787 through `adb reverse`. Overridable so two
// test runs can never collide on the port (a stale listener used to make an unrelated suite fail).
const port = Number(process.env.REELIO_ACCEPTANCE_PORT ?? 8787);
if (!Number.isSafeInteger(port) || port < 0 || port > 65535) {
  console.error('INVALID_ACCEPTANCE_PORT');
  process.exit(1);
}
const service = await createAcceptanceService();
service.server.listen(port, '127.0.0.1', () =>
  console.log(`Stage 5 emulator acceptance service listening on 127.0.0.1:${service.server.address().port}`));
for (const signal of ['SIGINT','SIGTERM']) process.once(signal, async () => { await service.close(); process.exit(0); });
