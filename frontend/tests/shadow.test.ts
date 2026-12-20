import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import ShadowView from '../src/views/ShadowView.vue'
import {
  actionLabel,
  buildEquityPath,
  entryTypeLabel,
  ownerLabel,
  shadowCashCols,
  shadowExecutionCols,
  shadowHealthCols,
  shadowOrderCols,
  shadowOverviewCards,
  shadowPositionCols,
  shadowTradeCols,
  sideCell,
  signedMoney,
  statusLabel,
  timeText
} from '../src/views/shadow/logic'
import { apiGet, apiPost } from '../src/api/client'
import { EP } from '../src/api/endpoints'

vi.mock('../src/api/client', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiRawGet: vi.fn()
}))

const toast = vi.fn()
vi.mock('../src/stores/ui', () => ({
  useUiStore: () => ({
    toast,
    confirmDialog: vi.fn().mockResolvedValue(true)
  })
}))

const NOW = Date.now()

function overviewPayload(): any {
  return {
    strategies: 1,
    openPositions: 1,
    closedPositions: 2,
    equityUsd: 1010,
    initialCapitalUsd: 1000,
    availableUsd: 900,
    cashUsd: 900,
    marginUsedUsd: 100,
    unrealizedPnlUsd: 10,
    realizedPnlUsd: 25,
    feesUsd: 3,
    fundingUsd: 0.5,
    openEntryFeeUsd: 0.2,
    totalPnlUsd: 34.8,
    returnPct: 3.48,
    marginRatio: 0.099,
    grossNotionalUsd: 500,
    netNotionalUsd: 500,
    lastTickAtMs: NOW,
    lastTickDurationMs: 120,
    lastTickNote: 'opened=0 closed=0',
    lastHealthCheckAtMs: NOW,
    lastHealthSummary: 'ok=1 warn=1',
    latestHealth: [
      { rule: 'SHADOW_SCHEDULER', level: 'OK', scope: 'engine', message: 'ok' },
      { rule: 'SHADOW_RISK', level: 'WARN', scope: 'position', instId: 'BTC-USDT-SWAP', message: 'warn' }
    ],
    reentryBlocks: [{ instId: 'ETH-USDT-SWAP', reentryBlockedUntil: new Date(NOW + 3600000).toISOString() }]
  }
}

function positionRow(): any {
  return {
    id: 9, instId: 'BTC-USDT-SWAP', side: 'long', ownerKey: 'strategy:42', status: 'OPEN',
    entryPx: 80000, markPx: 81000, sz: 1, notionalUsd: 500, marginUsd: 100, unrealizedPnl: 10,
    leverage: 5, liqPx: 60000, layersCount: 1, openedAt: NOW - 3600000
  }
}

function tradeRow(): any {
  return {
    id: 10, instId: 'BTC-USDT-SWAP', side: 'long', ownerKey: 'manual', status: 'CLOSED',
    entryPx: 79000, exitPx: 80000, sz: 1, notionalUsd: 500, marginUsd: 100, realizedPnlUsd: 12.5,
    feeUsd: 0.5, fundingUsd: 0, openedAt: NOW - 7200000, closedAt: NOW - 3600000, closeReason: 'TP'
  }
}

function executionRow(): any {
  return {
    id: 7, tradeId: 9, decidedAt: NOW, instId: 'BTC-USDT-SWAP', action: 'OPEN', side: 'buy', px: 80000,
    sz: 1, notionalUsd: 500, feeUsd: 0.2, fundingUsd: 0, grossPnlUsd: 0, realizedPnlUsd: 0,
    status: 'FILLED', reason: 'OPEN'
  }
}

function preflightPayload(extra: Record<string, any> = {}): any {
  return {
    instId: 'BTC-USDT-SWAP', tradable: true, minSz: 1, lotSz: 0.1, notionalPerContractUsd: 100,
    minNotionalUsd: 100, lastPx: 80000, suggestedSz: 1, suggestedMarginUsd: 20, leverageMax: 125,
    availableUsd: 900, feeTaker: 0.0005, ...extra
  }
}

