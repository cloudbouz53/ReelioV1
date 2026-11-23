import test from 'node:test';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';

import {
  CONTENT_ADDRESSED,
  KINDS,
  MAX_KEY_LENGTH,
  extensionMatches,
  ownerScope,
  parseKey,
} from '../src/scope.mjs';

const hex = (value) => createHash('sha256').update(value, 'utf8').digest('hex');

test('owner scope is the first 32 hex characters of SHA-256(uid)', async () => {
  const uid = 'uid-alpha';
  const scope = await ownerScope(uid);
  assert.equal(scope, hex(uid).slice(0, 32));
  assert.equal(scope.length, 32);
  assert.match(scope, /^[0-9a-f]{32}$/);
});

test('owner scope is deterministic and does not leak the uid', async () => {
  assert.equal(await ownerScope('uid-alpha'), await ownerScope('uid-alpha'));
  assert.notEqual(await ownerScope('uid-alpha'), await ownerScope('uid-beta'));
  assert.ok(!(await ownerScope('uid-alpha')).includes('uid'));
});

test('owner scope refuses anything that is not a plausible uid', async () => {
  await assert.rejects(() => ownerScope(''), /INVALID_OWNER/);
  await assert.rejects(() => ownerScope('x'.repeat(129)), /INVALID_OWNER/);
  await assert.rejects(() => ownerScope(null), /INVALID_OWNER/);
  await assert.rejects(() => ownerScope(42), /INVALID_OWNER/);
});

test('a canonical key parses into its four parts', () => {
  const key = `u/${'a'.repeat(32)}/video/reel-1.mp4`;
  const parsed = parseKey(key);
  assert.deepEqual(parsed, { value: key, scope: 'a'.repeat(32), kind: 'video', id: 'reel-1', extension: 'mp4' });
});

test('hostile or malformed keys are refused outright', () => {
  const scope = 'a'.repeat(32);
  const rejected = [
    '',
    'u',
    `u/${scope}`,
    `u/${scope}/video`,
    `/u/${scope}/video/x.mp4`,
    `u/${scope}//video/x.mp4`,
    `u/${scope}/video/x.mp4?X-Amz-Signature=dead`,
    `u/${scope}/video/x.mp4#fragment`,
    `u/${scope}/secrets/x.mp4`,
    `u/${'A'.repeat(32)}/video/x.mp4`,
    `u/${scope}/video/../../etc/passwd`,
    `u/${scope}/video/${'x'.repeat(65)}.mp4`,
    `u/${scope}/video/x.mp4.exe`,
    'reelio/legacy/object.mp4',
    `u/${scope}/video/x.mp4`.padEnd(MAX_KEY_LENGTH + 1, 'x'),
  ];
  for (const value of rejected) assert.equal(parseKey(value), null, `expected null for ${value}`);
});

test('a key without an extension is legal only for a MIME type that has none', () => {
  assert.equal(extensionMatches('video', 'video/mp4', 'mp4'), true);
  assert.equal(extensionMatches('video', 'video/mp4', 'mov'), false);
  assert.equal(extensionMatches('video', 'video/mp4', null), false);
  assert.equal(extensionMatches('image', 'image/jpeg', 'jpg'), true);
  assert.equal(extensionMatches('pdf', 'application/pdf', 'pdf'), true);
  assert.equal(extensionMatches('pdf', 'video/mp4', 'mp4'), false);
  assert.equal(extensionMatches('unknown', 'video/mp4', 'mp4'), false);
});

test('the kind table matches the client contract exactly', () => {
  // Pinned: the Android R2ObjectKey.Kind table must stay in step, or uploads 415 while the app thinks
  // it asked for a supported type.
  assert.deepEqual(Object.keys(KINDS).sort(), ['audio', 'content', 'image', 'pdf', 'transcript', 'video']);
  assert.deepEqual(Object.entries(KINDS.video.mimes), [
    ['video/mp4', 'mp4'],
    ['video/quicktime', 'mov'],
    ['video/webm', 'webm'],
  ]);
  assert.deepEqual(Object.entries(KINDS.transcript.mimes), [
    ['text/plain', 'txt'],
    ['application/json', 'json'],
  ]);
});

test('content addressed ids are exactly 64 lowercase hex characters', () => {
  assert.equal(CONTENT_ADDRESSED.test('f'.repeat(64)), true);
  assert.equal(CONTENT_ADDRESSED.test('F'.repeat(64)), false);
  assert.equal(CONTENT_ADDRESSED.test('f'.repeat(63)), false);
  assert.equal(CONTENT_ADDRESSED.test('reel-1'), false);
});
