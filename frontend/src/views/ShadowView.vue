<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { fmtInt, fmtMoney, fmtNum, isNil } from '../lib/format'
import { useUiStore } from '../stores/ui'
import { usePolling } from '../composables/usePolling'
import DataTable from '../components/DataTable.vue'
import MetricStrip from '../components/MetricStrip.vue'
import StateBlock from '../components/StateBlock.vue'
import CopyOpenDialog from './shadow/CopyOpenDialog.vue'
import {
  SHADOW_CASH_LIMIT,
  SHADOW_CURVE_LIMIT,
  SHADOW_EXEC_LIMIT,
  SHADOW_POLL_MS,
  SHADOW_SNAPSHOT_SHOW,
  SHADOW_TRADES_LIMIT,
  buildEquityPath,
  fmtRatioPct,
  shadowCashCols,
  shadowExecutionCols,
  shadowHealthCols,
  shadowOverviewCards,
  shadowPortfolioCols,
  shadowPositionCols,
  shadowTradeCols,
  timeText
} from './shadow/logic'

const ui = useUiStore()
const auto = ref(true)
const refreshing = ref(false)
const ticking = ref(false)
const closing = ref(false)
const resetting = ref(false)
const copyOpen = ref(false)

const overview = ref<any>(null)
const overviewError = ref('')
const curve = ref<any[]>([])
const curveInitial = ref<number | null>(null)
const curveError = ref('')
const curveLoading = ref(false)
const range = ref<'1h' | '24h' | '7d' | '30d' | 'all'>('24h')
const rangeOptions: Array<{ key: '1h' | '24h' | '7d' | '30d' | 'all'; label: string }> = [
  { key: '1h', label: '1 小时' },
  { key: '24h', label: '24 小时' },
  { key: '7d', label: '7 天' },
  { key: '30d', label: '30 天' },
  { key: 'all', label: '全部' }
]
const snapshots = ref<any[]>([])

const activeTab = ref<'positions' | 'trades' | 'executions' | 'cash'>('positions')

/* 当前持仓 */
const posInst = ref('')
const posSide = ref('')
const posPage = ref(1)
const posTotal = ref(0)
const posRows = ref<any[]>([])
const posLoading = ref(false)
const posError = ref('')
const POS_PAGE_SIZE = 10

/* 交易记录 */
const tradeStatus = ref('')
const tradeInst = ref('')
const tradeSide = ref('')
const tradeOwner = ref('')
const tradeKeyword = ref('')
const tradePage = ref(1)
const tradeTotal = ref(0)
const tradeRows = ref<any[]>([])
const tradeLoading = ref(false)
const tradeError = ref('')

/* 订单明细 */
const execAction = ref('')
const execInst = ref('')
const execKeyword = ref('')
const execPage = ref(1)
const execTotal = ref(0)
const execRows = ref<any[]>([])
const execLoading = ref(false)
const execError = ref('')

/* 资金流水 */
const cashType = ref('')
const cashTradeId = ref('')
const cashPage = ref(1)
const cashTotal = ref(0)
const cashRows = ref<any[]>([])
const cashLoading = ref(false)
const cashError = ref('')

const posCols = shadowPositionCols()
const tradeCols = shadowTradeCols()
const execCols = shadowExecutionCols()
const cashCols = shadowCashCols()
const pfCols = shadowPortfolioCols()
const hlCols = shadowHealthCols()

function errText(err: any): string {
  if (!err) return '未知错误'
  if (typeof err === 'string') return err
  return err.message ? String(err.message) : '未知错误'
}

function compactParams(obj: Record<string, any>): Record<string, string> {
  const out: Record<string, string> = {}
  for (const k of Object.keys(obj)) {
    const v = obj[k]
    if (v !== undefined && v !== null && String(v).trim() !== '') out[k] = String(v).trim()
  }
  return out
}

function pageCount(total: number, size: number): number {
  return Math.max(1, Math.ceil((Number(total) || 0) / size))
}

async function loadOverview(): Promise<void> {
  overviewError.value = ''
  try {
    const data = await apiGet<any>(EP.strategyShadowOverview)
    overview.value = data || null
  } catch (err: any) {
    overviewError.value = errText(err)
  }
}

async function loadCurve(): Promise<void> {
  curveLoading.value = true
  curveError.value = ''
  try {
    const data = await apiGet<any>(EP.strategyShadowEquityCurve, { range: range.value, maxPoints: SHADOW_CURVE_LIMIT })
    const items = data && Array.isArray(data.items) ? data.items : []
    curve.value = items.filter((p: any) => p && isFinite(Number(p.equityUsd)))
    const init = data && data.initialCapitalUsd
    curveInitial.value = isNil(init) ? null : Number(init)
  } catch (err: any) {
    curveError.value = errText(err)
  } finally {
    curveLoading.value = false
  }
}

async function loadSnapshots(): Promise<void> {
  try {
    const rows = await apiGet<any[]>(EP.strategyShadowPortfolio, { limit: SHADOW_SNAPSHOT_SHOW })
    snapshots.value = Array.isArray(rows) ? rows : []
  } catch {
    snapshots.value = []
  }
}

