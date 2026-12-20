import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises, mount } from '@vue/test-utils'
import { createPinia, setActivePinia } from 'pinia'
import {
  AP_DEFAULTS,
  AP_INTERVALS,
  apBuildPayload,
  apOrderDesc,
  apClockValid,
  apDetailLines,
  apErrText,
  apEstimateLabel,
  apEstimateSeconds,
  apFmtLocal,
  apIntervalLabel,
  apNextRunLabel,
  apNormalizeConfig,
  apOrderFlags,
  apOrderLabel,
  apOrderTypeOf,
  AP_PRESET_KEYS,
  AP_PRESETS,
  apFourRanges,
  apMergeRanges,
  apPresetLabel,
  apPresetOf,
  apRangePresetText,
  apRangesCombos,
  apValidateRanges,
  apRealGate,
  apRunStatusClass,
  apRunStatusLabel,
  apSummary,
  apValidate
} from '../src/views/strategy-backtest/autopilotLogic'
import { ApiError, apiGet, apiPost } from '../src/api/client'
import { EP } from '../src/api/endpoints'

vi.mock('../src/api/client', () => ({
  ApiError: class ApiError extends Error {
    status: number
    code: string | number
    constructor(message: string, status?: number, code?: string | number) {
      super(message)
      this.status = status || 0
      this.code = code || 0
    }
  },
  apiGet: vi.fn(),
  apiPost: vi.fn(),
  apiRawGet: vi.fn()
}))

const toast = vi.fn()
vi.mock('../src/stores/ui', () => ({
  useUiStore: () => ({ toast, confirmDialog: vi.fn() })
}))

const config = {
  enabled: true,
  intervalDays: 2,
  runAt: '09:30',
  bar: '1m',
  coinLimit: 12,
  combos: 400,
  autoPromote: true,
  autoShadow: true,
  autoReal: false,
  orderType: 'SHADOW',
  maxRealOrders: 3,
  updatedBy: 'web',
  updatedAt: '2026-11-18T01:30:00Z'
}

const statusPayload = {
  config: config,
  schedule: { dueAt: '2026-11-20T09:30+08:00', dueAtMs: Date.UTC(2026, 10, 20, 1, 30), isDue: false, zone: 'Asia/Shanghai' },
  lastRun: {
    id: 7,
    trigger: 'SCHEDULE',
    status: 'DONE',
    backtestRunId: 877,
    strategyId: 12,
    shadowOpened: 3,
    realOpened: 0,
    detail: JSON.stringify({
      candidateResultId: 55,
      verdicts: { CANDIDATE: 4, REJECTED: 396 },
      strategyName: 'auto-20261118-run877',
      shadowTick: { opened: 3, layered: 0, closed: 1, strategies: 1 },
      realSkip: '交易模式不是 REAL：SHADOW'
    }),
    note: '候选 55，策略 12',
    error: null,
    startedAt: '2026-11-18T01:30:00Z',
    finishedAt: '2026-11-18T01:41:00Z'
  },
  running: false,
  backtestRunning: false,
  trading: {
    mode: 'SHADOW',
    liveAllowed: false,
    tradingEnabled: true,
    realReady: false,
    dailyCapUsd: 500,
    dailyUsedUsd: 12.5,
    blockers: ['mode is SHADOW']
  },
  limits: { coinLimitMax: 50, combosMax: 20000 }
}

beforeEach(() => {
  setActivePinia(createPinia())
  toast.mockClear()
  vi.mocked(apiGet).mockReset()
  vi.mocked(apiPost).mockReset()
})

