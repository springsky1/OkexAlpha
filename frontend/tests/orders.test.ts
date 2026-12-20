import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'

/* 运行中订单的收益曲线组件会在挂载时读 canvas 2d 上下文（jsdom 没有），这里用桩对象接住绘制调用 */
const ctxStub = new Proxy(
  {},
  {
    get: (_t, prop) => {
      if (prop === 'canvas') return { width: 600, height: 300 }
      return () => undefined
    },
    set: () => true
  }
)
vi.spyOn(HTMLCanvasElement.prototype, 'getContext').mockImplementation((() => ctxStub) as any)

const uiMocks = vi.hoisted(() => ({
  toast: vi.fn(),
  confirmDialog: vi.fn(async () => true),
  lastRefresh: { value: '—' }
}))

vi.mock('../src/api/client', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiRawGet: vi.fn()
}))

vi.mock('../src/stores/ui', () => ({
  useUiStore: () => uiMocks
}))

import { apiGet, apiPost } from '../src/api/client'
import { EP } from '../src/api/endpoints'
import OrdersView from '../src/views/OrdersView.vue'
import {
  RUNNING_COLS,
  RUNNING_FILTERS,
  equityEmptyText,
  healthCell,
  healthDetail,
  healthHref,
  healthOf,
  healthSeverity,
  kindCounts,
  summarizeRunning,
  summaryNote
} from '../src/views/orders/running'

type Mocked = {
  mockImplementation: (f: (p: string, q?: unknown) => unknown) => void
  mockRejectedValue: (v: unknown) => void
  mock: { calls: unknown[][] }
}
const mocked = apiGet as unknown as Mocked
const mockedPost = apiPost as unknown as {
  mockResolvedValue: (v: unknown) => void
  mock: { calls: unknown[][] }
}

const runningPayload = {
  kind: 'all',
  ok: true,
  total: 2,
  items: [
    {
      kind: 'perp',
      key: 'BTC-USDT-SWAP|long',
      title: 'BTC-USDT-SWAP',
      subtitle: '永续持仓 · 多',
      instId: 'BTC-USDT-SWAP',
      side: 'long',
      state: 'OPEN',
      investedUsd: 500,
      equityUsd: 530,
      realizedPnlUsd: 0,
      unrealizedPnlUsd: 30,
      totalPnlUsd: 30,
      returnPct: 0.06
    },
    {
      kind: 'martingale',
      key: 'algo-1001',
      title: 'ETH-USDT-SWAP 马丁',
      subtitle: 'OKX contract_dca',
      instId: 'ETH-USDT-SWAP',
      side: 'long',
      state: 'running',
      investedUsd: 200,
      equityUsd: 190,
      realizedPnlUsd: -5,
      unrealizedPnlUsd: -5,
      totalPnlUsd: -10,
      returnPct: -0.05
    },
    /* 「运行中的订单」不再收录本地影子策略：它不下真单，动能盈亏是模拟值。
       这里刻意不放 shadow 行，防止有人又把三类混排加回来。 */
  ],
  issues: []
}

const equityPayload = {
  kind: 'perp',
  key: 'BTC-USDT-SWAP|long',
  ok: true,
  total: 3,
  points: [
    { tsMs: 1700000000000, equityUsd: 500, totalPnlUsd: 0 },
    { tsMs: 1700000060000, equityUsd: 515, totalPnlUsd: 15 },
    { tsMs: 1700000120000, equityUsd: 530, totalPnlUsd: 30 }
  ]
}

const pendingPayload = {
  ok: true,
  total: 1,
  items: [
    {
      instId: 'BTC-USDT-SWAP',
      ordId: '9001',
      clOrdId: 'cli-9001',
      side: 'buy',
      posSide: 'long',
      ordType: 'limit',
      state: 'live',
      sz: '0.01',
      px: '70000',
      uTime: '2026-11-02T10:00:00Z'
    }
  ]
}

const syncPayload = {
  ok: true,
  fetched: { pending: 1, history: 0, positions: 0, fills: 0 },
  lastSyncedAt: '2026-11-11T20:00:00Z'
}

