import { useGlobal, useUniverse, type UniverseEntry } from '../api/market'
import { Badge } from '../components/Badge'
import { amount, candlesStale, isStale, percent, price, usdCompact, utcDateTime } from '../format'

export function UniversePage() {
  return (
    <div className="space-y-6">
      <GlobalPanel />
      <UniverseTable />
    </div>
  )
}

function Tile({ label, value, note }: { label: string; value: string; note?: React.ReactNode }) {
  return (
    <div className="rounded-lg border border-zinc-800 bg-zinc-900 px-4 py-3">
      <div className="text-xs text-zinc-400">{label}</div>
      <div className="mt-1 text-xl font-semibold tabular-nums text-zinc-100">{value}</div>
      {note && <div className="mt-1 text-xs text-zinc-500">{note}</div>}
    </div>
  )
}

function GlobalPanel() {
  const global = useGlobal()
  if (global.isPending) return null
  if (global.isError) return <p role="alert" className="text-sm text-red-400">Global market figures could not be loaded.</p>
  const g = global.data
  if (!g) return <p className="text-sm text-zinc-400">No global market figures yet: run discovery first.</p>
  return (
    <section aria-labelledby="global-heading">
      <div className="mb-2 flex flex-wrap items-baseline gap-2">
        <h2 id="global-heading" className="text-sm font-medium text-zinc-300">
          Global market
        </h2>
        <span className="text-xs text-zinc-500">
          {g.source} · captured {utcDateTime(g.capturedAt)}
        </span>
        {isStale(g.capturedAt) && <Badge tone="warning">Stale</Badge>}
      </div>
      <div className="grid grid-cols-2 gap-3 md:grid-cols-5">
        <Tile label="Total market cap" value={usdCompact(g.totalMcapUsd)} />
        <Tile label="24h volume" value={usdCompact(g.totalVolumeUsd)} />
        <Tile label="BTC dominance" value={percent(g.btcDominance)} note="Reported" />
        <Tile
          label="ETH dominance"
          value={percent(g.ethDominance)}
          note={g.ethDominanceBasis === 'DERIVED' ? 'Derived: ETH market cap ÷ total' : g.ethDominanceBasis === 'REPORTED' ? 'Reported' : 'Not available'}
        />
        <Tile
          label="Stablecoin market cap"
          value={usdCompact(g.stablecoinMcapUsd)}
          note={g.stablecoinMcapUsd == null ? 'Not reported by provider' : 'Reported'}
        />
      </div>
    </section>
  )
}

function UniverseTable() {
  const universe = useUniverse()
  if (universe.isPending) return <p className="text-sm text-zinc-400">Loading universe…</p>
  if (universe.isError) return <p role="alert" className="text-sm text-red-400">The universe could not be loaded.</p>
  const rows = [...universe.data].sort((a, b) => (a.rank ?? 1e9) - (b.rank ?? 1e9))
  if (rows.length === 0) return <p className="text-sm text-zinc-400">The universe is empty: run discovery first.</p>
  return (
    <section aria-labelledby="universe-heading">
      <div className="mb-2 flex items-baseline gap-2">
        <h2 id="universe-heading" className="text-sm font-medium text-zinc-300">
          Universe
        </h2>
        <span className="text-xs text-zinc-500">
          {rows.length} members · {rows.filter((r) => r.verified).length} verified
        </span>
      </div>
      <div className="overflow-x-auto rounded-lg border border-zinc-800">
        <table className="w-full text-sm">
          <thead className="bg-zinc-900 text-left text-xs text-zinc-400">
            <tr>
              <th className="px-3 py-2 font-medium">#</th>
              <th className="px-3 py-2 font-medium">Coin</th>
              <th className="px-3 py-2 text-right font-medium">Price (USD)</th>
              <th className="px-3 py-2 text-right font-medium">Market cap</th>
              <th className="px-3 py-2 text-right font-medium">FDV</th>
              <th className="px-3 py-2 text-right font-medium">Circulating supply</th>
              <th className="px-3 py-2 text-right font-medium">24h volume</th>
              <th className="px-3 py-2 font-medium">Data as of</th>
              <th className="px-3 py-2 font-medium">Status</th>
            </tr>
          </thead>
          <tbody>
            {rows.map((r) => (
              <Row key={r.coinId} r={r} />
            ))}
          </tbody>
        </table>
      </div>
    </section>
  )
}

function Row({ r }: { r: UniverseEntry }) {
  const derived = r.circulatingSupplyBasis === 'DERIVED'
  return (
    <tr className="border-t border-zinc-800 hover:bg-zinc-900/60">
      <td className="px-3 py-2 tabular-nums text-zinc-500">{r.rank ?? '—'}</td>
      <td className="px-3 py-2">
        <a href={`#/coin/${r.coinId}`} className="font-medium text-zinc-100 hover:underline">
          {r.symbol}
        </a>
        <span className="ml-2 text-zinc-500">{r.name}</span>
      </td>
      <td className="px-3 py-2 text-right tabular-nums">{price(r.priceUsd)}</td>
      <td className="px-3 py-2 text-right tabular-nums">{usdCompact(r.marketCapUsd)}</td>
      <td className="px-3 py-2 text-right tabular-nums" title={r.fdvBasis ?? undefined}>
        {usdCompact(r.fdvUsd)}
      </td>
      <td className="px-3 py-2 text-right tabular-nums">
        {amount(r.circulatingSupply)}
        {derived && (
          <span className="ml-1 text-[11px] text-zinc-500" title={r.derivation ?? undefined}>
            derived
          </span>
        )}
      </td>
      <td className="px-3 py-2 text-right tabular-nums">{usdCompact(r.volume24hUsd)}</td>
      <td className="px-3 py-2 whitespace-nowrap text-zinc-400">{utcDateTime(r.retrievedAt)}</td>
      <td className="px-3 py-2">
        <div className="flex flex-wrap gap-1">
          {isStale(r.retrievedAt) && <Badge tone="warning" title="Latest snapshot is older than 36 hours">Stale</Badge>}
          {!r.verified && <Badge tone="warning" title={r.reason}>Unverified</Badge>}
          {r.priceDataStatus === 'UNAVAILABLE' ? (
            <Badge tone="neutral" title="No verified Coinbase or Binance market">No price data</Badge>
          ) : (
            candlesStale(r.lastCandleDay) && <Badge tone="warning" title={`Last candle ${r.lastCandleDay ?? 'none'}`}>Candles stale</Badge>
          )}
        </div>
      </td>
    </tr>
  )
}
