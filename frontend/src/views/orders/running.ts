/* 运行中的订单：两类运行项（永续合约仓位 / 官方永续合约马丁机器人）的类型、列定义与格式化。
   数据来自 GET /api/v1/account/running，曲线来自 /api/v1/account/running/equity。

   影子策略（本地模拟盘）刻意不在这张表里：它不下真单、盈亏是模拟值，和真实持仓混排会被读成账户收益；
   影子数据在「影子订单」页看。

   口径约定：investedUsd 是「占用本金」，equityUsd 是「本金 + 已实现 + 未实现」，
   totalPnlUsd = equityUsd - investedUsd（后端算好直接给，前端只在缺失时兜底相减）。 */
import { accInt, accMoney, accNum, accPct, accPnl, accPx, accTime, sideCell } from '../account/acc'
import type { TableCol } from '../../components/DataTable.vue'
import { esc } from '../../lib/format'

/* 两类运行项，顺序即 tab 内筛选按钮的顺序（shadow 只在历史数据里出现，不进筛选） */
export type RunningKind = 'perp' | 'martingale'

export const RUNNING_KINDS: RunningKind[] = ['perp', 'martingale']

export interface RunningKindMeta {
  kind: RunningKind
  label: string
  /* 这一类取自哪里（展示在 tab 说明里，方便对照后端） */
  source: string
}

export const RUNNING_KIND_META: RunningKindMeta[] = [
  { kind: 'perp', label: '永续合约', source: 'OKX positions（只读实时持仓）' },
  { kind: 'martingale', label: '永续合约马丁', source: 'OKX dca/ongoing-list + 本地账本 okx_dca_bot' }
]

export function kindLabel(kind: string): string {
  for (let i = 0; i < RUNNING_KIND_META.length; i++) if (RUNNING_KIND_META[i].kind === kind) return RUNNING_KIND_META[i].label
  return kind
}

/* 接口行：字段全部可空（某类数据源取不到值时为 null / 缺字段） */
export interface RunningItem {
  kind?: unknown
  key?: unknown
  title?: unknown
  subtitle?: unknown
  instId?: unknown
  side?: unknown
  state?: unknown
  investedUsd?: unknown
  equityUsd?: unknown
  realizedPnlUsd?: unknown
  unrealizedPnlUsd?: unknown
  totalPnlUsd?: unknown
  returnPct?: unknown
  extra?: Record<string, unknown> | null
  /* 健康度快照：后端在 /account/running 的每一行里内嵌，来源是 okx_health_state（不实时跑规则） */
  health?: unknown
}

/* 健康度级别：与后端 HealthLevel 一致，严重度递增。UNKNOWN 比 OK 严重、比 WATCH 轻 */
export const HEALTH_LEVELS = ['OK', 'UNKNOWN', 'WATCH', 'WARN', 'CRITICAL'] as const

export function healthSeverity(level: unknown): number {
  const s = level === null || level === undefined ? '' : String(level).toUpperCase()
  if (s === 'CRITICAL') return 4
  if (s === 'WARN') return 3
  if (s === 'WATCH') return 2
  if (s === 'UNKNOWN') return 1
  return 0
}

/* 一条规则的视图（后端已按严重度降序排好，这里只做字段兜底） */
export interface RunningHealthRule {
  rule: string
  title: string
  tag: string
  level: string
  prevLevel: string
  blocking: boolean
  pinned: boolean
  lastSeenAt: string
}

/* 一个运行项的健康度。covered=false 有三种来源：对象没被体检过、体检没跑、状态表读失败——
   对使用者都是同一件事「这一行没被检查过」，所以统一画成灰色「未覆盖」，绝不能画成 OK。 */
export interface RunningHealth {
  /* 体检对象：COIN=币 / BOT=机器人。徽标要用它链接到体检详情页 */
  objectKind: string
  objectId: string
  covered: boolean
  level: string | null
  prevLevel: string | null
  actionable: boolean
  worstRule: string | null
  tags: string[]
  rules: RunningHealthRule[]
  lastSeenAt: string
}

