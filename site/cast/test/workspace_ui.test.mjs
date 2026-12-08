import test from 'node:test';
import assert from 'node:assert/strict';
import { matchesWorkspaceQuery, nextDirectionalIndex, verifiedWorkspaceFingerprint, workspaceRouteKey } from '../js/workspace_ui.js';
test('device and setting search matches all terms without case sensitivity', () => {
  assert.equal(matchesWorkspaceQuery('Galaxy S25 · 192.168.1.2', 's25 galaxy'), true);
  assert.equal(matchesWorkspaceQuery('Galaxy S25', 'pixel'), false);
  assert.equal(matchesWorkspaceQuery('任意设备', '  '), true);
});
test('only full SHA-256 fingerprints qualify as device identity', () => {
  assert.equal(verifiedWorkspaceFingerprint('AB:'.repeat(31) + 'AB'), 'ab'.repeat(32));
  assert.equal(verifiedWorkspaceFingerprint('abcdef123456'), '');
  assert.equal(verifiedWorkspaceFingerprint('not-a-cert'), '');
  assert.equal(workspaceRouteKey('usb', '', 19878, 'serialA'), 'usb:serialA');
  assert.equal(workspaceRouteKey('wifi', ' 192.168.1.2 ', 19878), '192.168.1.2:19878');
});
test('directional focus does not wrap or pick perpendicular controls', () => {
  const points = [{x:0,y:0},{x:50,y:0},{x:0,y:60},{x:50,y:60}];
  assert.equal(nextDirectionalIndex(points, 0, 'right'), 1);
  assert.equal(nextDirectionalIndex(points, 0, 'down'), 2);
  assert.equal(nextDirectionalIndex(points, 0, 'up'), 0);
  assert.equal(nextDirectionalIndex(points, -1, 'left'), 0);
  assert.equal(nextDirectionalIndex([], -1, 'left'), -1);
});