describe('autopilotLogic 默认值与时制校验', () => {
  it('默认关闭、每天 09:30、1m、12 币、400 组', () => {
    expect(AP_DEFAULTS.enabled).toBe(false)
    expect(AP_DEFAULTS.intervalDays).toBe(1)
    expect(AP_DEFAULTS.runAt).toBe('09:30')
    expect(AP_DEFAULTS.bar).toBe('1m')
    expect(AP_DEFAULTS.coinLimit).toBe(12)
    expect(AP_DEFAULTS.combos).toBe(400)
    expect(AP_DEFAULTS.autoShadow).toBe(true)
    expect(AP_DEFAULTS.autoReal).toBe(false)
    // 默认参数范围预设与后端 Config.defaults() 对齐
    expect(AP_DEFAULTS.preset).toBe('default')
  })

  it('参数范围预设与后端 presetKeys 同序同名：default 打头、all 收尾', () => {
    expect(AP_PRESET_KEYS).toEqual(['default', 'conservative', 'balanced', 'aggressive', 'okx_dca', 'all'])
    expect(AP_PRESETS.map((p) => p.key)).toEqual(AP_PRESET_KEYS)
    expect(apPresetLabel('okx_dca')).toBe('OKX合约马丁')
    expect(apPresetLabel('all')).toContain('遍历')
  })

  it('apPresetOf 归一化：大小写/空白容忍，未知值回落 default', () => {
    expect(apPresetOf('okx_dca')).toBe('okx_dca')
    expect(apPresetOf(' OKX_DCA ')).toBe('okx_dca')
    expect(apPresetOf('conservative')).toBe('conservative')
    expect(apPresetOf('all')).toBe('all')
    expect(apPresetOf('nope')).toBe('default')
    expect(apPresetOf('')).toBe('default')
    expect(apPresetOf(null)).toBe('default')
    expect(apPresetOf(123)).toBe('default')
  })

  it('apClockValid 只认严格 24 小时制', () => {
    expect(apClockValid('00:00')).toBe(true)
    expect(apClockValid('09:30')).toBe(true)
    expect(apClockValid('23:59')).toBe(true)
    expect(apClockValid('24:00')).toBe(false)
    expect(apClockValid('9:30')).toBe(false)
    expect(apClockValid('23:60')).toBe(false)
    expect(apClockValid('')).toBe(false)
  })

  it('apIntervalLabel 每天 / 每 N 天', () => {
    expect(apIntervalLabel(1)).toBe('每天')
    expect(apIntervalLabel(3)).toBe('每 3 天')
    expect(AP_INTERVALS).toEqual([1, 2, 3, 7])
  })
})

describe('autopilotLogic 配置收敛与校验', () => {
  it('apNormalizeConfig 缺字段时回退默认值', () => {
    const cfg = apNormalizeConfig({ enabled: true })
    expect(cfg.enabled).toBe(true)
    expect(cfg.intervalDays).toBe(AP_DEFAULTS.intervalDays)
    expect(cfg.runAt).toBe(AP_DEFAULTS.runAt)
    expect(cfg.autoReal).toBe(false)
    expect(cfg.preset).toBe('default')
    expect(apNormalizeConfig(null).enabled).toBe(false)
    // 后端返回的 preset 会被收敛；脏值回落 default
    expect(apNormalizeConfig({ preset: 'okx_dca' }).preset).toBe('okx_dca')
    expect(apNormalizeConfig({ preset: 'bogus' }).preset).toBe('default')
  })

  it('apValidate 与后端边界一致', () => {
    const base = { ...AP_DEFAULTS }
    expect(apValidate(base)).toBe('')
    expect(apValidate({ ...base, intervalDays: 0 })).toContain('interval_days')
    expect(apValidate({ ...base, intervalDays: 31 })).toContain('interval_days')
    expect(apValidate({ ...base, runAt: '9:30' })).toContain('run_at')
    expect(apValidate({ ...base, bar: '7m' })).toContain('bar')
    // 护栏放宽：全市场币数 / 大网格 / 大批真实单都合法，只有越过硬护栏才报错
    expect(apValidate({ ...base, coinLimit: 543, combos: 20000, maxRealOrders: 50 })).toBe('')
    expect(apValidate({ ...base, coinLimit: 601 })).toContain('coinLimit')
    expect(apValidate({ ...base, combos: 100001 })).toContain('combos')
    expect(apValidate({ ...base, maxRealOrders: 501 })).toContain('maxRealOrders')
    expect(apValidate({ ...base, autoPromote: false, orderType: 'REAL' })).toContain('autoPromote')
    // 仅回测不受 autoPromote 约束
    expect(apValidate({ ...base, autoPromote: false, orderType: 'NONE' })).toBe('')
  })

  it('apBuildPayload 成功时给全后端字段、失败时带错误', () => {
    const ok = apBuildPayload({ ...AP_DEFAULTS, enabled: true, intervalDays: 7, runAt: ' 07:05 ' }, '')
    expect(ok.ok).toBe(true)
    if (ok.ok) {
      expect(ok.payload).toEqual({
        enabled: true,
        intervalDays: 7,
        runAt: '07:05',
        bar: '1m',
        coinLimit: 12,
        combos: 400,
        autoPromote: true,
        autoShadow: true,
        autoReal: false,
        orderType: 'SHADOW',
        maxRealOrders: 3,
        preset: 'default',
        actor: 'web',
        paramRanges: null
      })
    }
    const bad = apBuildPayload({ ...AP_DEFAULTS, combos: 0 }, 'tester')
    expect(bad.ok).toBe(false)
    if (!bad.ok) expect(bad.error).toContain('combos')
  })
})