function apiImpl(path: string, params?: any): Promise<any> {
  if (path === EP.strategyShadowOverview) return Promise.resolve(overviewPayload())
  if (path === EP.strategyShadowEquityCurve) {
    return Promise.resolve({
      items: [
        { tsMs: NOW - 60000, equityUsd: 1000, availableUsd: 1000 },
        { tsMs: NOW, equityUsd: 1010, availableUsd: 900 }
      ],
      initialCapitalUsd: 1000
    })
  }
  if (path === EP.strategyShadowPortfolio) {
    return Promise.resolve([{
      tsMs: NOW, equityUsd: 1010, availableUsd: 900, cashUsd: 900, marginUsedUsd: 100,
      unrealizedPnlUsd: 10, realizedPnlUsd: 25, feesUsd: 3, grossNotionalUsd: 500, positionCount: 1
    }])
  }
  if (path === EP.strategyShadowTrades) {
    if (params?.status === 'OPEN') return Promise.resolve({ items: [positionRow()], total: 1 })
    return Promise.resolve({ items: [tradeRow()], total: 60 })
  }
  if (path === EP.strategyShadowExecutions) return Promise.resolve({ items: [executionRow()], total: 60 })
  if (path === EP.strategyShadowCashLedger) {
    return Promise.resolve({
      items: [{ id: 1, tsMs: NOW, entryType: 'INITIAL', amountUsd: 1000, balanceAfterUsd: 1000, tradeId: null, orderId: null, note: '初始资金' }],
      total: 1
    })
  }
  if (path === EP.strategyShadowOpenPreflight) return Promise.resolve(preflightPayload())
  if (path === EP.accountOrders) {
    return Promise.resolve({
      state: 'history',
      items: [{ instId: 'BTC-USDT-SWAP', posSide: 'long', side: 'buy', sz: 2, avgPx: 80000, lever: 5 }]
    })
  }
  return Promise.resolve([])
}

