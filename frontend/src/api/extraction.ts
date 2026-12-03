import { useQuery } from '@tanstack/react-query'
import { apiGet } from './client'

// Shapes mirror ExtractionStore / ExtractionController records. Everything here is model output, never verified fact.

export interface Passage {
  field: string
  start: number
  end: number
  text: string
  strength: string
}

export interface Claim {
  id: number
  documentId: number
  documentTitle: string
  documentUrl: string
  source: string
  sourceType: string
  publishedAt: string | null
  eventId: number | null
  eventSources: number | null
  eventStatus: string | null
  text: string
  type: string
  category: string
  attributedTo: string | null
  timeReference: string | null
  field: string
  spanStart: number
  spanEnd: number
  evidence: string
  evidenceStrength: string
  chunkIndex: number | null
  containsInstructionText: boolean
  modelConfidence: string | null
  coins: string[]
  runId: number
  runStatus: string
  extractionState: string
  model: string | null
  promptVersion: string
  schemaVersion: string
  validatorVersion: string
  verification: string
}

export interface SentimentRow {
  symbol: string
  articleTone: string | null
  tone: Passage | null
  marketSentimentReported: string | null
  market: Passage | null
  implication: string | null
  implicationEvidence: Passage | null
  chunkIndex: number | null
  containsInstructionText: boolean
  legacySharedEvidence: Passage | null
}

export interface CoinDecision {
  id: number
  symbol: string
  decision: string
  evidence: Passage | null
  chunkIndex: number
  containsInstructionText: boolean
  runId: number
  createdAt: string
  revertedAt: string | null
  revertedReason: string | null
  effective: boolean
}

export interface RunSummary {
  id: number
  attempt: number
  status: string
  model: string | null
  modelDigest: string | null
  promptVersion: string
  schemaVersion: string
  validatorVersion: string
  chunks: number
  rejected: number
  totalMs: number | null
  finishedAt: string | null
  active: boolean
  origin: string
  derivedFromRunId: number | null
}

export interface Extraction {
  state: 'COMPLETE' | 'PARTIAL' | 'FAILED' | 'PENDING' | 'NOT_ELIGIBLE'
  activeRunId: number | null
  activeRunStatus: string | null
  activeRunRejected: number | null
  lastAttemptStatus: string | null
  lastAttemptAt: string | null
  lastAttemptRunId: number | null
  consecutiveFailures: number
  nextAttemptAt: string | null
  claims: Claim[]
  sentiment: SentimentRow[]
  coinDecisions: CoinDecision[]
  runs: RunSummary[]
}

// The document detail fields are unwrapped next to `extraction` (null if the lookup found nothing).
// GET /api/research/documents/{id}: DocumentDetail is unwrapped, so the id is document.id (no top-level id). `extraction` is
// never JSON null for an existing document (state NOT_ELIGIBLE/PENDING with empty lists); null kept for safety only.
export interface DocumentExtractionResponse {
  document: { id: number }
  extraction: Extraction | null
}

export interface ExtractionStatus {
  provider: string
  modelReachable: boolean
  model: { name: string; digest: string | null; quantization: string | null; runtimeVersion: string | null } | null
  modelMessage: string | null
  promptVersion: string
  schemaVersion: string
  validatorVersion: string
  queue: {
    due: number
    states: Record<string, number>
    runs: number
    rejectedItems: number
    acceptedClaims: number
    runStatuses: Record<string, number>
    stale: { activeRuns: number; byValidator: number; byPromptOrSchema: number; revalidatable: number }
  }
}

export function useExtractionStatus() {
  return useQuery({ queryKey: ['extraction-status'], queryFn: () => apiGet<ExtractionStatus>('/api/research/extraction/status') })
}

// Only fetched when the section is opened.
export function useDocumentExtraction(id: number, enabled: boolean) {
  return useQuery({
    queryKey: ['document-extraction', id],
    queryFn: () => apiGet<DocumentExtractionResponse>(`/api/research/documents/${id}`),
    enabled,
  })
}

/** GET /api/research/runs/{id}: one run in full (typed since A14; camelCase). Nullable fields are null on older or failed runs. */
export interface RunDetail {
  id: number
  documentId: number
  attempt: number
  status: string
  origin: string
  derivedFromRunId: number | null
  model: string | null
  modelDigest: string | null
  quantization: string | null
  runtimeVersion: string | null
  promptVersion: string
  promptSha256: string
  schemaVersion: string
  validatorVersion: string
  inputSha256: string
  chunks: number
  promptTokens: number | null
  outputTokens: number | null
  loadMs: number | null
  promptMs: number | null
  evalMs: number | null
  totalMs: number | null
  startedAt: string
  finishedAt: string | null
  error: string | null
  options: unknown
  chunkResults: unknown
  rawOutput: unknown
  rejectedItems: unknown
  ambiguousDecisions: unknown
  candidates: unknown
}