describe('四维参数范围与组合数', () => {
  it('apRangesCombos 与后端 ParamRanges.combos() 同口径（默认网格 5040 组）', () => {
    const ranges = {
      leverage: { min: 1, max: 3, step: 1 },
      maxLayers: { min: 2, max: 3, step: 1 },
      layerStepPct: { min: 3, max: 8, step: 1 },
      layerScale: { min: 1, max: 1.5, step: 0.5 },
      takeProfitPct: { min: 2, max: 6, step: 1 },
      stopLossPct: { min: 8, max: 20, step: 2 },
      sides: null
    }
    // 3 × 2 × 6 × 2 × 5 × 7 × 2
    expect(apRangesCombos(ranges)).toBe(5040)
    // 改杠杆上限 1..5 → 5 × 2 × 6 × 2 × 5 × 7 × 2
    expect(apRangesCombos({ ...ranges, leverage: { min: 1, max: 5, step: 1 } })).toBe(8400)
  })

  it('范围不完整时组合数归零并给出校验错误', () => {
    const incomplete = { leverage: { min: 1, max: null, step: 1 }, maxLayers: { min: 2, max: 3, step: 1 }, layerStepPct: { min: 3, max: 8, step: 1 }, layerScale: { min: 1, max: 1.5, step: 0.5 } }
    expect(apRangesCombos(incomplete)).toBe(0)
    expect(apValidateRanges(incomplete)).toContain('杠杆')
    expect(apValidateRanges({ leverage: { min: 1, max: 5, step: 1 }, maxLayers: { min: 2, max: 6, step: 1 }, layerStepPct: { min: 1, max: 3, step: 0.5 }, layerScale: { min: 1, max: 1.5, step: 0.5 } })).toBe('')
    expect(apValidateRanges({ leverage: { min: 1, max: 5, step: 0.5 } })).toContain('步长')
    expect(apValidateRanges({ leverage: { min: 126, max: 130, step: 1 } })).toContain('125')
    expect(apValidateRanges({ leverage: { min: 9, max: 3, step: 1 } })).toContain('min')
  })

  it('apFourRanges 只取四维，apMergeRanges 保留预设止盈止损方向', () => {
    const base = { leverage: { min: 1, max: 3, step: 1 }, maxLayers: { min: 2, max: 3, step: 1 }, layerStepPct: { min: 3, max: 8, step: 1 }, layerScale: { min: 1, max: 1.5, step: 0.5 }, takeProfitPct: { min: 2, max: 6, step: 1 }, stopLossPct: { min: 8, max: 20, step: 2 }, sides: ['long'] }
    const custom = { leverage: { min: 1, max: 5, step: 1 }, maxLayers: { min: 2, max: 6, step: 1 }, layerStepPct: { min: 1, max: 3, step: 0.5 }, layerScale: { min: 1, max: 1.2, step: 0.1 } }
    expect(Object.keys(apFourRanges(custom)).sort()).toEqual(['layerScale', 'layerStepPct', 'leverage', 'maxLayers'])
    const merged = apMergeRanges(custom, base)
    expect(merged.leverage).toEqual(custom.leverage)
    expect(merged.takeProfitPct).toEqual(base.takeProfitPct)
    expect(merged.sides).toEqual(['long'])
    expect(apRangesCombos(merged)).toBe(5 * 5 * 5 * 3 * 5 * 7 * 1)
  })

  it('apRangePresetText 输出当前预设四维预置值', () => {
    const preset = { leverage: { min: 3, max: 10, step: 1 }, maxLayers: { min: 2, max: 9, step: 1 }, layerStepPct: { min: 1, max: 5, step: 1 }, layerScale: { min: 1, max: 1.5, step: 0.5 } }
    expect(apRangePresetText(preset)).toBe('杠杆 3 / 10 / 1 · 最大层数 2 / 9 / 1 · 层间距 1 / 5 / 1 · 金额倍率 1 / 1.5 / 0.5')
    expect(apRangePresetText({ ...preset, leverage: { min: 1, max: null, step: 1 } })).toContain('杠杆 未设置')
    expect(apRangePresetText(null)).toBe('')
  })

  it('apNormalizeConfig 保留 paramRanges，缺失回落 null', () => {
    const saved = apNormalizeConfig({ ...config, paramRanges: { leverage: { min: 1, max: 5, step: 1 }, maxLayers: { min: 2, max: 6, step: 1 }, layerStepPct: { min: 1, max: 3, step: 0.5 }, layerScale: { min: 1, max: 1.2, step: 0.1 } } })
    expect(saved.paramRanges?.leverage).toEqual({ min: 1, max: 5, step: 1 })
    expect(apNormalizeConfig(config).paramRanges).toBeNull()
  })
})