export function healthOf(row: RunningItem): RunningHealth | null {
  const raw = row && row.health
  if (!raw || typeof raw !== 'object') return null
  const h = raw as Record<string, unknown>
  const level = h.level === null || h.level === undefined ? null : String(h.level).toUpperCase()
  const rules: RunningHealthRule[] = []
  if (Array.isArray(h.rules)) {
    for (let i = 0; i < h.rules.length; i++) {
      const r = h.rules[i] as Record<string, unknown>
      if (!r || typeof r !== 'object') continue
      rules.push({
        rule: strOf(r.rule),
        title: strOf(r.title) || strOf(r.rule),
        tag: strOf(r.tag),
        level: strOf(r.level).toUpperCase() || 'OK',
        prevLevel: strOf(r.prevLevel).toUpperCase(),
        blocking: r.blocking === true,
        pinned: r.pinned === true,
        lastSeenAt: strOf(r.lastSeenAt)
      })
    }
  }
  const tags: string[] = []
  if (Array.isArray(h.tags)) for (let i = 0; i < h.tags.length; i++) tags.push(String(h.tags[i]))
  return {
    objectKind: strOf(h.objectKind).toUpperCase(),
    objectId: strOf(h.objectId),
    covered: h.covered === true,
    level,
    prevLevel: h.prevLevel === null || h.prevLevel === undefined ? null : String(h.prevLevel).toUpperCase(),
    actionable: h.actionable === true,
    worstRule: h.worstRule === null || h.worstRule === undefined ? null : String(h.worstRule),
    tags,
    rules,
    lastSeenAt: strOf(h.lastSeenAt)
  }
}

/* 悬停明细：把命中的规则逐条列成「规则标题 级别」，并标出阻断项 —— 用户要看的是「为什么是 WARN」 */
export function healthDetail(h: RunningHealth): string {
  if (!h.covered) {
    return '该对象还没有体检记录（未跑体检或不在体检范围内），健康状态未知'
  }
  const parts: string[] = []
  for (let i = 0; i < h.rules.length; i++) {
    const r = h.rules[i]
    let line = r.title + ' · ' + r.level
    if (r.blocking) line += ' · 阻断开仓'
    if (r.pinned) line += ' · 已人工 pin'
    parts.push(line)
  }
  if (h.lastSeenAt) parts.push('评估于 ' + accTime(h.lastSeenAt))
  return parts.length ? parts.join('\n') : '最近体检没有命中任何风险规则'
}

/* 体检详情页地址：体检页支持 ?tab=coins|bots&object=<id>，点徽标直接落到该对象的结论上。
   不直接用 vue-router 的 push，因为这一格是 v-html 渲染的字符串，保持纯链接最简单（与 #/jobs 一致）。 */
export function healthHref(h: RunningHealth): string {
  const id = h.objectId ? String(h.objectId) : ''
  if (!id) return ''
  const tab = String(h.objectKind).toUpperCase() === 'BOT' ? 'bots' : 'coins'
  return '#/health?tab=' + tab + '&object=' + encodeURIComponent(id)
}

/* 健康度单元格：等级徽标 + 一句「为什么」（风险维度标签），明细放 title 里悬停可见。
   徽标本身是到体检详情页的链接：看到 WARN 想知道为什么，点一下就过去。 */