function mockAll() {
  mocked.mockImplementation((path: string) => {
    if (path === EP.accountRunning) return Promise.resolve(runningPayload)
    if (path === EP.accountRunningEquity) return Promise.resolve(equityPayload)
    if (path === EP.accountExchangeOrders) return Promise.resolve(pendingPayload)
    if (path === EP.accountExchangePositions || path === EP.accountExchangeFills) {
      return Promise.resolve({ ok: true, total: 0, items: [] })
    }
    if (path === EP.accountBorrowRepay || path === EP.accountBills) return Promise.resolve({ ok: true, total: 0, items: [] })
    return Promise.reject(new Error('unexpected path ' + path))
  })
}

function mountView() {
  return mount(OrdersView, { global: { plugins: [createPinia()] } })
}

describe('运行中订单的健康度列', () => {
  it('级别严重度与后端 HealthLevel 一致：UNKNOWN 比 OK 重、比 WATCH 轻', () => {
    expect(healthSeverity('OK')).toBe(0)
    expect(healthSeverity('UNKNOWN')).toBe(1)
    expect(healthSeverity('WATCH')).toBe(2)
    expect(healthSeverity('WARN')).toBe(3)
    expect(healthSeverity('CRITICAL')).toBe(4)
    expect(healthSeverity(null)).toBe(0)
  })

  it('没有 health 字段（后端未升级/老响应）渲染成 —，不是未覆盖也不是 OK', () => {
    expect(healthOf({} as any)).toBeNull()
    expect(healthCell({} as any)).toContain('—')
    expect(healthCell({} as any)).not.toContain('UNCOVERED')
  })

  it('covered=false 显示灰色「未覆盖」，绝不显示 OK', () => {
    const row = { health: { covered: false, level: null, actionable: false, tags: [], rules: [] } }
    const html = healthCell(row as any)
    expect(html).toContain('UNCOVERED')
    expect(html).toContain('未覆盖')
    expect(html).not.toContain('data-status="OK"')
  })

  it('有记录时显示级别徽标 + 风险维度，明细进 title 悬停', () => {
    const row = {
      health: {
        covered: true,
        level: 'WARN',
        prevLevel: 'OK',
        actionable: true,
        tags: ['MARGIN'],
        rules: [
          { rule: 'POS_STOP_PROXIMITY', title: '止损过近', tag: 'MARGIN', level: 'WARN', blocking: true }
        ],
        lastSeenAt: '2026-11-30T10:00:00Z'
      }
    }
    const html = healthCell(row as any)
    expect(html).toContain('data-status="WARN"')
    expect(html).toContain('MARGIN')
    // 上一轮是 OK，本轮 WARN：要有恶化箭头
    expect(html).toContain('health-worse')
    const detail = healthDetail(healthOf(row as any)!)
    expect(detail).toContain('止损过近')
    expect(detail).toContain('阻断开仓')
  })

  it('未覆盖行的悬停文案说明「没被检查过」，而不是「没问题」', () => {
    const detail = healthDetail(healthOf({ health: { covered: false } } as any)!)
    expect(detail).toContain('还没有体检记录')
  })

  it('列里新增健康度列', () => {
    expect(RUNNING_COLS.map((c) => c.title)).toContain('健康度')
  })

  it('徽标是到体检详情页的链接：币去 coins、机器人去 bots，id 要转义', () => {
    expect(healthHref({ objectKind: 'COIN', objectId: 'BTC-USDT-SWAP' } as any)).toBe(
      '#/health?tab=coins&object=BTC-USDT-SWAP'
    )
    expect(healthHref({ objectKind: 'BOT', objectId: '412' } as any)).toBe('#/health?tab=bots&object=412')
    // 没有对象 id 就不给链接，避免跳到体检页却定位不到任何东西
    expect(healthHref({ objectKind: 'COIN', objectId: '' } as any)).toBe('')
    const html = healthCell({ health: { covered: true, level: 'WARN', objectKind: 'COIN', objectId: 'ETH-USDT-SWAP' } } as any)
    expect(html).toContain('health-link')
    /* href 里的 & 会被 HTML 转义成 &amp;，浏览器解析后仍是正确的深链 */
    expect(html).toContain('#/health?tab=coins&amp;object=ETH-USDT-SWAP')
  })

  it('未覆盖徽标同样是链接，且颜色改成警告黄（不再是死灰）', () => {
    const html = healthCell({ health: { covered: false, objectKind: 'BOT', objectId: '9' } } as any)
    expect(html).toContain('UNCOVERED')
    expect(html).toContain('未覆盖')
    expect(html).toContain('#/health?tab=bots&amp;object=9')
  })
})

