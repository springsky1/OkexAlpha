<script setup lang="ts">
/* 马丁策略（legacy index.html §15 / app.js §16c 1:1 移植）
   运行中 / 历史两个 tab；点击表格行在下方展开详情，再次点击收起。
   运行中的策略可在行内「停止」（确认后只改本地 status=STOPPED，不触发平仓请求）。 */
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { apiGet, apiPost } from '../api/client'
import { EP } from '../api/endpoints'
import { badge, esc, fmtTime, isNil } from '../lib/format'
import DataTable from '../components/DataTable.vue'
import MetricStrip from '../components/MetricStrip.vue'
import { useSectionRead } from '../composables/useSectionRead'
import StateBlock from '../components/StateBlock.vue'
import { useUiStore } from '../stores/ui'
import { useQueryString } from '../composables/useRouteQuery'
import {
  ACC_NA,
  accInt,
  accMoney,
  accPnl,
  accTime,
  STRATEGIES_LIMIT,
  STRATEGY_EMPTY,
  STRATEGY_ORDER_COLS,
  STRATEGY_POSITION_COLS,
  STRATEGY_TABS,
  strategiesMetaText,
  strategyDetailPairs,
  strategyOrdersOf,
  strategyParamPairs,
  strategyPositionsOf,
  strategyUniverseOf,
  type KvPair,
  type Row,
  type StrategyDetail
} from './account/acc'

type Tab = 'running' | 'history'
interface TabData { items: Row[]; runningDefinition?: string }
const active = useQueryString<Tab>('tab', 'running', ['running', 'history'])
const ui = useUiStore()
const stoppingId = ref(0)
const tabs = { running: useSectionRead<TabData>(), history: useSectionRead<TabData>() }
const search = reactive({ running: '', history: '' })
const current = computed(() => {
  const tab = tabs[active.value]
  return { rows: tab.data.value?.items ?? [], loaded: !!tab.data.value, loading: tab.loading.value,
    error: tab.error.value, updated: tab.updated.value }
})
const updated = computed(() => current.value.updated ? '上次成功 ' + fmtTime(current.value.updated) : ACC_NA)
const runningDef = computed(() => '口径：' + (tabs.running.data.value?.runningDefinition || ACC_NA))
const topText = computed(() => current.value.error && '策略加载失败（state=' + active.value + '）：' + current.value.error)
const filtered = computed(() => {
  const q = search[active.value].trim().toLowerCase()
  return current.value.rows.filter(row => !q || [row.name, row.id, '#' + row.id, row.instId, ...strategyUniverseOf(row)]
    .some(value => !isNil(value) && String(value).toLowerCase().includes(q)))
})
const metrics = computed(() => {
  const rows = filtered.value
  const count = (field: string) => {
    if (!rows.length) return '无样本'
    if (rows.some(row => isNil(row[field]) || !Number.isFinite(Number(row[field])))) return '数据不全'
    return accInt(rows.reduce((sum, row) => sum + Number(row[field]), 0))
  }
  return [
    { label: active.value === 'running' ? '运行中实例' : '历史实例', value: rows.length + ' / ' + current.value.rows.length, hint: '匹配 / 已加载' },
    { label: '持仓数', value: count('openPositions'), hint: '匹配实例 · 未平仓' },
    { label: '已平仓数', value: count('closedPositions'), hint: '匹配实例 · 已平仓' },
    { label: '订单数', value: count('orderCount'), hint: '匹配实例 · 订单合计' }
  ]
})

const expandedId = ref(0)
const detailRead = useSectionRead<StrategyDetail>()
const { data: detail, error: detailError, loading: detailLoading } = detailRead
const detailCard = ref<HTMLElement | null>(null)

const detailTitle = computed(() => '#' + expandedId.value)
const detailUpdated = computed(() => detailRead.updated.value ? fmtTime(detailRead.updated.value) : ACC_NA)
const detailPairs = computed<KvPair[]>(() => strategyDetailPairs(detail.value, expandedId.value))
const detailParams = computed<KvPair[]>(() => strategyParamPairs(detail.value))
const detailUniverse = computed(() => strategyUniverseOf(detail.value))
const detailPositions = computed(() => strategyPositionsOf(detail.value))
const detailOrders = computed(() => strategyOrdersOf(detail.value))


function errMsg(err: unknown): string {
  const e = err as { message?: unknown } | null
  return e && e.message ? String(e.message) : String(err)
}

function collapseDetail(restoreFocus = false): void {
  if (restoreFocus) document.querySelector<HTMLElement>(`[data-strategy-id="${expandedId.value}"]`)?.focus()
  expandedId.value = 0
  detailRead.clear()
}

function loadDetail() {
  const key = String(expandedId.value)
  return detailRead.load(key, signal => apiGet(EP.strategyStrategy(key), undefined, signal))
}

async function toggleDetail(id: number): Promise<void> {
  if (!Number.isFinite(id) || id <= 0) return
  if (expandedId.value === id) return collapseDetail(true)
  expandedId.value = id
  void loadDetail()
  await nextTick()
  detailCard.value?.focus()
}

