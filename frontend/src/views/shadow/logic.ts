import { esc, fmtInt, fmtMoney, fmtNum, fmtPct, fmtShortTime, fmtTime, isNil } from '../../lib/format'

export interface Col {
  title: string
  key?: string
  num?: boolean
  render?: (row: any) => string
}

/* 兼容旧导出：新页面使用服务端分页，不再依赖这些上限 */
export const SHADOW_POS_LIMIT = 100
export const SHADOW_ORDER_LIMIT = 50
export const SHADOW_PF_LIMIT = 200
export const SHADOW_PF_SHOW = 20
export const SHADOW_POLL_MS = 5000

export const SHADOW_TRADES_LIMIT = 20
export const SHADOW_EXEC_LIMIT = 50
export const SHADOW_CASH_LIMIT = 50
export const SHADOW_CURVE_LIMIT = 300
export const SHADOW_SNAPSHOT_SHOW = 10

const COLOR_AXIS = '#94a3b8'
const COLOR_GRID = 'rgba(148,163,184,0.22)'
const CHART_FONT = '11px sans-serif'

export type PnlTone = 'val-pos' | 'val-neg' | ''

export function pnlTone(v: unknown): PnlTone {
  if (isNil(v)) return ''
  const n = Number(v)
  if (!isFinite(n) || n === 0) return ''
  return n > 0 ? 'val-pos' : 'val-neg'
}

export function pnlUsd(v: unknown): string {
  if (isNil(v)) return '-'
  const n = Number(v)
  if (!isFinite(n)) return '-'
  return (n > 0 ? '+' : '') + fmtMoney(n) + ' USD'
}

export function signedMoney(v: unknown): string {
  if (isNil(v)) return '<span class="muted">-</span>'
  const n = Number(v)
  if (!isFinite(n)) return '<span class="muted">-</span>'
  const tone = pnlTone(n)
  const text = (n > 0 ? '+' : '') + fmtMoney(n)
  return '<span class="mono ' + (tone || '') + '">' + esc(text) + '</span>'
}

export function timeText(v: unknown): string {
  if (isNil(v)) return '-'
  if (typeof v === 'number') return fmtTime(v)
  const s = String(v)
  if (/^\d+$/.test(s)) return fmtTime(Number(s))
  const ms = Date.parse(s)
  if (!isFinite(ms)) return s
  return fmtTime(ms)
}

export function prettyJson(v: unknown): string {
  if (isNil(v)) return '-'
  if (typeof v === 'string') {
    try {
      return JSON.stringify(JSON.parse(v), null, 2)
    } catch {
      return v
    }
  }
  try {
    return JSON.stringify(v, null, 2)
  } catch {
    return String(v)
  }
}

export function metricFold(v: unknown): string {
  if (isNil(v) || v === '') return '<span class="muted">-</span>'
  let pretty: string
  try {
    pretty = JSON.stringify(typeof v === 'string' ? JSON.parse(v) : v, null, 2)
  } catch {
    pretty = String(v)
  }
  return '<details class="metric-fold"><summary>指标</summary><pre>' + esc(pretty) + '</pre></details>'
}

export function collectErrors(errors: unknown[]): string {
  return (Array.isArray(errors) ? errors : [])
    .map(e => (e instanceof Error ? e.message : typeof e === 'string' ? e : ''))
    .filter(Boolean)
    .join('；')
}

export function levelBadge(level: unknown): string {
  const v = String(level ?? '').toUpperCase()
  if (!v) return '<span class="badge">-</span>'
  const cls = v === 'OK' || v === 'PASS' || v === 'INFO' ? 'badge badge-ok' : v === 'WARN' ? 'badge badge-warn' : v === 'FAIL' || v === 'ERROR' ? 'badge badge-danger' : 'badge'
  const text = v === 'OK' ? '正常' : v === 'WARN' ? '警告' : v === 'FAIL' ? '异常' : v === 'INFO' ? '信息' : v
  return '<span class="' + cls + '">' + esc(text) + '</span>'
}

function badge(text: unknown, tone = ''): string {
  if (isNil(text)) return '<span class="muted">-</span>'
  return '<span class="badge ' + tone + '">' + esc(text) + '</span>'
}

