import assert from 'node:assert/strict'
import { test } from 'node:test'
import { renderToStaticMarkup } from 'react-dom/server'
import { createElement } from 'react'
import type { Claim, Extraction, ExtractionStatus, Passage, RunSummary, SentimentRow } from '../src/api/extraction.ts'
import { ExtractionView } from '../src/components/ExtractionView.ts'

// All fixtures are SYNTHETIC test data, not real extraction output.
const passage = (o: Partial<Passage> = {}): Passage => ({ field: 'TITLE', start: 3, end: 22, text: 'SYNTHETIC FIXTURE', strength: 'DIRECT', ...o })
const run = (o: Partial<RunSummary> = {}) => ({ id: 7, attempt: 1, status: 'OK', model: 'test-fixture-model', modelDigest: 'abcdef0123456789', promptVersion: 'pv-test', schemaVersion: 's1', validatorVersion: 'v-test', rejected: 0, active: true, origin: 'LIVE', finishedAt: null, ...o }) as RunSummary
const sentiment = (o: Partial<SentimentRow> = {}): SentimentRow => ({
  symbol: 'TST', articleTone: 'POSITIVE', tone: passage({ text: 'tone quote' }), marketSentimentReported: 'BEARISH', market: passage({ field: 'BODY', start: 1, end: 9, text: 'market quote', strength: 'WEAK' }),
  implication: 'PRICE_SUPPORTIVE', implicationEvidence: passage({ text: 'implication quote', strength: 'INFERRED' }), chunkIndex: null, containsInstructionText: false, legacySharedEvidence: null, ...o })
const claim = (o: Partial<Claim> = {}) => ({ id: 1, coins: ['TST'], text: 'SYNTHETIC FIXTURE claim', type: 'PARTNERSHIP', category: 'BUSINESS', field: 'BODY', spanStart: 0, spanEnd: 5, evidence: 'SYNTHETIC FIXTURE', evidenceStrength: 'DIRECT', containsInstructionText: false, ...o }) as Claim
const ext = (o: Partial<Extraction> = {}) => ({ state: 'COMPLETE', runs: [run()], claims: [], sentiment: [], lastAttemptStatus: null, ...o }) as Extraction
const status = (o: Partial<ExtractionStatus> = {}) => ({ modelReachable: true, modelMessage: null, schemaVersion: 's1', ...o }) as ExtractionStatus
const render = (extraction: Extraction | null, st?: ExtractionStatus) => renderToStaticMarkup(createElement(ExtractionView, { extraction, status: st }))

test('sentiment row shows tone, market, implication, quoted evidence with field/offsets/strength, and is labelled unverified', () => {
  const html = render(ext({ sentiment: [sentiment()] }), status())
  for (const t of ['TST', 'Article tone: Positive', 'Market sentiment reported: Bearish', 'Implication: Price supportive', 'Unverified',
    'Title, characters 3–22 · Direct evidence', 'Body, characters 1–9 · Weak evidence', 'Inferred evidence', '“tone quote”', '“market quote”', '“implication quote”'])
    assert.ok(html.includes(t), t)
  assert.ok(html.includes('Model output, not verified fact'))
  assert.ok(!html.includes('instruction text'))
})

test('claims are labelled unverified and instruction warning appears only when flagged', () => {
  const plain = render(ext({ claims: [claim()] }), status())
  assert.ok(plain.includes('Unverified') && !plain.includes('Contains instruction text'))
  assert.ok(render(ext({ claims: [claim({ containsInstructionText: true })] }), status()).includes('Contains instruction text'))
  assert.ok(render(ext({ sentiment: [sentiment({ containsInstructionText: true })] }), status()).includes('Contains instruction text'))
})

test('hostile text is escaped and control/bidi characters are neutralised', () => {
  const evil = '<img src=x onerror=alert(1)>\u202e\u0000'
  const html = render(ext({ claims: [claim({ text: evil, evidence: evil })], sentiment: [sentiment({ symbol: '<b>X</b>', tone: passage({ text: evil }), implication: '<script>' })] }), status())
  assert.ok(!html.includes('<img') && !html.includes('<script') && !html.includes('<b>X'))
  assert.ok(html.includes('&lt;img src=x onerror=alert(1)&gt;'))
  assert.ok(!html.includes('\u202e') && !html.includes('\u0000'))
  assert.ok(html.includes('&lt;b&gt;X&lt;/b&gt;'))
})

test('model unreachable: empty state with and without message, no results shown', () => {
  const none = ext({ state: 'PENDING', runs: [] })
  assert.ok(render(none, status({ modelReachable: false })).includes('AI extraction is disabled or its model is unreachable.'))
  const withMsg = render(none, status({ modelReachable: false, modelMessage: 'provider disabled' }))
  assert.ok(withMsg.includes('AI extraction is disabled or its model is unreachable (provider disabled).'))
  assert.ok(!withMsg.includes('Claims') && !withMsg.includes('Sentiment') && !withMsg.includes('Unverified'))
  assert.ok(render(null, status({ modelReachable: false })).includes('unreachable'))
})

test('existing runs are still shown when the model is unreachable', () => {
  const html = render(ext({ claims: [claim()], sentiment: [sentiment()] }), status({ modelReachable: false, modelMessage: 'down' }))
  assert.ok(!html.includes('unreachable'))
  assert.ok(html.includes('Claims (1)') && html.includes('Sentiment') && html.includes('test-fixture-model · abcdef012345'))
})

test('pending, failed, not-eligible and no-run states', () => {
  assert.ok(render(ext({ state: 'PENDING', runs: [] }), status()).includes('queued'))
  const failed = render(ext({ state: 'FAILED', runs: [], lastAttemptStatus: 'TIMEOUT' }), status())
  assert.ok(failed.includes('Extraction failed (Timeout); no result to show.') && !failed.includes('Claims'))
  assert.ok(render(ext({ state: 'NOT_ELIGIBLE', runs: [] }), status()).includes('not eligible'))
  assert.ok(render(null, status()).includes('No extraction has been run'))
  assert.ok(render(null, undefined).includes('No extraction has been run'))
})

test('active run with no claims says so, and never implies results', () => {
  const html = render(ext(), status())
  assert.ok(html.includes('The run produced no accepted claims.') && !html.includes('Sentiment'))
})

test('narrow-screen safeguards: long text wraps and grid values can shrink', () => {
  const html = render(ext({ claims: [claim()], sentiment: [sentiment()] }), status())
  assert.ok(html.includes('grid-cols-[auto_minmax(0,1fr)]') && html.includes('min-w-0 break-words'))
  assert.ok(!/<blockquote class="(?!.*break-words)/.test(html))
})

test('run line shows the run\'s own schema and validator versions, flagging a differing current schema', () => {
  const same = renderToStaticMarkup(createElement(ExtractionView, { extraction: ext({ runs: [run()] }), status: status() }))
  assert.match(same, /pv-test · schema s1 · validator v-test/)
  assert.doesNotMatch(same, /current schema/)
  const drift = renderToStaticMarkup(createElement(ExtractionView, { extraction: ext({ runs: [run({ schemaVersion: 's0' })] }), status: status() }))
  assert.match(drift, /schema s0 · validator v-test \(current schema: s1\)/)
})
