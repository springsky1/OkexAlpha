<script setup lang="ts">
/* 运行中的订单表：两类混排 + 顶部筛选；行可点选（选中项决定下方收益曲线画谁）。
   不复用 DataTable 是因为这张表需要「点击整行选中」，而 DataTable 只发勾选事件。 */
import { computed } from 'vue'
import StateBlock from '../../components/StateBlock.vue'
import {
  RUNNING_COLS,
  RUNNING_EMPTY,
  RUNNING_FILTERS,
  filterByKind,
  filterLabel,
  kindCounts,
  runningKey,
  summarizeRunning,
  summaryNote,
  type RunningItem
} from './running'
import { accMoney, accPct, accPnl } from '../account/acc'

const props = withDefaults(
  defineProps<{
    rows: RunningItem[]
    /* 当前筛选：all | perp | martingale（shadow 只在历史数据里出现，不进筛选） */
    filter: string
    /* 当前选中行的 key（空串表示没选中） */
    selectedKey: string
  }>(),
  { filter: 'all', selectedKey: '' }
)

const emit = defineEmits<{
  (e: 'filter', value: string): void
  (e: 'select', row: RunningItem, index: number): void
}>()

const counts = computed<Record<string, number>>(() => kindCounts(props.rows))

const visible = computed<RunningItem[]>(() => filterByKind(props.rows, props.filter))

/* 当前分组的收益汇总：口径与表格列一致，只汇总当前筛选下可见的行 */
const summary = computed(() => summarizeRunning(visible.value))

const summaryHead = computed<string>(() => filterLabel(props.filter) + ' · ' + summary.value.count + ' 项')

function keyOfTable(row: RunningItem, index: number): string {
  return runningKey(row, index)
}

function isSelected(row: RunningItem, index: number): boolean {
  return props.selectedKey !== '' && props.selectedKey === keyOfTable(row, index)
}

function cell(col: { render?: (row: RunningItem) => string; key?: string }, row: RunningItem): string {
  if (typeof col.render === 'function') return col.render(row)
  const v = col.key ? (row as Record<string, unknown>)[col.key] : ''
  return v === null || v === undefined || v === '' ? '-' : String(v)
}
</script>

<template>
  <div class="running-filter" id="orders-running-filter">
    <button
      v-for="f in RUNNING_FILTERS"
      :key="f.value"
      class="btn btn-xs"
      :class="{ 'is-active': filter === f.value }"
      type="button"
      :data-filter="f.value"
      @click="emit('filter', f.value)"
    >
      {{ f.label }}
      <span class="muted">{{ counts[f.value] || 0 }}</span>
    </button>
  </div>

  <!-- 当前分组（当前筛选）的收益汇总：条数与各路合计都直接来自上方表格的同一批行 -->
  <div class="running-sum" id="orders-running-summary">
    <span class="running-sum-head">{{ summaryHead }}</span>
    <span class="running-sum-kv">
      <span class="kv-key">本金 USD</span>
      <span class="kv-val mono">{{ accMoney(summary.investedUsd) }}</span>
    </span>
    <span class="running-sum-kv">
      <span class="kv-key">权益 USD</span>
      <span class="kv-val mono">{{ accMoney(summary.equityUsd) }}</span>
    </span>
    <span class="running-sum-kv">
      <span class="kv-key">已实现</span>
      <span class="kv-val mono" v-html="accPnl(summary.realizedPnlUsd)"></span>
    </span>
    <span class="running-sum-kv">
      <span class="kv-key">未实现</span>
      <span class="kv-val mono" v-html="accPnl(summary.unrealizedPnlUsd)"></span>
    </span>
    <span class="running-sum-kv">
      <span class="kv-key">总盈亏</span>
      <span class="kv-val mono" id="orders-running-summary-pnl" v-html="accPnl(summary.totalPnlUsd)"></span>
    </span>
    <span class="running-sum-kv">
      <span class="kv-key">收益率</span>
      <span class="kv-val mono" id="orders-running-summary-return">{{ accPct(summary.returnPct, true) }}</span>
    </span>
    <span v-if="summaryNote(summary)" class="running-sum-note" id="orders-running-summary-note">{{ summaryNote(summary) }}</span>
  </div>

  <StateBlock v-if="!visible.length" kind="empty" :text="rows.length ? '该分类下暂无运行中的订单' : RUNNING_EMPTY" />
  <table v-else id="orders-running-table">
    <thead>
      <tr>
        <th v-for="(c, i) in RUNNING_COLS" :key="i" :class="c.num ? 'num' : ''">{{ c.title }}</th>
      </tr>
    </thead>
    <tbody>
      <tr
        v-for="(row, r) in visible"
        :key="keyOfTable(row, r)"
        :class="{ 'is-selected': isSelected(row, r) }"
        :data-key="keyOfTable(row, r)"
        @click="emit('select', row, r)"
      >
        <td v-for="(c, i) in RUNNING_COLS" :key="i" :class="c.num ? 'num' : ''" v-html="cell(c as any, row)"></td>
      </tr>
    </tbody>
  </table>
</template>
