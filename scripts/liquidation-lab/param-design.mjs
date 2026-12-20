// 马丁参数反解 + 触层概率（GBM/随机游走近似）+ 资金费与手续费拖累
// 用法: node param-design.mjs
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;

// 标准正态 CDF / 逆
const Phi = (x) => 0.5 * (1 + erf(x / Math.SQRT2));
function erf(x) { const s = x < 0 ? -1 : 1; x = Math.abs(x); const t = 1 / (1 + 0.3275911 * x);
  const y = 1 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * Math.exp(-x * x);
  return s * y; }
const PhiInv = (p) => { let lo = -6, hi = 6; for (let i = 0; i < 90; i++) { const m = (lo + hi) / 2; if (Phi(m) < p) lo = m; else hi = m; } return (lo + hi) / 2; };

// ---- 输入 ----
const EQ = 1000;              // 权益 USDT
const SIGMA_D = 0.0153;       // 日已实现波动率（BTC 近 30 日 P97 分位, 见 baseline30d）
const SIGMA_M1 = SIGMA_D / Math.sqrt(1440);
const FEE_TAKER = 0.0005;     // OKX 永续 taker 0.05%
const FUND_8H = 0.0001;       // 基准资金费 0.01%/8h
const CTVAL = 0.01, LOTSZ = 0.01, MINSZ = 0.01, PX = 44368;

// ---- 预设 ----
const presets = [
  { id: 'P1', name: '保守', capPct: 0.06, lev: 3, layers: 5, stepPct: 1.5, scale: 1.3, tpPct: 1.2 },
  { id: 'P2', name: '标准', capPct: 0.08, lev: 5, layers: 6, stepPct: 2.0, scale: 1.4, tpPct: 1.5 },
  { id: 'P3', name: '激进', capPct: 0.10, lev: 8, layers: 8, stepPct: 1.5, scale: 1.5, tpPct: 1.5 },
];

// 首仓名义反解：满层保证金 ≤ EQ*capPct
// 满层名义 = N1 * Σ scale^(i-1)；满层保证金 = 满层名义 / lev
function design(p, eq = EQ) {
  const capUsd = eq * p.capPct;
  const geom = Array.from({ length: p.layers }, (_, i) => p.scale ** i);
  const sumScale = geom.reduce((a, b) => a + b, 0);
  const maxNotional = capUsd * p.lev;          // 满层名义上限
  const firstNotional = maxNotional / sumScale;
  const notionals = geom.map((g) => firstNotional * g);
  const margins = notionals.map((x) => x / p.lev);
  const contractCounts = notionals.map((x) => x / (CTVAL * PX));
  const rounded = contractCounts.map((c) => Math.max(MINSZ, Math.round(c / LOTSZ) * LOTSZ));
  const realNotionals = rounded.map((c) => c * CTVAL * PX);
  const realMargins = realNotionals.map((x) => x / p.lev);
  // 触发价（做多下跌加仓）
  const triggers = notionals.map((_, i) => PX * (1 - p.stepPct / 100) ** i);
  const avgEntry = realNotionals.reduce((a, b, i) => a + b, 0) > 0
    ? realNotionals.reduce((s, x, i) => s + x, 0) / realNotionals.reduce((s, x, i) => s + x / triggers[i], 0) : NaN;
  const totalMargin = realMargins.reduce((a, b) => a + b, 0);
  const totalNotional = realNotionals.reduce((a, b) => a + b, 0);
  const effLev = totalNotional / Math.max(1e-9, totalMargin);
  // 维持保证金率（OKX BTC 逐仓 1 档 mmr≈0.4%，用 0.5% 保守）
  const mmr = 0.005;
  // 强平价：权益 = 保证金 - 未实现亏损，未实现亏损 = notional*(1 - liqPx/entryAvg) → 近似
  const liqPx = avgEntry * (1 - (totalMargin / totalNotional - mmr)) ;
  // 止盈价（从最外层均价算）
  const tpPx = avgEntry * (1 + p.tpPct / 100);
  // 费用
  const feeOneWay = totalNotional * FEE_TAKER;
  const feeRoundTrip = feeOneWay * 2;
  const feePctMargin = feeRoundTrip / totalMargin * 100;
  const tpProfit = totalNotional * (p.tpPct / 100);
  const netProfit = tpProfit - feeRoundTrip;
  // 资金费持仓成本：假设满仓持有 H 小时
  const fundCostPct = (FUND_8H / 8) * 12 * 100; // 12h

  // ---- 触层概率：末层被触及的概率（零漂移布朗运动，窗口 T 分钟）----
  // 简化：单层距离 step% ，每层被触达概率近似 = 2*Φ(-d/(σ√T))？用首达时间公式
  const probTouch = (distPct, minutes) => {
    const sigmaT = SIGMA_M1 * Math.sqrt(minutes) * 100; // %
    const d = distPct;
    return 2 * (1 - Phi(d / sigmaT)); // 触及下边界的反射概率近似
  };
  const layerTouchProb = triggers.map((t, i) => {
    const dist = (PX - t) / PX * 100;
    return { layer: i + 1, trigger: +t.toFixed(1), distPct: +dist.toFixed(2), prob24h: +probTouch(dist, 1440).toFixed(3), prob48h: +probTouch(dist, 2880).toFixed(3) };
  });
  const allLayersProb = probTouch((PX - triggers[p.layers - 1]) / PX * 100, 2880);

  return {
    id: p.id, name: p.name,
    参数: { 单币敞口上限Pct: p.capPct * 100, 杠杆: p.lev, 最大层数: p.layers, 层距Pct: p.stepPct, 加仓倍数: p.scale, 止盈Pct: p.tpPct },
    仓位: {
      首仓名义Usd: +realNotionals[0].toFixed(2), 满层名义Usd: +totalNotional.toFixed(2),
      首仓保证金Usd: +realMargins[0].toFixed(2), 满层保证金Usd: +totalMargin.toFixed(2),
      满层保证金占权益Pct: +(totalMargin / eq * 100).toFixed(2), 有效杠杆: +effLev.toFixed(1),
      逐层名义Usd: realNotionals.map((x) => +x.toFixed(2)),
      逐层张数: rounded.map((x) => +x.toFixed(2)),
      逐层占满层Pct: realNotionals.map((x) => +(x / totalNotional * 100).toFixed(1)),
    },
    价格: { 首仓价: PX, 逐层触发价: triggers.map((t) => +t.toFixed(1)), 满层均价: +avgEntry.toFixed(1), 止盈价: +tpPx.toFixed(1), 强平价: +liqPx.toFixed(1), 强平距首仓Pct: +((liqPx / PX - 1) * 100).toFixed(2) },
    盈亏: {
      满层到止盈毛利Usd: +tpProfit.toFixed(2), 双边手续费Usd: +feeRoundTrip.toFixed(2),
      净利Usd: +netProfit.toFixed(2), 费用占保证金Pct: +feePctMargin.toFixed(2),
      '12h资金费成本Pct': +fundCostPct.toFixed(2),
      满层浮亏At强平Usd: +-totalMargin.toFixed(2),
      最大单轮亏损Usd: +-(totalMargin + feeRoundTrip).toFixed(2),
      最大单轮亏损占权益Pct: +(-(totalMargin + feeRoundTrip) / eq * 100).toFixed(2),
    },
    触层概率: { 逐层: layerTouchProb, '48h触满层Pct': +(allLayersProb * 100).toFixed(2) },
  };
}

