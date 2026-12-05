import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { test } from 'node:test'

import { LOCALE_BUNDLES, getLocaleValueAtPath, collectLocaleKeys, type LocaleName } from './localeKeyAudit.ts'

// Both components render this pipeline: GraphIntentSteps reports a finished
// trial, GraphIntentProgress reports the same paths while the run is still in
// flight. They share one key namespace, so the audit covers both call-site sets
// together rather than auditing half the keys this pipeline can request.
const COMPONENTS = [
  'src/views/chat/components/GraphIntentSteps.vue',
  'src/views/chat/components/GraphIntentProgress.vue',
]
const src = COMPONENTS
  .map((component) => readFileSync(new URL(`../../${component}`, import.meta.url), 'utf8'))
  .join('\n')

const LOCALES = Object.keys(LOCALE_BUNDLES) as LocaleName[]

/** Every static key the component references. */
// Template literals such as t(`...steps.${key}`) leave a trailing-dot prefix
// behind in a naive match. Those are harness artifacts, not keys the component
// can request, so they are dropped; the real values are enumerated below.
const staticKeys = [...new Set(src.match(/agentStream\.graphIntent[A-Za-z0-9_.]*/g) ?? [])]
  .filter((k) => !k.endsWith('.'))

/** Dynamic keys are built from a runtime variable, so enumerate every value the
 *  variable can take. Missing ones render as the raw key path in the UI, which
 *  no static audit can catch.
 *
 *  'load' is only ever emitted by the live component: reading the graph out of
 *  the store is not one of the engine's four stages, it happens in the Go layer
 *  before the engine is called at all, and it costs about as much as the trial.
 */
const STAGE_KEYS = ['load', 'local', 'semantic', 'graph', 'model']
const VERDICT_KEYS = ['matched', 'clarify', 'no_match']
const dynamicKeys = [
  ...STAGE_KEYS.map((k) => `agentStream.graphIntent.steps.${k}`),
  ...VERDICT_KEYS.map((k) => `agentStream.graphIntent.verdict.${k}`),
]

const allKeys = [...new Set([...staticKeys, ...dynamicKeys])]

test('every graphIntent key the component can request resolves in all 6 locales', () => {
  const missing: string[] = []
  for (const key of allKeys) {
    for (const locale of LOCALES) {
      const value = getLocaleValueAtPath(LOCALE_BUNDLES[locale], key)
      if (typeof value !== 'string' || value.trim() === '') {
        missing.push(`${key} -> missing/empty in ${locale}`)
      }
    }
  }
  assert.deepEqual(missing, [], `${missing.length} unresolvable key(s):\n${missing.join('\n')}`)
})

test('the graph stage label exists (newly added this round, highest risk)', () => {
  for (const locale of LOCALES) {
    const value = getLocaleValueAtPath(LOCALE_BUNDLES[locale], 'agentStream.graphIntent.steps.graph')
    assert.equal(typeof value, 'string', `steps.graph missing in ${locale}`)
    assert.ok((value as string).length > 0, `steps.graph empty in ${locale}`)
    // Must not fall back to the raw key path.
    assert.ok(!(value as string).includes('agentStream.'), `steps.graph looks like a raw key in ${locale}: ${value}`)
  }
})

/** The two keys only the live-progress component can request. Both were added
 *  this round, and a missing one renders as a raw key path in the middle of a
 *  spinner the user is watching, so each is asserted on its own rather than
 *  relying on the bulk sweep above to name it. */
test('the live-only load stage label and summary exist in all 6 locales', () => {
  for (const key of [
    'agentStream.graphIntent.steps.load',
    'agentStream.graphIntent.io.loadOut',
  ]) {
    for (const locale of LOCALES) {
      const value = getLocaleValueAtPath(LOCALE_BUNDLES[locale], key)
      assert.equal(typeof value, 'string', `${key} missing in ${locale}`)
      assert.ok((value as string).length > 0, `${key} empty in ${locale}`)
      assert.ok(!(value as string).includes('agentStream.'), `${key} looks like a raw key in ${locale}: ${value}`)
    }
  }
  // The summary is a count of what was read; without the placeholder the row
  // would state "nodes loaded" with no number and read as a stalled stage.
  for (const locale of LOCALES) {
    const value = getLocaleValueAtPath(LOCALE_BUNDLES[locale], 'agentStream.graphIntent.io.loadOut') as string
    assert.ok(value.includes('{nodes}'), `io.loadOut [${locale}] must interpolate {nodes}: "${value}"`)
  }
})

