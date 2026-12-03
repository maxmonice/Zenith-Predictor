import assert from 'node:assert/strict'
import { test } from 'node:test'
import type { Claim, Extraction, ExtractionStatus } from '../src/api/extraction.ts'
import { emptyState, groupClaimsByCoin, label, runOutcome, safeQuote, spanView } from '../src/extraction.ts'

const claim = (id: number, coins: string[]) => ({ id, coins }) as Claim
const ext = (o: Partial<Extraction>) => ({ state: 'PENDING', runs: [], claims: [], ...o }) as Extraction
const status = (o: Partial<ExtractionStatus>) => ({ modelReachable: true, modelMessage: null, ...o }) as ExtractionStatus

test('label humanises codes', () => {
  assert.equal(label('SECURITY_INCIDENT'), 'Security incident')
  assert.equal(label(null), '—')
})

test('safeQuote replaces control and bidi characters, keeps markup as plain text', () => {
  assert.equal(safeQuote('a\u202eb\u0000c\nd'), 'a\uFFFDb\uFFFDc\nd')
  assert.equal(safeQuote('<img onerror=x>'), '<img onerror=x>')
})

test('spanView names the source field and offsets', () => {
  assert.deepEqual(spanView('TITLE', 0, 5, 'hello'), { where: 'Title, characters 0–5', quote: 'hello' })
})

test('groupClaimsByCoin repeats multi-coin claims and puts coinless last', () => {
  const g = groupClaimsByCoin([claim(1, ['ETH', 'BTC']), claim(2, []), claim(3, ['BTC'])])
  assert.deepEqual(g.map((x) => [x.coin, x.claims.map((c) => c.id)]), [['BTC', [1, 3]], ['ETH', [1]], ['', [2]]])
})

test('runOutcome pluralises rejections', () => {
  assert.equal(runOutcome('OK', 0), 'Passed validation')
  assert.equal(runOutcome('PARTIAL', 1), 'Partly valid; 1 item rejected')
  assert.equal(runOutcome('FAILED', 3), 'Failed; 3 items rejected')
})

test('emptyState never implies a result', () => {
  assert.equal(emptyState(ext({ runs: [{} as never] , state: 'COMPLETE' }), undefined), null)
  assert.equal(emptyState(ext({}), status({ modelReachable: false }))?.kind, 'disabled')
  assert.equal(emptyState(ext({ state: 'NOT_ELIGIBLE' }), status({}))?.kind, 'not-eligible')
  assert.equal(emptyState(ext({ state: 'FAILED', lastAttemptStatus: 'INVALID' }), status({ modelReachable: false }))?.kind, 'failed')
  assert.equal(emptyState(ext({ state: 'PENDING' }), status({}))?.kind, 'pending')
  assert.equal(emptyState(null, status({}))?.message, 'No extraction has been run for this document.')
})
