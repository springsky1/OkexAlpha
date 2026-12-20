import { fmtNum } from '../lib/format'

export type Sample = Record<string, unknown>
export type Metric = { title: string; field: string; read?: (row: Sample) => unknown }

export function numeric(value: unknown): number | null {
  if (typeof value !== 'number' && (typeof value !== 'string' || !value.trim())) return null
  const n = Number(value)
  return Number.isFinite(n) ? n : null
}

export function rateText(value: unknown): string {
  const n = numeric(value)
  return n === null ? '-' : fmtNum(n * 100) + '%'
}

// 明细按接口顺序展示。图表保留空点，避免把缺值画成零或跨缺口连线。
export function sampleSeries(rows: readonly Sample[], metric: Metric, timeField = 'tsMs') {
  const points = rows.flatMap(row => {
    const time = numeric(row[timeField])
    if (time === null || time <= 0 || time > 8.64e15) return []
    const value = numeric(metric.read ? metric.read(row) : row[metric.field])
    return [{ time, value }]
  }).sort((a, b) => a.time - b.time)
  const values = points.flatMap(p => p.value === null ? [] : [p.value])
  const count = values.length
  const latest = values.at(-1) ?? null
  const previous = values.at(-2) ?? null
  const change = latest === null || previous === null ? null : latest - previous
  return {
    points, count, latest, change,
    changeRate: previous && change !== null ? change / Math.abs(previous) : null,
    mean: count ? values.reduce((sum, v) => sum + v, 0) / count : null,
    high: count ? Math.max(...values) : null,
    low: count ? Math.min(...values) : null
  }
}