export function healthCell(row: RunningItem): string {
  const wrap = (inner: string) => '<span class="cell-health">' + inner + '</span>'
  const h = healthOf(row)
  // 老数据 / 后端未升级：没有 health 字段，和「未覆盖」区分开，避免把缺字段读成没风险
  if (!h) return '<span class="muted">—</span>'
  const href = healthHref(h)
  const link = (badge: string) =>
    href ? '<a class="health-link" href="' + esc(href) + '">' + badge + '</a>' : badge
  // 未覆盖不是 OK：黄色虚线徽标 + 悬停说明，让「没被检查过」和「检查过没问题」在扫视时就能分开。
  // 用警告色而不是死灰：没体检的对象一样可能在裸奔，灰色会被读成「无风险」。
  if (!h.covered) {
    return wrap(
      link('<span class="badge" data-status="UNCOVERED" title="' + esc(healthDetail(h)) + '">未覆盖</span>')
    )
  }
  const level = h.level || 'OK'
  const badge = '<span class="badge" data-status="' + esc(level) + '" title="' + esc(healthDetail(h)) + '">' +
    esc(level) + '</span>'
  let tail = ''
  // 恶化提示：这一轮比上一轮更严重时点出来，避免「一直是 WARN」被看习惯
  if (healthSeverity(level) > healthSeverity(h.prevLevel)) {
    tail += '<span class="health-worse" title="上一轮 ' + esc(h.prevLevel || 'OK') + '，本轮恶化">↑</span>'
  }
  // 风险维度：回答「这是哪一类风险」，明细仍在 title 里
  if (h.tags.length) tail += '<span class="health-tags">' + esc(h.tags.join(' · ')) + '</span>'
  return wrap(link(badge) + tail)
}

export interface RunningIssue {
  kind?: unknown
  message?: unknown
}

export interface RunningPayload {
  kind?: unknown
  total?: unknown
  items?: RunningItem[]
  issues?: RunningIssue[]
  ok?: unknown
  error?: unknown
  notice?: unknown
}

/* 曲线点：与 backend RunningEquityPoint 一致，按 tsMs 升序 */
export interface RunningEquityPoint {
  tsMs: number
  equityUsd: number
  investedUsd?: number | null
  realizedPnlUsd?: number | null
  unrealizedPnlUsd?: number | null
  totalPnlUsd?: number | null
  returnPct?: number | null
}

export interface RunningEquityPayload {
  kind?: unknown
  key?: unknown
  total?: unknown
  points?: RunningEquityPoint[]
  ok?: unknown
  error?: unknown
  notice?: unknown
}

/* POST /running/sync 的返回：与列表同一份 data，额外带本轮采样的结果 */
export interface RunningSyncPayload extends RunningPayload {
  /* >0 本轮补了几个点；=0 没有点可写（空仓 / 取数失败 / 写库失败）；=-1 另一轮采样正在进行 */
  sampled?: unknown
  /* 本轮采样的时间戳（epoch 毫秒），没采到点时为 null */
  sampledAt?: unknown
}

/* 行的稳定键：后端给 key，缺失时按 kind+索引兜底，保证勾选/选中不串行 */
export function runningKey(row: RunningItem, index: number): string {
  const k = row && row.key
  return k === null || k === undefined || k === '' ? String(index) : String(k)
}

function numOf(v: unknown): number | null {
  if (v === null || v === undefined || v === '') return null
  const n = Number(v)
  return isFinite(n) ? n : null
}

/* 总盈亏：优先用后端给的 totalPnlUsd，缺失时用 equity - invested 兜底 */
export function totalPnlOf(row: RunningItem): number | null {
  const t = numOf(row && row.totalPnlUsd)
  if (t !== null) return t
  const eq = numOf(row && row.equityUsd)
  const inv = numOf(row && row.investedUsd)
  if (eq === null || inv === null) return null
  return eq - inv
}

/* 收益率：优先后端 returnPct（已是百分数还是比率取决于后端，这里按比率处理），
   缺失时用 totalPnl / invested 现算 */
export function returnPctOf(row: RunningItem): number | null {
  const r = numOf(row && row.returnPct)
  if (r !== null) return r
  const inv = numOf(row && row.investedUsd)
  const pnl = totalPnlOf(row)
  if (inv === null || inv === 0 || pnl === null) return null
  return pnl / inv
}

function strOf(v: unknown): string {
  return v === null || v === undefined ? '' : String(v)
}

