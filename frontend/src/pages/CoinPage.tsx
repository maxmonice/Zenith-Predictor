import { useState } from 'react'
import { useCandles, useUniverse } from '../api/market'
import { useCoinEvents } from '../api/research'
import { Badge } from '../components/Badge'
import { CandleChart } from '../components/CandleChart'
import { amount, candlesStale, daysAgo, isStale, price, usdCompact, utcDateTime } from '../format'

const RANGES = [30, 90, 180, 365] as const

export function CoinPage({ coinId }: { coinId: number }) {
  const universe = useUniverse()
  const [days, setDays] = useState<(typeof RANGES)[number]>(180)
  const candles = useCandles(coinId, daysAgo(days))
  const coin = universe.data?.find((c) => c.coinId === coinId)

  if (universe.isPending) return <p className="text-sm text-zinc-400">Loading…</p>
  if (!coin) return <p className="text-sm text-zinc-400">This coin is not a current universe member. <a href="#/" className="underline">Back to the universe</a></p>

  const derived = coin.circulatingSupplyBasis === 'DERIVED'
  const series = candles.data ?? []
  return (
    <div className="space-y-6">
      <div>
        <a href="#/" className="text-xs text-zinc-400 hover:text-zinc-200">← Universe</a>
        <div className="mt-1 flex flex-wrap items-baseline gap-3">
          <h1 className="text-2xl font-semibold">{coin.symbol}</h1>
          <span className="text-zinc-400">{coin.name}</span>
          {coin.rank != null && <span className="text-sm text-zinc-500">Rank {coin.rank}</span>}
          {!coin.verified && <Badge tone="warning" title={coin.reason}>Unverified</Badge>}
          {isStale(coin.retrievedAt) && <Badge tone="warning">Snapshot stale</Badge>}
        </div>
      </div>

      <dl className="grid grid-cols-2 gap-3 md:grid-cols-5">
        {[
          ['Price (USD)', price(coin.priceUsd), `${coin.source ?? ''} · ${utcDateTime(coin.retrievedAt)}`],
          ['Market cap', usdCompact(coin.marketCapUsd), null],
          ['FDV', usdCompact(coin.fdvUsd), coin.fdvBasis === 'REPORTED' ? 'Reported' : coin.fdvBasis ? 'Derived' : null],
          ['Circulating supply', amount(coin.circulatingSupply), derived ? 'Derived: market cap ÷ price' : coin.circulatingSupplyBasis === 'REPORTED' ? 'Reported' : 'Basis unknown'],
          ['24h volume', usdCompact(coin.volume24hUsd), null],
        ].map(([label, value, note]) => (
          <div key={label} className="rounded-lg border border-zinc-800 bg-zinc-900 px-4 py-3">
            <dt className="text-xs text-zinc-400">{label}</dt>
            <dd className="mt-1 text-lg font-semibold tabular-nums">{value}</dd>
            {note && <dd className="mt-1 text-xs text-zinc-500">{note}</dd>}
          </div>
        ))}
      </dl>

      <CoinNews coinId={coinId} />

      <section aria-labelledby="chart-heading">
        <div className="mb-3 flex flex-wrap items-center gap-3">
          <h2 id="chart-heading" className="text-sm font-medium text-zinc-300">Daily candles</h2>
          {coin.priceDataStatus === 'AVAILABLE' && <div role="group" aria-label="Range" className="flex overflow-hidden rounded-md border border-zinc-700 text-xs">
            {RANGES.map((r) => (
              <button
                key={r}
                onClick={() => setDays(r)}
                aria-pressed={days === r}
                className={`px-2.5 py-1 ${days === r ? 'bg-zinc-700 font-semibold text-zinc-100' : 'text-zinc-400 hover:bg-zinc-800'}`}
              >
                {r === 365 ? '1Y' : `${r}D`}
              </button>
            ))}
          </div>}
          {series.length > 0 && (
            <span className="text-xs text-zinc-500">
              {series[0].source} {series[0].marketId} · prices in {series[0].quoteAsset} · last day {series.at(-1)?.day}
            </span>
          )}
          {coin.priceDataStatus === 'AVAILABLE' && candlesStale(coin.lastCandleDay) && (
            <Badge tone="warning" title={`Last stored candle: ${coin.lastCandleDay ?? 'none'}`}>Candles stale</Badge>
          )}
        </div>
        {coin.priceDataStatus === 'UNAVAILABLE' ? (
          <p className="rounded-lg border border-zinc-800 bg-zinc-900 p-4 text-sm text-zinc-400">
            No price data: {coin.symbol} has no verified Coinbase or Binance market, so no candles are shown. Nothing is substituted.
          </p>
        ) : candles.isError ? (
          <p role="alert" className="text-sm text-red-400">Candles could not be loaded.</p>
        ) : candles.isPending ? (
          <p className="text-sm text-zinc-400">Loading candles…</p>
        ) : (
          <div className={candles.isFetching ? 'opacity-60 transition-opacity' : ''}>
            <CandleChart candles={series} label={`${coin.symbol} daily candles, last ${days} days`} />
          </div>
        )}
      </section>
    </div>
  )
}

// Feed-supplied URLs are untrusted: only http(s) becomes a link.
const safeHref = (url: string) => (/^https?:\/\//i.test(url) ? url : undefined)

/** Stories about this coin (deduplicated into events). No coverage means no stored news, not neutral news. */
function CoinNews({ coinId }: { coinId: number }) {
  const events = useCoinEvents(coinId, daysAgo(30))
  return (
    <section aria-labelledby="news-heading">
      <div className="mb-2 flex items-baseline gap-2">
        <h2 id="news-heading" className="text-sm font-medium text-zinc-300">News</h2>
        <span className="text-xs text-zinc-500">Last 30 days · one row per story, however many feeds carried it</span>
      </div>
      {events.isError && <p role="alert" className="text-sm text-red-400">News could not be loaded.</p>}
      {events.data && events.data.length === 0 && (
        <p className="rounded-lg border border-zinc-800 bg-zinc-900 p-4 text-sm text-zinc-400">
          No coverage in the feeds Zenith reads. That means no stored news, not neutral news.
        </p>
      )}
      {events.data && events.data.length > 0 && (
        <ul className="divide-y divide-zinc-800 rounded-lg border border-zinc-800">
          {events.data.map((e) => {
            const href = safeHref(e.originUrl)
            return (
              <li key={e.id} className="px-4 py-2.5">
                <div className="flex flex-wrap items-center gap-2 text-xs text-zinc-500">
                  <span className="font-medium text-zinc-300">{e.originSource}</span>
                  <span>{utcDateTime(e.firstSeenAt)}</span>
                  {e.status === 'CONFIRMED' ? (
                    <Badge tone="good" title="Two or more independent publishers, a regulator, or the project's own feed">Confirmed</Badge>
                  ) : (
                    <Badge tone="neutral" title="One publisher so far">Unconfirmed</Badge>
                  )}
                  {e.independentOrigins > 1 && <span>· {e.independentOrigins} independent sources</span>}
                  {e.documents > 1 && <span>· {e.documents} articles</span>}
                </div>
                <div className="mt-0.5 text-sm text-zinc-100">
                  {href ? <a href={href} target="_blank" rel="noopener noreferrer" className="hover:underline">{e.title}</a> : e.title}
                </div>
              </li>
            )
          })}
        </ul>
      )}
    </section>
  )
}
