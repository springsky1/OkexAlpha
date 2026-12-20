<script setup lang="ts">
/* 我的订单（合并页）：把原「订单中心」的六个镜像 tab 并入本页，并在最前面新增「运行中的订单」。

   运行中的订单：两类运行项混排（永续合约实时持仓 / 官方永续合约马丁机器人），影子策略不在本页，
   顶部可按类筛选，点选一行在下方画该项的收益曲线（曲线来自 okx_running_equity 采样表）。
   订单中心六个 tab：前 4 个读本地镜像库（okx_exchange_order / position / fill），
   进入镜像 tab 首次自动同步一轮，「刷新」再同步一次；借币与资金账单直连既有接口。
   4 个镜像 tab 支持勾选多行，汇总笔数 / 盈亏 / 手续费 / 资金费 / 净收益 / 胜率。 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useSectionRead } from '../composables/useSectionRead'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { fmtTime } from '../lib/format'
import DataTable from '../components/DataTable.vue'
import StateBlock from '../components/StateBlock.vue'
import { useUiStore } from '../stores/ui'
import { useQueryString } from '../composables/useRouteQuery'
import {
  ACC_NA,
  ORDER_EX_COLS,


  accIssueText,
  accNoticeText,

  type Row
} from './account/acc'
import {
  OC_BILLS_COLS,
  OC_BORROW_COLS,
  OC_EMPTY,
  OC_FILLS_COLS,
  OC_LIMIT,
  OC_POSITION_COLS,
  OC_TABS,
  isMirrorTab,
  ocErrorText,
  ocMetaText,
  ocRowKey,

  type OcTabName
} from './order-center/oc'
import { formatAmount, selectionGroups } from './orders/selection'
import RunningTable from './orders/RunningTable.vue'
import RunningEquityChart from './orders/RunningEquityChart.vue'
import {
  focusOf,
  runningErrorText,
  runningMetaText,
  type RunningEquityPayload,
  type RunningEquityPoint,
  type RunningFocus,
  type RunningIssue,
  type RunningItem,
  type RunningPayload,
  type RunningSyncPayload
} from './orders/running'

/* 运行中列表一次拉取的条数上限（后端默认 100、上限 200） */
const RUNNING_LIMIT = 100
/* 收益曲线一次拉取的采样点上限（后端默认 500、上限 2000） */
const EQUITY_LIMIT = 500

type OrdersTabName = 'running' | OcTabName

/* tab 顺序：运行中的订单在最前，其余沿用原订单中心的六个 tab */
interface OrdersTab {
  name: OrdersTabName
  label: string
  title: string
  desc: string
  hint: string
}

const RUNNING_TAB: OrdersTab = {
  name: 'running',
  label: '运行中',
  title: '运行中的订单',
  desc: '两类运行项：永续合约实时持仓、官方永续合约马丁机器人；影子策略只记账不下真单，收益在「影子交易」页看。点选一行看下方收益曲线。',
  hint: 'GET /api/v1/account/running?kind=all&limit=100 → GET /api/v1/account/running/equity?kind=&key=&limit=500'
}

const ORDERS_TABS: OrdersTab[] = [RUNNING_TAB].concat(OC_TABS as OrdersTab[])

interface MirrorPayload {
  ok?: unknown
  items?: Row[]
  total?: unknown
  lastSyncedAt?: unknown
  fetchedAt?: unknown
  fetched?: unknown
  error?: unknown
  notice?: unknown
}

interface TabState {
  /* 首次请求过（决定「尚未加载」还是「加载中…」） */
  requested: boolean
  /* 成功加载过（决定切回 tab 是否复用缓存） */
  loaded: boolean
  loading: boolean
  rows: Row[]
  notice: string
  updated: number
  wrapError: string
  meta: string
}

function blank(meta: string): TabState {
  return { requested: false, loaded: false, loading: false, rows: [], notice: '', updated: 0, wrapError: '', meta: meta }
}

const ui = useUiStore()

