import assert from 'node:assert/strict';
import { test } from 'node:test';

import { isGraphDemoEnabled } from './graphDemoMode.ts';

test('graph demo data is opt-in and off by default', () => {
  assert.equal(isGraphDemoEnabled(undefined), false);
  assert.equal(isGraphDemoEnabled(''), false);
  assert.equal(isGraphDemoEnabled('false'), false);
  assert.equal(isGraphDemoEnabled('1'), false);
});

test('graph demo data is enabled only by an explicit true flag', () => {
  assert.equal(isGraphDemoEnabled('true'), true);
  assert.equal(isGraphDemoEnabled(true), true);
});
