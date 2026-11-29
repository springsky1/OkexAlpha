/* 健康度 V3 纯逻辑：按币 / 按机器人 / 组合系统 / 判定流水。
 *
 * 这里刻意不提供「综合健康分」：数值一出现，人就会盯数值而不是盯风险，
 * 而「强平还有 3%」和「点差放大 5 倍」压成同一个数字之后，处置方式也被迫混为一谈。
 * 页面只呈现 级别 + 维度标签 + 每条规则的证据。 */
import { esc, fmtInt, fmtTime, isNil, parseServerTime } from '../../lib/format'
import type { Col } from '../shadow/logic'
import { levelBadge, metricFold, timeText } from '../shadow/logic'

export const V3_POLL_MS = 20000

/* 维度标签：用于分组，不参与打分 */
export const TAG_LABELS: Record<string, string> = {
  MARGIN: '保证金',
  TREND: '趋势',
  LIQUIDITY: '流动性',
  DATA: '数据',
  LAYER_LIMIT: '层位上限',
  FILL_ANOMALY: '成交异常',
  BOT_STATE: '机器人状态',
  CONCENTRATION: '集中度',
  OTHER: '其他'
}

export const LEVEL_ORDER: Record<string, number> = { CRITICAL: 4, WARN: 3, WATCH: 2, UNKNOWN: 1, OK: 0 }

export const QUALITY_LABELS: Record<string, string> = {
  GOOD: '数据完整',
  DELAYED: '数据滞后（最高 WATCH）',
  PARTIAL: '部分缺失（最高 WARN，不阻断）',
  CONFLICT: '来源矛盾（只通知）',
  UNAVAILABLE: '不可用（只能 UNKNOWN）'
}

export interface RuleMeta {
  id: string
  objectKind: string
  tag: string
  title: string
  description: string
  defaultAction: string
  blocking: boolean
  immediate: boolean
}

export interface RuleView {
  rule: string
  title: string
  tag: string
  level: string
  prevLevel?: string | null
  confirmationCount: number
  releaseCount: number
  blocking: boolean
  nextAction: string
  pinned: boolean
  pinnedUntil?: string | null
  pinnedBy?: string | null
  lastSeenAt?: string | null
  metric?: any
}

export interface ObjectView {
  objectKind: string
  objectId: string
  worstLevel: string
  tags: string[]
  rules: RuleView[]
  profile?: any
  bot?: any
  recentVerdicts?: any[]
  lastCheckedAt?: string | null
  note?: string | null
}

export function levelOf(value: unknown): string {
  return isNil(value) ? 'UNKNOWN' : String(value).toUpperCase()
}

export function tagText(tag: unknown): string {
  const key = isNil(tag) ? '' : String(tag)
  return TAG_LABELS[key] || key || '-'
}

/* 标签串：只在有内容时渲染，避免空 chip 干扰扫读 */
export function tagsHtml(tags: unknown): string {
  const list = Array.isArray(tags) ? tags : []
  if (!list.length) return '<span class="muted">—</span>'
  let html = ''
  for (let i = 0; i < list.length; i++) {
    html += '<span class="health-tag">' + esc(tagText(list[i])) + '</span>'
  }
  return html
}

export function actionText(action: unknown): string {
  const a = isNil(action) ? 'NOTIFY' : String(action)
  if (a === 'BLOCK_NEW') return '阻断新开仓'
  if (a === 'REDUCE_HALF') return '减半'
  if (a === 'CLOSE_ALL') return '全平（需双确认）'
  return '只通知'
}

/* 未确认的升级：让「还没到升级条件」这件事可见，否则 WATCH 看起来像误报 */
export function confirmText(rule: RuleView): string {
  const n = Number(rule.confirmationCount)
  if (!isFinite(n) || n <= 0) return '-'
  if (rule.level === 'CRITICAL') return '已连续 ' + fmtInt(n) + ' 轮'
  if (rule.level === 'WARN') return '已连续 ' + fmtInt(n) + ' 轮'
  return '待确认 ' + fmtInt(n) + '/3 轮'
}

export function pinnedText(rule: RuleView): string {
  if (!rule.pinned) return ''
  const until = parseServerTime(rule.pinnedUntil)
  const who = isNil(rule.pinnedBy) ? '' : '（' + String(rule.pinnedBy) + '）'
  return '人工 pin 到 ' + fmtTime(until) + who
}

function num(v: unknown, digits: number): string {
  if (isNil(v)) return '-'
  const n = Number(v)
  if (!isFinite(n)) return '-'
  return n.toFixed(digits)
}

/* ── 按币 ───────────────────────────────────────────────── */

