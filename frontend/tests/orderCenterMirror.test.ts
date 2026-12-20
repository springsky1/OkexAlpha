import { describe, it, expect, vi, beforeEach } from 'vitest'
import { mount, flushPromises } from '@vue/test-utils'
import { createPinia } from 'pinia'

/* 合并页默认停在「运行中」tab，收益曲线组件会读 canvas 2d 上下文（jsdom 没有），这里用桩对象接住 */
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

const SYNC_PATH = '/api/v1/account/exchange/sync'
const EXCHANGE_ORDERS = '/api/v1/account/exchange/orders'
const EXCHANGE_POSITIONS = '/api/v1/account/exchange/positions'
const EXCHANGE_FILLS = '/api/v1/account/exchange/fills'

const runningEmpty = { kind: 'all', ok: true, total: 0, items: [], issues: [] }

const ordersPayload = {
  ok: true,
  total: 2,
  lastSyncedAt: '2026-11-11T20:00:00Z',
  items: [
    {
      ordId: 'A1',
      instId: 'BTC-USDT-SWAP',
      side: 'sell',
      posSide: 'long',
      ordType: 'market',
      sz: '1',
      fillSz: '1',
      avgPx: '70100',
      state: 'filled',
      fee: '-0.14',
      pnl: '2.4',
      cTime: '1700000000000',
      uTime: '1700000200000'
    },
    {
      ordId: 'A2',
      instId: 'ETH-USDT-SWAP',
      side: 'buy',
      posSide: 'short',
      ordType: 'market',
      sz: '2',
      fillSz: '2',
      avgPx: '3100',
      state: 'filled',
      fee: '-0.2',
      pnl: '-1.1',
      cTime: '1700000000000',
      uTime: '1700000300000'
    }
  ]
}

const emptyPayload = { ok: true, total: 0, items: [] }

const syncPayload = {
  ok: true,
  fetched: { pending: 1, history: 1, positions: 0, fills: 0 },
  stored: { orders: 2, positions: 0, fills: 0 },
  syncedAt: '2026-11-11T20:00:00Z',
  lastSyncedAt: '2026-11-11T20:00:00Z'
}

const getMock = apiGet as unknown as {
  mockImplementation: (f: (p: string, q?: unknown) => unknown) => void
  mock: { calls: unknown[][] }
}
const postMock = apiPost as unknown as {
  mockResolvedValue: (v: unknown) => void
  mock: { calls: unknown[][] }
}

function mockAll() {
  getMock.mockImplementation((path: string) => {
    if (path === EP.accountRunning) return Promise.resolve(runningEmpty)
    if (path === EP.accountRunningEquity) return Promise.resolve({ ok: true, total: 0, points: [] })
    if (path === EXCHANGE_ORDERS) return Promise.resolve(ordersPayload)
    if (path === EXCHANGE_POSITIONS) return Promise.resolve(emptyPayload)
    if (path === EXCHANGE_FILLS) return Promise.resolve(emptyPayload)
    if (path === EP.accountStrategyCenter) return Promise.resolve({ ok: true, total: 1, items: [] })
    if (path === EP.accountBorrowRepay || path === EP.accountBills) return Promise.resolve(emptyPayload)
    return Promise.reject(new Error('unexpected path ' + path))
  })
}

function mountView() {
  return mount(OrdersView, { global: { plugins: [createPinia()] } })
}

