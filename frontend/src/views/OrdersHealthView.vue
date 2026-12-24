<script setup lang="ts">
/* 持仓健康度：只展示当前活跃的永续持仓与马丁机器人，数据来自 /strategy/health/running。
   健康快照来自最近一轮体检，页面明确展示快照年龄/过期标记；终止动作需要二次确认，后端仍保留强平底线与流动性闸门。 */
import { computed, onMounted, onUnmounted, ref } from 'vue'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import RunningEquityChart from './orders/RunningEquityChart.vue'
import type { RunningEquityPoint, RunningFocus, RunningItem } from './orders/running'
import { fmtTime } from '../lib/format'

interface HealthRule { rule: string; title: string; tag: string; level: string; prevLevel?: string; blocking?: boolean; pinned?: boolean; lastSeenAt?: string; metric?: Record<string, unknown> | null }
interface HealthBlock { objectKind?: string; objectId?: string; covered?: boolean; level?: string | null; worstRule?: string | null; tags?: string[]; rules?: HealthRule[]; lastSeenAt?: string; asOf?: string; ageMs?: number | null; stale?: boolean; fingerprint?: string; actionable?: boolean }
interface ActionDesc { type: string; label: string; confirm: string; instId?: string; posSide?: string; algoId?: string; note?: string }
interface BotSubOrder { cycleId?: string | number; ordId?: string | number; avgFillPx?: string | number; direction?: string; side?: string; ordType?: string; px?: string | number; sz?: string | number; filledSz?: string | number; state?: string; fee?: string | number; rebate?: string | number; rebateCcy?: string; lever?: string | number; instId?: string; ctVal?: string | number; fillTime?: string | number; cTime?: string | number; uTime?: string | number; tradeQuoteCcy?: string }
type Row = RunningItem & { kind: string; key: string; instId?: string; side?: string; state?: string; openedAtMs?: number | null; lastActivityAtMs?: number | null; lastActivityType?: string | null; lastActivitySource?: string | null; extra?: Record<string, unknown> | null; health?: HealthBlock; actions?: ActionDesc[] }

const items = ref<Row[]>([])
const loading = ref(false)
const error = ref('')
const updatedAt = ref('')
const nowMs = ref(Date.now())
const kindFilter = ref('all')
const levelFilter = ref('all')
const coinFilter = ref('all')
const onlyActionable = ref(false)
const runLoading = ref(false)
const runMessage = ref('')

const detailOpen = ref(false)
const detailLoading = ref(false)
const detailError = ref('')
const selected = ref<Row | null>(null)
const detailView = ref<{ rules?: HealthRule[]; profile?: Record<string, unknown> | null; note?: string; lastCheckedAt?: string } | null>(null)
const equityPoints = ref<RunningEquityPoint[]>([])
const equityLoading = ref(false)
const equityError = ref('')
const equityUpdated = ref(0)
const orders = ref<BotSubOrder[]>([])
const ordersLoading = ref(false)
const ordersError = ref('')
let ordersToken = 0

const confirmOpen = ref(false)
const pendingRow = ref<Row | null>(null)
const pendingAction = ref<ActionDesc | null>(null)
const confirmText = ref('')
const forceClose = ref(false)
const forceText = ref('')
const operator = ref('')
const note = ref('')
const submitting = ref(false)
const actionError = ref('')
const actionMessage = ref('')

type SortKey = 'kind' | 'name' | 'side' | 'size' | 'lever' | 'price' | 'openAge' | 'stagnation' | 'margin' | 'notional' | 'upnl' | 'tpnl' | 'health' | 'driver' | 'age'
const sortKey = ref<SortKey | null>(null)
const sortDir = ref<'asc' | 'desc'>('asc')

const num = (v: unknown): number | null => {
  if (v === null || v === undefined || v === '') return null
  const n = Number(v)
  return isFinite(n) ? n : null
}
const money = (v: unknown): string => { const n = num(v); return n === null ? '—' : '$' + n.toLocaleString('en-US', { minimumFractionDigits: 2, maximumFractionDigits: 2 }) }
const pnl = (v: unknown): string => { const n = num(v); if (n === null) return '—'; return (n >= 0 ? '+' : '') + money(n) }
const px = (v: unknown): string => { const n = num(v); return n === null ? '—' : n.toPrecision(6).replace(/\.?0+$/, '') }
const extra = (row: Row | null, k: string): unknown => row && row.extra ? row.extra[k] : null
const h = (row: Row | null): HealthBlock => (row && row.health ? row.health : {})
const levelOf = (row: Row): string => { const b = h(row); if (!b.covered) return 'UNCOVERED'; return String(b.level || 'UNKNOWN').toUpperCase() }
const levelLabel = (l: string): string => l === 'UNCOVERED' ? '未覆盖' : l
const isStale = (row: Row): boolean => h(row).stale === true
const ageText = (row: Row): string => {
  const b = h(row)
  if (b.ageMs === null || b.ageMs === undefined || !isFinite(Number(b.ageMs))) return '—'
  const sec = Math.max(0, Math.round(Number(b.ageMs) / 1000))
  if (sec < 60) return sec + ' 秒前'
  const min = Math.floor(sec / 60)
  if (min < 60) return min + ' 分钟前'
  return Math.floor(min / 60) + ' 小时前'
}
const timeText = (v: unknown): string => { if (!v) return '—'; const d = new Date(String(v)); return isNaN(d.getTime()) ? String(v) : d.toLocaleString('zh-CN', { hour12: false }) }
const worstTitle = (row: Row): string => {
  const b = h(row)
  if (!b.covered) return '未覆盖'
  if (!b.worstRule) return b.level === 'OK' ? '无' : '—'
  const r = (b.rules || []).find((x) => x.rule === b.worstRule)
  return r ? r.title : b.worstRule
}
const tagsText = (row: Row): string => { const b = h(row); return Array.isArray(b.tags) && b.tags.length ? b.tags.join(' · ') : '' }
const isActionable = (row: Row): boolean => { const l = levelOf(row); return l === 'WATCH' || l === 'WARN' || l === 'CRITICAL' || l === 'UNKNOWN' }

/* 开仓时间：优先后端给的开仓毫秒，其次 extra 里的 openedAtMs；旧数据退到 createdTime 的首个数字。 */
const openedMs = (row: Row): number | null => {
  const direct = num(row.openedAtMs) ?? num(extra(row, 'openedAtMs'))
  if (direct !== null && direct > 0) return direct
  const ct = extra(row, 'createdTime')
  if (ct !== null && ct !== undefined) {
    const first = String(ct).trim().split(/\s+/)[0]
    const n = Number(first)
    if (isFinite(n) && n > 0) return n
  }
  return null
}
const durationText = (ms: number): string => {
  const sec = Math.max(0, Math.floor(ms / 1000))
  if (sec < 60) return '不到 1 分钟'
  const min = Math.floor(sec / 60)
  if (min < 60) return min + ' 分钟'
  const hours = Math.floor(min / 60)
  if (hours < 24) return hours + ' 小时 ' + (min % 60) + ' 分'
  const days = Math.floor(hours / 24)
  return days + ' 天 ' + (hours % 24) + ' 小时'
}
const openAgeMs = (row: Row): number | null => {
  const opened = openedMs(row)
  if (opened === null || opened > nowMs.value) return null
  return nowMs.value - opened
}
const openAgeText = (row: Row): string => { const ms = openAgeMs(row); return ms === null ? '—' : durationText(ms) }
const openAgeTitle = (row: Row): string => {
  const opened = openedMs(row)
  return opened === null ? '缺少开仓/创建时间，无法计算开仓时长' : '开仓至今已持续 ' + durationText(Math.max(0, nowMs.value - opened)) + '（开仓时间 ' + timeText(new Date(opened).toISOString()) + '）'
}