describe('运行中的订单：常量与文案', () => {
  it('筛选项是全部 + 两类，影子策略不在这张表里', () => {
    expect(RUNNING_FILTERS.map((f) => f.value)).toEqual(['all', 'perp', 'martingale'])
    expect(RUNNING_FILTERS.map((f) => f.label)).toEqual(['全部', '永续合约', '永续合约马丁'])
  })

  it('列里同时有本金 / 权益 / 已实现 / 未实现 / 总盈亏 / 收益率', () => {
    const titles = RUNNING_COLS.map((c) => c.title)
    expect(titles).toContain('本金 USD')
    expect(titles).toContain('权益 USD')
    expect(titles).toContain('已实现')
    expect(titles).toContain('未实现')
    expect(titles).toContain('总盈亏')
    expect(titles).toContain('收益率')
  })

  it('各类计数按 kind 分组，影子行不进合计也不计数', () => {
    const counts = kindCounts([{ kind: 'perp' }, { kind: 'perp' }, { kind: 'shadow' }])
    expect(counts.all).toBe(2)
    expect(counts.perp).toBe(2)
    expect(counts.martingale).toBe(0)
  })

  it('曲线点数不足两点时给的是等待文案而不是空字符串', () => {
    expect(equityEmptyText(0)).toContain('暂无收益曲线')
    expect(equityEmptyText(1)).toContain('只有一个采样点')
    expect(equityEmptyText(2)).toBe('')
  })
})

