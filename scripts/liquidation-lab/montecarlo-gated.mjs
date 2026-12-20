// 门控蒙特卡洛：对比"无条件"vs"爆仓/波动率门控"下的马丁期望
// 门控信号（全部可实时计算）：
//  G0 无门控（基线）
//  G1 RV1h >= P90（30d）
//  G2 强平代理 5m 强度 >= P99
//  G3 爆仓后回落：5m 强度 >= P99 且随后 30m RV 已从峰值回落 30%（"爆完之后的余波"）
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const bars = fs.readFileSync(path.join(DIR, 'BTC-USDT-SWAP_kline_1m_30d.ndjson'), 'utf8').trim().split('\n')
  .map((l) => { const a = JSON.parse(l); return Array.isArray(a) ? { ts: +a[0], o: +a[1], h: +a[2], l: +a[3], c: +a[4], vq: +a[7] } : a; });
const n = bars.length;
const ret = new Array(n).fill(0); for (let i = 1; i < n; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };

// 逐分钟信号
const rv1h = new Array(n).fill(NaN);
for (let i = 60; i < n; i++) rv1h[i] = sd(ret.slice(i - 60, i)) * 100;
const rvP90 = q(rv1h.filter(Number.isFinite), 0.9);
// 5m 代理强度
const forced5 = new Array(n).fill(NaN);
for (let i = 5; i < n; i++) { let s = 0; for (let k = i - 5; k < i; k++) s += bars[k].vq * Math.abs(ret[k]); forced5[i] = s; }
const forcedP99 = q(forced5.filter(Number.isFinite), 0.99);
const forcedSeries = forced5.filter(Number.isFinite);
const forcedRolling = (i) => { // 过去 12 个 5m 的最大强度
  let m = 0; for (let k = Math.max(5, i - 60); k <= i; k += 5) m = Math.max(m, forced5[k] || 0); return m; };

const gates = {
  G0: () => true,
  G1: (i) => rv1h[i] >= rvP90,
  G2: (i) => forced5[i] >= forcedP99,
  G3: (i) => forcedRolling(i) >= forcedP99 && rv1h[i] < rv1h[Math.max(0, i - 30)] * 0.7,
};

const PX = bars[n - 1].c;
const EQ = 1000, FEE = 0.0005, MMR = 0.005;
const P = { id: 'P2', capPct: 8, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5 };
const capUsd = EQ * P.capPct / 100;
const geom = Array.from({ length: P.L }, (_, i) => P.scale ** i);
const first = (capUsd * P.lev) / geom.reduce((a, b) => a + b, 0);
const notionals = geom.map((x) => first * x);
const margins = notionals.map((x) => x / P.lev);

let s0 = 2463534242, s1 = 123456789, s2 = 987654321, s3 = 456789123;
const rnd = () => { const t = s0 ^ (s0 << 11); s0 = s1; s1 = s2; s2 = s3; s3 = (s3 ^ (s3 >>> 19)) ^ (t ^ (t >>> 8)); return (s3 >>> 0) / 4294967296; };

function run(gateFn, gateName, minutes, startIdx) {
  let state = 'idle', layers = 0, filledNotional = 0, filledMargin = 0, avgEntry = 0, entry = 0;
  let realized = 0, rounds = 0, tp = 0, stop = 0, liq = 0, maxLayer = 0, peakDD = 0, blocked = 0;
  let px = PX;
  const trig = Array.from({ length: P.L }, (_, i) => 0);
  for (let t = 0; t < minutes; t++) {
    const idx = (startIdx + t) % (n - 2);
    px = px * Math.exp(ret[idx + 1]);
    if (state === 'idle') {
      if (!gateFn(idx)) { blocked++; continue; }
      state = 'long'; layers = 1; entry = px; avgEntry = px; filledNotional = notionals[0]; filledMargin = margins[0];
      for (let k = 0; k < P.L; k++) trig[k] = entry * (1 - P.step / 100) ** k;
      maxLayer = Math.max(maxLayer, 1);
      continue;
    }
    const unreal = filledNotional * (px / avgEntry - 1);
    if (unreal / capUsd < peakDD) peakDD = unreal / capUsd;
    if (layers < P.L && px <= trig[layers]) {
      layers++; filledNotional += notionals[layers - 1]; filledMargin += margins[layers - 1];
      avgEntry = filledNotional / notionals.slice(0, layers).reduce((s, x, i) => s + x / trig[i], 0);
      maxLayer = Math.max(maxLayer, layers); continue;
    }
    const tpPx = avgEntry * (1 + P.tp / 100);
    if (px >= tpPx) { realized += filledNotional * (P.tp / 100) - filledNotional * FEE * 2; rounds++; tp++; state = 'idle'; continue; }
    const liqPx = avgEntry * (1 - 1 / P.lev + MMR);
    if (px <= liqPx) { realized -= filledMargin; liq++; rounds++; state = 'idle'; continue; }
    if (unreal / capUsd <= -0.12) { realized += unreal - filledNotional * FEE * 2; rounds++; stop++; state = 'idle'; continue; }
  }
  return { realized, rounds, tp, stop, liq, maxLayer, peakDD: -peakDD * 100, blocked };
}

const RUNS = 900, MIN = 2880;
const out = {};
for (const [name, fn] of Object.entries(gates)) {
  const res = [];
  for (let r = 0; r < RUNS; r++) res.push(run(fn, name, MIN, Math.floor(rnd() * (n - MIN - 10))));
  const fin = res.map((x) => x.realized);
  out[name] = {
    meanPnl: +(fin.reduce((a, b) => a + b, 0) / RUNS).toFixed(2),
    medianPnl: +q(fin, 0.5).toFixed(2), p05: +q(fin, 0.05).toFixed(2),
    lossProb: +(fin.filter((x) => x < 0).length / RUNS).toFixed(3),
    ruinProb: +(res.filter((x) => x.liq > 0).length / RUNS).toFixed(3),
    avgRounds: +(res.reduce((a, b) => a + b.rounds, 0) / RUNS).toFixed(2),
    tpRate: +(res.reduce((a, b) => a + b.tp, 0) / RUNS).toFixed(2),
    stopRate: +(res.reduce((a, b) => a + b.stop, 0) / RUNS).toFixed(2),
    avgLayer: +(res.reduce((a, b) => a + b.maxLayer, 0) / RUNS).toFixed(2),
    peakDDP95: +q(res.map((x) => x.peakDD), 0.95).toFixed(1),
    blockedPct: +(res.reduce((a, b) => a + b.blocked, 0) / RUNS / MIN * 100).toFixed(1),
  };
}
fs.writeFileSync(path.join(DIR, 'montecarlo-gated.json'), JSON.stringify({ generatedAt: new Date().toISOString(), rvP90: +rvP90.toFixed(3), forcedP99: Math.round(forcedP99), out }, null, 1));
console.log(JSON.stringify(out, null, 1));
