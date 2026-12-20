<script setup lang="ts">
import { computed, onMounted, reactive, ref, watch } from 'vue'
import MetricStrip from '../components/MetricStrip.vue'
import { useSectionRead } from '../composables/useSectionRead'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { usePolling } from '../composables/usePolling'
import { fmtTime } from '../lib/format'
import { useUiStore } from '../stores/ui'
import ScreenTable from './screener/ScreenTable.vue'
import RejectDrawer from './screener/RejectDrawer.vue'
import SignalList from './screener/SignalList.vue'
import RealOrderPanel from './screener/RealOrderPanel.vue'
import RealOrderDialog from './screener/RealOrderDialog.vue'
import {
  SCREENER_POLL_MS,
  SCREENER_SIGNAL_LIMIT,
  groupScreenRows, labelOfReject, takeEnabled,
  weightsText,
  type ScreenRow,
  type SignalRow,
  type SnapshotMeta
} from './screener/logic'
import {
  eligibleCount, normalizeRealOrders, normalizeRealStatus, realBatchSummary, realStatusReady,
  realStatusSummary, realSwitchBody, realTakeGuard,
  type RealBatchResp, type RealBotRow, type RealCreatedResp, type RealPreviewBatchResp, type RealPreviewItem,
  type RealPreviewOneResp, type RealStatus
} from './screener/realOrder'

const latest = useSectionRead<{ snapshot?: SnapshotMeta; rows?: ScreenRow[]; notice?: string }>()
const ui = useUiStore()
const recent = useSectionRead<{ signals?: SignalRow[] }>()
const meta = computed(() => latest.data.value?.snapshot)
const grouped = computed(() => groupScreenRows(meta.value ? latest.data.value?.rows ?? [] : []))
const filter = ref('all')
const pickedId = ref('')
const visible = computed(() => grouped.value.contracts.filter(row => {
  switch (filter.value) {
    case 'all': return true
    case 'passed': return row.passed
    case 'rejected': return !row.passed
    default: return row.reasons.includes(filter.value)
  }
}))
const picked = computed(() => visible.value.find(row => row.instId === pickedId.value) ?? null)
function select(key: string) {
  pickedId.value = ''
  filter.value = key
}
watch(() => meta.value?.id, () => select('all'))
const metrics = computed(() => {
  const { passedCount, rejectedCount, universeSize } = meta.value ?? {}
  const total = passedCount != null && rejectedCount != null ? passedCount + rejectedCount : null
  const rate = total ? Number(((passedCount! / total) * 100).toFixed(2)) + '%' : total === 0 ? '无样本' : '缺少计数'
  return [
    { label: '本轮已评估', value: total ?? '—', hint: '合约池 ' + (universeSize ?? '—'), action: 'all' },
    { label: '通过', value: passedCount ?? '—', action: 'passed', tone: 'good' },
    { label: '落选', value: rejectedCount ?? '—', action: 'rejected', tone: 'warn' },
    { label: '通过率', value: rate, hint: '通过 / 已评估' }
  ]
})

const state = reactive({ running: false, error: '', busyId: 0, toast: '' })
const realStatus = ref<RealStatus | null>(null)
const realOrders = ref<RealBotRow[]>([])
const switching = ref(false)
const real = reactive({
  open: false, mode: 'single' as 'single' | 'batch', items: [] as RealPreviewItem[],
  submitting: false, loading: false, error: ''
})
const batchSnapshotId = ref<number | null>(null)
// 已收到影子仓位回执时，迟到的待采纳快照不能重新启用该操作。
const taken = reactive(new Set<number>())
const signals = computed(() => (recent.data.value?.signals ?? []).map(row =>
  taken.has(row.id) && row.status === 'PENDING' ? { ...row, status: 'TAKEN' } : row
))
const nowMs = ref(Date.now())
const autoRefresh = ref(true)
function loadLatest() {
  return latest.load('latest', signal => apiGet(EP.strategyScreenerLatest, { limit: 500, passedOnly: false }, signal))
}
function loadSignals() {
  return recent.load('signals', signal => apiGet(EP.strategyScreenerSignals, { limit: SCREENER_SIGNAL_LIMIT }, signal))
}
async function loadReal(): Promise<void> {
  const [statusResult, ordersResult] = await Promise.allSettled([
    apiGet(EP.strategyScreenerRealStatus),
    apiGet(EP.strategyScreenerRealOrders, { limit: 20 })
  ])
  if (statusResult.status === 'fulfilled') {
    const next = normalizeRealStatus(statusResult.value)
    if (next) realStatus.value = next
  }
  if (ordersResult.status === 'fulfilled') realOrders.value = normalizeRealOrders(ordersResult.value)
}

function refresh(): void {
  nowMs.value = Date.now()
  void loadLatest()
  void loadSignals()
  void loadReal()
}

