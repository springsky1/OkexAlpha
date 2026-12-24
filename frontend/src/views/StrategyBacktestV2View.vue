<script setup lang="ts">
import { computed, onMounted, onUnmounted, reactive, ref, watch } from 'vue'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { AP_BARS, AP_LIMITS, AP_PRESETS, AP_RANGE_KEYS, AP_RANGE_LABELS, apBuildPayload, apDurationText, apFourRanges, apMergeRanges, apNormalizeConfig, apNormalizeRanges, apOutcomeLabel, apProgressText, apRangePresetText, apRangesCombos, apRunBadge, apRunBadgeClass, apValidateRanges, type ApRangeKey, type ApRangeSet, type AutopilotConfig, type AutopilotRunDetail } from './strategy-backtest/autopilotLogic'

type Tab = 'replay' | 'optimizer' | 'reconciliation'
type Side = 'long' | 'short'
type Preset = { key?: string; id?: string; label?: string; name?: string; note?: string; ranges?: Record<string, unknown>; entryPrice?: number; spacingPct?: number; multiplier?: number; layers?: number; minLot?: number; [key: string]: unknown }
type LadderRow = { level: number; price: number; multiplier: number; quantity: number; notional: number; initial?: boolean }
type Run = { id: string | number; status?: string; instId?: string; createdAt?: string; startedAt?: string; finishedAt?: string; bestResultId?: string | number | null; phase?: string; [key: string]: unknown }
type Preview = { orders?: Array<{ index?: number; initial?: boolean; price?: number; quantity?: number }>; levels?: LadderRow[]; ladder?: LadderRow[]; safetyOrderCount?: number; calibration?: string; totalQuantity?: number; furthestPrice?: number; [key: string]: unknown }

const tabs: Array<{ key: Tab; label: string; note: string }> = [
  { key: 'replay', label: '单次回放', note: '按 OKX 合约马丁口径重放历史窗口' },
  { key: 'optimizer', label: '参数寻优', note: '滚动样本外验证与自动批次' },
  { key: 'reconciliation', label: '实盘对账', note: '机器人、持仓、成交与周期证据链' }
]
const activeTab = ref<Tab>('replay')

const form = reactive({ preset: 'balanced', instId: 'BTC-USDT-SWAP', algoId: '', side: 'long' as Side, entryPrice: 0, marginUsd: 10, spacingPct: 1.5, spacingMultiplier: 1, multiplier: 1.25, layers: 6, minLot: 1, bar: '1H', startDate: '', endDate: '', coinLimit: 20, combos: 400, topN: 10, accountCapitalUsd: 1000, maxHoldHours: 168, fundingPer8hPct: 0 })
const presets = ref<Preset[]>([])
const preview = ref<Preview | null>(null)
const runs = ref<Run[]>([])
const activeRun = ref<Run | null>(null)
const runDetail = ref<Record<string, any> | null>(null)
const resultCoins = ref<any[]>([])
const equityPoints = ref<any[]>([])
const trades = ref<any[]>([])
const reconciliationResponse = ref<Record<string, any> | null>(null)
const presetsBusy = ref(false); const previewBusy = ref(false); const submitBusy = ref(false); const runsBusy = ref(false); const detailBusy = ref(false); const artifactBusy = ref(false); const reconciliationBusy = ref(false)
const error = ref(''); const previewError = ref(''); const runError = ref(''); const runNotice = ref('')
let pollTimer: ReturnType<typeof setInterval> | undefined
const optimizerConfig = reactive<AutopilotConfig>(apNormalizeConfig(null))
const optimizerStatus = ref<Record<string, any> | null>(null); const optimizerRuns = ref<any[]>([]); const optimizerBusy = ref(false); const optimizerRunBusy = ref(false); const optimizerNotice = ref(''); const optimizerError = ref('')
/* 四维参数范围（杠杆 / 最大层数 / 层间距 / 金额倍率）：按寻优预设预填，可改；组合数由此自动计算并随配置保存。 */
const optimizerRanges = reactive<Record<ApRangeKey, { min: number | null; max: number | null; step: number | null }>>({
  leverage: { min: null, max: null, step: null },
  maxLayers: { min: null, max: null, step: null },
  layerStepPct: { min: null, max: null, step: null },
  layerScale: { min: null, max: null, step: null }
})
const optimizerBaseRanges = computed<ApRangeSet | null>(() => {
  const map = optimizerStatus.value?.presetRanges || {}
  return apNormalizeRanges(map[optimizerConfig.preset])
})
const optimizerEffectiveRanges = computed<ApRangeSet>(() => apMergeRanges(optimizerRanges, optimizerBaseRanges.value))
const optimizerCombos = computed(() => apRangesCombos(optimizerEffectiveRanges.value))
const optimizerRangesError = computed(() => apValidateRanges(optimizerRanges))
const optimizerRangesHint = computed(() => {
  if (optimizerConfig.preset === 'all') return '「全部（逐一遍历）」按每个预设各自的内置范围逐批运行，自定义四维范围不生效。'
  const capNote = optimizerCombos.value > AP_LIMITS.combosMax
    ? ' 当前网格 ' + optimizerCombos.value + ' 组，超过采样上限 ' + AP_LIMITS.combosMax + '，保存按上限抽样。'
    : ''
  return '范围按当前寻优预设预填，可改 min / max / step；组合数 = 四维取值数 × 预设止盈/止损/方向，实时自动计算并随配置保存。结果中的 inSample / outOfSample 字段用于滚动样本外验证。' + capNote
})
const optimizerPresetNote = computed(() => {
  if (optimizerConfig.preset === 'all') return '备注：当前预设「全部（逐一遍历）」无单一预置值，按各预设内置范围逐批运行。'
  const text = apRangePresetText(optimizerBaseRanges.value)
  if (!text) return '备注：预置值尚未从后端加载（点「刷新状态」重试）。'
  const label = AP_PRESETS.find((preset) => preset.key === optimizerConfig.preset)?.label || optimizerConfig.preset
  return '备注：预置值（当前预设「' + label + '」，依次为 min / max / step）：' + text + '。可直接在上方修改。'
})
function syncOptimizerCombos() { optimizerConfig.combos = Math.min(AP_LIMITS.combosMax, Math.max(0, Math.floor(optimizerCombos.value))) }
function applyOptimizerPresetRanges(source?: ApRangeSet | null) {
  const base = source || optimizerBaseRanges.value
  if (!base) return
  for (const key of AP_RANGE_KEYS) {
    const range = base[key]
    optimizerRanges[key] = { min: range?.min ?? null, max: range?.max ?? null, step: range?.step ?? null }
  }
  syncOptimizerCombos()
}
function onOptimizerPresetChange() { applyOptimizerPresetRanges() }
watch(optimizerCombos, () => syncOptimizerCombos())

