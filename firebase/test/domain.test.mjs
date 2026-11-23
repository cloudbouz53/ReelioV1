import { before, after, test } from 'node:test';
import assert from 'node:assert/strict';
import { createAcceptanceService } from '../service/acceptance.mjs';
let service, token, uid, origin, seq=0;
before(async()=>{
  const response=await fetch('http://127.0.0.1:9099/identitytoolkit.googleapis.com/v1/accounts:signUp?key=emulator-only',{
    method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({returnSecureToken:true})});
  const account=await response.json();
  token=account.idToken; uid=account.localId;
  service=await createAcceptanceService();
  await new Promise(resolve=>service.server.listen(0,'127.0.0.1',resolve));
  origin=`http://127.0.0.1:${service.server.address().port}`;
});
after(async()=>{await service?.close();});
function mutation(entityType,entityId,payload,kind='CREATE',baseRevision=0) {
  return {operationId:`domain-${++seq}`,schemaVersion:1,entityType,entityId,payload,kind,baseRevision};
}
async function send(body) {
  const response=await fetch(`${origin}/mutations`,{method:'POST',headers:{authorization:`Bearer ${token}`,'content-type':'application/json'},body:JSON.stringify(body)});
  return {code:response.status,body:await response.json()};
}
function receiptDoc(operationId) {
  return service.db.collection('users').doc(uid).collection('receipts').doc(operationId).get();
}
const reel={title:'Synthetic',originalUrl:'https://example.invalid/reel',platform:'other'};
test('valid reel/note/membership payloads and explicit category detachment',async()=>{
  assert.equal((await send(mutation('reels','parent',reel))).body.status,'ACCEPTED');
  assert.equal((await send(mutation('notes','note',{reelId:'parent'}))).body.status,'ACCEPTED');
  assert.equal((await send(mutation('categories','category',{name:'Category'}))).body.status,'ACCEPTED');
  assert.equal((await send(mutation('memberships','parent',{reelId:'parent',categoryId:'category'}))).body.status,'ACCEPTED');
  // Production semantics (FirestoreSyncTransport): a CAS-eligible category DELETE with a live
  // reference is an ordering wait. It is refused without a receipt, so the same immutable request
  // can be accepted once the reference is detached.
  const deletion=mutation('categories','category',{},'DELETE',1);
  const waiting=await send(deletion);
  assert.equal(waiting.code,423);
  assert.deepEqual(waiting.body,{error:'REFERENCES_PENDING'});
  assert.equal((await receiptDoc(deletion.operationId)).exists,false);
  assert.equal((await send(mutation('memberships','parent',{reelId:'parent',categoryId:null},'UPDATE',1))).body.status,'ACCEPTED');
  const accepted=await send(deletion);
  assert.equal(accepted.body.status,'ACCEPTED');
  assert.deepEqual(accepted.body.request,deletion);
  assert.equal(accepted.body.result.revision,2);
  assert.equal(accepted.body.result.deleted,true);
  // The decided request replays its own durable receipt, never a re-decision.
  assert.deepEqual((await send(deletion)).body,accepted.body);
  // A different request against the tombstone is a recorded conflict.
  assert.equal((await send(mutation('categories','category',{},'DELETE',1))).body.status,'CONFLICT');
});
test('stale category DELETE with a live reference is a recorded conflict, not a wait',async()=>{
  assert.equal((await send(mutation('reels','stale-parent',reel))).body.status,'ACCEPTED');
  assert.equal((await send(mutation('categories','stale-category',{name:'Before'}))).body.status,'ACCEPTED');
  assert.equal((await send(mutation('memberships','stale-parent',{reelId:'stale-parent',categoryId:'stale-category'}))).body.status,'ACCEPTED');
  assert.equal((await send(mutation('categories','stale-category',{name:'After'},'UPDATE',1))).body.status,'ACCEPTED');
  const stale=mutation('categories','stale-category',{},'DELETE',1);
  const decided=await send(stale);
  assert.equal(decided.body.status,'CONFLICT');
  assert.equal(decided.body.result.revision,2);
  assert.equal((await receiptDoc(stale.operationId)).exists,true);
});
test('DELETE of a tombstoned category is a recorded conflict even with a live reference',async()=>{
  assert.equal((await send(mutation('reels','orphan-parent',reel))).body.status,'ACCEPTED');
  assert.equal((await send(mutation('categories','orphan-category',{name:'Orphaned'}))).body.status,'ACCEPTED');
  assert.equal((await send(mutation('memberships','orphan-parent',{reelId:'orphan-parent',categoryId:'orphan-category'}))).body.status,'ACCEPTED');
  // The documented production check-then-commit race can leave this state; reproduce it directly.
  await service.db.collection('users').doc(uid).collection('categories').doc('orphan-category')
    .set({id:'orphan-category',uid,schemaVersion:1,revision:2,deleted:true,payload:{}});
  const late=mutation('categories','orphan-category',{},'DELETE',1);
  assert.equal((await send(late)).body.status,'CONFLICT');
  assert.equal((await receiptDoc(late.operationId)).exists,true);
});
test('missing and cross-UID references held as conflicts',async()=>{
  const response=await fetch('http://127.0.0.1:9099/identitytoolkit.googleapis.com/v1/accounts:signUp?key=emulator-only',{
    method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({returnSecureToken:true})});
  const other=(await response.json()).idToken;
  const created=await fetch(`${origin}/mutations`,{method:'POST',headers:{authorization:`Bearer ${other}`,'content-type':'application/json'},
    body:JSON.stringify(mutation('reels','other-account-reel',reel))});
  assert.equal((await created.json()).status,'ACCEPTED');
  assert.equal((await send(mutation('notes','cross-owner-note',{reelId:'other-account-reel'}))).body.status,'CONFLICT');
  assert.equal((await send(mutation('notes','orphan',{reelId:'missing'}))).body.status,'CONFLICT');
  assert.equal((await send(mutation('memberships','missing',{reelId:'missing',categoryId:null}))).body.status,'CONFLICT');
});
test('tombstoned parent prevents new notes and memberships',async()=>{
  await send(mutation('reels','deleted-parent',reel));
  await send(mutation('reels','deleted-parent',{},'DELETE',1));
  assert.equal((await send(mutation('notes','deleted-note',{reelId:'deleted-parent'}))).body.status,'CONFLICT');
  assert.equal((await send(mutation('memberships','deleted-parent',{reelId:'deleted-parent',categoryId:null}))).body.status,'CONFLICT');
});
test('note metadata accepts only its parent and rejects any body, including short text',async()=>{
  await send(mutation('reels','size-parent',reel));
  assert.equal((await send(mutation('notes','size-note',{reelId:'size-parent'}))).body.status,'ACCEPTED');
  for (const field of ['text','body','transcript','summary','explanation','media','accessToken','signedUrl']) {
    assert.equal((await send(mutation('notes',`forbidden-${field}`,{reelId:'size-parent',[field]:'private'}))).code,400);
  }
});
test('all metadata entities reject private fields and reels reject credential URLs',async()=>{
  const samples={reels:reel,categories:{name:'Label'},notes:{reelId:'parent'},memberships:{reelId:'parent',categoryId:null}};
  for (const [kind,payload] of Object.entries(samples)) {
    for (const field of ['transcriptJson','summary','processingJson','mediaJson','accessToken','signedUrl']) {
      assert.equal((await send(mutation(kind,kind==='memberships'?'parent':`private-${++seq}`,{...payload,[field]:'PRIVATE'}))).code,400);
    }
  }
  for (const originalUrl of ['https://example.invalid/r?token=PRIVATE','https://user:secret@example.invalid/r','https://example.invalid/r#PRIVATE','https://example.invalid/r?']) {
    assert.equal((await send(mutation('reels',`private-url-${++seq}`,{...reel,originalUrl}))).code,400);
  }
});
test('request body accepts 32768 bytes and rejects 32769 bytes',async()=>{
  const request=mutation('categories','body-boundary',{name:'Boundary'});
  const json=JSON.stringify(request);
  const submit=body=>fetch(`${origin}/mutations`,{method:'POST',headers:{authorization:`Bearer ${token}`,'content-type':'application/json'},body});
  const accepted=await submit(json.padEnd(32768,' '));
  assert.equal(accepted.status,200); assert.equal((await accepted.json()).status,'ACCEPTED');
  const rejected=await submit(json.padEnd(32769,' '));
  assert.equal(rejected.status,413);
});
test('service unavailability leaves request reusable after recovery',async()=>{
  const request=mutation('categories','network-recovery',{name:'Recovery'});
  const disconnected=await createAcceptanceService();
  await new Promise(resolve=>disconnected.server.listen(0,'127.0.0.1',resolve));
  const port=disconnected.server.address().port;
  await disconnected.close();
  await assert.rejects(fetch(`http://127.0.0.1:${port}/mutations`,{method:'POST',headers:{authorization:`Bearer ${token}`,'content-type':'application/json'},body:JSON.stringify(request)}));
  const accepted=await send(request);
  assert.equal(accepted.body.status,'ACCEPTED'); assert.deepEqual(await send(request),accepted);
});
