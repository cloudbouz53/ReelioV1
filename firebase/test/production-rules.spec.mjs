// Security-rule enforcement tests for the production direct-write data path.
//
// Run against the Firestore emulator:
//   npx firebase-tools emulators:exec --only firestore --project demo-reelio \
//     "node --test test/production-rules.spec.mjs"
//
// Named *.spec.mjs on purpose: `npm test` runs test/*.test.mjs, which needs no emulator.
import { test, before, after } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { initializeTestEnvironment, assertFails, assertSucceeds } from '@firebase/rules-unit-testing';
import { doc, getDoc, setDoc, updateDoc, deleteDoc, writeBatch } from 'firebase/firestore';

// Fail closed: this suite may only ever run against a demo emulator project, never a production one.
const PROJECT = process.env.REELIO_RULES_PROJECT ?? 'demo-reelio';
if (!PROJECT.startsWith('demo-')) throw new Error('DEMO_PROJECT_REQUIRED');
let env;

before(async () => {
  env = await initializeTestEnvironment({
    projectId: PROJECT,
    firestore: { host: '127.0.0.1', port: 8080, rules: readFileSync('firestore.rules', 'utf8') }
  });
});

after(async () => { await env?.cleanup(); });

const alice = () => env.authenticatedContext('alice').firestore();
const mallory = () => env.authenticatedContext('mallory').firestore();
const anonymous = () => env.unauthenticatedContext().firestore();

const reel = (revision = 1, over = {}) => ({
  id: 'reel-1', uid: 'alice', schemaVersion: 1, revision, deleted: false,
  payload: { title: 'A reel', originalUrl: 'https://www.instagram.com/reel/abc', platform: 'instagram' },
  ...over
});
const category = (revision = 1, over = {}) => ({
  id: 'cat-1', uid: 'alice', schemaVersion: 1, revision, deleted: false,
  payload: { name: 'Travel' }, ...over
});
const receipt = (request, status = 'ACCEPTED', result = null) =>
  ({ schemaVersion: 1, request, status, result });
const createEnvelope = (over = {}) => ({
  operationId: 'op-1', schemaVersion: 1, entityType: 'reels', entityId: 'reel-1',
  kind: 'CREATE', baseRevision: 0,
  payload: { title: 'A reel', originalUrl: 'https://www.instagram.com/reel/abc', platform: 'instagram' },
  ...over
});

test('owner isolation', async () => {
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-1'), reel()));
  await assertFails(getDoc(doc(mallory(), 'users/alice/reels/reel-1')));
  await assertSucceeds(getDoc(doc(alice(), 'users/alice/reels/reel-1')));
  await assertFails(setDoc(doc(mallory(), 'users/alice/reels/reel-2'), { ...reel(), id: 'reel-2', uid: 'alice' }));
  // A forged owner field is refused even in the attacker's own tree.
  await assertFails(setDoc(doc(mallory(), 'users/mallory/reels/reel-3'), { ...reel(), id: 'reel-3', uid: 'alice' }));
  await assertFails(getDoc(doc(anonymous(), 'users/alice/reels/reel-1')));
});

test('document shape is exact', async () => {
  await assertFails(setDoc(doc(alice(), 'users/alice/reels/extra'), { ...reel(), id: 'extra', updatedAt: 1 }));
  const { deleted, ...missing } = reel();
  await assertFails(setDoc(doc(alice(), 'users/alice/reels/missing'), { ...missing, id: 'missing' }));
  // Document id must match the field.
  await assertFails(setDoc(doc(alice(), 'users/alice/reels/mismatch'), { ...reel(), id: 'other' }));
});

test('revisions are forward-only and creates start at 1', async () => {
  await assertFails(setDoc(doc(alice(), 'users/alice/reels/skipped'), { ...reel(2), id: 'skipped' }));
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-rev'), { ...reel(1), id: 'reel-rev' }));
  await assertFails(setDoc(doc(alice(), 'users/alice/reels/reel-rev'), { ...reel(3), id: 'reel-rev' }));
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-rev'), { ...reel(2), id: 'reel-rev' }));
});

test('tombstones are terminal and hard deletes are refused', async () => {
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-t'), { ...reel(1), id: 'reel-t' }));
  await assertSucceeds(
    setDoc(doc(alice(), 'users/alice/reels/reel-t'), { ...reel(2), id: 'reel-t', deleted: true, payload: {} })
  );
  // No edit resurrection.
  await assertFails(setDoc(doc(alice(), 'users/alice/reels/reel-t'), { ...reel(3), id: 'reel-t' }));
  // No second tombstone.
  await assertFails(
    setDoc(doc(alice(), 'users/alice/reels/reel-t'), { ...reel(3), id: 'reel-t', deleted: true, payload: {} })
  );
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-d'), { ...reel(1), id: 'reel-d' }));
  await assertFails(deleteDoc(doc(alice(), 'users/alice/reels/reel-d')));
});

