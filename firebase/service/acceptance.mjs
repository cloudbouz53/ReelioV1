import { createServer } from 'node:http';
import { randomUUID, generateKeyPairSync } from 'node:crypto';
import { isDeepStrictEqual } from 'node:util';
import { initializeApp, deleteApp, cert } from 'firebase-admin/app';
import { getAuth } from 'firebase-admin/auth';
import { getFirestore } from 'firebase-admin/firestore';

export const PROJECT = 'demo-reelio-stage5';
const COLLECTIONS = ['reels','categories','notes','memberships'];
const MAX_BODY = 32768;
class ProtocolError extends Error {
  constructor(status, code) { super(code); this.status=status; this.code=code; }
}
function reject(condition, code='INVALID_MUTATION') {
  if (!condition) throw new ProtocolError(400,code);
}
export function requireEmulators(env=process.env) {
  if (env.GCLOUD_PROJECT !== PROJECT || env.FIRESTORE_EMULATOR_HOST !== '127.0.0.1:8080' ||
      env.FIREBASE_AUTH_EMULATOR_HOST !== '127.0.0.1:9099' ||
      (env.GOOGLE_CLOUD_PROJECT && env.GOOGLE_CLOUD_PROJECT !== PROJECT)) {
    throw new Error('EMULATOR_CONFIGURATION_REQUIRED');
  }
}
function exact(value, keys) {
  reject(value !== null && typeof value === 'object' && !Array.isArray(value));
  const actual=Object.keys(value);
  reject(actual.length===keys.length && actual.every(key=>keys.includes(key)));
}
function identifier(value) { reject(typeof value==='string' && /^[A-Za-z0-9_-]{1,128}$/.test(value)); }
function text(value, max) { reject(typeof value==='string' && value.length>0 && Buffer.byteLength(value,'utf8')<=max); }
export function validateMutation(request) {
  exact(request,['operationId','schemaVersion','entityType','entityId','kind','baseRevision','payload']);
  identifier(request.operationId); identifier(request.entityId);
  reject(request.schemaVersion===1 && COLLECTIONS.includes(request.entityType));
  reject(['CREATE','UPDATE','DELETE'].includes(request.kind));
  reject(Number.isSafeInteger(request.baseRevision) && request.baseRevision>=0 && request.baseRevision<Number.MAX_SAFE_INTEGER);
  reject(request.kind==='CREATE' ? request.baseRevision===0 : request.baseRevision>0);
  if(request.kind==='DELETE') { exact(request.payload,[]); return; }
  switch(request.entityType) {
    case 'categories': exact(request.payload,['name']); text(request.payload.name,256); break;
    case 'reels':
      exact(request.payload,['title','originalUrl','platform']);
      text(request.payload.title,1024); text(request.payload.originalUrl,2048);
      reject(['instagram','facebook','tiktok','youtube','other'].includes(request.payload.platform));
      {
        let url;
        try { url=new URL(request.payload.originalUrl); } catch { reject(false); }
        reject(url.protocol==='https:' && url.hostname.length>0 && !url.username && !url.password && !url.search && !url.hash);
        // Reject even empty query/fragment delimiters, matching the Android URI boundary.
        reject(!request.payload.originalUrl.includes('?') && !request.payload.originalUrl.includes('#'));
      }
      break;
    case 'notes':
      // Note presence/parent only. Bodies remain on the originating device.
      exact(request.payload,['reelId']); identifier(request.payload.reelId); break;
    case 'memberships':
      exact(request.payload,['reelId','categoryId']); identifier(request.payload.reelId);
      reject(request.entityId===request.payload.reelId);
      if(request.payload.categoryId!==null) identifier(request.payload.categoryId);
      break;
  }
}

/** Non-receipt outcome of a CAS-eligible category DELETE that still has a live reference. */
const REFERENCES_PENDING=Symbol('REFERENCES_PENDING');