describe('OrdersView 本地镜像与勾选汇总', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    postMock.mockResolvedValue(syncPayload)
    mockAll()
  })

  it('按币种分开汇总，手续费保留正负，胜率标明非零盈亏分母，切换标签不串选', async () => {
    getMock.mockImplementation(path => Promise.resolve(path === EP.accountRunning ? runningEmpty : {
      ...ordersPayload, items: [
        { ...ordersPayload.items[0], feeCcy: 'USDT' },
        { ...ordersPayload.items[1], feeCcy: 'USDC', instId: 'ETH-USDC-SWAP', fee: '0.2', pnl: '0' }
      ]
    }))
    const w = mountView()
    await flushPromises()
    await w.get('[data-tab=pending]').trigger('click')
    await flushPromises()
    for (const box of w.findAll('#orders-pending-wrap tbody input')) await box.setValue(true)
    const panel = w.get('#oc-selection')
    expect(panel.text()).toContain('已选 2 笔')
    expect(panel.text()).toMatch(/USDT.*-0.14.*\+2.26/)
    expect(panel.text()).toMatch(/USDC.*\+0.20/)
    expect(panel.text()).not.toContain('2.46')
    expect(panel.text()).toContain('1 胜 / 1 笔')
    expect(panel.text()).toContain('无非零盈亏')
    await w.get('[data-tab=history]').trigger('click')
    await flushPromises()
    expect(w.find('#oc-selection').exists()).toBe(false)
    await w.get('[data-tab=pending]').trigger('click')
    expect(w.get('#oc-selection').text()).toContain('已选 2 笔')
    w.unmount()
  })

  it('刷新镜像失败不丢上次勾选，重试成功清除消失项', async () => {
    const w = mountView()
    await flushPromises()
    await w.get('[data-tab=pending]').trigger('click')
    await flushPromises()
    await w.get('#orders-pending-wrap tbody input').setValue(true)
    const stamp = w.get('#orders-updated').text()
    getMock.mockImplementation(() => Promise.reject(new Error('超时')))
    await w.get('#orders-refresh').trigger('click')
    await flushPromises()
    expect(w.get('#orders-pending-wrap').text()).toContain('超时')
    expect(w.get('#orders-pending-wrap').text()).toContain('BTC-USDT-SWAP')
    expect(w.get('#orders-updated').text()).toBe(stamp)
    expect(w.get('#oc-selection').text()).toContain('已选 1 笔')
    getMock.mockImplementation(() => Promise.resolve(emptyPayload))
    await w.get('#orders-pending-wrap button').trigger('click')
    await flushPromises()
    expect(w.find('#oc-selection').exists()).toBe(false)
    expect(apiPost).toHaveBeenCalledTimes(2)
    w.unmount()
  })

  it('费用异币或缺失不冒充零成本净收益', async () => {
    getMock.mockImplementation(path => Promise.resolve(path === EP.accountRunning ? runningEmpty : {
      ...ordersPayload, items: [
        { ...ordersPayload.items[0], feeCcy: 'BTC' },
        { ...ordersPayload.items[1], fee: null }
      ]
    }))
    const w = mountView()
    await flushPromises()
    await w.get('[data-tab=pending]').trigger('click')
    await flushPromises()
    for (const box of w.findAll('#orders-pending-wrap tbody input')) await box.setValue(true)
    const panel = w.get('#oc-selection')
    expect(panel.text()).toContain('费用币种不同')
    expect(panel.text()).toContain('缺少手续费')
    expect(panel.text()).toContain('净收益暂不可算')
    w.unmount()
  })

  it('快速切回时仅保留最后请求并显示币本位微额费用', async () => {
    let resolve!: (value: unknown) => void
    let count = 0
    getMock.mockImplementation(path => {
      if (path === EP.accountRunning) return Promise.resolve(runningEmpty)
      if (path !== EXCHANGE_ORDERS) return Promise.resolve(emptyPayload)
      if (++count === 1) return new Promise(done => { resolve = done })
      return Promise.resolve({ items: [{ ...ordersPayload.items[0], instId: 'BTC-USD-SWAP', fee: '-0.00003', feeCcy: 'BTC', pnl: '0.00011' }] })
    })
    const w = mountView()
    await flushPromises()
    await w.get('[data-tab=pending]').trigger('click')
    await flushPromises()
    await w.get('[data-tab=bills]').trigger('click')
    await w.get('[data-tab=pending]').trigger('click')
    await flushPromises()
    resolve(ordersPayload)
    await flushPromises()
    expect(w.get('#orders-pending-wrap').text()).toContain('BTC-USD-SWAP')
    await w.get('#orders-pending-wrap tbody input').setValue(true)
    const panel = w.get('#oc-selection')
    expect(panel.text()).toContain('-0.00003')
    expect(panel.text()).toContain('+0.00008')
    expect(apiPost).toHaveBeenCalledTimes(1)
    w.unmount()
  })

  it('切到当前委托后自动同步一次，并从本地镜像读委托', async () => {
    const w = mountView()
    await flushPromises()

    await w.find('[data-tab="pending"]').trigger('click')
    await flushPromises()

    expect(apiPost).toHaveBeenCalledWith(SYNC_PATH, undefined, { instType: 'SWAP', limit: 100, force: false })
    expect(apiGet).toHaveBeenCalledWith(EXCHANGE_ORDERS, {
      state: 'pending',
      instType: 'SWAP',
      limit: 100,
      offset: 0
    }, expect.any(AbortSignal))
    expect(w.find('#orders-pending-wrap').text()).toContain('BTC-USDT-SWAP')
    w.unmount()
  })

  it('刷新按钮带 force=true 再同步一次', async () => {
    const w = mountView()
    await flushPromises()

    await w.find('[data-tab="pending"]').trigger('click')
    await flushPromises()
    await w.find('#orders-refresh').trigger('click')
    await flushPromises()

    const syncCalls = postMock.mock.calls.filter((call) => call[0] === SYNC_PATH)
    expect(syncCalls.length).toBe(2)
    expect(syncCalls[1][2]).toEqual({ instType: 'SWAP', limit: 100, force: true })
    expect(uiMocks.toast).toHaveBeenCalled()
    w.unmount()
  })

  it('勾选多行后展示汇总：笔数、净收益、胜率与按日柱', async () => {
    const w = mountView()
    await flushPromises()

    await w.find('[data-tab="pending"]').trigger('click')
    await flushPromises()

    const boxes = w.findAll('#orders-pending-wrap tbody input[type="checkbox"]')
    expect(boxes.length).toBe(2)
    await boxes[0].setValue(true)
    await boxes[1].setValue(true)
    await flushPromises()

    const panel = w.find('#oc-selection')
    expect(panel.exists()).toBe(true)
    expect(panel.text()).toContain('已选 2 笔')
    expect(panel.text()).toContain('净收益')
    expect(panel.text()).toContain('0.96')
    expect(panel.text()).toContain('50.00%')
    w.unmount()
  })


  it('汇总卡「立即同步」强制打交易所一遍后重读当前 tab，勾选按行键保留', async () => {
    const w = mountView()
    await flushPromises()

    await w.find('[data-tab="pending"]').trigger('click')
    await flushPromises()

    const boxes = w.findAll('#orders-pending-wrap tbody input[type="checkbox"]')
    await boxes[0].setValue(true)
    await boxes[1].setValue(true)
    await flushPromises()
    expect(w.find('#oc-selection').text()).toContain('已选 2 笔')

    await w.find('#oc-selection-sync').trigger('click')
    await flushPromises()

    const syncCalls = postMock.mock.calls.filter((call) => call[0] === SYNC_PATH)
    expect(syncCalls.length).toBe(2)
    expect(syncCalls[1][2]).toEqual({ instType: 'SWAP', limit: 100, force: true })
    /* 重读本地镜像后勾选不清空：汇总卡仍在，仍是 2 笔 */
    expect(w.find('#oc-selection').exists()).toBe(true)
    expect(w.find('#oc-selection').text()).toContain('已选 2 笔')
    w.unmount()
  })

  it('同步失败只提示，本地列表照常展示', async () => {
    postMock.mockResolvedValue({ ok: false, error: { kind: 'NETWORK', message: 'boom' } })

    const w = mountView()
    await flushPromises()
    await w.find('[data-tab="pending"]').trigger('click')
    await flushPromises()

    expect(uiMocks.toast).toHaveBeenCalled()
    expect(String(uiMocks.toast.mock.calls[0][0])).toContain('同步失败')
    expect(w.find('#orders-pending-wrap').text()).toContain('BTC-USDT-SWAP')
    w.unmount()
  })
})
