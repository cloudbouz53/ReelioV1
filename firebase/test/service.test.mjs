import { before, after, test } from 'node:test';
import assert from 'node:assert/strict';
import { createAcceptanceService, requireEmulators } from '../service/acceptance.mjs';

let service, origin, alice, bob;
async function anonymous() {
  const response = await fetch('http://127.0.0.1:9099/identitytoolkit.googleapis.com/v1/accounts:signUp?key=emulator-only', {
    method:'POST', headers:{'content-type':'application/json'}, body:JSON.stringify({returnSecureToken:true})
  });
  assert.equal(response.status,200);
  return response.json();
}
before(async () => {
  alice = await anonymous(); bob = await anonymous();
  service = await createAcceptanceService();
  await new Promise(resolve => service.server.listen(0,'127.0.0.1',resolve));
  origin = `http://127.0.0.1:${service.server.address().port}`;
});
after(async () => {
  if (service) {
    const sorted=service.metrics.durationsMs.slice().sort((a,b)=>a-b);
    console.log('EMULATOR_METRICS', JSON.stringify({requests:service.metrics.requests,
      transactionCalls:service.metrics.transactions,transactionAttempts:service.metrics.transactionAttempts,
      errors:service.metrics.errors,requestP50Ms:sorted[Math.floor(sorted.length*0.5)],
      requestP95Ms:sorted[Math.floor(sorted.length*0.95)],rssBytes:process.memoryUsage().rss}));
    await service.close();
  }
});
let seq = 0;
function op(overrides={}) {
  return {operationId:`op-${++seq}`,schemaVersion:1,entityType:'categories',entityId:`category-${seq}`,
    kind:'CREATE',baseRevision:0,payload:{name:'Synthetic'},...overrides};
}
async function send(body, user=alice) {
  const response = await fetch(`${origin}/mutations`,{method:'POST',headers:{'content-type':'application/json',
    ...(user ? {authorization:`Bearer ${user.idToken}`} : {})},body:JSON.stringify(body)});
  return {code:response.status,body:await response.json()};
}
test('startup rejects absent, production and non-loopback emulator config', () => {
  assert.throws(() => requireEmulators({}));
  assert.throws(() => requireEmulators({GCLOUD_PROJECT:'production',FIRESTORE_EMULATOR_HOST:'127.0.0.1:8080',FIREBASE_AUTH_EMULATOR_HOST:'127.0.0.1:9099'}));
  assert.throws(() => requireEmulators({GCLOUD_PROJECT:'demo-reelio-stage5',FIRESTORE_EMULATOR_HOST:'evil:8080',FIREBASE_AUTH_EMULATOR_HOST:'127.0.0.1:9099'}));
});
test('anonymous users have distinct identities; token refresh preserves UID', async () => {
  assert.notEqual(alice.localId,bob.localId);
  const response = await fetch('http://127.0.0.1:9099/securetoken.googleapis.com/v1/token?key=emulator-only',{
    method:'POST',headers:{'content-type':'application/x-www-form-urlencoded'},
    body:new URLSearchParams({grant_type:'refresh_token',refresh_token:alice.refreshToken})
  });
  assert.equal(response.status,200); assert.equal((await response.json()).user_id,alice.localId);
});
test('missing and invalid auth denied', async () => {
  assert.equal((await send(op(),null)).code,401);
  assert.equal((await send(op(),{idToken:'invalid'})).code,401);
});
test('valid mutation and receipt committed atomically, retry idempotent', async () => {
  const request=op(); const first=await send(request); const second=await send(request);
  assert.equal(first.code,200); assert.equal(first.body.status,'ACCEPTED');
  assert.deepEqual(first,second); assert.equal(first.body.result.revision,1);
  const entity=await service.db.doc(`users/${alice.localId}/categories/${request.entityId}`).get();
  const receipt=await service.db.doc(`users/${alice.localId}/receipts/${request.operationId}`).get();
  assert.deepEqual(entity.data(),receipt.data().result);
});
test('UID comes from verified token; clients cannot supply owner or receipt fields', async () => {
  for(const extra of [{uid:bob.localId},{revision:900},{status:'ACCEPTED'},{serverUpdatedAt:0}])
    assert.equal((await send(op(extra))).code,400);
});
test('same document and operation IDs isolated between UIDs', async () => {
  const request=op(); const a=await send(request); const b=await send({...request,payload:{name:'Bob'}},bob);
  assert.equal(a.body.result.uid,alice.localId); assert.equal(b.body.result.uid,bob.localId);
  assert.notEqual(a.body.result.payload.name,b.body.result.payload.name);
});
test('operation identity reuse with different payload rejected', async () => {
  const request=op(); await send(request);
  assert.equal((await send({...request,payload:{name:'Changed'}})).code,409);
});
test('parallel duplicate delivery advances revision once', async () => {
  const request=op(); const responses=await Promise.all(Array.from({length:5},()=>send(request)));
  for(const response of responses) assert.deepEqual(response,responses[0]);
  assert.equal(responses[0].body.result.revision,1);
});
test('concurrent edit/edit retains conflict and does not overwrite winner', async () => {
  const request=op(); await send(request);
  const changes=['A','B'].map(name=>op({entityId:request.entityId,kind:'UPDATE',baseRevision:1,payload:{name}}));
  const responses=await Promise.all(changes.map(change=>send(change)));
  assert.deepEqual(responses.map(r=>r.body.status).sort(),['ACCEPTED','CONFLICT']);
  const loser=responses.findIndex(r=>r.body.status==='CONFLICT');
  assert.deepEqual(await send(changes[loser]),responses[loser]);
});
test('delete/edit race has one winner; unresolved intent preserved in conflict receipt', async () => {
  const request=op(); await send(request);
  const deletion=op({entityId:request.entityId,kind:'DELETE',baseRevision:1,payload:{}});
  const edit=op({entityId:request.entityId,kind:'UPDATE',baseRevision:1,payload:{name:'Edit'}});
  const responses=await Promise.all([send(deletion),send(edit)]);
  assert.deepEqual(responses.map(r=>r.body.status).sort(),['ACCEPTED','CONFLICT']);
  assert.ok(responses.find(r=>r.body.status==='CONFLICT').body.request);
});
test('tombstones cannot be resurrected, including CREATE and higher client revision', async () => {
  const request=op(); await send(request);
  const deletion=await send(op({entityId:request.entityId,kind:'DELETE',baseRevision:1,payload:{}}));
  assert.equal(deletion.body.result.deleted,true);
  for(const kind of ['CREATE','UPDATE']) {
    const response=await send(op({entityId:request.entityId,kind,baseRevision:kind==='CREATE'?0:2}));
    assert.equal(response.body.status,'CONFLICT'); assert.equal(response.body.result.deleted,true);
  }
});
test('out of order revisions do not overwrite newer state', async () => {
  const request=op(); await send(request);
  await send(op({entityId:request.entityId,kind:'UPDATE',baseRevision:1}));
  const stale=await send(op({entityId:request.entityId,kind:'UPDATE',baseRevision:1,payload:{name:'Stale'}}));
  assert.equal(stale.body.status,'CONFLICT'); assert.equal(stale.body.result.revision,2);
});
test('clock fields rejected; timestamps cannot choose winners', async () => {
  assert.equal((await send(op({clientTimestamp:-999999999}))).code,400);
  assert.equal((await send(op({clientTimestamp:999999999999999}))).code,400);
});
test('strict field/type/schema validation and bounded UTF-8 payloads', async () => {
  for(const override of [{schemaVersion:2},{baseRevision:-1},{baseRevision:1.5},{entityType:'receipts'},
    {entityId:'a/b'},{operationId:'..'},{kind:'UPSERT'},{payload:{name:1}},{payload:{name:'x',extra:true}},
    {payload:{name:'é'.repeat(129)}},{kind:'DELETE',baseRevision:1,payload:{'':'unexpected'}},
    {payload:{'name,extra':'unexpected'}}]) assert.equal((await send(op(override))).code,400);
  assert.equal((await send(op({payload:{name:'é'.repeat(128)}}))).body.status,'ACCEPTED');
});
test('transcripts and oversized body rejected before Firestore', async () => {
  assert.equal((await send(op({entityType:'reels',payload:{transcript:'secret'}}))).code,400);
  assert.equal((await send(op({payload:{name:'x'.repeat(70000)}}))).code,413);
});
test('import eligibility field cannot authorize upload', async () => {
  assert.equal((await send(op({syncState:'IMPORTED'}))).code,400);
});
test('client switching cannot change previously accepted UID or receipt', async () => {
  const request=op(); const accepted=await send(request,alice);
  await send(op(),bob);
  assert.deepEqual(await send(request,alice),accepted);
  assert.equal(accepted.body.result.uid,alice.localId);
});
test('new service instance reconciles the same immutable receipt', async () => {
  const request=op(); const first=await send(request);
  const restarted=await createAcceptanceService();
  await new Promise(resolve=>restarted.server.listen(0,'127.0.0.1',resolve));
  try {
    const response=await fetch(`http://127.0.0.1:${restarted.server.address().port}/mutations`,{
      method:'POST',headers:{authorization:`Bearer ${alice.idToken}`,'content-type':'application/json'},body:JSON.stringify(request)
    });
    assert.deepEqual(await response.json(),first.body);
  } finally { await restarted.close(); }
});
