'use strict';
/**
 * Contract test: the classifier's declared engine action space must match what the
 * engine ACTUALLY accepts.
 *
 * tools/case-scoring.js carries ENGINE_KNOBS with clamp ranges copied by hand from
 * policyOptions(). A unit test that compares those numbers against a second
 * hand-written literal proves nothing — both copies can be wrong the same way, and
 * I verified the source myself rather than trusting either. This test closes that
 * hole by exercising policyOptions() BEHAVIOUR instead of reading its text: hand it
 * out-of-range values and assert where they land.
 *
 * Why this matters to the evolution loop: an action that proposes an unreachable
 * value produces a null result, which the loop reports as "this lever does not
 * work" while the real lever sits untouched. That is the upstream RSI failure mode
 * reproduced one level down, so the contract is enforced by behaviour, not by a
 * comment.
 *
 * NOT offline: this test requires the engine. That is deliberate and it is the
 * only test here that does — it is the tie between the classifier's vocabulary and
 * the engine's real policy surface.
 */
const test = require('node:test');
const assert = require('node:assert/strict');
const CS = require('../tools/case-scoring.js');
const engine = require('../lib/intent-draft-trial.js');

const { policyOptions } = engine;

test('engine exposes policyOptions (the premise of every knob claim below)', () => {
  assert.equal(typeof policyOptions, 'function',
    'policyOptions is not exported: ENGINE_KNOBS would be unverifiable vocabulary');
});

test('numeric knob clamps match policyOptions behaviour, not just the copied numbers', () => {
  const numeric = {
    topK: CS.ENGINE_KNOBS.topK,
    matchThreshold: CS.ENGINE_KNOBS.matchThreshold,
    clarifyThreshold: CS.ENGINE_KNOBS.clarifyThreshold,
    ambiguityMargin: CS.ENGINE_KNOBS.ambiguityMargin,
  };
  for (const [knob, range] of Object.entries(numeric)) {
    assert.ok(range && Number.isFinite(range.min) && Number.isFinite(range.max),
      `${knob} declares no min/max`);
    // Below the floor and above the ceiling: policyOptions must pull both back to
    // exactly the declared bounds. If the engine's clamp ever moves, this fails.
    const low = policyOptions({ [knob]: range.min - 1000 });
    const high = policyOptions({ [knob]: range.max + 1000 });
    assert.equal(low[knob], range.min,
      `${knob}: engine clamps a low value to ${low[knob]}, classifier declares ${range.min}`);
    assert.equal(high[knob], range.max,
      `${knob}: engine clamps a high value to ${high[knob]}, classifier declares ${range.max}`);
    // A legal value must pass through untouched, otherwise the declared range
    // would be claiming values the engine silently rewrites.
    const mid = policyOptions({ [knob]: range.min });
    assert.equal(mid[knob], range.min, `${knob}: engine rejects its own floor`);
  }
});

test('enumerated knob values match the sets policyOptions accepts', () => {
  for (const knob of ['strategy', 'model']) {
    const declared = CS.ENGINE_KNOBS[knob].values;
    for (const v of declared) {
      assert.equal(policyOptions({ [knob]: v })[knob], v,
        `${knob}=${v} is declared as a legal move but policyOptions rejects it`);
    }
    // And nothing else is accepted: an undeclared value must fall back to a
    // declared one (the default), so proposing it would be a no-op rather than a
    // parameter move. If the engine ever started honouring an arbitrary string,
    // this would catch the action space silently widening past the six knobs.
    const bogus = policyOptions({ [knob]: '__not_a_real_value__' });
    assert.ok(declared.includes(bogus[knob]),
      `${knob}: bogus value fell back to ${bogus[knob]}, outside the declared set`);
  }
});

test('the negative cap sits below every legal matchThreshold, so no knob can rescue it', () => {
  // negative_cap's label promises no knob move can lift the row. That is only true
  // while the hard cap (24) stays under the smallest legal matchThreshold (40).
  const floor = policyOptions({ matchThreshold: -1000 }).matchThreshold;
  assert.equal(floor, CS.ENGINE_KNOBS.matchThreshold.min);
  assert.ok(CS.NEGATIVE_CAP < floor,
    `NEGATIVE_CAP ${CS.NEGATIVE_CAP} is no longer below the matchThreshold floor ${floor}`);
  // Same for the soft cap at its lowest legal setting: a capped row pinned to
  // clarifyThreshold=25 still cannot reach matchThreshold=40.
  const softFloor = policyOptions({ clarifyThreshold: -1000 }).clarifyThreshold;
  assert.equal(softFloor, CS.ENGINE_KNOBS.clarifyThreshold.min);
  assert.ok(softFloor < floor,
    `at their floors clarifyThreshold ${softFloor} is not below matchThreshold ${floor},`
    + ' so a capped row could match and the cap would no longer force a clarify');
});
