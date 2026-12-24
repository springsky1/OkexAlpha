<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { badge, esc, fmtInt, fmtTime, pagerInfo } from '../lib/format'
import { DATA_TYPES, DATA_TYPE_LABELS, JOB_STATUSES, JOB_STATUS_LABELS } from '../lib/labels'
import { useUiStore } from '../stores/ui'
import { usePolling } from '../composables/usePolling'
import StateBlock from '../components/StateBlock.vue'
import {
  JOB_ACTION_LABELS,
  JOB_LIMITS,
  canCancel,
  canPause,
  canResume,
  createdAtText,
  dataTypeText,
  jobsState,
  jobsSummary,
  listParams,
  progressOf,
  renderJobDetail,
  type BackfillJob,
  type JobDetailPayload
} from './jobs/jobs'

const ui = useUiStore()
const route = useRoute()

// 延续原有跨路由分页位置。
const state = reactive(jobsState)

const auto = ref(true)
const loading = ref(true)
const error = ref('')
const rows = ref<BackfillJob[]>([])
const summary = ref('尚未查询')
const limitSel = ref<number>(jobsState.limit)
const dataTypeSel = ref('')
const statusSel = ref('')

const dataTypeOptions = DATA_TYPES.map((d) => ({ value: d, label: d + '（' + (DATA_TYPE_LABELS[d] || d) + '）' }))
const statusOptions = JOB_STATUSES.map((s) => ({ value: s, label: s + '（' + (JOB_STATUS_LABELS[s] || s) + '）' }))

const pageInfo = ref('—')
const prevDisabled = computed(() => state.offset === 0)
const nextDisabled = computed(() => rows.value.length < state.limit)
const routeDetailOnly = computed(() => !!routeJobId.value && !!routeJobDetail.value && !rows.value.some((job) => String(job.id) === routeJobId.value))
const routeJobId = ref('')
const routeJobDetail = ref('')

function messageOf(err: unknown): string {
  const e = err as { message?: string } | null | undefined
  return e && e.message ? e.message : String(err)
}

// 表单是草稿，翻页和刷新始终沿用上一次提交的条件。
const applied = reactive({ status: '', dataType: '' })
const refreshedAt = ref<number>()
const busy = ref(false)
let currentKey = ''
let loadSeq = 0
let routeSeq = 0
let disposed = false
onBeforeUnmount(() => {
  disposed = true
  loadSeq++
})

async function loadJobs(silent: boolean): Promise<void> {
  if (disposed || (silent && busy.value)) return
  const seq = ++loadSeq
  const { limit, offset } = state
  const params = listParams(applied.dataType, applied.status, limit, offset)
  const key = JSON.stringify(params)
  if (currentKey !== key) {
    currentKey = key
    refreshedAt.value = undefined
    rows.value = []
    summary.value = '尚未查询'
    pageInfo.value = '—'
    state.expanded = {}
  }
  busy.value = true
  loading.value = refreshedAt.value == null
  try {
    const data = await apiGet<BackfillJob[]>(EP.backfillJobs, params)
    if (seq !== loadSeq) return
    const list = Array.isArray(data) ? data : []
    rows.value = list
    state.loaded = true
    summary.value = jobsSummary(list.length, limit)
    pageInfo.value = pagerInfo(offset, list.length)
    refreshedAt.value = Date.now()
    error.value = ''
    ui.touchRefresh()
  } catch (err: unknown) {
    if (seq !== loadSeq) return
    error.value = '加载作业列表失败：' + messageOf(err)
    if (!silent) ui.toast(error.value, 'err')
  } finally {
    if (seq === loadSeq) {
      loading.value = false
      busy.value = false
    }
  }
}

function onFilter(): void {
  state.offset = 0
  state.limit = limitSel.value
  applied.status = statusSel.value
  applied.dataType = dataTypeSel.value
  void loadJobs(false)
}

function gotoPrev(): void {
  state.offset = Math.max(0, state.offset - state.limit)
  void loadJobs(false)
}

function gotoNext(): void {
  state.offset = state.offset + state.limit
  void loadJobs(false)
}

function refreshNow(): void {
  void loadJobs(false)
}

async function toggleDetail(rawId: unknown): Promise<void> {
  const id = String(rawId)
  if (state.expanded[id]) {
    delete state.expanded[id]
    return
  }
  try {
    const data = await apiGet<JobDetailPayload | null>(EP.backfillJob(id), { includeTasks: 'true' })
    state.expanded[id] = renderJobDetail(data)
    detailError.value = ""
  } catch (err: unknown) {
    detailError.value = '加载作业详情失败：' + messageOf(err)
    ui.toast(detailError.value, 'err')
  }
}

