/* 导航分组回归：策略域与真实账户域分离；订单中心已并入「我的订单」，账户组只剩两条。 */
import { describe, expect, it } from 'vitest'
import { ALL_ROUTES, MIGRATED_ROUTES, NAV_GROUPS, findEntry } from '../src/nav'

function groupOf(key: string) {
  const g = NAV_GROUPS.filter((x) => x.key === key)[0]
  expect(g).toBeTruthy()
  return g
}

function routesOf(key: string): string[] {
  return groupOf(key).items.map((i) => i.route)
}

describe('nav 分组', () => {
  it('「策略」包含回测 / 选币筛选 / 影子订单 / 马丁策略 / 健康度 / 实盘', () => {
    expect(routesOf('strategy')).toEqual(['strategy-backtest', 'screener', 'shadow', 'strategies', 'health', 'live'])
  })

  it('「账户」只剩账户概览与合并后的我的订单', () => {
    expect(routesOf('account')).toEqual(['account', 'orders'])
  })

  it('马丁策略只在「策略」组出现一次（不再重复登记在账户组）', () => {
    const owners = NAV_GROUPS.filter((g) => g.items.some((i) => i.route === 'strategies')).map((g) => g.key)
    expect(owners).toEqual(['strategy'])
  })

  it('每组路由唯一，ALL_ROUTES 共 16 条（订单中心已并入我的订单）', () => {
    const all = NAV_GROUPS.reduce((acc: string[], g) => acc.concat(g.items.map((i) => i.route)), [])
    expect(new Set(all).size).toBe(all.length)
    expect(ALL_ROUTES.length).toBe(16)
    expect(ALL_ROUTES.indexOf('order-center')).toBe(-1)
  })

  it('MIGRATED_ROUTES 仍保留 order-center，旧链接由 Vue 承接而不是落 legacy iframe', () => {
    expect(MIGRATED_ROUTES.indexOf('order-center')).toBeGreaterThanOrEqual(0)
    const expected = MIGRATED_ROUTES.filter((r) => r !== 'order-center').sort()
    expect(ALL_ROUTES.slice().sort()).toEqual(expected)
  })

  it('findEntry 能按 route 取到登记项', () => {
    const e = findEntry('strategies')
    expect(e && e.label).toBe('马丁策略')
    expect(e && e.desc).toContain('停止')
  })

  it('我的订单的说明里写明已含运行中的订单与收益曲线', () => {
    const e = findEntry('orders')
    expect(e && e.label).toBe('我的订单')
    expect(e && e.desc).toContain('运行中')
    expect(e && e.desc).toContain('收益曲线')
  })
})