export function coinCols(): Col[] {
  return [
    { title: '币', render: (r: any) => '<span class="mono">' + esc(r.objectId) + '</span>' },
    { title: '级别', render: (r: any) => levelBadge(levelOf(r.worstLevel)) },
    { title: '维度', render: (r: any) => tagsHtml(r.tags) },
    { title: 'σ1h%', num: true, render: (r: any) => num(r.profile?.sigma1hPct, 3) },
    { title: '现点差 bps', num: true, render: (r: any) => num(r.profile?.currentSpreadBps, 2) },
    { title: '中位点差 bps', num: true, render: (r: any) => num(r.profile?.spreadBpsMed, 2) },
    { title: '分层', render: (r: any) => esc(isNil(r.profile?.liqTier) ? '-' : r.profile.liqTier) },
    { title: '阈值来源', render: (r: any) => esc(isNil(r.profile?.thresholdSource) ? '-' : r.profile.thresholdSource) },
    { title: '最近检查', render: (r: any) => '<span class="mono">' + esc(timeText(r.lastCheckedAt)) + '</span>' },
    { title: '说明', render: (r: any) => esc(isNil(r.note) ? '-' : r.note) }
  ]
}

export function botCols(): Col[] {
  return [
    { title: 'algoId', render: (r: any) => '<span class="mono">' + esc(r.objectId) + '</span>' },
    { title: '币', render: (r: any) => '<span class="mono">' + esc(r.bot?.instId) + '</span>' },
    { title: '方向', render: (r: any) => esc(isNil(r.bot?.side) ? '-' : r.bot.side) },
    { title: '状态', render: (r: any) => esc(isNil(r.bot?.state) ? '-' : r.bot.state) },
    { title: '级别', render: (r: any) => levelBadge(levelOf(r.worstLevel)) },
    { title: '维度', render: (r: any) => tagsHtml(r.tags) },
    { title: '投入 USD', num: true, render: (r: any) => num(r.bot?.investmentUsd, 2) },
    { title: '名义 USD', num: true, render: (r: any) => num(r.bot?.notionalUsd, 2) },
    { title: '最近检查', render: (r: any) => '<span class="mono">' + esc(timeText(r.lastCheckedAt)) + '</span>' }
  ]
}

export function ruleCols(): Col[] {
  return [
    {
      title: '规则',
      render: (r: any) =>
        '<span class="mono">' + esc(r.rule) + '</span><br /><span class="muted">' + esc(r.title) + '</span>'
    },
    { title: '维度', render: (r: any) => esc(tagText(r.tag)) },
    { title: '级别', render: (r: any) => levelBadge(levelOf(r.level)) },
    { title: '持续性', render: (r: any) => '<span class="muted">' + esc(confirmText(r)) + '</span>' },
    { title: '建议动作', render: (r: any) => esc(actionText(r.nextAction)) },
    {
      title: '证据',
      render: (r: any) =>
        (r.pinned ? '<span class="muted">' + esc(pinnedText(r)) + '</span><br />' : '') + metricFold(r.metric)
    }
  ]
}

export function verdictCols(): Col[] {
  return [
    { title: '时间', render: (r: any) => '<span class="mono">' + esc(timeText(r.checkedAt)) + '</span>' },
    { title: '对象', render: (r: any) => '<span class="mono">' + esc(r.objectId) + '</span>' },
    { title: '规则', render: (r: any) => '<span class="mono">' + esc(r.rule) + '</span>' },
    { title: '级别', render: (r: any) => levelBadge(levelOf(r.level)) },
    { title: 'k', num: true, render: (r: any) => num(r.kValue, 2) },
    { title: 'p', num: true, render: (r: any) => num(r.pValue, 4) },
    { title: '数据', render: (r: any) => esc(QUALITY_LABELS[r.dataQuality] || (isNil(r.dataQuality) ? '-' : r.dataQuality)) },
    { title: 'message', render: (r: any) => esc(isNil(r.message) ? '-' : r.message) },
    {
      title: '事后兑现 1h/4h/24h',
      render: (r: any) =>
        esc((r.outcome1h || '-') + ' / ' + (r.outcome4h || '-') + ' / ' + (r.outcome24h || '-'))
    }
  ]
}

/* 规则准确率：这一列回答「这套阈值到底准不准」——命中率低的规则不是噪声，是阈值该调了。
 * 分母为 0 时显示「样本不足」而不是 0%：0% 会被误读成「这条规则总是错」。 */
export function accuracyCols(): Col[] {
  return [
    {
      title: '规则',
      render: (r: any) =>
        '<span class="mono">' + esc(r.rule) + '</span><br /><span class="muted">' +
        esc(isNil(r.title) ? '' : r.title) + '</span>'
    },
    { title: '维度', render: (r: any) => esc(tagText(r.tag)) },
    { title: '命中率', num: true, render: (r: any) => accuracyText(r.accuracy) },
    { title: '命中', num: true, render: (r: any) => fmtInt(r.hits) },
    { title: '已兑现', num: true, render: (r: any) => fmtInt(r.total) },
    { title: '样本', render: (r: any) => sampleHint(r) }
  ]
}

function accuracyText(v: unknown): string {
  if (isNil(v)) return '<span class="muted">样本不足</span>'
  const n = Number(v)
  if (!isFinite(n)) return '<span class="muted">样本不足</span>'
  // 命中率高＝这条规则报得准；低＝阈值太松（总报但没有后果）或需要重标定
  const cls = n >= 0.8 ? 'ok' : n >= 0.5 ? 'warn' : 'danger'
  return '<span class="health-pill ' + cls + '">' + (n * 100).toFixed(0) + '%</span>'
}