test('payload is validated per kind', async () => {
  await assertFails(
    setDoc(doc(alice(), 'users/alice/reels/badplat'), { ...reel(), id: 'badplat', payload: { title: 'x', originalUrl: 'https://a/b', platform: 'myspace' } })
  );
  await assertFails(
    setDoc(doc(alice(), 'users/alice/reels/badurl'), { ...reel(), id: 'badurl', payload: { title: 'x', originalUrl: 'https://a/b?token=1', platform: 'instagram' } })
  );
  await assertFails(
    setDoc(doc(alice(), 'users/alice/reels/http'), { ...reel(), id: 'http', payload: { title: 'x', originalUrl: 'http://a/b', platform: 'instagram' } })
  );
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/categories/cat-1'), category()));
  await assertFails(setDoc(doc(alice(), 'users/alice/categories/cat-empty'), { ...category(), id: 'cat-empty', payload: { name: '' } }));
});

test('references must resolve to live parents', async () => {
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-ref'), { ...reel(1), id: 'reel-ref' }));
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/categories/cat-ref'), { ...category(1), id: 'cat-ref' }));
  // Note with a live reel is allowed.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/notes/note-1'), {
    id: 'note-1', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false, payload: { reelId: 'reel-ref' }
  }));
  // Note on a missing reel is refused.
  await assertFails(setDoc(doc(alice(), 'users/alice/notes/note-x'), {
    id: 'note-x', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false, payload: { reelId: 'ghost' }
  }));
  // Membership is keyed by its reel and needs a live category.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/memberships/reel-ref'), {
    id: 'reel-ref', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { reelId: 'reel-ref', categoryId: 'cat-ref' }
  }));
  // A membership whose id is not its reel is refused.
  await assertFails(setDoc(doc(alice(), 'users/alice/memberships/other'), {
    id: 'other', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { reelId: 'reel-ref', categoryId: 'cat-ref' }
  }));
  // A tombstoned category is no longer a live parent.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/categories/cat-dead'), { ...category(1), id: 'cat-dead' }));
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/categories/cat-dead'), { ...category(2), id: 'cat-dead', deleted: true, payload: {} }));
  await assertFails(setDoc(doc(alice(), 'users/alice/memberships/reel-dead'), {
    id: 'reel-dead', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { reelId: 'reel-ref', categoryId: 'cat-dead' }
  }));
  await assertFails(setDoc(doc(alice(), 'users/alice/memberships/reel-dead'), {
    id: 'reel-dead', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { reelId: 'reel-dead', categoryId: 'cat-ref' }
  }));
});

test('a canonical knowledge reel may parent a membership', async () => {
  // A processed reel is one whole document under `knowledge/{reelId}`; it may have no `reels`
  // metadata document at all. The membership must still resolve a live owner record.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/knowledge/reel-canon'), { ...knowledge(1), id: 'reel-canon' }));
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/categories/cat-canon'), { ...category(1), id: 'cat-canon' }));
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/memberships/reel-canon'), {
    id: 'reel-canon', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { reelId: 'reel-canon', categoryId: 'cat-canon' }
  }));
  // Detaching is a live update with a null category, not a tombstone.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/memberships/reel-canon'), {
    id: 'reel-canon', uid: 'alice', schemaVersion: 1, revision: 2, deleted: false,
    payload: { reelId: 'reel-canon', categoryId: null }
  }));

  // A tombstoned knowledge record is not a live parent.
  await assertSucceeds(kdoc('reel-canon-dead', 1, knowledge(1, { id: 'reel-canon-dead' })));
  await assertSucceeds(kdoc('reel-canon-dead', 2, knowledge(2, { id: 'reel-canon-dead', deleted: true, payload: {} })));
  await assertFails(setDoc(doc(alice(), 'users/alice/memberships/reel-canon-dead'), {
    id: 'reel-canon-dead', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { reelId: 'reel-canon-dead', categoryId: 'cat-canon' }
  }));

  // The metadata projection stays authoritative when it exists: a tombstoned reel denies a
  // membership even if an untombstoned knowledge document is still present.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-canon-both'), { ...reel(1), id: 'reel-canon-both' }));
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-canon-both'), {
    ...reel(2), id: 'reel-canon-both', deleted: true, payload: {}
  }));
  await assertSucceeds(kdoc('reel-canon-both', 1, knowledge(1, { id: 'reel-canon-both' })));
  await assertFails(setDoc(doc(alice(), 'users/alice/memberships/reel-canon-both'), {
    id: 'reel-canon-both', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { reelId: 'reel-canon-both', categoryId: 'cat-canon' }
  }));
});

