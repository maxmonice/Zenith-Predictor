import { useEffect, useRef, useState } from 'react'
import type { Candle } from '../api/market'
import { amount, niceTicks, price } from '../format'

// Polarity pair from the dataviz reference palette (dark steps), validated on the zinc-900 card surface.
// Up is also hollow and down filled, so direction never depends on color alone.
const UP = '#3987e5'
const DOWN = '#e66767'
const SURFACE = '#18181b'
const GRID = '#2c2c2a'
const AXIS = '#898781'

const HEIGHT = 360
const M = { top: 12, right: 72, bottom: 26, left: 8 }

export function CandleChart({ candles, label }: { candles: Candle[]; label: string }) {
  const wrap = useRef<HTMLDivElement>(null)
  const [width, setWidth] = useState(800)
  const [active, setActive] = useState<number | null>(null)

  useEffect(() => {
    const el = wrap.current
    if (!el) return
    const ro = new ResizeObserver(([e]) => setWidth(Math.max(320, Math.floor(e.contentRect.width))))
    ro.observe(el)
    return () => ro.disconnect()
  }, [])

  if (candles.length === 0) return <p className="text-sm text-zinc-400">No candles in this range.</p>

  const lo = Math.min(...candles.map((c) => c.low))
  const hi = Math.max(...candles.map((c) => c.high))
  const pad = (hi - lo) * 0.05 || hi * 0.01
  const y0 = lo - pad
  const y1 = hi + pad
  const plotW = width - M.left - M.right
  const plotH = HEIGHT - M.top - M.bottom
  const band = plotW / candles.length
  const body = Math.max(1, Math.min(12, band * 0.7))
  const x = (i: number) => M.left + band * i + band / 2
  const y = (v: number) => M.top + ((y1 - v) / (y1 - y0)) * plotH
  const ticks = niceTicks(y0, y1)
  const monthStarts = candles
    .map((c, i) => ({ c, i }))
    .filter(({ c, i }) => i === 0 || c.day.slice(0, 7) !== candles[i - 1].day.slice(0, 7))
  const labelEvery = Math.max(1, Math.ceil(monthStarts.length / Math.max(1, Math.floor(plotW / 70))))

  const pick = (clientX: number) => {
    const rect = wrap.current?.getBoundingClientRect()
    if (!rect) return
    const i = Math.floor((clientX - rect.left - M.left) / band)
    setActive(Math.max(0, Math.min(candles.length - 1, i)))
  }
  const onKey = (e: React.KeyboardEvent) => {
    const last = candles.length - 1
    if (e.key === 'ArrowLeft') setActive((a) => Math.max(0, (a ?? last) - 1))
    else if (e.key === 'ArrowRight') setActive((a) => Math.min(last, (a ?? last) + 1))
    else if (e.key === 'Escape') setActive(null)
    else return
    e.preventDefault()
  }

  const a = active == null ? null : candles[active]
  const tipLeft = active == null ? 0 : x(active) > width / 2 ? x(active) - 196 : x(active) + 12

  return (
    <div>
      <div className="mb-2 flex items-center gap-4 text-xs text-zinc-400">
        <span className="flex items-center gap-1.5">
          <svg width="10" height="12" aria-hidden="true"><rect x="1" y="1" width="8" height="10" fill={SURFACE} stroke={UP} strokeWidth="1.5" /></svg>
          Up (close ≥ open)
        </span>
        <span className="flex items-center gap-1.5">
          <svg width="10" height="12" aria-hidden="true"><rect x="1" y="1" width="8" height="10" fill={DOWN} /></svg>
          Down
        </span>
      </div>
      <div
        ref={wrap}
        className="relative rounded-lg border border-zinc-800 bg-zinc-900 outline-none focus-visible:ring-2 focus-visible:ring-zinc-500"
        tabIndex={0}
        role="img"
        aria-label={`${label}. Use left and right arrow keys to read each day.`}
        onPointerMove={(e) => pick(e.clientX)}
        onPointerLeave={() => setActive(null)}
        onKeyDown={onKey}
        onBlur={() => setActive(null)}
      >
        <svg width={width} height={HEIGHT} className="block select-none">
          {ticks.map((t) => (
            <g key={t}>
              <line x1={M.left} x2={M.left + plotW} y1={y(t)} y2={y(t)} stroke={GRID} strokeWidth="1" />
              <text x={M.left + plotW + 6} y={y(t)} dy="0.32em" fontSize="11" fill={AXIS}>
                {t >= 1000 ? t.toLocaleString('en-US', { maximumFractionDigits: 0 }) : price(t)}
              </text>
            </g>
          ))}
          {monthStarts.map(({ c, i }, k) =>
            k % labelEvery === 0 && x(i) > M.left + 18 && x(i) < M.left + plotW - 18 ? (
              <text key={c.day} x={x(i)} y={HEIGHT - 8} fontSize="11" fill={AXIS} textAnchor="middle">
                {new Date(`${c.day}T00:00:00Z`).toLocaleString('en-US', { month: 'short', year: '2-digit', timeZone: 'UTC' })}
              </text>
            ) : null,
          )}
          {candles.map((c, i) => {
            const up = c.close >= c.open
            const color = up ? UP : DOWN
            const top = y(Math.max(c.open, c.close))
            const h = Math.max(1, Math.abs(y(c.open) - y(c.close)))
            return (
              <g key={c.day} opacity={active == null || active === i ? 1 : 0.55}>
                <line x1={x(i)} x2={x(i)} y1={y(c.high)} y2={y(c.low)} stroke={color} strokeWidth="1" />
                <rect
                  x={x(i) - body / 2}
                  y={top}
                  width={body}
                  height={h}
                  fill={up ? SURFACE : color}
                  stroke={color}
                  strokeWidth={up && body > 2 ? 1 : 0}
                />
              </g>
            )
          })}
          {a && active != null && (
            <>
              <line x1={x(active)} x2={x(active)} y1={M.top} y2={M.top + plotH} stroke={AXIS} strokeWidth="1" strokeDasharray="2 3" />
              <line x1={M.left} x2={M.left + plotW} y1={y(a.close)} y2={y(a.close)} stroke={AXIS} strokeWidth="1" strokeDasharray="2 3" />
            </>
          )}
        </svg>
        {a && (
          <div
            className="pointer-events-none absolute top-3 w-[184px] rounded-md border border-zinc-700 bg-zinc-950/95 p-2 text-xs shadow-lg"
            style={{ left: tipLeft }}
            role="status"
          >
            <div className="mb-1 font-medium text-zinc-200">{a.day} (UTC)</div>
            <dl className="grid grid-cols-[auto_1fr] gap-x-3 gap-y-0.5 tabular-nums">
              {(['open', 'high', 'low', 'close'] as const).map((k) => (
                <div key={k} className="contents">
                  <dt className="text-zinc-500 capitalize">{k}</dt>
                  <dd className="text-right font-semibold text-zinc-100">{price(a[k])}</dd>
                </div>
              ))}
              <dt className="text-zinc-500">Volume</dt>
              <dd className="text-right text-zinc-100">{amount(a.volumeQuote)}</dd>
            </dl>
            <div className="mt-1 text-zinc-500">
              {a.quoteAsset} · {a.source} {a.marketId}
            </div>
            {a.quality === 'DISAGREEMENT' && (
              <div className="mt-1 text-[#fab219]">! Exchanges disagree by more than 2% on this close</div>
            )}
          </div>
        )}
      </div>
      <details className="mt-3 text-sm">
        <summary className="cursor-pointer text-zinc-400 hover:text-zinc-200">Show as table</summary>
        <div className="mt-2 max-h-80 overflow-auto rounded-lg border border-zinc-800">
          <table className="w-full text-xs tabular-nums">
            <thead className="sticky top-0 bg-zinc-900 text-left text-zinc-400">
              <tr>
                {['Day (UTC)', 'Open', 'High', 'Low', 'Close', `Volume (${candles[0].quoteAsset})`, 'Quality'].map((h) => (
                  <th key={h} className="px-3 py-1.5 font-medium">{h}</th>
                ))}
              </tr>
            </thead>
            <tbody>
              {[...candles].reverse().map((c) => (
                <tr key={c.day} className="border-t border-zinc-800">
                  <td className="px-3 py-1">{c.day}</td>
                  <td className="px-3 py-1">{price(c.open)}</td>
                  <td className="px-3 py-1">{price(c.high)}</td>
                  <td className="px-3 py-1">{price(c.low)}</td>
                  <td className="px-3 py-1">{price(c.close)}</td>
                  <td className="px-3 py-1">{amount(c.volumeQuote)}</td>
                  <td className="px-3 py-1">{c.quality === 'DISAGREEMENT' ? '! Disagreement' : c.quality}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </details>
    </div>
  )
}
