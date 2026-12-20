// 分离"马丁结构"与"择时门控"的贡献：单次开仓（无加仓）vs 马丁，在相同门控下对比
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
const rv1h = new Array(n).fill(NaN); for (let i = 60; i < n; i++) rv1h[i] = sd(ret.slice(i - 60, i)) * 100;
const rvF = rv1h.filter(Number.isFinite);
const rvP = { p75: q(rvF, 0.75), p90: q(rvF, 0.9), p95: q(rvF, 0.95) };
const forced5 = new Array(n).fill(NaN); for (let i = 5; i < n; i++) { let s = 0; for (let k = i - 5; k < i; k++) s += bars[k].vq * Math.abs(ret[k]); forced5[i] = s; }
const fP99 = q(forced5.filter(Number.isFinite), 0.99);

const PX = bars[n - 1].c, EQ = 1000, FEE = 0.0005, MMR = 0.005;
const P = { capPct: 8, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5 };
const capUsd = EQ * P.capPct / 100;
const geom = Array.from({ length: P.L }, (_, i) => P.scale ** i);
const first = (capUsd * P.lev) / geom.reduce((a, b) => a + b, 0);
const notionals = geom.map((x) => first * x);
const margins = notionals.map((x) => x / P.lev);

let s0 = 2463534242, s1 = 123456789, s2 = 987654321, s3 = 456789123;
const rnd = () => { const t = s0 ^ (s0 << 11); s0 = s1; s1 = s2; s2 = s3; s3 = (s3 ^ (s3 >>> 19)) ^ (t ^ (t >>> 8)); return (s3 >>> 0) / 4294967296; };

// 单次开仓：同一套 tp/sl，不加仓，名义 = 首仓
function simSingle(gateFn, minutes, startIdx) {
  let state = 'idle', entry = 0, realized = 0, rounds = 0, tp = 0, stop = 0, blocked = 0, peakDD = 0;
  let px = PX;
  const not = notionals[0], mar = margins[0];
  for (let t = 0; t < minutes; t++) {
    const idx = (startIdx + t) % (n - 2);
    px = px * Math.exp(ret[idx + 1]);
    if (state === 'idle') { if (!gateFn(idx)) { blocked++; continue; } state = 'long'; entry = px; continue; }
    const unreal = not * (px / entry - 1);
    if (unreal / capUsd < peakDD) peakDD = unreal / capUsd;
    if (px >= entry * (1 + P.tp / 100)) { realized += not * (P.tp / 100) - not * FEE * 2; rounds++; tp++; state = 'idle'; continue; }
    if (unreal / capUsd <= -0.12) { realized += unreal - not * FEE * 2; rounds++; stop++; state = 'idle'; continue; }
  }
  if (state === 'long') { realized += not * (px / entry - 1) - not * FEE;
    if (not * (px / entry - 1) / capUsd < peakDD) peakDD = not * (px / entry - 1) / capUsd; }
  return { realized, rounds, tp, stop, blocked, peakDD: -peakDD * 100, open: state === 'long' ? 1 : 0 };
}
function simMart(gateFn, minutes, startIdx) {
  let state = 'idle', layers = 0, filledN = 0, filledM = 0, avgEntry = 0, entry = 0;
  let realized = 0, rounds = 0, tp = 0, stop = 0, liq = 0, peakDD = 0, blocked = 0, maxLayer = 0;
  let px = PX; const trig = new Array(P.L).fill(0);
  for (let t = 0; t < minutes; t++) {
    const idx = (startIdx + t) % (n - 2);
    px = px * Math.exp(ret[idx + 1]);
    if (state === 'idle') { if (!gateFn(idx)) { blocked++; continue; }
      state = 'long'; layers = 1; entry = px; avgEntry = px; filledN = notionals[0]; filledM = margins[0];
      for (let k = 0; k < P.L; k++) trig[k] = entry * (1 - P.step / 100) ** k; maxLayer = 1; continue; }
    const unreal = filledN * (px / avgEntry - 1);
    if (unreal / capUsd < peakDD) peakDD = unreal / capUsd;
    if (layers < P.L && px <= trig[layers]) { layers++; filledN += notionals[layers - 1]; filledM += margins[layers - 1];
      avgEntry = filledN / notionals.slice(0, layers).reduce((s, x, i) => s + x / trig[i], 0); maxLayer = Math.max(maxLayer, layers); continue; }
    if (px >= avgEntry * (1 + P.tp / 100)) { realized += filledN * (P.tp / 100) - filledN * FEE * 2; rounds++; tp++; state = 'idle'; continue; }
    const liqPx = avgEntry * (1 - 1 / P.lev + MMR);
    if (px <= liqPx) { realized -= filledM; liq++; rounds++; state = 'idle'; continue; }
    if (unreal / capUsd <= -0.12) { realized += unreal - filledN * FEE * 2; rounds++; stop++; state = 'idle'; continue; }
  }
  if (state === 'long') { realized += filledN * (px / avgEntry - 1) - filledN * FEE;
    if (filledN * (px / avgEntry - 1) / capUsd < peakDD) peakDD = filledN * (px / avgEntry - 1) / capUsd; }
  return { realized, rounds, tp, stop, liq, blocked, maxLayer, peakDD: -peakDD * 100, open: state === 'long' ? 1 : 0 };
}

const gates = {
  'G0 无门控': () => true,
  'G1 RV1h>=P75': (i) => rv1h[i] >= rvP.p75,
  'G1b RV1h>=P90': (i) => rv1h[i] >= rvP.p90,
  'G1c RV1h>=P95': (i) => rv1h[i] >= rvP.p95,
  'G2 强平代理>=P99': (i) => forced5[i] >= fP99,
};
const RUNS = 900, MIN = 2880;
const out = {};
for (const [name, fn] of Object.entries(gates)) {
  const sm = [], mm = [];
  for (let r = 0; r < RUNS; r++) { const st = Math.floor(rnd() * (n - MIN - 10)); sm.push(simSingle(fn, MIN, st)); mm.push(simMart(fn, MIN, st)); }
  const pack = (arr, extra) => { const f = arr.map((x) => x.realized); return {
    meanPnl: +(f.reduce((a, b) => a + b, 0) / RUNS).toFixed(2), medianPnl: +q(f, 0.5).toFixed(2), p05: +q(f, 0.05).toFixed(2),
    lossProb: +(f.filter((x) => x < 0).length / RUNS).toFixed(3), avgRounds: +(arr.reduce((a, b) => a + b.rounds, 0) / RUNS).toFixed(2),
    tpRate: +(arr.reduce((a, b) => a + b.tp, 0) / RUNS).toFixed(2), stopRate: +(arr.reduce((a, b) => a + b.stop, 0) / RUNS).toFixed(2),
    blockedPct: +(arr.reduce((a, b) => a + b.blocked, 0) / RUNS / MIN * 100).toFixed(1),
    peakDDP95: +q(arr.map((x) => x.peakDD), 0.95).toFixed(1), ...extra(arr) }; };
  out[name] = {
    single: pack(sm, () => ({})),
    martingale: pack(mm, (arr) => ({ ruinProb: +(arr.filter((x) => x.liq > 0).length / RUNS).toFixed(3), avgMaxLayer: +(arr.reduce((a, b) => a + b.maxLayer, 0) / RUNS).toFixed(2) })),
  };
}
fs.writeFileSync(path.join(DIR, 'montecarlo-variants.json'), JSON.stringify({ generatedAt: new Date().toISOString(), rvP, fP99: Math.round(fP99), RUNS, MIN, out }, null, 1));
console.log(JSON.stringify(out, null, 1));
