import type { TableCol } from '../../components/DataTable.vue'
import { esc } from '../../lib/format'
import { ACC_NA, accMoney, accNum, accPct, accPx, accQty, accTime, type Row } from './acc'

export function numeric(value: unknown): number | null {
  if (typeof value !== 'number' && !(typeof value === 'string' && value.trim())) return null
  const n = Number(value)
  return Number.isFinite(n) ? n : null
}

export function assetDistribution(rows: Row[]) {
  const positive = new Map<string, number>()
  const debt: string[] = []
  const zero: string[] = []
  const missing: string[] = []
  for (const row of rows) {
    const ccy = String(row.ccy ?? '').trim().toUpperCase()
    const usd = numeric(row.eqUsd)
    if (!ccy || usd === null) missing.push(ccy || '未知币种')
    else if (usd < 0) debt.push(`${ccy} ${accMoney(usd)} USD`)
    else if (usd === 0) zero.push(ccy)
    else positive.set(ccy, (positive.get(ccy) ?? 0) + usd)
  }
  const total = [...positive.values()].reduce((sum, usd) => sum + usd, 0)
  const parts = [...positive].map(([ccy, usd]) => ({ ccy, usd, ratio: usd / total }))
    .sort((a, b) => b.usd - a.usd)
  return { total, parts, debt, zero, missing }
}

export function direction(row: Row) {
  if (row.posSide === 'long') return '多仓'
  if (row.posSide === 'short') return '空仓'
  const pos = numeric(row.pos)
  if (row.posSide !== 'net' || pos === null) return ACC_NA
  return pos > 0 ? '净多' : pos < 0 ? '净空' : '净持仓为零'
}

// 持仓接口没有单列结算币。只推断标准币本位和稳定币本位永续合约。
function settlement(row: Row) {
  const match = /^([A-Z0-9]+)-(USD|USDT|USDC)-SWAP$/.exec(String(row.instId))
  if (!match) return '单位待核实'
  return match[2] === 'USD' ? match[1] : match[2]
}

const pnlNumber = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 12 })
function positionPnl(row: Row) {
  const amount = numeric(row.upl)
  if (amount === null) return ACC_NA
  const tone = amount > 0 ? 'val-pos' : amount < 0 ? 'val-neg' : ''
  const signed = (amount > 0 ? '+' : '') + pnlNumber.format(amount)
  return `<span class="${tone}">${signed} ${settlement(row)}</span>`
}

export const positionCols: TableCol[] = [
  { title: '永续合约', render: (r: Row) => esc(r.instId || ACC_NA) },
  { title: '方向', render: direction },
  { title: '持仓（张）', num: true, render: (r: Row) => esc(accQty(r.pos)) },
  { title: '名义价值', num: true, render: (r: Row) => numeric(r.notionalUsd) === null ? ACC_NA : accMoney(r.notionalUsd) + ' USD' },
  { title: '浮动盈亏', num: true, render: positionPnl },
  { title: '浮盈亏率', num: true, render: (r: Row) => esc(accPct(r.uplRatio, true)) },
  { title: '开仓均价', num: true, render: (r: Row) => esc(accPx(r.avgPx)) },
  { title: '标记价', num: true, render: (r: Row) => esc(accPx(r.markPx)) },
  { title: '杠杆倍数', num: true, render: (r: Row) => esc(accNum(r.lever)) },
  { title: '预估强平价', num: true, render: (r: Row) => esc(accPx(r.liqPx)) },
  { title: '保证金', num: true, render: (r: Row) => numeric(r.margin) === null ? ACC_NA : esc(accQty(r.margin)) + ' ' + settlement(r) },
  { title: '保证金模式', render: (r: Row) => esc(r.mgnMode || ACC_NA) },
  { title: '自动减仓等级', num: true, render: (r: Row) => esc(r.adl ?? ACC_NA) },
  { title: '更新时间', render: (r: Row) => esc(accTime(r.uTime)) }
]


export function sortedRows(rows: Row[], sort: string) {
  const [field, order] = sort.split('-')
  return [...rows].sort((a, b) => {
    if (field === 'ccy' || field === 'instId') return String(a[field] ?? '').localeCompare(String(b[field] ?? ''))
    const left = numeric(a[field])
    const right = numeric(b[field])
    if (left === null || right === null) return Number(left === null) - Number(right === null)
    return order === 'asc' ? left - right : right - left
  })
}