const active = useQueryString<OrdersTabName>('tab', 'running', ORDERS_TABS.map(t => t.name))
const mirrorRead = useSectionRead<MirrorPayload>()
let tabVersion = 0
const updated = computed(() => {
  const stamp = active.value === 'running' ? runningUpdated.value : tabs[active.value].updated
  return stamp ? '刷新于 ' + fmtTime(stamp) : ACC_NA
})
const topText = computed(() => active.value === 'running' ? runningNotice.value : tabs[active.value].notice)
const refreshing = computed(() => active.value === 'running' ? runningLoading.value : syncing.value || tabs[active.value].loading)
const syncing = ref(false)

const tabs = reactive<Record<OcTabName, TabState>>({
  pending: blank('尚未加载'),
  history: blank('尚未加载'),
  positions: blank('尚未加载'),
  fills: blank('尚未加载'),
  borrow: blank('尚未加载'),
  bills: blank('尚未加载')
})

/* 勾选状态：按 tab 分开，切换 tab 不会把别的 tab 的选择带过去 */
const selected = reactive<Record<OcTabName, string[]>>({
  pending: [],
  history: [],
  positions: [],
  fills: [],
  borrow: [],
  bills: []
})

/* 当前 tab 里实际被勾选的行（用 rowKey 对齐，重新加载后自动丢弃已消失的行） */
const selectedRows = computed<Row[]>(() => {
  const name = active.value
  if (name === 'running') return []
  const keys = selected[name]
  if (!keys.length) return []
  return tabs[name].rows.filter((row) => keys.indexOf(ocRowKey(name, row)) >= 0)
})

const selection = computed(() => selectionGroups(
  active.value === 'running' ? 'pending' : active.value, selectedRows.value
))

/* ---------------- 运行中的订单 ---------------- */

const runningItems = ref<RunningItem[]>([])
const runningIssues = ref<RunningIssue[]>([])
// running 聚合会并发访问交易所持仓与马丁列表，上游单次读取超时为 20s；给足 30s 余量。
const runningRead = useSectionRead<RunningPayload>(30_000)
const runningLoading = runningRead.loading

const runningLoaded = ref(false)
const runningError = ref('')
const runningMeta = ref('加载中…')
const runningFilter = ref('all')

const focus = ref<RunningFocus | null>(null)
const curve = useSectionRead<RunningEquityPoint[]>()
const equityPoints = computed(() => curve.data.value ?? [])
const equityLoading = curve.loading
const equityError = computed(() => curve.error.value ? '收益曲线加载失败：' + curve.error.value : '')
const runningUpdated = ref(0)
const runningNotice = ref('')

/* 三个「立即同步」按钮各自的在途状态：互不阻塞，各自禁用自己 */
const syncingRunning = ref(false)
const syncingCurve = ref(false)
const syncingSelection = ref(false)

const focusKey = computed<string>(() => (focus.value ? focus.value.key : ''))

function issueText(issue: RunningIssue): string {
  const kind = issue && issue.kind !== null && issue.kind !== undefined ? String(issue.kind) : ''
  const msg = issue && issue.message !== null && issue.message !== undefined ? String(issue.message) : ''
  return kind ? kind + '：' + msg : msg
}

function clearFocus(): void {
  focus.value = null
  curve.clear()
}

async function loadEquity(): Promise<void> {
  const f = focus.value
  if (!f) return
  await curve.load(JSON.stringify([f.kind, f.key]), async signal => {
    const data = await apiGet<RunningEquityPayload>(EP.accountRunningEquity, {
      kind: f.kind, key: f.key, limit: EQUITY_LIMIT
    }, signal)
    const issue = accIssueText(data) || accNoticeText(data)
    if (issue) throw new Error(issue)
    if ((data.kind && data.kind !== f.kind) || (data.key && data.key !== f.key)) {
      throw new Error('曲线与所选运行项不匹配')
    }
    return data.points ?? []
  })
}