/* 停滞时间：距最近一次交易活动（成交/子订单/持仓变动）的时长，有新成交就重新计时；不拿开仓时间冒充。 */
const lastActivityMs = (row: Row): number | null => {
  const direct = num(row.lastActivityAtMs) ?? num(extra(row, 'lastActivityAtMs'))
  return direct !== null && direct > 0 ? direct : null
}
const activityTypeOf = (row: Row): string => String(row.lastActivityType || extra(row, 'lastActivityType') || '')
const activitySourceLabel = (source: unknown): string => {
  const s = String(source || '')
  if (s === 'subOrder') return '子订单成交'
  if (s === 'fill') return '成交记录'
  if (s === 'botUpdate') return '机器人更新时间（子订单暂不可用）'
  if (s === 'positionUpdate') return '持仓更新时间（近期无匹配成交）'
  return s || '—'
}
const stagnationMs = (row: Row): number | null => {
  const last = lastActivityMs(row)
  if (last === null || last > nowMs.value) return null
  return nowMs.value - last
}
const stagnationText = (row: Row): string => { const ms = stagnationMs(row); return ms === null ? '未知' : durationText(ms) }
const stagnationTitle = (row: Row): string => {
  const last = lastActivityMs(row)
  if (last === null) return '未获取到最近一次成交或持仓变动记录，无法计算停滞时间'
  return '最近一次交易活动：' + timeText(new Date(last).toISOString()) + '；类型：' + (activityTypeOf(row) || '未知') + '；来源：' + activitySourceLabel(row.lastActivitySource ?? extra(row, 'lastActivitySource')) + '；停滞时间按最近一次交易活动重新计时。'
}
const lastActivityDetail = (row: Row): string => {
  const last = lastActivityMs(row)
  if (last === null) return '未获取到交易活动记录'
  return [timeText(new Date(last).toISOString()), activityTypeOf(row) || '成交', activitySourceLabel(row.lastActivitySource ?? extra(row, 'lastActivitySource'))].join(' · ')
}

const counts = computed(() => {
  const c: Record<string, number> = { CRITICAL: 0, WARN: 0, WATCH: 0, UNKNOWN: 0, OK: 0, UNCOVERED: 0 }
  for (const r of items.value) { const l = levelOf(r); c[l] = (c[l] || 0) + 1 }
  return c
})
const sumAvailable = (pick: (r: Row) => unknown): number | null => {
  let sum = 0; let seen = false
  for (const r of items.value) { const n = num(pick(r)); if (n !== null) { sum += n; seen = true } }
  return seen ? sum : null
}
const totalNotional = computed(() => sumAvailable((r) => extra(r, 'notionalUsd')))
const totalUnrealized = computed(() => sumAvailable((r) => r.unrealizedPnlUsd))
/* 马丁行的标记价：优先页面级批量标记价，接口缺失时退回持仓明细自带的值。 */
const markPriceText = (row: Row): string => px(extra(row, 'markPx'))
const szText = (row: Row): string => {
  const v = num(extra(row, 'sz'))
  return v === null ? '—' : v.toLocaleString('en-US', { maximumFractionDigits: 8 }) + ' 张'
}
const leverText = (row: Row): string => {
  const v = num(extra(row, 'lever'))
  return v === null ? '—' : v + 'x'
}
const positionNote = (row: Row): string => {
  const status = String(extra(row, 'botPositionStatus') || '')
  if (row.kind !== 'martingale') return ''
  if (status === 'EMPTY') return '无持仓'
  if (status === 'UNAVAILABLE' || status === 'TIMEOUT') return '持仓明细暂缺'
  return ''
}
const totalPnl = computed(() => sumAvailable((r) => r.totalPnlUsd))
const coins = computed(() => Array.from(new Set(items.value.map((r) => String(r.instId || '')).filter(Boolean))).sort())
const filtered = computed(() => items.value.filter((r) => {
  if (kindFilter.value !== 'all' && r.kind !== kindFilter.value) return false
  if (levelFilter.value !== 'all' && levelOf(r) !== levelFilter.value) return false
  if (coinFilter.value !== 'all' && String(r.instId || '') !== coinFilter.value) return false
  if (onlyActionable.value && !isActionable(r)) return false
  return true
}))

const levelRank = (l: string): number => ({ CRITICAL: 5, WARN: 4, WATCH: 3, UNKNOWN: 2, UNCOVERED: 1, OK: 0 } as Record<string, number>)[l] ?? -1
const sortValue = (row: Row, key: SortKey): number | string | null => {
  switch (key) {
    case 'kind': return row.kind === 'perp' ? '永续' : '马丁'
    case 'name': return String(row.instId || row.title || row.key || '')
    case 'side': return String(row.side || '')
    case 'size': return num(extra(row, 'sz'))
    case 'lever': return num(extra(row, 'lever'))
    case 'price': return num(extra(row, 'openAvgPx')) ?? num(extra(row, 'markPx'))
    case 'openAge': return openAgeMs(row)
    case 'stagnation': return stagnationMs(row)
    case 'margin': return num(row.investedUsd)
    case 'notional': return num(extra(row, 'notionalUsd'))
    case 'upnl': return num(row.unrealizedPnlUsd)
    case 'tpnl': return num(row.totalPnlUsd)
    case 'health': return levelRank(levelOf(row))
    case 'driver': return worstTitle(row)
    case 'age': return num(h(row).ageMs)
    default: return null
  }
}
const sorted = computed(() => {
  const base = filtered.value.map((row, idx) => ({ row, idx }))
  const key = sortKey.value
  if (!key) return base.map((x) => x.row)
  const dir = sortDir.value === 'asc' ? 1 : -1
  return base.sort((a, b) => {
    const va = sortValue(a.row, key); const vb = sortValue(b.row, key)
    const an = va === null || va === undefined || va === ''; const bn = vb === null || vb === undefined || vb === ''
    if (an && bn) return a.idx - b.idx
    if (an) return 1
    if (bn) return -1
    let cmp: number
    if (typeof va === 'number' && typeof vb === 'number') cmp = va - vb
    else cmp = String(va).localeCompare(String(vb), 'zh-CN')
    return cmp !== 0 ? cmp * dir : a.idx - b.idx
  }).map((x) => x.row)
})
const defaultSortDir = (key: SortKey): 'asc' | 'desc' => ['size', 'lever', 'price', 'openAge', 'stagnation', 'margin', 'notional', 'upnl', 'tpnl', 'health', 'age'].includes(key) ? 'desc' : 'asc'
function toggleSort(key: SortKey) {
  if (sortKey.value !== key) { sortKey.value = key; sortDir.value = defaultSortDir(key); return }
  if (sortDir.value === defaultSortDir(key)) { sortDir.value = defaultSortDir(key) === 'asc' ? 'desc' : 'asc'; return }
  sortKey.value = null
}
const sortMark = (key: SortKey): string => sortKey.value === key ? (sortDir.value === 'asc' ? '▲' : '▼') : '↕'