const currentPreset = computed(() => presets.value.find((item) => (item.key || item.id) === form.preset))
const validation = computed(() => {
  const errors: string[] = []
  if (!form.instId.trim()) errors.push('instId 不能为空')
  if (!['long', 'short'].includes(form.side)) errors.push('方向必须是多头或空头')
  if (!(form.entryPrice > 0)) errors.push('入场价格必须大于 0')
  if (!(form.marginUsd > 0)) errors.push('首档保证金必须大于 0')
  if (!(form.spacingPct > 0)) errors.push('间距必须大于 0')
  if (!(form.spacingMultiplier >= 1)) errors.push('间距倍率必须不小于 1')
  if (!(form.multiplier >= 1)) errors.push('倍数必须不小于 1')
  if (!(Number.isInteger(form.layers) && form.layers > 0 && form.layers <= 50)) errors.push('层数需为 1-50 的整数')
  if (!(form.minLot > 0)) errors.push('最小下单量必须大于 0')
  if (!(Number.isInteger(form.coinLimit) && form.coinLimit > 0)) errors.push('回放币数必须是正整数')
  if (!(Number.isInteger(form.combos) && form.combos > 0)) errors.push('组合数必须是正整数')
  return errors
})
const canSubmit = computed(() => validation.value.length === 0 && !submitBusy.value)
const resultRows = computed<any[]>(() => Array.isArray(runDetail.value?.results) ? runDetail.value!.results : [])
const bestResult = computed<any>(() => runDetail.value?.best || resultRows.value[0] || null)
const reconciliation = computed<Record<string, any>>(() => reconciliationResponse.value?.reconciliation || {})
const marketEvidence = computed<Record<string, any>>(() => reconciliationResponse.value?.marketEvidence || {})
const coverage = computed<Record<string, any>>(() => marketEvidence.value.coverage || {})
const gaps = computed<string[]>(() => Array.isArray(marketEvidence.value.gaps) ? marketEvidence.value.gaps.map(String) : [])
const selectedAlgoId = computed(() => String(reconciliationResponse.value?.selectedAlgoId || marketEvidence.value.selectedAlgoId || ''))
const botPosition = computed<Record<string, any>>(() => (reconciliationResponse.value?.botPosition || marketEvidence.value.botPosition || {}))
const botCycles = computed<any[]>(() => Array.isArray(reconciliationResponse.value?.botCycles) ? reconciliationResponse.value.botCycles : (Array.isArray(marketEvidence.value.botCycles) ? marketEvidence.value.botCycles : []))
const endedCycles = computed(() => botCycles.value.filter((cycle) => cycle?.ended))
const currentCycle = computed(() => botCycles.value.find((cycle) => cycle?.current) || null)
const firstSafetyOrder = computed<any>(() => currentCycle.value?.orders?.find((order: any) => String(order?.ordType || '').toLowerCase().includes('safety')) || currentCycle.value?.orders?.[1] || null)
const plannedFirstSafetyPrice = computed(() => ladderRows.value[1]?.price ?? null)
const firstSafetyDelta = computed(() => Number.isFinite(Number(firstSafetyOrder.value?.px)) && Number.isFinite(Number(plannedFirstSafetyPrice.value)) ? Number(firstSafetyOrder.value.px) - Number(plannedFirstSafetyPrice.value) : null)
const lastMirrorFill = computed<any>(() => {
  const fills = Array.isArray(marketEvidence.value.recentFills) ? marketEvidence.value.recentFills : []
  return fills.reduce((latest: any, fill: any) => {
    const latestTs = Number(latest?.fillTime || latest?.uTime || latest?.ts || 0)
    const fillTs = Number(fill?.fillTime || fill?.uTime || fill?.ts || 0)
    return fillTs >= latestTs ? fill : latest
  }, null)
})
const ladderRows = computed<LadderRow[]>(() => {
  const fromApi = preview.value?.levels || preview.value?.ladder || orderRows(preview.value?.orders)
  if (Array.isArray(fromApi) && fromApi.length) return fromApi
  if (!(form.entryPrice > 0)) return []
  return Array.from({ length: form.layers }, (_, index) => {
    const multiplier = Math.pow(form.multiplier, index)
    const cumulativeSpacing = Array.from({ length: index }, (_, step) => Math.pow(form.spacingMultiplier, step)).reduce((sum, step) => sum + step, 0) * form.spacingPct / 100
    const direction = form.side === 'long' ? 1 : -1
    const price = form.entryPrice * (1 - direction * cumulativeSpacing)
    const quantity = form.minLot * multiplier
    return { level: index + 1, price, multiplier, quantity, notional: price * quantity, initial: index === 0 }
  })
})
const totalNotional = computed(() => ladderRows.value.reduce((sum, row) => sum + Number(row.notional || 0), 0))
const equityBars = computed(() => {
  const points = equityPoints.value.filter((item) => Number.isFinite(Number(item.equity))).slice(-40)
  if (!points.length) return []
  const min = Math.min(...points.map((item) => Number(item.equity))); const max = Math.max(...points.map((item) => Number(item.equity)))
  return points.map((item) => ({ ...item, height: max === min ? 50 : 12 + ((Number(item.equity) - min) / (max - min)) * 88 }))
})