/* 停止策略：确认后只把本地 status 改成 STOPPED，影子引擎下一轮调度就会跳过它 */
async function stopStrategy(row: Row): Promise<void> {
  const n = Number(row.id)
  if (!isFinite(n) || n <= 0) return
  if (stoppingId.value > 0) return
  const name = isNil(row.name) ? '#' + n : String(row.name)
  stoppingId.value = n
  try {
    const ok = await ui.confirmDialog(
      '停止策略',
      '确认停止策略 <b>' + esc(name) + '</b>（#' + n + '）？仅停止本地调度，不会立即平仓。',
      '停止策略'
    )
    if (!ok) return
    const res = await apiPost<{ status?: unknown }>(EP.accountStrategyCenterStatus(String(n)), { status: 'STOPPED' })
    const status = res && !isNil(res.status) ? String(res.status) : 'STOPPED'
    ui.toast('策略 #' + n + ' 已停止（status=' + status + '）', 'ok')
    tabs.history.clear()
    if (expandedId.value === n) collapseDetail()
    await Promise.all([loadTab('running', true), active.value === 'history' && loadTab('history', true)])
  } catch (err) {
    ui.toast('停止失败：' + errMsg(err), 'err')
  } finally {
    stoppingId.value = 0
  }
}

async function loadTab(name: Tab, force: boolean): Promise<void> {
  const tab = tabs[name]
  if (!force && tab.data.value) return
  const ok = await tab.load(name, async signal => {
    const data = await apiGet<TabData>(EP.strategyStrategies, { state: name, limit: STRATEGIES_LIMIT }, signal)
    if (!Array.isArray(data?.items)) throw new Error('缺少策略列表')
    return data
  })
  if (ok && name === active.value && !filtered.value.some(row => rowId(row) === expandedId.value)) collapseDetail()
}

function switchTab(name: 'running' | 'history'): void {
  active.value = name
  collapseDetail()
  void loadTab(name, false)
}

function refreshNow(): void {
  void loadTab(active.value, true)
}

function rowId(r: Row): number {
  return Number(r.id)
}

onMounted(() => {
  void loadTab('running', false)
})
</script>

