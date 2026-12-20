// 蒙特卡洛：用 30d 实测 1m 收益率做块自举(block bootstrap)，对 P1/P2/P3 做 2 天(2880 分钟)模拟
// 输出：触层分布、止盈命中率、最大浮亏分位、强平/爆仓概率、单轮期望
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const bars = fs.readFileSync(path.join(DIR, 'BTC-USDT-SWAP_kline_1m_30d.ndjson'), 'utf8').trim().split('\n')
  .map((l) => { const a = JSON.parse(l); return Array.isArray(a) ? { ts: +a[0], o: +a[1], h: +a[2], l: +a[3], c: +a[4], vq: +a[7] } : a; });
const rets = []; for (let i = 1; i < bars.length; i++) rets.push(Math.log(bars[i].c / bars[i - 1].c));
const PX = bars[bars.length - 1].c;
const q = (arr, p) => { const s = arr.slice().sort((a, b) => a - b); const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };

const EQ = 1000, FEE = 0.0005, MMR = 0.005;
const presets = [
  { id: 'P1', capPct: 6, lev: 3, L: 5, step: 1.5, scale: 1.3, tp: 1.2 },
  { id: 'P2', capPct: 8, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5 },
  { id: 'P3', capPct: 10, lev: 8, L: 8, step: 1.5, scale: 1.5, tp: 1.5 },
];

// xorshift128 可复现随机
let s0 = 2463534242, s1 = 123456789, s2 = 987654321, s3 = 456789123;
const rnd = () => { const t = s0 ^ (s0 << 11); s0 = s1; s1 = s2; s2 = s3; s3 = (s3 ^ (s3 >>> 19)) ^ (t ^ (t >>> 8)); return (s3 >>> 0) / 4294967296; };

function simulate(p, minutes, block = 60) {
  const capUsd = EQ * p.capPct / 100;
  const geom = Array.from({ length: p.L }, (_, i) => p.scale ** i);
  const first = (capUsd * p.lev) / geom.reduce((a, b) => a + b, 0);
  const notionals = geom.map((g) => first * g);
  const margins = notionals.map((x) => x / p.lev);
  // 价格路径
  const path1 = [];
  let n = 0;
  while (n < minutes) {
    const start = Math.floor(rnd() * (rets.length - block));
    for (let k = 0; k < block && n < minutes; k++, n++) path1.push(rets[start + k]);
  }
  // 策略
  let entry = PX, layers = 0, filledNotional = 0, filledMargin = 0, avgEntry = PX, peakDD = 0;
  let realized = 0, rounds = 0, tpHits = 0, stopOuts = 0, liquidated = 0, maxLayer = 0;
  let px = PX;
  let state = 'idle';
  const triggers = [];
  const schedule = (base) => Array.from({ length: p.L }, (_, i) => base * (1 - p.step / 100) ** i);
  for (let t = 0; t < path1.length; t++) {
    px = px * Math.exp(path1[t]);
    if (state === 'idle') {
      // 开首仓
      state = 'long'; layers = 1; filledNotional = notionals[0]; filledMargin = margins[0]; entry = px; avgEntry = px;
      const tr = schedule(entry); triggers.length = 0; triggers.push(...tr);
      maxLayer = Math.max(maxLayer, 1);
      continue;
    }
    const unreal = filledNotional * (px / avgEntry - 1);
    if (unreal / capUsd < peakDD) peakDD = unreal / capUsd;
    // 加仓判定
    if (layers < p.L && px <= triggers[layers]) {
      layers++; filledNotional += notionals[layers - 1]; filledMargin += margins[layers - 1];
      avgEntry = filledNotional / (notionals.slice(0, layers).reduce((s, x, i) => s + x / triggers[i], 0));
      maxLayer = Math.max(maxLayer, layers);
      continue;
    }
    // 止盈
    const tpPx = avgEntry * (1 + p.tp / 100);
    if (px >= tpPx) {
      const gross = filledNotional * (tpPx / avgEntry - 1);
      realized += gross - filledNotional * FEE * 2; rounds++; tpHits++;
      state = 'idle'; continue;
    }
    // 强平
    const liqPx = avgEntry * (1 - 1 / p.lev + MMR);
    if (px <= liqPx) { realized -= filledMargin; liquidated++; state = 'idle'; continue; }
    // 熔断：浮亏超过上限 12%
    if (unreal / capUsd <= -0.12) {
      realized += unreal - filledNotional * FEE * 2; rounds++; stopOuts++; state = 'idle'; continue;
    }
  }
  return { realized, rounds, tpHits, stopOuts, liquidated, maxLayer, peakDD };
}

const RUNS = 1200;
const out = {};
for (const p of presets) {
  const res = [];
  for (let r = 0; r < RUNS; r++) res.push(simulate(p, 2880, 60));
  const fin = res.map((x) => x.realized);
  out[p.id] = {
    runs: RUNS,
    meanPnlUsd: +(fin.reduce((a, b) => a + b, 0) / RUNS).toFixed(2),
    medianPnlUsd: +q(fin, 0.5).toFixed(2),
    p05PnlUsd: +q(fin, 0.05).toFixed(2),
    p95PnlUsd: +q(fin, 0.95).toFixed(2),
    worstPnlUsd: +Math.min(...fin).toFixed(2),
    lossProb: +(fin.filter((x) => x < 0).length / RUNS).toFixed(3),
    ruinProb: +(res.filter((x) => x.liquidated > 0).length / RUNS).toFixed(4),
    avgRounds: +(res.reduce((a, b) => a + b.rounds, 0) / RUNS).toFixed(2),
    avgTpHit: +(res.reduce((a, b) => a + b.tpHits, 0) / RUNS).toFixed(2),
    avgStopOut: +(res.reduce((a, b) => a + b.stopOuts, 0) / RUNS).toFixed(3),
    layerHist: (() => { const h = {}; for (const x of res) h[x.maxLayer] = (h[x.maxLayer] ?? 0) + 1; return h; })(),
    peakDDPctP50: +q(res.map((x) => -x.peakDD * 100), 0.5).toFixed(2),
    peakDDPctP95: +q(res.map((x) => -x.peakDD * 100), 0.95).toFixed(2),
  };
}
fs.writeFileSync(path.join(DIR, 'montecarlo-2d.json'), JSON.stringify({ generatedAt: new Date().toISOString(), px: PX, runs: RUNS, minutes: 2880, out }, null, 1));
console.log(JSON.stringify(out, null, 1));
