import { useState } from 'react'
import { useDocuments, useResearchSources, useResearchStatus, type ResearchDocument, type SourceType, type TermsStatus } from '../api/research'
import { Badge } from '../components/Badge'
import { ExtractionSection } from '../components/ExtractionSection'
import { utcDateTime } from '../format'

const TYPES: { value: SourceType | ''; label: string }[] = [
  { value: '', label: 'All sources' },
  { value: 'NEWS', label: 'News' },
  { value: 'OFFICIAL', label: 'Official' },
  { value: 'REGULATOR', label: 'Regulator' },
]

// Feed-supplied URLs are untrusted: only http(s) becomes a link.
const safeHref = (url: string) => (/^https?:\/\//i.test(url) ? url : undefined)

export function IntelligencePage() {
  const [sourceType, setSourceType] = useState<SourceType | ''>('')
  const [q, setQ] = useState('')
  const docs = useDocuments({ sourceType, q })
  const status = useResearchStatus()

  return (
    <div className="space-y-4">
      <div className="flex flex-wrap items-baseline gap-2">
        <h1 className="text-lg font-semibold">Intelligence</h1>
        {status.data && (
          <span className="text-xs text-zinc-500">
            {status.data.documents} documents · {status.data.feedsEnabled} feeds enabled
          </span>
        )}
        {status.data && status.data.feedsFailing > 0 && <Badge tone="warning">{status.data.feedsFailing} feeds failing</Badge>}
        {status.data && status.data.quarantined > 0 && (
          <Badge tone="neutral" title="Collected before their sources' terms were checked; hidden from research until you decide to delete or keep them">
            {status.data.quarantined} quarantined
          </Badge>
        )}
      </div>

      <div className="flex flex-wrap items-center gap-3">
        <select
          aria-label="Source type"
          value={sourceType}
          onChange={(e) => setSourceType(e.target.value as SourceType | '')}
          className="rounded-md border border-zinc-700 bg-zinc-900 px-2 py-1 text-sm"
        >
          {TYPES.map((t) => (
            <option key={t.value} value={t.value}>{t.label}</option>
          ))}
        </select>
        <input
          type="search"
          aria-label="Search titles and excerpts"
          placeholder="Search titles and excerpts"
          value={q}
          onChange={(e) => setQ(e.target.value)}
          className="w-64 rounded-md border border-zinc-700 bg-zinc-900 px-2 py-1 text-sm"
        />
        <span className="text-xs text-zinc-500">Last 7 days. Excerpts and links only; the article stays with its publisher.</span>
      </div>

      {docs.isError && <p role="alert" className="text-sm text-red-400">Documents could not be loaded.</p>}
      {docs.isPending && <p className="text-sm text-zinc-400">Loading…</p>}
      {docs.data && docs.data.length === 0 && <p className="text-sm text-zinc-400">No documents match. Feeds may not have been polled yet.</p>}
      {docs.data && (
        <ul className={`divide-y divide-zinc-800 rounded-lg border border-zinc-800 ${docs.isFetching ? 'opacity-60' : ''}`}>
          {docs.data.map((d) => (
            <DocumentRow key={d.id} d={d} />
          ))}
        </ul>
      )}

      <FeedHealth />
    </div>
  )
}

function DocumentRow({ d }: { d: ResearchDocument }) {
  const href = safeHref(d.url)
  return (
    <li className="px-4 py-3">
      <div className="flex flex-wrap items-center gap-2 text-xs text-zinc-500">
        <span className="font-medium text-zinc-300">{d.source}</span>
        {d.sourceType !== 'NEWS' && <Badge tone="neutral">{d.sourceType === 'OFFICIAL' ? 'Official' : d.sourceType === 'REGULATOR' ? 'Regulator' : d.sourceType}</Badge>}
        {d.selfInterested && <Badge tone="neutral" title="The project publishes about itself">Self-interested</Badge>}
        <span title={`Retrieved ${utcDateTime(d.retrievedAt)}`}>
          {d.publishedAtBasis === 'PROVIDER' ? `Published ${utcDateTime(d.publishedAt)}` : `No publish date · retrieved ${utcDateTime(d.retrievedAt)}`}
        </span>
        {d.sightings > 1 && <span>· listed in {d.sightings} feeds</span>}
        {d.duplicateOf != null && <Badge tone="neutral" title={`Same text as document ${d.duplicateOf} from another publisher`}>Duplicate</Badge>}
        {d.eventSources != null && d.eventSources > 1 && (
          <Badge tone="good" title="Independent publishers covering this story">{d.eventSources} sources</Badge>
        )}
      </div>
      <h2 className="mt-1 break-words text-sm font-medium text-zinc-100">
        {href ? (
          <a href={href} target="_blank" rel="noopener noreferrer" className="hover:underline">{d.title}</a>
        ) : (
          d.title
        )}
      </h2>
      {d.excerpt && <p className="mt-1 line-clamp-2 break-words text-sm text-zinc-400">{d.excerpt}</p>}
      <CoinChips coins={d.coins} />
      <ExtractionSection documentId={d.id} />
      {d.textOrigin === 'NONE' && <p className="mt-1 text-xs text-zinc-500">Headline only (publisher content not stored).</p>}
    </li>
  )
}

// Polling is enforced by the backend per terms status; this only explains it.
function TermsBadge({ status, notes }: { status: TermsStatus; notes: string | null }) {
  const t = notes ?? undefined
  if (status === 'PERMITTED') return <Badge tone="good" title={t}>Permitted</Badge>
  if (status === 'CONDITIONAL') return <Badge tone="warning" title={t}>Needs declared contact</Badge>
  if (status === 'UNVERIFIED') return <Badge tone="warning" title={t}>Unverified: off by default</Badge>
  return <Badge tone="neutral" title={t}>Prohibited: never polled</Badge>
}

// Linked coins link to their page; ambiguous mentions are shown muted with a "?" and never count as coverage.
function CoinChips({ coins }: { coins: ResearchDocument['coins'] }) {
  if (coins.length === 0) return null
  return (
    <div className="mt-1.5 flex flex-wrap gap-1">
      {coins.map((c) =>
        c.status === 'LINKED' ? (
          <a key={c.coinId} href={`#/coin/${c.coinId}`} title={`${c.method.toLowerCase()}${c.lowRelevance ? ', market wrap' : ''}`}
            className={`rounded border border-zinc-700 px-1.5 py-0.5 text-[11px] ${c.lowRelevance ? 'text-zinc-500' : 'text-zinc-200'} hover:bg-zinc-800`}>
            {c.symbol}
          </a>
        ) : (
          <span key={c.coinId} title="Ambiguous mention (for example a ticker that is also an ordinary word): not linked"
            className="rounded border border-dashed border-zinc-700 px-1.5 py-0.5 text-[11px] text-zinc-500">
            {c.symbol}?
          </span>
        ),
      )}
    </div>
  )
}

function FeedHealth() {
  const sources = useResearchSources()
  if (!sources.data) return null
  const feeds = sources.data.flatMap((s) => s.feeds.map((f) => ({ ...f, terms: s.source.termsStatus, termsNotes: s.source.termsNotes })))
  return (
    <details className="text-sm">
      <summary className="cursor-pointer text-zinc-400 hover:text-zinc-200">Feeds ({feeds.length})</summary>
      <div className="mt-2 overflow-x-auto rounded-lg border border-zinc-800">
        <table className="w-full text-xs">
          <thead className="bg-zinc-900 text-left text-zinc-400">
            <tr>
              <th className="px-3 py-1.5 font-medium">Source</th>
              <th className="px-3 py-1.5 font-medium">Feed</th>
              <th className="px-3 py-1.5 font-medium">Terms</th>
              <th className="px-3 py-1.5 font-medium">Every</th>
              <th className="px-3 py-1.5 font-medium">Last success</th>
              <th className="px-3 py-1.5 font-medium">Status</th>
            </tr>
          </thead>
          <tbody>
            {feeds.map((f) => (
              <tr key={f.id} className="border-t border-zinc-800">
                <td className="px-3 py-1.5 text-zinc-200">{f.sourceName}</td>
                <td className="max-w-xs truncate px-3 py-1.5 text-zinc-400" title={f.url}>{f.url}</td>
                <td className="px-3 py-1.5"><TermsBadge status={f.terms} notes={f.termsNotes} /></td>
                <td className="px-3 py-1.5 text-zinc-400">{f.pollMinutes >= 60 ? `${f.pollMinutes / 60} h` : `${f.pollMinutes} min`}</td>
                <td className="px-3 py-1.5 whitespace-nowrap text-zinc-400">{utcDateTime(f.lastSuccessAt)}</td>
                <td className="px-3 py-1.5">
                  {!f.enabled ? (
                    <Badge tone="neutral">Disabled</Badge>
                  ) : f.consecutiveFailures > 0 ? (
                    <Badge tone="warning" title={f.lastError ?? undefined}>Failing ×{f.consecutiveFailures}</Badge>
                  ) : f.lastSuccessAt ? (
                    <Badge tone="good">OK</Badge>
                  ) : (
                    <Badge tone="neutral">Not polled yet</Badge>
                  )}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
    </details>
  )
}
