import { useQuery } from '@tanstack/react-query'
import { apiGet } from './client'

// Decimals arrive as JSON numbers; they are display-only here (no arithmetic beyond formatting).
export interface UniverseEntry {
  coinId: number
  externalId: string
  symbol: string
  name: string
  categories: string[]
  memberSince: string
  lastConfirmed: string | null
  verified: boolean
  reason: string
  rank: number | null
  priceUsd: number | null
  marketCapUsd: number | null
  fdvUsd: number | null
  volume24hUsd: number | null
  circulatingSupply: number | null
  totalSupply: number | null
  maxSupply: number | null
  circulatingSupplyBasis: 'REPORTED' | 'DERIVED' | null
  fdvBasis: string | null
  derivation: string | null
  derivedAt: string | null
  providerUpdatedAt: string | null
  retrievedAt: string | null
  source: string | null
  crossCheckStatus: string | null
  crossCheckNote: string | null
  crossCheckSource: string | null
  candleSources: string[]
  priceDataStatus: 'AVAILABLE' | 'UNAVAILABLE'
  lastCandleDay: string | null
}

export interface GlobalView {
  capturedAt: string
  retrievedAt: string
  source: string
  totalMcapUsd: number
  totalVolumeUsd: number | null
  btcDominance: number | null
  ethDominance: number | null
  ethDominanceBasis: 'REPORTED' | 'DERIVED' | null
  stablecoinMcapUsd: number | null
}

export interface Candle {
  day: string
  open: number
  high: number
  low: number
  close: number
  volumeQuote: number
  quoteAsset: string
  quality: 'FULL' | 'CLOSE_ONLY' | 'DISAGREEMENT'
  source: string
  marketId: string
  retrievedAt: string
}

export function useUniverse() {
  return useQuery({ queryKey: ['universe'], queryFn: () => apiGet<UniverseEntry[]>('/api/universe') })
}

export function useGlobal() {
  return useQuery({
    queryKey: ['global'],
    // 204 before the first discovery: no figures yet.
    queryFn: async () => {
      const res = await fetch('/api/universe/global')
      if (res.status === 204) return null
      if (!res.ok) throw new Error(`HTTP ${res.status}`)
      return (await res.json()) as GlobalView
    },
  })
}

export function useCandles(coinId: number, from: string) {
  return useQuery({
    queryKey: ['candles', coinId, from],
    queryFn: () => apiGet<Candle[]>(`/api/universe/${coinId}/candles?from=${from}`),
    placeholderData: (previous) => previous, // keep the frame while a new range loads
  })
}