<template>
  <section class="page" data-page="strategies">
    <div class="page-head">
      <div>
        <h1>马丁策略</h1>
        <p class="muted">选择实例查看详情，按 Esc 收起。停止本地调度不会立即平仓。</p>
      </div>
      <div class="page-actions">
        <span class="hint" id="strategies-updated">{{ updated }}</span>
        <button class="btn btn-sm" type="button" id="strategies-refresh" :disabled="current.loading" @click="refreshNow">{{ topText ? '重试' : '刷新' }}</button>
      </div>
    </div>

    <div v-if="topText" class="alert danger" role="alert" id="strategies-error">{{ topText }}</div>

    <div class="tabs" id="strategies-tabs" role="tablist">
      <button
        v-for="t in STRATEGY_TABS"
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

    <div class="instance-search">
      <input v-model="search[active]" type="search" aria-label="筛选策略实例" placeholder="名称、编号或自选合约" @input="collapseDetail()" />
      <span class="hint">仅筛选本栏已加载的实例，最多 {{ STRATEGIES_LIMIT }} 个</span>
    </div>
    <div v-if="current.loaded" role="region" aria-label="实例摘要">
      <MetricStrip :items="metrics" />
    </div>

    <div
      v-for="t in STRATEGY_TABS"
      :key="t.name"
      class="tab-panel"
      :class="{ 'is-active': active === t.name }"
      :data-panel="t.name"
    >
      <div v-if="active === t.name" class="card">
        <div class="card-head">
          <h2>{{ t.title }}</h2>
          <span v-if="current.loaded" class="muted" :id="'strategies-' + t.name + '-meta'">已加载{{ strategiesMetaText(current.rows.length) }}</span>
        </div>
        <p v-if="t.name === 'running'" class="hint" id="strategies-running-def">{{ runningDef }}</p>
        <p v-else class="hint">GET /api/v1/strategy/strategies?state=history&amp;limit=50</p>
        <div class="table-wrap" :id="'strategies-' + t.name + '-wrap'">
          <StateBlock v-if="!current.loaded && current.error" kind="error" :text="'策略加载失败：' + current.error" retry-text="重试" @retry="loadTab(t.name, true)" />
          <StateBlock v-else-if="!current.loaded" kind="loading" text="加载中…" />
          <StateBlock v-else-if="!current.rows.length" kind="empty" :text="STRATEGY_EMPTY[t.name]" />
          <StateBlock v-else-if="!filtered.length" kind="empty" text="无匹配实例，请调整筛选条件" />
          <table v-else-if="active === t.name">
            <thead>
              <tr>
                <th>id</th>
                <th>name</th>
                <th>status</th>
                <th>mode</th>
                <th class="num">持仓（开/平）</th>
                <th class="num">持仓名义 USD</th>
                <th class="num">未实现盈亏 USD</th>
                <th class="num">订单数</th>
                <th>最近下单</th>
                <th>创建时间</th>
                <th>操作</th>
              </tr>
            </thead>
            <tbody>
              <tr
                v-for="r in filtered"
                :key="rowId(r)"
                class="row-link" tabindex="0" aria-controls="strategies-detail-card"
                :aria-expanded="expandedId === rowId(r)"
                @keydown.enter.self.prevent="toggleDetail(rowId(r))"
                @keydown.space.self.prevent="toggleDetail(rowId(r))"
                :class="{ 'is-selected': rowId(r) === Number(expandedId) }"
                :data-strategy-id="r.id"
                @click="toggleDetail(rowId(r))"
              >
                <td class="mono">{{ isNil(r.id) ? ACC_NA : r.id }}</td>
                <td>{{ isNil(r.name) ? ACC_NA : r.name }}</td>
                <td v-html="badge(r.status)"></td>
                <td>{{ isNil(r.mode) ? ACC_NA : r.mode }}</td>
                <td class="num">{{ accInt(r.openPositions) }} / {{ accInt(r.closedPositions) }}</td>
                <td class="num">{{ accMoney(r.openNotionalUsd) }}</td>
                <td class="num" v-html="accPnl(r.unrealizedPnlUsd)"></td>
                <td class="num">{{ accInt(r.orderCount) }}</td>
                <td class="mono">{{ accTime(r.lastOrderAt) }}</td>
                <td class="mono">{{ accTime(r.createdAt) }}</td>
                <td class="oc-actions">
                  <button
                    class="btn btn-xs btn-danger"
                    type="button"
                    data-action="stop"
                    :data-id="r.id"
                    :disabled="stoppingId > 0 || r.running !== true"
                    :title="r.running === true ? '停止该策略' : '该策略未处于运行中'"
                    @click.stop="stopStrategy(r)"
                  >
                    {{ stoppingId === Number(r.id) ? '停止中…' : '停止' }}
                  </button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
      </div>
    </div>

    <div id="strategies-detail-card" ref="detailCard" v-show="expandedId > 0" tabindex="-1" class="card" @keydown.esc="collapseDetail(true)">
      <div class="card-head">
        <h2>策略详情 <span class="mono">{{ detailTitle }}</span></h2>
        <span class="hint">详情更新于 {{ detailUpdated }}</span>
        <button type="button" class="btn btn-sm" @click="collapseDetail(true)">收起详情</button>
      </div>
      <div id="strategies-detail">
        <StateBlock v-if="detailLoading" kind="loading" text="加载中…" />
        <div v-else-if="detailError" role="alert" class="alert danger">
          详情加载失败：{{ detailError }}
          <button type="button" class="btn btn-sm" @click="loadDetail()">重试</button>
        </div>
        <template v-else-if="detail">
          <div class="kv-grid">
            <div v-for="p in detailPairs" :key="p.key" class="kv">
              <span class="kv-key">{{ p.key }}</span>
              <span class="kv-val" v-html="p.html"></span>
            </div>
          </div>

          <details class="detail-block">
            <summary>参数 params（{{ detailParams.length }}）</summary>
            <p v-if="!detailParams.length" class="hint">{{ ACC_NA }}</p>
            <div v-else class="kv-grid">
              <div v-for="p in detailParams" :key="p.key" class="kv">
                <span class="kv-key">{{ p.key }}</span>
                <span class="kv-val" v-html="p.html"></span>
              </div>
            </div>
          </details>

          <details class="detail-block">
            <summary>自选合约 universe（{{ detailUniverse.length }}）</summary>
            <p v-if="!detailUniverse.length" class="hint">{{ ACC_NA }}</p>
            <div v-else class="chip-row">
              <span v-for="(u, i) in detailUniverse" :key="i" class="chip-static mono">{{ u }}</span>
            </div>
          </details>

          <div class="detail-block">
            <h4>当前持仓 positions（{{ detailPositions.length }}）</h4>
            <DataTable :cols="STRATEGY_POSITION_COLS" :rows="detailPositions" empty-text="无持仓" />
          </div>

          <div class="detail-block">
            <h4>最近订单 recentOrders（{{ detailOrders.length }}）</h4>
            <DataTable :cols="STRATEGY_ORDER_COLS" :rows="detailOrders" empty-text="该策略暂无订单" />
          </div>
        </template>
      </div>
    </div>
  </section>
</template>

<style scoped>
.instance-search { display: flex; flex-wrap: wrap; gap: 10px; align-items: center; }
.instance-search input { width: min(100%, 320px); padding: 7px var(--space-5); border: 1px solid var(--border-strong);
  background: var(--color-bg-panel); color: var(--text); border-radius: var(--radius-sm); font: inherit; }
summary { cursor: pointer; font-weight: 600; padding-block: 6px; }
.detail-block { min-width: 0; overflow-x: auto; }
.row-link:focus-visible { outline: 2px solid var(--color-focus-ring); outline-offset: -2px; }
@media (max-width: 600px) { .kv-grid { grid-template-columns: minmax(0, 1fr); } }
.page, .card, .tab-panel { min-width: 0; overflow-wrap: anywhere; }
.card-head { flex-wrap: wrap; }
</style>