/* 运行中的订单列：两类的公共列 + 类型列（因为同一个表要混排两类） */
export const RUNNING_COLS: TableCol[] = [
  { title: '类型', render: (row: RunningItem) => esc(kindLabel(strOf(row.kind))) },
  {
    title: '标的 / 名称',
    render: (row: RunningItem) =>
      '<span class="mono">' + esc(strOf(row.title) || strOf(row.instId) || strOf(row.key)) + '</span>'
  },
  { title: '说明', render: (row: RunningItem) => esc(strOf(row.subtitle)) || '—' },
  { title: '方向', render: (row: RunningItem) => sideCell(row.side) },
  { title: '状态', render: (row: RunningItem) => esc(strOf(row.state)) || '—' },
  { title: '健康度', render: (row: RunningItem) => healthCell(row) },
  { title: '本金 USD', num: true, render: (row: RunningItem) => accMoney(row.investedUsd) },
  { title: '权益 USD', num: true, render: (row: RunningItem) => accMoney(row.equityUsd) },
  { title: '已实现', num: true, render: (row: RunningItem) => accPnl(row.realizedPnlUsd) },
  { title: '未实现', num: true, render: (row: RunningItem) => accPnl(row.unrealizedPnlUsd) },
  { title: '总盈亏', num: true, render: (row: RunningItem) => accPnl(totalPnlOf(row)) },
  { title: '收益率', num: true, render: (row: RunningItem) => accPct(returnPctOf(row), true) }
]

/* 选中某一项的摘要（曲线卡片头部用） */
export interface RunningFocus {
  key: string
  kind: string
  title: string
  investedUsd: number | null
  equityUsd: number | null
  totalPnlUsd: number | null
  returnPct: number | null
}

export function focusOf(row: RunningItem, index: number): RunningFocus {
  return {
    key: runningKey(row, index),
    kind: strOf(row.kind),
    title: strOf(row.title) || strOf(row.instId) || strOf(row.key),
    investedUsd: numOf(row.investedUsd),
    equityUsd: numOf(row.equityUsd),
    totalPnlUsd: totalPnlOf(row),
    returnPct: returnPctOf(row)
  }
}

/* 曲线卡片的一行摘要文案 */
export function focusMeta(focus: RunningFocus | null, points: number): string {
  if (!focus) return '选中一行查看收益曲线'
  const parts: string[] = [kindLabel(focus.kind)]
  const eq = focus.equityUsd
  if (eq !== null) parts.push('权益 ' + accMoney(eq))
  const pnl = focus.totalPnlUsd
  if (pnl !== null) parts.push('总盈亏 ' + accMoney(pnl))
  const r = focus.returnPct
  if (r !== null) parts.push('收益率 ' + accPct(r, true))
  parts.push('曲线 ' + accInt(points) + ' 点')
  return parts.join(' · ')
}

/* 空态与错误文案 */
export const RUNNING_EMPTY = '暂无运行中的订单'

export function runningErrorText(err: unknown): string {
  const e = err as { message?: unknown } | null
  const msg = e && e.message ? String(e.message) : String(err)
  return '运行中的订单加载失败：' + msg
}

export function runningMetaText(count: number, total?: unknown): string {
  const t = numOf(total)
  const head = '运行中 ' + accInt(count) + ' 项'
  if (t === null || t === count) return head
  return head + '（共 ' + accInt(t) + '）'
}

/* 曲线点数不足两点时给一句话，避免画一条没有意义的线 */
export function equityEmptyText(points: number): string {
  if (points <= 0) return '暂无收益曲线（采样任务每 60 秒记录一次，运行一分钟后出现）'
  if (points === 1) return '收益曲线只有一个采样点，再等一分钟'
  return ''
}

/* 筛选：kind='all' 时原样返回。影子行即使被后端意外带出来也不会进入任何分组。 */
export function filterByKind(items: RunningItem[], kind: string): RunningItem[] {
  if (kind === 'all') return items.filter((row) => strOf(row.kind) !== 'shadow')
  return items.filter((row) => strOf(row.kind) === kind)
}

/* 筛选项：全部 + 两类 */
export interface RunningFilter { value: string; label: string }

export const RUNNING_FILTERS: RunningFilter[] = [
  { value: 'all', label: '全部' },
  { value: 'perp', label: '永续合约' },
  { value: 'martingale', label: '永续合约马丁' }
]