/* 悬浮收益曲线：鼠标停留 220ms 后按 kind+key 拉取 /account/running/equity，并缓存 60 秒。 */
const hoverRow = ref<Row | null>(null)
const hoverPos = ref({ x: 0, y: 0 })
const hoverPoints = ref<RunningEquityPoint[]>([])
const hoverLoading = ref(false)
const hoverError = ref('')
const hoverCache = new Map<string, { ts: number; points: RunningEquityPoint[] }>()
let hoverTimer: number | undefined
let hoverToken = 0
const hoverKey = (row: Row): string => row.kind + ':' + row.key
function onRowEnter(row: Row, e: MouseEvent) {
  const x = e.clientX; const y = e.clientY
  if (hoverTimer) window.clearTimeout(hoverTimer)
  hoverTimer = window.setTimeout(() => { void showHover(row, x, y) }, 220)
}
function onRowLeave() {
  if (hoverTimer) { window.clearTimeout(hoverTimer); hoverTimer = undefined }
  hoverToken++
  hoverRow.value = null; hoverPoints.value = []; hoverError.value = ''; hoverLoading.value = false
}
async function showHover(row: Row, x: number, y: number) {
  hoverToken++; const token = hoverToken
  hoverRow.value = row; hoverPos.value = { x, y }; hoverError.value = ''
  const key = hoverKey(row)
  const cached = hoverCache.get(key)
  if (cached && Date.now() - cached.ts < 60000) { hoverPoints.value = cached.points; hoverLoading.value = false; return }
  hoverPoints.value = []; hoverLoading.value = true
  try {
    const d = await apiGet<{ points?: RunningEquityPoint[] }>(EP.accountRunningEquity, { kind: row.kind, key: row.key, limit: 2000 })
    const pts = Array.isArray(d.points) ? d.points : []
    hoverCache.set(key, { ts: Date.now(), points: pts })
    if (token === hoverToken && hoverRow.value && hoverKey(hoverRow.value) === key) hoverPoints.value = pts
  } catch (e) {
    if (token === hoverToken) hoverError.value = (e as Error).message || String(e) 
  } finally {
    if (token === hoverToken) hoverLoading.value = false
  }
}
const hoverStyle = computed(() => {
  const w = typeof window === 'undefined' ? 1280 : window.innerWidth
  const hh = typeof window === 'undefined' ? 800 : window.innerHeight
  const left = Math.max(8, Math.min(hoverPos.value.x + 18, w - 292))
  const top = Math.max(8, Math.min(hoverPos.value.y + 18, hh - 250))
  return { left: left + 'px', top: top + 'px' }
})
/* 收益曲线必须按时间升序并去掉重复时间戳；只取最近 120 点会把几天的曲线压成几小时，看起来像错的。 */
const hoverSeries = computed<RunningEquityPoint[]>(() => {
  const seen = new Set<number>()
  return hoverPoints.value
    .filter((p) => p && Number.isFinite(Number(p.tsMs)) && Number(p.tsMs) > 0 && p.equityUsd != null && Number.isFinite(Number(p.equityUsd)))
    .slice()
    .sort((a, b) => Number(a.tsMs) - Number(b.tsMs))
    .filter((p) => { const k = Number(p.tsMs); if (seen.has(k)) return false; seen.add(k); return true })
})
const hoverPeriod = computed(() => {
  const pts = hoverSeries.value
  if (!pts.length) return ''
  const start = fmtTime(Number(pts[0].tsMs))
  return pts.length === 1 ? start : start + ' 至 ' + fmtTime(Number(pts[pts.length - 1].tsMs))
})
const sparkPoints = computed(() => {
  const pts = hoverSeries.value
  if (!pts.length) return [] as { x: number; y: number }[]
  const W = 260; const H = 68; const PAD = 6
  const ys = pts.map((p) => Number(p.equityUsd))
  const min = Math.min(...ys); const max = Math.max(...ys); const span = max - min || 1
  return pts.map((p, i) => ({
    x: pts.length === 1 ? W / 2 : PAD + (i / (pts.length - 1)) * (W - PAD * 2),
    y: PAD + (1 - (Number(p.equityUsd) - min) / span) * (H - PAD * 2)
  }))
})
const sparkPolyline = computed(() => sparkPoints.value.map((p) => p.x.toFixed(1) + ',' + p.y.toFixed(1)).join(' '))
const sparkColor = computed(() => {
  const pts = hoverSeries.value
  if (pts.length < 2) return '#94a3b8'
  return Number(pts[pts.length - 1].equityUsd) >= Number(pts[0].equityUsd) ? '#4ade80' : '#f87171'
})
const sparkEquity = computed(() => {
  const pts = hoverSeries.value
  if (!pts.length) return null
  return num(pts[pts.length - 1].equityUsd)
})
const sparkLatest = computed(() => {
  const pts = hoverSeries.value
  if (!pts.length) return null
  const p = pts[pts.length - 1]
  const total = num(p.totalPnlUsd)
  if (total !== null) return total
  const eq = num(p.equityUsd); const inv = num(p.investedUsd)
  return eq !== null && inv !== null ? eq - inv : null
})

async function loadList() {
  loading.value = true; error.value = ''
  try {
    const d = await apiGet<{ items?: Row[] }>(EP.strategyHealthRunning, { kind: 'all', limit: 300 })
    items.value = Array.isArray(d.items) ? d.items : []
    updatedAt.value = new Date().toLocaleTimeString('zh-CN', { hour12: false })
    nowMs.value = Date.now()
  } catch (e) { error.value = (e as Error).message || String(e) } finally { loading.value = false }
}
async function runNow() {
  runLoading.value = true; runMessage.value = ''; error.value = ''
  try {
    const d = await apiPost<Record<string, unknown>>(EP.strategyHealthRun, null, {})
    runMessage.value = '已采样：币 ' + String(d.coins ?? '—') + ' 条，机器人 ' + String(d.bots ?? '—') + ' 条，耗时 ' + String(d.durationMs ?? '—') + ' ms'
    await loadList()
  } catch (e) { error.value = '立即采样失败：' + ((e as Error).message || String(e)) } finally { runLoading.value = false }
}

