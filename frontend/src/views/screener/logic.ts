/* 选币筛选页的纯逻辑：类型、原因码中文、因子拆解、TTL 文案（vitest 直接测，不碰 DOM） */
import { badge, fmtNum, isNil } from '../../lib/format'
import type { RealBotRow } from './realOrder'

export interface ScreenRow {
  instId: string
  score: number | null
  rank: number | null
  passed: boolean
  rejectCode: string | null
  components: any
}

export function groupScreenRows(rows: ScreenRow[]) {
  const byId = new Map<string, ScreenRow & { reasons: string[] }>()
  for (const row of rows) {
    if (!row.instId) continue
    const item = byId.get(row.instId) ?? { ...row, reasons: [] as string[] }
    if (!row.passed) {
      const code = row.rejectCode?.trim() || '未说明'
      if (!item.reasons.includes(code)) item.reasons.push(code)
    }
    byId.set(row.instId, item)
  }
  const contracts = [...byId.values()]
  const counts = new Map<string, number>()
  for (const row of contracts) {
    for (const code of row.reasons) counts.set(code, (counts.get(code) ?? 0) + 1)
  }
  return { contracts, reasons: [...counts].sort((a, b) => b[1] - a[1]) }
}

export interface SnapshotMeta {
  id: number
  runId: string
  createdAtMs: number
  universeSize: number
  passedCount: number
  rejectedCount: number
  weights: any
  params: any
}

export interface SignalRow {
  id: number
  snapshotId: number | null
  instId: string
  side: string
  rule: string
  score: number | null
  rank: number | null
  priceAtSignal: number | null
  signalTsMs: number
  ttlMs: number
  status: string
  rejectReason: string | null
  shadowPositionId: number | null
  realBot?: RealBotRow | null
}

export const SCREENER_POLL_MS = 10000
export const SCREENER_SIGNAL_LIMIT = 50

/* 后端 ScreenerDefaults 的原因码 → 中文（顺序与过滤链一致） */
const REJECT_LABELS: Record<string, string> = {
  NOT_USDT_SWAP: '不是 USDT 永续',
  NOT_TRADABLE: '最小开仓快照不可交易',
  TOO_YOUNG: '上市不足 180 天',
  LEVER_TOO_LOW: '最大杠杆过低',
  NO_PROFILE: '没有币种画像',
  PROFILE_STALE: '画像过期',
  PROFILE_INSUFFICIENT: '画像样本不足',
  DATA_INSUFFICIENT: '30d 1H K 线覆盖不足',
  TOO_ILLIQUID: '流动性分层太差',
  SPREAD_TOO_WIDE: '中位点差过宽',
  BOOK_TOO_THIN: '盘口深度不足'
}

export function labelOfReject(code: unknown): string {
  if (isNil(code) || code === '') return '-'
  const key = String(code)
  return REJECT_LABELS[key] || key
}

/* 状态徽章：PENDING 待采纳 / TAKEN 已采纳 / EXPIRED 过期 / REJECTED 被拒 */
export const SIGNAL_LABELS: Record<string, string> = {
  PENDING: '待采纳',
  TAKEN: '已采纳',
  EXPIRED: '已过期',
  REJECTED: '已拒绝'
}

export function signalBadge(status: unknown): string {
  const s = isNil(status) || status === '' ? 'UNKNOWN' : String(status).toUpperCase()
  const label = SIGNAL_LABELS[s] || s
  return '<span class="badge" data-status="' + s + '">' + label + '</span>'
}

export function passedBadge(passed: unknown): string {
  return badge(passed ? '通过' : '落选')
}

export interface FactorRow {
  key: string
  label: string
  raw: string
  pctl: string
  weight: string
  contribution: string
  missing: boolean
}

const FACTOR_LABELS: Record<string, string> = {
  turnover: '24h 成交额',
  spread: '中位点差 bps',
  exitImpact: '退出冲击 bps',
  sigma: '1h 波动率 %',
  bounce: '30d 最大反向弹幅 %'
}

/* 把 components 里的五个因子摊成表格行；缺数据（null:true / 无 raw）标 missing */
export function factorRows(components: any): FactorRow[] {
  const src = components && typeof components === 'object' ? components : {}
  return Object.keys(FACTOR_LABELS).map((key) => {
    const f = src[key]
    const missing = !f || f.null === true || isNil(f.raw)
    return {
      key,
      label: FACTOR_LABELS[key],
      raw: missing ? '-' : fmtNum(f.raw),
      pctl: f && !isNil(f.pctl) ? fmtNum(f.pctl) : '-',
      weight: f && !isNil(f.weight) ? fmtNum(f.weight) : '-',
      contribution: f && !isNil(f.contribution) ? fmtNum(f.contribution) : '-',
      missing
    }
  })
}

export function rawScoreText(components: any): string {
  const src = components && typeof components === 'object' ? components : {}
  return 'raw ' + (isNil(src.rawScore) ? '-' : fmtNum(src.rawScore)) + ' → 归一 ' +
    (isNil(src.normalizedScore) ? '-' : fmtNum(src.normalizedScore))
}

/* PENDING 且未过期才允许采纳；过期判定与后端 expireOverdue 同一条式 */
export function ttlLeftMs(sig: SignalRow, nowMs: number): number {
  return Number(sig.signalTsMs) + Number(sig.ttlMs) - nowMs
}

export function ttlText(sig: SignalRow, nowMs: number): string {
  if (String(sig.status) !== 'PENDING') return '-'
  const left = ttlLeftMs(sig, nowMs)
  if (left <= 0) return '已过期'
  const minutes = Math.floor(left / 60000)
  const seconds = Math.floor((left % 60000) / 1000)
  return '剩 ' + (minutes > 0 ? minutes + 'm ' : '') + seconds + 's'
}

export function takeEnabled(sig: SignalRow, nowMs: number): boolean {
  return String(sig.status) === 'PENDING' && ttlLeftMs(sig, nowMs) > 0
}

/* 快照 meta 的权重 → 一行文案 */
export function weightsText(weights: any): string {
  if (!weights || typeof weights !== 'object') return '-'
  const keys = ['turnover', 'spread', 'exitImpact', 'sigma', 'bounce']
  return keys.map((k) => k + '=' + fmtNum(weights[k])).join(' · ')
}

export function runSummary(meta: SnapshotMeta | null): string {
  if (!meta) return '还没有快照'
  return '池 ' + meta.universeSize + ' · 通过 ' + meta.passedCount + ' · 落选 ' + meta.rejectedCount
}
