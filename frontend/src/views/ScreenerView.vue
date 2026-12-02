<script setup lang="ts">
/* 选币筛选 → 开单：GET /latest 看本轮结果，POST /run 立刻跑一轮，POST /signals/{id}/take 开影子单 */
import { computed, onMounted, reactive, ref } from 'vue'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { usePolling } from '../composables/usePolling'
import { fmtTime } from '../lib/format'
import ScreenTable from './screener/ScreenTable.vue'
import RejectDrawer from './screener/RejectDrawer.vue'
import SignalList from './screener/SignalList.vue'
import {
  SCREENER_POLL_MS,
  SCREENER_SIGNAL_LIMIT,
  runSummary,
  weightsText,
  type ScreenRow,
  type SignalRow,
  type SnapshotMeta
} from './screener/logic'

const state = reactive({
  loading: true,
  running: false,
  error: '',
  notice: '',
  passedOnly: true,
  meta: null as SnapshotMeta | null,
  rows: [] as ScreenRow[],
  picked: null as ScreenRow | null,
  signals: [] as SignalRow[],
  signalsLoading: false,
  signalsError: '',
  busyId: 0,
  toast: ''
})

const nowMs = ref(Date.now())
const autoRefresh = ref(true)

async function loadLatest(manual: boolean): Promise<void> {
  if (manual) state.loading = true
  try {
    const data = await apiGet<any>(EP.strategyScreenerLatest, {
      limit: 100,
      passedOnly: state.passedOnly
    })
    if (data && data.snapshot) {
      state.meta = data.snapshot as SnapshotMeta
      state.rows = (data.rows || []) as ScreenRow[]
      state.notice = ''
    } else {
      state.meta = null
      state.rows = []
      state.notice = (data && data.notice) || '还没有筛过'
    }
    state.error = ''
  } catch (err: any) {
    state.error = err && err.message ? err.message : String(err)
  } finally {
    state.loading = false
  }
}

async function loadSignals(): Promise<void> {
  state.signalsLoading = true
  try {
    const data = await apiGet<any>(EP.strategyScreenerSignals, { limit: SCREENER_SIGNAL_LIMIT })
    state.signals = (data && data.signals ? data.signals : []) as SignalRow[]
    state.signalsError = ''
  } catch (err: any) {
    state.signalsError = err && err.message ? err.message : String(err)
  } finally {
    state.signalsLoading = false
  }
}

function refresh(): void {
  nowMs.value = Date.now()
  void loadLatest(false)
  void loadSignals()
}

async function runOnce(): Promise<void> {
  state.running = true
  state.error = ''
  try {
    const data = await apiPost<any>(EP.strategyScreenerRun)
    const passed = data && data.snapshot ? data.snapshot.passedCount : 0
    const signals = data && data.signals ? data.signals.length : 0
    state.toast = '跑完：通过 ' + passed + ' 个，产出 ' + signals + ' 条信号（' +
      (data && data.elapsedMs ? data.elapsedMs : 0) + ' ms）'
    state.picked = null
    await loadLatest(false)
    await loadSignals()
  } catch (err: any) {
    state.error = err && err.message ? err.message : String(err)
  } finally {
    state.running = false
  }
}

async function take(id: number): Promise<void> {
  state.busyId = id
  state.toast = ''
  try {
    const data = await apiPost<any>(EP.strategyScreenerTake(id))
    const pos = data && data.position ? data.position : {}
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

/* 只切视图不过滤地重取：passedOnly 变了要重新问后端 */
function switchPassedOnly(): void {
  state.picked = null
  void loadLatest(true)
}

const weightsLine = computed<string>(() => weightsText(state.meta ? state.meta.weights : null))
const summaryLine = computed<string>(() => runSummary(state.meta))

usePolling(refresh, SCREENER_POLL_MS, { enabled: computed(() => autoRefresh.value) })

onMounted(() => {
  void loadLatest(true)
  void loadSignals()
})
</script>

<template>
  <section class="page" data-page="screener">
    <div class="page-head">
      <h1>选币筛选</h1>
      <p class="muted">
        硬过滤（USDT 永续 / 上市 180d / 杠杆 ≥5x / 流动性与点差 / 30d 1H 覆盖 ≥98%）→ 五因子分位打分选 top-n
        → 生成开单信号。采纳信号按最低可开张数开<b>影子单</b>，v1 不自动真实下单。
      </p>
    </div>

    <div class="page-actions">
      <button class="btn btn-primary" type="button" :disabled="state.running" :aria-busy="state.running ? 'true' : 'false'" @click="runOnce">
        {{ state.running ? '筛选中…' : '立刻跑一轮' }}
      </button>
      <button class="btn btn-sm" type="button" @click="refresh">刷新</button>
      <label class="check inline">
        <input v-model="state.passedOnly" type="checkbox" @change="switchPassedOnly" />
        <span>只看通过者</span>
      </label>
      <label class="check inline">
        <input v-model="autoRefresh" type="checkbox" />
        <span>自动刷新 10s</span>
      </label>
    </div>

    <div v-if="state.error" class="alert danger">{{ state.error }}</div>
    <div v-else-if="state.toast" class="alert ok">{{ state.toast }}</div>
    <div v-if="state.notice" class="alert">{{ state.notice }}</div>

    <div class="card-row">
      <div class="card stat-card">
        <div class="stat-label">本轮池 / 通过</div>
        <div class="stat-value">{{ state.meta ? state.meta.passedCount + '/' + state.meta.universeSize : '-' }}</div>
        <div class="stat-sub">{{ summaryLine }}</div>
      </div>
      <div class="card stat-card">
        <div class="stat-label">快照</div>
        <div class="stat-value">{{ state.meta ? '#' + state.meta.id : '-' }}</div>
        <div class="stat-sub">{{ state.meta ? fmtTime(state.meta.createdAtMs) + ' · ' + state.meta.runId : '还没有跑过' }}</div>
      </div>
      <div class="card stat-card">
        <div class="stat-label">权重</div>
        <div class="stat-value">{{ state.meta ? state.meta.params ? state.meta.params.topN : '-' : '-' }}</div>
        <div class="stat-sub">{{ weightsLine }}</div>
      </div>
    </div>

    <ScreenTable :rows="state.rows" :loading="state.loading" :error="''" @pick="state.picked = $event" />

    <RejectDrawer :row="state.picked" @close="state.picked = null" />

    <SignalList
      :signals="state.signals"
      :loading="state.signalsLoading"
      :error="state.signalsError"
      :busy-id="state.busyId"
      :now-ms="nowMs"
      @take="take"
    />
  </section>
</template>