async function runAction(rawId: unknown, action: string): Promise<void> {
  const id = String(rawId)
  const label = JOB_ACTION_LABELS[action] || action
  if (action === 'cancel') {
    const ok = await ui.confirmDialog(
      '取消作业',
      '<p>确认取消作业 <span class="mono">' + esc(id) + '</span>？</p>' +
        '<p class="muted">已写入的数据不会回滚，未执行的任务将被标记为取消。</p>',
      '确认取消'
    )
    if (!ok) return
  }
  try {
    await apiPost(EP.backfillJobAction(id, action), null)
    ui.toast('已' + label + '作业 ' + id, 'ok')
    delete state.expanded[id]
    void loadJobs(false)
  } catch (err: unknown) {
    ui.toast(label + '失败：' + messageOf(err), 'err')
  }
}

/* 进入页面即加载 + 默认开启 5 秒轮询（legacy onEnter + startJobsTimer） */
const detailError = ref('')
async function applyRouteQuery(): Promise<void> {
  const seq = ++routeSeq
  const query = route?.query ?? {}
  const status = typeof query.status === 'string' && JOB_STATUSES.includes(query.status as never) ? query.status : ''
  const dataType = typeof query.dataType === 'string' && DATA_TYPES.includes(query.dataType as never) ? query.dataType : ''
  const jobId = typeof query.jobId === 'string' && /^[1-9]\d*$/.test(query.jobId) ? query.jobId : ''
  statusSel.value = status
  dataTypeSel.value = dataType
  applied.status = status
  applied.dataType = dataType
  state.offset = 0
  if (jobId) state.expanded = {}
  routeJobId.value = jobId
  routeJobDetail.value = ''
  detailError.value = ''
  const list = loadJobs(false)
  if (jobId) {
    try {
      const detail = await apiGet<JobDetailPayload | null>(EP.backfillJob(jobId), { includeTasks: 'true' })
      if (seq === routeSeq && !disposed) {
        const rendered = renderJobDetail(detail)
        state.expanded[jobId] = rendered
        routeJobDetail.value = rendered
      }
    } catch (err: unknown) {
      if (seq === routeSeq && !disposed) detailError.value = '作业详情加载失败：' + messageOf(err)
    }
  }
  await list
}
onMounted(() => {
  void applyRouteQuery()
})

const polling = usePolling(() => loadJobs(true), 5000, { enabled: auto, immediate: false })

watch(auto, () => {
  polling.restart()
})
watch(() => route?.query, () => void applyRouteQuery())
</script>

