const compact = new Intl.NumberFormat('en-US', { notation: 'compact', maximumFractionDigits: 2 })

export function usdCompact(v: number | null | undefined): string {
  return v == null ? '—' : `$${compact.format(v)}`
}

/** Prices keep about 4 significant figures below $1 (memecoins), 2 decimals above. */
export function price(v: number | null | undefined): string {
  if (v == null) return '—'
  if (v >= 1) return v.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
  return v.toLocaleString('en-US', { maximumSignificantDigits: 4 })
}

export function amount(v: number | null | undefined): string {
  return v == null ? '—' : compact.format(v)
}

export function percent(v: number | null | undefined): string {
  return v == null ? '—' : `${v.toFixed(2)}%`
}

export function utcDateTime(iso: string | null | undefined): string {
  if (!iso) return '—'
  return new Date(iso).toISOString().slice(0, 16).replace('T', ' ') + ' UTC'
}

export function utcToday(): string {
  return new Date().toISOString().slice(0, 10)
}

export function daysAgo(days: number): string {
  return new Date(Date.now() - days * 86_400_000).toISOString().slice(0, 10)
}

/** Snapshots are daily: older than 36 hours means a missed snapshot. */
export const SNAPSHOT_STALE_HOURS = 36

export function isStale(iso: string | null | undefined, hours = SNAPSHOT_STALE_HOURS): boolean {
  return !iso || Date.now() - new Date(iso).getTime() > hours * 3_600_000
}

/** Daily candles: the latest complete UTC day is yesterday; anything older is stale. */
export function candlesStale(lastDay: string | null): boolean {
  return !lastDay || lastDay < daysAgo(1)
}

/** Round tick values covering [lo, hi]. */
export function niceTicks(lo: number, hi: number, count = 5): number[] {
  const span = hi - lo
  if (!(span > 0)) return [lo]
  const raw = span / count
  const pow = 10 ** Math.floor(Math.log10(raw))
  const step = [1, 2, 2.5, 5, 10].map((m) => m * pow).find((s) => s >= raw) ?? 10 * pow
  const out: number[] = []
  for (let v = Math.ceil(lo / step) * step; v <= hi + step * 1e-9; v += step) out.push(Number(v.toPrecision(12)))
  return out
}