async function loadPositions(): Promise<void> {
  posLoading.value = true
  posError.value = ''
  try {
    const res = await apiGet<any>(EP.strategyShadowTrades, compactParams({
      status: 'OPEN', instId: posInst.value, side: posSide.value,
      limit: POS_PAGE_SIZE, offset: (posPage.value - 1) * POS_PAGE_SIZE
    }))
    posRows.value = res && Array.isArray(res.items) ? res.items : []
    posTotal.value = Number(res?.total ?? 0)
  } catch (err: any) {
    posError.value = errText(err)
  } finally {
    posLoading.value = false
  }
}

async function loadTrades(): Promise<void> {
  tradeLoading.value = true
  tradeError.value = ''
  try {
    const res = await apiGet<any>(EP.strategyShadowTrades, compactParams({
      status: tradeStatus.value, instId: tradeInst.value, side: tradeSide.value,
      ownerKey: tradeOwner.value, keyword: tradeKeyword.value,
      limit: SHADOW_TRADES_LIMIT, offset: (tradePage.value - 1) * SHADOW_TRADES_LIMIT
    }))
    tradeRows.value = res && Array.isArray(res.items) ? res.items : []
    tradeTotal.value = Number(res?.total ?? 0)
  } catch (err: any) {
    tradeError.value = errText(err)
  } finally {
    tradeLoading.value = false
  }
}

async function loadExecutions(): Promise<void> {
  execLoading.value = true
  execError.value = ''
  try {
    const res = await apiGet<any>(EP.strategyShadowExecutions, compactParams({
      action: execAction.value, instId: execInst.value, keyword: execKeyword.value,
      limit: SHADOW_EXEC_LIMIT, offset: (execPage.value - 1) * SHADOW_EXEC_LIMIT
    }))
    execRows.value = res && Array.isArray(res.items) ? res.items : []
    execTotal.value = Number(res?.total ?? 0)
  } catch (err: any) {
    execError.value = errText(err)
  } finally {
    execLoading.value = false
  }
}

async function loadCash(): Promise<void> {
  cashLoading.value = true
  cashError.value = ''
  try {
    const res = await apiGet<any>(EP.strategyShadowCashLedger, compactParams({
      entryType: cashType.value, tradeId: cashTradeId.value,
      limit: SHADOW_CASH_LIMIT, offset: (cashPage.value - 1) * SHADOW_CASH_LIMIT
    }))
    cashRows.value = res && Array.isArray(res.items) ? res.items : []
    cashTotal.value = Number(res?.total ?? 0)
  } catch (err: any) {
    cashError.value = errText(err)
  } finally {
    cashLoading.value = false
  }
}

async function loadAll(showToast = false): Promise<void> {
  if (showToast) refreshing.value = true
  await Promise.all([
    loadOverview(), loadCurve(), loadSnapshots(), loadPositions(),
    loadTrades(), loadExecutions(), loadCash()
  ])
  if (showToast) {
    refreshing.value = false
    const failed = overviewError.value || curveError.value || posError.value || tradeError.value || execError.value || cashError.value
    ui.toast(failed ? '刷新完成，但有接口失败' : '影子数据已刷新', failed ? 'err' : 'ok')
  }
}

/* 轮询：5 秒静默刷新，隐藏页面时自动暂停 */
usePolling(() => loadAll(false), SHADOW_POLL_MS, { enabled: auto })

/* 筛选或翻页时只刷新对应标签页 */
watch([posInst, posSide], () => {
  if (posPage.value !== 1) posPage.value = 1
  else void loadPositions()
})
watch(posPage, () => void loadPositions())
watch([tradeStatus, tradeInst, tradeSide, tradeOwner, tradeKeyword], () => {
  if (tradePage.value !== 1) tradePage.value = 1
  else void loadTrades()
})
watch(tradePage, () => void loadTrades())
watch([execAction, execInst, execKeyword], () => {
  if (execPage.value !== 1) execPage.value = 1
  else void loadExecutions()
})
watch(execPage, () => void loadExecutions())
watch([cashType, cashTradeId], () => {
  if (cashPage.value !== 1) cashPage.value = 1
  else void loadCash()
})
watch(cashPage, () => void loadCash())
watch(range, () => void loadCurve())