async function runOnce(): Promise<void> {
  if (state.running) return
  state.running = true
  state.error = ''
  try {
    const data = await apiPost<any>(EP.strategyScreenerRun)
    const passed = data && data.snapshot ? data.snapshot.passedCount : 0
    const signals = data && data.signals ? data.signals.length : 0
    state.toast = '跑完：通过 ' + passed + ' 个，产出 ' + signals + ' 条信号（' +
      (data && data.elapsedMs ? data.elapsedMs : 0) + ' ms）'
    pickedId.value = ''
    await loadLatest()
    await loadSignals()
  } catch (err: any) {
    state.error = err && err.message ? err.message : String(err)
  } finally {
    state.running = false
  }
}

async function take(id: number): Promise<void> {
  nowMs.value = Date.now()
  const signal = signals.value.find(row => row.id === id)
  if (!signal || state.busyId || recent.error.value || !takeEnabled(signal, nowMs.value)) return
  state.error = ''
  state.busyId = id
  state.toast = ''
  try {
    const data = await apiPost<any>(EP.strategyScreenerTake(id))
    const pos = data && data.position ? data.position : {}
    if (pos.id != null) taken.add(id)
    const blockers = data && data.gate && data.gate.blockers ? data.gate.blockers.length : 0
    state.toast = '已开影子单 #' + (pos.id === undefined ? '?' : pos.id) + ' ' + (pos.instId || '') +
      '（张数 ' + (pos.sz === undefined ? '-' : pos.sz) + '）；闸门提示 ' + blockers + ' 项，v1 不自动真实下单'
    await loadSignals()
  } catch (err: any) {
    state.error = err && err.message ? err.message : String(err)
  } finally {
    state.busyId = 0
  }
}

function applyRealStatus(raw: unknown): void {
  const next = normalizeRealStatus(raw)
  if (next) realStatus.value = next
}

function errText(err: any): string {
  return err && err.message ? err.message : String(err)
}

async function previewReal(id: number): Promise<void> {
  if (real.loading) return
  real.loading = true
  real.error = ''
  try {
    const data = await apiPost<RealPreviewOneResp>(EP.strategyScreenerRealPreview(id))
    applyRealStatus(data.status)
    real.items = data.item ? [data.item] : []
    real.mode = 'single'
    real.open = true
  } catch (err: any) {
    state.error = errText(err)
  } finally {
    real.loading = false
  }
}

async function previewRealBatch(): Promise<void> {
  const snapshotId = meta.value?.id
  if (snapshotId == null) { state.error = '还没有快照，无法批量预览'; return }
  if (real.loading) return
  real.loading = true
  real.error = ''
  try {
    const data = await apiPost<RealPreviewBatchResp>(EP.strategyScreenerRealPreviewBatch, { snapshotId })
    applyRealStatus(data.status)
    real.items = Array.isArray(data.items) ? data.items : []
    real.mode = 'batch'
    batchSnapshotId.value = data.snapshotId == null ? snapshotId : Number(data.snapshotId)
    real.open = true
  } catch (err: any) {
    state.error = errText(err)
  } finally {
    real.loading = false
  }
}

async function confirmReal(): Promise<void> {
  if (real.submitting) return
  const guard = real.mode === 'single'
    ? realTakeGuard(real.items[0], realStatus.value)
    : (!realStatusReady(realStatus.value) ? '真实开单未就绪' : (eligibleCount(real.items) <= 0 ? '没有可开单的信号' : ''))
  if (guard) { real.error = '不能确认：' + guard; return }
  real.submitting = true
  real.error = ''
  try {
    if (real.mode === 'single') {
      const data = await apiPost<RealCreatedResp>(EP.strategyScreenerRealTake(real.items[0].signalId))
      state.toast = data.notice || ('真实马丁已创建 ' + (data.instId || '') + (data.algoId ? '，algoId=' + data.algoId : ''))
    } else {
      const snapshotId = batchSnapshotId.value == null ? meta.value?.id : batchSnapshotId.value
      const data = await apiPost<RealBatchResp>(EP.strategyScreenerRealBatch, { snapshotId })
      state.toast = '批量真实开单：' + realBatchSummary(data)
    }
    real.open = false
    await Promise.all([loadSignals(), loadReal()])
  } catch (err: any) {
    real.error = errText(err)
  } finally {
    real.submitting = false
  }
}

function closeReal(): void { if (!real.submitting) { real.open = false; real.error = '' } }

