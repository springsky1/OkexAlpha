// 参数设计 v2：真实波动率分档下的触层概率、逐层浮亏、熔断阈值反解
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const rd = (f) => fs.readFileSync(path.join(DIR, f), 'utf8').trim().split('\n').map((l) => JSON.parse(l));
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
function erf(x) { const s = x < 0 ? -1 : 1; x = Math.abs(x); const t = 1 / (1 + 0.3275911 * x);
  return s * (1 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * Math.exp(-x * x)); }
const Phi = (x) => 0.5 * (1 + erf(x / Math.SQRT2));
const touchProb = (distPct, sigma1mPct, minutes) => 2 * (1 - Phi(distPct / (sigma1mPct * Math.sqrt(minutes))));

// ---- 用实测数据定 sigma 分档 ----
const bars = rd('BTC-USDT-SWAP_kline_1m_30d.ndjson');
const ret = []; for (let i = 1; i < bars.length; i++) ret.push(Math.log(bars[i].c / bars[i - 1].c));
const sig1m = []; // 60 分钟滚动 1m sigma，%
for (let i = 60; i <= ret.length; i += 60) sig1m.push(sd(ret.slice(i - 60, i)) * 100);
const SIG = { low: q(sig1m, 0.5), mid: q(sig1m, 0.9), high: q(sig1m, 0.99) };
const PX = bars[bars.length - 1].c;
const EQ = 1000, CTVAL = 0.01, LOTSZ = 0.01, FEE = 0.0005, MMR = 0.005;

const presets = [
  { id: 'P1', name: '保守', capPct: 6, lev: 3, L: 5, step: 1.5, scale: 1.3, tp: 1.2 },
  { id: 'P2', name: '标准', capPct: 8, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5 },
  { id: 'P3', name: '激进', capPct: 10, lev: 8, L: 8, step: 1.5, scale: 1.5, tp: 1.5 },
];

const out = [];
for (const p of presets) {
  const capUsd = EQ * p.capPct / 100;
  const geom = Array.from({ length: p.L }, (_, i) => p.scale ** i);
  const sum = geom.reduce((a, b) => a + b, 0);
  const first = (capUsd * p.lev) / sum;
  const notionals = geom.map((g) => first * g);
  const counts = notionals.map((x) => Math.max(LOTSZ, Math.round(x / (CTVAL * PX) / LOTSZ) * LOTSZ));
  const realNot = counts.map((c) => c * CTVAL * PX);
  const triggers = notionals.map((_, i) => PX * (1 - p.step / 100) ** i);
  const totalNot = realNot.reduce((a, b) => a + b, 0);
  const totalMar = totalNot / p.lev;
  const avgEntry = realNot.reduce((a, b, i) => a + b, 0) / realNot.reduce((s, x, i) => s + x / triggers[i], 0);
  const liqPx = avgEntry * (1 - 1 / p.lev + MMR);
  const tpPx = avgEntry * (1 + p.tp / 100);
  const feeRT = totalNot * FEE * 2;

  // 逐层：若价格停在 n 层触发价，未实现浮亏 与 占单币敞口上限比例
  const layerDD = triggers.map((t, k) => {
    const filled = realNot.slice(0, k + 1);
    const entryAvg = filled.reduce((s, x) => s + x, 0) / filled.reduce((s, x, i) => s + x / triggers[i], 0);
    const unreal = filled.reduce((s, x) => s + x, 0) * (t / entryAvg - 1); // 负
    return { layer: k + 1, trigger: +t.toFixed(1), filledNotional: +filled.reduce((s, x) => s + x, 0).toFixed(2),
      unrealizedUsd: +unreal.toFixed(2), unrealizedPctOfCap: +(unreal / capUsd * 100).toFixed(1),
      unrealizedPctOfFilledNotional: +(unreal / filled.reduce((s, x) => s + x, 0) * 100).toFixed(2),
      marginUsed: +(filled.reduce((s, x) => s + x, 0) / p.lev).toFixed(2),
      liqDistFromHere: +((liqPx / t - 1) * 100).toFixed(2) };
  });

  const probs = ['low', 'mid', 'high'].map((reg) => ({
    regime: reg, sigma1mPct: +SIG[reg].toFixed(3),
    layerProb6h: triggers.map((t) => +touchProb((PX - t) / PX * 100, SIG[reg], 360).toFixed(3)),
    layerProb48h: triggers.map((t) => +touchProb((PX - t) / PX * 100, SIG[reg], 2880).toFixed(3)),
  }));

  out.push({
    id: p.id, name: p.name,
    params: { capPct: p.capPct, lev: p.lev, layers: p.L, stepPct: p.step, scale: p.scale, tpPct: p.tp },
    sizing: { firstNotional: +realNot[0].toFixed(2), maxNotional: +totalNot.toFixed(2), maxMargin: +totalMar.toFixed(2),
      maxMarginPctEq: +(totalMar / EQ * 100).toFixed(2), counts, layerNotional: realNot.map((x) => +x.toFixed(2)),
      layerSharePct: realNot.map((x) => +(x / totalNot * 100).toFixed(1)) },
    prices: { px: +PX.toFixed(1), triggers: triggers.map((t) => +t.toFixed(1)), avgEntry: +avgEntry.toFixed(1), tpPx: +tpPx.toFixed(1), liqPx: +liqPx.toFixed(1),
      liqDistFromFirstPct: +((liqPx / PX - 1) * 100).toFixed(2), tptoFirstPct: +((tpPx / PX - 1) * 100).toFixed(2) },
    pnl: { grossAtTp: +(totalNot * p.tp / 100).toFixed(2), feeRT: +feeRT.toFixed(2), netAtTp: +(totalNot * p.tp / 100 - feeRT).toFixed(2),
      feePctOfMargin: +(feeRT / totalMar * 100).toFixed(2), maxRoundTripLoss: +-(totalMar + feeRT).toFixed(2), maxLossPctEq: +(-(totalMar + feeRT) / EQ * 100).toFixed(2) },
    layerDD, probs,
  });
}