test('receipts are immutable, replay-safe evidence', async () => {
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-r'), { ...reel(1), id: 'reel-r' }));
  // ACCEPTED must correspond to a document at baseRevision + 1.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/receipts/op-ok'), receipt(createEnvelope({ operationId: 'op-ok', entityId: 'reel-r' }))));
  await assertFails(setDoc(doc(alice(), 'users/alice/receipts/op-bad'), receipt(createEnvelope({ operationId: 'op-bad', entityId: 'reel-r', baseRevision: 5 }))));
  // The operation id must match the envelope.
  await assertFails(setDoc(doc(alice(), 'users/alice/receipts/op-mismatch'), receipt(createEnvelope({ operationId: 'op-other', entityId: 'reel-r' }))));
  // Immutable.
  await assertFails(updateDoc(doc(alice(), 'users/alice/receipts/op-ok'), { status: 'CONFLICT' }));
  await assertFails(deleteDoc(doc(alice(), 'users/alice/receipts/op-ok')));
  // Unknown status is refused.
  await assertFails(setDoc(doc(alice(), 'users/alice/receipts/op-status'), receipt(createEnvelope({ operationId: 'op-status', entityId: 'reel-r' }), 'MAYBE')));
  // A stranger cannot write a receipt into alice's tree.
  await assertFails(setDoc(doc(mallory(), 'users/alice/receipts/op-forged'), receipt(createEnvelope({ operationId: 'op-forged', entityId: 'reel-r' }))));
});

test('a document and its acceptance receipt commit together', async () => {
  // This is what the device actually does: one atomic commit writes the entity and the receipt that
  // attests it (`FirestoreSyncTransport.commit`). Rules `get()` cannot see a document written by the
  // same commit, so it is `null` there — and dereferencing it used to throw a null-value evaluation
  // error that denied the whole commit. Every first write was therefore impossible.
  const client = alice();
  const first = writeBatch(client);
  first.set(doc(client, 'users/alice/reels/reel-atomic'), { ...reel(1), id: 'reel-atomic' });
  first.set(
    doc(client, 'users/alice/receipts/op-atomic'),
    receipt(createEnvelope({ operationId: 'op-atomic', entityId: 'reel-atomic' })),
  );
  await assertSucceeds(first.commit());

  // The receipt really is durable evidence, and the follow-up update path still pins the revision.
  const second = writeBatch(client);
  second.set(doc(client, 'users/alice/reels/reel-atomic'), { ...reel(2), id: 'reel-atomic' });
  second.set(
    doc(client, 'users/alice/receipts/op-atomic-2'),
    receipt(createEnvelope({ operationId: 'op-atomic-2', entityId: 'reel-atomic', kind: 'UPDATE', baseRevision: 1 })),
  );
  await assertSucceeds(second.commit());

  // A receipt that attests a document nobody wrote — not before, not in this commit — has nothing to
  // compare against, so it is refused rather than stored as a fake acceptance.
  const orphan = writeBatch(client);
  orphan.set(
    doc(client, 'users/alice/receipts/op-orphan'),
    receipt(createEnvelope({ operationId: 'op-orphan', entityId: 'never-written' })),
  );
  await assertFails(orphan.commit());

  // Accepting revision 2 when the document already sits at revision 2 is legitimate evidence.
  await assertSucceeds(
    setDoc(
      doc(client, 'users/alice/receipts/op-existing'),
      receipt(createEnvelope({ operationId: 'op-existing', entityId: 'reel-atomic', kind: 'UPDATE', baseRevision: 1 })),
    ),
  );

  // Accepting revision 1 is stale: the document is past it, so acceptance cannot be claimed for it.
  await assertFails(
    setDoc(
      doc(client, 'users/alice/receipts/op-stale'),
      receipt(createEnvelope({ operationId: 'op-stale', entityId: 'reel-atomic', kind: 'UPDATE', baseRevision: 0 })),
    ),
  );
});