describe('autopilotLogic 真实单门禁', () => {
  it('trading.enabled 关掉时不允许', () => {
    const gate = apRealGate({ mode: 'REAL', liveAllowed: true, tradingEnabled: false })
    expect(gate.allowed).toBe(false)
    expect(gate.reason).toContain('trading.enabled')
  })

  it('非 REAL 模式不允许，并带上当前模式', () => {
    const gate = apRealGate({ mode: 'SHADOW', liveAllowed: true, tradingEnabled: true })
    expect(gate.allowed).toBe(false)
    expect(gate.reason).toContain('SHADOW')
  })

  it('门禁未放行时列出 blockers', () => {
    const gate = apRealGate({ mode: 'REAL', liveAllowed: false, tradingEnabled: true, blockers: ['api error rate 30%'] })
    expect(gate.allowed).toBe(false)
    expect(gate.reason).toContain('api error rate 30%')
  })

  it('三者齐备才放行', () => {
    expect(apRealGate({ mode: 'REAL', liveAllowed: true, tradingEnabled: true })).toEqual({ allowed: true, reason: '' })
  })
})

describe('autopilotLogic 文案与时间', () => {
  it('apRunStatusLabel / Class 覆盖四种终态', () => {
    expect(apRunStatusLabel('RUNNING')).toBe('运行中')
    expect(apRunStatusLabel('DONE')).toBe('已完成')
    expect(apRunStatusLabel('FAILED')).toBe('失败')
    expect(apRunStatusLabel('SKIPPED')).toBe('已跳过')
    expect(apRunStatusLabel('WAT')).toBe('WAT')
    expect(apRunStatusClass('DONE')).toBe('ok')
    expect(apRunStatusClass('FAILED')).toBe('err')
    expect(apRunStatusClass('RUNNING')).toBe('warn')
    expect(apRunStatusClass('SKIPPED')).toBe('muted')
  })

  it('apFmtLocal 固定 +08:00，不随浏览器时区漂移', () => {
    expect(apFmtLocal(Date.UTC(2026, 10, 18, 1, 30))).toBe('2026-11-18 09:30')
    expect(apFmtLocal(Date.UTC(2026, 10, 18, 16, 0))).toBe('2026-11-19 00:00')
  })

  it('apNextRunLabel：未启用 / 已到期 / 下次时刻', () => {
    const base = { ...statusPayload, config: { ...config } }
    expect(apNextRunLabel(null, 0)).toBe('未启用')
    expect(apNextRunLabel({ ...base, config: { ...config, enabled: false } } as any, 0)).toBe('未启用')
    const dueMs = Date.UTC(2026, 10, 20, 1, 30)
    const before = apNextRunLabel(base as any, dueMs - 60_000)
    expect(before).toBe('下次 2026-11-20 09:30')
    const after = apNextRunLabel(base as any, dueMs)
    expect(after).toContain('已到期')
  })

  it('apSummary 汇总状态/回测/策略/开仓数', () => {
    expect(apSummary(null)).toBe('还没有运行记录')
    expect(apSummary(statusPayload.lastRun as any)).toBe('已完成 · 回测 #877 · 策略 #12 · 影子 3 · 真实 0')
  })

  it('apDetailLines 把 detail JSON 摊成可读行', () => {
    const lines = apDetailLines(statusPayload.lastRun as any)
    expect(lines).toContain('候选结果 #55')
    expect(lines.some((l) => l.includes('CANDIDATE 4'))).toBe(true)
    expect(lines.some((l) => l.includes('提升为策略'))).toBe(true)
    expect(lines.some((l) => l.includes('影子 tick'))).toBe(true)
    expect(lines.some((l) => l.includes('真实单跳过'))).toBe(true)
    expect(apDetailLines(null)).toEqual([])
    expect(apDetailLines({ ...(statusPayload.lastRun as any), detail: 'not-json' })).toEqual([])
  })

  it('apErrText 优先取 ApiError.message', () => {
    expect(apErrText(new ApiError('boom', 400, 'BAD'))).toBe('boom')
    expect(apErrText(new Error('plain'))).toBe('plain')
    expect(apErrText('text')).toBe('text')
  })
})

