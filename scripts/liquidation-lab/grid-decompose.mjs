// 决定性实验：把「止盈收割」与「期末强平库存」分开记账，并对整条参数空间做滚动扫描。
// 记账修正：此前 gridProfit 把期末强制平仓的库存亏损也算了进去，导致「网格到底赚不赚钱」被掩盖。
// 本脚本分开记 tpProfit（只含止盈平仓、已扣费）与 exitPnl（窗口末强制平仓、已扣费）。
// 运行：node scripts/liquidation-lab/grid-decompose.mjs
import fs from 'node:fs';
import path from 'node:path';
const RPT = path.resolve('reports/liquidation-lab');
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));
const r4 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(4));
const FEE = 0.0005, EQ = 100;
const COINS = { BTC: { f: 'BTC-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.01, lot: 0.01 },
                ETH: { f: 'ETH-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.1, lot: 0.01 } };
const STRIDE = 45;
const HORIZONS = [360, 1440, 2880];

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

function solve(cfg, spec, px) {
  const per = spec.ctVal * px, capUsd = (EQ * cfg.capPct) / 100, budget = (capUsd * cfg.lev) / 2;
  const w = Array.from({ length: cfg.L }, (_, i) => cfg.scale ** i), W = w.reduce((a, b) => a + b, 0);
  let lots = [Math.max(spec.lot, Math.floor((budget / W) / per / spec.lot) * spec.lot)];
  for (let i = 1; i < cfg.L; i++) lots.push(Math.max(spec.lot, Math.ceil(lots[0] * w[i] / spec.lot - 1e-9) * spec.lot));
  lots = lots.map((x) => +x.toFixed(2));
  let ns = lots.map((l) => +(l * per).toFixed(4));
  let margin = (2 * ns.reduce((a, b) => a + b, 0)) / cfg.lev, filled = ns.length;
  while (margin > capUsd + 1e-9 && filled > 1) { filled--; ns = ns.slice(0, filled); margin = (2 * ns.reduce((a, b) => a + b, 0)) / cfg.lev; }
  return { capUsd, ns, filled, margin, fits: margin <= capUsd + 1e-9 };
}

function sim(bars, start, cfg, s, horizon) {
  const stopUsd = (cfg.stopPct / 100) * s.capUsd, tp = cfg.tp / 100, step = cfg.step / 100;
  const end = Math.min(bars.length, start + horizon), p0 = bars[start].c;
  const mk = (px, dir) => ({ dir, base: px, qty: s.ns[0] / px, not: s.ns[0], k: 1, rounds: 0 });
  const Lo = mk(p0, 1), Sh = mk(p0, -1);
  let tpProfit = 0, exitPnl = 0, tpCount = 0, stopCount = 0, peakM = 0, maxLayer = 1, stopped = false, stuckMin = 0, feePaid = 0;
  const mtm = (d, px) => d.not ? (d.dir === 1 ? d.not * (px / (d.not / d.qty) - 1) : d.not * (1 - px / (d.not / d.qty))) : 0;
  const takeTp = (d, px) => {
    if (!d.not) return;
    const gross = mtm(d, px), fee = d.not * FEE * 2;
    tpProfit += gross - fee; feePaid += fee; tpCount++;
    d.not = 0; d.qty = 0; d.k = 0;
  };
  const forceExit = (d, px) => {
    if (!d.not) return;
    const gross = mtm(d, px), fee = d.not * FEE * 2;
    exitPnl += gross - fee; feePaid += fee;
    d.not = 0; d.qty = 0; d.k = 0;
  };
  const reopen = (d, px) => { d.base = px; d.qty = s.ns[0] / px; d.not = s.ns[0]; d.k = 1; d.rounds++; };
  for (let i = start + 1; i < end; i++) {
    const b = bars[i];
    for (const d of [Lo, Sh]) {
      while (d.not > 0 && d.k < s.filled) {
        const trig = d.base * (d.dir === 1 ? (1 - step) ** d.k : (1 + step) ** d.k);
        if (!(d.dir === 1 ? b.l <= trig : b.h >= trig)) break;
        d.qty += s.ns[d.k] / trig; d.not += s.ns[d.k]; d.k++;
      }
    }
    if (Lo.not > 0) { const a = Lo.not / Lo.qty; if (b.h >= a * (1 + tp)) { takeTp(Lo, a * (1 + tp)); reopen(Lo, a * (1 + tp)); } }
    if (Sh.not > 0) { const a = Sh.not / Sh.qty; if (b.l <= a * (1 - tp)) { takeTp(Sh, a * (1 - tp)); reopen(Sh, a * (1 - tp)); } }
    maxLayer = Math.max(maxLayer, Lo.k || 0, Sh.k || 0);
    if (Lo.k >= s.filled && Lo.not > 0) stuckMin++;
    if (Sh.k >= s.filled && Sh.not > 0) stuckMin++;
    const m = (Lo.not + Sh.not) / cfg.lev; if (m > peakM) peakM = m;
    if (tpProfit + exitPnl + mtm(Lo, b.c) + mtm(Sh, b.c) <= -stopUsd) { forceExit(Lo, b.c); forceExit(Sh, b.c); stopped = true; stopCount++; break; }
  }
  const c = bars[end - 1].c;
  forceExit(Lo, c); forceExit(Sh, c);
  return { pnl: tpProfit + exitPnl, tpProfit, exitPnl, tpCount, stopped, stopCount, peakM, maxLayer, feePaid, stuckMin,
    rounds: Lo.rounds + Sh.rounds };
}

function agg(rows) {
  if (rows.length < 8) return { n: rows.length, note: 'too few' };
  const p = rows.map((r) => r.pnl), mu = mean(p);
  const sd = Math.sqrt(mean(p.map((x) => (x - mu) ** 2))), se = sd / Math.sqrt(p.length);
  return { n: rows.length, mean: r4(mu), median: r4(pct(p, 50)), p05: r4(pct(p, 5)), min: r4(Math.min(...p)), max: r4(Math.max(...p)),
    ci: [r4(mu - 1.96 * se), r4(mu + 1.96 * se)], sig: mu - 1.96 * se > 0 ? 'POS' : mu + 1.96 * se < 0 ? 'NEG' : 'ns',
    lossProb: r4(rows.filter((r) => r.pnl < 0).length / rows.length),
    stopRate: r4(rows.filter((r) => r.stopped).length / rows.length),
    tpProfit: r4(mean(rows.map((r) => r.tpProfit))), exitPnl: r4(mean(rows.map((r) => r.exitPnl))),
    tpCount: r3(mean(rows.map((r) => r.tpCount))), fee: r4(mean(rows.map((r) => r.feePaid))),
    layer: r3(mean(rows.map((r) => r.maxLayer))), rounds: r3(mean(rows.map((r) => r.rounds))),
    peakM: r2(Math.max(...rows.map((r) => r.peakM))),
    stuckRate: r4(rows.filter((r) => r.stuckMin > 0).length / rows.length) };
}

const SWEEP = [];
for (const capPct of [20, 30, 45])
  for (const Lc of [2, 3, 4])
    for (const step of [1.5, 2.0, 3.0, 4.0])
      for (const tp of [0.8, 1.0, 1.5, 2.0])
        SWEEP.push({ capPct, L: Lc, step, scale: 1.4, tp, lev: 5, stopPct: 12 });

const out = { generatedAt: new Date().toISOString(), eq: EQ, stride: STRIDE, horizons: HORIZONS, sweepSize: SWEEP.length, coins: {} };
for (const [coin, spec] of Object.entries(COINS)) {
  const bars = load(path.join(RPT, spec.f));
  const px = bars[bars.length - 1].c;
  const maxH = Math.max(...HORIZONS);
  const starts = [];
  for (let i = 400; i < bars.length - maxH - 1; i += STRIDE) starts.push(i);
  const res = { lastPx: px, starts: starts.length, sweep: [], baseline: [] };
  const BASE = { capPct: 30, L: 3, step: 3.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 };
  if (true) {
    const s = solve(BASE, spec, px);
    for (const h of HORIZONS) res.baseline.push({ horizon: h, sizing: { n1: r2(s.ns[0]), margin: r2(s.margin), filled: s.filled, ns: s.ns.map(r2) }, ...agg(starts.map((i) => sim(bars, i, BASE, s, h))) });
  }
  for (const cfg of SWEEP) {
    const s = solve(cfg, spec, px);
    if (!s.fits || s.ns.length < 2) { res.sweep.push({ ...cfg, INFEASIBLE: true }); continue; }
    const row = { capPct: cfg.capPct, L: cfg.L, step: cfg.step, tp: cfg.tp, stopPct: cfg.stopPct,
      n1: r2(s.ns[0]), margin: r2(s.margin), filled: s.filled, byHorizon: {} };
    for (const h of HORIZONS) {
      const rows = starts.map((i) => sim(bars, i, cfg, s, h));
      const a = agg(rows);
      row.byHorizon[h] = { mean: a.mean, ci: a.ci, sig: a.sig, lossProb: a.lossProb, tpProfit: a.tpProfit, exitPnl: a.exitPnl, tpCount: a.tpCount, worst: a.min, stuckRate: a.stuckRate };
    }
    res.sweep.push(row);
  }
  out.coins[coin] = res;
}
fs.writeFileSync(path.join(RPT, 'grid-decompose.json'), JSON.stringify(out, null, 1));

for (const [coin, res] of Object.entries(out.coins)) {
  console.log(`\n########## ${coin} lastPx=${res.lastPx} 滚动起点 ${res.starts}`);
  console.log('\n--- 基准配置 cap30 / L3 / step3 / tp1.5 的记账分解 ---');
  for (const b of res.baseline) {
    if (b.note) continue;
    console.log(`  ${String(b.horizon).padStart(4)}m n=$${b.n} 均值 ${String(b.mean).padStart(8)} 中位 ${String(b.median).padStart(8)} P05 ${String(b.p05).padStart(8)} worst ${String(b.min).padStart(8)} ${b.sig}`);
    console.log(`        止盈收割 ${String(b.tpProfit).padStart(8)} (${b.tpCount} 次) | 期末强平 ${String(b.exitPnl).padStart(8)} | 手续费 ${b.fee} | 亏损率 ${b.lossProb} 熔断率 ${b.stopRate} 卡层率 ${b.stuckRate}`);
  }
  const feas = res.sweep.filter((g) => !g.INFEASIBLE);
  console.log(`\n--- 参数空间 ${res.sweep.length} 组，可行 ${feas.length} ---`);
  for (const h of HORIZONS) {
    const pos = feas.filter((g) => g.byHorizon[h].sig === 'POS');
    const neg = feas.filter((g) => g.byHorizon[h].sig === 'NEG');
    const ns = feas.filter((g) => g.byHorizon[h].sig === 'ns');
    const best = feas.slice().sort((a, b2) => b2.byHorizon[h].mean - a.byHorizon[h].mean)[0];
    console.log(`  ${String(h).padStart(4)}m: POS ${String(pos.length).padStart(3)} / NEG ${String(neg.length).padStart(3)} / ns ${String(ns.length).padStart(3)}  | 最好 cap${best.capPct} L${best.L} s${best.step} tp${best.tp} -> ${best.byHorizon[h].mean} CI[${best.byHorizon[h].ci}]`);
    if (pos.length) {
      console.log(`        显著为正的组合:`);
      for (const g of pos.slice(0, 6)) console.log(`          cap${g.capPct} L${g.L} s${g.step} tp${g.tp}: ${g.byHorizon[h].mean} CI[${g.byHorizon[h].ci}] 止盈 ${g.byHorizon[h].tpProfit} / 强平 ${g.byHorizon[h].exitPnl} 亏损率 ${g.byHorizon[h].lossProb} worst ${g.byHorizon[h].worst}`);
    }
  }
  // 三窗口同时为正的组合
  const robust = feas.filter((g) => HORIZONS.every((h) => g.byHorizon[h].mean > 0));
  const robustSig = feasible3(feas, HORIZONS);
  function feasible3(f, hs) { return f.filter((g) => hs.every((h) => g.byHorizon[h].sig === 'POS')); }
  console.log(`\n  三窗口均值全为正: ${robust.length}/${feas.length}；三窗口统计显著全为正: ${robustSig.length}/${feas.length}`);
  if (robust.length) for (const g of robust.slice(0, 8)) console.log(`    cap${g.capPct} L${g.L} s${g.step} tp${g.tp}: 360m ${g.byHorizon[360].mean} / 1440m ${g.byHorizon[1440].mean} / 2880m ${g.byHorizon[2880].mean}`);
  console.log(`\n  止盈收割部分为正的组合数: 360m ${feas.filter((g) => g.byHorizon[360].tpProfit > 0).length} / 1440m ${feas.filter((g) => g.byHorizon[1440].tpProfit > 0).length} / 2880m ${feas.filter((g) => g.byHorizon[2880].tpProfit > 0).length}`);
}