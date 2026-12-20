<script setup lang="ts">
import { computed } from 'vue'
import MetricStrip from './MetricStrip.vue'
import { fmtNum, fmtTime } from '../lib/format'
import { rateText, sampleSeries, type Sample, type Metric } from '../utils/series'

const props = defineProps<{ rows: Sample[]; metrics: Metric[]; timeField: string; valueMode?: 'percent' | 'number'; showChange?: boolean; showChangePercent?: boolean }>()

function chart(metric: Metric) {
  const { points, count, latest, mean, high, low, change, changeRate } = sampleSeries(props.rows, metric, props.timeField)
  const mode = props.valueMode ?? 'percent'
  const format = (value: number | null) => value === null ? '—' : mode === 'number' ? fmtNum(value) : rateText(value)
  const items: { label: string; value: string; tone?: string }[] = [
    { label: '最新', value: format(latest), tone: 'info' },
    { label: '均值', value: format(mean) },
    { label: '最高', value: format(high) },
    { label: '最低', value: format(low) }
  ]
  if (props.showChange) {
    const delta = change === null ? '—' : (change > 0 ? '+' : '') + format(change)
    const percent = props.showChangePercent && changeRate !== null ? ' · ' + (changeRate > 0 ? '+' : '') + fmtNum(changeRate * 100) + '%' : ''
    items.push({ label: '较上一有效点', value: delta + percent })
  }
  const first = points[0]?.time
  const last = points.at(-1)?.time ?? first
  const top = Math.max(high ?? 0, 0)
  const bottom = Math.min(low ?? 0, 0)
  const y = (v: number) => top === bottom ? 60 : 110 - 100 * (v - bottom) / (top - bottom)
  let path = ''
  const dots: { x: number; y: number }[] = []
  points.forEach(({ time, value }, i) => {
    if (value === null) return
    const x = first === last ? 250 : 6 + 488 * (time - first) / (last - first)
    const start = points[i - 1]?.value == null
    path += (start ? 'M' : 'L') + x + ' ' + y(value)
    if ((start || i === points.length - 1) && points[i + 1]?.value == null) dots.push({ x, y: y(value) })
  })
  return { ...metric, items, first, last, count, path, dots, zero: y(0), mode }
}

const charts = computed(() => props.metrics.map(chart))
</script>

<template>
  <div class="trends">
    <figure v-for="c in charts" :key="c.field">
      <figcaption><strong>{{ c.title }}</strong><span class="muted">有效 {{ c.count }} / {{ rows.length }} 条</span></figcaption>
      <template v-if="c.count">
        <MetricStrip :items="c.items" />
        <svg viewBox="0 0 500 120" preserveAspectRatio="none" role="img" :aria-label="c.title + '趋势'">
          <line aria-label="零线" x1="0" x2="500" :y1="c.zero" :y2="c.zero" />
          <path :d="c.path" vector-effect="non-scaling-stroke" />
          <circle v-for="(dot, i) in c.dots" :key="i" :cx="dot.x" :cy="dot.y" r="4" />
        </svg>
        <div class="axis muted"><span>{{ fmtTime(c.first) }}</span><span>{{ c.mode === 'number' ? '虚线为 0' : '虚线为 0%' }}</span><span>{{ fmtTime(c.last) }}</span></div>
      </template>
      <p v-else class="muted">暂无有效数据</p>
    </figure>
  </div>
</template>

<style scoped>
.trends { display: grid; gap: 14px; grid-template-columns: repeat(auto-fit, minmax(min(100%, 380px), 1fr)); margin-block: 14px; }
figure { min-width: 0; margin: 0; padding: 14px; border-radius: var(--radius-sm); background: var(--panel-alt); }
figcaption, .axis { display: flex; align-items: baseline; flex-wrap: wrap; justify-content: space-between; gap: 6px; }
.axis, figcaption span { font-size: 12px; }
figure :deep(.metric-strip) { grid-template-columns: repeat(auto-fit, minmax(min(100%, 96px), 1fr)); gap: 6px; }
figure :deep(.metric-tile) { padding: 10px; font-size: 12px; }
svg { display: block; width: 100%; height: 120px; color: var(--brand); }
line { stroke: var(--muted); stroke-dasharray: 5 4; }
path { stroke: currentColor; stroke-width: 2; stroke-linejoin: round; fill: none; }
circle { fill: currentColor; }
@media (max-width: 560px) {
  figure :deep(.metric-strip) { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .axis { flex-direction: column; }
}
</style>