describe('OrdersView 合并页', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    mockAll()
    mockedPost.mockResolvedValue(syncPayload)
  })

  it('首屏只请求运行中的订单，不碰交易所镜像', async () => {
    const w = mountView()
    await flushPromises()
    expect(apiGet).toHaveBeenCalledTimes(1)
    expect(apiGet).toHaveBeenCalledWith(EP.accountRunning, { kind: 'all', limit: 100 }, expect.any(AbortSignal))
    expect(apiPost).not.toHaveBeenCalled()
    expect(w.find('#orders-running-meta').text()).toBe('运行中 2 项')
    w.unmount()
  })

  it('已加载摘要可分开查看永续持仓与官方马丁，不额外请求', async () => {
    const w = mountView()
    await flushPromises()
    const summary = w.get('[aria-label=运行项摘要]')
    expect(summary.text()).toContain('已加载')
    expect(summary.text()).toContain('永续持仓')
    const bots = summary.findAll('button').find(b => b.text().includes('官方马丁机器人'))!
    expect(bots.text()).toContain('1')
    await bots.trigger('click')
    expect(w.findAll('#orders-running-table tbody tr')).toHaveLength(1)
    expect(w.get('#orders-running-table').text()).toContain('ETH-USDT-SWAP')
    expect(w.get('#orders-running-summary-pnl').text()).toBe('-10.00')
    expect(apiGet).toHaveBeenCalledTimes(1)
    expect(apiPost).not.toHaveBeenCalled()
    w.unmount()
  })

  it('快速换行只显示最后对象的采样时段，支持键盘选择并清空不可见曲线', async () => {
    let finish!: (data: unknown) => void
    const first = new Promise(resolve => { finish = resolve })
    mocked.mockImplementation((path, q) => {
      if (path === EP.accountRunning) return Promise.resolve(runningPayload)
      if ((q as { kind: string }).kind === 'perp') return first
      return Promise.resolve({ ok: true, kind: 'martingale', key: 'algo-1001', points: [equityPayload.points[0]] })
    })
    const w = mountView()
    await flushPromises()
    const rows = w.findAll('#orders-running-table tbody tr')
    await rows[0].trigger('click')
    await rows[1].trigger('click')
    await flushPromises()
    finish(equityPayload)
    await flushPromises()
    const chart = w.get('#orders-equity')
    expect(chart.text()).toContain('曲线 1 点')
    expect(chart.text()).toContain('ETH-USDT-SWAP')
    expect(chart.text()).toMatch(/采样时段.*2023-11-/)
    await rows[0].trigger('keydown', { key: 'Enter' })
    await flushPromises()
    expect(chart.text()).toContain('BTC-USDT-SWAP')
    expect(chart.text()).toMatch(/2023-11-.*至.*2023-11-/)
    await rows[0].trigger('keydown', { key: 'Escape' })
    expect(chart.text()).toContain('在上方选中')
    await rows[0].trigger('click')
    await w.get('[data-filter=martingale]').trigger('click')
    expect(chart.text()).toContain('在上方选中')
    expect(apiPost).not.toHaveBeenCalled()
    w.unmount()
  })

  it('三个同步入口可独立发起，连点不重复，后发同步清空旧曲线后不被先发结果覆盖', async () => {
    const w = mountView()
    await flushPromises()
    await w.get('#orders-running-table tbody tr').trigger('click')
    await flushPromises()
    await w.get('[data-tab=pending]').trigger('click')
    await flushPromises()
    await w.get('#orders-pending-wrap tbody input').setValue(true)
    await w.get('[data-tab=running]').trigger('click')
    const pending: Array<(data: unknown) => void> = []
    vi.mocked(apiPost).mockImplementation(() => new Promise(resolve => pending.push(resolve)))
    try {
      for (const entry of ['#orders-running-sync', '#orders-equity-sync', '#oc-selection-sync']) {
        if (entry === '#oc-selection-sync') await w.get('[data-tab=pending]').trigger('click')
        await w.get(entry).trigger('click')
        await w.get(entry).trigger('click')
      }
      expect(pending).toHaveLength(3)
      pending[2](syncPayload)
      await flushPromises()
      await w.get('[data-tab=running]').trigger('click')
      pending[1]({ ...runningPayload, total: 0, items: [] })
      await flushPromises()
      pending[0](runningPayload)
      await flushPromises()
      expect(w.findAll('#orders-running-table tbody tr')).toHaveLength(0)
      expect(w.get('#orders-equity').text()).toContain('在上方选中')
    } finally {
      mockedPost.mockResolvedValue(syncPayload)
      w.unmount()
    }
  })

  it('同一运行列表刷新超时保留上次成功结果和时间，可重试', async () => {
    const w = mountView()
    await flushPromises()
    const stamp = w.get('#orders-updated').text()
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    try {
      mocked.mockImplementation(() => new Promise(() => {}))
      await w.get('#orders-refresh').trigger('click')
      expect(apiGet).toHaveBeenCalledTimes(2)
      await vi.advanceTimersByTimeAsync(30001)
      await flushPromises()
      expect((mocked.mock.calls[1][2] as AbortSignal).aborted).toBe(true)
      expect(w.get('#orders-running-wrap').text()).toContain('超时')
      expect(w.get('#orders-running-wrap').text()).toContain('BTC-USDT-SWAP')
      expect(w.get('#orders-updated').text()).toContain(stamp)
      mockAll()
      await w.get('#orders-refresh').trigger('click')
      await flushPromises()
      expect(w.get('#orders-running-wrap').text()).not.toContain('超时')
    } finally {
      vi.useRealTimers()
      w.unmount()
    }
  })

  it('单一数据源失败时摘要显示不可用而非零，已加载类别仍可查看', async () => {
    mocked.mockImplementation(() => Promise.resolve({
      ok: true, total: 1, items: [runningPayload.items[0]],
      issues: [{ kind: 'martingale', message: '限流' }]
    }))
    const w = mountView()
    await flushPromises()
    expect(w.get('[aria-label=运行项摘要]').text()).toMatch(/官方马丁机器人.*不可用/)
    expect(w.get('#orders-running-table').text()).toContain('BTC-USDT-SWAP')
    w.unmount()
  })

  it('七 tab：运行中在最前，其余沿用订单中心六个', async () => {
    const w = mountView()
    await flushPromises()
    const tabs = w.findAll('#orders-tabs .tab')
    expect(tabs.length).toBe(7)
    expect(tabs.map((t) => t.text())).toEqual([
      '运行中',
      '当前委托',
      '历史委托',
      '历史仓位',
      '交易账单',
      '借币数据',
      '资金账单'
    ])
    w.unmount()
  })

  it('运行中表格混排两类，且带分类计数', async () => {
    const w = mountView()
    await flushPromises()
    const rows = w.findAll('#orders-running-table tbody tr')
    expect(rows.length).toBe(2)
    const text = w.find('#orders-running-wrap').text()
    expect(text).toContain('BTC-USDT-SWAP')
    expect(text).toContain('永续合约马丁')
    expect(text).not.toContain('本地影子策略')
    expect(w.find('[data-filter="perp"]').text()).toContain('永续合约')
    w.unmount()
  })

  it('按永续合约筛选后只剩那一类', async () => {
    const w = mountView()
    await flushPromises()
    await w.find('[data-filter="perp"]').trigger('click')
    await flushPromises()
    const rows = w.findAll('#orders-running-table tbody tr')
    expect(rows.length).toBe(1)
    expect(rows[0].text()).toContain('BTC-USDT-SWAP')
    w.unmount()
  })

  it('点选一行后请求该项收益曲线并显示曲线卡片', async () => {
    const w = mountView()
    await flushPromises()
    const row = w.find('#orders-running-table tbody tr[data-key="BTC-USDT-SWAP|long"]')
    await row.trigger('click')
    await flushPromises()
    expect(apiGet).toHaveBeenCalledWith(EP.accountRunningEquity, {
      kind: 'perp',
      key: 'BTC-USDT-SWAP|long',
      limit: 500
    }, expect.any(AbortSignal))
    expect(w.find('#orders-equity').exists()).toBe(true)
    expect(w.find('#orders-equity-meta').text()).toContain('曲线 3 点')
    w.unmount()
  })

  it('没选中任何行时曲线卡片显示引导文案', async () => {
    const w = mountView()
    await flushPromises()
    expect(w.find('#orders-equity').text()).toContain('在上方选中一条运行中的订单')
    w.unmount()
  })

  it('切到镜像 tab 才同步一次并读本地镜像，切回不重复同步', async () => {
    const w = mountView()
    await flushPromises()

    await w.find('[data-tab="pending"]').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.accountExchangeSync, undefined, {
      instType: 'SWAP',
      limit: 100,
      force: false
    })
    expect(apiGet).toHaveBeenCalledWith(EP.accountExchangeOrders, {
      state: 'pending',
      instType: 'SWAP',
      limit: 100,
      offset: 0
    }, expect.any(AbortSignal))
    expect(w.find('#orders-pending-wrap').text()).toContain('BTC-USDT-SWAP')

    await w.find('[data-tab="positions"]').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledTimes(1)
    w.unmount()
  })

  it('刷新按钮在镜像 tab 上带 force=true 再同步', async () => {
    const w = mountView()
    await flushPromises()
    await w.find('[data-tab="pending"]').trigger('click')
    await flushPromises()
    await w.find('#orders-refresh').trigger('click')
    await flushPromises()
    const syncCalls = mockedPost.mock.calls.filter((c) => c[0] === EP.accountExchangeSync)
    expect(syncCalls.length).toBe(2)
    expect(syncCalls[1][2]).toEqual({ instType: 'SWAP', limit: 100, force: true })
    w.unmount()
  })

  it('运行中的订单接口失败时给出错误条与「加载失败」', async () => {
    mocked.mockRejectedValue(new Error('boom'))
    const w = mountView()
    await flushPromises()
    expect(w.find('#orders-running-wrap').text()).toContain('运行中的订单加载失败：boom')
    expect(w.find('#orders-running-meta').text()).toBe('加载失败')
    w.unmount()
  })


  it('运行中卡片「立即同步」补采样点后重取列表并提示补了几个点', async () => {
    mockedPost.mockResolvedValue({ ...runningPayload, sampled: 3, sampledAt: 1700000120000, notice: null })
    const w = mountView()
    await flushPromises()
    await w.find('#orders-running-sync').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.accountRunningSync, undefined, { kind: 'all', limit: 100 })
    expect(String(uiMocks.toast.mock.calls[0][0])).toContain('已补 3 个收益采样点')
    expect(w.find('#orders-running-meta').text()).toBe('运行中 2 项')
    w.unmount()
  })

  it('另一轮采样正在进行时同步按钮只提示不报错', async () => {
    mockedPost.mockResolvedValue({
      ...runningPayload,
      sampled: -1,
      sampledAt: null,
      notice: '另一次采样正在进行，本次仅重取列表'
    })
    const w = mountView()
    await flushPromises()
    await w.find('#orders-running-sync').trigger('click')
    await flushPromises()
    expect(String(uiMocks.toast.mock.calls[0][0])).toContain('另一次采样正在进行')
    expect(w.find('#orders-running-table tbody tr').exists()).toBe(true)
    w.unmount()
  })

  it('同步接口失败时提示失败且列表保持原样', async () => {
    mockedPost.mockResolvedValue({ ok: false, error: { message: 'boom' } })
    const w = mountView()
    await flushPromises()
    await w.find('#orders-running-sync').trigger('click')
    await flushPromises()
    expect(String(uiMocks.toast.mock.calls[0][0])).toContain('同步失败：boom')
    expect(w.findAll('#orders-running-table tbody tr').length).toBe(2)
    w.unmount()
  })

  it('收益曲线卡的「立即同步」补点后重读当前选中项的曲线', async () => {
    mockedPost.mockResolvedValue({ ...runningPayload, sampled: 1, sampledAt: 1700000120000, notice: null })
    const w = mountView()
    await flushPromises()
    await w.find('#orders-running-table tbody tr[data-key="BTC-USDT-SWAP|long"]').trigger('click')
    await flushPromises()
    const before = mocked.mock.calls.filter((c) => c[0] === EP.accountRunningEquity).length
    await w.find('#orders-equity-sync').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.accountRunningSync, undefined, { kind: 'all', limit: 100 })
    const after = mocked.mock.calls.filter((c) => c[0] === EP.accountRunningEquity).length
    expect(after).toBe(before + 1)
    w.unmount()
  })

  it('没选中运行项时曲线同步按钮不可用', async () => {
    const w = mountView()
    await flushPromises()
    const btn = w.find('#orders-equity-sync')
    expect(btn.attributes('disabled')).toBeDefined()
    w.unmount()
  })

  it('某一类数据源失败时其它类照常展示', async () => {
    mocked.mockImplementation((path: string) => {
      if (path === EP.accountRunning) {
        return Promise.resolve({
          kind: 'all',
          ok: true,
          total: 1,
          items: [runningPayload.items[1]],
          issues: [{ kind: 'perp', message: '未配置完整凭证' }]
        })
      }
      if (path === EP.accountRunningEquity) return Promise.resolve(equityPayload)
      return Promise.resolve({ ok: true, total: 0, items: [] })
    })
    const w = mountView()
    await flushPromises()
    expect(w.findAll('#orders-running-table tbody tr').length).toBe(1)
    expect(w.find('[data-panel="running"]').text()).toContain('perp：未配置完整凭证')
    w.unmount()
  })
})