/* ---- 头部指标与状态 ---- */
const metrics = computed(() => shadowOverviewCards(overview.value || {}))
const latestHealth = computed<any[]>(() => overview.value && Array.isArray(overview.value.latestHealth) ? overview.value.latestHealth : [])
const scheduler = computed(() => latestHealth.value.find((it: any) => it && it.rule === 'SHADOW_SCHEDULER'))
const engineText = computed(() => {
  const level = scheduler.value?.level
  return level === 'OK' ? '引擎正常' : level === 'WARN' ? '引擎警告' : level === 'FAIL' ? '引擎异常' : '引擎待核实'
})
const engineTone = computed(() => scheduler.value?.level === 'OK' ? 'good' : scheduler.value?.level === 'FAIL' ? 'bad' : 'warn')
const tickNote = computed(() => overview.value && !isNil(overview.value.lastTickNote) ? String(overview.value.lastTickNote) : '—')
const lastTickText = computed(() => overview.value?.lastTickAtMs ? timeText(overview.value.lastTickAtMs) : '暂无推进')
const totalPnlText = computed(() => {
  const o = overview.value || {}
  const n = Number(o.totalPnlUsd)
  if (isNil(o.totalPnlUsd) || !isFinite(n)) return '—'
  return (n > 0 ? '+' : '') + fmtMoney(n) + ' USD（' + (n > 0 ? '+' : '') + Number(o.returnPct || 0).toFixed(2) + '%）'
})
const totalPnlTone = computed(() => {
  const n = Number(overview.value?.totalPnlUsd)
  return n > 0 ? 'val-pos' : n < 0 ? 'val-neg' : ''
})

/* 手动平仓冷却：优先读取 overview.reentryBlocks，回退到最近平仓记录 */
const cooldowns = computed<Array<{ instId: string; until: number }>>(() => {
  const now = Date.now()
  const fromOverview = overview.value && Array.isArray(overview.value.reentryBlocks) ? overview.value.reentryBlocks : []
  const list: Array<{ instId: string; until: number }> = []
  const seen = new Set<string>()
  for (const b of fromOverview) {
    if (!b || !b.instId) continue
    const until = Number(b.reentryBlockedUntil ? Date.parse(b.reentryBlockedUntil) : b.untilMs)
    if (isFinite(until) && until > now) { list.push({ instId: String(b.instId), until }); seen.add(String(b.instId)) }
  }
  for (const row of tradeRows.value.concat(posRows.value)) {
    if (!row || !row.instId || !row.reentryBlockedUntil || seen.has(String(row.instId))) continue
    const until = Date.parse(row.reentryBlockedUntil)
    if (isFinite(until) && until > now) { list.push({ instId: String(row.instId), until }); seen.add(String(row.instId)) }
  }
  return list
})

/* ---- 权益曲线（SVG，原生 title + 悬浮提示） ---- */
const CHART_W = 680
const CHART_H = 230
const PAD_Y = 12
const chart = computed(() => buildEquityPath(curve.value, CHART_W, CHART_H, curveInitial.value))
const hoverIdx = ref<number | null>(null)
const hoverPoint = computed(() => {
  if (!chart.value || hoverIdx.value === null) return null
  return chart.value.coords[hoverIdx.value] || null
})
const tooltip = computed(() => {
  const c = hoverPoint.value
  if (!c) return null
  const w = 172
  const h = 48
  const left = c.x > CHART_W * 0.62
  const x = Math.max(4, Math.min(CHART_W - w - 4, left ? c.x - w - 10 : c.x + 10))
  const y = Math.max(4, Math.min(CHART_H - h - 4, c.y - h - 8))
  return { x, y, w, h, row: c.row }
})
const yTicks = computed(() => {
  const c = chart.value
  if (!c) return []
  const min = c.extent.min
  const max = c.extent.max
  const span = max - min || 1
  return [0, 0.25, 0.5, 0.75, 1].map(t => {
    const v = min + span * t
    const y = PAD_Y + (CHART_H - PAD_Y * 2) - t * (CHART_H - PAD_Y * 2)
    return { v, y, text: fmtMoney(v) }
  })
})
const initialY = computed(() => {
  const c = chart.value
  if (!c || curveInitial.value === null || !isFinite(curveInitial.value)) return null
  const span = c.extent.max - c.extent.min || 1
  return PAD_Y + (CHART_H - PAD_Y * 2) - ((curveInitial.value - c.extent.min) / span) * (CHART_H - PAD_Y * 2)
})
const xLabels = computed(() => {
  const coords = chart.value?.coords || []
  if (!coords.length) return []
  const marks = coords.length === 1 ? [0] : [0, Math.floor((coords.length - 1) / 2), coords.length - 1]
  return marks.map(i => ({ x: coords[i].x, text: timeText(coords[i].row.tsMs) }))
})
const curveSummary = computed(() => {
  const rows = curve.value
  if (!rows.length) return '当前范围内暂无快照'
  const first = Number(rows[0].equityUsd)
  const last = Number(rows[rows.length - 1].equityUsd)
  const diff = last - first
  return rows.length + ' 个采样点 · ' + timeText(rows[0].tsMs) + ' 至 ' + timeText(rows[rows.length - 1].tsMs) +
    ' · 区间变化 ' + (diff > 0 ? '+' : '') + fmtMoney(diff) + ' USD'
})
function onChartMove(e: MouseEvent): void {
  const c = chart.value
  if (!c || !c.coords.length) return
  const svg = e.currentTarget as SVGSVGElement
  const rect = svg.getBoundingClientRect()
  if (!rect.width) return
  const x = (e.clientX - rect.left) / rect.width * CHART_W
  let best = 0
  let bestDist = Infinity
  for (let i = 0; i < c.coords.length; i++) {
    const d = Math.abs(c.coords[i].x - x)
    if (d < bestDist) { bestDist = d; best = i }
  }
  hoverIdx.value = best
}