// ---- Phase I recovery copy (T15) --------------------------------------------------------------
test('recovery copy is a new-ID knowledge CREATE whose receipt commits atomically', async () => {
  const client = alice();
  const copy = knowledge(1, {
    id: 'reel-copy',
    payload: knowledgePayload({
      notes: [{ id: 'note-copy', text: 'recovered note body' }]
    })
  });
  const atomic = writeBatch(client);
  atomic.set(doc(client, 'users/alice/knowledge/reel-copy'), copy);
  atomic.set(
    doc(client, 'users/alice/receipts/op-copy'),
    receipt(createEnvelope({
      operationId: 'op-copy', entityType: 'knowledge', entityId: 'reel-copy',
      payload: { title: 'A reel', originalUrl: 'https://www.instagram.com/reel/abc', platform: 'instagram' }
    }))
  );
  await assertSucceeds(atomic.commit());

  // Receipts are create-only and immutable: a client replay reads the existing evidence rather than
  // writing a second receipt, and the rules refuse a duplicate write outright.
  await assertFails(setDoc(
    doc(client, 'users/alice/receipts/op-copy'),
    receipt(createEnvelope({ operationId: 'op-copy', entityId: 'reel-copy' }))
  ));
  // The same operation id cannot be retargeted to another entity.
  await assertFails(setDoc(
    doc(alice(), 'users/alice/receipts/op-copy'),
    receipt(createEnvelope({ operationId: 'op-copy', entityId: 'reel-other' }))
  ));
  // Another owner can neither read the copy nor write a receipt into alice's tree.
  await assertFails(getDoc(doc(mallory(), 'users/alice/knowledge/reel-copy')));
  await assertFails(setDoc(
    doc(mallory(), 'users/alice/receipts/op-forged-copy'),
    receipt(createEnvelope({ operationId: 'op-forged-copy', entityId: 'reel-copy' }))
  ));
  // A tombstoned original stays terminal: no same-ID recreate and no hard delete.
  await assertSucceeds(setDoc(
    doc(client, 'users/alice/knowledge/reel-copy'),
    knowledge(2, { id: 'reel-copy', deleted: true, payload: {} })
  ));
  await assertFails(setDoc(doc(client, 'users/alice/knowledge/reel-copy'), copy));
  await assertFails(deleteDoc(doc(client, 'users/alice/knowledge/reel-copy')));
});

test('the legacy surface stays closed', async () => {
  await assertFails(setDoc(doc(alice(), 'library/reels'), { any: 'thing' }));
  await assertFails(setDoc(doc(alice(), 'legacy/data'), { any: 'thing' }));
  await assertFails(setDoc(doc(alice(), 'users/alice/unknown/x'), { any: 'thing' }));
  await assertFails(getDoc(doc(alice(), 'users/alice')));
});

// ---- Knowledge tier ---------------------------------------------------------------------------
// One document per reel carrying the complete record (AI output, tags, note bodies, R2 references).

const SCOPE = 'a'.repeat(32);
const objectKey = (kind = 'content', name = 'reel-1', ext = '') =>
  `u/${SCOPE}/${kind}/${name}${ext ? '.' + ext : ''}`;
const sha = (c = 'b') => c.repeat(64);

const knowledgePayload = (over = {}) => ({
  schemaVersion: 3,
  title: 'A reel',
  originalUrl: 'https://www.instagram.com/reel/abc',
  platform: 'instagram',
  createdAtMs: 1700000000000,
  ...over
});

// Every knowledge live write now carries the reviewed write-protocol marker (T2). A document stored
// before the marker exists has six fields and stays readable; only live writes require the marker.
const knowledge = (revision = 1, over = {}) => ({
  id: 'reel-k', uid: 'alice', schemaVersion: 1, revision, deleted: false,
  writeProtocol: 2, payload: knowledgePayload(), ...over
});

const kdoc = (name = 'reel-k', revision = 1, body = knowledge(revision)) =>
  setDoc(doc(alice(), `users/alice/knowledge/${name}`), { ...body, id: name });

test('a complete knowledge record is accepted', async () => {
  await assertSucceeds(kdoc('reel-k', 1, knowledge(1, {
    payload: knowledgePayload({
      processing: { status: 'COMPLETED', version: 3, stage: 'summary', models: { en: 'llama-3' } },
      summary: { ar: 'ملخص', en: 'A summary' },
      explanation: { en: 'Why it matters.' },
      keyPoints: [{ ar: 'نقطة', en: 'A point' }],
      actionItems: [{ en: 'Do the thing' }],
      tags: ['design', 'productivity'],
      media: [{
        kind: 'video', mime: 'video/mp4', sizeBytes: 10485760,
        sha256: sha(), objectKey: objectKey('video', 'reel-k', 'mp4')
      }],
      transcript: {
        objectKey: objectKey('transcript', 'reel-k', 'json'),
        mime: 'application/json', sizeBytes: 900000, sha256: sha('c')
      },
      notes: [{ id: 'note-1', text: 'My note body' }]
    })
  })));
});