/* 各类计数文案（筛选项上显示 N） */
export function kindCounts(items: RunningItem[]): Record<string, number> {
  const out: Record<string, number> = { all: 0, perp: 0, martingale: 0 }
  for (let i = 0; i < items.length; i++) {
    const k = strOf(items[i] && items[i].kind)
    if (k === 'shadow') continue
    out.all = out.all + 1
    if (out[k] === undefined) out[k] = 0
    out[k] = out[k] + 1
  }
  return out
}

/* ---------------- 当前分组的收益汇总 ----------------
   口径：只对「当前筛选下可见的行」求和，三项收益都是后端逐行算好的字段相加，
   不做跨类换算；某类数据源取不到值（null）的行不参与该项求和，并置 partial 说明。 */

/* 汇总项的展示名与字段名：界面上的说明要根据它点名「哪一项只算了几行」 */
export const RUNNING_SUM_FIELDS: Array<{ key: string; label: string }> = [
  { key: 'investedUsd', label: '本金' },
  { key: 'equityUsd', label: '权益' },
  { key: 'realizedPnlUsd', label: '已实现' },
  { key: 'unrealizedPnlUsd', label: '未实现' },
  { key: 'totalPnlUsd', label: '总盈亏' }
]

/* 某一项只被部分行填了值：合计是「部分行之和」，不能与条数并列读成全量合计 */
export interface RunningGroupField {
  key: string
  label: string
  /* 参与该项合计的行数 */
  covered: number
  /* 当前分组的行数 */
  total: number
}

export interface RunningGroupSummary {
  /* 参与汇总的条数 */
  count: number
  /* 本金 / 权益 / 已实现 / 未实现 / 总盈亏：全部行都缺值时为 null */
  investedUsd: number | null
  equityUsd: number | null
  realizedPnlUsd: number | null
  unrealizedPnlUsd: number | null
  totalPnlUsd: number | null
  /* 总盈亏 / 有本金可作分母的那些行的本金合计（比率，不是百分数） */
  returnPct: number | null
  /* 每一项实际参与合计的行数（与 count 相同才叫全量合计） */
  coverage: Record<string, number>
  /* 覆盖不全的项：空数组才表示每一项都是全量合计 */
  partialFields: RunningGroupField[]
  /* 任一项覆盖不全：合计里含部分行之和 */
  partial: boolean
}

export function summarizeRunning(items: RunningItem[]): RunningGroupSummary {
  let count = 0
  let invSum = 0
  let invN = 0
  let eqSum = 0
  let eqN = 0
  let realSum = 0
  let realN = 0
  let unSum = 0
  let unN = 0
  let pnlSum = 0
  let pnlN = 0
  /* 收益率分母：同时有「本金」和「总盈亏」的行的本金合计（缺一边的行不能作分母） */
  let baseSum = 0

  const rows = items || []
  for (let i = 0; i < rows.length; i++) {
    const row = rows[i]
    if (!row) continue
    count++
    const inv = numOf(row.investedUsd)
    const eq = numOf(row.equityUsd)
    const real = numOf(row.realizedPnlUsd)
    const un = numOf(row.unrealizedPnlUsd)
    const pnl = totalPnlOf(row)
    if (inv !== null) {
      invSum += inv
      invN++
    }
    if (eq !== null) {
      eqSum += eq
      eqN++
    }
    if (real !== null) {
      realSum += real
      realN++
    }
    if (un !== null) {
      unSum += un
      unN++
    }
    if (pnl !== null) {
      pnlSum += pnl
      pnlN++
    }
    if (inv !== null && pnl !== null) baseSum += inv
  }

  const coverage: Record<string, number> = {
    investedUsd: invN,
    equityUsd: eqN,
    realizedPnlUsd: realN,
    unrealizedPnlUsd: unN,
    totalPnlUsd: pnlN
  }
  /* 覆盖度是逐项算的：逐行 partial 只盯「本金 / 总盈亏」两列，
     而「已实现」这类字段往往只有一类订单在填（永续持仓行压根没有已实现），
     按老口径 partial 会是 false、界面上却把一个 8 行的合计摆在 54 项旁边。 */
  const partialFields: RunningGroupField[] = []
  for (let i = 0; i < RUNNING_SUM_FIELDS.length; i++) {
    const f = RUNNING_SUM_FIELDS[i]
    const n = coverage[f.key] || 0
    if (n < count) partialFields.push({ key: f.key, label: f.label, covered: n, total: count })
  }

  return {
    count,
    investedUsd: invN ? invSum : null,
    equityUsd: eqN ? eqSum : null,
    realizedPnlUsd: realN ? realSum : null,
    unrealizedPnlUsd: unN ? unSum : null,
    totalPnlUsd: pnlN ? pnlSum : null,
    returnPct: pnlN && baseSum > 0 ? pnlSum / baseSum : null,
    coverage,
    partialFields,
    partial: partialFields.length > 0
  }
}