export function sideLabel(side: unknown): string {
  const s = String(side ?? '').toLowerCase()
  if (s === 'long' || s === 'buy') return s === 'long' ? '做多' : '买入'
  if (s === 'short' || s === 'sell') return s === 'short' ? '做空' : '卖出'
  return s ? String(side) : '-'
}

export function sideCell(side: unknown): string {
  const s = String(side ?? '').toLowerCase()
  const cls = s === 'long' || s === 'buy' ? 'val-pos' : s === 'short' || s === 'sell' ? 'val-neg' : ''
  return '<span class="mono ' + cls + '">' + esc(sideLabel(side)) + '</span>'
}

const ACTION_LABELS: Record<string, string> = {
  OPEN: '开仓',
  ADD: '加仓',
  CLOSE: '平仓',
  COPY_OPEN: '复制开仓',
  LAYER: '逆势加仓',
  TP: '止盈',
  SL: '止损',
  LIQUIDATION: '强制平仓',
  TIMEOUT: '超时平仓',
  MANUAL_CLOSE: '手动平仓',
  CLOSE_ALL: '全部平仓',
  RESET: '重置账本',
  LEGACY: '历史回填',
  LEGACY_DUPLICATE: '历史重复清理'
}

export function actionLabel(v: unknown): string {
  if (isNil(v) || v === '') return '-'
  const key = String(v).toUpperCase()
  return ACTION_LABELS[key] || String(v)
}

export function reasonLabel(v: unknown): string {
  return actionLabel(v)
}

export function statusLabel(v: unknown): string {
  if (isNil(v) || v === '') return '-'
  const key = String(v).toUpperCase()
  const map: Record<string, string> = {
    OPEN: '持仓中',
    CLOSED: '已平仓',
    FILLED: '已成交',
    CANCELED: '已撤单',
    CANCELLED: '已撤单',
    REJECTED: '已拒绝',
    PARTIAL: '部分成交'
  }
  return map[key] || String(v)
}

function statusBadge(v: unknown): string {
  if (isNil(v) || v === '') return '<span class="muted">-</span>'
  const key = String(v).toUpperCase()
  const tone = key === 'OPEN' || key === 'FILLED' ? 'badge-ok' : key === 'CLOSED' ? '' : key === 'REJECTED' || key === 'CANCELED' || key === 'CANCELLED' ? 'badge-warn' : ''
  return badge(statusLabel(v), tone)
}

export function entryTypeLabel(v: unknown): string {
  if (isNil(v) || v === '') return '-'
  const map: Record<string, string> = {
    INITIAL: '初始资金',
    MARGIN_LOCK: '锁定保证金',
    MARGIN_RELEASE: '释放保证金',
    FEE: '手续费',
    FUNDING: '资金费',
    REALIZED_PNL: '已实现盈亏'
  }
  return map[String(v).toUpperCase()] || String(v)
}

export function ownerLabel(v: unknown): string {
  if (isNil(v) || v === '') return '手动复制'
  const s = String(v)
  if (s === 'manual') return '手动复制'
  if (s.startsWith('strategy:')) return '策略 #' + s.slice('strategy:'.length)
  return s
}

export function fmtRatioPct(v: unknown): string {
  if (isNil(v)) return '—'
  const n = Number(v)
  if (!isFinite(n)) return '—'
  return (n * 100).toFixed(1) + '%'
}