describe('BtAutopilotCard 交互', () => {
  it('挂载后加载配置与记录，勾选后保存发出完整 payload', async () => {
    vi.mocked(apiGet).mockImplementation(async (path: string) => {
      if (path === EP.strategyAutopilotRuns) return { items: [statusPayload.lastRun] }
      return statusPayload as any
    })
    vi.mocked(apiPost).mockImplementation(async (path: string) => {
      if (path === EP.strategyAutopilotConfig) return statusPayload as any
      return { autopilotRunId: 9 }
    })

    // 组件内部用 Date.now() 判断排期是否已到期；钉住时钟，否则 fixture 的固定日期过期后用例必然变红。
    const nowSpy = vi.spyOn(Date, 'now').mockReturnValue(Date.UTC(2026, 10, 20, 1, 30) - 60_000)
    const BtAutopilotCard = (await import('../src/views/strategy-backtest/BtAutopilotCard.vue')).default
    const wrapper = mount(BtAutopilotCard, { global: { plugins: [createPinia()] } })
    await flushPromises()

    expect(apiGet).toHaveBeenCalledWith(EP.strategyAutopilot)
    expect((wrapper.find('#ap-interval').element as HTMLSelectElement).value).toBe('2')
    expect((wrapper.find('#ap-run-at').element as HTMLInputElement).value).toBe('09:30')
    expect(wrapper.text()).toContain('已完成')
    expect(wrapper.text()).toContain('下次 2026-11-20 09:30')

    // 开单类型下拉：默认 SHADOW，切到真实会给出不可用原因
    const orderSelect = wrapper.find('#ap-order-type')
    expect(orderSelect.exists()).toBe(true)
    expect((orderSelect.element as HTMLSelectElement).value).toBe('SHADOW')
    await orderSelect.setValue('REAL')
    expect(wrapper.text()).toContain('需切到 REAL')
    await orderSelect.setValue('SHADOW')

    await wrapper.find('#ap-coins').setValue(20)
    await wrapper.findAll('button')[0]!.trigger('click')
    await flushPromises()

    expect(apiPost).toHaveBeenCalledWith(EP.strategyAutopilotConfig, expect.objectContaining({
      enabled: true,
      intervalDays: 2,
      runAt: '09:30',
      coinLimit: 20,
      autoReal: false,
      actor: 'web'
    }))
    expect(toast).toHaveBeenCalledWith('自动寻优配置已保存', 'ok')
    nowSpy.mockRestore()
    wrapper.unmount()
  })
})

