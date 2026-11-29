// Run with: npm test (Node's built-in runner; no extra dependency).
import assert from 'node:assert/strict'
import { test } from 'node:test'
import { candlesStale, daysAgo, niceTicks, price } from '../src/format.ts'

test('niceTicks covers the range with round steps', () => {
  assert.deepEqual(niceTicks(58000, 62500), [58000, 59000, 60000, 61000, 62000])
  assert.deepEqual(niceTicks(0.061, 0.0695), [0.062, 0.064, 0.066, 0.068])
  assert.deepEqual(niceTicks(5, 5), [5])
})

test('price keeps significant figures below $1', () => {
  assert.equal(price(59315.851), '59,315.85')
  assert.equal(price(0.00000712345), '0.000007123')
  assert.equal(price(null), '—')
})

test('candles are stale only when older than yesterday', () => {
  assert.equal(candlesStale(daysAgo(1)), false)
  assert.equal(candlesStale(daysAgo(2)), true)
  assert.equal(candlesStale(null), true)
})