describe('当前分组的收益汇总', () => {
  it('两类合计：本金 / 权益 / 已实现 / 未实现 / 总盈亏 / 收益率逐项相加', () => {
    const s = summarizeRunning(runningPayload.items)
    expect(s.count).toBe(2)
    expect(s.investedUsd).toBe(700)
    expect(s.equityUsd).toBe(720)
    expect(s.realizedPnlUsd).toBe(-5)
    expect(s.unrealizedPnlUsd).toBe(25)
    expect(s.totalPnlUsd).toBe(20)
    /* 收益率 = 合计总盈亏 / 可作分母的本金合计 = 20 / 700 */
    expect(s.returnPct).toBeCloseTo(20 / 700, 10)
    expect(s.partial).toBe(false)
  })

  it('只有一类时只汇总那一类', () => {
    const s = summarizeRunning([runningPayload.items[0]])
    expect(s.count).toBe(1)
    expect(s.investedUsd).toBe(500)
    expect(s.totalPnlUsd).toBe(30)
    expect(s.returnPct).toBeCloseTo(0.06, 10)
  })

  it('缺收益字段的行不计入该项合计，并标记 partial', () => {
    const s = summarizeRunning([
      { kind: 'perp', investedUsd: 100, equityUsd: 110, totalPnlUsd: 10, realizedPnlUsd: 0, unrealizedPnlUsd: 10 },
      { kind: 'martingale', equityUsd: null, totalPnlUsd: null }
    ])
    expect(s.count).toBe(2)
    expect(s.investedUsd).toBe(100)
    expect(s.totalPnlUsd).toBe(10)
    expect(s.partial).toBe(true)
  })

  it('没有任何可算行时合计为 null 而不是 0', () => {
    const s = summarizeRunning([])
    expect(s.count).toBe(0)
    expect(s.investedUsd).toBeNull()
    expect(s.totalPnlUsd).toBeNull()
    expect(s.returnPct).toBeNull()
  })

  it('切换筛选后汇总条跟着当前分组重算', async () => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    mockAll()
    const w = mountView()
    await flushPromises()

    const all = w.find('#orders-running-summary')
    expect(all.exists()).toBe(true)
    expect(all.text()).toContain('全部 · 2 项')
    expect(all.find('#orders-running-summary-pnl').text()).toBe('+20.00')
    expect(w.find('#orders-running-summary-return').text()).toBe('+2.86%')

    await w.find('[data-filter="perp"]').trigger('click')
    await flushPromises()
    const perp = w.find('#orders-running-summary')
    expect(perp.text()).toContain('永续合约 · 1 项')
    expect(perp.find('#orders-running-summary-pnl').text()).toBe('+30.00')
    expect(w.find('#orders-running-summary-return').text()).toBe('+6.00%')
    w.unmount()
  })

  it('有行缺收益字段时汇总条给出说明', async () => {
    vi.clearAllMocks()
    setActivePinia(createPinia())
    mocked.mockImplementation((path: string) => {
      if (path === EP.accountRunning) {
        return Promise.resolve({
          kind: 'all',
          ok: true,
          total: 2,
          items: [
            { kind: 'perp', key: 'a', title: 'BTC-USDT-SWAP', investedUsd: 100, equityUsd: 110, totalPnlUsd: 10 },
            { kind: 'martingale', key: 'b', title: '马丁机器人', investedUsd: null, totalPnlUsd: null }
          ],
          issues: []
        })
      }
      return Promise.resolve({ ok: true, total: 0, items: [] })
    })
    const w = mountView()
    await flushPromises()
    const note = w.find('#orders-running-summary-note')
    expect(note.exists()).toBe(true)
    /* 本金/权益/总盈亏 只影响 1 行，已实现/未实现 两列整列为空 —— 逐项点名，不冒充全量合计 */
    expect(note.text()).toContain('本金 1/2')
    expect(note.text()).toContain('已实现 无数据')
    w.unmount()
  })

  /* 线上真实形态：46 条永续持仓行没有「已实现」，只有 8 条马丁机器人有。
     按老口径 partial 只盯本金/总盈亏，于是 8 行的已实现合计和 54 项并列显示，读起来像全量。 */
  it('某项只被部分行填值时点名该项的行数，而不是笼统说「部分行缺字段」', () => {
    const rows = [] as Array<Record<string, unknown>>
    for (let i = 0; i < 4; i++) {
      rows.push({ kind: 'perp', investedUsd: 10, equityUsd: 11, realizedPnlUsd: null, unrealizedPnlUsd: 1, totalPnlUsd: 1 })
    }
    rows.push({ kind: 'martingale', investedUsd: 100, equityUsd: 120, realizedPnlUsd: 20, unrealizedPnlUsd: 0, totalPnlUsd: 20 })
    const s = summarizeRunning(rows as never[])
    expect(s.count).toBe(5)
    expect(s.realizedPnlUsd).toBe(20)
    expect(s.coverage.realizedPnlUsd).toBe(1)
    expect(s.coverage.investedUsd).toBe(5)
    expect(s.partial).toBe(true)
    expect(s.partialFields.map((f) => f.key)).toEqual(['realizedPnlUsd'])
    expect(summaryNote(s)).toBe('已实现 仅 1/5 行有数据，合计只含这些行')
  })

  it('每一项都覆盖全量时不出说明，partial 为 false', () => {
    const s = summarizeRunning(runningPayload.items)
    expect(s.partialFields).toEqual([])
    expect(s.partial).toBe(false)
    expect(summaryNote(s)).toBe('')
  })

  it('某项整列没有数据时说明写「无数据」而不是 0 行合计', () => {
    const s = summarizeRunning([
      { kind: 'perp', investedUsd: 100, equityUsd: 110, unrealizedPnlUsd: 10, totalPnlUsd: 10 },
      { kind: 'perp', investedUsd: 200, equityUsd: 210, unrealizedPnlUsd: 10, totalPnlUsd: 10 }
    ])
    expect(s.realizedPnlUsd).toBeNull()
    expect(s.partialFields.map((f) => f.key)).toEqual(['realizedPnlUsd'])
    expect(summaryNote(s)).toBe('已实现 无数据（合计不含该项）')
  })
})