<template>
  <section class="page" data-page="jobs">
    <div class="page-head">
      <div>
        <h1>作业列表</h1>
        <p class="muted">按作业 ID 倒序，展开详情可查看子任务和失败原因。</p>
      </div>
      <div class="page-actions">
        <label class="switch"><input v-model="auto" type="checkbox"><span>每 5 秒自动刷新</span></label>
        <button class="btn btn-primary" type="button" @click="refreshNow">刷新</button>
      </div>
    </div>

    <form class="card" id="form-jobs-filters" novalidate @submit.prevent="onFilter">
      <div class="form-grid form-grid-tight">
        <div class="field">
          <label for="jobs-datatype">数据类型</label>
          <select id="jobs-datatype" v-model="dataTypeSel">
            <option value="">全部</option>
            <option v-for="o in dataTypeOptions" :key="o.value" :value="o.value">{{ o.label }}</option>
          </select>
        </div>
        <div class="field">
          <label for="jobs-status">作业状态</label>
          <select id="jobs-status" v-model="statusSel">
            <option value="">全部</option>
            <option v-for="o in statusOptions" :key="o.value" :value="o.value">{{ o.label }}</option>
          </select>
        </div>
        <div class="field">
          <label for="jobs-limit">每页条数</label>
          <select id="jobs-limit" v-model.number="limitSel">
            <option v-for="n in JOB_LIMITS" :key="n" :value="n">{{ n }}</option>
          </select>
        </div>
      </div>
      <div class="form-actions">
        <div class="quick-group"></div>
        <div class="btn-group">
          <button class="btn btn-primary" type="submit">查询</button>
        </div>
      </div>
    </form>

    <div v-if="error" class="alert danger" role="alert">{{ error }}{{ refreshedAt ? '，仍显示上次成功结果。' : '' }}</div>
    <div v-if="detailError" class="alert danger" role="alert">{{ detailError }}</div>

    <div class="card">
      <div class="card-head"><h2>作业</h2><span class="muted">{{ summary }}</span></div>
      <p class="muted">
        {{ DATA_TYPE_LABELS[applied.dataType] || '全部类型' }} · {{ JOB_STATUS_LABELS[applied.status] || '全部状态' }}
        <template v-if="refreshedAt"> · 最近成功刷新 <time>{{ fmtTime(refreshedAt) }}</time></template>
        <span v-if="busy && refreshedAt"> · 刷新中…</span>
      </p>

      <StateBlock v-if="loading" kind="loading" text="加载中…" />
      <StateBlock v-else-if="error && !refreshedAt" kind="error" text="加载失败" retry-text="重试" @retry="loadJobs(false)" />
      <StateBlock v-else-if="!rows.length" kind="empty" text="暂无作业" />

      <div v-else class="jobs-scroll">
        <table class="table-jobs">
          <thead>
            <tr>
              <th>作业 ID</th>
              <th>数据类型</th>
              <th>状态</th>
              <th>进度</th>
              <th class="num">已完成 / 总数</th>
              <th class="num">跳过 / 失败</th>
              <th class="num">写入行数</th>
              <th>创建时间</th>
              <th>操作</th>
            </tr>
          </thead>
          <tbody>
            <template v-for="j in rows" :key="String(j.id)">
              <tr :data-job-id="j.id">
                <td class="mono">{{ j.id }}</td>
                <td>{{ dataTypeText(j) }}</td>
                <td v-html="badge(j.status)"></td>
                <td>
                  <div v-if="progressOf(j).total > 0 && j.taskDone != null" class="progress-cell">
                    <div class="progress" role="progressbar" aria-label="任务进度" :aria-valuenow="progressOf(j).pct">
                      <div :class="['bar', progressOf(j).barClass]" :style="{ width: progressOf(j).pct + '%' }"></div>
                    </div>
                    <strong>{{ progressOf(j).pct }}%</strong>
                  </div>
                  <span v-else class="muted">{{ j.taskTotal === 0 ? '暂无任务' : '—' }}</span>
                </td>
                <td class="num progress-text">{{ fmtInt(j.taskDone) }}/{{ fmtInt(j.taskTotal) }}</td>
                <td class="num">
                  <span :class="{ 'warn-text': Number(j.taskSkipped) > 0 }">{{ fmtInt(j.taskSkipped) }}</span>
                  <span class="muted"> / </span>
                  <span :class="{ 'danger-text': Number(j.taskFailed) > 0 }">{{ fmtInt(j.taskFailed) }}</span>
                </td>
                <td class="num">{{ fmtInt(j.rowsWritten) }}<div v-if="j.warning" class="muted small">{{ j.warning }}</div></td>
                <td class="mono">{{ createdAtText(j) }}</td>
                <td>
                  <div class="row-actions">
                    <button class="btn btn-xs" type="button" :data-job-toggle="j.id" @click="toggleDetail(j.id)">详情</button>
                    <button
                      class="btn btn-xs"
                      type="button"
                      data-job-action="pause"
                      :data-job-id="j.id"
                      :disabled="!canPause(j)"
                      @click="runAction(j.id, 'pause')"
                    >暂停</button>
                    <button
                      class="btn btn-xs"
                      type="button"
                      data-job-action="resume"
                      :data-job-id="j.id"
                      :disabled="!canResume(j)"
                      @click="runAction(j.id, 'resume')"
                    >继续</button>
                    <button
                      class="btn btn-xs btn-danger"
                      type="button"
                      data-job-action="cancel"
                      :data-job-id="j.id"
                      :disabled="!canCancel(j)"
                      @click="runAction(j.id, 'cancel')"
                    >取消</button>
                  </div>
                </td>
              </tr>
              <tr v-if="state.expanded[String(j.id)]" class="table-detail" :data-job-detail="j.id">
                <td colspan="9" v-html="state.expanded[String(j.id)]"></td>
              </tr>
            </template>
            <tr v-if="routeDetailOnly" class="table-detail" :data-job-detail="routeJobId">
              <td colspan="9"><strong>作业 {{ routeJobId }} 详情</strong><div v-html="routeJobDetail"></div></td>
            </tr>
          </tbody>
        </table>
      </div>

      <div class="pager">
        <button class="btn btn-sm" type="button" :disabled="prevDisabled" @click="gotoPrev">上一页</button>
        <span class="pager-info">{{ pageInfo }}</span>
        <button class="btn btn-sm" type="button" :disabled="nextDisabled" @click="gotoNext">下一页</button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.card, .field { min-width: 0; }
.jobs-scroll { overflow-x: auto; }
.table-jobs { white-space: nowrap; }
.progress-cell { min-width: 128px; font-variant-numeric: tabular-nums; }
.progress-text { font-weight: 600; }
.table-detail td { white-space: normal; }
.jobs-scroll :deep(.table-detail-inner) { overflow-x: auto; overflow-wrap: anywhere; }
.jobs-scroll :deep(.json-out) { white-space: pre-wrap; }
#form-jobs-filters { display: flex; flex-wrap: wrap; align-items: end; gap: var(--space-4); }
.form-grid { flex: 1; grid-template-columns: 2fr 1.5fr 1fr; min-width: 0; }
.form-actions { margin: 0; }
@media (max-width: 760px) {
  .page-head, #form-jobs-filters { flex-direction: column; align-items: stretch; }
  .form-grid { grid-template-columns: minmax(0, 1fr); }
  .page-actions, .pager { flex-wrap: wrap; }
}
</style>