function applyRunning(data: RunningPayload): void {
  runningLoaded.value = true
  runningError.value = ''
  runningItems.value = (data.items ?? []).filter(row => row.kind !== 'shadow')
  runningIssues.value = data.issues ?? []
  runningMeta.value = runningMetaText(runningItems.value.length, data.total)
  runningNotice.value = accNoticeText(data)
  runningUpdated.value = Date.now()
  const current = focus.value
  if (!current) return
  const i = runningItems.value.findIndex(row => row.kind === current.kind && String(row.key) === current.key)
  if (i === -1) clearFocus()
  else focus.value = focusOf(runningItems.value[i], i)
}

// 列表读取和两个独立采样按钮都会返回快照，只应用最后一次发起的操作。
let snapshot = 0
async function loadRunning(force: boolean): Promise<void> {
  if (runningLoading.value || (!force && runningLoaded.value)) return
  const ticket = ++snapshot

  if (!runningLoaded.value) runningMeta.value = '加载中…'
  const ok = await runningRead.load('all', async signal => {
    const data = await apiGet<RunningPayload>(EP.accountRunning, { kind: 'all', limit: RUNNING_LIMIT }, signal)
    const issue = accIssueText(data)
    if (issue && !data.issues?.length) throw new Error(issue)
    return data
  })
  if (ticket !== snapshot) return
  if (!ok || !runningRead.data.value) {
    runningError.value = runningErrorText(new Error(runningRead.error.value))
    if (!runningLoaded.value) runningMeta.value = '加载失败'
    return
  }
  applyRunning(runningRead.data.value)
  if (focus.value) await loadEquity()
}

function onFilter(value: string): void {
  runningFilter.value = value
  if (value !== 'all' && focus.value?.kind !== value) clearFocus()
}

function onSelect(row: RunningItem, index: number): void {
  const next = focusOf(row, index)
  if (focus.value?.kind === next.kind && focus.value.key === next.key && !equityError.value) return
  focus.value = next
  void loadEquity()
}

/* ---------------- 订单中心六个镜像 tab ---------------- */

function st(name: OcTabName): TabState {
  return tabs[name]
}

function colsOf(name: OcTabName): typeof ORDER_EX_COLS {
  if (name === 'positions') return OC_POSITION_COLS
  if (name === 'fills') return OC_FILLS_COLS
  if (name === 'bills') return OC_BILLS_COLS
  if (name === 'borrow') return OC_BORROW_COLS
  return ORDER_EX_COLS
}

function errMsg(err: unknown): string {
  const e = err as { message?: unknown } | null
  return e && e.message ? String(e.message) : String(err)
}

function toggleRow(name: OcTabName, key: string): void {
  const keys = selected[name]
  const i = keys.indexOf(key)
  if (i >= 0) keys.splice(i, 1)
  else keys.push(key)
}

function toggleAll(name: OcTabName, keys: string[]): void {
  selected[name] = keys.slice()
}

function clearSelection(): void {
  const name = active.value
  if (name === 'running') return
  selected[name] = []
}

/* 每个 tab 一个 loader：镜像 tab 走本地库，借币与资金账单走原接口 */
function loadOf(name: OcTabName, signal: AbortSignal): Promise<MirrorPayload> {
  const page = { instType: 'SWAP', limit: OC_LIMIT, offset: 0 }
  switch (name) {
    case 'pending':
    case 'history': return apiGet(EP.accountExchangeOrders, { state: name, ...page }, signal)
    case 'positions': return apiGet(EP.accountExchangePositions, page, signal)
    case 'fills': return apiGet(EP.accountExchangeFills, page, signal)
    case 'borrow': return apiGet(EP.accountBorrowRepay, { limit: OC_LIMIT }, signal)
    case 'bills': return apiGet(EP.accountBills, { limit: OC_LIMIT }, signal)
  }
}