describe('开单类型 NONE / SHADOW / REAL / BOTH', () => {
  it('apOrderTypeOf 与 apOrderFlags 互逆，未知值回退到影子', () => {
    for (const type of ['NONE', 'SHADOW', 'REAL', 'BOTH'] as const) {
      const flags = apOrderFlags(type)
      expect(apOrderTypeOf(flags.autoShadow, flags.autoReal)).toBe(type)
    }
    expect(apOrderFlags('???')).toEqual({ autoShadow: true, autoReal: false })
    expect(apOrderLabel('BOTH')).toContain('影子')
    expect(apOrderLabel('REAL')).toContain('真实')
  })

  it('payload 以 orderType 为准，覆盖同时提交的两个开关', () => {
    const built = apBuildPayload({ ...AP_DEFAULTS, orderType: 'BOTH', autoShadow: false, autoReal: false }, 'tester')
    expect(built.ok).toBe(true)
    if (built.ok) {
      expect(built.payload.orderType).toBe('BOTH')
      expect(built.payload.autoShadow).toBe(true)
      expect(built.payload.autoReal).toBe(true)
    }
  })

  it('真实单文案点明合约马丁机器人（contract_dca）口径，双轨名义差异属预期', () => {
    expect(apOrderDesc('REAL')).toContain('合约马丁机器人')
    expect(apOrderDesc('REAL')).toContain('contract_dca')
    expect(apOrderDesc('BOTH')).toContain('名义')
    // 过期口径已清除：不再是「探针单」
    expect(apOrderDesc('REAL')).not.toContain('探针')
    expect(apOrderDesc('BOTH')).not.toContain('探针')
  })

  it('preset 随 payload 下发，未知值归一为 default', () => {
    const dca = apBuildPayload({ ...AP_DEFAULTS, preset: 'okx_dca' }, 'tester')
    expect(dca.ok).toBe(true)
    if (dca.ok) expect(dca.payload.preset).toBe('okx_dca')
    const dirty = apBuildPayload({ ...AP_DEFAULTS, preset: 'bogus' as never }, 'tester')
    expect(dirty.ok).toBe(true)
    if (dirty.ok) expect(dirty.payload.preset).toBe('default')
  })

  it('选真实单但门禁未放行时保存前就报错', () => {
    const blocked = apBuildPayload({ ...AP_DEFAULTS, orderType: 'REAL' }, 'tester',
      { mode: 'SHADOW', tradingEnabled: true })
    expect(blocked.ok).toBe(false)
    if (!blocked.ok) expect(blocked.error).toContain('REAL')
  })
})

