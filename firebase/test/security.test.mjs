import { after, before, test } from 'node:test';
import { readFile } from 'node:fs/promises';
import { initializeTestEnvironment, assertFails, assertSucceeds } from '@firebase/rules-unit-testing';
import { doc, getDoc, setDoc, updateDoc, deleteDoc, collection, getDocs } from 'firebase/firestore';

let env;
before(async () => {
  env = await initializeTestEnvironment({projectId: 'demo-reelio-stage5', firestore: {
    host: '127.0.0.1', port: 8080, rules: await readFile(new URL('../firestore.rules', import.meta.url), 'utf8')
  }});
  await env.withSecurityRulesDisabled(async context => {
    await setDoc(doc(context.firestore(), 'users/alice/categories/a'), {id:'a', uid:'alice', revision:1});
    await setDoc(doc(context.firestore(), 'users/alice/receipts/op'), {status:'ACCEPTED'});
  });
});
after(async () => { await env?.cleanup(); });

test('unauthenticated reads denied', async () => {
  await assertFails(getDoc(doc(env.unauthenticatedContext().firestore(), 'users/alice/categories/a')));
});
test('unauthenticated and cross-account writes denied', async () => {
  for(const context of [env.unauthenticatedContext(),env.authenticatedContext('bob')]) {
    await assertFails(setDoc(doc(context.firestore(),'users/alice/categories/a'),{name:'Unauthorized'}));
  }
});
test('own entity reads allowed', async () => {
  await assertSucceeds(getDoc(doc(env.authenticatedContext('alice').firestore(), 'users/alice/categories/a')));
});
test('cross UID reads and queries denied', async () => {
  const db = env.authenticatedContext('bob').firestore();
  await assertFails(getDoc(doc(db, 'users/alice/categories/a')));
  await assertFails(getDocs(collection(db, 'users/alice/categories')));
});
test('own receipt readable but not forgeable', async () => {
  const db = env.authenticatedContext('alice').firestore();
  await assertSucceeds(getDoc(doc(db, 'users/alice/receipts/op')));
  await assertFails(setDoc(doc(db, 'users/alice/receipts/forged'), {status:'ACCEPTED'}));
  await assertFails(updateDoc(doc(db, 'users/alice/receipts/op'), {status:'CONFLICT'}));
  await assertFails(deleteDoc(doc(db, 'users/alice/receipts/op')));
});
for (const kind of ['reels','categories','notes','memberships']) {
  test(`all direct ${kind} writes denied including malformed and oversized payloads`, async () => {
    const db = env.authenticatedContext('alice').firestore();
    const ref = doc(db, `users/alice/${kind}/a`);
    for (const body of [{id:'a',uid:'alice',schemaVersion:1,revision:1}, {uid:'bob'}, {transcript:'x'.repeat(70000)}]) {
      await assertFails(setDoc(ref, body));
    }
    for (const field of ['text','body','transcriptJson','summary','processingJson','mediaJson','accessToken','signedUrl']) {
      await assertFails(setDoc(ref, {id:'a',uid:'alice',schemaVersion:1,revision:1,payload:{[field]:'PRIVATE'}}));
    }
    await assertFails(updateDoc(ref, {revision:999}));
    await assertFails(deleteDoc(ref));
  });
}
test('unspecified collections denied even to owner', async () => {
  const db = env.authenticatedContext('alice').firestore();
  await assertFails(getDoc(doc(db, 'users/alice/private/a')));
  await assertFails(setDoc(doc(db, 'users/alice/private/a'), {ok:true}));
  await assertFails(getDoc(doc(db, 'users/alice')));
});