async function loadTab(name: OcTabName, force: boolean): Promise<void> {
  const s = tabs[name]
  if (active.value !== name || s.loading || (!force && s.loaded)) return
  const version = tabVersion
  s.loading = true
  s.requested = true
  if (!s.loaded) s.meta = '加载中…'
  const ok = await mirrorRead.load(name, async signal => {
    const data = await loadOf(name, signal)
    const issue = accIssueText(data)
    if (issue) throw new Error(issue)
    return data
  })
  if (tabVersion !== version || disposed) return
  s.loading = false
  const data = mirrorRead.data.value
  if (!ok || !data) {
    s.wrapError = ocErrorText(name, new Error(mirrorRead.error.value))
    s.notice = s.wrapError
    if (!s.loaded) s.meta = '加载失败'
    return
  }
  s.loaded = true
  s.wrapError = ''
  s.rows = Array.isArray(data.items) ? data.items : []
  const keys = new Set(s.rows.map(row => ocRowKey(name, row)))
  selected[name] = selected[name].filter(key => keys.has(key))
  s.notice = accNoticeText(data)
  s.meta = ocMetaText(name, s.rows.length, data.total, data.lastSyncedAt)
  s.updated = mirrorRead.updated.value
}

/* ---------------- 交易所同步 ---------------- */

/* 一次页面访问只自动同步一轮：切进第一个镜像 tab 时同步，之后切 tab 不重复打交易所 */


function syncCounts(res: MirrorPayload): string {
  const fetched = res && res.fetched && typeof res.fetched === 'object' ? (res.fetched as Record<string, unknown>) : null
  if (!fetched) return ''
  const orders = Number(fetched.pending || 0) + Number(fetched.history || 0)
  return '委托 ' + orders + ' · 仓位 ' + Number(fetched.positions || 0) + ' · 成交 ' + Number(fetched.fills || 0)
}

async function syncMirror(force: boolean): Promise<boolean> {
  if (syncing.value) return false
  syncing.value = true
  try {
    const res = await apiPost<MirrorPayload>(EP.accountExchangeSync, undefined, {
      instType: 'SWAP',
      limit: OC_LIMIT,
      force: force
    })
    if (res && res.ok === false) {
      const error = res.error as { message?: unknown } | null
      ui.toast('同步失败：' + (error && error.message ? String(error.message) : '交易所未返回数据'), 'err')
      return false
    }
    if (force) ui.toast('同步完成：' + (syncCounts(res) || '本地镜像已更新'), 'ok')
    return true
  } catch (err) {
    ui.toast('同步失败：' + errMsg(err), 'err')
    return false
  } finally {
    syncing.value = false
  }
}

/* ---------------- 立即同步（补采样点 / 重取快照） ---------------- */

/* 通知本轮采样结果：sampled>0 补了几个点、0 没点可写、-1 另一轮正在进行 */
function notifySampled(res: RunningSyncPayload): void {
  const n = res && res.sampled !== undefined && res.sampled !== null ? Number(res.sampled) : 0
  if (!isFinite(n)) return
  if (n > 0) {
    ui.toast('已补 ' + n + ' 个收益采样点', 'ok')
    return
  }
  if (n < 0) {
    ui.toast(res.notice ? String(res.notice) : '另一次采样正在进行，本次只重取了列表')
    return
  }
  ui.toast('本轮没采到新的采样点')
}

/* POST /running/sync：补一个曲线采样点后重取列表；失败时 toast 并返回 null */
async function postRunningSync(): Promise<RunningSyncPayload | null> {
  try {
    const res = await apiPost<RunningSyncPayload>(EP.accountRunningSync, undefined, {
      kind: 'all',
      limit: RUNNING_LIMIT
    })
    if (res && res.ok === false) {
      const error = res.error as { message?: unknown } | null
      ui.toast('同步失败：' + (error && error.message ? String(error.message) : '后端未返回运行项'), 'err')
      return null
    }
    return res || null
  } catch (err) {
    ui.toast('同步失败：' + errMsg(err), 'err')
    return null
  }
}

