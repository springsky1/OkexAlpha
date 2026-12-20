import { parseServerTime } from '../../lib/format'
import { LEVEL_ORDER, type ObjectView, type RuleView } from './v3'

export interface Snapshot {
  serverTimeMs?: number
  intervalMs?: number
  lastRunAtMs?: number
  portfolio?: ObjectView
  system?: ObjectView
  objects?: ObjectView[]
}

export const labels: Record<string, string> = { CRITICAL: '严重', WARN: '警告', WATCH: '观察', UNKNOWN: '未知', OK: '正常' }
export const kinds: Record<string, string> = { COIN: '币种', BOT: '机器人', PORTFOLIO: '组合', SYSTEM: '系统' }
export const riskLevels = ['CRITICAL', 'WARN', 'WATCH']
export function freshness(time: number, clock: Snapshot) {
  const now = clock.serverTimeMs, period = clock.intervalMs
  if (!now || !period || !Number.isSafeInteger(now) || !Number.isSafeInteger(period * 3) || period <= 0 ||
      !Number.isFinite(time) || time <= 0 || time > now) return '待核实'
  return now - time > 3 * period ? '过期' : '有效'
}

function evidence(rule: RuleView, clock: Snapshot) {
  const time = parseServerTime(rule.lastSeenAt)
  return { ...rule, time: time || 0, status: freshness(time, clock), level: Object.hasOwn(labels, rule.level) ? rule.level : 'UNKNOWN' }
}
type Evidence = ReturnType<typeof evidence>
function bySeverity(a: Evidence, b: Evidence) {
  return LEVEL_ORDER[b.level] - LEVEL_ORDER[a.level] || b.time - a.time
}

// 先合并同一对象的规则快照。同一规则只取最近一次，避免旧的高等级覆盖新结论。
export function analyze(objects: ObjectView[], clock: Snapshot) {
  const grouped = new Map<string, { obj: ObjectView; checks: Map<string, Evidence> }>()
  for (const obj of objects) {
    const key = `${obj.objectKind}:${obj.objectId}`
    if (!grouped.has(key)) grouped.set(key, { obj, checks: new Map() })
    const group = grouped.get(key)!
    if (parseServerTime(obj.lastCheckedAt) > (parseServerTime(group.obj.lastCheckedAt) || 0)) group.obj = obj
    for (const rule of obj.rules || []) {
      const item = evidence(rule, clock)
      const prev = group.checks.get(item.rule)
      if (!prev || item.time > prev.time || (item.time === prev.time && bySeverity(item, prev) < 0)) {
        group.checks.set(item.rule, item)
      }
    }
  }
  return Array.from(grouped, ([key, { obj, checks }]) => {
    const bot = obj.objectKind === 'BOT'
    const history = bot && obj.bot?.closedAt != null
    const missing = (bot && !obj.bot) || (obj.objectKind === 'COIN' && !obj.profile)
    const all = [...checks.values()].sort(bySeverity)
    const stale = all.filter(c => c.status === '过期')
    const gaps = all.filter(c => c.status !== '有效' || c.level === 'UNKNOWN')
    const current = history || missing ? [] : all.filter(c => c.status === '有效')
    const risks = current.filter(c => riskLevels.includes(c.level))
    const gap = !history && (missing || !all.length || gaps.length > 0)
    const level = history ? obj.worstLevel : risks[0]?.level ?? (gap ? 'UNKNOWN' : 'OK')
    const primary = history ? all[0] : risks[0] ?? gaps[0] ?? all[0]
    return { key, obj, history, missing, all, risks, stale, gaps, gap, level, primary }
  }).sort((a, b) => LEVEL_ORDER[b.level] - LEVEL_ORDER[a.level] ||
    (b.primary?.time || 0) - (a.primary?.time || 0) || a.key.localeCompare(b.key))
}
export type Row = ReturnType<typeof analyze>[number]
export type ReasonKind = 'gap' | 'risk'
export function reasons(rows: Row[], kind: ReasonKind) {
  const counts = new Map<string, number>()
  for (const row of rows) {
    if (row.history) continue
    for (const c of kind === 'risk' ? row.risks : row.gaps) counts.set(c.rule, (counts.get(c.rule) || 0) + 1)
  }
  return Array.from(counts, ([id, count]) => ({ id, count })).sort((a, b) => b.count - a.count || a.id.localeCompare(b.id))
}

// 只展示规则明确返回的量纲和阈值，不从默认风控设置反推。
const fields: Record<string, string> = {
  ageMs: '行情延迟', distToLiqPct: '距强平', distToStopPct: '距止损', spreadNowBps: '当前点差', spreadBps: '点差',
  breakMovePct: '临界波动', unrealizedPnlPct: '浮盈亏', fraction: '敞口占比', drawdown: '回撤', state: '本地状态',
  worstLagRatio: '最大延迟倍数', missingObjects: '漏检数', lagMs: '调度延迟', tradeFailRate: '交易失败率',
  marketFailRate: '行情失败率', utilizationPct: '利用率', annualizedPct: '年化费率', tpBps: '止盈',
  filledNotionalUsd: '成交额', investmentUsd: '投入', totalLayers: '总层数', worstLayer: '最差层位',
  sigma1hPct: '小时波动', leverage: '杠杆', k: 'k', p: 'p', reason: '原因'
}
const bounds: Record<string, string> = {
  allowedMs: '允许延迟', limit: '上限', cap: '敞口上限', absoluteFloorPct: '绝对下限', spreadP99Bps: '点差 P99',
  minPct: '下限', maxPct: '上限', tradeBlockThreshold: '阻断阈值', neededBps: '最低要求', warnBps: '警告线', threshold: '阈值'
}
export function metrics(rule: RuleView, threshold = false) {
  const values: string[] = []
  for (const [key, title] of Object.entries(threshold ? bounds : fields)) {
    const v = rule.metric?.[key]
    if (typeof v === 'string' && v) values.push(`${title} ${v}`)
    if (typeof v !== 'number' || !Number.isFinite(v)) continue
    const ratio = ['fraction', 'cap', 'drawdown', 'tradeBlockThreshold', 'marketFailRate', 'tradeFailRate'].includes(key)
    const unit = ratio || key.endsWith('Pct') ? '%' : key.endsWith('Bps') ? ' bp' : key.endsWith('Ms') ? ' ms' :
      key.endsWith('Usd') ? ' USD' : ['limit', 'worstLagRatio', 'leverage'].includes(key) ? ' 倍' : ''
    values.push(`${title} ${Number((ratio ? v * 100 : v).toPrecision(5))}${unit}`)
  }
  return values
}
