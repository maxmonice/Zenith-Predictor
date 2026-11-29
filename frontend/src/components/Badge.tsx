// Status is never color alone: every badge has an icon and a label.
const tones = {
  warning: 'border-[#fab219]/40 text-[#fab219]',
  neutral: 'border-zinc-700 text-zinc-400',
  good: 'border-[#0ca30c]/40 text-[#0ca30c]',
} as const

const icons = { warning: '!', neutral: '·', good: '✓' } as const

export function Badge({ tone, children, title }: { tone: keyof typeof tones; children: React.ReactNode; title?: string }) {
  return (
    <span title={title} className={`inline-flex items-center gap-1 whitespace-nowrap rounded border px-1.5 py-0.5 text-[11px] leading-none ${tones[tone]}`}>
      <span aria-hidden="true" className="font-bold">
        {icons[tone]}
      </span>
      {children}
    </span>
  )
}
