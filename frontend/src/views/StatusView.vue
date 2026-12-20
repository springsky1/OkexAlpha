<script setup lang="ts">
import { computed, onMounted, onBeforeUnmount, reactive, ref, watch } from 'vue'
import MetricStrip from '../components/MetricStrip.vue'
import { DATA_TYPES, DATA_TYPE_LABELS } from '../lib/labels'
import { apiGet } from '../api/client'
import { EP } from '../api/endpoints'
import { badge, esc, fmtInt, fmtTime, isNil } from '../lib/format'
import { useHealthStore } from '../stores/health'
import { useUiStore } from '../stores/ui'
import { usePolling } from '../composables/usePolling'
import DataTable, { type TableCol } from '../components/DataTable.vue'
import StateBlock from '../components/StateBlock.vue'

interface StatusData {
  rows: Record<string, unknown>
  instrumentsByType: any[]
  backfillJobs: any[]
  cursors: Record<string, unknown>
}

const ui = useUiStore()
const health = useHealthStore()
const auto = ref(true)
const busy = ref(false)
let disposed = false
const error = ref('')
const data = reactive<StatusData>({ rows: {}, instrumentsByType: [], backfillJobs: [], cursors: {} })

const instTypeRows = computed(() =>
  data.instrumentsByType.map((r) => ({
    type: r.inst_type !== undefined ? r.inst_type : r.instType !== undefined ? r.instType : r.type,
    cnt: r.cnt !== undefined ? r.cnt : r.count
  }))
)

const instTypeCols: TableCol[] = [
  { title: '品种类型', render: (r: any) => esc(isNil(r.type) ? '-' : r.type) },
  { title: '数量', num: true, render: (r: any) => fmtInt(r.cnt) }
]

const refreshedAt = ref<number>()
const metrics = computed(() => [
  { label: '服务健康', value: health.cardValue, tone: health.cardValue === 'UP' ? 'good' : health.cardValue === 'DOWN' ? 'bad' : undefined },
  { label: '币种总数', value: fmtInt(data.rows.coins) },
  { label: '品种总数', value: fmtInt(data.rows.instruments) },
  { label: 'K 线总行数', value: fmtInt(data.rows.klines) }
])

const totals = computed(() => {
  const counts = new Map<string, number>()
  for (const row of data.backfillJobs) {
    if (!row.status || isNil(row.jobs) || !Number.isFinite(Number(row.jobs))) continue
    counts.set(row.status, (counts.get(row.status) ?? 0) + Number(row.jobs))
  }
  return Array.from(counts, ([status, count]) => ({ status, count }))
})

const jobCols: TableCol[] = [
  { title: '数据类型', render: r => esc(DATA_TYPE_LABELS[r.data_type ?? r.dataType] ?? r.data_type ?? r.dataType ?? '-') },
  { title: '状态', render: r => badge(r.status) },
  { title: '作业数', num: true, render: r => fmtInt(r.jobs) },
  {
    title: '操作',
    render: r => {
      if (r.status !== 'FAILED' || !(Number(r.jobs) > 0)) return '—'
      const type = r.data_type ?? r.dataType
      const filter = DATA_TYPES.includes(type) ? '&amp;dataType=' + encodeURIComponent(type) : ''
      return '<a href="#/jobs?status=FAILED' + filter + '">查看失败作业</a>'
    }
  }
]

const cursorKeys = computed(() => Object.keys(data.cursors))

/* 5 秒轮询 + 后端慢查询时，重叠的请求会把 Hikari 连接堆满，前端先做单飞（single-flight）保护 */
async function load() {
  if (busy.value) return
  busy.value = true
  try {
    const d = await apiGet<StatusData>(EP.syncStatus)
    if (disposed) return
    data.rows = d && d.rows ? d.rows : {}
    data.instrumentsByType = d && Array.isArray(d.instrumentsByType) ? d.instrumentsByType : []
    data.backfillJobs = d && Array.isArray(d.backfillJobs) ? d.backfillJobs : []
    data.cursors = d && d.cursors ? d.cursors : {}
    refreshedAt.value = Date.now()
    error.value = ''
    ui.touchRefresh()
  } catch (err: any) {
    const msg = err && err.message ? err.message : String(err)
    error.value = '加载运行状态失败：' + msg
  } finally {
    busy.value = false
  }
}