const tabs = computed(() => [
  { key: 'positions' as const, label: '当前持仓', count: posTotal.value },
  { key: 'trades' as const, label: '交易记录', count: tradeTotal.value },
  { key: 'executions' as const, label: '订单明细', count: execTotal.value },
  { key: 'cash' as const, label: '资金流水', count: cashTotal.value }
])

const snapshotRows = computed(() => snapshots.value.slice(0, SHADOW_SNAPSHOT_SHOW))

/* ---- 操作 ---- */
async function refreshNow(): Promise<void> {
  if (refreshing.value) return
  await loadAll(true)
}

async function tickNow(): Promise<void> {
  if (ticking.value) return
  ticking.value = true
  try {
    await apiPost<any>(EP.strategyShadowTick, {})
    ui.toast('已推进一轮影子引擎', 'ok')
    await loadAll(false)
  } catch (err: any) {
    ui.toast('推进失败：' + errText(err), 'err')
  } finally {
    ticking.value = false
  }
}

async function onTableClick(e: MouseEvent): Promise<void> {
  const target = (e.target as HTMLElement | null)?.closest?.('[data-shadow-close]') as HTMLElement | null
  if (!target) return
  const id = target.getAttribute('data-shadow-close')
  if (!id) return
  if (typeof window !== 'undefined' && !window.confirm('确定平掉这笔影子持仓吗？')) return
  if (closing.value) return
  closing.value = true
  try {
    const res = await apiPost<any>(EP.strategyShadowClose(id), {})
    const pnl = res && !isNil(res.realizedPnlUsd) ? res.realizedPnlUsd : res?.unrealizedPnl
    ui.toast('已平仓，实际净盈亏 ' + (isNil(pnl) ? '—' : fmtMoney(pnl) + ' USD'), 'ok')
    await loadAll(false)
  } catch (err: any) {
    ui.toast('平仓失败：' + errText(err), 'err')
  } finally {
    closing.value = false
  }
}

async function closeAll(): Promise<void> {
  if (closing.value) return
  if (typeof window !== 'undefined' && !window.confirm('确定全部平掉当前所有影子持仓吗？平仓后该合约将进入再入场冷却。')) return
  closing.value = true
  try {
    const res = await apiPost<any>(EP.strategyShadowCloseAll, {})
    const closed = Number(res?.closed ?? 0)
    const skipped = Number(res?.skipped ?? 0)
    ui.toast('全部平仓完成：已平 ' + closed + ' 笔' + (skipped ? '，跳过 ' + skipped + ' 笔' : ''), skipped ? 'warn' : 'ok')
    await loadAll(false)
  } catch (err: any) {
    ui.toast('全部平仓失败：' + errText(err), 'err')
  } finally {
    closing.value = false
  }
}

async function resetLedger(): Promise<void> {
  if (resetting.value) return
  if (typeof window !== 'undefined' && !window.confirm('确定重置影子账本吗？将清空影子持仓、订单与流水，并把账户恢复为初始资金。')) return
  resetting.value = true
  try {
    await apiPost<any>(EP.strategyShadowResetLedger, {})
    ui.toast('影子账本已重置', 'ok')
    await loadAll(false)
  } catch (err: any) {
    ui.toast('重置失败：' + errText(err), 'err')
  } finally {
    resetting.value = false
  }
}

async function resumeReentry(instId: string): Promise<void> {
  try {
    await apiPost<any>(EP.strategyShadowReentryResume + '?instId=' + encodeURIComponent(instId), {})
    ui.toast(instId + ' 已恢复自动再入场', 'ok')
    await loadAll(false)
  } catch (err: any) {
    ui.toast('恢复失败：' + errText(err), 'err')
  }
}

function onOpened(res: any): void {
  const px = res?.position?.entryPx ?? res?.entryPx
  ui.toast('已写入影子账本' + (isNil(px) ? '' : '，开仓价 ' + fmtNum(px)), 'ok')
  void loadAll(false)
}
</script>

