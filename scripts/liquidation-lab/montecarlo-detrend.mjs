// 去趋势公平性检验：原路径(强下跌) / 零漂移路径 / 多空双向，检验"马丁劣势"是否只是趋势偏差
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const bars = fs.readFileSync(path.join(DIR, 'BTC-USDT-SWAP_kline_1m_30d.ndjson'), 'utf8').trim().split('\n')
  .map((l) => { const a = JSON.parse(l); return Array.isArray(a) ? { ts: +a[0], o: +a[1], h: +a[2], l: +a[3], c: +a[4], vq: +a[7] } : a; });
const n = bars.length;
const ret = new Array(n).fill(0); for (let i = 1; i < n; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const mu = mean(ret.slice(1));
const drift30d = bars[n - 1].c / bars[0].c - 1;

const PX = bars[n - 1].c, EQ = 1000, FEE = 0.0005, MMR = 0.005;
const P = { capPct: 8, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5 };
const capUsd = EQ * P.capPct / 100;
const geom = Array.from({ length: P.L }, (_, i) => P.scale ** i);
const first = (capUsd * P.lev) / geom.reduce((a, b) => a + b, 0);
const notionals = geom.map((x) => first * x);
const margins = notionals.map((x) => x / P.lev);

let s0 = 2463534242, s1 = 123456789, s2 = 987654321, s3 = 456789123;
const rnd = () => { const t = s0 ^ (s0 << 11); s0 = s1; s1 = s2; s2 = s3; s3 = (s3 ^ (s3 >>> 19)) ^ (t ^ (t >>> 8)); return (s3 >>> 0) / 4294967296; };

// dir=1 做多下跌加仓；dir=-1 做空上涨加仓（镜像）
function sim(dir, detrend, minutes, startIdx) {
  let state = 'idle', layers = 0, filledN = 0, filledM = 0, avgEntry = 0, entry = 0;
  let realized = 0, rounds = 0, tp = 0, stop = 0, liq = 0, peakDD = 0, maxLayer = 0;
  let px = PX; const trig = new Array(P.L).fill(0);
  for (let t = 0; t < minutes; t++) {
    const idx = (startIdx + t) % (n - 2);
    const r = detrend ? (ret[idx + 1] - mu) : ret[idx + 1];
    px = px * Math.exp(r * dir);
    if (state === 'idle') { state = 'long'; layers = 1; entry = px; avgEntry = px; filledN = notionals[0]; filledM = margins[0];
      for (let k = 0; k < P.L; k++) trig[k] = entry * (1 - P.step / 100) ** k; maxLayer = 1; continue; }
    const unreal = filledN * (px / avgEntry - 1);
    if (unreal / capUsd < peakDD) peakDD = unreal / capUsd;
    if (layers < P.L && px <= trig[layers]) { layers++; filledN += notionals[layers - 1]; filledM += margins[layers - 1];
      avgEntry = filledN / notionals.slice(0, layers).reduce((s, x, i) => s + x / trig[i], 0); maxLayer = Math.max(maxLayer, layers); continue; }
    if (px >= avgEntry * (1 + P.tp / 100)) { realized += filledN * (P.tp / 100) - filledN * FEE * 2; rounds++; tp++; state = 'idle'; continue; }
    if (px <= avgEntry * (1 - 1 / P.lev + MMR)) { realized -= filledM; liq++; rounds++; state = 'idle'; continue; }
    if (unreal / capUsd <= -0.12) { realized += unreal - filledN * FEE * 2; rounds++; stop++; state = 'idle'; continue; }
  }
  if (state === 'long') { realized += filledN * (px / avgEntry - 1) - filledN * FEE; }
  return { realized, rounds, tp, stop, liq, maxLayer, peakDD: -peakDD * 100 };
}
// 单次
function simSingle(dir, detrend, minutes, startIdx) {
  let state = 'idle', entry = 0, realized = 0, rounds = 0, tp = 0, stop = 0, peakDD = 0;
  let px = PX; const not = notionals[0];
  for (let t = 0; t < minutes; t++) {
    const idx = (startIdx + t) % (n - 2);
    const r = detrend ? (ret[idx + 1] - mu) : ret[idx + 1];
    px = px * Math.exp(r * dir);
    if (state === 'idle') { state = 'long'; entry = px; continue; }
    const unreal = not * (px / entry - 1);
    if (unreal / capUsd < peakDD) peakDD = unreal / capUsd;
    if (px >= entry * (1 + P.tp / 100)) { realized += not * (P.tp / 100) - not * FEE * 2; rounds++; tp++; state = 'idle'; continue; }
    if (unreal / capUsd <= -0.12) { realized += unreal - not * FEE * 2; rounds++; stop++; state = 'idle'; continue; }
  }
  if (state === 'long') realized += not * (px / entry - 1) - not * FEE;
  return { realized, rounds, tp, stop, peakDD };
}

const RUNS = 900, MIN = 2880;
const out = [];
for (const dir of [1, -1]) for (const detrend of [false, true]) {
  const mm = [], sm = [];
  for (let r = 0; r < RUNS; r++) { const st = Math.floor(rnd() * (n - MIN - 10)); mm.push(sim(dir, detrend, MIN, st)); sm.push(simSingle(dir, detrend, MIN, st)); }
  const pk = (arr) => { const f = arr.map((x) => x.realized); return {
    mean: +(f.reduce((a, b) => a + b, 0) / RUNS).toFixed(2), med: +q(f, 0.5).toFixed(2), p05: +q(f, 0.05).toFixed(2),
    lossProb: +(f.filter((x) => x < 0).length / RUNS).toFixed(3), rounds: +(arr.reduce((a, b) => a + b.rounds, 0) / RUNS).toFixed(2),
    tp: +(arr.reduce((a, b) => a + a.tp, 0) / RUNS).toFixed(2), liq: +(arr.filter((x) => x.liq > 0).length / RUNS).toFixed(3) }; };
  out.push({ dir: dir > 0 ? 'long' : 'short', detrend, martingale: { ...pk(mm), layers: +(mm.reduce((a, b) => a + b.maxLayer, 0) / RUNS).toFixed(2), dd95: +q(mm.map((x) => x.peakDD), 0.95).toFixed(1) }, single: { ...pk(sm), dd95: +q(sm.map((x) => x.peakDD), 0.95).toFixed(1) } });
}
const meta = { generatedAt: new Date().toISOString(), pxStart: bars[0].c, pxEnd: bars[n - 1].c, drift30dPct: +(drift30d * 100).toFixed(1), muPerMinPct: +(mu * 100).toFixed(5), out };
fs.writeFileSync(path.join(DIR, 'montecarlo-detrend.json'), JSON.stringify(meta, null, 1));
console.log(JSON.stringify(meta, null, 1));
