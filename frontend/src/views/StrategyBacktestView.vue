<script setup lang="ts">
/* 策略回测页：legacy index.html data-page="strategy-backtest" + app.js 第 14b 区（约 3400~4340）1:1 迁移。
   四块：提交区 / 批次列表 / 批次详情 + 结果排行 / 冠军明细（资金曲线 + 逐笔）。
   状态全在 btSession 的单例里，组件只做渲染与事件转发，切路由不会重复挂监听或定时器。 */
import { computed, nextTick, onMounted, onUnmounted, reactive, watch } from 'vue'
import { fmtTime } from '../lib/format'
import MetricStrip from '../components/MetricStrip.vue'
import { btOosRate, btRate, btWinRate } from './strategy-backtest/btLogic'
import { usePolling } from '../composables/usePolling'
import { BT_POLL_MS, btHasActiveRun, btQuickRange, btRunsSummary, btSampleForm, type BtSubmitFormState } from './strategy-backtest/btLogic'
import { btPageSession, newBtForm } from './strategy-backtest/btSession'
import BtAutopilotCard from './strategy-backtest/BtAutopilotCard.vue'
import BtSubmitForm from './strategy-backtest/BtSubmitForm.vue'
import BtRunsTable from './strategy-backtest/BtRunsTable.vue'
import BtRunDetail from './strategy-backtest/BtRunDetail.vue'
import BtResultsTable from './strategy-backtest/BtResultsTable.vue'
import BtChampion from './strategy-backtest/BtChampion.vue'

const compact = window.innerWidth <= 720
const session = btPageSession()
const { state, active, champAgg, champCoin, champCoins } = session

/* 表单不与 state 混放：提交成功后保留用户填的值（legacy 行为） */
const form = reactive<BtSubmitFormState>(newBtForm())

const hasActive = computed(() => btHasActiveRun(state.runs) || active.value)
const runsSummary = computed(() => btRunsSummary(state.runsTotal, state.runs.length, hasActive.value))

const overview = computed(() => {
  const runs = state.runs
  const failed = runs.filter(row => row.status === 'FAILED')
  const busy = runs.filter(row => btHasActiveRun([row]))
  const first = busy[0]
  return [
    { label: '已加载批次', value: state.runsLoaded ? runs.length : '—', hint: '最多 20 个' },
    { label: '等待 / 运行中', value: state.runsLoaded ? busy.length : '—', tone: 'info',
      hint: first ? '#' + first.id + ' 参数 ' + (first.combosDone ?? '—') + '/' + (first.combosTotal ?? '—') : '',
      action: first?.id.toString() },
    { label: '已完成', value: state.runsLoaded ? runs.filter(row => row.status === 'DONE').length : '—', tone: 'good' },
    { label: '失败', value: state.runsLoaded ? failed.length : '—', tone: 'bad', action: failed[0]?.id.toString(),
      hint: failed.length ? '#' + failed[0].id + ' ' + (failed[0].error || '未提供原因') : '' }
  ]
})
const bestMetrics = computed(() => {
  const row = state.detail?.best
  if (!row) return []
  return [
    { label: '净收益率', value: btRate(row.netPnlPct), tone: row.netPnlPct == null ? '' : row.netPnlPct < 0 ? 'bad' : 'good' },
    { label: '最大回撤', value: btRate(row.maxDrawdownPct), tone: 'warn' },
    { label: '胜率', value: btWinRate(row) },
    { label: '交易数', value: row.tradeCount ?? '缺数据' },
    { label: '样本外收益', value: btOosRate(row) }
  ]
})

/* ---------- 表单动作 ---------- */
function onSubmit(): void {
  void session.submit(form)
}

function onSample(): void {
  Object.assign(form, btSampleForm(Date.now()))
}

function onQuick(days: number): void {
  Object.assign(form, btQuickRange(days, Date.now()))
}

function onClear(): void {
  form.start = ''
  form.end = ''
}

/* ---------- 列表 / 详情 ---------- */
async function openRun(id: number): Promise<void> {
  void session.openRun(id)
  await nextTick()
  const node = document.getElementById('bt-detail')
  node?.focus({ preventScroll: true })
  if (node && typeof node.scrollIntoView === 'function') node.scrollIntoView({ block: 'start', behavior: 'smooth' })
}

function refreshNow(): void {
  void session.loadRuns(false)
  if (state.selectedId) void session.loadDetail(state.selectedId, false)
}

/* ---------- 轮询：列表有 PENDING/RUNNING（或当前详情仍在跑）时每 2 秒刷新 ---------- */
let disposed = false
async function tick(): Promise<void> {
  await session.loadRuns(true)
  if (!disposed && state.selectedId && active.value) await session.loadDetail(state.selectedId, true)
}

const polling = usePolling(() => tick(), BT_POLL_MS, { enabled: hasActive, immediate: false })

watch(hasActive, () => {
  polling.restart()
})

