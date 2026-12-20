import { it, expect } from 'vitest'
import { sampleSeries } from '../src/utils/series'

it('升降序结果一致，忽略空白与非数值，按前一有效值计算变化', () => {
  const m = { title: '持仓量', field: 'oi' }
  const rows = [null, 3, '  ', false, NaN, '6', undefined].map((oi, i) => ({ tsMs: i + 1, oi }))
  const desc = [...rows].reverse()
  const series = sampleSeries(desc, m)
  expect(series).toEqual(sampleSeries(rows, m))
  expect(desc[0].tsMs).toBe(7)
  expect(series).toMatchObject({ latest: 6, count: 2, mean: 4.5, change: 3, changeRate: 1 })
  const zero = { tsMs: 1, oi: 0 }
  expect(sampleSeries([zero], m)).toMatchObject({ latest: 0, change: null, changeRate: null })
  expect(sampleSeries([zero, rows[1]], m)).toMatchObject({ change: 3, changeRate: null })
})
