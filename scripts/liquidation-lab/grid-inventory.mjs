// 决定性实验 2：库存侧的时间止损 + 趋势过滤，回答「收割利润能否覆盖库存损失」。
// 已确立的事实：止盈收割在所有参数、所有窗口上稳定为正；期末强平库存稳定为负且更大。
// 因此唯一的改进方向是压住库存损失。本脚本测三种机制：
//   T1 stuck-timeout：某侧卡满最外层超过 N 分钟后，平掉该侧并重新武装
//   T2 trend-filter：ER(30m) 高于阈值时，只保留与趋势同向的一侧（另一侧不挂）
//   T3 both
// 运行：node scripts/liquidation-lab/grid-inventory.mjs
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
  return { capUsd, ns, filled, margin };
}

// 预计算 ER，供趋势过滤用
function buildER(bars) {
  const n = bars.length, er = new Float64Array(n).fill(NaN);
  for (let i = 30; i < n; i++) {
    let sa = 0; for (let j = i - 29; j <= i; j++) sa += Math.abs(bars[j].c - bars[j - 1].c);
    er[i] = sa > 0 ? Math.abs(bars[i].c - bars[i - 30].c) / sa : 0;
  }
  return er;
}

function sim(bars, er, start, cfg, s, horizon, opt) {
  const stopUsd = (cfg.stopPct / 100) * s.capUsd, tp = cfg.tp / 100, step = cfg.step / 100;
  const end = Math.min(bars.length, start + horizon), p0 = bars[start].c;
  const mk = (px, dir) => ({ dir, base: px, qty: s.ns[0] / px, not: s.ns[0], k: 1, rounds: 0, stuckSince: -1, armed: true });
  const Lo = mk(p0, 1), Sh = mk(p0, -1);
  let tpProfit = 0, exitPnl = 0, tpCount = 0, timeoutCount = 0, peakM = 0, maxLayer = 1, stopped = false, feePaid = 0;
  let armedMin = 0, totalMin = 0;
  const mtm = (d, px) => d.not ? (d.dir === 1 ? d.not * (px / (d.not / d.qty) - 1) : d.not * (1 - px / (d.not / d.qty))) : 0;
  const takeTp = (d, px) => { if (!d.not) return; const f = d.not * FEE * 2; tpProfit += mtm(d, px) - f; feePaid += f; tpCount++; d.not = 0; d.qty = 0; d.k = 0; d.stuckSince = -1; };
  const forceExit = (d, px) => { if (!d.not) return; const f = d.not * FEE * 2; exitPnl += mtm(d, px) - f; feePaid += f; d.not = 0; d.qty = 0; d.k = 0; d.stuckSince = -1; };
  const reopen = (d, px) => { d.base = px; d.qty = s.ns[0] / px; d.not = s.ns[0]; d.k = 1; d.rounds++; d.stuckSince = -1; };
  for (let i = start + 1; i < end; i++) {
    const b = bars[i], minute = i - start;
    totalMin++;
    // 趋势过滤：ER 高时只保留顺势一侧
    if (opt.trendFilter > 0 && Number.isFinite(er[i])) {
      const slope = (bars[i].c - bars[Math.max(0, i - 30)].c) / bars[Math.max(0, i - 30)].c;
      if (er[i] >= opt.trendFilter) {
        if (slope < 0) { if (Sh.not > 0 && Sh.k === 1) forceExit(Sh, b.c); }
        else { if (Lo.not > 0 && Lo.k === 1) forceExit(Lo, b.c); }
      }
    }
    for (const d of [Lo, Sh]) {
      while (d.not > 0 && d.k < s.filled) {
        const trig = d.base * (d.dir === 1 ? (1 - step) ** d.k : (1 + step) ** d.k);
        if (!(d.dir === 1 ? b.l <= trig : b.h >= trig)) break;
        d.qty += s.ns[d.k] / trig; d.not += s.ns[d.k]; d.k++;
        if (d.k === s.filled) d.stuckSince = i;
      }
    }
    if (Lo.not > 0) { const a = Lo.not / Lo.qty; if (b.h >= a * (1 + tp)) { takeTp(Lo, a * (1 + tp)); reopen(Lo, a * (1 + tp)); armedMin += minute; } }
    if (Sh.not > 0) { const a = Sh.not / Sh.qty; if (b.l <= a * (1 - tp)) { takeTp(Sh, a * (1 - tp)); reopen(Sh, a * (1 - tp)); armedMin += minute; } }
    // 库存时间止损
    if (opt.stuckTimeout > 0) {
      for (const d of [Lo, Sh]) {
        if (d.not > 0 && d.stuckSince > 0 && i - d.stuckSince >= opt.stuckTimeout) {
          forceExit(d, b.c); reopen(d, b.c); timeoutCount++;
        }
      }
    }
    maxLayer = Math.max(maxLayer, Lo.k || 0, Sh.k || 0);
    const m = (Lo.not + Sh.not) / cfg.lev; if (m > peakM) peakM = m;
    if (tpProfit + exitPnl + mtm(Lo, b.c) + mtm(Sh, b.c) <= -stopUsd) { forceExit(Lo, b.c); forceExit(Sh, b.c); stopped = true; break; }
  }
  const c = bars[end - 1].c;
  forceExit(Lo, c); forceExit(Sh, c);
  return { pnl: tpProfit + exitPnl, tpProfit, exitPnl, tpCount, timeoutCount, stopped, peakM, maxLayer, feePaid,
    rounds: Lo.rounds + Sh.rounds, exposurePct: totalMin ? armedMin / totalMin : 0 };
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
    tpCount: r3(mean(rows.map((r) => r.tpCount))), timeoutCount: r3(mean(rows.map((r) => r.timeoutCount))),
    fee: r4(mean(rows.map((r) => r.feePaid))), layer: r3(mean(rows.map((r) => r.maxLayer))),
    peakM: r2(Math.max(...rows.map((r) => r.peakM))) };
}

