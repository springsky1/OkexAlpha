// 双向网格马丁：参数扫描 + 事件定义放宽（提高样本量）+ 与单层单次对照。
// 口径：BTC 1 张=$443.5 / lot 0.01 张=$4.435；ETH 1 张=$139.34 / lot 0.01 张=$1.393。
// 运行：node scripts/liquidation-lab/grid-sweep-v2.mjs
import fs from 'node:fs';
import path from 'node:path';
const RPT = path.resolve('reports/liquidation-lab');
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));
const r4 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(4));
const FEE = 0.0005, EQ = 100, MMR = 0.005;
const HORIZON = 120, MAX_ROUNDS = 10;
const COINS = { BTC: { f: 'BTC-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.01, lot: 0.01 },
                ETH: { f: 'ETH-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.1, lot: 0.01 } };

function load(fp) {
  const out = [];
  for (const line of fs.readFileSync(fp, 'utf8').split('\n')) {
    const s = line.trim(); if (!s) continue;
    let a; try { a = JSON.parse(s); } catch { continue; }
    if (Array.isArray(a)) out.push({ ts: +a[0], o: +a[1], h: +a[2], l: +a[3], c: +a[4], vq: +(a[7] ?? a[6] ?? 0) });
    else out.push({ ts: +a.ts, o: +a.o, h: +a.h, l: +a.l, c: +a.c, vq: +(a.vq ?? 0) });
  }
  return out.sort((x, y) => x.ts - y.ts);
}
const pct = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return NaN;
  return s[Math.min(s.length - 1, Math.max(0, Math.round((p / 100) * (s.length - 1))))]; };
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;

function signals(bars) {
  const n = bars.length, ret = new Float64Array(n);
  for (let i = 1; i < n; i++) ret[i] = bars[i].c / bars[i - 1].c - 1;
  const rv = new Float64Array(n).fill(NaN), vr = new Float64Array(n).fill(NaN);
  for (let i = 60; i < n; i++) {
    let s = 0, s2 = 0, w = [];
    for (let j = i - 59; j <= i; j++) { s += ret[j]; s2 += ret[j] * ret[j]; w.push(bars[j].vq); }
    const m = s / 60; rv[i] = Math.sqrt(Math.max(0, s2 / 60 - m * m)) * 100;
    const md = pct(w, 50); vr[i] = md > 0 ? bars[i].vq / md : NaN;
  }
  const absR = []; for (let i = 60; i < n; i++) absR.push(Math.abs(ret[i]) * 100);
  return { n, ret, rv, vr, absR };
}

function solve(cfg, spec, px) {
  const per = spec.ctVal * px;
  const capUsd = (EQ * cfg.capPct) / 100;
  const budget = (capUsd * cfg.lev) / 2;
  const w = Array.from({ length: cfg.L }, (_, i) => cfg.scale ** i);
  const W = w.reduce((a, b) => a + b, 0);
  const n1Ideal = budget / W;
  let lots = [Math.max(spec.lot, Math.floor(n1Ideal / per / spec.lot) * spec.lot)];
  for (let i = 1; i < cfg.L; i++) lots.push(Math.max(spec.lot, Math.ceil(lots[0] * w[i] / spec.lot - 1e-9) * spec.lot));
  lots = lots.map((x) => +x.toFixed(2));
  let ns = lots.map((l) => +(l * per).toFixed(4));
  let margin = (2 * ns.reduce((a, b) => a + b, 0)) / cfg.lev, filled = ns.length;
  while (margin > capUsd + 1e-9 && filled > 1) { filled--; ns = ns.slice(0, filled); margin = (2 * ns.reduce((a, b) => a + b, 0)) / cfg.lev; }
  return { capUsd, per, ns, filled, margin, fits: margin <= capUsd + 1e-9,
    n1Ideal: r2(n1Ideal), quantErrPct: r2((ns[0] / n1Ideal - 1) * 100) };
}

function sim(bars, start, cfg, s) {
  const stopUsd = (cfg.stopPct / 100) * s.capUsd, tp = cfg.tp / 100, step = cfg.step / 100;
  const end = Math.min(bars.length, start + HORIZON), p0 = bars[start].c;
  const mk = (px, dir) => ({ dir, base: px, qty: s.ns[0] / px, not: s.ns[0], k: 1, rounds: 0 });
  const L = mk(p0, 1), S = mk(p0, -1);
  let realized = 0, peakM = 0, maxLayer = 1, stopped = false;
  const mtm = (d, px) => d.not ? (d.dir === 1 ? d.not * (px / (d.not / d.qty) - 1) : d.not * (1 - px / (d.not / d.qty))) : 0;
  const close = (d, px) => { if (!d.not) return; realized += mtm(d, px) - d.not * FEE * 2; d.not = 0; d.qty = 0; d.k = 0; };
  const reopen = (d, px) => { d.base = px; d.qty = s.ns[0] / px; d.not = s.ns[0]; d.k = 1; d.rounds++; };
  for (let i = start + 1; i < end; i++) {
    const b = bars[i];
    for (const d of [L, S]) {
      while (d.not > 0 && d.k < s.filled) {
        const trig = d.base * (d.dir === 1 ? (1 - step) ** d.k : (1 + step) ** d.k);
        const hit = d.dir === 1 ? b.l <= trig : b.h >= trig;
        if (!hit) break;
        d.qty += s.ns[d.k] / trig; d.not += s.ns[d.k]; d.k++;
      }
    }
    if (L.not > 0) { const avg = L.not / L.qty; if (b.h >= avg * (1 + tp)) { close(L, avg * (1 + tp)); if (L.rounds < MAX_ROUNDS) reopen(L, avg * (1 + tp)); } }
    if (S.not > 0) { const avg = S.not / S.qty; if (b.l <= avg * (1 - tp)) { close(S, avg * (1 - tp)); if (S.rounds < MAX_ROUNDS) reopen(S, avg * (1 - tp)); } }
    maxLayer = Math.max(maxLayer, L.k || 0, S.k || 0);
    const m = (L.not + S.not) / cfg.lev; if (m > peakM) peakM = m;
    if (realized + mtm(L, b.c) + mtm(S, b.c) <= -stopUsd) { close(L, b.c); close(S, b.c); stopped = true; break; }
  }
  if (!stopped) { const c = bars[end - 1].c; close(L, c); close(S, c); }
  return { pnl: realized, stopped, peakM, maxLayer, rounds: L.rounds + S.rounds };
}

function agg(rows) {
  if (!rows.length) return null;
  const p = rows.map((r) => r.pnl), mu = mean(p);
  const sd = Math.sqrt(mean(p.map((x) => (x - mu) ** 2)));
  const se = sd / Math.sqrt(p.length);
  return { n: rows.length, mean: r4(mu), median: r4(pct(p, 50)), p05: r4(pct(p, 5)), p95: r4(pct(p, 95)),
    min: r4(Math.min(...p)), max: r4(Math.max(...p)),
    ci: [r4(mu - 1.96 * se), r4(mu + 1.96 * se)], sig: mu - 1.96 * se > 0 ? 'POS' : mu + 1.96 * se < 0 ? 'NEG' : 'ns',
    lossProb: r4(rows.filter((r) => r.pnl < 0).length / rows.length),
    stopRate: r4(rows.filter((r) => r.stopped).length / rows.length),
    rounds: r3(mean(rows.map((r) => r.rounds))), layer: r3(mean(rows.map((r) => r.maxLayer))),
    peakM: r2(Math.max(...rows.map((r) => r.peakM))) };
}

const SWEEP = [];
for (const capPct of [20, 30, 45])
  for (const Lc of [2, 3, 4])
    for (const step of [1.5, 2.0, 3.0, 4.0])
      for (const tp of [0.8, 1.0, 1.5, 2.0])
        SWEEP.push({ capPct, L: Lc, step, scale: 1.4, tp, lev: 5, stopPct: 12 });

// 事件定义三档（样本量递增）
const EVENT_SETS = [
  { id: 'E1', absP: 99.5, vrP: 99 },
  { id: 'E2', absP: 99.0, vrP: 95 },
  { id: 'E3', absP: 98.0, vrP: 90 },
];

const out = { generatedAt: new Date().toISOString(), horizonMin: HORIZON, eq: EQ, sweepSize: SWEEP.length, coins: {} };

for (const [coin, spec] of Object.entries(COINS)) {
  const bars = load(path.join(RPT, spec.f));
  const sg = signals(bars);
  const px = bars[bars.length - 1].c;
  const res = { lastPx: px, rv: { p50: r4(pct(Array.from(sg.rv).slice(60), 50)), p90: r4(pct(Array.from(sg.rv).slice(60), 90)) }, eventSets: {}, sweep: [] };

  for (const es of EVENT_SETS) {
    const absThr = pct(sg.absR, es.absP);
    const vrThr = pct(Array.from(sg.vr).slice(60), es.vrP);
    const ev = [];
    for (let i = 60; i < bars.length - HORIZON - 1; i++)
      if (Math.abs(sg.ret[i]) * 100 >= absThr && sg.vr[i] >= vrThr) ev.push(i);
    res.eventSets[es.id] = { absThrPct: r4(absThr), vrThr: r2(vrThr), n: ev.length };
    res.eventSets[es.id].idx = ev;
  }

  // 基准配置在小样本/大样本两档事件上的表现
  for (const es of EVENT_SETS) {
    const ev = res.eventSets[es.id].idx;
    for (const cfg of [
      { tag: 'A cap30 L3 s3 tp1.5', capPct: 30, L: 3, step: 3, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
      { tag: 'C cap30 L3 s3 tp1.0', capPct: 30, L: 3, step: 3, scale: 1.4, tp: 1.0, lev: 5, stopPct: 12 },
      { tag: 'F cap30 L2 s3 tp1.5', capPct: 30, L: 2, step: 3, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
      { tag: 'H cap45 L3 s3 tp1.5', capPct: 45, L: 3, step: 3, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
    ]) {
      const s = solve(cfg, spec, px);
      const rows = ev.filter((i) => i + 1 < bars.length).map((i) => sim(bars, i, cfg, s));
      res.sweep.push({ tag: cfg.tag, eventSet: es.id, ...cfg, sizing: { n1: r2(s.ns[0]), quantErrPct: s.quantErrPct, filled: s.filled, margin: r2(s.margin), fits: s.fits }, ...agg(rows) });
    }
  }

  // 全参数扫描（只跑 E1，基准事件）
  const ev1 = res.eventSets.E1.idx;
  const grid = [];
  for (const cfg of SWEEP) {
    const s = solve(cfg, spec, px);
    if (!s.fits || s.ns.length < 2) { grid.push({ ...cfg, sizing: { n1: r2(s.ns[0]), filled: s.filled, margin: r2(s.margin), fits: s.fits }, INFEASIBLE: true }); continue; }
    const rows = ev1.map((i) => sim(bars, i, cfg, s));
    const a = agg(rows);
    grid.push({ ...cfg, sizing: { n1: r2(s.ns[0]), filled: s.filled, margin: r2(s.margin), fits: s.fits }, mean: a.mean, ci: a.ci, sgn: a.sig, lossProb: a.lossProb, worst: a.min, layer: a.layer, rounds: a.rounds });
  }
  res.gridSweep = grid;
  out.coins[coin] = res;
}

fs.writeFileSync(path.join(RPT, 'grid-sweep-v2.json'), JSON.stringify(out, null, 1));

for (const [coin, res] of Object.entries(out.coins)) {
  console.log(`\n########## ${coin} lastPx=${res.lastPx} σ1m P50=${res.rv.p50} P90=${res.rv.p90}`);
  for (const [k, v] of Object.entries(res.eventSets)) console.log(`  ${k}: |r|>=${v.absThrPct}% 量比>=${v.vrThr} -> ${v.n} 个事件`);
  console.log('\n  --- 基准配置在不同事件定义下 ---');
  console.log('  tag                      set   n   mean     ci95              sig  loss  worst   层   轮');
  for (const s of res.sweep) {
    console.log(`  ${s.tag.padEnd(24)} ${s.eventSet} ${String(s.n).padStart(3)} ${String(s.mean).padStart(7)} [${String(s.ci[0]).padStart(7)},${String(s.ci[1]).padStart(6)}] ${String(s.sig).padEnd(3)} ${String(s.lossProb).padStart(5)} ${String(s.min).padStart(7)} ${String(s.layer).padStart(4)} ${s.rounds}`);
  }
  const feas = res.gridSweep.filter((g) => !g.INFEASIBLE);
  const inf = res.gridSweep.length - feas.length;
  console.log(`\n  --- 全扫描 ${res.gridSweep.length} 组，可行 ${feas.length}，不可行 ${inf} ---`);
  const sorted = feas.slice().sort((a, b) => b.mean - a.mean);
  console.log('  最好 8 组:');
  for (const g of sorted.slice(0, 8)) console.log(`    cap${g.capPct} L${g.L} s${g.step} tp${g.tp} -> mean ${g.mean} CI[${g.ci}] ${g.sgn} loss ${g.lossProb} worst ${g.worst} n1 $${g.sizing.n1} M $${g.sizing.margin}`);
  console.log('  最差 4 组:');
  for (const g of sorted.slice(-4)) console.log(`    cap${g.capPct} L${g.L} s${g.step} tp${g.tp} -> mean ${g.mean} CI[${g.ci}] ${g.sgn} loss ${g.lossProb} worst ${g.worst}`);
  const pos = feas.filter((g) => g.sgn === 'POS').length;
  console.log(`  显著为正(POS)的组: ${pos}/${feas.length}`);
}