import { useState } from 'react'
import { useCandles, useUniverse } from '../api/market'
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