async function loadEquity(row: Row) {
  equityLoading.value = true; equityError.value = ''
  try {
    const d = await apiGet<{ points?: RunningEquityPoint[] }>(EP.accountRunningEquity, { kind: row.kind, key: row.key, limit: 2000 })
    equityPoints.value = Array.isArray(d.points) ? d.points : []
    equityUpdated.value = Date.now()
  } catch (e) { equityError.value = (e as Error).message || String(e) } finally { equityLoading.value = false }
}
function orderText(v: unknown): string {
  if (v === null || v === undefined) return '—'
  const s = String(v).trim()
  return s ? s : '—'
}
function orderTime(v: unknown): string {
  if (v === null || v === undefined) return '—'
  const s = String(v).trim()
  if (!s) return '—'
  if (!/^\d+$/.test(s)) return s
  const n = Number(s)
  if (!Number.isFinite(n) || n <= 0) return '—'
  return new Date(n).toLocaleString('zh-CN', { hour12: false })
}
function orderSideText(o: BotSubOrder): string {
  const s = String(o.side || o.direction || '').toLowerCase()
  if (s === 'buy' || s === 'long') return '买入'
  if (s === 'sell' || s === 'short') return '卖出'
  return orderText(o.side || o.direction)
}
function orderTypeText(o: BotSubOrder): string {
  const t = String(o.ordType || '').toLowerCase()
  if (t === 'init_order') return '首单'
  if (t === 'safety_order') return '加仓单'
  if (t === 'tp_order') return '止盈单'
  if (t === 'limit') return '限价单'
  if (t === 'market') return '市价单'
  return orderText(o.ordType)
}
function orderStateText(o: BotSubOrder): string {
  const s = String(o.state || '').toLowerCase()
  if (s === 'live') return '等待成交'
  if (s === 'filled') return '已成交'
  if (s === 'partially_filled') return '部分成交'
  if (s === 'cancelled' || s === 'canceled') return '已撤单'
  if (s === 'failed') return '失败'
  return orderText(o.state)
}
const sortedOrders = computed<BotSubOrder[]>(() => orders.value.slice().sort((a, b) => (Number(b.fillTime || b.cTime || 0)) - (Number(a.fillTime || a.cTime || 0))))
const filledOrderCount = computed(() => orders.value.filter((o) => {
  const filled = Number(o.filledSz)
  if (Number.isFinite(filled)) return filled > 0
  return String(o.state || '').toLowerCase() === 'filled'
}).length)
async function loadOrders(row: Row) {
  const token = ++ordersToken
  ordersLoading.value = true; ordersError.value = ''
  try {
    const data = await apiGet<BotSubOrder[]>(EP.strategyBotSubOrders, { algoId: row.key })
    if (token !== ordersToken) return
    orders.value = Array.isArray(data) ? data : []
  } catch (e) {
    if (token !== ordersToken) return
    orders.value = []
    ordersError.value = (e as Error).message || String(e)
  } finally {
    if (token === ordersToken) ordersLoading.value = false
  }
}
async function openDetail(row: Row) {
  onRowLeave()
  ordersToken++; orders.value = []; ordersError.value = ''; ordersLoading.value = false
  selected.value = row; detailOpen.value = true; detailLoading.value = true; detailError.value = ''; detailView.value = null; equityPoints.value = []; equityError.value = ''
  const detailReq = apiGet<{ view?: typeof detailView.value }>(EP.strategyHealthRunningDetail, { kind: row.kind, key: row.key })
  const equityReq = loadEquity(row)
  const ordersReq = row.kind === 'martingale' ? loadOrders(row) : Promise.resolve()
  try { const d = await detailReq; detailView.value = d.view || null } catch (e) { detailError.value = (e as Error).message || String(e) } finally { detailLoading.value = false; await Promise.all([equityReq, ordersReq]) }
}
const focus = computed<RunningFocus | null>(() => {
  const r = selected.value; if (!r) return null
  return { key: r.key, kind: r.kind, title: String(r.title || r.instId || r.key), investedUsd: num(r.investedUsd), equityUsd: num(r.equityUsd), totalPnlUsd: num(r.totalPnlUsd), returnPct: num(r.returnPct) }
})

const DIMENSIONS: { key: string; title: string; desc: string; rules: string[] }[] = [
  { key: 'survival', title: '1 · 生存强平', desc: '距离强平还有多远，按本币波动折算概率；硬底线不可绕过。', rules: ['POS_LIQ_PROXIMITY', 'DCA_SURVIVAL'] },
  { key: 'protection', title: '2 · 保护退出', desc: '止损/条件单是否真实存在、是否早于强平；未验证显示 UNKNOWN，不伪装成 OK。', rules: ['POS_STOP_PROXIMITY', 'POS_NO_PROTECTION', 'DCA_UNPROTECTED', 'DCA_STOP_TOO_TIGHT', 'DCA_LADDER_TRUNCATED'] },
  { key: 'efficiency', title: '3 · 仓位资金效率', desc: '浮亏相对波动、资金费侵蚀、持仓超时与无趋势占用。', rules: ['POS_MARGIN_EROSION', 'POS_FUNDING_BLEED', 'POS_HOLD_TIMEOUT'] },
  { key: 'execution', title: '4 · 策略执行', desc: '机器人层距/止盈/状态/预算/成交偏离等执行层风险。', rules: ['DCA_LAYER_FIT', 'DCA_TP_FIT', 'DCA_STATE_STUCK', 'DCA_VANISHED', 'DCA_PARAM_DRIFT', 'DCA_ORPHAN', 'DCA_BUDGET', 'DCA_FILL_ANOMALY'] },
  { key: 'liquidity', title: '5 · 市场流动性', desc: '盘口点差、深度与退出冲击；命中时禁止自动平仓。', rules: ['POS_LIQUIDITY_DEGRADE'] },
  { key: 'portfolio', title: '6 · 组合相关性', desc: '单币敞口、板块簇集中度与账户回撤等组合层硬事实。', rules: ['COIN_EXPOSURE', 'CLUSTER_EXPOSURE', 'ACCOUNT_DRAWDOWN'] },
]
const detailRules = computed<HealthRule[]>(() => (detailView.value && Array.isArray(detailView.value.rules) ? detailView.value.rules : []))
const dimensions = computed(() => {
  const all = detailRules.value
  const used = new Set<string>()
  const out = DIMENSIONS.map((d) => {
    const rs = d.rules.map((id) => all.find((r) => r.rule === id)).filter((r): r is HealthRule => !!r)
    rs.forEach((r) => used.add(r.rule))
    return { ...d, rules: rs }
  })
  const rest = all.filter((r) => !used.has(r.rule) && r.tag !== 'DATA')
  if (rest.length) out[3] = { ...out[3], rules: [...out[3].rules, ...rest] }
  return out
})
const dataRules = computed(() => detailRules.value.filter((r) => r.tag === 'DATA' || r.rule === 'POS_PRICE_STALE'))
const worstOfRules = (rs: HealthRule[]): string => {
  const order = ['CRITICAL', 'WARN', 'WATCH', 'UNKNOWN', 'OK']
  let worst = 'OK'
  for (const r of rs) { const l = String(r.level || 'UNKNOWN').toUpperCase(); if (order.indexOf(l) >= 0 && order.indexOf(l) < order.indexOf(worst)) worst = l }
  return rs.length ? worst : 'N/A'
}

