import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';

const blueprint = JSON.parse(
  fs.readFileSync(path.resolve(process.cwd(), 'firebase-blueprint.json'), 'utf-8')
);
const rulesSource = fs.readFileSync(
  path.resolve(process.cwd(), 'firestore.rules'),
  'utf-8'
);

assert.match(rulesSource, /rules_version\s*=\s*'2';/);
assert.match(rulesSource, /match\s+\/\{document=\*\*\}\s*\{\s*allow\s+read,\s*write:\s*if\s+false;\s*\}/);
assert.match(rulesSource, /resource\.data\.ownerUid\s*==\s*request\.auth\.uid/);
assert.match(rulesSource, /!\(existing\(\)\.status\s+in\s+\['rejected',\s*'ended',\s*'expired'\]\)/);

const hostIdPattern = new RegExp(blueprint.entities.HostDevice.properties.hostId.pattern);
const sessionIdPattern = new RegExp(blueprint.entities.ControlSession.properties.sessionId.pattern);

assert.equal(hostIdPattern.test('123'), true);
assert.equal(hostIdPattern.test('12'), false);
assert.equal(hostIdPattern.test('../admin'), false);

const isValidSessionIdInput = (id: string) =>
  sessionIdPattern.test(id) &&
  id.length >= blueprint.entities.ControlSession.properties.sessionId.minLength &&
  id.length <= blueprint.entities.ControlSession.properties.sessionId.maxLength;

assert.equal(isValidSessionIdInput('sess_9a8b7c6d5e'), true);
assert.equal(isValidSessionIdInput('short'), false);
assert.equal(isValidSessionIdInput('a'.repeat(129)), false);

for (const collectionPath of Object.keys(blueprint.firestore)) {
  const segments = collectionPath.split('/').filter((s) => s && !s.startsWith('{'));
  for (const segment of segments) {
    assert.ok(
      rulesSource.includes(`match /${segment}/`),
      `Missing match block for collection /${segment}`
    );
  }
}

console.log('All RemoteLink 3-digit ID and voice security checks passed.');