export function shadowOverviewCards(o: any): Array<{ label: string; value: string; hint: string; tone?: string }> {
  const s = o || {}
  const eqTone = pnlTone(s.totalPnlUsd) === 'val-pos' ? 'good' : pnlTone(s.totalPnlUsd) === 'val-neg' ? 'bad' : ''
  const uTone = pnlTone(s.unrealizedPnlUsd) === 'val-pos' ? 'good' : pnlTone(s.unrealizedPnlUsd) === 'val-neg' ? 'bad' : ''
  const rTone = pnlTone(s.realizedPnlUsd) === 'val-pos' ? 'good' : pnlTone(s.realizedPnlUsd) === 'val-neg' ? 'bad' : ''
  const fee = Number(s.feesUsd || 0) + Number(s.fundingUsd || 0)
  return [
    { label: '账户权益', value: isNil(s.equityUsd) ? '—' : fmtMoney(s.equityUsd) + ' USD', hint: '初始 ' + fmtMoney(s.initialCapitalUsd ?? 0) + ' · 累计 ' + pnlUsd(s.totalPnlUsd), tone: eqTone },
    { label: '可用资金', value: isNil(s.availableUsd) ? '—' : fmtMoney(s.availableUsd) + ' USD', hint: '已用保证金 ' + fmtMoney(s.marginUsedUsd ?? 0) + ' · 占用率 ' + fmtRatioPct(s.marginRatio), tone: Number(s.availableUsd) < 0 ? 'bad' : '' },
    { label: '浮动盈亏', value: pnlUsd(s.unrealizedPnlUsd), hint: '含未扣完的开仓费 ' + fmtMoney(s.openEntryFeeUsd ?? 0), tone: uTone },
    { label: '累计已实现', value: pnlUsd(s.realizedPnlUsd), hint: '已平仓 ' + fmtInt(s.closedPositions ?? 0) + ' 笔 · 已扣费用', tone: rTone },
    { label: '费用合计', value: fmtMoney(fee) + ' USD', hint: '手续费 ' + fmtMoney(s.feesUsd ?? 0) + ' · 资金费 ' + fmtMoney(s.fundingUsd ?? 0), tone: fee > 0 ? 'warn' : '' },
    { label: '名义敞口', value: isNil(s.grossNotionalUsd) ? '—' : fmtMoney(s.grossNotionalUsd) + ' USD', hint: '净敞口 ' + fmtMoney(s.netNotionalUsd ?? 0) + ' · 持仓 ' + fmtInt(s.openPositions ?? 0) + ' 笔' }
  ]
}

/* 旧版纯函数导出保留，避免其他页面或测试引用时断裂 */
export interface StatCard {
  label: string
  value: string
  sub: string
  time: boolean
  tone?: PnlTone
}

export function shadowStatsCards(st: any): StatCard[] {
  const s = st || {}
  const dur = isNil(s.lastTickDurationMs) ? '-' : fmtInt(s.lastTickDurationMs) + ' ms'
  return [
    { label: '策略数', value: fmtInt(s.strategies), sub: '参与影子引擎', time: false },
    { label: '影子持仓', value: fmtInt(s.openPositions), sub: 'OPEN 状态', time: false },
    { label: '总盈亏', value: pnlUsd(s.totalPnlUsd), sub: '已实现 + 未实现（账本累计）', time: false, tone: pnlTone(s.totalPnlUsd) },
    { label: '已实现盈亏', value: pnlUsd(s.realizedPnlUsd), sub: isNil(s.closedPositions) ? '账本累计' : '已平仓 ' + fmtInt(s.closedPositions) + ' 笔 · 账本累计', time: false, tone: pnlTone(s.realizedPnlUsd) },
    { label: '最近 tick', value: fmtTime(s.lastTickAtMs), sub: '耗时 ' + dur, time: true },
    { label: '最近体检', value: fmtTime(s.lastHealthCheckAtMs), sub: isNil(s.lastHealthSummary) ? '尚未体检' : String(s.lastHealthSummary), time: true }
  ]
}

export function shadowStatusKv(st: any): Array<[string, string]> {
  const s = st || {}
  return [
    ['策略数', fmtInt(s.strategies)],
    ['影子持仓数 openPositions', fmtInt(s.openPositions)],
    ['最近 tick 时间', fmtTime(s.lastTickAtMs)],
    ['最近 tick 耗时', isNil(s.lastTickDurationMs) ? '-' : fmtInt(s.lastTickDurationMs) + ' ms'],
    ['最近体检时间', fmtTime(s.lastHealthCheckAtMs)],
    ['最近体检摘要', isNil(s.lastHealthSummary) ? '-' : String(s.lastHealthSummary)]
  ]
}

export function statusPortfolio(st: any): any {
  const s = st || {}
  const pf = s.latestPortfolio || s.portfolio
  return pf && typeof pf === 'object' ? pf : null
}

