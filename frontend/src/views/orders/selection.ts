import type { Row } from '../account/acc'
import { ocSelectionSummary, type OcTabName } from '../order-center/oc'

const format = new Intl.NumberFormat('zh-CN', {
  minimumFractionDigits: 2, maximumFractionDigits: 12, signDisplay: 'exceptZero'
})

export function formatAmount(value: number) {
  return format.format(value)
}

function amount(value: unknown): number | null {
  if (value == null || String(value).trim() === '') return null
  const n = Number(value)
  return Number.isFinite(n) ? n : null
}

// 仅在明确结算币种时累计。币本位反向合约按标的币种结算。
function settlement(row: Row) {
  const [, base, quote] = /^([A-Z0-9]+)-(USDT|USDC|USD)-SWAP$/.exec(String(row.instId).toUpperCase()) ?? []
  return quote === 'USD' ? base : quote
}

export function selectionGroups(name: OcTabName, rows: Row[]) {
  const groups = new Map<string, Row[]>()
  const excluded: string[] = []
  for (const row of rows) {
    const unit = settlement(row)
    const feeUnit = String(row.feeCcy ?? '').trim().toUpperCase()
    const reasons: string[] = []
    if (!unit) reasons.push('结算币种不明')
    if (amount(row.pnl) === null) reasons.push('缺少盈亏')
    if (amount(row.fee) === null) reasons.push('缺少手续费')
    if (feeUnit && feeUnit !== unit) reasons.push('费用币种不同 ' + row.fee + ' ' + feeUnit)
    if (name === 'positions' && amount(row.fundingFee) === null) reasons.push('缺少资金费')
    if (reasons.length) {
      excluded.push(String(row.instId ?? '未知合约') + ' · ' + reasons.join('、'))
      continue
    }
    if (!groups.has(unit)) groups.set(unit, [])
    groups.get(unit)!.push(row)
  }
  const summaries = Array.from(groups, ([unit, items]) => {
    const summary = ocSelectionSummary(name, items)
    const max = Math.max(0, ...summary.days.map(day => Math.abs(day.netPnl)))
    const bars = summary.days.map(day => ({
      ...day,
      height: (max ? Math.max(2, Math.round(Math.abs(day.netPnl) / max * 56)) : 2) + 'px'
    }))
    return { unit, ...summary, bars }
  })
  return { summaries, excluded }
}
