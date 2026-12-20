import { describe, expect, it, vi, beforeEach } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import HealthView from '../src/views/HealthView.vue'
import {
  HEALTH_RULES,
  healthChecksInfo,
  healthChecksCols,
  healthCheckedAt,
  healthListMeta,
  healthSummaryHtml,
  healthSummaryMeta,
  queryOfHash,
  summarizeHealth
} from '../src/views/health/logic'
import { apiGet, apiPost } from '../src/api/client'
import { EP } from '../src/api/endpoints'

vi.mock('../src/api/client', () => ({
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiRawGet: vi.fn()
}))

const toast = vi.fn()
vi.mock('../src/stores/ui', () => ({
  useUiStore: () => ({ toast, confirmDialog: vi.fn().mockResolvedValue(true) })
}))

const rows = [
  { id: 1, checkedAt: '2024-01-02T03:04:05Z', rule: 'SHADOW_SCHEDULER', level: 'WARN', scope: 'engine', message: 'w' },
  { id: 2, checkedAt: '2024-01-02T03:04:06Z', rule: 'MARKET_DATA_FRESH', level: 'OK', scope: 'market' },
  { id: 3, checkedAt: '2024-01-02T03:04:07Z', rule: 'BACKFILL_LOAD', level: 'FAIL', scope: 'backfill' },
  { id: 4, checkedAt: '2024-01-02T03:04:08Z', rule: 'CUSTOM_RULE', level: 'OTHER', scope: 'x' }
]

describe('health/logic 纯函数', () => {
  it('summarizeHealth 空数组返回 null', () => {
    expect(summarizeHealth([])).toBeNull()
    expect(summarizeHealth(null as never)).toBeNull()
  })

  it('summarizeHealth 统计各 level 并给出整体判定', () => {
    const s = summarizeHealth(rows)!
    expect(s).toMatchObject({ ok: 1, warn: 1, fail: 1, other: 1, total: 4, verdict: 'FAIL' })
    expect(s.latestMs).toBeGreaterThan(0)
  })

  it('summarizeHealth 无 FAIL 时按 WARN 判定，全 OK 则 OK', () => {
    expect(summarizeHealth([{ level: 'OK' }, { level: 'WARN' }])!.verdict).toBe('WARN')
    expect(summarizeHealth([{ level: 'OK' }])!.verdict).toBe('OK')
  })

  it('summarizeHealth 规则按出现顺序收集并补齐 9 类', () => {
    const s = summarizeHealth(rows)!
    expect(s.rules[0]).toBe('SHADOW_SCHEDULER')
    expect(s.rules[1]).toBe('MARKET_DATA_FRESH')
    expect(s.rules).toHaveLength(HEALTH_RULES.length + 1)
    expect(s.rules).toContain('UTILIZATION')
    expect(s.rules).toContain('CUSTOM_RULE')
  })

  it('healthSummaryHtml 输出三档徽章与判定文案', () => {
    const html = healthSummaryHtml(summarizeHealth(rows))
    expect(html).toContain('data-level="OK"')
    expect(html).toContain('data-level="WARN"')
    expect(html).toContain('data-level="FAIL"')
    expect(html).toContain('data-level="OTHER"')
    expect(html).toContain('共 4 条检查')
    expect(html).toContain('data-verdict="FAIL"')
    expect(html).toContain('有 FAIL 即 FAIL')
    expect(healthSummaryHtml(null)).toBe('')
  })

  it('汇总 meta 与最近体检文案', () => {
    expect(healthSummaryMeta(null)).toBe('暂无体检记录')
    expect(healthSummaryMeta(summarizeHealth(rows)!)).toContain('最近一轮 4 条')
    expect(healthCheckedAt(null)).toBe('最近体检 -')
    expect(healthCheckedAt(summarizeHealth(rows)!)).toMatch(/^最近体检 \d{4}-\d{2}-\d{2} /)
  })

  it('healthListMeta 带 level 过滤与每页条数', () => {
    expect(healthListMeta('')).toBe('全部 level · 每页 100 条')
    expect(healthListMeta('WARN')).toBe('level=WARN · 每页 100 条')
  })

  it('healthChecksInfo 走 pagerInfo', () => {
    expect(healthChecksInfo(0, 0)).toBe('暂无数据')
    expect(healthChecksInfo(0, 3)).toBe('第 1–3 条')
  })

  it('体检明细 7 列且 metric 可折叠', () => {
    const cols = healthChecksCols()
    expect(cols).toHaveLength(7)
    expect(cols[0].render!({ checkedAt: '2024-01-02T03:04:05Z' })).toMatch(/mono/)
    expect(cols[6].render!({ metric: '{"a":1}' })).toContain('metric-fold')
    expect(cols[6].render!({ metric: null })).toContain('muted')
  })
})