export function shadowPortfolioKv(pf: any): Array<[string, string]> {
  const p = pf || {}
  return [
    ['最新组合 equity', fmtMoney(p.equityUsd) + ' USD'],
    ['available', fmtMoney(p.availableUsd) + ' USD'],
    ['持仓数', fmtInt(p.positionCount)],
    ['gross 名义', fmtMoney(p.grossNotionalUsd) + ' USD'],
    ['net 名义', fmtMoney(p.netNotionalUsd) + ' USD'],
    ['未实现盈亏', fmtMoney(p.unrealizedPnlUsd) + ' USD'],
    ['快照时间', timeText(p.tsMs || p.createdAt)]
  ]
}

export function shadowPosInfo(n: number): string {
  return n ? '已加载 ' + n + ' 条 OPEN 持仓' : '暂无数据'
}

export function shadowOrderInfo(n: number): string {
  return n ? '已加载 ' + n + ' 条' : '暂无数据'
}

export function shadowPfMeta(rows: any[]): string {
  const list = Array.isArray(rows) ? rows : []
  const latest = list.length ? list[0] : null
  if (!latest) return '暂无组合快照'
  return '已加载 ' + list.length + ' 条 · 最新权益 ' + fmtMoney(latest.equityUsd) + ' / 可用 ' + fmtMoney(latest.availableUsd)
}

export function shadowHealthMeta(n: number): string {
  return n ? '最近一轮体检 · ' + n + ' 条' : '暂无体检结果'
}

/* ---- 表格列（中文表头） ---- */

export function shadowPositionCols(): Col[] {
  return [
    { title: '交易号', render: (r: any) => '<span class="mono">#' + esc(r.id) + '</span>' },
    { title: '合约', render: (r: any) => '<span class="mono">' + esc(r.instId) + '</span>' },
    { title: '方向', render: (r: any) => sideCell(r.side) },
    { title: '来源', render: (r: any) => esc(ownerLabel(r.ownerKey || (r.strategyId ? 'strategy:' + r.strategyId : 'manual'))) },
    { title: '开仓均价', num: true, render: (r: any) => esc(fmtNum(r.entryPx)) },
    { title: '标记价', num: true, render: (r: any) => esc(fmtNum(r.markPx)) },
    { title: '张数', num: true, render: (r: any) => esc(fmtNum(r.sz)) },
    { title: '名义 USD', num: true, render: (r: any) => esc(fmtMoney(r.notionalUsd)) },
    { title: '保证金 USD', num: true, render: (r: any) => esc(fmtMoney(r.marginUsd)) },
    { title: '浮动盈亏 USD', num: true, render: (r: any) => signedMoney(r.unrealizedPnl) },
    { title: '杠杆/强平', num: true, render: (r: any) => esc((isNil(r.leverage) ? '-' : fmtNum(r.leverage) + 'x') + ' / ' + fmtNum(r.liqPx)) },
    { title: '加仓层数', num: true, render: (r: any) => esc(fmtInt(r.layersCount ?? 1)) },
    { title: '开仓时间', render: (r: any) => '<span class="mono">' + esc(timeText(r.openedAt)) + '</span>' },
    { title: '操作', render: (r: any) => '<button class="btn btn-xs btn-danger" type="button" data-shadow-close="' + esc(r.id) + '">平仓</button>' }
  ]
}

export function shadowTradeCols(): Col[] {
  return [
    { title: '交易号', render: (r: any) => '<span class="mono">#' + esc(r.id) + '</span>' },
    { title: '合约', render: (r: any) => '<span class="mono">' + esc(r.instId) + '</span>' },
    { title: '方向', render: (r: any) => sideCell(r.side) },
    { title: '来源', render: (r: any) => esc(ownerLabel(r.ownerKey || (r.strategyId ? 'strategy:' + r.strategyId : 'manual'))) },
    { title: '状态', render: (r: any) => statusBadge(r.status) },
    { title: '开仓均价', num: true, render: (r: any) => esc(fmtNum(r.entryPx)) },
    { title: '平仓价', num: true, render: (r: any) => esc(fmtNum(r.exitPx)) },
    { title: '张数', num: true, render: (r: any) => esc(fmtNum(r.sz)) },
    { title: '名义 USD', num: true, render: (r: any) => esc(fmtMoney(r.notionalUsd)) },
    { title: '保证金 USD', num: true, render: (r: any) => esc(fmtMoney(r.marginUsd)) },
    { title: '已实现盈亏 USD', num: true, render: (r: any) => signedMoney(r.realizedPnlUsd) },
    { title: '手续费 USD', num: true, render: (r: any) => esc(fmtMoney(r.feeUsd)) },
    { title: '资金费 USD', num: true, render: (r: any) => esc(fmtMoney(r.fundingUsd)) },
    { title: '开仓时间', render: (r: any) => '<span class="mono">' + esc(timeText(r.openedAt)) + '</span>' },
    { title: '平仓时间', render: (r: any) => '<span class="mono">' + esc(timeText(r.closedAt)) + '</span>' },
    { title: '平仓原因', render: (r: any) => esc(reasonLabel(r.closeReason)) }
  ]
}