/* 汇总条的覆盖说明：把「合计只含哪一项的几行」说到位；全量合计时返回空串。
   三种情况分开写，因为它们对读者的含义完全不同：
   1) 只有一项缺 —— 明写这一项算了几行（线上常态：已实现只有马丁机器人有值）；
   2) 同一批行缺同一批字段 —— 合成一句「合计只含 X/Y 行」；
   3) 各字段覆盖行数不一样 —— 逐项列出，不要假装有一个统一的覆盖度。 */
export function summaryNote(s: RunningGroupSummary): string {
  if (!s || !s.count) return ''
  const fields = s.partialFields || []
  if (!fields.length) return ''
  const labels = fields.map((f) => f.label)
  /* 只有一项缺：直接点名这一项算了几行，比「合计只含部分行」有信息量 */
  if (fields.length === 1) {
    const f = fields[0]
    return f.covered === 0
      ? f.label + ' 无数据（合计不含该项）'
      : f.label + ' 仅 ' + f.covered + '/' + f.total + ' 行有数据，合计只含这些行'
  }
  const same = fields.every((f) => f.covered === fields[0].covered)
  if (same) {
    const f = fields[0]
    if (f.covered === 0) {
      return fields.length === RUNNING_SUM_FIELDS.length
        ? '当前分组没有任何可算的收益字段'
        : labels.join('、') + ' 无数据（合计不含这些项）'
    }
    return '合计只含 ' + f.covered + '/' + f.total + ' 行（缺 ' + labels.join('、') + '）'
  }
  return (
    '合计按项只含部分行：' +
    fields
      .map((f) => (f.covered === 0 ? f.label + ' 无数据' : f.label + ' ' + f.covered + '/' + f.total))
      .join('、')
  )
}

/* 筛选项的展示名（汇总条头部用） */
export function filterLabel(value: string): string {
  for (let i = 0; i < RUNNING_FILTERS.length; i++) {
    if (RUNNING_FILTERS[i].value === value) return RUNNING_FILTERS[i].label
  }
  return '全部'
}

/* extra 里的常用字段（不同 kind 有不同 extra，取不到就是 —） */
export function extraPairs(row: RunningItem): Array<{ key: string; value: string }> {
  const x = (row && row.extra) || {}
  const out: Array<{ key: string; value: string }> = []
  const push = function (label: string, v: unknown, fmt: (v: unknown) => string) {
    if (v === null || v === undefined || v === '') return
    out.push({ key: label, value: fmt(v) })
  }
  push('杠杆', x.lever, accNum)
  push('开仓均价', x.openAvgPx, accPx)
  push('标记价', x.markPx, accPx)
  push('强平价', x.liqPx, accPx)
  push('数量', x.sz, accNum)
  push('名义 USD', x.notionalUsd, accMoney)
  push('浮盈比率', x.uplRatio, (v) => accPct(v, true))
  push('开始时间', x.openedAtMs || x.createdAtMs, accTime)
  push('参数版本', x.paramsVersion, (v) => accInt(v))
  return out
}