function dataOf<T>(payload: any): T { return (payload && payload.data !== undefined ? payload.data : payload) as T }
function listOf<T>(payload: any, keys: string[] = ['items', 'rows', 'results']): T[] { const source = dataOf<any>(payload); if (Array.isArray(source)) return source as T[]; for (const key of keys) if (Array.isArray(source?.[key])) return source[key] as T[]; return [] }
function num(value: unknown, digits = 2): string { const n = Number(value); return Number.isFinite(n) ? n.toFixed(digits) : '—' }
function dateText(value: unknown): string { if (value === undefined || value === null || value === '') return '—'; const n = Number(value); const date = Number.isFinite(n) && n > 100000000000 ? new Date(n) : new Date(String(value)); return Number.isNaN(date.getTime()) ? String(value) : date.toLocaleString('zh-CN', { hour12: false }) }
function dateInput(ms: number): string { return new Date(ms).toISOString().slice(0, 10) }
function rangeMs(value: string, fallback: number): number { const ms = value ? new Date(value + 'T00:00:00+08:00').getTime() : fallback; return Number.isFinite(ms) ? ms : fallback }
function statusClass(status: unknown): string { return String(status || 'READY').toLowerCase().replace(/[^a-z0-9_-]/g, '-') }
function orderRows(orders: Preview['orders']): LadderRow[] { if (!Array.isArray(orders)) return []; return orders.map((order, index) => { const quantity = Number(order.quantity || 0); const price = Number(order.price || 0); return { level: Number(order.index ?? index) + 1, initial: Boolean(order.initial ?? index === 0), price, multiplier: form.minLot > 0 ? quantity / form.minLot : 0, quantity, notional: price * quantity } }) }
function requestBody() {
  const now = Date.now()
  return { preset: form.preset, instId: form.instId.trim(), side: form.side, firstEntryPrice: form.entryPrice, marginUsd: form.marginUsd, pxStepsPct: form.spacingPct, pxStepsMult: form.spacingMultiplier, safetyOrderCount: Math.max(0, form.layers - 1), firstOrderQty: form.minLot, volumeMultiplier: form.multiplier, lotSize: form.minLot, minQty: form.minLot, minLotOnly: true, bot: 'CONTRACT_DCA', bar: form.bar, startMs: rangeMs(form.startDate, now - 30 * 86400000), endMs: rangeMs(form.endDate, now), coinLimit: form.coinLimit, combos: form.combos, topN: form.topN, accountCapitalUsd: form.accountCapitalUsd, maxHoldHours: form.maxHoldHours, fundingPer8hPct: form.fundingPer8hPct, label: 'OKX 马丁 V2 回放' }
}
function applyPreset(preset: Preset | undefined) { if (!preset) return; for (const key of ['entryPrice', 'spacingPct', 'multiplier', 'layers', 'minLot'] as const) { const value = preset[key]; if (typeof value === 'number' && Number.isFinite(value)) form[key] = value as never } }
async function loadPresets() { presetsBusy.value = true; error.value = ''; try { const source = dataOf<any>(await apiGet(EP.strategyBacktestV2Presets)); presets.value = Array.isArray(source) ? source : (source?.presets || source?.items || []); applyPreset(currentPreset.value) } catch (cause) { error.value = cause instanceof Error ? cause.message : '预设加载失败' } finally { presetsBusy.value = false } }
async function refreshPreview() { previewBusy.value = true; previewError.value = ''; try { preview.value = dataOf<Preview>(await apiPost(EP.strategyBacktestV2Preview, requestBody())) } catch (cause) { preview.value = null; previewError.value = cause instanceof Error ? cause.message : '阶梯预览失败' } finally { previewBusy.value = false } }
async function loadRuns() { runsBusy.value = true; runError.value = ''; try { const source = dataOf<any>(await apiGet(EP.strategyBacktestV2Runs)); const items = source.items || source.runs || []; runs.value = Array.isArray(items) ? items : [] } catch (cause) { runError.value = cause instanceof Error ? cause.message : '运行列表加载失败' } finally { runsBusy.value = false } }
async function loadArtifacts(runId: string | number, resultId: string | number) { artifactBusy.value = true; const jobs = await Promise.allSettled([apiGet(EP.strategyBacktestResults(String(runId), String(resultId))), apiGet(EP.strategyBacktestEquity(String(runId), String(resultId))), apiGet(EP.strategyBacktestTrades(String(runId)))]); resultCoins.value = jobs[0].status === 'fulfilled' ? listOf(jobs[0].value, ['items', 'coins', 'rows']) : []; equityPoints.value = jobs[1].status === 'fulfilled' ? listOf(jobs[1].value, ['items', 'equity', 'rows']) : []; trades.value = jobs[2].status === 'fulfilled' ? listOf(jobs[2].value, ['items', 'trades', 'rows']) : []; artifactBusy.value = false }
async function loadRun(id: string | number) { detailBusy.value = true; runError.value = ''; try { const source = dataOf<Record<string, any>>(await apiGet(EP.strategyBacktestV2Run(String(id)))); runDetail.value = source; activeRun.value = source.run || source; const resultId = source.bestResultId || source.run?.bestResultId || source.best?.id; if (resultId !== undefined && resultId !== null) await loadArtifacts(id, resultId); if (!['DONE', 'FAILED', 'CANCELLED', 'SUCCESS'].includes(String(activeRun.value?.status || '').toUpperCase())) startPolling(); else stopPolling() } catch (cause) { runError.value = cause instanceof Error ? cause.message : '运行状态加载失败' } finally { detailBusy.value = false } }
async function submitRun() { if (!canSubmit.value) { runError.value = validation.value.join('；'); return }; submitBusy.value = true; runError.value = ''; runNotice.value = ''; try { const payload = dataOf<any>(await apiPost(EP.strategyBacktestV2Runs, requestBody())); const runId = payload.runId ?? payload.run?.id ?? payload.id; activeRun.value = payload.run || (runId === undefined ? payload : { id: runId, status: payload.status || 'SUBMITTED', instId: form.instId.trim() }); runNotice.value = '回测已提交，正在等待运行状态更新'; await loadRuns(); if (activeRun.value?.id !== undefined) { await loadRun(activeRun.value.id); startPolling() } } catch (cause) { runError.value = cause instanceof Error ? cause.message : '提交回测失败' } finally { submitBusy.value = false } }
function startPolling() { stopPolling(); if (!activeRun.value?.id) return; pollTimer = setInterval(() => void loadRun(activeRun.value!.id), 2500) }
function stopPolling() { if (pollTimer) clearInterval(pollTimer); pollTimer = undefined }
async function loadReconciliation() { reconciliationBusy.value = true; error.value = ''; try { reconciliationResponse.value = dataOf<Record<string, any>>(await apiGet(EP.strategyBacktestV2Reconciliation, { instId: form.instId.trim(), algoId: form.algoId.trim() || undefined })) } catch (cause) { reconciliationResponse.value = null; error.value = cause instanceof Error ? cause.message : '实盘对账加载失败' } finally { reconciliationBusy.value = false } }
const optimizerLimit = 20
const optimizerOffset = ref(0); const optimizerTotal = ref(0)
const optimizerDetailOpen = ref(false); const optimizerDetailBusy = ref(false); const optimizerDetailError = ref(''); const optimizerDetail = ref<AutopilotRunDetail | null>(null)
let optimizerPollTimer: ReturnType<typeof setInterval> | undefined
async function loadOptimizerHistory(silent = false) {
  if (!silent) optimizerBusy.value = true
  optimizerError.value = ''
  try {
    const history = await apiGet<Record<string, any>>(EP.strategyAutopilotRuns, { limit: optimizerLimit, offset: optimizerOffset.value })
    optimizerRuns.value = listOf(history, ['items', 'runs'])
    optimizerTotal.value = Number(dataOf<any>(history)?.total || optimizerRuns.value.length)
  } catch (cause) {
    optimizerError.value = cause instanceof Error ? cause.message : '自动寻优运行记录加载失败'
  } finally {
    if (!silent) optimizerBusy.value = false
  }
}
async function loadOptimizer(silent = false) {
  if (!silent) optimizerBusy.value = true
  optimizerError.value = ''
  try {
    const status = await apiGet<Record<string, any>>(EP.strategyAutopilot)
    optimizerStatus.value = dataOf(status)
    Object.assign(optimizerConfig, apNormalizeConfig(optimizerStatus.value?.config))
    applyOptimizerPresetRanges(apNormalizeRanges(optimizerStatus.value?.config?.paramRanges))
    await loadOptimizerHistory(silent)
    syncOptimizerPolling()
  } catch (cause) { optimizerError.value = cause instanceof Error ? cause.message : '自动寻优状态加载失败' } finally { if (!silent) optimizerBusy.value = false }
}
function syncOptimizerPolling() {
  const running = optimizerStatus.value?.running === true || optimizerRuns.value.some((r) => r.status === 'RUNNING')
  if (running && !optimizerPollTimer) optimizerPollTimer = setInterval(() => { void loadOptimizer(true) }, 3000)
  if (!running && optimizerPollTimer) { clearInterval(optimizerPollTimer); optimizerPollTimer = undefined }
}
function stopOptimizerPolling() { if (optimizerPollTimer) clearInterval(optimizerPollTimer); optimizerPollTimer = undefined }
function optimizerPage(delta: number) {
  const next = optimizerOffset.value + delta * optimizerLimit
  if (next < 0 || next >= optimizerTotal.value) return
  optimizerOffset.value = next
  void loadOptimizerHistory(false)
}
async function openOptimizerDetail(id: number) {
  optimizerDetailOpen.value = true; optimizerDetailBusy.value = true; optimizerDetailError.value = ''; optimizerDetail.value = null
  try {
    const source = dataOf<AutopilotRunDetail>(await apiGet(EP.strategyAutopilotRuns + '/' + id))
    optimizerDetail.value = source
  } catch (cause) { optimizerDetailError.value = cause instanceof Error ? cause.message : '寻优明细加载失败' } finally { optimizerDetailBusy.value = false }
}
function openBacktestFromOptimizer(runId: unknown) {
  if (runId === null || runId === undefined) return
  optimizerDetailOpen.value = false
  activeTab.value = 'replay'
  void loadRun(String(runId))
}
async function saveOptimizer() { const rangesPayload = optimizerConfig.preset === 'all' ? null : apFourRanges(optimizerRanges); const built = apBuildPayload({ ...optimizerConfig, paramRanges: rangesPayload }, 'web', optimizerStatus.value?.trading); if (!built.ok) { optimizerError.value = built.error; return }; optimizerBusy.value = true; optimizerError.value = ''; optimizerNotice.value = ''; try { await apiPost(EP.strategyAutopilotConfig, built.payload); optimizerNotice.value = '自动寻优配置已保存'; await loadOptimizer() } catch (cause) { optimizerError.value = cause instanceof Error ? cause.message : '保存自动寻优配置失败' } finally { optimizerBusy.value = false } }
async function runOptimizer() { optimizerRunBusy.value = true; optimizerError.value = ''; optimizerNotice.value = ''; try { const source = dataOf<any>(await apiPost(EP.strategyAutopilotRun)); const id = source?.autopilotRunId ?? source?.id; optimizerNotice.value = '已启动自动寻优 #' + (id ?? '—'); await loadOptimizer(); if (id !== undefined && id !== null) await openOptimizerDetail(Number(id)); syncOptimizerPolling() } catch (cause) { optimizerError.value = cause instanceof Error ? cause.message : '启动自动寻优失败' } finally { optimizerRunBusy.value = false } }
watch(() => form.instId, () => { if (activeTab.value === 'reconciliation') void loadReconciliation() })
watch(activeTab, (tab) => { if (tab === 'optimizer' && !optimizerStatus.value) void loadOptimizer(); if (tab === 'reconciliation') void loadReconciliation() })
onMounted(() => { const now = Date.now(); form.startDate = dateInput(now - 30 * 86400000); form.endDate = dateInput(now); void Promise.all([loadPresets(), refreshPreview(), loadRuns(), loadOptimizer(), loadReconciliation()]) })
onUnmounted(() => { stopPolling(); stopOptimizerPolling() })
</script>

