import { useState } from 'react'
import { useDocumentExtraction, useExtractionStatus } from '../api/extraction'
import { ExtractionView } from './ExtractionView'

// Lazy: nothing is fetched until opened. All text is rendered as React text nodes (escaped).
export function ExtractionSection({ documentId }: { documentId: number }) {
  const [open, setOpen] = useState(false)
  return (
    <details className="mt-2 text-xs" onToggle={(e) => setOpen(e.currentTarget.open)}>
      <summary className="inline-block min-h-11 cursor-pointer py-2 text-zinc-400 hover:text-zinc-200">AI extraction</summary>
      {open && <ExtractionBody documentId={documentId} />}
    </details>
  )
}

function ExtractionBody({ documentId }: { documentId: number }) {
  const doc = useDocumentExtraction(documentId, true)
  const status = useExtractionStatus()
  if (doc.isError) return <p role="alert" className="mt-2 text-red-400">Extraction could not be loaded.</p>
  if (doc.isPending) return <p className="mt-2 text-zinc-400">Loading…</p>
  return <ExtractionView extraction={doc.data.extraction} status={status.data} />
}