test('no locale value is still a placeholder or the raw key', () => {
  const bad: string[] = []
  const graphKeys = [...collectLocaleKeys(LOCALE_BUNDLES['zh-CN'])].filter((k) => k.startsWith('agentStream.graphIntent.'))
  for (const key of graphKeys) {
    for (const locale of LOCALES) {
      const value = getLocaleValueAtPath(LOCALE_BUNDLES[locale], key)
      if (typeof value !== 'string') continue
      if (value.includes('agentStream.graphIntent')) bad.push(`${key} -> raw key in ${locale}`)
      if (/TODO|TBD|FIXME|xxx/.test(value)) bad.push(`${key} -> placeholder in ${locale}: ${value}`)
    }
  }
  assert.deepEqual(bad, [], `${bad.length} bad value(s):\n${bad.join('\n')}`)
})

test('interpolation placeholders in each locale match what the call site passes', () => {
  // Collect t('key', { a, b }) call sites and the placeholders each locale uses.
  // A locale missing {count} renders the literal braces to the user.
  const callSites = [...src.matchAll(/t\(\s*'(agentStream\.graphIntent[^']*)'\s*(?:,\s*\{([^}]*)\})?/g)]
  const problems: string[] = []
  for (const [, key, argsRaw] of callSites) {
    const passed = argsRaw
      ? argsRaw.split(',').map((a) => a.split(':')[0].trim()).filter(Boolean)
      : []
    for (const locale of LOCALES) {
      const value = getLocaleValueAtPath(LOCALE_BUNDLES[locale], key)
      if (typeof value !== 'string') continue
      const used = [...new Set([...value.matchAll(/\{(\w+)\}/g)].map((m) => m[1]))]
      for (const u of used) {
        if (!passed.includes(u)) problems.push(`${key} [${locale}] uses {${u}} but call site passes {${passed.join(',')}}`)
      }
      for (const p of passed) {
        if (!used.includes(p)) problems.push(`${key} [${locale}] ignores passed {${p}} -> "${value}"`)
      }
    }
  }
  assert.deepEqual(problems, [], `${problems.length} interpolation mismatch(es):\n${problems.join('\n')}`)
})

test('non-CJK locales contain no leaked Chinese characters', () => {
  const nonCjk: LocaleName[] = ['en-US', 'ko-KR', 'ru-RU']
  const leaks: string[] = []
  const graphKeys = [...collectLocaleKeys(LOCALE_BUNDLES['en-US'])].filter((k) => k.startsWith('agentStream.graphIntent.'))
  for (const key of graphKeys) {
    for (const locale of nonCjk) {
      const value = getLocaleValueAtPath(LOCALE_BUNDLES[locale], key)
      if (typeof value !== 'string') continue
      // Hangul and Cyrillic are expected; CJK ideographs are not.
      const cjk = value.match(/[\u4e00-\u9fff]/g)
      if (locale === 'en-US' && cjk) leaks.push(`${key} [en-US] has CJK: ${cjk.join('')} in "${value}"`)
      if (locale === 'ru-RU' && cjk) leaks.push(`${key} [ru-RU] has CJK: ${cjk.join('')} in "${value}"`)
    }
  }
  assert.deepEqual(leaks, [], `${leaks.length} CJK leak(s):\n${leaks.join('\n')}`)
})

test('all 6 locales expose an identical graphIntent key set', () => {
  const perLocale = LOCALES.map((locale) => ({
    locale,
    keys: [...collectLocaleKeys(LOCALE_BUNDLES[locale])].filter((k) => k.startsWith('agentStream.graphIntent.')).sort(),
  }))
  const reference = perLocale.find((p) => p.locale === 'zh-CN')!
  for (const entry of perLocale) {
    if (entry.locale === 'zh-CN') continue
    const missing = reference.keys.filter((k) => !entry.keys.includes(k))
    const extra = entry.keys.filter((k) => !reference.keys.includes(k))
    assert.deepEqual({ locale: entry.locale, missing, extra }, { locale: entry.locale, missing: [], extra: [] },
      `${entry.locale} diverges from zh-CN`)
  }
  console.log(`graphIntent keys per locale: ${reference.keys.length} (verified across ${LOCALES.length} locales)`)
})