test('canonical YouTube links publish without relaxing query restrictions', async () => {
  await assertSucceeds(kdoc('k-youtube', 1, knowledge(1, {
    payload: knowledgePayload({ platform: 'youtube', originalUrl: 'https://youtu.be/dQw4w9WgXcQ' })
  })));
  await assertFails(kdoc('k-watch-query', 1, knowledge(1, {
    payload: knowledgePayload({ platform: 'youtube', originalUrl: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ' })
  })));
});

test('knowledge is owner-isolated', async () => {
  await assertSucceeds(kdoc('k-iso'));
  await assertSucceeds(getDoc(doc(alice(), 'users/alice/knowledge/k-iso')));
  await assertFails(getDoc(doc(mallory(), 'users/alice/knowledge/k-iso')));
  await assertFails(getDoc(doc(anonymous(), 'users/alice/knowledge/k-iso')));
  await assertFails(setDoc(doc(mallory(), 'users/mallory/knowledge/x'), { ...knowledge(), id: 'x', uid: 'alice' }));
});

test('knowledge document shape and envelope are exact', async () => {
  await assertFails(kdoc('k-extra', 1, knowledge(1, {
    payload: knowledgePayload({ transcriptJson: 'raw room column' })
  })));
  await assertFails(kdoc('k-schema', 1, knowledge(1, { payload: knowledgePayload({ schemaVersion: 1 }) })));
  await assertFails(kdoc('k-plat', 1, knowledge(1, { payload: knowledgePayload({ platform: 'myspace' }) })));
  await assertFails(kdoc('k-url', 1, knowledge(1, {
    payload: knowledgePayload({ originalUrl: 'https://b.r2.cloudflarestorage.com/a?X-Amz-Signature=dead' })
  })));
  await assertFails(kdoc('k-http', 1, knowledge(1, {
    payload: knowledgePayload({ originalUrl: 'http://example.com/a' })
  })));
  await assertFails(kdoc('k-neg', 1, knowledge(1, { payload: knowledgePayload({ createdAtMs: -1 }) })));
});

test('knowledge content must stay within the inline budget or become an R2 reference', async () => {
  await assertSucceeds(kdoc('k-inline', 1, knowledge(1, {
    payload: knowledgePayload({ summary: { en: 'x'.repeat(8192) } })
  })));
  // A transcript this long can only be legal as an R2 overflow reference.
  await assertFails(kdoc('k-big', 1, knowledge(1, {
    payload: knowledgePayload({ transcript: 'x'.repeat(8193) })
  })));
});

test('R2 references are structurally pinned', async () => {
  const bad = (overflow) => kdoc('k-ref', 1, knowledge(1, {
    payload: knowledgePayload({ transcript: overflow })
  }));
  // Query strings, foreign schemes, traversal and non-canonical scopes are all refused.
  await assertFails(bad({ objectKey: 'https://bucket.r2.dev/u/' + SCOPE + '/content/a.txt', mime: 'text/plain', sizeBytes: 1, sha256: sha() }));
  await assertFails(bad({ objectKey: 'u/' + SCOPE + '/content/../a.txt', mime: 'text/plain', sizeBytes: 1, sha256: sha() }));
  await assertFails(bad({ objectKey: 'u/short/content/a.txt', mime: 'text/plain', sizeBytes: 1, sha256: sha() }));
  await assertFails(bad({ objectKey: objectKey('content', 'a'), mime: 'text/plain', sizeBytes: 1, sha256: 'B'.repeat(64) }));
  await assertFails(bad({ objectKey: objectKey('content', 'a'), mime: 'text/plain', sizeBytes: 268435457, sha256: sha() }));
  await assertFails(bad({ objectKey: objectKey('content', 'a'), mime: 'text/plain', sizeBytes: 1 }));
  await assertSucceeds(bad({ objectKey: objectKey('content', 'a', 'txt'), mime: 'text/plain', sizeBytes: 1, sha256: sha() }));
});

test('knowledge collections are bounded and de-duplicated', async () => {
  await assertFails(kdoc('k-tags', 1, knowledge(1, {
    payload: knowledgePayload({ tags: ['dup', 'dup'] })
  })));
  await assertFails(kdoc('k-tags-many', 1, knowledge(1, {
    payload: knowledgePayload({ tags: Array.from({ length: 101 }, (_, i) => `t${i}`) })
  })));
  await assertFails(kdoc('k-points', 1, knowledge(1, {
    payload: knowledgePayload({
      keyPoints: Array.from({ length: 51 }, (_, i) => ({ en: `p${i}` }))
    })
  })));
  await assertFails(kdoc('k-notes', 1, knowledge(1, {
    payload: knowledgePayload({
      notes: Array.from({ length: 201 }, (_, i) => ({ id: `n${i}`, text: 't' }))
    })
  })));
  // Element internals are deliberately NOT asserted here: Firestore Rules cannot iterate a list,
  // so those are covered by KnowledgeSyncPolicyTest on the client instead.
});

test('category deletion can never leave a membership pointing at nothing', async () => {
  // The reported concern was that the client's "no live memberships" pre-check is a read-then-write
  // race. It is — but it is a *tidiness* step, not the safety mechanism. The invariants below are what
  // make concurrency benign, and each one is enforced by the rules rather than by the client:
  //
  //   1. A category document can never be hard-deleted, so `exists()` can never go true -> false; the only
  //      transition is the tombstone, which is a payload flag.
  //   2. A membership may only be created/updated while its category exists AND is not tombstoned. A
  //      writer that read a live category before the tombstone committed is evaluated at *its* commit
  //      time, so it is refused rather than allowed to create a dangling reference.
  //   3. A tombstone is a higher revision, so a stale writer cannot resurrect the category and reopen (2).
  //
  // Together these make the reachable bad state "a membership references a tombstoned category", which is
  // stale-but-harmless: no reader resolves a category through a tombstone.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/categories/cat-live'), category(1, { id: 'cat-live' })));

  // A live membership may be written while the category is live.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/reels/reel-race'), {
    ...reel(1), id: 'reel-race'
  }));
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/memberships/reel-race'), {
    id: 'reel-race', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { reelId: 'reel-race', categoryId: 'cat-live' }
  }));

  // (1) Hard deletion is refused outright, so the existence check above is monotone.
  await assertFails(deleteDoc(doc(alice(), 'users/alice/categories/cat-live')));

  // The tombstone succeeds *even though* a live membership still points at the category: that is the
  // lossy pre-check being unnecessary for correctness, and it is why a concurrent writer cannot corrupt
  // the graph by landing between the check and the write.
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/categories/cat-live'),
    category(2, { id: 'cat-live', deleted: true, payload: {} })));

  // (3) A stale writer cannot bring the category back and reopen membership creation.
  await assertFails(setDoc(doc(alice(), 'users/alice/categories/cat-live'), category(1, { id: 'cat-live' })));

  // (2) After the tombstone, no membership may point at the category any more.
  await assertFails(setDoc(doc(alice(), 'users/alice/memberships/reel-late'), {
    id: 'reel-late', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { reelId: 'reel-race', categoryId: 'cat-live' }
  }));
});

