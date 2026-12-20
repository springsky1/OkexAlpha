// 决定性实验 3：绝对浮亏熔断的可达性与收益影响。
// 背景：早期方案用「12% × capUsd」作熔断线，但在 100 USDT + 3 层网格下满层浮亏只有 capUsd 的 2.2%，
// 该阈值永远打不到（等于没有熔断）。本脚本把熔断线改成 capUsd 的 20% / 30% / 50%，
// 并测它与卡层超时同时启用时的表现，回答「绝对熔断该设多少、到底会不会触发」。
// 运行：node scripts/liquidation-lab/grid-stopsweep.mjs
import fs from 'node:fs';
import path from 'node:path';
const RPT = path.resolve('reports/liquidation-lab');
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));
const r4 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(4));
const FEE = 0.0005, EQ = 100, STRIDE = 45;
const HORIZONS = [360, 1440, 2880];
const COINS = { BTC: { f: 'BTC-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.01, lot: 0.01 },
                ETH: { f: 'ETH-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.1, lot: 0.01 } };
const CFG = { capPct: 30, L: 3, step: 3, scale: 1.4, tp: 1.5, lev: 5 };
// 熔断线：capUsd 的百分比（12 是旧方案那条打不到的线，用于对照）
const VARIANTS = [
  { id: 'none',       stopPctOfCap: 0,  stuckTimeout: 0 },   // 不熔断
  { id: 's12',        stopPctOfCap: 12, stuckTimeout: 0 },   // 旧方案：永远打不到
  { id: 's20',        stopPctOfCap: 20, stuckTimeout: 0 },   // 本方案推荐 $6
  { id: 's30',        stopPctOfCap: 30, stuckTimeout: 0 },   // $9
  { id: 's50',        stopPctOfCap: 50, stuckTimeout: 0 },   // $15
  { id: 's20+to120',  stopPctOfCap: 20, stuckTimeout: 120 }, // 推荐组合
  { id: 's30+to120',  stopPctOfCap: 30, stuckTimeout: 120 },
];

function load(fp) {
  const out = [];
  for (const line of fs.readFileSync(fp, 'utf8').split('\n')) {
    const s = line.trim(); if (!s) continue;
    let a; try { a = JSON.parse(s); } catch { continue; }
    if (Array.isArray(a)) out.push({ ts: +a[0], o: +a[1], h: +a[2], l: +a[3], c: +a[4] });
    else out.push({ ts: +a.ts, o: +a.o, h: +a.h, l: +a.l, c: +a.c });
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
  return { capUsd, ns, filled, margin };
}

function sim(bars, start, cfg, s, horizon, opt) {
  const stopUsd = opt.stopPctOfCap > 0 ? (opt.stopPctOfCap / 100) * s.capUsd : Infinity;
  const tp = cfg.tp / 100, step = cfg.step / 100;
  const end = Math.min(bars.length, start + horizon), p0 = bars[start].c;
  const mk = (px, dir) => ({ dir, base: px, qty: s.ns[0] / px, not: s.ns[0], k: 1, rounds: 0, stuckSince: -1 });
  const Lo = mk(p0, 1), Sh = mk(p0, -1);
  let tpProfit = 0, exitPnl = 0, tpCount = 0, timeoutCount = 0, stopCount = 0, maxLayer = 1, feePaid = 0;
  let worstMtm = 0;
  const mtm = (d, px) => d.not ? (d.dir === 1 ? d.not * (px / (d.not / d.qty) - 1) : d.not * (1 - px / (d.not / d.qty))) : 0;
  const takeTp = (d, px) => { if (!d.not) return; const f = d.not * FEE * 2; tpProfit += mtm(d, px) - f; feePaid += f; tpCount++; d.not = 0; d.qty = 0; d.k = 0; d.stuckSince = -1; };
  const forceExit = (d, px) => { if (!d.not) return; const f = d.not * FEE * 2; exitPnl += mtm(d, px) - f; feePaid += f; d.not = 0; d.qty = 0; d.k = 0; d.stuckSince = -1; };
  const reopen = (d, px) => { d.base = px; d.qty = s.ns[0] / px; d.not = s.ns[0]; d.k = 1; d.rounds++; d.stuckSince = -1; };
  for (let i = start + 1; i < end; i++) {
    const b = bars[i];
    for (const d of [Lo, Sh]) {
      while (d.not > 0 && d.k < s.filled) {
        const trig = d.base * (d.dir === 1 ? (1 - step) ** d.k : (1 + step) ** d.k);
        if (!(d.dir === 1 ? b.l <= trig : b.h >= trig)) break;
        d.qty += s.ns[d.k] / trig; d.not += s.ns[d.k]; d.k++;
        if (d.k === s.filled) d.stuckSince = i;
      }
    }
    if (Lo.not > 0) { const a = Lo.not / Lo.qty; if (b.h >= a * (1 + tp)) { takeTp(Lo, a * (1 + tp)); reopen(Lo, a * (1 + tp)); } }
    if (Sh.not > 0) { const a = Sh.not / Sh.qty; if (b.l <= a * (1 - tp)) { takeTp(Sh, a * (1 - tp)); reopen(Sh, a * (1 - tp)); } }
    if (opt.stuckTimeout > 0) {
      for (const d of [Lo, Sh]) {
        if (d.not > 0 && d.stuckSince > 0 && i - d.stuckSince >= opt.stuckTimeout) { forceExit(d, b.c); reopen(d, b.c); timeoutCount++; }
      }
    }
    maxLayer = Math.max(maxLayer, Lo.k || 0, Sh.k || 0);
    const curMtm = mtm(Lo, b.c) + mtm(Sh, b.c);
    if (curMtm < worstMtm) worstMtm = curMtm;
    if (tpProfit + exitPnl + curMtm <= -stopUsd) { forceExit(Lo, b.c); forceExit(Sh, b.c); stopCount++; break; }
  }
  const c = bars[end - 1].c;
  forceExit(Lo, c); forceExit(Sh, c);
  return { pnl: tpProfit + exitPnl, tpProfit, exitPnl, tpCount, timeoutCount, stopped: stopCount > 0, stopCount, maxLayer, worstMtm };
}

function agg(rows) {
  const p = rows.map((r) => r.pnl), mu = mean(p);
  const sd = Math.sqrt(mean(p.map((x) => (x - mu) ** 2))), se = sd / Math.sqrt(p.length);
  return { n: rows.length, mean: r4(mu), median: r4(pct(p, 50)), p05: r4(pct(p, 5)), min: r4(Math.min(...p)),
    ci: [r4(mu - 1.96 * se), r4(mu + 1.96 * se)], sig: mu - 1.96 * se > 0 ? 'POS' : mu + 1.96 * se < 0 ? 'NEG' : 'ns',
    lossProb: r4(rows.filter((r) => r.pnl < 0).length / rows.length),
    stopRate: r4(rows.filter((r) => r.stopped).length / rows.length),
    tpProfit: r4(mean(rows.map((r) => r.tpProfit))), exitPnl: r4(mean(rows.map((r) => r.exitPnl))),
    tpCount: r3(mean(rows.map((r) => r.tpCount))), timeoutCount: r3(mean(rows.map((r) => r.timeoutCount))),
    layer: r3(mean(rows.map((r) => r.maxLayer))), worstMtm: r4(mean(rows.map((r) => r.worstMtm))) };
}

const out = { generatedAt: new Date().toISOString(), eq: EQ, cfg: CFG, stride: STRIDE, variants: VARIANTS, coins: {} };
for (const [coin, spec] of Object.entries(COINS)) {
  const bars = load(path.join(RPT, spec.f));
  const s = solve(CFG, spec, bars[bars.length - 1].c);
  const res = { spec: { ctVal: spec.ctVal, lot: spec.lot, px: bars[bars.length - 1].c, bars: bars.length }, sizing: { n1: r2(s.ns[0]), filled: s.filled, ns: s.ns.map(r2), margin: r2(s.margin), capUsd: s.capUsd }, rows: [], reach: {} };
  for (const v of VARIANTS) {
    for (const h of HORIZONS) {
      const rows = [];
      for (let st = 30; st + h < bars.length; st += STRIDE) rows.push(sim(bars, st, CFG, s, h, v));
      const a = agg(rows);
      res.rows.push({ variant: v.id, stopPctOfCap: v.stopPctOfCap, stopUsd: v.stopPctOfCap > 0 ? r2((v.stopPctOfCap / 100) * s.capUsd) : null, stuckTimeout: v.stuckTimeout, horizon: h, ...a });
      console.log(`${coin} ${v.id.padEnd(10)} h=${String(h).padStart(4)} mean=${String(a.mean).padStart(8)} ${a.sig.padEnd(3)} 熔断率=${a.stopRate} 超时=${a.timeoutCount} 收割=${a.tpProfit} 库存=${a.exitPnl} 最差浮动=${a.worstMtm}`);
    }
  }
  // 熔断可达性：需要多大的逆向行程才触发 stopPct
  const reach = {};
  for (const v of VARIANTS) {
    if (!v.stopPctOfCap) continue;
    const stopUsd = (v.stopPctOfCap / 100) * s.capUsd;
    // 满层浮亏 = 3 层两侧在满层触发价处的浮亏（此处用 solve 的 ns 与 step 复算）
    const step = CFG.step / 100, tx = s.ns.map((_, i) => 1 - step ** i);
    // 满层时（价格在最后一个多头触发价）两侧合计浮亏
    let Ln = 0, Lq = 0; for (let i = 0; i < s.filled; i++) { Ln += s.ns[i]; Lq += s.ns[i] * (1 - step ** i); }
    const pLast = s.ns.reduce((_, __, i) => i, 0);
    const trigLast = (1 - step) ** (s.filled - 1);
    let uL = 0, uS = 0;
    for (let i = 0; i < s.filled; i++) { const t = (1 - step) ** i; uL += s.ns[i] * (trigLast / t - 1); }
    // 空头单层在下跌中盈利：+n0*(1 - P/P0)
    uS = s.ns[0] * (1 - trigLast);
    const fullLayerLoss = Math.abs(uL + uS);
    // 再走 x% 才追上 stopUsd：净 delta(币) = 多头 Σn_i/P_i − 空头 n0/P0
    let netDelta = 0;
    for (let i = 0; i < s.filled; i++) netDelta += s.ns[i] / ((1 - step) ** i);
    netDelta -= s.ns[0] / 1;
    const pnlPerPct = (netDelta * trigLast * 0.01) || 1e-9;
    const extraPct = (stopUsd - fullLayerLoss) / pnlPerPct;
    reach[v.id] = { stopUsd: r2(stopUsd), fullLayerLossUsd: r2(-fullLayerLoss), altPct: r2((-fullLayerLoss / s.capUsd) * 100), extraMovePctNeeded: r2(extraPct) };
  }
  res.reach = reach;
  out.coins[coin] = res;
}
fs.writeFileSync(path.join(RPT, 'grid-stopsweep.json'), JSON.stringify(out, null, 1));
console.log('\nwrote grid-stopsweep.json');
for (const [c, r] of Object.entries(out.coins)) {
  console.log(`\n${c} 满层浮亏 ${JSON.stringify(r.reach)}`);
}
