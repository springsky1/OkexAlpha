import { describe, expect, it } from 'vitest'
import { analyze, reasons } from '../src/views/health/overview'
import type { ObjectView, RuleView } from '../src/views/health/v3'

const now = 1700000000000
const clock = { serverTimeMs: now, intervalMs: 1000 }
const rule = (level: string, age: number | null, id = 'A') => ({
  rule: id, level, lastSeenAt: age === null ? null : new Date(now - age).toISOString()
} as RuleView)
const coin = (...rules: RuleView[]): ObjectView => ({ objectKind: 'COIN', objectId: 'BTC',
  profile: {}, rules, tags: [], worstLevel: 'CRITICAL' })

describe('按对象汇总健康证据', () => {
  it('任何规则过期或未知不掩盖有效风险；三周期边界仍有效，原因按对象去重', () => {
    const c = coin(rule('CRITICAL', 3001), rule('WARN', 3000, 'B'), rule('UNKNOWN', 50, 'C'))
    const rows = analyze([c, c, { ...c, objectKind: 'BOT', bot: { closedAt: null } }], clock)
    expect(rows).toHaveLength(2)
    expect(rows[0].level).toBe('WARN')
    expect(rows[0].stale).toHaveLength(1)
    expect(rows[0].gap).toBe(true)
    expect(reasons(rows, 'risk').map(x => [x.id, x.count])).toEqual([['B', 2]])
    expect(reasons(rows, 'gap').map(x => x.id).sort()).toEqual(['A', 'C'])
  })
  it('不把空规则、缺时间、缺档案、未来时间或异常周期当成当前正常', () => {
    const good = coin(rule('OK', 0))
    for (const c of [coin(), coin(rule('WARN', null)), coin(rule('OK', -1)),
      { ...good, objectKind: 'BOT', bot: null }, { ...good, profile: null }]) {
      const [row] = analyze([c], clock)
      expect(row.gap).toBe(true)
      expect(row.level).toBe('UNKNOWN')
    }
    for (const intervalMs of [0, -1, NaN, Infinity, undefined]) {
      expect(analyze([good], { ...clock, intervalMs })[0].level).toBe('UNKNOWN')
    }
  })
})
