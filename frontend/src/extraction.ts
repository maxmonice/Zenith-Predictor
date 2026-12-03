import type { Claim, Extraction, ExtractionStatus, Passage } from './api/extraction.ts'

const words = (s: string) => s.toLowerCase().replace(/_/g, ' ').replace(/^./, (c) => c.toUpperCase())

export const label = (code: string | null | undefined): string => (code ? words(code) : '—')

// Control and bidi-override characters in a quote could disguise text; show them as a visible placeholder.
// React escapes the rest; nothing here produces HTML.
export function safeQuote(text: string): string {
  return text.replace(/(?![\n\t])\p{Cc}|[\u202a-\u202e\u2066-\u2069]/gu, '\uFFFD')
}

export interface SpanView {
  where: string
  quote: string
}

export function spanView(field: string, start: number, end: number, text: string): SpanView {
  return { where: `${label(field)}, characters ${start}–${end}`, quote: safeQuote(text) }
}

export const passageView = (p: Passage): SpanView => spanView(p.field, p.start, p.end, p.text)

export function groupClaimsByCoin(claims: Claim[]): { coin: string; claims: Claim[] }[] {
  const groups = new Map<string, Claim[]>()
  for (const c of claims) {
    const keys = c.coins.length > 0 ? c.coins : ['']
    for (const k of keys) groups.set(k, [...(groups.get(k) ?? []), c])
  }
  return [...groups.entries()]
    .sort(([a], [b]) => (a === '' ? 1 : b === '' ? -1 : a.localeCompare(b)))
    .map(([coin, cs]) => ({ coin, claims: cs }))
}

export function runOutcome(status: string, rejected: number | null): string {
  const base = status === 'OK' ? 'Passed validation' : status === 'PARTIAL' ? 'Partly valid' : label(status)
  return rejected ? `${base}; ${rejected} item${rejected === 1 ? '' : 's'} rejected` : base
}

export type Emptiness = { kind: 'disabled' | 'none' | 'pending' | 'failed' | 'not-eligible'; message: string } | null

// null means there is something to show. Never implies a result that does not exist.
export function emptyState(extraction: Extraction | null, status: ExtractionStatus | undefined): Emptiness {
  const hasRun = extraction != null && extraction.runs.length > 0
  if (hasRun && extraction.state !== 'FAILED') return null
  if (extraction?.state === 'FAILED')
    return { kind: 'failed', message: `Extraction failed (${label(extraction.lastAttemptStatus)}); no result to show.` }
  if (extraction?.state === 'NOT_ELIGIBLE') return { kind: 'not-eligible', message: 'This document is not eligible for extraction.' }
  if (status && !status.modelReachable)
    return { kind: 'disabled', message: `AI extraction is disabled or its model is unreachable${status.modelMessage ? ` (${status.modelMessage})` : ''}.` }
  if (extraction?.state === 'PENDING') return { kind: 'pending', message: 'Extraction is queued for this document; none has completed yet.' }
  return { kind: 'none', message: 'No extraction has been run for this document.' }
}