test('knowledge schema v3 carries bounded source metadata', async () => {
  // Each assertion needs its own document: a create at revision 1 on an existing id is an update.
  let seq = 0;
  const v3 = (over = {}) => kdoc(`k-v3-${seq++}`, 1, knowledge(1, {
    payload: knowledgePayload({ schemaVersion: 3, ...over })
  }));

  await assertSucceeds(v3({
    source: { description: 'About it', creator: 'someone', creatorId: 'c-1', durationMs: 42000, publishedAt: '2024-01-01T00:00:00Z' }
  }));
  // A partial source object is legal: a record may know its creator but not its duration.
  await assertSucceeds(v3({ source: { creator: 'someone' } }));

  // An empty object is a lie about having metadata, and unknown keys are refused outright.
  await assertFails(v3({ source: {} }));
  await assertFails(v3({ source: { unexpected: 'x' } }));
  await assertFails(v3({ source: { durationMs: 604800001 } }));
  await assertFails(v3({ source: { durationMs: -1 } }));
  await assertFails(v3({ source: { durationMs: '42000' } }));
  await assertFails(v3({ source: { description: 'x'.repeat(4097) } }));
  await assertFails(v3({ source: { creator: 'x'.repeat(257) } }));

  // A v2 document may not smuggle a v3 field: the envelope must match its own contents.
  await assertFails(kdoc('k-v2-source', 1, knowledge(1, {
    payload: knowledgePayload({ schemaVersion: 2, source: { creator: 'someone' } })
  })));
  // A version this build has never seen is refused rather than best-effort parsed.
  await assertFails(kdoc('k-v4', 1, knowledge(1, {
    payload: knowledgePayload({ schemaVersion: 4 })
  })));
  await assertFails(kdoc('k-v0', 1, knowledge(1, {
    payload: knowledgePayload({ schemaVersion: 0 })
  })));
});

