/* 导航注册表：16 个 hash 页面 / 3 个分组（订单中心已并入「我的订单」，旧 #/order-center 由路由重定向），与路由表保持同步。
   「策略」放策略域（回测 / 选币筛选 / 影子订单 / 马丁策略 / 健康度 / 实盘），「账户」只放真实账户与订单。 */

export interface NavEntry {
  route: string
  label: string
  title: string
  desc: string
}

export const NAV_GROUPS: { key: string; label: string; items: NavEntry[] }[] = [
  {
    key: 'basic',
    label: '基础数据',
    items: [
      { route: 'status', label: '运行状态', title: '运行状态', desc: '健康检查与数据面概览（行数 / 品种分布 / 补拉作业 / 同步游标）。' },
      { route: 'klines', label: 'K 线查询', title: 'K 线查询', desc: '查询已入库的 K 线。CANDLE 带成交量，MARK 为标记价格；只支持永续合约（-SWAP），指数 K 线已下线。' },
      { route: 'funding', label: '资金费率', title: '资金费率', desc: '按 instId 与时间范围查询资金费率记录（衍生品才有资金费率）。' },
      { route: 'stats', label: '统计查询', title: '统计查询', desc: '多空比、持仓量、主动买卖量等统计指标查询。' },
      { route: 'backfill', label: '补拉作业', title: '补拉作业', desc: '按数据类型创建补拉作业，异步回填历史数据。' },
      { route: 'jobs', label: '作业列表', title: '作业列表', desc: '补拉作业与任务执行明细、进度与断点续跑。' },
      { route: 'sync', label: '同步', title: '同步', desc: '同步品种、币种等基础数据与 K 线增量。' },
      { route: 'data', label: '数据浏览', title: '数据浏览', desc: '直接浏览各表数据行。' }
    ]
  },
  {
    key: 'strategy',
    label: '策略',
    items: [
      { route: 'strategy-backtest', label: '策略回测', title: '策略回测', desc: '马丁策略参数寻优与回测结果。' },
      { route: 'strategy-backtest-v2', label: '策略回测 V2', title: '策略回测 V2', desc: 'OKX 合约马丁阶梯参数、校验摘要与运行状态。' },
      { route: 'screener', label: '选币筛选', title: '选币筛选', desc: '硬过滤 + 五因子分位打分选币，按 top-n 产出开单信号；采纳信号只开影子单，v1 不自动真实下单。' },
      { route: 'shadow', label: '影子订单', title: '影子订单', desc: '影子盘订单、持仓与权益曲线。' },
      { route: 'strategies', label: '马丁策略', title: '马丁策略', desc: '影子引擎里的马丁策略实例：参数、自选合约、持仓与最近订单，可停止运行中的策略。' },
      { route: 'health', label: '健康度', title: '健康度', desc: '策略健康检查规则与检查结果。' },
      { route: 'live', label: '实盘', title: '实盘', desc: '实盘闸门、下单与持仓。' }
    ]
  },
  {
    key: 'account',
    label: '账户',
    items: [
      { route: 'account', label: '账户概览', title: '账户概览', desc: 'OKX 只读账户信息：凭证脱敏展示、账户模式、余额明细与交易所持仓。本页只调用只读接口，不会下单 / 撤单 / 划转。' },
      { route: 'orders', label: '我的订单', title: '我的订单', desc: '运行中的订单（永续合约 / 永续合约马丁，含收益曲线；影子策略只在「影子交易」页）与订单中心六个 tab：当前委托 / 历史委托 / 历史仓位 / 交易账单 / 借币数据 / 资金账单。' }
      ,{ route: 'orders-health', label: '持仓健康度', title: '持仓健康度', desc: '当前活跃永续持仓与马丁机器人的健康度：六维风险、数据可信度、快照时效、终止订单与收益曲线。' }
    ]
  }
]

export const NAV_GROUP_LABELS: Record<string, string> = {
  basic: '基础数据',
  strategy: '策略',
  account: '账户'
}

export const NAV_COLLAPSE_KEY = 'okx.nav.'

export const ALL_ROUTES: string[] = NAV_GROUPS.reduce(
  (acc: string[], g) => acc.concat(g.items.map((i) => i.route)),
  []
)

/* 已迁移到 Vue 的页面（P2 起全部页面完成迁移，仍保留该表以便随时回退某个页面）。
   order-center 已并入 orders，保留在表里只为让旧链接仍由 Vue 承接而不是落 legacy iframe。 */
export const MIGRATED_ROUTES: string[] = [
  'status',
  'klines',
  'funding',
  'stats',
  'backfill',
  'jobs',
  'sync',
  'data',
  'strategy-backtest',
  'strategy-backtest-v2',
  'screener',
  'shadow',
  'health',
  'live',
  'account',
  'orders',
  'orders-health',
  'order-center',
  'strategies'
]

export function isMigrated(route: string): boolean {
  return MIGRATED_ROUTES.indexOf(route) >= 0
}

export function legacyHref(route: string): string {
  return '/legacy/index.html#/' + route
}

export function findEntry(route: string): NavEntry | undefined {
  for (const g of NAV_GROUPS) {
    for (const it of g.items) {
      if (it.route === route) return it
    }
  }
  return undefined
}
