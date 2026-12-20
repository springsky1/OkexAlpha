import { describe, expect, it } from 'vitest'
import { EP } from '../src/api/endpoints'
import { ALL_ROUTES, MIGRATED_ROUTES, findEntry } from '../src/nav'
import { router } from '../src/router'
import pageSource from '../src/views/StrategyBacktestV2View.vue?raw'

describe('strategy backtest V2 workbench contract', () => {
  it('registers the V2 API endpoints', () => {
    expect(EP.strategyBacktestV2Presets).toBe('/api/v1/strategy/backtest-v2/presets')
    expect(EP.strategyBacktestV2Preview).toBe('/api/v1/strategy/backtest-v2/preview')
    expect(EP.strategyBacktestV2Runs).toBe('/api/v1/strategy/backtest-v2/runs')
    expect(EP.strategyBacktestV2Run('run 1')).toBe('/api/v1/strategy/backtest-v2/runs/run%201')
    expect(EP.strategyBacktestV2Reconciliation).toBe('/api/v1/strategy/backtest-v2/reconciliation')
  })

  it('makes strategy-backtest-v2 reachable from navigation and router', () => {
    expect(ALL_ROUTES).toContain('strategy-backtest-v2')
    expect(MIGRATED_ROUTES).toContain('strategy-backtest-v2')
    expect(findEntry('strategy-backtest-v2')?.label).toBe('策略回测 V2')
    expect(router.getRoutes().some((route) => route.name === 'strategy-backtest-v2')).toBe(true)
  })

  it('exposes the operational V2 page contract', () => {
    expect(pageSource).toContain('策略回测 V2')
    expect(pageSource).toContain('加载预设')
    expect(pageSource).toContain('阶梯预览')
    expect(pageSource).toContain('校验摘要')
    expect(pageSource).toContain('提交回测')
    expect(pageSource).toContain('运行状态')
    expect(pageSource).toContain('instId')
    expect(pageSource).toContain('最小下单量')
  })

  it('uses the backend ladder DTO and normalizes its response shapes', () => {
    expect(pageSource).toContain('firstEntryPrice: form.entryPrice')
    expect(pageSource).toContain('side: form.side')
    expect(pageSource).toContain('pxStepsPct: form.spacingPct')
    expect(pageSource).toContain('pxStepsMult: form.spacingMultiplier')
    expect(pageSource).toContain('safetyOrderCount: Math.max(0, form.layers - 1)')
    expect(pageSource).toContain('volumeMultiplier: form.multiplier')
    expect(pageSource).toContain('marginUsd: form.marginUsd')
    expect(pageSource).toContain('preview.value?.orders')
    expect(pageSource).toContain('source.items || source.runs')
    expect(pageSource).toContain('payload.runId')
    expect(pageSource).toContain('selectedAlgoId')
    expect(pageSource).toContain('已结束周期')
    expect(pageSource).toContain('当前周期')
    expect(pageSource).toContain('首档偏差')
    expect(pageSource).toContain('botCycles')
  })
})