/* apiGet 的统一桩：各 tab 只拉自己的数据，这里按 path 分派。
 * accuracy 默认给空数组——v-show 隐藏的 tab 仍然渲染在 DOM 里，
 * 给它喂数据会让「原始明细」那条 .health-pill 计数断言莫名多出来。 */
function mockGet(accuracyRows: any[] = [], coinRows: any[] = [], botRows: any[] = []): void {
  vi.mocked(apiGet).mockImplementation((path: string) => {
    if (path === EP.strategyHealthRules) {
      return Promise.resolve([
        { id: 'POS_LIQ_PROXIMITY', objectKind: 'COIN', tag: 'MARGIN', title: '强平距离', description: 'd', defaultAction: 'BLOCK_NEW', blocking: true, immediate: false },
        { id: 'DCA_UNPROTECTED', objectKind: 'BOT', tag: 'MARGIN', title: '无止损保护', description: 'd', defaultAction: 'NOTIFY', blocking: true, immediate: true },
        { id: 'COIN_EXPOSURE', objectKind: 'PORTFOLIO', tag: 'CONCENTRATION', title: '单币敞口', description: 'd', defaultAction: 'NOTIFY', blocking: true, immediate: false },
        { id: 'MARKET_DATA_FRESH', objectKind: 'SYSTEM', tag: 'DATA', title: '行情新鲜度', description: 'd', defaultAction: 'NOTIFY', blocking: false, immediate: false }
      ] as never)
    }
    if (path === EP.strategyHealthCoins) return Promise.resolve(coinRows as never)
    if (path === EP.strategyHealthBots) return Promise.resolve(botRows as never)
    if (path === EP.strategyHealthSystem)
      return Promise.resolve({ lastRunAtMs: 0, portfolio: { rules: [] }, system: { rules: [] } } as never)
    if (path === EP.strategyHealthVerdicts) return Promise.resolve([] as never)
    if (path === EP.strategyHealthAccuracy) return Promise.resolve(accuracyRows as never)
    if (path === EP.strategyHealthLatest) return Promise.resolve(rows as never)
    if (path === EP.strategyHealthChecks) return Promise.resolve(rows as never)
    return Promise.resolve(null as never)
  })
}