export function shadowExecutionCols(): Col[] {
  return [
    { title: '订单号', render: (r: any) => '<span class="mono">#' + esc(r.id) + '</span>' },
    { title: '交易号', render: (r: any) => '<span class="mono">' + (isNil(r.tradeId) ? '-' : '#' + esc(r.tradeId)) + '</span>' },
    { title: '时间', render: (r: any) => '<span class="mono">' + esc(timeText(r.decidedAt || r.signalTsMs)) + '</span>' },
    { title: '合约', render: (r: any) => '<span class="mono">' + esc(r.instId) + '</span>' },
    { title: '动作', render: (r: any) => '<span class="badge">' + esc(actionLabel(r.action || r.reason)) + '</span>' },
    { title: '方向', render: (r: any) => sideCell(r.side) },
    { title: '成交价', num: true, render: (r: any) => esc(fmtNum(r.px)) },
    { title: '张数', num: true, render: (r: any) => esc(fmtNum(r.sz)) },
    { title: '名义 USD', num: true, render: (r: any) => esc(fmtMoney(r.notionalUsd)) },
    { title: '手续费 USD', num: true, render: (r: any) => esc(fmtMoney(r.feeUsd)) },
    { title: '资金费 USD', num: true, render: (r: any) => esc(fmtMoney(r.fundingUsd)) },
    { title: '毛盈亏 USD', num: true, render: (r: any) => signedMoney(r.grossPnlUsd) },
    { title: '净盈亏 USD', num: true, render: (r: any) => signedMoney(r.realizedPnlUsd) },
    { title: '状态', render: (r: any) => statusBadge(r.status) },
    { title: '触发原因', render: (r: any) => esc(reasonLabel(r.reason)) }
  ]
}

export function shadowCashCols(): Col[] {
  return [
    { title: '流水号', render: (r: any) => '<span class="mono">#' + esc(r.id) + '</span>' },
    { title: '时间', render: (r: any) => '<span class="mono">' + esc(timeText(r.tsMs || r.createdAt)) + '</span>' },
    { title: '类型', render: (r: any) => '<span class="badge">' + esc(entryTypeLabel(r.entryType)) + '</span>' },
    { title: '金额 USD', num: true, render: (r: any) => signedMoney(r.amountUsd) },
    { title: '变动后余额 USD', num: true, render: (r: any) => esc(fmtMoney(r.balanceAfterUsd)) },
    { title: '交易号', render: (r: any) => '<span class="mono">' + (isNil(r.tradeId) ? '-' : '#' + esc(r.tradeId)) + '</span>' },
    { title: '订单号', render: (r: any) => '<span class="mono">' + (isNil(r.orderId) ? '-' : '#' + esc(r.orderId)) + '</span>' },
    { title: '备注', render: (r: any) => esc(isNil(r.note) ? '-' : r.note) }
  ]
}