function askAction(row: Row, action?: ActionDesc) {
  const a = action || (row.actions && row.actions[0])
  if (!a) return
  pendingRow.value = row; pendingAction.value = a; confirmText.value = ''; forceText.value = ''; forceClose.value = false; note.value = ''; actionError.value = ''; confirmOpen.value = true
}
function closeConfirm() { if (!submitting.value) confirmOpen.value = false }
async function submitAction() {
  const row = pendingRow.value; const a = pendingAction.value; if (!row || !a) return
  actionError.value = ''
  if (confirmText.value.trim() !== a.confirm) { actionError.value = '确认口令不匹配，请输入 ' + a.confirm; return }
  if (a.type === 'close-position' && forceClose.value && forceText.value.trim().toUpperCase() !== 'FORCE') { actionError.value = '使用 force 需要额外输入 FORCE 进行二次确认'; return }
  submitting.value = true
  try {
    if (a.type === 'close-position') {
      await apiPost(EP.strategyHealthDispose(String(row.instId || '')), null, { posSide: row.side || '', confirm: a.confirm, force: forceClose.value ? true : false, operator: operator.value || undefined, note: note.value || undefined })
    } else {
      await apiPost(EP.strategyHealthStopBot(String(row.key)), null, { confirm: a.confirm, operator: operator.value || undefined, note: note.value || undefined })
    }
    actionMessage.value = (a.type === 'close-position' ? '平仓指令已提交：' : '停止机器人指令已提交：') + String(row.title || row.instId || row.key)
    confirmOpen.value = false
    if (selected.value && selected.value.key === row.key) detailOpen.value = false
    await loadList()
  } catch (e) { actionError.value = (e as Error).message || String(e) } finally { submitting.value = false }
}

let timer: number | undefined
onMounted(() => { loadList(); timer = window.setInterval(() => { nowMs.value = Date.now(); loadList() }, 60000) })
onUnmounted(() => { if (timer) window.clearInterval(timer); if (hoverTimer) window.clearTimeout(hoverTimer) })
</script>