test('minimum-client gate refuses schema-2 live knowledge writes but keeps legacy reads', async () => {
  const legacy = {
    id: 'k-legacy', uid: 'alice', schemaVersion: 1, revision: 1, deleted: false,
    payload: { ...knowledgePayload({ schemaVersion: 2 }) }
  };
  await env.withSecurityRulesDisabled(async (context) => {
    await setDoc(doc(context.firestore(), 'users/alice/knowledge/k-legacy'), legacy);
  });
  // An already-stored schema-2 document stays readable and tombstonable; the gate protects live
  // whole-document writes, not history.
  await assertSucceeds(getDoc(doc(alice(), 'users/alice/knowledge/k-legacy')));
  await assertSucceeds(setDoc(doc(alice(), 'users/alice/knowledge/k-legacy'), {
    ...legacy, revision: 2, deleted: true, payload: {}, writeProtocol: 2
  }));
  // A schema-2 writer predates the completeness/absence contract: its live writes are refused.
  await assertFails(kdoc('k-v2-new', 1, knowledge(1, {
    payload: knowledgePayload({ schemaVersion: 2 })
  })));
  await env.withSecurityRulesDisabled(async (context) => {
    await setDoc(doc(context.firestore(), 'users/alice/knowledge/k-v2-edit'), { ...legacy, id: 'k-v2-edit' });
  });
  await assertFails(setDoc(doc(alice(), 'users/alice/knowledge/k-v2-edit'), {
    ...legacy, id: 'k-v2-edit', revision: 2
  }));
  // The gate is an allow-list, not a range: a future schema needs a deliberate rules update.
  await assertFails(kdoc('k-v5', 1, knowledge(1, { payload: knowledgePayload({ schemaVersion: 5 }) })));
});

test('knowledge tombstones are terminal', async () => {
  await assertSucceeds(kdoc('k-tomb', 1));
  await assertSucceeds(kdoc('k-tomb', 2, knowledge(2, { deleted: true, payload: {} })));
  // No resurrection after the tombstone.
  await assertFails(kdoc('k-tomb', 3, knowledge(3)));
  await assertFails(kdoc('k-tomb', 3, knowledge(3, { deleted: true, payload: {} })));
  await assertFails(deleteDoc(doc(alice(), 'users/alice/knowledge/k-tomb')));
});

// ---- T2 historical-writer exclusion ----------------------------------------------------------
// A schema-3 payload version cannot identify an unknown historical binary; a separate top-level
// write-protocol marker is required on every knowledge live write and tombstone.

const unmarkedKnowledge = (name, revision = 1, payload = knowledgePayload(), deleted = false) => ({
  id: name, uid: 'alice', schemaVersion: 1, revision, deleted, payload
});

test('historical writer exclusion refuses unmarked knowledge writes and tombstones', async () => {
  // A writer that predates the marker cannot show it understands the whole document.
  await assertFails(
    setDoc(doc(alice(), 'users/alice/knowledge/k-unmarked'), unmarkedKnowledge('k-unmarked'))
  );
  // The same write through the reviewed transport carries the marker and is accepted.
  await assertSucceeds(
    setDoc(doc(alice(), 'users/alice/knowledge/k-marked'), { ...unmarkedKnowledge('k-marked'), writeProtocol: 2 })
  );
  // An edit is a live whole-document write and requires the marker too.
  await assertFails(
    setDoc(doc(alice(), 'users/alice/knowledge/k-marked'), unmarkedKnowledge('k-marked', 2))
  );
  // An unmarked tombstone is refused: an old writer may neither edit nor destroy a record.
  await assertFails(
    setDoc(doc(alice(), 'users/alice/knowledge/k-marked'), unmarkedKnowledge('k-marked', 2, {}, true))
  );
  await assertSucceeds(
    setDoc(doc(alice(), 'users/alice/knowledge/k-marked'), {
      ...unmarkedKnowledge('k-marked', 2, {}, true), writeProtocol: 2
    })
  );
  // A future marker is refused rather than best-effort interpreted.
  await assertFails(
    setDoc(doc(alice(), 'users/alice/knowledge/k-future'), { ...unmarkedKnowledge('k-future'), writeProtocol: 3 })
  );
  // Metadata entities keep their exact six-field shape: the marker is knowledge-only.
  await assertFails(
    setDoc(doc(alice(), 'users/alice/reels/reel-marked'), { ...reel(1), id: 'reel-marked', writeProtocol: 2 })
  );
});

