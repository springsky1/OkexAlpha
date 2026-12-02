/* 全部 /api/v1 路径（与 legacy app.js 实际调用逐条一致，新增页面从这里取） */

export const EP = {
  health: '/actuator/health',

  syncStatus: '/api/v1/sync/status',
  syncBasic: '/api/v1/sync/basic',
  syncInstruments: '/api/v1/sync/instruments',

  instruments: '/api/v1/instruments',
  coins: '/api/v1/coins',
  klines: '/api/v1/klines',
  fundingRates: '/api/v1/funding-rates',

  ratios: '/api/v1/ratios/long-short',
  openInterest: '/api/v1/stats/open-interest',
  openInterestVolume: '/api/v1/stats/open-interest-volume',
  takerVolume: '/api/v1/stats/taker-volume',

  backfillKlines: '/api/v1/backfill/klines',
  backfillFundingRates: '/api/v1/backfill/funding-rates',
  backfillRatios: '/api/v1/backfill/ratios',
  backfillMarketStats: '/api/v1/backfill/market-stats',
  backfillJobs: '/api/v1/backfill/jobs',
  backfillJob: (id: string) => '/api/v1/backfill/jobs/' + encodeURIComponent(id),
  backfillJobAction: (id: string, action: string) =>
    '/api/v1/backfill/jobs/' + encodeURIComponent(id) + '/' + action,

  strategyBacktests: '/api/v1/strategy/backtests',
  strategyBacktest: (runId: string) => '/api/v1/strategy/backtests/' + encodeURIComponent(runId),
  strategyBacktestCancel: (runId: string) => '/api/v1/strategy/backtests/' + encodeURIComponent(runId) + '/cancel',
  strategyBacktestPromote: (runId: string) => '/api/v1/strategy/backtests/' + encodeURIComponent(runId) + '/promote',
  strategyBacktestResults: (runId: string, resultId: string) =>
    '/api/v1/strategy/backtests/' + encodeURIComponent(runId) + '/results/' + encodeURIComponent(resultId) + '/coins',
  strategyBacktestEquity: (runId: string, resultId: string) =>
    '/api/v1/strategy/backtests/' + encodeURIComponent(runId) + '/results/' + encodeURIComponent(resultId) + '/equity',
  strategyBacktestTrades: (runId: string) => '/api/v1/strategy/backtests/' + encodeURIComponent(runId) + '/trades',

  /* 自动寻优：策略回测页的「每天/每 N 天自动回测 → 影子 →（可选）真实单」开关 */
  strategyAutopilot: '/api/v1/strategy/autopilot',
  strategyAutopilotConfig: '/api/v1/strategy/autopilot/config',
  strategyAutopilotRun: '/api/v1/strategy/autopilot/run',
  strategyAutopilotRuns: '/api/v1/strategy/autopilot/runs',

  /* 健康度 V3：按币 / 按机器人 / 组合系统 / 判定流水 / 规则准确率 */
  strategyHealthRules: '/api/v1/strategy/health/rules',
  strategyHealthCoins: '/api/v1/strategy/health/coins',
  strategyHealthCoin: (instId: string) => '/api/v1/strategy/health/coins/' + encodeURIComponent(instId),
  strategyHealthBots: '/api/v1/strategy/health/bots',
  strategyHealthBot: (algoId: string) => '/api/v1/strategy/health/bots/' + encodeURIComponent(algoId),
  strategyHealthSystem: '/api/v1/strategy/health/system',
  strategyHealthVerdicts: '/api/v1/strategy/health/verdicts',
  strategyHealthAccuracy: '/api/v1/strategy/health/accuracy',
  strategyHealthRun: '/api/v1/strategy/health/run',
  strategyHealthPin: '/api/v1/strategy/health/pin',
  strategyHealthUnpin: '/api/v1/strategy/health/unpin',

  strategyHealthChecks: '/api/v1/strategy/health/checks',
  strategyHealthLatest: '/api/v1/strategy/health/latest',
  strategyHealthCheck: '/api/v1/strategy/health/check',

  strategyLiveAccount: '/api/v1/strategy/live/account',
  strategyLiveGate: '/api/v1/strategy/live/gate',
  strategyLiveOrders: '/api/v1/strategy/live/orders',
  strategyLiveMode: '/api/v1/strategy/live/mode',
  strategyLiveModeReset: '/api/v1/strategy/live/mode/reset',

  strategyShadowStatus: '/api/v1/strategy/shadow/status',
  strategyShadowOrders: '/api/v1/strategy/shadow/orders',
  strategyShadowPositions: '/api/v1/strategy/shadow/positions',
  strategyShadowPortfolio: '/api/v1/strategy/shadow/portfolio',
  strategyShadowTick: '/api/v1/strategy/shadow/tick',
  strategyShadowClose: (id: string) =>
    '/api/v1/strategy/shadow/positions/' + encodeURIComponent(id) + '/close',

  /* 选币筛选 → 开单信号：手动跑一轮、看明细、采纳开影子单 */
  strategyScreenerLatest: '/api/v1/strategy/screener/latest',
  strategyScreenerRows: '/api/v1/strategy/screener/rows',
  strategyScreenerRun: '/api/v1/strategy/screener/run',
  strategyScreenerSignals: '/api/v1/strategy/screener/signals',
  strategyScreenerTake: (id: number) =>
    '/api/v1/strategy/screener/signals/' + encodeURIComponent(id) + '/take',

  strategyStrategies: '/api/v1/strategy/strategies',
  strategyStrategy: (id: string) => '/api/v1/strategy/strategies/' + encodeURIComponent(id),

  accountBalance: '/api/v1/account/balance',
  accountPositions: '/api/v1/account/positions',
  accountOrders: '/api/v1/account/orders',
  accountSummary: '/api/v1/account/summary',

  /* 订单中心（账户组）：交易所只读流水 + 本地策略聚合 */
  accountPositionsHistory: '/api/v1/account/positions-history',
  accountFills: '/api/v1/account/fills',
  accountBills: '/api/v1/account/bills',
  accountBorrowRepay: '/api/v1/account/borrow-repay',
  accountStrategyCenter: '/api/v1/account/strategy-center',
  accountStrategyCenterStatus: (id: string) =>
    '/api/v1/account/strategy-center/' + encodeURIComponent(id) + '/status',

  /* 订单中心：交易所订单的本地镜像（同步 + 只读查询） */
  accountExchangeStatus: '/api/v1/account/exchange/status',
  accountExchangeSync: '/api/v1/account/exchange/sync',
  accountExchangeOrders: '/api/v1/account/exchange/orders',
  accountExchangePositions: '/api/v1/account/exchange/positions',
  accountExchangeFills: '/api/v1/account/exchange/fills',

  /* 运行中的订单：两类运行项（永续合约 / 永续合约马丁）+ 单项收益曲线；影子策略只记账，不进这张表 */
  accountRunning: '/api/v1/account/running',
  accountRunningEquity: '/api/v1/account/running/equity',
  /* 手动同步：补一个曲线采样点后重取运行中列表（纯本地，不打交易所） */
  accountRunningSync: '/api/v1/account/running/sync',

  /* 回测参数范围预设 */
  strategyBacktestPresets: '/api/v1/strategy/backtests/presets',

  /* 定时增量补数据 */
  syncIncremental: '/api/v1/sync/incremental',
  syncIncrementalRun: '/api/v1/sync/incremental/run',

  /* 影子：复制开仓真实订单 */
  strategyShadowOpen: '/api/v1/strategy/shadow/open',
  strategyShadowOpenPreflight: '/api/v1/strategy/shadow/open-preflight'
} as const