describe('BtAutopilotCard 开单类型下拉 → payload', () => {
  it('切到「仅回测」后保存，两个开关都落成 false', async () => {
    vi.mocked(apiGet).mockImplementation(async (path: string) => {
      if (path === EP.strategyAutopilotRuns) return { items: [statusPayload.lastRun] }
      return statusPayload as any
    })
    vi.mocked(apiPost).mockImplementation(async (path: string) => {
      if (path === EP.strategyAutopilotConfig) return statusPayload as any
      return { autopilotRunId: 9 }
    })

    const BtAutopilotCard = (await import('../src/views/strategy-backtest/BtAutopilotCard.vue')).default
    const wrapper = mount(BtAutopilotCard, { global: { plugins: [createPinia()] } })
    await flushPromises()

    await wrapper.find('#ap-order-type').setValue('NONE')
    await wrapper.findAll('button')[0]!.trigger('click')
    await flushPromises()

    expect(apiPost).toHaveBeenCalledWith(EP.strategyAutopilotConfig, expect.objectContaining({
      orderType: 'NONE',
      autoShadow: false,
      autoReal: false
    }))
    wrapper.unmount()
  })

  it('参数范围预设下拉会随保存下发（okx_dca / all）', async () => {
    vi.mocked(apiGet).mockImplementation(async (path: string) => {
      if (path === EP.strategyAutopilotRuns) return { items: [statusPayload.lastRun] }
      return statusPayload as any
    })
    vi.mocked(apiPost).mockImplementation(async (path: string) => {
      if (path === EP.strategyAutopilotConfig) return statusPayload as any
      return { autopilotRunId: 9 }
    })

    const BtAutopilotCard = (await import('../src/views/strategy-backtest/BtAutopilotCard.vue')).default
    const wrapper = mount(BtAutopilotCard, { global: { plugins: [createPinia()] } })
    await flushPromises()

    const select = wrapper.find('#ap-preset')
    expect(select.exists()).toBe(true)
    // 下拉项与 AP_PRESETS 同源（含 all = 逐一遍历）
    expect(wrapper.findAll('#ap-preset option').map((o) => (o.element as HTMLOptionElement).value))
      .toEqual(AP_PRESET_KEYS)

    await select.setValue('okx_dca')
    await wrapper.findAll('button')[0]!.trigger('click')
    await flushPromises()

    expect(apiPost).toHaveBeenCalledWith(EP.strategyAutopilotConfig, expect.objectContaining({
      preset: 'okx_dca'
    }))
    wrapper.unmount()
  })
})

describe('自动寻优：回测耗时预估（2026-11-19 生产机实测标定）', () => {
  it('全市场 543 币 × 648 组 × 1m 的预估覆盖实测 1196.1s（1.3 倍以内）', () => {
    const secs = apEstimateSeconds({ coinLimit: 543, combos: 648, bar: '1m' })
    const measured = 1196.1
    expect(secs).toBeGreaterThanOrEqual(measured)
    expect(secs).toBeLessThan(measured * 1.3)
  })

  it('全市场 543 币 × 648 组 × 1m 落在 15~25 分钟', () => {
    const secs = apEstimateSeconds({ coinLimit: 543, combos: 648, bar: '1m' })
    expect(secs).toBeGreaterThan(15 * 60)
    expect(secs).toBeLessThan(25 * 60)
    expect(apEstimateLabel({ coinLimit: 543, combos: 648, bar: '1m' })).toMatch(/分钟$/)
  })

  it('bar 周期越大越快，1D 时只剩固定开销', () => {
    expect(apEstimateSeconds({ coinLimit: 100, combos: 648, bar: '1H' }))
      .toBeLessThan(apEstimateSeconds({ coinLimit: 100, combos: 648, bar: '1m' }))
    expect(apEstimateLabel({ coinLimit: 20, combos: 648, bar: '1D' })).toMatch(/秒$/)
  })

  it('组合数放大线性变慢：20000 组约是 648 组的 30 倍', () => {
    const small = apEstimateSeconds({ coinLimit: 100, combos: 648, bar: '1m' })
    const big = apEstimateSeconds({ coinLimit: 100, combos: 20000, bar: '1m' })
    expect(big / small).toBeGreaterThan(25)
    expect(big / small).toBeLessThan(32)
  })
})
