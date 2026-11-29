import { useQuery } from '@tanstack/react-query'
import { apiGet } from './client'

export type TermsStatus = 'PERMITTED' | 'CONDITIONAL' | 'UNVERIFIED' | 'PROHIBITED'

export type SourceType = 'NEWS' | 'RESEARCH' | 'CREATOR' | 'COMMUNITY' | 'OFFICIAL' | 'REGULATOR'

export interface ResearchDocument {
  id: number
  title: string
  excerpt: string | null
  url: string
  source: string
  sourceType: SourceType
  selfInterested: boolean
  author: string | null
  categories: string[]
  publishedAt: string | null
  publishedAtBasis: 'PROVIDER' | 'RETRIEVED'
  retrievedAt: string
  textOrigin: 'FEED' | 'NONE'
  sightings: number
  termsNotes: string | null
  duplicateOf: number | null
  eventId: number | null
  eventSources: number | null
  coins: CoinRef[]
}

export interface CoinRef {
  coinId: number
  symbol: string
  status: 'LINKED' | 'AMBIGUOUS'
  method: string
  inTitle: boolean
  lowRelevance: boolean
}

export interface ResearchEvent {
  id: number
  title: string
  status: 'UNCONFIRMED' | 'CONFIRMED' | 'CONFLICTING'
  independentOrigins: number
  documents: number
  firstSeenAt: string
  lastSeenAt: string
  originDocumentId: number
  originSource: string
  originUrl: string
  coins: string[]
}

export interface Feed {
  id: number
  sourceName: string
  url: string
  enabled: boolean
  pollMinutes: number
  lastSuccessAt: string | null
  consecutiveFailures: number
  lastError: string | null
}

export interface ResearchStatus {
  documents: number
  quarantined: number
  feeds: number
  feedsEnabled: number
  feedsFailing: number
}

export interface SourceWithFeeds {
  source: {
    id: number
    name: string
    type: SourceType
    termsStatus: TermsStatus
    termsUrl: string | null
    contentPolicy: string | null
    termsNotes: string | null
  }
  feeds: Feed[]
}

export function useDocuments(filters: { sourceType: SourceType | ''; q: string }) {
  const params = new URLSearchParams({ limit: '200' })
  if (filters.sourceType) params.set('sourceType', filters.sourceType)
  if (filters.q.trim()) params.set('q', filters.q.trim())
  return useQuery({
    queryKey: ['research-documents', filters],
    queryFn: () => apiGet<ResearchDocument[]>(`/api/research/documents?${params}`),
    placeholderData: (previous) => previous,
  })
}

export function useCoinEvents(coinId: number, from: string) {
  return useQuery({
    queryKey: ['coin-events', coinId, from],
    queryFn: () => apiGet<ResearchEvent[]>(`/api/research/events?coinId=${coinId}&from=${from}&limit=50`),
  })
}

export function useResearchStatus() {
  return useQuery({ queryKey: ['research-status'], queryFn: () => apiGet<ResearchStatus>('/api/research/status') })
}

export function useResearchSources() {
  return useQuery({ queryKey: ['research-sources'], queryFn: () => apiGet<SourceWithFeeds[]>('/api/research/sources') })
}