async function syncSnapshot(source: 'running' | 'curve'): Promise<void> {
  const busy = source === 'running' ? syncingRunning : syncingCurve
  if (busy.value || (source === 'curve' && !focus.value)) return
  const ticket = ++snapshot
  const target = focus.value
  busy.value = true
  try {
    const res = await postRunningSync()
    if (!res || ticket !== snapshot) return
    applyRunning(res)
    notifySampled(res)
    if (target && !focus.value) {
      ui.toast('选中的运行项已不在列表里，曲线已清空', 'err')
    } else if (focus.value && focus.value.key === target?.key && focus.value.kind === target.kind) {
      await loadEquity()
    }
  } finally {
    busy.value = false
  }
}

/* 勾选汇总卡：先把本地镜像从交易所同步一遍（资金费/手续费都从这里来），再重读当前 tab */
async function forceSyncSelection(): Promise<void> {
  if (syncingSelection.value || syncing.value) return
  const name = active.value
  if (name === 'running') return
  syncingSelection.value = true
  try {
    const ok = await syncMirror(true)
    if (!ok || disposed) return
    await loadTab(name, true)
  } finally {
    syncingSelection.value = false
  }
}

let firstSync: Promise<boolean> | undefined
async function enterMirror(name: OcTabName): Promise<void> {
  if (isMirrorTab(name)) {
    firstSync ??= syncMirror(false)
    await firstSync
  }
  if (!disposed && active.value === name) await loadTab(name, false)
}

function switchTab(name: OrdersTabName): void {
  const old = active.value
  if (old === name) return
  tabVersion++
  if (old !== 'running') {
    tabs[old].loading = false
    mirrorRead.clear()
  }
  active.value = name
  if (name === 'running') void loadRunning(false)
  else void enterMirror(name)
}

async function refreshNow(): Promise<void> {
  if (refreshing.value) return
  const name = active.value
  if (name === 'running') return loadRunning(true)
  if (isMirrorTab(name)) await syncMirror(true)
  if (!disposed && active.value === name) await loadTab(name, true)
}

let disposed = false
onBeforeUnmount(() => {
  disposed = true
  snapshot++
})

/* 首屏只加载运行中的订单；镜像 tab 等用户切过去再同步 + 读库 */
onMounted(() => {
  void loadRunning(false)
})
</script>

