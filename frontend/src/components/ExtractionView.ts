import { createElement as h, type ReactNode } from 'react'
import type { Claim, Extraction, ExtractionStatus, Passage, SentimentRow } from '../api/extraction.ts'
import { emptyState, groupClaimsByCoin, label, passageView, runOutcome, safeQuote, spanView } from '../extraction.ts'
import { utcDateTime } from '../format.ts'

// Pure presentation (props in, markup out) written with createElement so the Node test runner can import it (it cannot load .tsx).
// All text is a React text node (escaped). Markup mirrors Badge.tsx; shortcut: Badge is duplicated here, merge if Badge.tsx becomes .ts.
const tones = { warning: 'border-[#fab219]/40 text-[#fab219]', neutral: 'border-zinc-700 text-zinc-400' } as const
const badge = (tone: keyof typeof tones, children: ReactNode, title?: string) =>
  h('span', { title, className: `inline-flex items-center gap-1 whitespace-nowrap rounded border px-1.5 py-0.5 text-[11px] leading-none ${tones[tone]}` },
    h('span', { 'aria-hidden': 'true', className: 'font-bold' }, tone === 'warning' ? '!' : '·'), children)

const unverified = () => badge('neutral', 'Unverified', 'Extracted by a model; not verified')
const instructionBadge = () => badge('warning', 'Contains instruction text', 'The quoted text looks like instructions to an AI')
const quoteClass = 'mt-0.5 break-words border-l-2 border-zinc-700 pl-2 text-zinc-400'

const dd = (children: ReactNode) => h('dd', { className: 'min-w-0 break-words text-zinc-200' }, children)

export function ExtractionView({ extraction: ex, status }: { extraction: Extraction | null; status: ExtractionStatus | undefined }) {
  const empty = emptyState(ex, status)
  const active = ex?.runs.find((r) => r.active)
  return h('div', { className: 'mt-2 space-y-3 rounded-lg border border-zinc-800 p-3' },
    h('p', { className: 'text-zinc-500' }, 'Model output, not verified fact. Each item quotes the text it was taken from; check the quote.'),
    empty && h('p', { className: 'text-zinc-300' }, empty.message),
    ex && active && h('dl', { className: 'grid grid-cols-[auto_minmax(0,1fr)] gap-x-3 gap-y-0.5 text-zinc-400' },
      h('dt', null, 'Run'), dd(`#${active.id} (attempt ${active.attempt}, ${active.origin.toLowerCase()})`),
      h('dt', null, 'Model'), dd(`${active.model}${active.modelDigest ? ` · ${active.modelDigest.slice(0, 12)}` : ''}`),
      h('dt', null, 'Prompt'), dd(`${active.promptVersion} · schema ${active.schemaVersion} · validator ${active.validatorVersion}${status && status.schemaVersion !== active.schemaVersion ? ` (current schema: ${status.schemaVersion})` : ''}`),
      h('dt', null, 'Status'), dd(`${label(active.status)} · ${runOutcome(active.status, active.rejected)}`),
      h('dt', null, 'Finished'), dd(utcDateTime(active.finishedAt))),
    ex && ex.runs.length > 1 && h('p', { className: 'text-zinc-500' }, `${ex.runs.length} runs on record; the active one is shown.`),
    ex && ex.claims.length > 0 && h('section', { 'aria-label': 'Claims' },
      h('h3', { className: 'font-medium text-zinc-300' }, `Claims (${ex.claims.length})`),
      groupClaimsByCoin(ex.claims).map((g) => h('div', { key: g.coin, className: 'mt-1' },
        h('h4', { className: 'text-zinc-400' }, g.coin || 'No coin'),
        h('ul', { className: 'space-y-2' }, g.claims.map((c) => claimItem(c)))))),
    ex && ex.claims.length === 0 && active && h('p', { className: 'text-zinc-400' }, 'The run produced no accepted claims.'),
    ex && ex.sentiment.length > 0 && h('section', { 'aria-label': 'Sentiment' },
      h('h3', { className: 'font-medium text-zinc-300' }, 'Sentiment'),
      h('ul', { className: 'space-y-2' }, ex.sentiment.map((s) => sentimentItem(s)))))
}

function quote(p: Passage) {
  const v = passageView(p)
  return h('blockquote', { className: quoteClass },
    h('span', { className: 'text-zinc-500' }, `${v.where} · ${label(p.strength)} evidence: `), `“${v.quote}”`)
}

function claimItem(c: Claim) {
  const v = spanView(c.field, c.spanStart, c.spanEnd, c.evidence)
  return h('li', { key: c.id, className: 'min-w-0' },
    h('div', { className: 'flex flex-wrap items-center gap-1.5' },
      h('span', { className: 'min-w-0 break-words text-zinc-200' }, safeQuote(c.text)),
      unverified(), badge('neutral', label(c.type)), badge('neutral', label(c.category)),
      c.containsInstructionText && instructionBadge()),
    h('blockquote', { className: quoteClass },
      h('span', { className: 'text-zinc-500' }, `${v.where} · ${label(c.evidenceStrength)} evidence: `), `“${v.quote}”`))
}

function sentimentItem(s: SentimentRow) {
  return h('li', { key: s.symbol, className: 'min-w-0' },
    h('div', { className: 'flex flex-wrap items-center gap-1.5' },
      h('span', { className: 'text-zinc-200' }, safeQuote(s.symbol)),
      unverified(),
      s.containsInstructionText && instructionBadge()),
    s.articleTone && h('p', { className: 'text-zinc-400' }, `Article tone: ${label(s.articleTone)}`),
    s.tone && quote(s.tone),
    s.marketSentimentReported && h('p', { className: 'text-zinc-400' }, `Market sentiment reported: ${label(s.marketSentimentReported)}`),
    s.market && quote(s.market),
    s.implication && h('p', { className: 'text-zinc-400' }, `Implication: ${label(s.implication)}`),
    s.implicationEvidence && quote(s.implicationEvidence),
    s.legacySharedEvidence && quote(s.legacySharedEvidence))
}