/** Only callable from the authenticated HTTP boundary below; no UID is accepted from the request body. */
async function accept(db, uid, request, metrics) {
  validateMutation(request);
  const root=db.collection('users').doc(uid);
  const entity=root.collection(request.entityType).doc(request.entityId);
  const receipt=root.collection('receipts').doc(request.operationId);
  return db.runTransaction(async tx => {
    metrics.transactionAttempts++;
    const prior=await tx.get(receipt);
    if(prior.exists) {
      const stored=prior.data();
      if(!isDeepStrictEqual(stored.request,request)) throw new ProtocolError(409,'OPERATION_ID_REUSED');
      return stored;
    }
    const snapshot=await tx.get(entity);
    const current=snapshot.exists?snapshot.data():null;
    let eligible=request.kind==='CREATE' ? current===null :
      current!==null && !current.deleted && current.revision===request.baseRevision;
    // References can never cross UID boundaries; all dependency reads precede writes.
    if(request.kind!=='DELETE' && ['notes','memberships'].includes(request.entityType)) {
      const parent=await tx.get(root.collection('reels').doc(request.payload.reelId));
      eligible=eligible && parent.exists && !parent.data().deleted;
      if(current && current.payload.reelId!==request.payload.reelId) eligible=false;
      if(request.entityType==='memberships' && request.payload.categoryId!==null) {
        const category=await tx.get(root.collection('categories').doc(request.payload.categoryId));
        eligible=eligible && category.exists && !category.data().deleted;
      }
    }
    // Do not implicitly detach memberships without durable user intent for that multi-entity operation.
    // Production parity (FirestoreSyncTransport.push): CAS is evaluated first. A stale, tombstoned or
    // missing target falls through to the CONFLICT receipt below; only a CAS-eligible DELETE that still
    // has a live reference is an ordering wait, answered WITHOUT a receipt so the same immutable request
    // can be accepted once the reference is detached.
    if(eligible && request.kind==='DELETE' && request.entityType==='categories') {
      const memberships=await tx.get(root.collection('memberships').where('payload.categoryId','==',request.entityId).where('deleted','==',false).limit(1));
      if(!memberships.empty) return REFERENCES_PENDING;
    }
    const result=eligible ? {id:request.entityId,uid,schemaVersion:1,revision:request.baseRevision+1,
      deleted:request.kind==='DELETE',payload:request.kind==='DELETE'?{}:request.payload} : current;
    const evidence={schemaVersion:1,request,status:eligible?'ACCEPTED':'CONFLICT',result};
    if(eligible) tx.set(entity,result);
    tx.create(receipt,evidence);
    return evidence;
  },{maxAttempts:5});
}

export async function createAcceptanceService() {
  requireEmulators(); // Fail before constructing any SDK client. Never use application-default production configuration.
  // Synthetic credentials prevent Application Default Credentials / metadata discovery.
  // This generated key is not registered with any service and cannot authorize production access.
  const {privateKey}=generateKeyPairSync('rsa',{modulusLength:2048,
    privateKeyEncoding:{type:'pkcs8',format:'pem'},publicKeyEncoding:{type:'spki',format:'pem'}});
  const app=initializeApp({projectId:PROJECT,credential:cert({projectId:PROJECT,
    clientEmail:`emulator@${PROJECT}.iam.gserviceaccount.com`,privateKey})},`stage5-${randomUUID()}`);
  const auth=getAuth(app), db=getFirestore(app);
  const metrics={requests:0,transactions:0,transactionAttempts:0,errors:0,durationsMs:[]};
  let inFlight=0;
  const server=createServer(async (req,res) => {
    const reply=(status,body) => {
      res.writeHead(status,{'content-type':'application/json','cache-control':'no-store'});
      res.end(JSON.stringify(body));
    };
    if(req.method!=='POST' || req.url!=='/mutations') { reply(404,{error:'NOT_FOUND'}); return; }
    if(!['127.0.0.1','::1','::ffff:127.0.0.1'].includes(req.socket.remoteAddress)) {
      reply(403,{error:'LOOPBACK_REQUIRED'}); return;
    }
    if(inFlight>=16) { reply(503,{error:'SYNC_BUSY'}); return; }
    inFlight++;
    metrics.requests++;
    const started=performance.now();
    try {
      requireEmulators();
      if(req.headers['content-type']!=='application/json') throw new ProtocolError(415,'JSON_REQUIRED');
      const header=req.headers.authorization;
      if(!header?.startsWith('Bearer ')) throw new ProtocolError(401,'AUTH_REQUIRED');
      let principal;
      try { principal=await auth.verifyIdToken(header.slice(7)); }
      catch { throw new ProtocolError(401,'AUTH_REQUIRED'); }
      identifier(principal.uid);
      const chunks=[]; let bytes=0;
      for await(const chunk of req) {
        bytes+=chunk.length;
        if(bytes>MAX_BODY) throw new ProtocolError(413,'PAYLOAD_TOO_LARGE');
        chunks.push(chunk);
      }
      let request;
      try { request=JSON.parse(Buffer.concat(chunks).toString('utf8')); }
      catch { throw new ProtocolError(400,'INVALID_JSON'); }
      validateMutation(request);
      metrics.transactions++;
      const decision=await accept(db,principal.uid,request,metrics);
      // 423: retryable ordering wait, no receipt written (production returns REFERENCES_PENDING).
      if(decision===REFERENCES_PENDING) { reply(423,{error:'REFERENCES_PENDING'}); return; }
      reply(200,decision);
    } catch(error) {
      metrics.errors++;
      // Never disclose SDK exception messages, tokens, UIDs, request content or stacks.
      reply(error instanceof ProtocolError?error.status:503,{error:error instanceof ProtocolError?error.code:'SYNC_UNAVAILABLE'});
    } finally {
      inFlight--;
      // Bounded, content-free instrumentation; no per-UID labels.
      metrics.durationsMs.push(performance.now()-started);
      if(metrics.durationsMs.length>256) metrics.durationsMs.shift();
    }
  });
  server.requestTimeout=15000; server.headersTimeout=10000;
  return {server,db,metrics,close:async()=>{
    await new Promise((resolve,reject)=>server.close(error=>error?reject(error):resolve()));
    await db.terminate(); await deleteApp(app);
  }};
}