describe('shadow/logic 纯函数', () => {
  it('中文标签覆盖动作、状态、来源与流水类型', () => {
    expect(actionLabel('COPY_OPEN')).toBe('复制开仓')
    expect(actionLabel('ADD')).toBe('加仓')
    expect(actionLabel('TP')).toBe('止盈')
    expect(actionLabel('LIQUIDATION')).toBe('强制平仓')
    expect(actionLabel('SOMETHING')).toBe('SOMETHING')
    expect(actionLabel(null)).toBe('-')
    expect(statusLabel('OPEN')).toBe('持仓中')
    expect(statusLabel('FILLED')).toBe('已成交')
    expect(entryTypeLabel('MARGIN_LOCK')).toBe('锁定保证金')
    expect(entryTypeLabel('REALIZED_PNL')).toBe('已实现盈亏')
    expect(ownerLabel('manual')).toBe('手动复制')
    expect(ownerLabel('strategy:42')).toBe('策略 #42')
    expect(ownerLabel(null)).toBe('手动复制')
  })

  it('sideCell 与 signedMoney 保留颜色语义和占位', () => {
    expect(sideCell('long')).toContain('val-pos')
    expect(sideCell('short')).toContain('val-neg')
    expect(sideCell(null)).toContain('-')
    expect(signedMoney(12.345)).toContain('+12.35')
    expect(signedMoney(12.345)).toContain('val-pos')
    expect(signedMoney(-12.345)).toContain('val-neg')
    expect(signedMoney(0)).toContain('>0<')
    expect(signedMoney(0)).not.toContain('val-pos')
    expect(signedMoney(null)).toContain('muted')
    expect(timeText(1700000000000)).toMatch(/^\d{4}-\d{2}-\d{2} /)
  })

  it('shadowOverviewCards 输出 6 张中文 KPI 并带资金口径提示', () => {
    const cards = shadowOverviewCards(overviewPayload())
    expect(cards.map(c => c.label)).toEqual(['账户权益', '可用资金', '浮动盈亏', '累计已实现', '费用合计', '名义敞口'])
    expect(cards[0].value).toBe('1,010 USD')
    expect(cards[0].hint).toContain('初始 1,000')
    expect(cards[0].hint).toContain('+34.8 USD')
    expect(cards[0].tone).toBe('good')
    expect(cards[1].value).toBe('900 USD')
    expect(cards[1].hint).toContain('已用保证金 100')
    expect(cards[1].hint).toContain('占用率 9.9%')
    expect(cards[2].value).toBe('+10 USD')
    expect(cards[2].tone).toBe('good')
    expect(cards[3].value).toBe('+25 USD')
    expect(cards[3].hint).toContain('已平仓 2 笔')
    expect(cards[4].value).toBe('3.5 USD')
    expect(cards[4].hint).toContain('手续费 3')
    expect(cards[4].hint).toContain('资金费 0.5')
    expect(cards[4].tone).toBe('warn')
    expect(cards[5].value).toBe('500 USD')
    expect(cards[5].hint).toContain('持仓 1 笔')
  })

  it('shadowOverviewCards 缺字段时给占位而不报错', () => {
    const cards = shadowOverviewCards({})
    expect(cards[0].value).toBe('—')
    expect(cards[1].value).toBe('—')
    expect(cards[2].value).toBe('-')
    expect(cards[3].value).toBe('-')
    expect(cards[4].value).toBe('0 USD')
    expect(cards[5].value).toBe('—')
  })

  it('buildEquityPath 生成折线、面积与坐标，空数据返回 null', () => {
    const c = buildEquityPath([
      { tsMs: 1, equityUsd: 100 },
      { tsMs: 2, equityUsd: 110 },
      { tsMs: 3, equityUsd: 105 }
    ], 680, 230, 100)
    expect(c).not.toBeNull()
    expect(c!.coords).toHaveLength(3)
    expect(c!.line.startsWith('M')).toBe(true)
    expect(c!.area.endsWith('Z')).toBe(true)
    expect(c!.extent.min).toBeLessThanOrEqual(100)
    expect(c!.extent.max).toBeGreaterThanOrEqual(110)
    expect(buildEquityPath([], 680, 230, 100)).toBeNull()
  })

  it('持仓列含平仓按钮与 14 列，执行列与旧订单列统一为 15 列', () => {
    const pos = shadowPositionCols()
    expect(pos).toHaveLength(14)
    expect(pos[2].render!({ side: 'short' })).toContain('val-neg')
    const html = pos[13].render!({ id: 9 })
    expect(html).toContain('data-shadow-close="9"')
    expect(html).toContain('平仓')
    const exec = shadowExecutionCols()
    expect(exec).toHaveLength(15)
    expect(exec[4].render!({ action: 'COPY_OPEN' })).toContain('复制开仓')
    expect(exec[12].render!({ realizedPnlUsd: 12.5 })).toContain('val-pos')
    expect(shadowOrderCols()).toHaveLength(15)
    expect(shadowTradeCols()).toHaveLength(16)
    expect(shadowCashCols()).toHaveLength(8)
  })

  it('体检列 6 列且中文徽标显示级别', () => {
    const cols = shadowHealthCols()
    expect(cols).toHaveLength(6)
    expect(cols[3].render!({})).toContain('>-<')
    expect(cols[1].render!({ level: 'warn' })).toContain('警告')
    expect(cols[1].render!({ level: 'fail' })).toContain('异常')
  })
})