export function shadowPortfolioCols(): Col[] {
  return [
    { title: '时间', render: (r: any) => '<span class="mono">' + esc(timeText(r.tsMs)) + '</span>' },
    { title: '权益 USD', num: true, render: (r: any) => esc(fmtMoney(r.equityUsd)) },
    { title: '可用资金 USD', num: true, render: (r: any) => esc(fmtMoney(r.availableUsd)) },
    { title: '现金 USD', num: true, render: (r: any) => esc(fmtMoney(r.cashUsd)) },
    { title: '保证金 USD', num: true, render: (r: any) => esc(fmtMoney(r.marginUsedUsd)) },
    { title: '浮动盈亏 USD', num: true, render: (r: any) => signedMoney(r.unrealizedPnlUsd) },
    { title: '已实现 USD', num: true, render: (r: any) => signedMoney(r.realizedPnlUsd) },
    { title: '费用 USD', num: true, render: (r: any) => esc(fmtMoney(r.feesUsd)) },
    { title: '名义敞口 USD', num: true, render: (r: any) => esc(fmtMoney(r.grossNotionalUsd)) },
    { title: '持仓数', num: true, render: (r: any) => esc(fmtInt(r.positionCount)) }
  ]
}

/* 旧导出保留：订单列已升级为执行明细中文列 */
export function shadowOrderCols(): Col[] {
  return shadowExecutionCols()
}

export function shadowHealthCols(): Col[] {
  return [
    { title: '规则', render: (r: any) => '<span class="mono">' + esc(r.rule) + '</span>' },
    { title: '级别', render: (r: any) => levelBadge(r.level) },
    { title: '范围', render: (r: any) => '<span class="mono">' + esc(r.scope) + '</span>' },
    { title: '合约', render: (r: any) => '<span class="mono">' + esc(isNil(r.instId) ? '-' : r.instId) + '</span>' },
    { title: '说明', render: (r: any) => esc(isNil(r.message) ? '-' : r.message) },
    { title: '指标', render: (r: any) => metricFold(r.metric) }
  ]
}

/* ---- 组合曲线 ---- */

/* 兼容旧调用：把倒序快照转正序；新接口已按时间正序返回 */
export function equityPoints(rows: any[]): any[] {
  const all = Array.isArray(rows) ? rows : []
  return all.slice(0, SHADOW_PF_LIMIT).slice().reverse()
}

export function equityExtent(pts: any[]): { min: number; max: number } | null {
  let min = Infinity
  let max = -Infinity
  for (let i = 0; i < pts.length; i++) {
    const v = Number(pts[i].equityUsd)
    if (isFinite(v)) {
      if (v < min) min = v
      if (v > max) max = v
    }
  }
  if (!isFinite(min) || !isFinite(max)) return null
  if (max - min < 1e-9) {
    const pad = Math.max(0.5, Math.abs(max) * 0.002)
    min -= pad
    max += pad
  }
  return { min, max }
}

/* SVG 折线路径：视图坐标 0..width / 0..height */
export function buildEquityPath(pts: any[], width: number, height: number, initial?: number | null): { line: string; area: string; extent: { min: number; max: number }; coords: Array<{ x: number; y: number; row: any }> } | null {
  const valid = (Array.isArray(pts) ? pts : []).filter(p => p && isFinite(Number(p.equityUsd)))
  if (!valid.length) return null
  const ext = equityExtent(valid)
  if (!ext) return null
  let min = ext.min
  let max = ext.max
  if (initial !== null && initial !== undefined && isFinite(Number(initial))) {
    const iv = Number(initial)
    if (iv < min) min = iv
    if (iv > max) max = iv
  }
  const span = max - min || 1
  const padX = 8
  const padY = 12
  const plotW = Math.max(1, width - padX * 2)
  const plotH = Math.max(1, height - padY * 2)
  const xOf = (i: number) => valid.length <= 1 ? width / 2 : padX + (i / (valid.length - 1)) * plotW
  const yOf = (v: number) => padY + plotH - ((v - min) / span) * plotH
  const coords = valid.map((row, i) => ({ x: xOf(i), y: yOf(Number(row.equityUsd)), row }))
  const line = coords.map((c, i) => (i === 0 ? 'M' : 'L') + c.x.toFixed(2) + ' ' + c.y.toFixed(2)).join(' ')
  const area = line + ' L' + coords[coords.length - 1].x.toFixed(2) + ' ' + (height - padY).toFixed(2) + ' L' + coords[0].x.toFixed(2) + ' ' + (height - padY).toFixed(2) + ' Z'
  return { line, area, extent: { min, max }, coords }
}