const out = presets.map((p) => design(p));
if (process.argv.includes('--table')) {
  const rows = out.map((d) => ({
    id: d.id, name: d.name, cap: d.参数.单币敞口上限Pct, lev: d.参数.杠杆, L: d.参数.最大层数,
    step: d.参数.层距Pct, scale: d.参数.加仓倍数, tp: d.参数.止盈Pct,
    firstNotional: d.仓位.首仓名义Usd, maxNotional: d.仓位.满层名义Usd,
    maxMargin: d.仓位.满层保证金Usd, maxMarginPct: d.仓位.满层保证金占权益Pct,
    effLev: d.仓位.有效杠杆, counts: d.仓位.逐层张数.join(','),
    triggers: d.价格.逐层触发价.join(','), avgEntry: d.价格.满层均价, tpPx: d.价格.止盈价,
    liqPx: d.价格.强平价, liqDist: d.价格.强平距首仓Pct,
    gross: d.盈亏.满层到止盈毛利Usd, fee: d.盈亏.双边手续费Usd, net: d.盈亏.净利Usd,
    feePctMargin: d.盈亏.费用占保证金Pct, maxLoss: d.盈亏.最大单轮亏损Usd, maxLossPct: d.盈亏.最大单轮亏损占权益Pct,
    fullP48h: d.触层概率['48h触满层Pct'],
    touch: d.触层概率.逐层.map((x) => x.layer + ':' + x.prob24h + '/' + x.prob48h).join(' '),
  }));
  console.log(JSON.stringify(rows, null, 1));
} else {
  console.log(JSON.stringify({ sigmaDaily: SIGMA_D, sigma1mPct: +(SIGMA_M1 * 100).toFixed(4), px: PX, designs: out }, null, 1));
}

// 预算 100 USDT 变体
const small = design(presets[1], 100);
console.log('\n=== 100 USDT 预算（P2 参数）===');
console.log(JSON.stringify({ 仓位: small.仓位, 价格: small.价格, 盈亏: small.盈亏 }, null, 1));