test('a legacy unmarked knowledge document stays readable and tombstonable by the candidate', async () => {
  await env.withSecurityRulesDisabled(async (context) => {
    await setDoc(
      doc(context.firestore(), 'users/alice/knowledge/k-legacy-read'),
      unmarkedKnowledge('k-legacy-read')
    );
  });
  const snapshot = await getDoc(doc(alice(), 'users/alice/knowledge/k-legacy-read'));
  assert.equal(snapshot.metadata.exists ?? true, true);
  assert.equal(snapshot.data().revision, 1);
  // The candidate can tombstone it, and that tombstone carries the marker.
  await assertSucceeds(
    setDoc(doc(alice(), 'users/alice/knowledge/k-legacy-read'), {
      ...unmarkedKnowledge('k-legacy-read', 2, {}, true), writeProtocol: 2
    })
  );
});

test('characterization: the marker excludes binaries, it does not attest completeness', async () => {
  // Seed a rich schema-3 document through the reviewed (marked) path.
  await assertSucceeds(kdoc('k-rich', 1, knowledge(1, {
    payload: knowledgePayload({
      source: { creator: 'someone' },
      notes: [{ id: 'note-1', text: 'a note body' }]
    })
  })));
  // A *marked* schema-3 replacement that omits source and notes is still accepted. The marker is a
  // binary exclusion, not proof the writer preserved every field; this is exactly why T1's writer
  // inventory is mandatory and an unknown historical schema-3 binary must be excluded, not trusted.
  await assertSucceeds(kdoc('k-rich', 2, knowledge(2, {
    payload: knowledgePayload({ title: 'An old writer replaced the title' })
  })));
  const stored = await getDoc(doc(alice(), 'users/alice/knowledge/k-rich'));
  assert.equal(stored.data().revision, 2);
  assert.equal(stored.data().payload.source, undefined);
  assert.equal(stored.data().payload.notes, undefined);
});

test('knowledge schema v4 carries bounded related links', async () => {
  let seq = 0;
  const v4 = (links, over = {}) => kdoc(`k-v4-${seq++}`, 1, knowledge(1, {
    payload: knowledgePayload({ schemaVersion: 4, ...(links === undefined ? {} : { links }), ...over })
  }));
  const item = (n) => ({ id: `l${n}`, url: `https://s${n}.dev`, kind: 'WEBSITE', origin: 'USER', createdAtMs: 1 });

  // accepted: analyzed with nothing found, and with links up to the bound
  await assertSucceeds(v4({ detection: 'DONE', items: [] }));
  await assertSucceeds(v4({ detection: 'NOT_RUN', items: [item(1)] }));
  await assertSucceeds(v4({ detection: 'DONE', items: Array.from({ length: 20 }, (_, n) => item(n)) }));

  // oversize, wrong types, unknown keys and a bad detection value are refused
  await assertFails(v4({ detection: 'DONE', items: Array.from({ length: 21 }, (_, n) => item(n)) }));
  await assertFails(v4({ detection: 'DONE', items: 'x' }));
  await assertFails(v4('x'));
  await assertFails(v4({ detection: 'MAYBE', items: [] }));
  await assertFails(v4({ detection: 'DONE', items: [], extra: 1 }));
  await assertFails(v4({ detection: 'DONE' }));

  // the version and the field must agree: v4 needs links, v3 must not carry them
  await assertFails(v4(undefined));
  await assertFails(kdoc(`k-v4-${seq++}`, 1, knowledge(1, {
    payload: knowledgePayload({ schemaVersion: 3, links: { detection: 'DONE', items: [] } })
  })));
  await assertFails(kdoc(`k-v4-${seq++}`, 1, knowledge(1, {
    payload: knowledgePayload({ schemaVersion: 5, links: { detection: 'DONE', items: [] } })
  })));
});

test('knowledge links stay behind the owner check', async () => {
  const body = knowledge(1, {
    payload: knowledgePayload({ schemaVersion: 4, links: { detection: 'DONE', items: [] } })
  });
  await assertFails(setDoc(doc(mallory(), 'users/alice/knowledge/k-foreign'), { ...body, id: 'k-foreign' }));
  await assertFails(setDoc(doc(anonymous(), 'users/alice/knowledge/k-anon'), { ...body, id: 'k-anon' }));
});