describe('HealthView 组件', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    vi.clearAllMocks()
    mockGet()
    vi.mocked(apiPost).mockResolvedValue({
      coins: 3, bots: 1, rules: 26, critical: 0, warn: 1, watch: 2, unknown: 0, blocking: false, durationMs: 394,
      summary: '币 3 · 机器人 1 · 结论 26'
    } as never)
  })

  it('默认风险总览并行加载，延迟规则分析和原始明细', async () => {
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(w.get('.tab.is-active').text()).toBe('风险总览')
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthBots, undefined, expect.any(AbortSignal))
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthSystem, undefined, expect.any(AbortSignal))
    expect(apiGet).not.toHaveBeenCalledWith(EP.strategyHealthAccuracy, expect.anything(), expect.any(AbortSignal))
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthRules, undefined, expect.any(AbortSignal))
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthCoins, { scope: 'active' }, expect.any(AbortSignal))
    /* 默认 tab 不拉旧口径明细：一次拉全部会白打接口 */
    expect(apiGet).not.toHaveBeenCalledWith(EP.strategyHealthLatest, undefined, expect.any(AbortSignal))
    const text = w.text()
    expect(text).toContain('健康度')
    expect(text).toContain('按币')
    expect(text).toContain('按机器人')
    expect(text).toContain('还没')
    /* 规则口径表按 objectKind 分组渲染 */
    expect(text).toContain('POS_LIQ_PROXIMITY')
    expect(text).toContain('DCA_UNPROTECTED')
    /* 默认动作文案由 defaultAction 映射而来，不是前端写死的表 */
    expect(text).toContain('阻断新开仓')
    expect(text).toContain('只通知')
    w.unmount()
  })

  it('切到原始明细 tab 才拉旧口径数据，并能跑一轮 V3 体检', async () => {
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const checksTab = w.findAll('button.tab').find((b) => b.text().includes('原始明细'))
    expect(checksTab).toBeTruthy()
    await checksTab!.trigger('click')
    await flushPromises()
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthLatest, undefined, expect.any(AbortSignal))
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthChecks, { limit: 100, offset: 0 }, expect.any(AbortSignal))
    const text = w.text()
    expect(text).toContain('共 4 条检查')
    expect(text).toContain('SHADOW_SCHEDULER')
    expect(w.findAll('.health-pill')).toHaveLength(4)
    /* 主按钮是 V3 体检，走 /health/run */
    const runBtn = w.findAll('button').find((b) => b.text().includes('跑一轮体检'))
    expect(runBtn).toBeTruthy()
    await runBtn!.trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.strategyHealthRun)
    expect(toast).toHaveBeenCalledWith('体检完成：币 3 · 机器人 1 · 结论 26，耗时 394 ms', 'ok')
    w.unmount()
  })

  it('level 过滤与翻页参数', async () => {
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const checksTab = w.findAll('button.tab').find((b) => b.text().includes('原始明细'))
    await checksTab!.trigger('click')
    await flushPromises()
    await w.find('select#health-level').setValue('WARN')
    await flushPromises()
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthChecks, { limit: 100, offset: 0, level: 'WARN' }, expect.any(AbortSignal))
    const pagerInfo = w.find('.pager-info')
    expect(pagerInfo.exists()).toBe(true)
    expect(pagerInfo.text()).toBe('第 1–4 条')
    w.unmount()
  })

  it('区分原始最高未知、规则缺口和本地关闭记录，筛选与详情同源', async () => {
    const now = Date.now()
    const check = (rule: string, level: string, age = 0) => ({ rule, level, lastSeenAt: new Date(now - age).toISOString(), metric: { spreadBps: 12, warnBps: 10 } })
    const coins = Array.from({ length: 115 }, (_, i) => ({
      objectKind: 'COIN', objectId: 'C' + i, worstLevel: i < 62 ? 'UNKNOWN' : 'WARN', profile: {}, tags: [],
      rules: [check('POS_PRICE_STALE', i < 114 ? 'UNKNOWN' : 'OK'), check('SPREAD', i < 62 ? 'OK' : 'WARN')]
    }))
    const bots = Array.from({ length: 45 }, (_, i) => ({
      objectKind: 'BOT', objectId: 'B' + i, worstLevel: i < 17 ? 'OK' : 'WARN', tags: [],
      bot: { closedAt: i < 17 ? null : new Date(now).toISOString(), state: 'stopped', holdsPosition: true },
      rules: [check('STATE', i < 17 ? 'OK' : 'WARN')]
    }))
    mockGet([], [...coins, coins[0]], bots)
    const get = vi.mocked(apiGet).getMockImplementation()!
    vi.mocked(apiGet).mockImplementation((path, params) => path === EP.strategyHealthSystem
      ? Promise.resolve({ serverTimeMs: now, intervalMs: 60000, lastRunAtMs: now,
        portfolio: { objectKind: 'PORTFOLIO', objectId: 'ACCOUNT', worstLevel: 'OK', rules: [check('TOTAL', 'OK')] },
        system: { objectKind: 'SYSTEM', objectId: 'SYSTEM', worstLevel: 'CRITICAL', rules: [check('API', 'CRITICAL', 180001)] } } as never)
      : get(path, params))
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const dash = w.get('.health-overview')
    expect(dash.text()).toContain('原始最高未知 62')
    expect(dash.get('[data-scope=coins]').text()).toContain('53 / 115')
    expect(dash.get('[data-scope=bots]').text()).toContain('0 / 17')
    expect(dash.get('[data-scope=history]').text()).toContain('28')
    expect(dash.text()).toContain('过期严重')
    const reason = dash.get('[data-reason=POS_PRICE_STALE]')
    expect(reason.text()).toContain('114')
    await reason.trigger('click')
    expect(dash.get('.result-count').text()).toContain('114')
    await dash.get('.risk-row').trigger('click')
    expect(dash.get('dialog').text()).toContain('12 bp')
    expect(dash.get('dialog').text()).toContain('10 bp')
    w.unmount()
  })

  it('仅传 object 时落到币种明细', async () => {
    const prev = window.location.hash
    window.location.hash = '#/health?object=C2'
    mockGet([], ['C1', 'C2'].map(objectId => ({ objectId, objectKind: 'COIN', rules: [], tags: [] })))
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(w.get('.tab.is-active').text()).toBe('按币')
    expect((w.get('.health-detail select').element as HTMLSelectElement).value).toBe('C2')
    w.unmount()
    window.location.hash = prev
  })

  it('24 小时命中率区分旧接口和零样本，不使用旧分母', async () => {
    mockGet([
      { rule: 'A', hits: 2, misses: 1, validTotal: 3, validHitRate: 0.667, unknownCount: 1, notApplicableCount: 1, pendingCount: 1 },
      { rule: 'B', hits: 0, misses: 0, validTotal: 0, validHitRate: null, unknownCount: 1, notApplicableCount: 0, pendingCount: 1 },
      { rule: 'POS_LIQ_PROXIMITY', title: '强平距离', tag: 'MARGIN', hits: 8, total: 10, accuracy: 0.8 },
      { rule: 'DCA_SURVIVAL', title: '生存推演', tag: 'MARGIN', hits: 0, total: 0, accuracy: null }
    ])
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const tab = w.findAll('button.tab').find((b) => b.text().includes('规则分析'))
    expect(tab).toBeTruthy()
    await tab!.trigger('click')
    await flushPromises()
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthAccuracy, { days: 30 }, expect.any(AbortSignal))
    const text = w.text()
    expect(text).not.toContain('80%')
    expect(text).toContain('新口径不可用')
    expect(text).toContain('暂无有效样本')
    expect(text).toContain('66.7%')
    await w.get('#accuracy-days').setValue('7')
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthAccuracy, { days: 7 }, expect.any(AbortSignal))
    w.unmount()
  })

  it('单区超时保留上次结果，重试与刷新不重入，目录失败使用编号', async () => {
    vi.useFakeTimers({ toFake: ['setTimeout', 'clearTimeout'] })
    const get = vi.mocked(apiGet).getMockImplementation()!
    let calls = 0
    vi.mocked(apiGet).mockImplementation(async (path, params) => {
      if (path === EP.strategyHealthRules) throw Error('目录失败')
      if (path !== EP.strategyHealthCoins) return get(path, params)
      if (++calls === 2) return new Promise<never>(() => {})
      return [{ objectId: 'BTC', objectKind: 'COIN', tags: [], rules: [], profile: {} }] as never
    })
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    try {
      await flushPromises()
      await w.get('.page-actions input').setValue(false)
      await w.get('.page-actions button').trigger('click')
      await w.get('.tab.is-active').trigger('click')
      expect(calls).toBe(2)
      await vi.advanceTimersByTimeAsync(16000)
      await flushPromises()
      expect(w.get('[data-error=coins]').text()).toContain('上次成功')
      expect(w.get('[data-error=coins]').text()).toContain('超时')
      expect(w.get('.health-overview').text()).toContain('BTC')
      await w.get('[data-error=coins] button').trigger('click')
      await flushPromises()
      expect(w.find('[data-error=coins]').exists()).toBe(false)
      expect(calls).toBe(3)
    } finally { w.unmount(); vi.useRealTimers() }
  })

  it('快速切换统计窗口，迟到的 30 天请求不覆盖 7 天结果', async () => {
    const get = vi.mocked(apiGet).getMockImplementation()!
    let reply!: (rows: any) => void
    vi.mocked(apiGet).mockImplementation((path, params) => {
      if (path !== EP.strategyHealthAccuracy) return get(path, params)
      if (params?.days === 30) return new Promise(resolve => { reply = resolve })
      return Promise.resolve([{ rule: 'NEW_WEEK' }] as never)
    })
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.findAll('button.tab').find(b => b.text().includes('规则分析'))!.trigger('click')
    await w.get('#accuracy-days').setValue('7')
    reply([{ rule: 'OLD_MONTH' }])
    await flushPromises()
    expect(w.text()).toContain('NEW_WEEK')
    expect(w.text()).not.toContain('OLD_MONTH')
    w.unmount()
  })

  it('系统详情列出全部实际对象，目录失败仍可筛查，首次失败不报零风险', async () => {
    const get = vi.mocked(apiGet).getMockImplementation()!
    vi.mocked(apiGet).mockImplementation(async (path, params) => {
      if (path === EP.strategyHealthCoins || path === EP.strategyHealthRules) throw Error('请求失败')
      if (path === EP.strategyHealthSystem) return { objects: [{ objectKind: 'SYSTEM', objectId: 'MARKET',
        worstLevel: 'WARN', tags: [], rules: [{ rule: 'MARKET_FRESH', level: 'WARN' }] }] } as never
      return get(path, params)
    })
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    expect(w.get('[data-scope=coins]').text()).toContain('不可用')
    expect(w.get('.risk-row').text()).toContain('MARKET_FRESH')
    await w.findAll('button.tab').find(b => b.text().includes('组合与系统'))!.trigger('click')
    await flushPromises()
    expect(w.get('.system-detail').text()).toContain('MARKET_FRESH')
    w.unmount()
  })

  it('停止轮询时按服务端时钟继续老化，过期告警退出当前风险且保留时间', async () => {
    vi.useFakeTimers({ toFake: ['Date', 'setInterval', 'clearInterval'] })
    const now = Date.now() - 3600000
    mockGet([], [{ objectId: 'SOL', objectKind: 'COIN', profile: {}, worstLevel: 'WARN', tags: [],
      rules: [{ rule: 'SPREAD', level: 'WARN', lastSeenAt: new Date(now).toISOString() }] }])
    const get = vi.mocked(apiGet).getMockImplementation()!
    vi.mocked(apiGet).mockImplementation((path, params) => path === EP.strategyHealthSystem
      ? Promise.resolve({ serverTimeMs: now, lastRunAtMs: now, intervalMs: 1000 } as never) : get(path, params))
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    try {
      await flushPromises()
      await w.get('.page-actions input').setValue(false)
      expect(w.get('[data-scope=coins]').text()).toContain('1 / 1')
      await vi.advanceTimersByTimeAsync(6000)
      expect(w.get('[data-scope=coins]').text()).toContain('0 / 1')
      expect(w.get('.overdue').text()).toContain('过期警告')
      expect(w.get('.page-actions').text()).toContain('过期')
    } finally { w.unmount(); vi.useRealTimers() }
  })

  it('服务端省略空命中率字段时仍以有效样本数零为准', async () => {
    mockGet([{ rule: 'NO_VALID', hits: 0, validTotal: 0, misses: 0, unknownCount: 1, pendingCount: 1, notApplicableCount: 1 }])
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    await w.findAll('button.tab').find(b => b.text().includes('规则分析'))!.trigger('click')
    await flushPromises()
    expect(w.text()).toContain('暂无有效样本')
    w.unmount()
  })

  it('按币详情能静音 24 小时', async () => {
    mockGet([], [
      {
        objectKind: 'COIN',
        objectId: 'BTC-USDT-SWAP',
        worstLevel: 'WATCH',
        tags: ['MARGIN'],
        rules: [],
        profile: { sigma1hPct: 0.45, thresholdSource: 'SELF' },
        lastCheckedAt: '2024-01-02T03:04:05Z'
      }
    ])
    vi.mocked(apiPost).mockResolvedValue({ pinned: 7 } as never)
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    const mute = w.findAll('button').find((b) => b.text().includes('静音 24h'))
    expect(mute).toBeTruthy()
    await mute!.trigger('click')
    await flushPromises()
    expect(apiPost).toHaveBeenCalledWith(EP.strategyHealthPin, null, {
      objectKind: 'COIN',
      objectId: 'BTC-USDT-SWAP',
      hours: 24,
      by: 'ui'
    })
    expect(toast).toHaveBeenCalledWith('已静音 24 小时（命中 7 条规则）', 'ok')
    w.unmount()
  })

  it('深链参数从 hash 里解析：运行中的健康度徽标跳过来要能落到对应对象', () => {
    expect(queryOfHash('#/health?tab=bots&object=412')).toEqual({ tab: 'bots', object: '412' })
    expect(queryOfHash('#/health')).toEqual({})
    expect(queryOfHash('')).toEqual({})
    expect(queryOfHash('#/health?tab=coins&object=BTC-USDT-SWAP&x=1')).toEqual({
      tab: 'coins',
      object: 'BTC-USDT-SWAP',
      x: '1'
    })
  })

  it('深链落到按机器人 tab 并选中该对象', async () => {
    const origin = window.location.hash
    window.location.hash = '#/health?tab=bots&object=B2'
    mockGet([], [], [
      { objectKind: 'BOT', objectId: 'B1', worstLevel: 'OK', tags: [], rules: [] },
      { objectKind: 'BOT', objectId: 'B2', worstLevel: 'WATCH', tags: [], rules: [] }
    ])
    const w = mount(HealthView, { global: { plugins: [createPinia()] } })
    await flushPromises()
    /* tab 已经切到「按机器人」：只拉机器人视图，不拉币视图 */
    expect(apiGet).toHaveBeenCalledWith(EP.strategyHealthBots, undefined, expect.any(AbortSignal))
    expect(apiGet).not.toHaveBeenCalledWith(EP.strategyHealthCoins, undefined, expect.any(AbortSignal))
    /* 详情头里的下拉已经选中 B2（v-model=v1 默认选第一项，没生效就会是 B1） */
    const botCard = w.findAll('.card').find((c) => c.text().includes('按机器人'))
    expect(botCard).toBeTruthy()
    const select = botCard!.find('select').element as HTMLSelectElement
    expect(select.value).toBe('B2')
    w.unmount()
    window.location.hash = origin
  })
})
