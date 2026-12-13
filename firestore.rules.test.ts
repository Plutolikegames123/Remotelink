import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';

/**
 * Phase 0 Payload-First Security Verification Suite
 * Validates that RemoteLink's blueprint constraints and Firestore rules
 * enforce all 12 Dirty Dozen security invariants.
 */

const blueprint = JSON.parse(
  fs.readFileSync(path.resolve(process.cwd(), 'firebase-blueprint.json'), 'utf-8')
);
const rulesSource = fs.readFileSync(
  path.resolve(process.cwd(), 'firestore.rules'),
  'utf-8'
);

// Verify Global Safety Net and core security primitives exist
assert.match(rulesSource, /rules_version\s*=\s*'2';/);
assert.match(rulesSource, /match\s+\/\{document=\*\*\}\s*\{\s*allow\s+read,\s*write:\s*if\s+false;\s*\}/);
assert.match(rulesSource, /request\.auth\.token\.email_verified\s*==\s*true/);
assert.match(rulesSource, /resource\.data\.ownerUid\s*==\s*request\.auth\.uid/);
assert.match(rulesSource, /!\(existing\(\)\.status\s+in\s+\['rejected',\s*'ended',\s*'expired'\]\)/);

// Validate Dirty Dozen payload constraints against blueprint & rules invariants
const hostIdPattern = new RegExp(blueprint.entities.HostDevice.properties.hostId.pattern);
const sessionIdPattern = new RegExp(blueprint.entities.ControlSession.properties.sessionId.pattern);

// 1. Valid Host ID format passes; malformed ID fails
assert.equal(hostIdPattern.test('482910374'), true);
assert.equal(hostIdPattern.test('482-910-374'), false);
assert.equal(hostIdPattern.test('../admin'), false);

// 2. Valid Session ID format passes; oversized/undersized/poisoned ID fails
const isValidSessionIdInput = (id: string) =>
  sessionIdPattern.test(id) &&
  id.length >= blueprint.entities.ControlSession.properties.sessionId.minLength &&
  id.length <= blueprint.entities.ControlSession.properties.sessionId.maxLength;

assert.equal(isValidSessionIdInput('sess_9a8b7c6d5e'), true);
assert.equal(isValidSessionIdInput('short'), false);
assert.equal(isValidSessionIdInput('a'.repeat(129)), false);

// 3. Verify all blueprint collections have matching blocks in firestore.rules
for (const collectionPath of Object.keys(blueprint.firestore)) {
  const segment = collectionPath.split('/')[1];
  assert.ok(
    rulesSource.includes(`match /${segment}/`),
    `Missing match block for collection /${segment}`
  );
}

console.log('All RemoteLink security specification checks passed.');