<template>
  <div class="shadow-page">
    <header class="shadow-head">
      <div>
        <h2>影子账本</h2>
        <p class="sub">单账户模拟交易 · 记录策略与手动复制的开平仓、费用、资金费与已实现盈亏，不向 OKX 发单</p>
      </div>
      <div class="head-actions">
        <span class="engine-pill" :data-tone="engineTone" data-role="engine-status">{{ engineText }}</span>
        <label class="auto-toggle"><input v-model="auto" type="checkbox" data-action="auto-toggle" /> 自动刷新</label>
        <button class="btn" type="button" :disabled="refreshing" data-action="refresh" @click="refreshNow">{{ refreshing ? '刷新中…' : '刷新' }}</button>
        <button class="btn" type="button" :disabled="ticking" data-action="tick" @click="tickNow">{{ ticking ? '推进中…' : '立即推进' }}</button>
        <button class="btn btn-primary" type="button" data-action="copy-open" @click="copyOpen = true">复制开仓</button>
        <button class="btn btn-danger" type="button" :disabled="closing || !posTotal" data-action="close-all" @click="closeAll">全部平仓</button>
        <button class="btn" type="button" :disabled="resetting" data-action="reset-ledger" @click="resetLedger">{{ resetting ? '重置中…' : '重置账本' }}</button>
      </div>
    </header>

    <div v-if="overviewError" class="alert danger" data-role="overview-error">
      概览加载失败：{{ overviewError }}
      <button class="btn btn-xs" type="button" @click="loadOverview">重试</button>
    </div>
    <div v-if="overview && overview.warning" class="alert warn" data-role="ledger-warning">{{ overview.warning }}</div>

    <div v-if="cooldowns.length" class="alert warn cooldown-bar" data-role="reentry-cooldowns">
      <span>手动平仓冷却中，到期前不会自动再开仓：</span>
      <span v-for="c in cooldowns" :key="c.instId" class="cooldown-item">
        <strong class="mono">{{ c.instId }}</strong> 至 {{ timeText(c.until) }}
        <button class="btn btn-xs" type="button" data-action="resume-reentry" :data-inst="c.instId" @click="resumeReentry(c.instId)">恢复再入场</button>
      </span>
    </div>

    <MetricStrip :items="metrics" />

    <section class="card chart-card">
      <div class="card-head">
        <div>
          <h3>权益曲线</h3>
          <p class="sub">{{ curveSummary }}</p>
        </div>
        <div class="range-group" role="group" aria-label="权益曲线时间范围">
          <button
            v-for="opt in rangeOptions"
            :key="opt.key"
            type="button"
            class="btn btn-xs"
            :class="{ 'btn-primary': range === opt.key }"
            :data-range="opt.key"
            :aria-pressed="range === opt.key ? 'true' : 'false'"
            @click="range = opt.key"
          >{{ opt.label }}</button>
        </div>
      </div>
      <div v-if="curveError" class="alert danger" data-role="curve-error">权益曲线加载失败：{{ curveError }}</div>
      <div v-else-if="!chart" class="chart-empty">
        <StateBlock kind="empty" :text="curveLoading ? '正在加载权益曲线…' : '当前时间范围内暂无组合快照，开仓、加仓、平仓或等待定时采样后会出现数据点'" />
      </div>
      <div v-else class="chart-wrap">
        <svg
          class="equity-svg"
          :viewBox="'0 0 ' + CHART_W + ' ' + CHART_H"
          role="img"
          aria-label="影子账户权益曲线"
          data-role="equity-chart"
          @mousemove="onChartMove"
          @mouseleave="hoverIdx = null"
        >
          <defs>
            <linearGradient id="shadowEquityFill" x1="0" y1="0" x2="0" y2="1">
              <stop offset="0%" stop-color="#3b82f6" stop-opacity="0.22" />
              <stop offset="100%" stop-color="#3b82f6" stop-opacity="0.01" />
            </linearGradient>
          </defs>
          <g class="grid">
            <line v-for="t in yTicks" :key="t.y" :x1="0" :x2="CHART_W" :y1="t.y" :y2="t.y" stroke="currentColor" stroke-opacity="0.12" />
            <text v-for="t in yTicks" :key="'l' + t.y" :x="4" :y="t.y - 3" class="axis-text">{{ t.text }}</text>
          </g>
          <line
            v-if="initialY !== null"
            :x1="0" :x2="CHART_W" :y1="initialY" :y2="initialY"
            class="initial-line" stroke="#f59e0b" stroke-width="1.2" stroke-dasharray="5 4"
          />
          <text v-if="initialY !== null" :x="CHART_W - 4" :y="initialY - 4" text-anchor="end" class="initial-label">初始资金 {{ fmtMoney(curveInitial) }}</text>
          <path :d="chart.area" fill="url(#shadowEquityFill)" />
          <path :d="chart.line" fill="none" stroke="#3b82f6" stroke-width="2" stroke-linejoin="round" stroke-linecap="round" />
          <circle
            v-for="(c, i) in chart.coords"
            :key="i"
            :cx="c.x" :cy="c.y" :r="hoverIdx === i ? 4 : 1.8"
            :fill="hoverIdx === i ? '#1d4ed8' : '#3b82f6'"
            class="equity-point"
          ><title>{{ timeText(c.row.tsMs) }} · 权益 {{ fmtMoney(c.row.equityUsd) }} USD · 可用 {{ fmtMoney(c.row.availableUsd) }} USD</title></circle>
          <line v-if="hoverPoint" :x1="hoverPoint.x" :x2="hoverPoint.x" :y1="PAD_Y" :y2="CHART_H - PAD_Y" stroke="#64748b" stroke-opacity="0.35" stroke-dasharray="3 3" />
          <g v-if="tooltip" class="tooltip">
            <rect :x="tooltip.x" :y="tooltip.y" :width="tooltip.w" :height="tooltip.h" rx="6" fill="#0f172a" fill-opacity="0.92" />
            <text :x="tooltip.x + 10" :y="tooltip.y + 18" fill="#e2e8f0" font-size="11">{{ timeText(tooltip.row.tsMs) }}</text>
            <text :x="tooltip.x + 10" :y="tooltip.y + 36" fill="#93c5fd" font-size="12">权益 {{ fmtMoney(tooltip.row.equityUsd) }} USD</text>
          </g>
          <g v-for="(l, i) in xLabels" :key="'x' + i">
            <text :x="l.x" :y="CHART_H - 1" :text-anchor="i === 0 ? 'start' : i === xLabels.length - 1 ? 'end' : 'middle'" class="axis-text">{{ l.text }}</text>
          </g>
        </svg>
      </div>
    </section>

    <section class="card tabs-card">
      <nav class="shadow-tabs" role="tablist" aria-label="影子账本明细">
        <button
          v-for="t in tabs"
          :key="t.key"
          type="button"
          role="tab"
          class="tab-btn"
          :class="{ active: activeTab === t.key }"
          :data-tab="t.key"
          :aria-selected="activeTab === t.key ? 'true' : 'false'"
          @click="activeTab = t.key"
        >{{ t.label }} <span class="tab-count">{{ fmtInt(t.count) }}</span></button>
      </nav>

      <!-- 当前持仓 -->
      <div v-if="activeTab === 'positions'" class="tab-panel" data-panel="positions">
        <div class="filters">
          <label>合约 <input v-model="posInst" type="text" placeholder="如 BTC-USDT-SWAP" data-filter="pos-inst" /></label>
          <label>方向
            <select v-model="posSide" data-filter="pos-side">
              <option value="">全部</option>
              <option value="long">做多</option>
              <option value="short">做空</option>
            </select>
          </label>
        </div>
        <div v-if="posError" class="alert danger" data-role="positions-error">持仓加载失败：{{ posError }} <button class="btn btn-xs" type="button" @click="loadPositions">重试</button></div>
        <div @click="onTableClick">
          <DataTable :cols="posCols" :rows="posRows" :empty-text="posLoading ? '加载中…' : '当前没有持仓'" caption="影子当前持仓" />
        </div>
        <div class="pager">
          <span>共 {{ fmtInt(posTotal) }} 笔 · 第 {{ posPage }} / {{ pageCount(posTotal, POS_PAGE_SIZE) }} 页</span>
          <button class="btn btn-xs" type="button" data-action="pos-prev" :disabled="posPage <= 1" @click="posPage--">上一页</button>
          <button class="btn btn-xs" type="button" data-action="pos-next" :disabled="posPage >= pageCount(posTotal, POS_PAGE_SIZE)" @click="posPage++">下一页</button>
        </div>
      </div>

      <!-- 交易记录 -->
      <div v-else-if="activeTab === 'trades'" class="tab-panel" data-panel="trades">
        <div class="filters">
          <label>状态
            <select v-model="tradeStatus" data-filter="trade-status">
              <option value="">全部</option>
              <option value="OPEN">持仓中</option>
              <option value="CLOSED">已平仓</option>
            </select>
          </label>
          <label>合约 <input v-model="tradeInst" type="text" placeholder="如 ETH-USDT-SWAP" data-filter="trade-inst" /></label>
          <label>方向
            <select v-model="tradeSide" data-filter="trade-side">
              <option value="">全部</option>
              <option value="long">做多</option>
              <option value="short">做空</option>
            </select>
          </label>
          <label>来源 <input v-model="tradeOwner" type="text" placeholder="manual / strategy:1" data-filter="trade-owner" /></label>
          <label>关键词 <input v-model="tradeKeyword" type="text" placeholder="合约或平仓原因" data-filter="trade-keyword" /></label>
        </div>
        <div v-if="tradeError" class="alert danger" data-role="trades-error">交易记录加载失败：{{ tradeError }} <button class="btn btn-xs" type="button" @click="loadTrades">重试</button></div>
        <DataTable :cols="tradeCols" :rows="tradeRows" :empty-text="tradeLoading ? '加载中…' : '没有符合条件的交易记录'" caption="影子交易记录" />
        <div class="pager">
          <span>共 {{ fmtInt(tradeTotal) }} 笔 · 第 {{ tradePage }} / {{ pageCount(tradeTotal, SHADOW_TRADES_LIMIT) }} 页</span>
          <button class="btn btn-xs" type="button" data-action="trade-prev" :disabled="tradePage <= 1" @click="tradePage--">上一页</button>
          <button class="btn btn-xs" type="button" data-action="trade-next" :disabled="tradePage >= pageCount(tradeTotal, SHADOW_TRADES_LIMIT)" @click="tradePage++">下一页</button>
        </div>
      </div>

      <!-- 订单明细 -->
      <div v-else-if="activeTab === 'executions'" class="tab-panel" data-panel="executions">
        <div class="filters">
          <label>动作
            <select v-model="execAction" data-filter="exec-action">
              <option value="">全部</option>
              <option value="OPEN">开仓</option>
              <option value="ADD">加仓</option>
              <option value="CLOSE">平仓</option>
            </select>
          </label>
          <label>合约 <input v-model="execInst" type="text" placeholder="如 SOL-USDT-SWAP" data-filter="exec-inst" /></label>
          <label>关键词 <input v-model="execKeyword" type="text" placeholder="合约、动作或原因" data-filter="exec-keyword" /></label>
        </div>
        <div v-if="execError" class="alert danger" data-role="executions-error">订单明细加载失败：{{ execError }} <button class="btn btn-xs" type="button" @click="loadExecutions">重试</button></div>
        <DataTable :cols="execCols" :rows="execRows" :empty-text="execLoading ? '加载中…' : '没有符合条件的成交记录'" caption="影子订单明细" />
        <div class="pager">
          <span>共 {{ fmtInt(execTotal) }} 条 · 第 {{ execPage }} / {{ pageCount(execTotal, SHADOW_EXEC_LIMIT) }} 页</span>
          <button class="btn btn-xs" type="button" data-action="exec-prev" :disabled="execPage <= 1" @click="execPage--">上一页</button>
          <button class="btn btn-xs" type="button" data-action="exec-next" :disabled="execPage >= pageCount(execTotal, SHADOW_EXEC_LIMIT)" @click="execPage++">下一页</button>
        </div>
      </div>

      <!-- 资金流水 -->
      <div v-else class="tab-panel" data-panel="cash">
        <div class="filters">
          <label>流水类型
            <select v-model="cashType" data-filter="cash-type">
              <option value="">全部</option>
              <option value="INITIAL">初始资金</option>
              <option value="MARGIN_LOCK">锁定保证金</option>
              <option value="MARGIN_RELEASE">释放保证金</option>
              <option value="FEE">手续费</option>
              <option value="FUNDING">资金费</option>
              <option value="REALIZED_PNL">已实现盈亏</option>
            </select>
          </label>
          <label>交易号 <input v-model="cashTradeId" type="text" inputmode="numeric" placeholder="如 12" data-filter="cash-trade-id" /></label>
        </div>
        <div v-if="cashError" class="alert danger" data-role="cash-error">资金流水加载失败：{{ cashError }} <button class="btn btn-xs" type="button" @click="loadCash">重试</button></div>
        <DataTable :cols="cashCols" :rows="cashRows" :empty-text="cashLoading ? '加载中…' : '没有符合条件的资金流水'" caption="影子资金流水" />
        <div class="pager">
          <span>共 {{ fmtInt(cashTotal) }} 条 · 第 {{ cashPage }} / {{ pageCount(cashTotal, SHADOW_CASH_LIMIT) }} 页</span>
          <button class="btn btn-xs" type="button" data-action="cash-prev" :disabled="cashPage <= 1" @click="cashPage--">上一页</button>
          <button class="btn btn-xs" type="button" data-action="cash-next" :disabled="cashPage >= pageCount(cashTotal, SHADOW_CASH_LIMIT)" @click="cashPage++">下一页</button>
        </div>
      </div>
    </section>

    <section class="card snapshot-card">
      <div class="card-head">
        <div>
          <h3>最近组合快照</h3>
          <p class="sub">展示最近 {{ SHADOW_SNAPSHOT_SHOW }} 条采样，完整历史见权益曲线</p>
        </div>
      </div>
      <DataTable :cols="pfCols" :rows="snapshotRows" empty-text="暂无组合快照" caption="最近组合快照" />
    </section>

    <section class="card health-card">
      <div class="card-head">
        <div>
          <h3>最近一轮体检</h3>
          <p class="sub">{{ latestHealth.length ? '共 ' + latestHealth.length + ' 条规则结果' : '暂无体检结果' }}</p>
        </div>
      </div>
      <DataTable :cols="hlCols" :rows="latestHealth" empty-text="暂无体检结果" caption="最近一轮影子体检" />
    </section>

    <section class="card engine-card">
      <h3>引擎状态</h3>
      <dl class="kv-grid">
        <div><dt>策略数</dt><dd>{{ fmtInt(overview?.strategies) }}</dd></div>
        <div><dt>当前持仓</dt><dd>{{ fmtInt(overview?.openPositions) }} 笔</dd></div>
        <div><dt>最近推进</dt><dd>{{ lastTickText }}</dd></div>
        <div><dt>推进耗时</dt><dd>{{ isNil(overview?.lastTickDurationMs) ? '—' : fmtInt(overview.lastTickDurationMs) + ' ms' }}</dd></div>
        <div><dt>累计盈亏</dt><dd :class="totalPnlTone">{{ totalPnlText }}</dd></div>
        <div><dt>保证金占用率</dt><dd>{{ fmtRatioPct(overview?.marginRatio) }}</dd></div>
        <div><dt>最近体检</dt><dd>{{ overview?.lastHealthCheckAtMs ? timeText(overview.lastHealthCheckAtMs) : '暂无记录' }}</dd></div>
        <div><dt>体检摘要</dt><dd>{{ isNil(overview?.lastHealthSummary) ? '—' : overview.lastHealthSummary }}</dd></div>
      </dl>
      <p class="tick-note">最近推进说明：{{ tickNote }}</p>
    </section>

    <CopyOpenDialog :open="copyOpen" @close="copyOpen = false" @opened="onOpened" />
  </div>