onMounted(load)
onBeforeUnmount(() => { disposed = true })
const polling = usePolling(load, 5000, { enabled: auto, immediate: false })
watch(auto, polling.restart)
</script>

<template>
  <section class="page" data-page="status">
    <div class="page-head">
      <div>
        <h1>运行状态</h1>
        <p class="muted">最近成功刷新 <time>{{ refreshedAt ? fmtTime(refreshedAt) : '—' }}</time></p>
      </div>
      <div class="page-actions">
        <label class="switch"><input v-model="auto" type="checkbox"><span>每 5 秒自动刷新</span></label>
        <button class="btn btn-primary" type="button" :disabled="busy" @click="load">立即刷新</button>
      </div>
    </div>

    <div v-if="error" class="alert danger" role="alert">{{ error }}{{ refreshedAt ? '，仍显示上次成功结果。' : '' }} <button class="btn btn-xs" type="button" @click="load">重试</button></div>
    <MetricStrip :items="metrics" />
    <StateBlock v-if="busy && !refreshedAt" kind="loading" />
    <template v-else-if="refreshedAt">
      <div class="status-panels">
        <div class="card">
          <div class="card-head"><h2>品种分布</h2></div>
          <div class="table-scroll"><DataTable :cols="instTypeCols" :rows="instTypeRows" empty-text="暂无数据" /></div>
        </div>
        <div class="card">
          <div class="card-head"><h2>补拉作业概览</h2></div>
          <div v-if="totals.length" class="totals">
            <span v-for="group in totals" :key="group.status">
              <span v-html="badge(group.status)"></span> {{ fmtInt(group.count) }}
            </span>
          </div>
          <div class="table-scroll"><DataTable :cols="jobCols" :rows="data.backfillJobs" empty-text="暂无补拉作业" /></div>
        </div>
      </div>
      <div class="card">
        <div class="card-head"><h2>同步游标</h2></div>
        <div v-if="cursorKeys.length" class="kv-grid">
          <div v-for="k in cursorKeys" :key="k" class="kv">
            <span class="kv-key">{{ k }}</span>
            <span class="kv-val">{{ fmtTime(data.cursors[k]) }}</span>
          </div>
        </div>
        <StateBlock v-else kind="empty" text="暂无数据" />
      </div>
      <details class="card">
        <summary>技术详情 · 健康检查、各表行数与游标时间戳</summary>
        <p class="muted">{{ health.cardSub }} · GET {{ EP.syncStatus }}</p>
        <div class="kv-grid">
          <div v-for="(count, key) in data.rows" :key="key" class="kv">
            <span class="kv-key">{{ key }}</span><span class="kv-val">{{ fmtInt(count) }}</span>
          </div>
          <div v-for="k in cursorKeys" :key="k" class="kv">
            <span class="kv-key">{{ k }}</span><span class="kv-val">{{ data.cursors[k] ?? '—' }}</span>
          </div>
        </div>
      </details>
    </template>
  </section>
</template>

<style scoped>
.status-panels { display: grid; grid-template-columns: minmax(0, 2fr) minmax(0, 3fr); gap: var(--space-5); }
.totals { display: flex; gap: var(--space-5); flex-wrap: wrap; margin-bottom: var(--space-4); }
.table-scroll { overflow-x: auto; }
.card, .kv { min-width: 0; overflow-wrap: anywhere; }
.kv-grid { grid-template-columns: repeat(auto-fit, minmax(min(100%, 260px), 1fr)); }
.kv { flex-wrap: wrap; }
.kv-key, .kv-val { white-space: normal; }
summary { cursor: pointer; }
@media (max-width: 820px) {
  .status-panels { grid-template-columns: minmax(0, 1fr); gap: 0; }
  .page-head { flex-direction: column; align-items: stretch; }
  .page-actions { flex-wrap: wrap; }
}
</style>