<template>
  <main class="page-v2">
    <header class="page-header"><div><p class="eyebrow">OKX / STRATEGY WORKBENCH</p><h1>策略回测 V2</h1><p class="subhead">从单次回放到参数寻优，再到实盘证据对账。</p></div><span class="status-chip">合约马丁机器人</span></header>
    <nav class="tabs" aria-label="策略回测工作区"><button v-for="tab in tabs" :key="tab.key" class="tab" :class="{ active: activeTab === tab.key }" @click="activeTab = tab.key"><strong>{{ tab.label }}</strong><small>{{ tab.note }}</small></button></nav>
    <p v-if="error" class="notice notice-error">{{ error }}</p>
    <section v-if="activeTab === 'replay'" class="workspace-grid">
      <div class="main-column">
        <section class="panel"><div class="panel-heading"><div><p class="section-kicker">01 / REPLAY CONFIG</p><h2>单次回放</h2></div><span class="muted">历史行情以永续合约 K 线为准</span></div>
          <div class="config-form">
            <label class="field"><span>参数预设</span><select v-model="form.preset" @change="applyPreset(currentPreset)"><option v-for="preset in presets" :key="preset.key || preset.id" :value="preset.key || preset.id">{{ preset.label || preset.name || preset.key }}</option></select></label>
            <label class="field"><span>合约 instId</span><input v-model="form.instId" placeholder="BTC-USDT-SWAP" /></label>
            <label class="field"><span>方向</span><select v-model="form.side"><option value="long">做多</option><option value="short">做空</option></select></label>
            <label class="field"><span>首档保证金 (USDT)</span><input v-model.number="form.marginUsd" type="number" min="0.01" step="0.01" /></label>
            <label class="field"><span>预览入场价格</span><input v-model.number="form.entryPrice" type="number" min="0" step="0.0001" placeholder="用于阶梯预览" /></label>
            <label class="field"><span>最小下单量</span><input v-model.number="form.minLot" type="number" min="0.0001" step="0.0001" /></label>
            <label class="field"><span>基础间距 (%)</span><input v-model.number="form.spacingPct" type="number" min="0.01" step="0.01" /></label>
            <label class="field"><span>间距倍率</span><input v-model.number="form.spacingMultiplier" type="number" min="1" step="0.05" /></label>
            <label class="field"><span>金额倍率</span><input v-model.number="form.multiplier" type="number" min="1" step="0.05" /></label>
            <label class="field"><span>总层数（含首档）</span><input v-model.number="form.layers" type="number" min="1" max="50" step="1" /></label>
            <label class="field"><span>K 线周期</span><select v-model="form.bar"><option v-for="bar in AP_BARS" :key="bar" :value="bar">{{ bar }}</option></select></label>
            <label class="field"><span>开始日期</span><input v-model="form.startDate" type="date" /></label>
            <label class="field"><span>结束日期</span><input v-model="form.endDate" type="date" /></label>
            <label class="field"><span>回放币数</span><input v-model.number="form.coinLimit" type="number" min="1" step="1" /></label>
            <label class="field"><span>参数组合数</span><input v-model.number="form.combos" type="number" min="1" step="1" /></label>
            <label class="field"><span>冠军数量</span><input v-model.number="form.topN" type="number" min="1" step="1" /></label>
            <label class="field"><span>账户本金 (USDT)</span><input v-model.number="form.accountCapitalUsd" type="number" min="1" step="1" /></label>
            <div class="form-footer"><p v-if="validation.length" class="field-errors">{{ validation.join('；') }}</p><div class="actions"><button class="btn btn-secondary" :disabled="presetsBusy" @click="loadPresets">{{ presetsBusy ? '加载中…' : '加载预设' }}</button><button class="btn btn-secondary" :disabled="previewBusy" @click="refreshPreview">{{ previewBusy ? '计算中…' : '阶梯预览' }}</button><button class="btn btn-primary" :disabled="!canSubmit" @click="submitRun">{{ submitBusy ? '提交中…' : '提交回测' }}</button></div></div>
          </div>
        </section>
        <section class="panel"><div class="panel-heading"><div><p class="section-kicker">02 / RUN STATUS</p><h2>运行状态 / 回测结果</h2></div><span v-if="detailBusy" class="muted">加载详情中…</span></div>
          <div v-if="activeRun" class="run-focus"><span>运行 #{{ activeRun.id }} · {{ activeRun.instId || form.instId }}</span><strong :class="['status-chip', statusClass(activeRun.status)]">{{ activeRun.status || 'SUBMITTED' }}</strong><small>{{ activeRun.phase || '回放任务' }} · {{ dateText(activeRun.finishedAt || activeRun.createdAt) }}</small></div>
          <p v-else class="empty">提交回测后，这里显示批次、冠军参数和样本外结果。</p><p v-if="runNotice" class="notice notice-success">{{ runNotice }}</p><p v-if="runError" class="notice notice-error">{{ runError }}</p>
          <div v-if="bestResult" class="metric-grid"><div><span>净收益</span><strong>{{ num(bestResult.netPnl) }}</strong></div><div><span>收益率</span><strong>{{ num(bestResult.netPnlPct) }}%</strong></div><div><span>样本外</span><strong>{{ num(bestResult.oosNetPnlPct) }}%</strong></div><div><span>最大回撤</span><strong>{{ num(bestResult.maxDrawdownPct) }}%</strong></div><div><span>交易数</span><strong>{{ bestResult.tradeCount ?? bestResult.trades ?? '—' }}</strong></div></div>
          <div v-if="resultRows.length" class="table-wrap"><table><thead><tr><th>排名</th><th>参数组合</th><th>净收益率</th><th>样本外</th><th>最大回撤</th><th>交易数</th></tr></thead><tbody><tr v-for="(row, index) in resultRows.slice(0, 10)" :key="row.id || index"><td>{{ row.rank || index + 1 }}</td><td>{{ row.paramKey || row.params || '—' }}</td><td>{{ num(row.netPnlPct) }}%</td><td>{{ num(row.oosNetPnlPct) }}%</td><td>{{ num(row.maxDrawdownPct) }}%</td><td>{{ row.tradeCount ?? '—' }}</td></tr></tbody></table></div>
          <div v-if="equityBars.length" class="equity-chart"><span v-for="(point, index) in equityBars" :key="index" :style="{ height: point.height + '%' }" :title="num(point.equity)"></span></div><p v-if="artifactBusy" class="muted">正在加载资金曲线和逐笔成交…</p>
          <div v-if="trades.length" class="table-wrap"><table><thead><tr><th>合约</th><th>方向</th><th>层数</th><th>入场</th><th>出场</th><th>盈亏</th><th>退出原因</th></tr></thead><tbody><tr v-for="(trade, index) in trades.slice(0, 20)" :key="trade.id || index"><td>{{ trade.inst_id || trade.instId || '—' }}</td><td>{{ trade.side || '—' }}</td><td>{{ trade.layers ?? '—' }}</td><td>{{ num(trade.entry_px) }}</td><td>{{ num(trade.exit_px) }}</td><td>{{ num(trade.pnl) }}</td><td>{{ trade.exit_reason || '—' }}</td></tr></tbody></table></div>
          <p v-if="resultCoins.length" class="muted">逐币结果：{{ resultCoins.length }} 条；逐笔与资金曲线来自同一冠军 resultId。</p>
        </section>
        <section class="panel runs-panel"><div class="panel-heading"><div><p class="section-kicker">03 / RUN HISTORY</p><h2>最近运行</h2></div><button class="text-button" @click="loadRuns">刷新</button></div><p v-if="runsBusy" class="muted">加载中…</p><ul v-else class="run-list"><li v-for="run in runs.slice(0, 12)" :key="run.id"><button class="run-item" @click="loadRun(run.id)"><strong>#{{ run.id }}</strong><span>{{ run.status || '—' }}</span><small>{{ run.instId || '多合约' }} · {{ dateText(run.createdAt) }}</small></button></li><li v-if="!runs.length" class="empty">暂无回测批次</li></ul></section>
      </div>
      <aside class="side-column"><section class="panel"><div class="panel-heading"><div><p class="section-kicker">LADDER PREVIEW</p><h2>安全阶梯</h2></div><span class="status-chip">{{ preview?.calibration || '待校验' }}</span></div><div class="ladder-meta"><span>层数 <b>{{ preview?.orders?.length || ladderRows.length }}</b></span><span>总数量 <b>{{ num(preview?.totalQuantity || ladderRows.reduce((sum, row) => sum + row.quantity, 0), 4) }}</b></span><span>最远价 <b>{{ num(preview?.furthestPrice) }}</b></span></div><div class="table-wrap"><table><thead><tr><th>层</th><th>价格</th><th>数量</th><th>名义价值</th></tr></thead><tbody><tr v-for="row in ladderRows" :key="row.level"><td>{{ row.initial ? '首档' : row.level }}</td><td>{{ num(row.price, 4) }}</td><td>{{ num(row.quantity, 4) }}</td><td>{{ num(row.notional) }}</td></tr></tbody></table></div><p v-if="previewError" class="notice notice-error">{{ previewError }}</p></section>
        <section class="panel"><div class="panel-heading"><div><p class="section-kicker">VALIDATION</p><h2>校验摘要</h2></div></div><dl class="summary-list"><dt>首档保证金</dt><dd>{{ num(form.marginUsd) }} USDT</dd><dt>预计阶梯名义价值</dt><dd>{{ num(totalNotional) }} USDT</dd><dt>回放窗口</dt><dd>{{ form.startDate }} → {{ form.endDate }}</dd><dt>间距校准</dt><dd>{{ form.spacingMultiplier === 1 ? '等距' : '情景试算' }}</dd><dt>实盘证据</dt><dd>{{ marketEvidence.status || '待加载' }}</dd></dl></section></aside>
    </section>
    <section v-else-if="activeTab === 'optimizer'" class="workspace-grid">
      <div class="main-column"><section class="panel"><div class="panel-heading"><div><p class="section-kicker">OPTIMIZER / ROLLING OOS</p><h2>参数寻优</h2></div><span class="muted">参数网格 → 样本内筛选 → 样本外复核</span></div>
        <div class="config-form"><label class="field"><span>寻优预设</span><select v-model="optimizerConfig.preset" @change="onOptimizerPresetChange"><option v-for="preset in AP_PRESETS" :key="preset.key" :value="preset.key">{{ preset.label }}</option></select></label><label class="field"><span>K 线周期</span><select v-model="optimizerConfig.bar"><option v-for="bar in AP_BARS" :key="bar" :value="bar">{{ bar }}</option></select></label><label class="field"><span>币数</span><input v-model.number="optimizerConfig.coinLimit" type="number" :min="AP_LIMITS.coinLimitMin" :max="AP_LIMITS.coinLimitMax" /></label><label class="field"><span>组合数（按四维范围自动计算）</span><input :value="optimizerCombos" type="number" readonly tabindex="-1" /></label><label class="field"><span>执行间隔（天）</span><input v-model.number="optimizerConfig.intervalDays" type="number" :min="AP_LIMITS.intervalDaysMin" :max="AP_LIMITS.intervalDaysMax" /></label><label class="field"><span>每日运行时间</span><input v-model="optimizerConfig.runAt" type="time" /></label><label class="field"><span>开单类型</span><select v-model="optimizerConfig.orderType"><option value="NONE">仅回测</option><option value="SHADOW">回测 + 影子</option><option value="REAL">回测 + 真实</option><option value="BOTH">影子 + 真实</option></select></label><label class="field"><span>最多真实单</span><input v-model.number="optimizerConfig.maxRealOrders" type="number" :min="AP_LIMITS.maxRealOrdersMin" :max="AP_LIMITS.maxRealOrdersMax" /></label></div>
        <div class="range-section"><h3>四维参数范围</h3><div class="range-grid"><div v-for="key in AP_RANGE_KEYS" :key="key"><span>{{ AP_RANGE_LABELS[key] }}（min / max / step）</span><div class="range-inputs"><input v-model.number="optimizerRanges[key].min" type="number" step="any" :disabled="optimizerConfig.preset === 'all'" placeholder="min" aria-label="min" /><input v-model.number="optimizerRanges[key].max" type="number" step="any" :disabled="optimizerConfig.preset === 'all'" placeholder="max" aria-label="max" /><input v-model.number="optimizerRanges[key].step" type="number" step="any" :disabled="optimizerConfig.preset === 'all'" placeholder="step" aria-label="step" /></div></div></div><p class="muted range-preset-note">{{ optimizerPresetNote }}</p><p class="muted">{{ optimizerRangesHint }}</p><p v-if="optimizerRangesError" class="notice notice-error">{{ optimizerRangesError }}</p></div>
        <div class="form-footer"><p v-if="optimizerError" class="notice notice-error">{{ optimizerError }}</p><p v-if="optimizerNotice" class="notice notice-success">{{ optimizerNotice }}</p><div class="actions"><button class="btn btn-secondary" :disabled="optimizerBusy" @click="loadOptimizer(false)">刷新状态</button><button class="btn btn-secondary" :disabled="optimizerRunBusy" @click="runOptimizer">{{ optimizerRunBusy ? '启动中…' : '立即寻优' }}</button><button class="btn btn-primary" :disabled="optimizerBusy" @click="saveOptimizer">保存寻优配置</button></div></div>
      </section><section class="panel"><div class="panel-heading"><div><p class="section-kicker">OPTIMIZER HISTORY</p><h2>寻优运行记录</h2></div><span class="status-chip">{{ optimizerStatus?.running ? '运行中（3 秒自动刷新）' : '空闲' }}</span></div><div class="table-wrap"><table><thead><tr><th>批次</th><th>结果</th><th>进度 / 预计</th><th>回测批次</th><th>耗时</th><th>影子 / 真实</th><th>开始</th><th>操作</th></tr></thead><tbody><tr v-for="(run, index) in optimizerRuns" :key="run.id || index"><td>#{{ run.id || '—' }}<small v-if="run.trigger" class="muted"> {{ run.trigger }}</small></td><td><span class="status-chip" :class="apRunBadgeClass(run)">{{ apRunBadge(run) }}</span><small v-if="apOutcomeLabel(run.outcome) && run.status !== 'RUNNING'" class="muted"> {{ apOutcomeLabel(run.outcome) }}</small></td><td><span v-if="run.status === 'RUNNING'" class="muted">{{ apProgressText(run) || '等待进度…' }}</span><span v-else-if="run.progress && run.progress.percent" class="muted">{{ run.progress.percent }}%</span><span v-else class="muted">—</span><div v-if="run.error" class="muted small">{{ run.error }}</div></td><td>{{ run.backtestRunId ? '#' + run.backtestRunId : '—' }}</td><td>{{ apDurationText(run.durationMs) }}</td><td>{{ run.shadowOpened ?? '—' }} / {{ run.realOpened ?? '—' }}</td><td>{{ dateText(run.startedAt) }}</td><td><button class="text-button" type="button" @click="openOptimizerDetail(Number(run.id))">查看明细</button></td></tr><tr v-if="!optimizerRuns.length"><td colspan="8" class="empty">暂无寻优记录</td></tr></tbody></table></div><div class="run-pager"><button class="btn btn-secondary" type="button" :disabled="optimizerOffset <= 0 || optimizerBusy" @click="optimizerPage(-1)">上一页</button><span class="muted">{{ optimizerOffset + 1 }}–{{ Math.min(optimizerOffset + optimizerRuns.length, optimizerTotal) }} / {{ optimizerTotal }}</span><button class="btn btn-secondary" type="button" :disabled="optimizerOffset + optimizerLimit >= optimizerTotal || optimizerBusy" @click="optimizerPage(1)">下一页</button></div></section></div>
      <aside class="side-column"><section class="panel"><p class="section-kicker">DECISION RULE</p><h2>滚动样本外</h2><p class="muted">先按样本内收益、回撤和交易数筛选冠军，再读取 outOfSample 指标确认泛化能力。V2 不把未覆盖的数据伪装成已校准。</p><dl class="summary-list"><dt>当前预设</dt><dd>{{ optimizerConfig.preset }}</dd><dt>组合上限</dt><dd>{{ optimizerConfig.combos }}</dd><dt>自动提升</dt><dd>{{ optimizerConfig.autoPromote ? '开启' : '关闭' }}</dd><dt>开单类型</dt><dd>{{ optimizerConfig.orderType }}</dd></dl></section></aside>
    </section>
     <section v-else class="reconciliation-layout">
       <section class="panel"><div class="panel-heading"><div><p class="section-kicker">LIVE EVIDENCE / 30 DAYS</p><h2>实盘对账</h2></div><div class="actions"><input v-model="form.instId" class="compact-input" placeholder="instId" /><input v-model="form.algoId" class="compact-input" placeholder="机器人 algoId（可选）" /><button class="btn btn-secondary" :disabled="reconciliationBusy" @click="loadReconciliation">{{ reconciliationBusy ? '查询中…' : '刷新证据' }}</button></div></div>
         <div class="metric-grid"><div><span>机器人</span><strong>{{ selectedAlgoId || '未选择' }}</strong></div><div><span>账户持仓</span><strong>{{ coverage.livePositions ?? marketEvidence.livePositions?.length ?? 0 }}</strong><small>SWAP positions</small></div><div><span>窗口镜像成交</span><strong>{{ coverage.recentFills ?? marketEvidence.recentFills?.length ?? 0 }}</strong><small>最近 30 天</small></div><div><span>镜像末笔成交</span><strong>{{ dateText(lastMirrorFill?.fillTime || lastMirrorFill?.uTime || lastMirrorFill?.ts) }}</strong></div></div>
         <p class="muted">合约：{{ marketEvidence.instId || form.instId }} · 状态：{{ reconciliation.status || marketEvidence.status || '—' }} · 检查时间：{{ dateText(marketEvidence.fetchedAt) }}</p>
       </section>
       <div class="cycle-columns">
         <section class="panel"><div class="panel-heading"><div><p class="section-kicker">CLOSED CYCLES</p><h2>已结束周期</h2></div><span class="muted">{{ endedCycles.length }} 个周期</span></div><div v-for="cycle in endedCycles" :key="cycle.cycleId" class="cycle-card"><div class="cycle-heading"><strong>周期 {{ cycle.cycleId }}</strong><span>订单 {{ cycle.orders?.length || 0 }} 条</span></div><div class="table-wrap"><table><thead><tr><th>类型</th><th>成交价</th><th>张数</th><th>手续费</th><th>状态</th></tr></thead><tbody><tr v-for="(order, index) in cycle.orders || []" :key="order.ordId || index"><td>{{ order.ordType || '—' }}</td><td>{{ num(order.avgFillPx || order.px, 4) }}</td><td>{{ num(order.filledSz || order.sz, 4) }}</td><td>{{ num(order.fee, 6) }}</td><td>{{ order.state || '—' }}</td></tr></tbody></table></div></div><p v-if="!endedCycles.length" class="empty">没有可覆盖的已结束周期。</p></section>
         <section class="panel"><div class="panel-heading"><div><p class="section-kicker">CURRENT CYCLE</p><h2>当前周期</h2></div><span class="status-chip">{{ currentCycle ? '运行中' : '—' }}</span></div><dl class="summary-list"><dt>机器人</dt><dd>{{ selectedAlgoId || '—' }}</dd><dt>持仓张数</dt><dd>{{ botPosition.sz || botPosition.pos || '—' }}</dd><dt>持仓均价</dt><dd>{{ num(botPosition.avgPx || botPosition.avgPrice, 4) }}</dd><dt>止盈挂价</dt><dd>{{ num(botPosition.tpPx, 4) }}</dd></dl><div v-if="currentCycle" class="table-wrap"><table><thead><tr><th>子单</th><th>规则价 / OKX 价</th><th>成交张数</th><th>状态</th></tr></thead><tbody><tr v-for="(order, index) in currentCycle.orders || []" :key="order.ordId || index"><td>{{ order.ordType || '—' }}</td><td>{{ num(order.px, 4) }}</td><td>{{ num(order.filledSz || order.sz, 4) }}</td><td>{{ order.state || '挂单' }}</td></tr></tbody></table></div><p v-else class="empty">没有当前周期子单证据。</p></section>
       </div>
       <section class="panel"><div class="panel-heading"><div><p class="section-kicker">FIRST SAFETY ORDER</p><h2>首档偏差</h2></div><span class="muted">按当前页面阶梯与 OKX 子单对照</span></div><div class="metric-grid"><div><span>旧引擎首档规则价</span><strong>{{ num(plannedFirstSafetyPrice, 4) }}</strong></div><div><span>OKX 首档委托价</span><strong>{{ num(firstSafetyOrder?.px, 4) }}</strong></div><div><span>价格差值</span><strong>{{ num(firstSafetyDelta, 4) }}</strong></div><div><span>最小 tick</span><strong>{{ marketEvidence.tickSz || '—' }}</strong></div></div><p class="muted">覆盖口径：机器人周期子单 + instId + 最近 30 天 OKX 时间字段；未覆盖项会保留在缺口清单。</p></section>
       <section class="panel"><h3>coverage / matching basis</h3><div class="table-wrap"><table><thead><tr><th>项目</th><th>数量或状态</th><th>说明</th></tr></thead><tbody><tr><td>持仓</td><td>{{ coverage.livePositions ?? '—' }}</td><td>当前 SWAP 持仓</td></tr><tr><td>历史周期</td><td>{{ coverage.recentHistory ?? '—' }}</td><td>{{ coverage.historyTimestampUnknown ? '存在时间未知记录' : '时间字段可用' }}</td></tr><tr><td>成交</td><td>{{ coverage.recentFills ?? '—' }}</td><td>{{ coverage.fillTimestampUnknown ? '存在时间未知记录' : '时间字段可用' }}</td></tr><tr><td>归属依据</td><td colspan="2">{{ coverage.matchingBasis || '机器人周期子单 + instId + 时间窗口' }}</td></tr></tbody></table></div><h3>差异与缺口</h3><ul v-if="gaps.length" class="gap-list"><li v-for="gap in gaps" :key="gap">{{ gap }}</li></ul><p v-else class="empty">接口没有返回额外缺口。</p><details v-if="marketEvidence.sources"><summary>原始来源标识</summary><pre>{{ JSON.stringify(marketEvidence.sources, null, 2) }}</pre></details></section>
     </section>
  </main>
    <div v-if="optimizerDetailOpen" class="modal-mask" @click.self="optimizerDetailOpen = false">
      <div class="detail-drawer">
        <div class="panel-heading"><div><p class="section-kicker">OPTIMIZER RUN DETAIL</p><h2>寻优明细 #{{ optimizerDetail?.id || '—' }}</h2></div><button class="btn btn-secondary" type="button" @click="optimizerDetailOpen = false">关闭</button></div>
        <p v-if="optimizerDetailBusy" class="muted">加载明细中…</p>
        <p v-else-if="optimizerDetailError" class="notice notice-error">{{ optimizerDetailError }}</p>
        <template v-else-if="optimizerDetail">
          <div class="metric-grid">
            <div><span>结果</span><strong>{{ apRunBadge(optimizerDetail) }}</strong></div>
            <div><span>总体进度</span><strong>{{ optimizerDetail.progress?.percent ?? 0 }}%</strong></div>
            <div><span>耗时</span><strong>{{ apDurationText(optimizerDetail.durationMs) }}</strong></div>
            <div><span>影子 / 真实</span><strong>{{ optimizerDetail.shadowOpened }} / {{ optimizerDetail.realOpened }}</strong></div>
            <div><span>提升策略</span><strong>{{ optimizerDetail.strategyId ? '#' + optimizerDetail.strategyId : '未提升' }}</strong></div>
          </div>
          <p v-if="optimizerDetail.note" class="muted">{{ optimizerDetail.note }}</p>
          <p v-if="optimizerDetail.error" class="notice notice-error">{{ optimizerDetail.error }}</p>
          <ul v-if="optimizerDetail.blockedReasons && optimizerDetail.blockedReasons.length" class="gap-list"><li v-for="(reason, i) in optimizerDetail.blockedReasons" :key="i">{{ reason }}</li></ul>
          <h3>回测批次</h3>
          <div v-if="optimizerDetail.batches && optimizerDetail.batches.length" class="table-wrap"><table><thead><tr><th>预设</th><th>回测</th><th>状态</th><th>阶段</th><th>币数</th><th>组合</th><th>精调</th><th>判定</th><th>操作</th></tr></thead><tbody><tr v-for="(b, i) in optimizerDetail.batches" :key="i"><td>{{ b.preset || '—' }}</td><td>{{ b.backtestRunId ? '#' + b.backtestRunId : '—' }}</td><td>{{ b.backtestStatus || b.status || '—' }}</td><td>{{ b.phase || '—' }}</td><td>{{ b.coinDone ?? '—' }} / {{ b.coinTotal ?? '—' }}</td><td>{{ b.combosDone ?? '—' }} / {{ b.combosTotal ?? '—' }}</td><td>{{ b.refineDone ?? '—' }} / {{ b.refineTotal ?? '—' }}</td><td><span v-if="b.verdicts">{{ Object.entries(b.verdicts).map(([k, v]) => k + ' ' + v).join(' · ') }}</span><span v-else>—</span></td><td><button v-if="b.backtestRunId" class="text-button" type="button" @click="openBacktestFromOptimizer(b.backtestRunId)">查看回测</button><span v-else>—</span></td></tr></tbody></table></div>
          <p v-else class="muted">这条记录没有关联的回测批次。</p>
          <details v-if="optimizerDetail.detail" class="raw-detail"><summary>原始明细 JSON</summary><pre>{{ JSON.stringify(optimizerDetail.detail, null, 2) }}</pre></details>
        </template>
      </div>
    </div>