onMounted(() => {
  void session.loadRuns(false)
  if (state.selectedId) void session.openRun(state.selectedId)
})
onUnmounted(() => {
  disposed = true
  session.stopReads()
})
</script>

<template>
  <section class="page" data-page="strategy-backtest">
    <div class="page-head">
      <div>
        <h1>策略回测</h1>
        <p class="muted">点批次查看回测结果 · 摘要仅统计最近加载的批次</p>
      </div>
      <div class="page-actions">
        <span class="muted" v-if="state.runsLoaded">{{ runsSummary }} · 更新于 {{ fmtTime(state.runsUpdated) }}</span>
        <button class="btn btn-primary" type="button" @click="refreshNow">刷新列表</button>
      </div>
    </div>

    <div v-if="state.runsError" class="alert danger">
      {{ state.runsError }} <span v-if="state.runsUpdated">上次成功 {{ fmtTime(state.runsUpdated) }}</span>
      <button class="btn btn-xs" @click="session.loadRuns()">重试列表</button>
    </div>
    <MetricStrip :items="overview" @select="openRun(Number($event))" />

    <div v-if="state.error" class="alert danger">{{ state.error }}</div>

    <BtRunsTable
      :runs="state.runs"
      :loading="state.runsLoading"
      :error="state.runsError"
      :selected-id="state.selectedId"
      @open="openRun"
    />

    <div v-if="state.selectedId" id="bt-detail" tabindex="-1" @keydown.esc="session.closeRun()">
      <div class="card-head">
        <h2>批次 #{{ state.selectedId }} · {{ bestMetrics.length ? '冠军指标' : '回测结果' }}</h2>
        <button class="btn btn-sm" type="button" @click="session.closeRun()">关闭详情</button>
      </div>
      <div v-if="state.detailError" class="alert danger">
        {{ state.detailError }} <span v-if="state.detailUpdated">上次成功 {{ fmtTime(state.detailUpdated) }}</span>
        <button class="btn btn-xs" @click="session.loadDetail(state.selectedId)">重试批次</button>
      </div>
      <span v-else-if="state.detailLoading" class="muted">正在加载批次…</span>
      <div v-if="bestMetrics.length" role="region" aria-label="冠军指标">
        <MetricStrip :items="bestMetrics" />
      </div>
      <BtRunDetail
        :run="state.detail ? state.detail.run : null"
        :result-total="state.detail ? state.detail.resultTotal : 0"
        :cancel-busy="state.cancelBusy"
        @cancel="session.cancelRun()"
      />


      <BtResultsTable
        :key="state.selectedId"
        v-if="state.detail"
        :rows="state.detail.results"
        :total="state.detail.resultTotal"
        :active="active"
        :expanded="state.expanded"
        :coins="state.coins"
        :champ-agg-id="state.champAggId"
        :champ-coin-id="state.champCoinId"
        @toggle="session.toggleResult"
        @pick="session.pickCoin"
      />

      <div v-if="state.equityError || state.tradesError" class="page-actions">
        <button v-if="state.equityError" class="btn btn-sm" @click="session.loadEquity(state.champCoinId || state.champAggId)">重试曲线</button>
        <button v-if="state.tradesError" class="btn btn-sm" @click="session.loadTrades(state.champCoinId || state.champAggId)">重试逐笔</button>
      </div>
      <BtChampion
        v-if="state.detail && champAgg"
        :agg="champAgg"
        :coin="champCoin"
        :best-id="state.detail.best ? Number(state.detail.best.id) : 0"
        :coins="champCoins"
        :equity="state.equity"
        :equity-loading="state.equityLoading"
        :equity-error="state.equityError"
        :trades="state.trades"
        :trades-loading="state.tradesLoading"
        :trades-error="state.tradesError"
        :promote-busy="state.promoteBusy"
        @pick="session.pickCoin"
        @promote="session.promote()"
      />
    </div>
    <details class="settings" :open="!compact">
      <summary>创建回测批次</summary>
      <BtSubmitForm :form="form" :busy="state.submitBusy" @submit="onSubmit" @sample="onSample" @quick="onQuick" @clear="onClear" />
    </details>
    <details class="settings" :open="!compact">
      <summary>自动寻优设置</summary>
      <BtAutopilotCard />
    </details>
  </section>
</template>

<style scoped>
#bt-detail { display: grid; grid-template-columns: minmax(0, 1fr); gap: 14px; scroll-margin-top: 76px; }
.page, #bt-detail, .settings, .page :deep(.card) { min-width: 0; overflow-wrap: anywhere; }
.page :deep(.table-wrap) { overflow: auto; max-width: 100%; }
.settings summary { cursor: pointer; font-weight: 600; padding: 10px 0; }
@media (max-width: 720px) {
  .page :deep(.kv-grid), .page :deep(.form-grid) { grid-template-columns: minmax(0, 1fr); }
  .page :deep(input), .page :deep(select), .page :deep(textarea), .page :deep(pre) { max-width: 100%; min-width: 0; }
}
</style>
