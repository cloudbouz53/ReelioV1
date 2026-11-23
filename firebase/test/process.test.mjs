import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawn } from 'node:child_process';
import { once } from 'node:events';

async function start() {
  // Bind an ephemeral port so a stale listener from an earlier run can never make this suite fail.
  const child=spawn(process.execPath,['service/main.mjs'],{cwd:new URL('..',import.meta.url),
    env:{...process.env,REELIO_ACCEPTANCE_PORT:'0'},stdio:['ignore','pipe','pipe']});
  let port=null;
  await new Promise((resolve,reject)=>{
    const timeout=setTimeout(()=>{child.kill('SIGKILL');reject(new Error('SERVICE_START_TIMEOUT'));},10000);
    child.once('error',error=>{clearTimeout(timeout);reject(error);});
    child.once('exit',()=>{clearTimeout(timeout);reject(new Error('SERVICE_START_EXIT'));});
    child.stdout.on('data',chunk=>{
      const match=chunk.toString().match(/listening on 127\.0\.0\.1:(\d+)/);
      if(match){port=Number(match[1]);clearTimeout(timeout);resolve();}
    });
    child.stderr.resume();
  });
  return {child, origin:`http://127.0.0.1:${port}`};
}
async function kill(child) {
  const exited=once(child,'exit'); child.kill('SIGKILL'); await exited;
}
test('real service process restart after discarded acknowledgement retains idempotency',async()=>{
  const auth=await fetch('http://127.0.0.1:9099/identitytoolkit.googleapis.com/v1/accounts:signUp?key=emulator-only',{
    method:'POST',headers:{'content-type':'application/json'},body:JSON.stringify({returnSecureToken:true})});
  const token=(await auth.json()).idToken;
  const request={operationId:'process-restart',schemaVersion:1,entityType:'categories',entityId:'process-category',kind:'CREATE',baseRevision:0,payload:{name:'Restart'}};
  let child=null, origin=null;
  const submit=()=>fetch(`${origin}/mutations`,{method:'POST',headers:{authorization:`Bearer ${token}`,'content-type':'application/json'},body:JSON.stringify(request)});
  ({child, origin}=await start());
  try {
    const first=await submit(); assert.equal(first.status,200);
    await first.body.cancel(); // Application does not persist any acknowledgement.
    await kill(child); child=null;
    ({child, origin}=await start());
    const retry=await submit(); const receipt=await retry.json();
    assert.equal(retry.status,200); assert.equal(receipt.status,'ACCEPTED'); assert.equal(receipt.result.revision,1);
    assert.deepEqual(await (await submit()).json(),receipt);
  } finally {if(child)await kill(child);}
});