const CFG = { capPct: 30, L: 3, step: 3.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 };
const VARIANTS = [
  { id: 'base', stuckTimeout: 0, trendFilter: 0 },
  { id: 'to120', stuckTimeout: 120, trendFilter: 0 },
  { id: 'to360', stuckTimeout: 360, trendFilter: 0 },
  { id: 'to1440', stuckTimeout: 1440, trendFilter: 0 },
  { id: 'tf0.30', stuckTimeout: 0, trendFilter: 0.30 },
  { id: 'tf0.45', stuckTimeout: 0, trendFilter: 0.45 },
  { id: 'to360+tf0.45', stuckTimeout: 360, trendFilter: 0.45 },
];

const out = { generatedAt: new Date().toISOString(), eq: EQ, cfg: CFG, stride: STRIDE, variants: VARIANTS, coins: {} };
for (const [coin, spec] of Object.entries(COINS)) {
  const bars = load(path.join(RPT, spec.f));
  const er = buildER(bars);
  const px = bars[bars.length - 1].c, s = solve(CFG, spec, px);
  const maxH = Math.max(...HORIZONS);
  const starts = []; for (let i = 400; i < bars.length - maxH - 1; i += STRIDE) starts.push(i);
  const res = { lastPx: px, starts: starts.length, sizing: { n1: r2(s.ns[0]), margin: r2(s.margin), filled: s.filled, ns: s.ns.map(r2) }, rows: [] };
  for (const v of VARIANTS) for (const h of HORIZONS) {
    const rows = starts.map((i) => sim(bars, er, i, CFG, s, h, v));
    res.rows.push({ variant: v.id, horizon: h, ...agg(rows) });
  }
  out.coins[coin] = res;
}
fs.writeFileSync(path.join(RPT, 'grid-inventory.json'), JSON.stringify(out, null, 1));

for (const [coin, res] of Object.entries(out.coins)) {
  console.log(`\n########## ${coin} lastPx=${res.lastPx} 起点 ${res.starts} n1=$${res.sizing.n1} 保证金 $${res.sizing.margin} 名义 ${res.sizing.ns}`);
  console.log('  variant         H      n     mean      med      p05     worst   CI95                sig loss  止盈收割  期末强平  止盈次 超时次  层');
  for (const r of res.rows) {
    if (r.note) continue;
    console.log(`  ${r.variant.padEnd(13)} ${String(r.horizon).padStart(5)}m ${String(r.n).padStart(4)} ${String(r.mean).padStart(8)} ${String(r.median).padStart(8)} ${String(r.p05).padStart(8)} ${String(r.min).padStart(8)}  [${String(r.ci[0]).padStart(7)},${String(r.ci[1]).padStart(6)}] ${r.sig.padEnd(3)} ${String(r.lossProb).padStart(5)} ${String(r.tpProfit).padStart(8)} ${String(r.exitPnl).padStart(8)} ${String(r.tpCount).padStart(6)} ${String(r.timeoutCount).padStart(6)} ${String(r.layer).padStart(4)}`);
  }
}