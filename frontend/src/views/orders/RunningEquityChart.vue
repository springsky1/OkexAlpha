<script setup lang="ts">
/* 运行中の单项收益曲线：几何与绘制直接复用回测页的 drawBtEquity（同一套网格/基准线/填充），
   只把 RunningEquityPoint 映射成 BtEquityPoint（ts_ms / equity / drawdown_pct）。 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import StateBlock from '../../components/StateBlock.vue'
import { drawBtEquity } from '../strategy-backtest/btDraw'
import type { BtEquityPoint } from '../strategy-backtest/btLogic'
import { equityEmptyText, focusMeta, type RunningEquityPoint, type RunningFocus } from './running'

import { fmtTime } from '../../lib/format'

const props = withDefaults(
  defineProps<{
    focus: RunningFocus | null
    points: RunningEquityPoint[]
    loading: boolean
    error: string
    updated: number
    /* 「立即同步」在途：由父组件持有，避免同一按钮被连点 */
    syncing: boolean
  }>(),
  { focus: null, points: () => [], loading: false, error: '', syncing: false }
)

const emit = defineEmits<{ (e: 'sync' | 'retry' | 'close'): void }>()

const canvasEl = ref<HTMLCanvasElement | null>(null)
let ro: ResizeObserver | null = null

/* 按 tsMs 升序映射成回测页的点结构；顺带算回撤（曲线上用不到，几何函数要求这个字段） */
const chartPoints = computed<BtEquityPoint[]>(() => {
  const src = props.points.slice().sort((a, b) => a.tsMs - b.tsMs)
  const out: BtEquityPoint[] = []
  let peak = -Infinity
  for (let i = 0; i < src.length; i++) {
    const p = src[i]
    if (!p || p.equityUsd == null || !Number.isFinite(p.tsMs) || p.tsMs <= 0) continue
    const eq = Number(p.equityUsd)
    if (!isFinite(eq)) continue
    if (eq > peak) peak = eq
    const dd = peak > 0 && isFinite(peak) ? ((peak - eq) / peak) * 100 : 0
    out.push({ ts_ms: Number(p.tsMs), equity: eq, drawdown_pct: dd })
  }
  return out
})

const emptyText = computed<string>(() => equityEmptyText(chartPoints.value.length))
const meta = computed<string>(() => focusMeta(props.focus, chartPoints.value.length))

const period = computed(() => {
  const pts = chartPoints.value
  if (!pts.length) return ''
  const start = fmtTime(pts[0].ts_ms)
  return pts.length === 1 ? start : start + ' 至 ' + fmtTime(pts[pts.length - 1].ts_ms)
})

function redraw(): void {
  if (!canvasEl.value) return
  if (chartPoints.value.length < 2) return
  drawBtEquity(canvasEl.value, chartPoints.value)
}

function schedule(): void {
  void nextTick(() => redraw())
}

watch(() => props.points, schedule)
watch(() => props.focus && props.focus.key, schedule)

onMounted(() => {
  const wrap = canvasEl.value ? canvasEl.value.parentElement : null
  if (wrap && typeof ResizeObserver === 'function') {
    ro = new ResizeObserver(() => redraw())
    ro.observe(wrap)
  }
  schedule()
})

onBeforeUnmount(() => {
  if (ro) {
    ro.disconnect()
    ro = null
  }
})
</script>

<template>
  <div class="card" id="orders-equity" @keydown.esc="emit('close')">
    <div class="card-head">
      <h2>收益曲线<span v-if="focus"> · {{ focus.title }}</span></h2>
      <button v-if="focus" type="button" class="btn btn-xs" @click="emit('close')">取消选择</button>
      <span class="page-actions">
        <span class="muted" id="orders-equity-meta">{{ meta }}</span>
        <button
          class="btn btn-xs"
          type="button"
          id="orders-equity-sync"
          :disabled="syncing || !focus"
          @click="emit('sync')"
        >
          {{ syncing ? '同步中…' : '立即同步' }}
        </button>
      </span>
    </div>
    <p v-if="period" class="hint">已加载采样时段（本地时间）{{ period }} · 权益 USD</p>
    <p v-if="updated" class="hint">上次读取 {{ fmtTime(updated) }}</p>
    <div v-if="error" class="alert danger" role="alert">
      {{ error }}{{ period ? '，显示上次成功结果' : '' }}
      <button class="btn btn-xs" type="button" @click="emit('retry')">重试</button>
    </div>
    <StateBlock v-if="loading && !period" kind="loading" text="加载中…" />
    <StateBlock v-else-if="!focus" kind="empty" text="在上方选中一条运行中的订单，查看它的收益曲线" />
    <StateBlock v-else-if="emptyText && !error" kind="empty" :text="emptyText" />
    <div class="chart-wrap" v-show="!!focus && !emptyText">
      <canvas ref="canvasEl"></canvas>
    </div>
  </div>
</template>

<style scoped>
#orders-equity { margin: var(--space-6) 0 0; overflow-wrap: anywhere; }
.page-actions { min-width: 0; }
</style>