<template>
  <section class="page" data-page="orders">
    <div class="page-head">
      <div>
        <h1>我的订单</h1>
        <p class="muted">
          查看永续持仓和官方马丁的收益。首次打开订单中心的委托、仓位或成交标签时，自动同步交易所镜像。
        </p>
      </div>
      <div class="page-actions">
        <span class="hint" id="orders-updated">{{ updated }}</span>
        <button class="btn btn-sm" type="button" id="orders-refresh" :disabled="refreshing" @click="refreshNow">
          {{ refreshing ? '刷新中…' : active !== 'running' && isMirrorTab(active) ? '同步并刷新' : '刷新' }}
        </button>
      </div>
    </div>

    <div v-if="topText" class="alert danger" id="orders-error">{{ topText }}</div>

    <div class="tabs" id="orders-tabs" role="tablist">
      <button
        v-for="t in ORDERS_TABS"
        :key="t.name"
        class="tab"
        :class="{ 'is-active': active === t.name }"
        type="button"
        role="tab"
        :aria-selected="active === t.name ? 'true' : 'false'"
        :data-tab="t.name"
        @click="switchTab(t.name)"
      >
        {{ t.label }}
      </button>
    </div>

    <!-- 运行中的订单：两类混排 + 筛选 + 点选看收益曲线 -->
    <div
      class="card tab-panel"
      :class="{ 'is-active': active === 'running' }"
      data-panel="running"
    >
      <div class="card-head">
        <h2>运行中的订单</h2>
        <span class="page-actions">
          <span class="muted" id="orders-running-meta">{{ runningMeta }}</span>
          <button
            class="btn btn-xs"
            type="button"
            id="orders-running-sync"
            :disabled="syncingRunning"
            @click="syncSnapshot('running')"
          >
            {{ syncingRunning ? '同步中…' : '立即同步' }}
          </button>
        </span>
      </div>
      <p class="hint">
        最多加载 {{ RUNNING_LIMIT }} 项，金额以 USD 计。点击运行项查看收益曲线，点击健康度查看体检详情。
      </p>
      <div v-for="(issue, i) in runningIssues" :key="i" class="alert danger">{{ issueText(issue) }}</div>
      <div id="orders-running-wrap">
        <div v-if="runningError" class="alert danger" role="alert">
          {{ runningError }}{{ runningLoaded ? '，显示上次成功结果' : '' }}
          <button type="button" class="btn btn-xs" :disabled="runningLoading" @click="loadRunning(true)">重试</button>
        </div>
        <StateBlock v-if="!runningLoaded && !runningError" kind="loading" text="加载中…" />
        <RunningTable
          v-if="runningLoaded"
          :rows="runningItems"
          :issues="runningIssues"
          :filter="runningFilter"
          :selected-key="focusKey"
          @filter="onFilter"
          @select="onSelect"
          @close="clearFocus"
        />
      </div>
      <RunningEquityChart
        :focus="focus"
        :points="equityPoints"
        :loading="equityLoading"
        :error="equityError"
        :syncing="syncingCurve"
        :updated="curve.updated.value"
        @sync="syncSnapshot('curve')"
        @retry="loadEquity"
        @close="clearFocus"
      />
    </div>

    <!-- 订单中心六个 tab（原「订单中心」页并入） -->
    <div
      v-for="t in OC_TABS"
      :key="t.name"
      class="card tab-panel"
      :class="{ 'is-active': active === t.name }"
      :data-panel="t.name"
    >
      <div class="card-head">
        <h2>{{ t.title }}</h2>
        <span class="muted" :id="'orders-' + t.name + '-meta'">{{ st(t.name).meta }}</span>
      </div>
      <p class="hint">本页最多 {{ OC_LIMIT }} 条{{ isMirrorTab(t.name) ? ' · 勾选后按币种汇总' : '' }}</p>
      <details class="hint"><summary>数据说明</summary>{{ t.desc }}</details>

      <div class="table-wrap" :id="'orders-' + t.name + '-wrap'">
        <div v-if="st(t.name).wrapError" class="alert danger" role="alert">
          {{ st(t.name).wrapError }}{{ st(t.name).loaded ? '，显示上次成功结果' : '' }}
          <button type="button" class="btn btn-xs" :disabled="st(t.name).loading" @click="loadTab(t.name, true)">重试</button>
        </div>
        <StateBlock v-if="!st(t.name).requested" kind="empty" text="尚未加载" />
        <StateBlock v-else-if="st(t.name).loading && !st(t.name).loaded" kind="loading" text="加载中…" />

        <DataTable
          v-else
          :cols="colsOf(t.name)"
          :rows="st(t.name).rows"
          :empty-text="OC_EMPTY[t.name]"
          :selectable="isMirrorTab(t.name)"
          :selected="selected[t.name]"
          :row-key="(row: Row) => ocRowKey(t.name, row)"
          @toggle="(key: string) => toggleRow(t.name, key)"
          @toggle-all="(keys: string[]) => toggleAll(t.name, keys)"
        />
      </div>
    </div>

    <div v-if="selectedRows.length" id="oc-selection" class="card">
      <div class="card-head">
        <h2>已选 {{ selectedRows.length }} 笔 · 营收汇总</h2>
        <span class="page-actions">
          <button
            class="btn btn-xs"
            type="button"
            id="oc-selection-sync"
            :disabled="syncingSelection || syncing"
            @click="forceSyncSelection"
          >
            {{ syncingSelection ? '同步中…' : '立即同步' }}
          </button>
          <button class="btn btn-xs" type="button" id="oc-selection-clear" @click="clearSelection">清空勾选</button>
        </span>
      </div>
      <p class="hint">本页按合约结算币种分组。净收益为盈亏加带符号的费用，胜率只统计盈亏非零的完整记录。</p>
      <div v-if="selection.excluded.length" class="alert danger">
        {{ selection.excluded.length }} 笔净收益暂不可算，未计入以下汇总
        <div v-for="(reason, i) in selection.excluded" :key="i">{{ reason }}</div>
      </div>
      <section v-for="group in selection.summaries" :key="group.unit" class="selection-group">
        <h3>{{ group.unit }} · {{ group.count }} 笔</h3>
        <div class="kv-grid">
          <div class="kv">盈亏 <span :class="group.realizedPnl > 0 ? 'val-pos' : group.realizedPnl < 0 ? 'val-neg' : ''">{{ formatAmount(group.realizedPnl) }}</span></div>
          <div class="kv">手续费 <span :class="group.fee > 0 ? 'val-pos' : group.fee < 0 ? 'val-neg' : ''">{{ formatAmount(group.fee) }}</span></div>
          <div v-if="active === 'positions'" class="kv">资金费 <span :class="group.fundingFee > 0 ? 'val-pos' : group.fundingFee < 0 ? 'val-neg' : ''">{{ formatAmount(group.fundingFee) }}</span></div>
          <div class="kv">净收益 <strong :class="group.netPnl > 0 ? 'val-pos' : group.netPnl < 0 ? 'val-neg' : ''">{{ formatAmount(group.netPnl) }}</strong></div>
          <div class="kv">胜率
            <span v-if="group.winRate === null">无非零盈亏</span>
            <span v-else>{{ (group.winRate * 100).toFixed(2) }}%（{{ group.wins }} 胜 / {{ group.wins + group.losses }} 笔）</span>
          </div>
        </div>
        <details>
          <summary>按合约和日期查看净收益</summary>
          <div class="oc-selection-grid">
            <div class="table-wrap">
              <table>
                <thead><tr><th>合约</th><th>笔数</th><th>净收益</th></tr></thead>
                <tbody>
                  <tr v-for="row in group.byInst" :key="row.instId">
                    <td>{{ row.instId }}</td><td>{{ row.count }}</td><td :class="row.netPnl > 0 ? 'val-pos' : row.netPnl < 0 ? 'val-neg' : ''">{{ formatAmount(row.netPnl) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div>
              <div class="oc-selection-sub">按日净收益（UTC，仅含日期有效的记录）</div>
              <div v-if="group.bars.length" class="oc-days">
                <div v-for="bar in group.bars" :key="bar.day" class="oc-day">
                  <span class="oc-day-bar" :class="{ 'val-neg': bar.netPnl < 0 }" :style="{ height: bar.height }"></span>
                  <span class="mono">{{ bar.day }}</span>
                  <span :class="bar.netPnl > 0 ? 'val-pos' : bar.netPnl < 0 ? 'val-neg' : ''">{{ formatAmount(bar.netPnl) }}</span>
                </div>
              </div>
              <p v-else class="hint">缺少有效日期</p>
            </div>
          </div>
        </details>
      </section>
    </div>
  </section>
</template>

<style scoped>
[data-page="orders"] { min-width: 0; overflow-wrap: anywhere; }
.selection-group { padding-block: var(--space-6); border-top: 1px solid var(--border); }
.selection-group .kv-grid { grid-template-columns: repeat(auto-fit, minmax(min(100%, 185px), 1fr)); }
.selection-group .kv { gap: var(--space-4); flex-wrap: wrap; }
details { margin-block: var(--space-4); }
summary { color: var(--brand); cursor: pointer; }
#oc-selection .oc-selection-grid > * { min-width: 0; }
.tab-panel > .table-wrap { max-height: 520px; overflow: auto; }
@media (max-width: 650px) {
  .page-head p { display: none; }
  .tab { padding-inline: var(--space-4); }
  .card { padding: var(--space-5); }
  #oc-selection .oc-selection-grid { grid-template-columns: minmax(0, 1fr); }
}
</style>