<template>
  <section class="orders-health">
    <header class="page-head">
      <div>
        <h2>持仓健康度</h2>
        <p class="muted">只看当前活跃的永续持仓与马丁机器人。健康结论来自最近一轮体检快照；点击一行查看六维风险、数据可信度与收益曲线。</p>
      </div>
      <div class="head-actions">
        <button class="btn" :disabled="loading" @click="loadList">{{ loading ? '刷新中…' : '刷新' }}</button>
        <button class="btn primary" :disabled="runLoading" @click="runNow">{{ runLoading ? '采样中…' : '立即采样' }}</button>
      </div>
    </header>
    <p v-if="runMessage" class="notice ok">{{ runMessage }}</p>
    <p v-if="actionMessage" class="notice ok">{{ actionMessage }}</p>
    <p v-if="error" class="notice err">{{ error }}</p>

    <div class="summary-grid">
      <div class="summary-card"><span>活跃持仓 / 机器人</span><b>{{ items.length }}</b></div>
      <div class="summary-card danger"><span>CRITICAL</span><b>{{ counts.CRITICAL }}</b></div>
      <div class="summary-card warn"><span>WARN</span><b>{{ counts.WARN }}</b></div>
      <div class="summary-card watch"><span>WATCH</span><b>{{ counts.WATCH }}</b></div>
      <div class="summary-card unknown"><span>UNKNOWN / 未覆盖</span><b>{{ counts.UNKNOWN + counts.UNCOVERED }}</b></div>
      <div class="summary-card"><span>OK</span><b>{{ counts.OK }}</b></div>
      <div class="summary-card"><span>名义敞口 USD</span><b>{{ money(totalNotional) }}</b></div>
      <div class="summary-card"><span>浮盈亏 USD</span><b>{{ pnl(totalUnrealized) }}</b></div>
      <div class="summary-card"><span>总盈亏 USD</span><b>{{ pnl(totalPnl) }}</b></div>
    </div>
    <p class="muted small">最近刷新：{{ updatedAt || '—' }} · 每 60 秒自动刷新 · 健康快照可能早于实时行情，请结合“快照年龄”判断</p>

    <div class="filters">
      <label>类型 <select v-model="kindFilter"><option value="all">全部</option><option value="perp">永续合约</option><option value="martingale">马丁机器人</option></select></label>
      <label>级别 <select v-model="levelFilter"><option value="all">全部</option><option v-for="l in ['CRITICAL','WARN','WATCH','UNKNOWN','UNCOVERED','OK']" :key="l" :value="l">{{ levelLabel(l) }}</option></select></label>
      <label>币种 <select v-model="coinFilter"><option value="all">全部</option><option v-for="c in coins" :key="c" :value="c">{{ c }}</option></select></label>
      <label class="check"><input type="checkbox" v-model="onlyActionable"> 仅需处理</label>
      <span class="muted small">显示 {{ filtered.length }} / {{ items.length }} 项</span>
    </div>

    <div class="table-wrap">
      <table>
        <thead><tr>
          <th class="sortable" :class="{ sorted: sortKey === 'kind' }" title="点击排序" @click="toggleSort('kind')">类型 <span class="sort-mark">{{ sortMark('kind') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'name' }" title="点击排序" @click="toggleSort('name')">币种 / 名称 <span class="sort-mark">{{ sortMark('name') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'side' }" title="点击排序" @click="toggleSort('side')">方向 <span class="sort-mark">{{ sortMark('side') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'size' }" title="点击排序" @click="toggleSort('size')">数量 <span class="sort-mark">{{ sortMark('size') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'lever' }" title="点击排序" @click="toggleSort('lever')">杠杆 <span class="sort-mark">{{ sortMark('lever') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'price' }" title="点击排序" @click="toggleSort('price')">开仓价 / 标记价 <span class="sort-mark">{{ sortMark('price') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'openAge' }" title="开仓至今的时长，点击排序" @click="toggleSort('openAge')">开仓时长 <span class="sort-mark">{{ sortMark('openAge') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'stagnation' }" title="距最近一次交易活动的时长，有新成交就重新计时；点击排序" @click="toggleSort('stagnation')">停滞时间 <span class="sort-mark">{{ sortMark('stagnation') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'margin' }" title="点击排序" @click="toggleSort('margin')">保证金 <span class="sort-mark">{{ sortMark('margin') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'notional' }" title="点击排序" @click="toggleSort('notional')">名义 <span class="sort-mark">{{ sortMark('notional') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'upnl' }" title="点击排序" @click="toggleSort('upnl')">浮盈亏 <span class="sort-mark">{{ sortMark('upnl') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'tpnl' }" title="点击排序" @click="toggleSort('tpnl')">总盈亏 <span class="sort-mark">{{ sortMark('tpnl') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'health' }" title="点击排序" @click="toggleSort('health')">健康度 <span class="sort-mark">{{ sortMark('health') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'driver' }" title="点击排序" @click="toggleSort('driver')">驱动因素 <span class="sort-mark">{{ sortMark('driver') }}</span></th>
          <th class="sortable" :class="{ sorted: sortKey === 'age' }" title="点击排序" @click="toggleSort('age')">快照年龄 <span class="sort-mark">{{ sortMark('age') }}</span></th>
          <th>操作</th>
        </tr></thead>
        <tbody>
          <tr v-if="!loading && !sorted.length"><td colspan="16" class="empty">没有符合条件的活跃持仓或机器人</td></tr>
          <tr v-for="row in sorted" :key="row.kind + ':' + row.key" class="row" @click="openDetail(row)" @mouseenter="onRowEnter(row, $event)" @mouseleave="onRowLeave">
            <td>{{ row.kind === 'perp' ? '永续' : '马丁' }}</td>
            <td><span class="mono">{{ row.instId || row.title }}</span><div class="muted small">{{ row.kind === 'martingale' ? row.key : row.side }}</div></td>
            <td>{{ row.side || '—' }}</td>
            <td>{{ szText(row) }}</td>
            <td>{{ leverText(row) }}</td>
            <td>
              {{ px(extra(row, 'openAvgPx')) }} / {{ markPriceText(row) }}
              <div v-if="positionNote(row)" class="muted small">{{ positionNote(row) }}</div>
            </td>
            <td :title="openAgeTitle(row)">{{ openAgeText(row) }}</td>
            <td :title="stagnationTitle(row)"><div>{{ stagnationText(row) }}</div><div v-if="activityTypeOf(row)" class="muted small">{{ activityTypeOf(row) }}</div></td>
            <td>{{ money(row.investedUsd) }}</td>
            <td>{{ money(extra(row, 'notionalUsd')) }}</td>
            <td :class="num(row.unrealizedPnlUsd) !== null && Number(row.unrealizedPnlUsd) < 0 ? 'neg' : 'pos'">{{ pnl(row.unrealizedPnlUsd) }}</td>
            <td :class="num(row.totalPnlUsd) !== null && Number(row.totalPnlUsd) < 0 ? 'neg' : 'pos'">{{ pnl(row.totalPnlUsd) }}</td>
            <td @click.stop>
              <span class="badge" :data-status="levelOf(row)">{{ levelLabel(levelOf(row)) }}</span>
              <span v-if="isStale(row)" class="stale">已过期</span>
              <div v-if="tagsText(row)" class="muted small">{{ tagsText(row) }}</div>
            </td>
            <td>{{ worstTitle(row) }}</td>
            <td :class="{ staleText: isStale(row) }">{{ ageText(row) }}</td>
            <td @click.stop><button class="btn danger sm" @click="askAction(row)">终止订单</button></td>
          </tr>
        </tbody>
      </table>
    </div>

    <div v-if="hoverRow" class="hover-card" :style="hoverStyle">
      <div class="hover-head"><b>{{ hoverRow.kind === 'perp' ? '永续' : '马丁' }} · {{ hoverRow.instId || hoverRow.title }}</b><span class="muted small">{{ hoverRow.side || '' }}</span></div>
      <div v-if="hoverLoading" class="muted small">加载收益曲线…</div>
      <div v-else-if="hoverError" class="small neg">曲线加载失败：{{ hoverError }}</div>
      <div v-else-if="!sparkPoints.length" class="muted small">暂无收益曲线数据</div>
      <template v-else>
        <svg class="spark" viewBox="0 0 260 68" preserveAspectRatio="none">
          <polyline v-if="sparkPoints.length > 1" :points="sparkPolyline" fill="none" :stroke="sparkColor" stroke-width="2" stroke-linejoin="round" stroke-linecap="round" />
          <circle v-else :cx="sparkPoints[0].x" :cy="sparkPoints[0].y" r="3" :fill="sparkColor" />
        </svg>
        <div class="hover-period muted small">采样时段：{{ hoverPeriod }}</div>
        <div class="hover-foot"><span class="muted small">{{ hoverSeries.length }} 个采样点 · 权益曲线</span><b :class="sparkLatest !== null && sparkLatest < 0 ? 'neg' : (sparkLatest !== null && sparkLatest > 0 ? 'pos' : '')">总盈亏 {{ pnl(sparkLatest) }}</b></div>
        <div class="hover-foot"><span class="muted small">最新权益</span><b>{{ money(sparkEquity) }}</b></div>
      </template>
      <div class="muted small">点击行查看详情</div>
    </div>

    <div v-if="detailOpen" class="drawer-mask" @click.self="detailOpen = false">
      <aside class="drawer">
        <header class="drawer-head">
          <div><h3>{{ selected?.kind === 'perp' ? '永续持仓' : '马丁机器人' }} · {{ selected?.instId || selected?.title }}</h3><div class="muted small">{{ selected?.key }}</div></div>
          <button class="btn sm" @click="detailOpen = false">关闭</button>
        </header>
        <div class="drawer-body">
          <p v-if="detailLoading" class="muted">加载详情…</p>
          <p v-if="detailError" class="notice err">详情加载失败：{{ detailError }}</p>
          <div v-if="selected" class="detail-summary">
            <div><span>健康级别</span><b><span class="badge" :data-status="levelOf(selected)">{{ levelLabel(levelOf(selected)) }}</span></b></div>
            <div><span>驱动规则</span><b>{{ worstTitle(selected) }}</b></div>
            <div><span>保证金 / 名义</span><b>{{ money(selected.investedUsd) }} / {{ money(extra(selected, 'notionalUsd')) }}</b></div>
            <div><span>方向 / 数量 / 杠杆</span><b>{{ selected.side || '—' }} · {{ szText(selected) }} · {{ leverText(selected) }}</b></div>
            <div><span>开仓价 / 标记价</span><b>{{ px(extra(selected, 'openAvgPx')) }} / {{ markPriceText(selected) }}</b></div>
            <div><span>浮盈亏</span><b>{{ pnl(selected.unrealizedPnlUsd) }}</b></div>
            <div><span>总盈亏</span><b>{{ pnl(selected.totalPnlUsd) }}</b></div>
            <div><span>开仓时长</span><b :title="openAgeTitle(selected)">{{ openAgeText(selected) }}</b></div>
            <div><span>停滞时间</span><b :title="stagnationTitle(selected)">{{ stagnationText(selected) }}</b></div>
            <div><span>最近交易活动</span><b>{{ lastActivityDetail(selected) }}</b></div>
            <div><span>快照年龄</span><b :class="{ staleText: isStale(selected) }">{{ ageText(selected) }} {{ isStale(selected) ? '（已过期）' : '' }}</b></div>
            <div><span>指纹</span><b class="mono small">{{ h(selected).fingerprint || '—' }}</b></div>
          </div>
          <p v-if="selected && isStale(selected)" class="notice warn">这条健康快照已过期或尚未覆盖，结论可能不代表当前行情；请点“立即采样”后刷新。</p>

          <h4>六维风险</h4>
          <div v-for="d in dimensions" :key="d.key" class="dim-card">
            <div class="dim-head"><b>{{ d.title }}</b><span class="badge" :data-status="worstOfRules(d.rules)">{{ worstOfRules(d.rules) }}</span></div>
            <p class="muted small">{{ d.desc }}</p>
            <p v-if="!d.rules.length" class="muted small">本轮没有该维度规则的状态记录。</p>
            <div v-for="r in d.rules" :key="r.rule" class="rule-row">
              <span class="badge" :data-status="r.level">{{ r.level }}</span>
              <div><b>{{ r.title }}</b><span class="mono small muted"> {{ r.rule }}</span><div class="small muted">标签 {{ r.tag }}<span v-if="r.blocking"> · 阻断开仓</span><span v-if="r.pinned"> · 已人工 pin</span></div></div>
            </div>
          </div>

          <h4>元层 1 · 数据可信覆盖</h4>
          <div class="dim-card">
            <p v-if="!dataRules.length" class="muted small">暂无数据质量规则记录；画像说明：{{ detailView?.profile ? JSON.stringify(detailView.profile) : '—' }}</p>
            <div v-for="r in dataRules" :key="r.rule" class="rule-row"><span class="badge" :data-status="r.level">{{ r.level }}</span><div><b>{{ r.title }}</b><div class="small muted">标签 {{ r.tag }}</div></div></div>
            <p class="muted small">画像 / 阈值来源：{{ detailView?.profile ? JSON.stringify(detailView.profile) : '无' }}</p>
          </div>
          <h4>元层 2 · 结论时效归属</h4>
          <div class="dim-card">
            <div class="kv"><span>体检时间</span><b>{{ timeText(detailView?.lastCheckedAt || h(selected).asOf || h(selected).lastSeenAt) }}</b></div>
            <div class="kv"><span>快照年龄 / 过期</span><b>{{ selected ? ageText(selected) : '—' }} / {{ selected && isStale(selected) ? '是' : '否' }}</b></div>
            <div class="kv"><span>对象归属</span><b>{{ h(selected).objectKind || '—' }} · {{ h(selected).objectId || '—' }}</b></div>
            <div class="kv"><span>指纹</span><b class="mono small">{{ h(selected).fingerprint || '—' }}</b></div>
            <p class="muted small">{{ detailView?.note || '级别与证据来自最近一轮体检，不替代实时风控。' }}</p>
          </div>

          <h4>收益曲线</h4>
          <RunningEquityChart :focus="focus" :points="equityPoints" :loading="equityLoading" :error="equityError" :updated="equityUpdated" :syncing="false" @sync="selected && loadEquity(selected)" @retry="selected && loadEquity(selected)" @close="detailOpen = false" />

          <template v-if="selected && selected.kind === 'martingale'">
            <h4>合约马丁成交明细</h4>
            <div class="dim-card">
              <div v-if="ordersLoading" class="muted small">加载成交明细…</div>
              <div v-else-if="ordersError" class="small neg">
                成交明细加载失败：{{ ordersError }}
                <button class="btn sm" @click="loadOrders(selected)">重试</button>
              </div>
              <div v-else-if="!sortedOrders.length" class="muted small">该机器人暂无子订单记录。</div>
              <template v-else>
                <p class="muted small">共 {{ sortedOrders.length }} 笔子订单，其中已成交 {{ filledOrderCount }} 笔；等待成交的挂单显示为「等待成交」，不计入停滞时间。</p>
                <div class="orders-scroll">
                  <table class="orders-table">
                    <thead><tr><th>周期</th><th>委托时间</th><th>成交时间</th><th>方向</th><th>类型</th><th>状态</th><th>委托价</th><th>成交均价</th><th>数量</th><th>已成交</th><th>手续费</th><th>订单号</th></tr></thead>
                    <tbody>
                      <tr v-for="(o, i) in sortedOrders" :key="String(o.ordId || i)">
                        <td>#{{ orderText(o.cycleId) }}</td>
                        <td>{{ orderTime(o.cTime) }}</td>
                        <td>{{ orderTime(o.fillTime) }}</td>
                        <td :class="orderSideText(o) === '卖出' ? 'neg' : 'pos'">{{ orderSideText(o) }}</td>
                        <td>{{ orderTypeText(o) }}</td>
                        <td>{{ orderStateText(o) }}</td>
                        <td>{{ orderText(o.px) }}</td>
                        <td>{{ orderText(o.avgFillPx) }}</td>
                        <td>{{ orderText(o.sz) }}</td>
                        <td>{{ orderText(o.filledSz) }}</td>
                        <td>{{ orderText(o.fee) }}</td>
                        <td class="mono small">{{ orderText(o.ordId) }}</td>
                      </tr>
                    </tbody>
                  </table>
                </div>
                <p class="muted small">数据来自 OKX 合约马丁子订单接口；价格、数量与手续费以交易所返回为准。</p>
              </template>
            </div>
          </template>

          <div v-if="selected" class="drawer-actions">
            <button class="btn danger" @click="askAction(selected)">终止订单（需二次确认）</button>
          </div>
        </div>
      </aside>
    </div>

    <div v-if="confirmOpen" class="modal-mask" @click.self="closeConfirm">
      <div class="modal">
        <h3>{{ pendingAction?.label }}</h3>
        <p>对象：<b class="mono">{{ pendingRow?.instId || pendingRow?.title }} {{ pendingRow?.side || '' }}</b></p>
        <p class="notice warn">{{ pendingAction?.note }}</p>
        <p v-if="pendingAction?.type === 'close-position'" class="small">强平底线不可绕过；force 只绕过流动性闸。请确认这是你明确要终止的仓位。</p>
        <label class="field">确认口令
          <input v-model="confirmText" :placeholder="pendingAction?.confirm" autocomplete="off" />
        </label>
        <p class="muted small">请输入 <code>{{ pendingAction?.confirm }}</code> 以继续。</p>
        <label v-if="pendingAction?.type === 'close-position'" class="check"><input type="checkbox" v-model="forceClose"> 流动性闸门命中时强制平仓（force，高风险）</label>
        <label v-if="pendingAction?.type === 'close-position' && forceClose" class="field">force 二次确认<input v-model="forceText" placeholder="输入 FORCE" autocomplete="off" /></label>
        <label class="field">操作人（可选）<input v-model="operator" placeholder="例如 manual" /></label>
        <label class="field">备注（可选）<input v-model="note" placeholder="为什么终止这笔仓位" /></label>
        <p v-if="actionError" class="notice err">{{ actionError }}</p>
        <div class="modal-actions"><button class="btn" :disabled="submitting" @click="closeConfirm">取消</button><button class="btn danger" :disabled="submitting" @click="submitAction">{{ submitting ? '提交中…' : '确认终止' }}</button></div>
      </div>
    </div>
  </section>
</template>

<style scoped>
.orders-health { padding: var(--space-4, 16px); display: flex; flex-direction: column; gap: 12px; }
.page-head { display: flex; justify-content: space-between; gap: 16px; align-items: flex-start; flex-wrap: wrap; }
.page-head h2 { margin: 0 0 4px; }
.head-actions { display: flex; gap: 8px; }
.muted { color: var(--text-muted, #8a94a6); } .small { font-size: 12px; } .mono { font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.notice { padding: 8px 12px; border-radius: 6px; margin: 0; font-size: 13px; } .notice.ok { background: rgba(34,197,94,.12); } .notice.warn { background: rgba(245,158,11,.14); } .notice.err { background: rgba(239,68,68,.14); color: #f87171; }
.summary-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(130px, 1fr)); gap: 10px; }
.summary-card { border: 1px solid var(--border, #2a3140); border-radius: 8px; padding: 10px 12px; display: flex; flex-direction: column; gap: 4px; } .summary-card span { font-size: 12px; color: var(--text-muted, #8a94a6); } .summary-card b { font-size: 20px; }
.summary-card.danger b { color: #f87171; } .summary-card.warn b { color: #fbbf24; } .summary-card.watch b { color: #facc15; } .summary-card.unknown b { color: #94a3b8; }
.filters { display: flex; gap: 14px; align-items: center; flex-wrap: wrap; font-size: 13px; } .filters select { margin-left: 4px; } .check { display: inline-flex; align-items: center; gap: 4px; }
.table-wrap { overflow-x: auto; border: 1px solid var(--border, #2a3140); border-radius: 8px; }
table th.sortable { cursor: pointer; user-select: none; } table th.sortable:hover { color: var(--text, #e2e8f0); } table th.sorted .sort-mark { opacity: 1; color: #60a5fa; } .sort-mark { font-size: 10px; opacity: .55; }
.hover-card { position: fixed; z-index: 80; width: 280px; background: var(--bg, #10151f); border: 1px solid var(--border, #2a3140); border-radius: 8px; padding: 10px; pointer-events: none; box-shadow: 0 8px 24px rgba(0,0,0,.45); display: flex; flex-direction: column; gap: 6px; }
.hover-head { display: flex; justify-content: space-between; gap: 8px; } .hover-foot { display: flex; justify-content: space-between; align-items: center; gap: 8px; } .spark { width: 100%; height: 68px; display: block; } .hover-period { line-height: 1.35; word-break: break-word; }
.orders-scroll { overflow-x: auto; border: 1px solid var(--border, #2a3140); border-radius: 6px; }
.orders-table { width: 100%; border-collapse: collapse; font-size: 12px; }
.orders-table th, .orders-table td { padding: 6px 8px; border-bottom: 1px solid var(--border, #2a3140); text-align: left; white-space: nowrap; }
.orders-table th { font-weight: 600; color: var(--text-muted, #8a94a6); background: rgba(148,163,184,.05); }
.orders-table tr:last-child td { border-bottom: none; }
table { width: 100%; border-collapse: collapse; font-size: 13px; } th, td { padding: 8px 10px; border-bottom: 1px solid var(--border, #2a3140); text-align: left; vertical-align: top; white-space: nowrap; } th { font-weight: 600; color: var(--text-muted, #8a94a6); } tr.row { cursor: pointer; } tr.row:hover { background: rgba(148,163,184,.08); } .empty { text-align: center; padding: 24px; color: var(--text-muted, #8a94a6); }
.badge { display: inline-block; padding: 2px 8px; border-radius: 999px; font-size: 11px; font-weight: 700; border: 1px solid currentColor; }
.badge[data-status="OK"] { color: #4ade80; } .badge[data-status="UNKNOWN"] { color: #94a3b8; } .badge[data-status="WATCH"] { color: #facc15; } .badge[data-status="WARN"] { color: #fb923c; } .badge[data-status="CRITICAL"] { color: #f87171; background: rgba(239,68,68,.12); } .badge[data-status="UNCOVERED"] { color: #a8a29e; border-style: dashed; } .badge[data-status="N/A"] { color: #64748b; }
.stale { color: #fb923c; font-size: 11px; margin-left: 4px; } .staleText { color: #fb923c; } .pos { color: #4ade80; } .neg { color: #f87171; }
.btn { padding: 6px 12px; border-radius: 6px; border: 1px solid var(--border, #3a4354); background: transparent; color: inherit; cursor: pointer; font-size: 13px; } .btn.primary { background: #2563eb; border-color: #2563eb; color: #fff; } .btn.danger { border-color: #ef4444; color: #f87171; } .btn.danger:hover { background: rgba(239,68,68,.15); } .btn.sm { padding: 3px 8px; font-size: 12px; } .btn:disabled { opacity: .5; cursor: not-allowed; }
.drawer-mask { position: fixed; inset: 0; background: rgba(0,0,0,.45); z-index: 60; display: flex; justify-content: flex-end; }
.drawer { width: min(760px, 100vw); height: 100%; overflow-y: auto; background: var(--bg, #10151f); border-left: 1px solid var(--border, #2a3140); padding: 16px; box-sizing: border-box; }
.drawer-head { display: flex; justify-content: space-between; align-items: flex-start; gap: 12px; margin-bottom: 12px; } .drawer-head h3 { margin: 0; } .drawer-body { display: flex; flex-direction: column; gap: 10px; } .drawer-body h4 { margin: 10px 0 0; }
.detail-summary { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 8px; } .detail-summary > div { border: 1px solid var(--border, #2a3140); border-radius: 6px; padding: 8px; display: flex; flex-direction: column; gap: 3px; } .detail-summary span { font-size: 11px; color: var(--text-muted, #8a94a6); }
.dim-card { border: 1px solid var(--border, #2a3140); border-radius: 8px; padding: 10px; display: flex; flex-direction: column; gap: 6px; } .dim-head { display: flex; justify-content: space-between; align-items: center; } .rule-row { display: flex; gap: 8px; align-items: flex-start; padding: 4px 0; } .rule-row .badge { flex: 0 0 auto; } .kv { display: flex; justify-content: space-between; gap: 12px; font-size: 13px; }
.drawer-actions { margin: 12px 0 24px; display: flex; justify-content: flex-end; }
.modal-mask { position: fixed; inset: 0; background: rgba(0,0,0,.55); z-index: 70; display: flex; align-items: center; justify-content: center; padding: 16px; } .modal { width: min(520px, 100%); background: var(--bg, #10151f); border: 1px solid var(--border, #2a3140); border-radius: 10px; padding: 18px; display: flex; flex-direction: column; gap: 10px; } .modal h3 { margin: 0; } .field { display: flex; flex-direction: column; gap: 4px; font-size: 13px; } .field input { padding: 6px 8px; border-radius: 6px; border: 1px solid var(--border, #3a4354); background: transparent; color: inherit; } .modal-actions { display: flex; justify-content: flex-end; gap: 8px; margin-top: 6px; }
</style>