describe('ShadowView 组件', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    vi.mocked(apiGet).mockImplementation(apiImpl as any)
    vi.mocked(apiPost).mockResolvedValue({ realizedPnlUsd: 12.5, unrealizedPnl: 12.5 } as never)
  })

  it('渲染中文 KPI、权益曲线、当前持仓、冷却提示与各标签页计数', async () => {
    const w = mount(ShadowView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(w.find('h2').text()).toBe('影子账本')
    expect(w.get('[data-role=engine-status]').text()).toBe('引擎正常')
    const text = w.text()
    for (const label of ['账户权益', '可用资金', '浮动盈亏', '累计已实现', '费用合计', '名义敞口']) {
      expect(text).toContain(label)
    }
    expect(text).toContain('1,010 USD')
    expect(text).toContain('占用率 9.9%')
    expect(text).toContain('BTC-USDT-SWAP')
    expect(text).toContain('策略 #42')
    expect(w.find('[data-role=equity-chart]').exists()).toBe(true)
    expect(w.get('[data-role=equity-chart]').findAll('circle.equity-point')).toHaveLength(2)
    expect(w.get('[data-role=equity-chart]').text()).toContain('初始资金 1,000')
    expect(w.get('[data-role=reentry-cooldowns]').text()).toContain('ETH-USDT-SWAP')
    expect(w.get('[data-tab=executions]').text()).toContain('60')
    expect(apiGet).toHaveBeenCalledWith(EP.strategyShadowEquityCurve, { range: '24h', maxPoints: 300 })
    expect(apiGet).toHaveBeenCalledWith(EP.strategyShadowTrades, { status: 'OPEN', limit: '10', offset: '0' })

    await w.get('[data-action=resume-reentry]').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.strategyShadowReentryResume + '?instId=ETH-USDT-SWAP', {})
    w.unmount()
  })

  it('筛选与翻页走服务端参数，各标签页独立加载', async () => {
    const w = mount(ShadowView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.get('[data-filter=pos-inst]').setValue('eth')
    await flushPromises()
    await w.get('[data-filter=pos-side]').setValue('short')
    await flushPromises()
    const posCalls = vi.mocked(apiGet).mock.calls
      .filter(([p]) => p === EP.strategyShadowTrades)
      .map(([, q]) => q)
    expect(posCalls).toContainEqual(expect.objectContaining({ status: 'OPEN', instId: 'eth', side: 'short', limit: '10', offset: '0' }))

    await w.get('[data-tab=trades]').trigger('click')
    await flushPromises()
    await w.get('[data-filter=trade-status]').setValue('CLOSED')
    await flushPromises()
    await w.get('[data-filter=trade-inst]').setValue('BTC')
    await flushPromises()
    const tradeCalls = vi.mocked(apiGet).mock.calls
      .filter(([p]) => p === EP.strategyShadowTrades)
      .map(([, q]) => q)
    expect(tradeCalls).toContainEqual(expect.objectContaining({ status: 'CLOSED', instId: 'BTC', limit: '20', offset: '0' }))
    expect(w.get('[data-panel=trades]').text()).toContain('共 60 笔')

    await w.get('[data-tab=executions]').trigger('click')
    await flushPromises()
    expect(w.get('[data-panel=executions]').text()).toContain('共 60 条')
    await w.get('[data-action=exec-next]').trigger('click')
    await flushPromises()
    expect(apiGet).toHaveBeenCalledWith(EP.strategyShadowExecutions, expect.objectContaining({ limit: '50', offset: '50' }))

    await w.get('[data-tab=cash]').trigger('click')
    await flushPromises()
    await w.get('[data-filter=cash-type]').setValue('FEE')
    await flushPromises()
    expect(apiGet).toHaveBeenCalledWith(EP.strategyShadowCashLedger, expect.objectContaining({ entryType: 'FEE', limit: '50', offset: '0' }))
    w.unmount()
  })

  it('切换权益曲线范围会重新请求分桶数据', async () => {
    const w = mount(ShadowView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(apiGet).toHaveBeenCalledWith(EP.strategyShadowEquityCurve, { range: '24h', maxPoints: 300 })
    await w.get('[data-range="7d"]').trigger('click')
    await flushPromises()
    expect(apiGet).toHaveBeenCalledWith(EP.strategyShadowEquityCurve, { range: '7d', maxPoints: 300 })
    expect(w.get('[data-range="7d"]').attributes('aria-pressed')).toBe('true')
    w.unmount()
  })

  it('概览加载失败显示错误与重试，重试成功后恢复 KPI', async () => {
    let calls = 0
    vi.mocked(apiGet).mockImplementation((async (path: string, params?: any) => {
      if (path === EP.strategyShadowOverview && ++calls === 1) throw new Error('概览中断')
      return apiImpl(path, params)
    }) as any)
    const w = mount(ShadowView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(w.get('[data-role=overview-error]').text()).toContain('概览中断')
    await w.get('[data-role=overview-error] button').trigger('click')
    await flushPromises()
    expect(w.find('[data-role=overview-error]').exists()).toBe(false)
    expect(w.text()).toContain('1,010 USD')
    w.unmount()
  })

  it('连续点击同一笔平仓只提交一次，并提示实际净盈亏', async () => {
    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(true)
    const w = mount(ShadowView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const btn = w.get('button[data-shadow-close="9"]')
    await Promise.all([btn.trigger('click'), btn.trigger('click')])
    await flushPromises()
    expect(apiPost).toHaveBeenCalledTimes(1)
    expect(apiPost).toHaveBeenCalledWith(EP.strategyShadowClose('9'), {})
    expect(toast).toHaveBeenCalledWith('已平仓，实际净盈亏 12.5 USD', 'ok')
    confirmSpy.mockRestore()
    w.unmount()
  })

  it('全部平仓与立即推进调用各自接口', async () => {
    const confirmSpy = vi.spyOn(window, 'confirm').mockReturnValue(true)
    vi.mocked(apiPost).mockResolvedValue({ closed: 1, skipped: 0 } as never)
    const w = mount(ShadowView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.get('[data-action=tick]').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.strategyShadowTick, {})
    await w.get('[data-action=close-all]').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.strategyShadowCloseAll, {})
    confirmSpy.mockRestore()
    w.unmount()
  })

  it('复制开仓弹窗：回填 preflight 并展示可用资金校验，提交带完整 body', async () => {
    const w = mount(ShadowView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.get('button[data-action="copy-open"]').trigger('click')
    await flushPromises()
    const dialog = w.find('[data-dialog="shadow-copy-open"]')
    expect(dialog.exists()).toBe(true)
    expect(dialog.text()).toContain('只写入影子账本')
    await w.find('select[data-field="recent"]').setValue('0')
    await flushPromises()
    expect((w.find('input[data-field="instId"]').element as HTMLInputElement).value).toBe('BTC-USDT-SWAP')
    expect((w.find('input[data-field="sz"]').element as HTMLInputElement).value).toBe('1')
    expect((w.find('input[data-field="px"]').element as HTMLInputElement).value).toBe('80000')
    expect(w.find('[data-role=available-cash]').text()).toContain('900 USD')
    expect(w.find('[data-role=cash-check]').attributes('data-insufficient')).toBe('false')
    await w.find('button[data-action="submit"]').trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.strategyShadowOpen, {
      instId: 'BTC-USDT-SWAP',
      side: 'long',
      sz: 1,
      px: 80000,
      leverage: 5,
      params: { takeProfitPct: 2, stopLossPct: 25, maxLayers: 5 }
    })
    expect(w.find('[data-dialog="shadow-copy-open"]').exists()).toBe(false)
    w.unmount()
  })

  it('可用资金不足时提示并禁用提交', async () => {
    vi.mocked(apiGet).mockImplementation((async (path: string, params?: any) => {
      if (path === EP.strategyShadowOpenPreflight) return preflightPayload({ availableUsd: 5 })
      return apiImpl(path, params)
    }) as any)
    const w = mount(ShadowView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.get('button[data-action="copy-open"]').trigger('click')
    await flushPromises()
    await w.find('select[data-field="recent"]').setValue('0')
    await flushPromises()
    expect(w.get('[data-role=available-cash]').text()).toContain('5 USD')
    expect(w.get('[data-role=insufficient-cash]').text()).toContain('可用资金不足')
    expect(w.get('[data-role=cash-check]').attributes('data-insufficient')).toBe('true')
    expect(w.get('button[data-action="submit"]').attributes('disabled')).toBeDefined()
    await w.get('button[data-action="submit"]').trigger('click')
    await flushPromises()
    expect(apiPost).not.toHaveBeenCalled()
    w.unmount()
  })

  it('复制开仓失败时展示错误文案且弹窗不关闭', async () => {
    vi.mocked(apiPost).mockRejectedValueOnce(new Error('sz must be > 0') as never)
    const w = mount(ShadowView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.get('button[data-action="copy-open"]').trigger('click')
    await flushPromises()
    await w.find('select[data-field="recent"]').setValue('0')
    await flushPromises()
    await w.get('button[data-action="submit"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-dialog="shadow-copy-open"]').exists()).toBe(true)
    expect(w.get('[data-role=open-error]').text()).toContain('sz must be > 0')
    w.unmount()
  })
})