</template>

<style scoped>
:global(:root) { --v2-panel: var(--surface, #fff); --v2-panel-2: var(--surface-2, #f7f8fa); --v2-border: var(--border, #dfe3e8); --v2-text: var(--text, #18212b); --v2-muted: var(--muted, #66717d); --v2-accent: var(--accent, #1769aa); --v2-success: var(--success, #2d8a68); --v2-danger: var(--danger, #c34b4b); }
.page-v2 { max-width: 1440px; margin: 0 auto; padding: 32px; color: var(--v2-text); }
.page-header, .panel-heading, .actions, .form-footer { display: flex; align-items: center; justify-content: space-between; gap: 16px; } .page-header { margin-bottom: 24px; align-items: flex-end; } .eyebrow, .section-kicker { color: var(--v2-muted); font-size: 11px; letter-spacing: .1em; margin: 0 0 6px; } h1, h2, h3, p { margin-top: 0; } h1 { margin-bottom: 8px; font-size: 30px; } h2 { margin-bottom: 0; font-size: 18px; } h3 { margin: 20px 0 12px; font-size: 14px; } .subhead, .muted, .empty { color: var(--v2-muted); }
.tabs { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; margin-bottom: 24px; border-bottom: 1px solid var(--v2-border); } .tab { min-height: 58px; padding: 12px 16px; text-align: left; color: var(--v2-muted); background: transparent; border: 0; border-bottom: 2px solid transparent; cursor: pointer; } .tab strong, .tab small { display: block; } .tab small { margin-top: 4px; font-size: 11px; } .tab.active { color: var(--v2-accent); border-bottom-color: var(--v2-accent); }
.workspace-grid { display: grid; grid-template-columns: minmax(0, 1fr) 360px; gap: 20px; align-items: start; } .main-column, .side-column { display: grid; gap: 20px; min-width: 0; } .panel { border: 1px solid var(--v2-border); background: var(--v2-panel); padding: 22px; border-radius: 8px; } .panel-heading { margin-bottom: 20px; align-items: flex-start; } .panel-heading .muted { font-size: 12px; text-align: right; }
.config-form { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 16px; } .field { display: grid; gap: 6px; color: var(--v2-muted); font-size: 12px; } input, select, .compact-input { width: 100%; box-sizing: border-box; min-height: 38px; border: 1px solid var(--v2-border); background: var(--v2-panel-2); color: var(--v2-text); padding: 8px 10px; border-radius: 4px; } .compact-input { width: 210px; }
.form-footer { grid-column: span 2; padding-top: 16px; border-top: 1px solid var(--v2-border); align-items: flex-end; } .field-errors, .notice { margin: 0; font-size: 12px; } .field-errors, .notice-error { color: var(--v2-danger); } .notice-success { color: var(--v2-success); }
.btn { min-height: 36px; border: 1px solid var(--v2-border); border-radius: 4px; padding: 8px 14px; cursor: pointer; font: inherit; } .btn:disabled { cursor: not-allowed; opacity: .55; } .btn-primary { color: #fff; background: var(--v2-accent); border-color: var(--v2-accent); } .btn-secondary { color: var(--v2-text); background: transparent; } .status-chip { display: inline-flex; border: 1px solid var(--v2-border); border-radius: 999px; color: var(--v2-muted); font-size: 11px; padding: 4px 8px; white-space: nowrap; } .status-chip.done, .status-chip.success { color: var(--v2-success); border-color: currentColor; } .status-chip.failed { color: var(--v2-danger); border-color: currentColor; }
.table-wrap { overflow-x: auto; } table { width: 100%; border-collapse: collapse; min-width: 620px; } th, td { border-bottom: 1px solid var(--v2-border); padding: 10px 8px; text-align: right; font-size: 12px; font-variant-numeric: tabular-nums; } th:first-child, td:first-child { text-align: left; } th { color: var(--v2-muted); font-weight: 500; } .summary-list { display: grid; grid-template-columns: 1fr auto; gap: 12px 16px; margin: 0; } .summary-list dt { color: var(--v2-muted); font-size: 12px; } .summary-list dd { margin: 0; font-size: 13px; font-variant-numeric: tabular-nums; text-align: right; } .text-button { border: 0; padding: 0; color: var(--v2-accent); background: transparent; cursor: pointer; font: inherit; font-size: 12px; }
.run-focus { display: grid; gap: 8px; border-left: 3px solid var(--v2-accent); padding-left: 12px; margin-bottom: 16px; } .run-focus span, .run-focus small { color: var(--v2-muted); } .run-list { list-style: none; padding: 0; margin: 0; display: grid; gap: 2px; } .run-item { width: 100%; display: grid; grid-template-columns: auto auto; gap: 4px 10px; padding: 10px 0; border: 0; border-bottom: 1px solid var(--v2-border); color: var(--v2-text); background: transparent; cursor: pointer; text-align: left; } .run-item span { color: var(--v2-muted); text-align: right; } .run-item small { grid-column: span 2; color: var(--v2-muted); font-size: 11px; }
.ladder-meta, .evidence-grid, .metric-grid, .range-grid { display: grid; gap: 10px; } .ladder-meta { grid-template-columns: repeat(3, 1fr); margin-bottom: 14px; } .ladder-meta span { color: var(--v2-muted); font-size: 11px; } .ladder-meta b { display: block; margin-top: 3px; color: var(--v2-text); font-size: 13px; } .metric-grid { grid-template-columns: repeat(5, minmax(0, 1fr)); margin: 16px 0; } .metric-grid > div, .evidence-grid > div, .range-grid > div { padding: 12px; background: var(--v2-panel-2); border: 1px solid var(--v2-border); border-radius: 5px; } .metric-grid span, .evidence-grid span, .evidence-grid small { display: block; color: var(--v2-muted); font-size: 11px; } .metric-grid strong, .evidence-grid strong { display: block; margin-top: 5px; font-size: 15px; font-variant-numeric: tabular-nums; } .evidence-grid { grid-template-columns: repeat(4, 1fr); } .evidence-grid small { margin-top: 4px; }
.equity-chart { height: 120px; display: flex; align-items: end; gap: 3px; padding: 12px 4px 0; margin: 18px 0; background: var(--v2-panel-2); border-bottom: 1px solid var(--v2-border); } .equity-chart span { flex: 1; min-width: 2px; background: var(--v2-accent); opacity: .75; } .range-section { margin-top: 22px; padding-top: 16px; border-top: 1px solid var(--v2-border); } .range-grid { grid-template-columns: repeat(4, 1fr); } .range-grid span, .range-grid strong { display: block; } .range-grid span { color: var(--v2-muted); font-size: 11px; } .range-grid strong { margin-top: 6px; font-size: 13px; } .range-inputs { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 6px; margin-top: 6px; } .range-inputs input { min-height: 30px; padding: 4px 6px; font-size: 12px; } .range-inputs input:disabled { opacity: .6; }
.reconciliation-layout { display: grid; gap: 20px; } .cycle-columns { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 20px; } .cycle-card { border-top: 1px solid var(--v2-border); padding-top: 12px; margin-top: 12px; } .cycle-heading { display: flex; justify-content: space-between; gap: 12px; color: var(--v2-muted); font-size: 12px; } .gap-list { margin: 0; padding-left: 20px; color: var(--v2-danger); font-size: 13px; } pre { overflow: auto; padding: 12px; background: var(--v2-panel-2); font-size: 11px; }
@media (max-width: 1000px) { .page-v2 { padding: 20px; } .workspace-grid { grid-template-columns: 1fr; } .side-column { grid-template-columns: repeat(2, minmax(0, 1fr)); } .side-column .panel:last-child { grid-column: span 2; } .metric-grid { grid-template-columns: repeat(3, 1fr); } }
@media (max-width: 650px) { .page-header, .form-footer, .panel-heading { align-items: stretch; flex-direction: column; } .tabs { grid-template-columns: 1fr; } .config-form { grid-template-columns: 1fr; } .form-footer { grid-column: auto; } .actions { width: 100%; flex-wrap: wrap; } .actions .btn { flex: 1; } .side-column { grid-template-columns: 1fr; } .side-column .panel:last-child { grid-column: auto; } .metric-grid, .evidence-grid, .range-grid { grid-template-columns: repeat(2, 1fr); } .compact-input { width: 100%; } }

.run-pager { display: flex; align-items: center; gap: 10px; justify-content: flex-end; margin-top: 12px; }
.detail-drawer { width: min(1040px, 96vw); max-height: 88vh; overflow-y: auto; background: var(--v2-panel); border: 1px solid var(--v2-border); border-radius: 10px; padding: 22px; }
.modal-mask { position: fixed; inset: 0; background: var(--color-overlay, rgba(0,0,0,.55)); z-index: 80; display: flex; align-items: center; justify-content: center; padding: 20px; }
.raw-detail { margin-top: 16px; } .raw-detail pre { max-height: 280px; }
</style>