/* 旧 canvas 绘制保留给兼容调用；新页面用 SVG 以支持原生 tooltip */
export function drawEquityChart(canvas: HTMLCanvasElement | null, rows: any[]): void {
  if (!canvas) return
  const wrap = canvas.parentNode as HTMLElement | null
  const w = Math.max(320, (wrap && wrap.clientWidth) || 600)
  const h = Math.max(180, (wrap && wrap.clientHeight) || 240)
  const dpr = window.devicePixelRatio || 1
  canvas.width = Math.round(w * dpr)
  canvas.height = Math.round(h * dpr)
  canvas.style.width = w + 'px'
  canvas.style.height = h + 'px'
  let ctx: CanvasRenderingContext2D | null = null
  try {
    ctx = canvas.getContext('2d')
  } catch {
    ctx = null
  }
  if (!ctx) return
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
  ctx.clearRect(0, 0, w, h)
  const pts = equityPoints(rows)
  if (!pts.length) {
    ctx.fillStyle = COLOR_AXIS
    ctx.font = '12px sans-serif'
    ctx.textAlign = 'center'
    ctx.textBaseline = 'middle'
    ctx.fillText('暂无组合快照', w / 2, h / 2)
    return
  }
  const padL = 74
  const padR = 16
  const padT = 14
  const padB = 26
  const plotW = Math.max(20, w - padL - padR)
  const plotH = Math.max(20, h - padT - padB)
  const extent = equityExtent(pts)
  if (!extent) {
    ctx.fillStyle = COLOR_AXIS
    ctx.font = '12px sans-serif'
    ctx.textAlign = 'center'
    ctx.textBaseline = 'middle'
    ctx.fillText('equity 字段不可解析', w / 2, h / 2)
    return
  }
  const min = extent.min
  const max = extent.max
  const yOf = (v: number): number => padT + plotH - ((v - min) / (max - min)) * plotH
  const xOf = (i: number): number => pts.length <= 1 ? padL + plotW / 2 : padL + (i / (pts.length - 1)) * plotW
  ctx.font = CHART_FONT
  ctx.lineWidth = 1
  for (let i = 0; i <= 4; i++) {
    const v = min + (max - min) * (i / 4)
    const y = yOf(v)
    ctx.strokeStyle = COLOR_GRID
    ctx.beginPath()
    ctx.moveTo(padL, y)
    ctx.lineTo(padL + plotW, y)
    ctx.stroke()
    ctx.fillStyle = COLOR_AXIS
    ctx.textAlign = 'right'
    ctx.textBaseline = 'middle'
    ctx.fillText(fmtMoney(v), padL - 8, y)
  }
  const marks = [0, Math.floor((pts.length - 1) / 2), pts.length - 1]
  ctx.textAlign = 'center'
  ctx.textBaseline = 'top'
  for (let i = 0; i < marks.length; i++) {
    const idx = marks[i]
    if (idx < 0) continue
    const x = xOf(idx)
    ctx.strokeStyle = COLOR_GRID
    ctx.beginPath()
    ctx.moveTo(x, padT)
    ctx.lineTo(x, padT + plotH)
    ctx.stroke()
    ctx.fillStyle = COLOR_AXIS
    ctx.fillText(fmtShortTime(Number(pts[idx].tsMs)), x, padT + plotH + 6)
  }
  ctx.strokeStyle = '#2f6fed'
  ctx.lineWidth = 1.6
  ctx.beginPath()
  let started = false
  for (let i = 0; i < pts.length; i++) {
    const v = Number(pts[i].equityUsd)
    if (!isFinite(v)) continue
    const x = xOf(i)
    const y = yOf(v)
    if (!started) {
      ctx.moveTo(x, y)
      started = true
    } else {
      ctx.lineTo(x, y)
    }
  }
  ctx.stroke()
  const lastV = Number(pts[pts.length - 1].equityUsd)
  if (isFinite(lastV)) {
    ctx.fillStyle = '#2f6fed'
    ctx.beginPath()
    ctx.arc(xOf(pts.length - 1), yOf(lastV), 2.6, 0, Math.PI * 2)
    ctx.fill()
  }
}

export function fmtSignedPct(v: unknown): string {
  if (isNil(v)) return '—'
  const n = Number(v)
  if (!isFinite(n)) return '—'
  return (n > 0 ? '+' : '') + fmtPct(n).replace('+', '')
}