</template>

<style scoped>
.shadow-page { display: flex; flex-direction: column; gap: var(--space-4); }
.shadow-head { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: flex-start; gap: var(--space-4); }
.shadow-head h2 { margin: 0 0 4px; }
.sub { margin: 0; color: var(--color-text-muted); font-size: 13px; line-height: 1.5; }
.head-actions { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-2); }
.engine-pill { display: inline-flex; align-items: center; padding: 4px 10px; border-radius: 999px; font-size: 12px; font-weight: 600; border: 1px solid var(--color-border); background: var(--color-bg-panel); }
.engine-pill[data-tone="good"] { color: var(--color-up); border-color: color-mix(in srgb, var(--color-up) 45%, transparent); }
.engine-pill[data-tone="warn"] { color: var(--color-warn); border-color: color-mix(in srgb, var(--color-warn) 45%, transparent); }
.engine-pill[data-tone="bad"] { color: var(--color-danger); border-color: color-mix(in srgb, var(--color-danger) 45%, transparent); }
.auto-toggle { display: inline-flex; align-items: center; gap: 5px; font-size: 12px; color: var(--color-text-muted); }
.cooldown-bar { display: flex; flex-wrap: wrap; align-items: center; gap: var(--space-3); }
.cooldown-item { display: inline-flex; align-items: center; gap: 6px; }
.card { border: 1px solid var(--color-border); border-radius: var(--radius-lg); background: var(--color-bg-panel); padding: var(--space-6); min-width: 0; }
.card-head { display: flex; flex-wrap: wrap; justify-content: space-between; align-items: flex-start; gap: var(--space-3); margin-bottom: var(--space-4); }
.card h3 { margin: 0 0 4px; font-size: 15px; }
.range-group { display: inline-flex; flex-wrap: wrap; gap: 4px; }
.chart-wrap { width: 100%; overflow: hidden; }
.equity-svg { display: block; width: 100%; height: auto; min-height: 180px; color: var(--color-text-muted); }
.equity-svg .axis-text { fill: currentColor; font-size: 10px; font-family: ui-monospace, SFMono-Regular, Menlo, monospace; }
.equity-svg .initial-label { fill: var(--color-warn); font-size: 10px; }
.equity-svg .equity-point { cursor: crosshair; }
.chart-empty { padding: var(--space-6) 0; }
.tabs-card { padding-top: var(--space-4); }
.shadow-tabs { display: flex; flex-wrap: wrap; gap: 4px; border-bottom: 1px solid var(--color-border); margin-bottom: var(--space-4); }
.tab-btn { border: 0; background: transparent; color: var(--color-text-muted); padding: 10px 14px; font: inherit; font-weight: 600; cursor: pointer; border-bottom: 2px solid transparent; margin-bottom: -1px; display: inline-flex; align-items: center; gap: 6px; }
.tab-btn:hover { color: var(--color-text); }
.tab-btn.active { color: var(--color-brand-ink); border-bottom-color: var(--color-brand); }
.tab-count { font-size: 11px; padding: 1px 7px; border-radius: 999px; background: var(--color-bg-hover, rgba(148,163,184,0.15)); font-variant-numeric: tabular-nums; }
.filters { display: flex; flex-wrap: wrap; gap: var(--space-3); margin-bottom: var(--space-4); }
.filters label { display: inline-flex; align-items: center; gap: 6px; font-size: 12px; color: var(--color-text-muted); }
.filters input, .filters select { padding: 6px 8px; border: 1px solid var(--color-border); border-radius: var(--radius-sm, 6px); background: var(--color-bg-input, var(--color-bg-panel)); color: var(--color-text); font: inherit; min-width: 110px; }
.pager { display: flex; flex-wrap: wrap; align-items: center; justify-content: flex-end; gap: var(--space-2); margin-top: var(--space-3); font-size: 12px; color: var(--color-text-muted); }
.pager span { margin-right: auto; }
.kv-grid { display: grid; grid-template-columns: repeat(auto-fit, minmax(170px, 1fr)); gap: var(--space-3); margin: 0; }
.kv-grid > div { padding: var(--space-3); border: 1px solid var(--color-border); border-radius: var(--radius-md, 8px); min-width: 0; }
.kv-grid dt { color: var(--color-text-muted); font-size: 12px; margin-bottom: 4px; }
.kv-grid dd { margin: 0; font-weight: 600; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; }
.tick-note { margin: var(--space-3) 0 0; font-size: 12px; color: var(--color-text-muted); overflow-wrap: anywhere; }
.alert { display: flex; align-items: center; flex-wrap: wrap; gap: var(--space-3); }
@media (max-width: 720px) {
  .card { padding: var(--space-4); }
  .filters label { flex: 1 1 140px; flex-direction: column; align-items: flex-start; }
  .filters input, .filters select { width: 100%; }
  .head-actions { width: 100%; }
}
</style>