const report = { generatedAt: new Date().toISOString(), px: +PX.toFixed(1), eq: EQ, sigmaRegimes1mPct: { low: +SIG.low.toFixed(3), mid: +SIG.mid.toFixed(3), high: +SIG.high.toFixed(3) }, designs: out };
fs.writeFileSync(path.join(DIR, 'param-design-v2.json'), JSON.stringify(report, null, 1));

// 紧凑打印
for (const d of out) {
  console.log('== ' + d.id + ' ' + d.name + ' cap' + d.params.capPct + '% lev' + d.params.lev + ' L' + d.params.layers + ' step' + d.params.step + '% x' + d.params.scale + ' tp' + d.params.tp + '%');
  console.log('  首仓 ' + d.sizing.firstNotional + 'U 满层 ' + d.sizing.maxNotional + 'U 保证金 ' + d.sizing.maxMargin + 'U (' + d.sizing.maxMarginPctEq + '%) 张数 ' + d.sizing.counts.join(','));
  console.log('  均价 ' + d.prices.avgEntry + ' 止盈 ' + d.prices.tpPx + ' (' + d.prices.tptoFirstPct + '%) 强平 ' + d.prices.liqPx + ' (' + d.prices.liqDistFromFirstPct + '%)');
  console.log('  净利@tp ' + d.pnl.netAtTp + 'U 费占保证金 ' + d.pnl.feePctOfMargin + '% 单轮最大亏 ' + d.pnl.maxRoundTripLoss + 'U (' + d.pnl.maxLossPctEq + '%)');
  console.log('  逐层浮亏占上限%: ' + d.layerDD.map((x) => (x.layer) + ':-' + Math.abs(x.unrealizedPctOfCap) + '%').join(' '));
  for (const pr of d.probs) console.log('  σ1m=' + pr.sigma1mPct + '% 6h触层 ' + pr.layerProb6h.join(',') + ' | 48h ' + pr.layerProb48h.join(','));
}