/* 手动开启/关闭选币真实开单：开关切换经确认框二次确认（开启自动带后端确认口令）；后端落库后回读状态 */
async function toggleRealEnabled(enabled: boolean, confirm: string): Promise<void> {
  if (switching.value) return
  const ok = enabled
    ? await ui.confirmDialog('开启真实开单',
      '<p>开启后，选币筛选的<b>真实马丁开单</b>将允许用真实资金下单。下单前仍需通过实盘门禁、每日额度、存活机器人数与去重检查。</p>', '确认开启')
    : await ui.confirmDialog('关闭真实开单',
      '<p>关闭后立即阻止新的真实开单；已经创建的机器人不会被停止，可在「订单」页手动处理。</p>', '确认关闭')
  if (!ok) return
  switching.value = true
  try {
    const data = await apiPost<RealStatus>(EP.strategyScreenerRealEnabled, realSwitchBody(enabled, confirm))
    applyRealStatus(data)
    state.error = ''
    state.toast = enabled
      ? '真实开单已开启：' + realStatusSummary(realStatus.value) + (realStatusReady(realStatus.value) ? '' : '（仍有未就绪项，见下方原因）')
      : '真实开单已关闭：不会再新建真实订单；已创建的机器人不受影响'
    await loadReal()
  } catch (err: any) {
    state.error = '切换真实开单开关失败：' + errText(err)
    await loadReal()
  } finally {
    switching.value = false
  }
}

usePolling(refresh, SCREENER_POLL_MS, { enabled: autoRefresh })
onMounted(refresh)
</script>

<template>
  <section class="page screener" data-page="screener">
    <div class="page-head">
      <div>
        <h1>选币筛选</h1>
        <span class="muted" v-if="meta">快照 #{{ meta.id }} · {{ fmtTime(meta.createdAtMs) }} · 取前 {{ meta.params?.topN ?? '—' }} 名生成信号</span>
      </div>
      <div class="page-actions">
        <label><input v-model="autoRefresh" type="checkbox" /> 自动刷新 10s</label>
        <button type="button" class="btn" @click="refresh">刷新</button>
        <button type="button" class="btn btn-primary" :disabled="state.running" @click="runOnce">
          {{ state.running ? '筛选中…' : '立刻跑一轮' }}
        </button>
      </div>
    </div>
    <div v-if="state.error" class="alert danger">{{ state.error }}</div>
    <div v-else-if="state.toast" class="alert ok">{{ state.toast }}</div>
    <div v-if="latest.error.value" class="alert danger">
      {{ latest.error.value }} <span v-if="latest.updated.value">上次成功 {{ fmtTime(latest.updated.value) }}</span>
      <button class="btn btn-xs" @click="loadLatest">重试快照</button>
    </div>
    <div v-if="latest.data.value && !meta" class="alert">{{ latest.data.value.notice || '还没有筛过' }}</div>
    <MetricStrip :items="metrics" @select="select" />
    <div class="card">
      <div class="card-head">
        <h2>落选原因</h2>
        <span class="muted">已加载 {{ grouped.contracts.length }} 个合约 · 最多 500 行 · 每项按合约去重，原因可重叠</span>
      </div>
      <div class="filters">
        <button v-for="(label, key) in { all: '全部', passed: '只看通过者', rejected: '全部落选' }"
          :key="key" class="btn btn-sm" :aria-pressed="filter === key" @click="select(key)">{{ label }}</button>
        <button v-for="[code, count] in grouped.reasons" :key="code" class="btn btn-sm"
          :aria-pressed="filter === code" @click="select(code)">{{ labelOfReject(code) }} · {{ count }}</button>
      </div>
      <details v-if="meta" class="muted">
        <summary>五因子权重与筛选范围</summary>
        {{ weightsText(meta.weights) }} · USDT 永续，按上市时间、杠杆、流动性、点差与行情覆盖率过滤
      </details>
    </div>
    <div class="columns" :class="{ split: picked }">
      <ScreenTable :rows="visible" :loading="latest.loading.value" error="" @pick="pickedId = $event.instId" />
      <RejectDrawer :row="picked" @close="pickedId = ''" />
    </div>
    <RealOrderPanel :status="realStatus" :orders="realOrders" :loading="real.loading" :busy="real.loading"
      :snapshot-id="meta ? meta.id : null" :switching="switching" @batch-preview="previewRealBatch" @retry="loadReal"
      @toggle-real-enabled="toggleRealEnabled" />
    <SignalList :signals="signals" :loading="recent.loading.value"
      :updated="recent.updated.value" @retry="loadSignals"
      :error="recent.error.value" :busy-id="state.busyId" :now-ms="nowMs" @take="take"
      @real-preview="previewReal" />
    <RealOrderDialog :open="real.open" :mode="real.mode" :items="real.items" :status="realStatus"
      :submitting="real.submitting" :error="real.error" @confirm="confirmReal" @close="closeReal" />
  </section>
</template>

<style scoped>
.screener, .columns > * { min-width: 0; overflow-wrap: anywhere; }
.filters { display: flex; flex-wrap: wrap; gap: 8px; margin-bottom: 12px; }
.filters [aria-pressed=true] { color: var(--brand); border-color: currentColor; }
.columns { display: grid; grid-template-columns: minmax(0, 1fr); gap: 16px; align-items: start; }
.columns :deep(.table-wrap) { max-height: 420px; overflow: auto; }
@media (min-width: 1150px) { .columns.split { grid-template-columns: repeat(2, minmax(0, 1fr)); } }
</style>