function sampleHint(r: any): string {
  const total = Number(r?.total)
  if (!isFinite(total) || total <= 0) return '<span class="muted">还没有满 24h 的兑现</span>'
  if (total < 10) return '<span class="muted">只有 ' + fmtInt(total) + ' 条，参考意义有限</span>'
  return '<span class="muted">' + fmtInt(total) + ' 条已满 24h</span>'
}

/* 画像一行摘要：接在币详情标题下面 */
export function profileSummary(p: any): string {
  if (!p) return '暂无画像：波动/流动性阈值缺失，距离类规则只能给出 UNKNOWN'
  const parts: string[] = []
  parts.push('σ1h ' + num(p.sigma1hPct, 3) + '%')
  parts.push('30d 分位 ' + num(p.sigmaPctl30d, 2))
  parts.push('波动状态 ' + (isNil(p.volRegime) ? '-' : String(p.volRegime)))
  parts.push('ER4h ' + num(p.er4h, 3))
  parts.push('中位点差 ' + num(p.spreadBpsMed, 2) + ' bps')
  parts.push('24h 成交额 ' + num(p.turnoverUsd24h, 0) + ' USD')
  parts.push('层 ' + (isNil(p.liqTier) ? '-' : String(p.liqTier)))
  parts.push('样本 ' + fmtInt(p.sampleDays) + ' 天')
  parts.push('阈值来源 ' + (isNil(p.thresholdSource) ? '-' : String(p.thresholdSource)))
  if (p.insufficient) parts.push('样本不足，结论只到 WATCH')
  return parts.join(' · ')
}

/* 组合层/系统层没有画像，给一句口径说明 */
export function systemSummary(data: any): string {
  const ms = Number(data?.lastRunAtMs)
  if (!isFinite(ms) || ms <= 0) return '尚未跑过 V3 体检'
  return '最近一轮 ' + fmtTime(ms)
}

/* 剩余承受能力：把「继续逆行多少会爆」与「可用层数」摆在一起 */
export function survivalText(rules: RuleView[]): string {
  const list = Array.isArray(rules) ? rules : []
  for (let i = 0; i < list.length; i++) {
    if (list[i].rule !== 'DCA_SURVIVAL') continue
    const m = list[i].metric || {}
    const parts: string[] = []
    if (!isNil(m.breakMovePct)) parts.push('继续逆行 ' + num(m.breakMovePct, 2) + '% 触发强平')
    if (!isNil(m.layersUsable)) parts.push('可用层 ' + fmtInt(m.layersUsable))
    if (!isNil(m.liqPxAllFilled)) parts.push('满层强平价 ' + num(m.liqPxAllFilled, 6))
    return parts.length ? parts.join(' · ') : '—'
  }
  return '—'
}

/* 规则口径表：把 /health/rules 的元数据排成一张可扫读的表。
 * 这层存在的意义是「页面不再抄一份规则清单」——后端加规则，这里自动多一行。 */
export function ruleMetaHtml(rules: RuleMeta[]): string {
  const list = Array.isArray(rules) ? rules : []
  if (!list.length) return '<p class="muted">规则元数据未加载</p>'
  const groups: Record<string, RuleMeta[]> = {}
  const order: string[] = []
  for (let i = 0; i < list.length; i++) {
    const kind = isNil(list[i].objectKind) ? 'OTHER' : String(list[i].objectKind)
    if (!groups[kind]) {
      groups[kind] = []
      order.push(kind)
    }
    groups[kind].push(list[i])
  }
  let html = ''
  for (let g = 0; g < order.length; g++) {
    const kind = order[g]
    html += '<h4 class="health-subhead">' + esc(kindLabel(kind)) + '</h4>'
    html += '<div class="table-wrap"><table class="table"><thead><tr>'
    html += '<th>规则</th><th>维度</th><th>说明</th><th>默认动作</th><th>阻断</th><th>即时</th>'
    html += '</tr></thead><tbody>'
    const rows = groups[kind]
    for (let i = 0; i < rows.length; i++) {
      const r = rows[i]
      html += '<tr>'
      html += '<td><span class="mono">' + esc(r.id) + '</span><br /><span class="muted">' + esc(r.title) + '</span></td>'
      html += '<td>' + esc(tagText(r.tag)) + '</td>'
      html += '<td class="muted">' + esc(r.description) + '</td>'
      html += '<td>' + esc(actionText(r.defaultAction)) + '</td>'
      html += '<td>' + (r.blocking ? '是' : '<span class="muted">否</span>') + '</td>'
      html += '<td>' + (r.immediate ? '是' : '<span class="muted">否</span>') + '</td>'
      html += '</tr>'
    }
    html += '</tbody></table></div>'
  }
  return html
}

function kindLabel(kind: string): string {
  if (kind === 'COIN') return '按币（永续持仓）'
  if (kind === 'BOT') return '按机器人（马丁 DCA）'
  if (kind === 'PORTFOLIO') return '组合层'
  if (kind === 'SYSTEM') return '系统层'
  return kind
}