// 决定性检验：连续滚动窗口 + 去趋势 + 状态门控。
// 为什么必须做这一版：事件只有 46/75 个，任何门控都会把样本切到个位数；
// 而机器人是连续运行的，正确口径是「任意时点开一轮、跑满 H 分钟、窗口末强制平仓」的滚动样本。
// 同时做去趋势：30 天里 BTC 从 80692 跌到 44349（-45%），双向网格在单边趋势里必然被卡一侧，
// 必须把「趋势惩罚」和「波动收割」分开，否则分不清亏损来自策略缺陷还是行情方向。
// 运行：node scripts/liquidation-lab/grid-rolling.mjs
import fs from 'node:fs';
import path from 'node:path';
const RPT = path.resolve('reports/liquidation-lab');
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));
const r4 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(4));
const FEE = 0.0005, EQ = 100;
const COINS = { BTC: { f: 'BTC-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.01, lot: 0.01 },
                ETH: { f: 'ETH-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.1, lot: 0.01 } };
const CFG = { id: 'G-A', capPct: 30, L: 3, step: 3.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 };
const HORIZONS = [360, 1440, 2880];
const STRIDE = 30;   // 每 30 分钟起一个窗口（重叠但间隔独立）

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
  const n = bars.length, ret = new Float64Array(n), rv = new Float64Array(n).fill(NaN);
  const vr = new Float64Array(n).fill(NaN), er = new Float64Array(n).fill(NaN);
  for (let i = 1; i < n; i++) ret[i] = bars[i].c / bars[i - 1].c - 1;
  for (let i = 60; i < n; i++) {
    let s = 0, s2 = 0, w = [];
    for (let j = i - 59; j <= i; j++) { s += ret[j]; s2 += ret[j] * ret[j]; w.push(bars[j].vq); }
    const m = s / 60; rv[i] = Math.sqrt(Math.max(0, s2 / 60 - m * m)) * 100;
    const md = pct(w, 50); vr[i] = md > 0 ? bars[i].vq / md : NaN;
    if (i >= 30) { let sa = 0; for (let j = i - 29; j <= i; j++) sa += Math.abs(bars[j].c - bars[j - 1].c);
      er[i] = sa > 0 ? Math.abs(bars[i].c - bars[i - 30].c) / sa : 0; }
  }
  const absR = []; for (let i = 60; i < n; i++) absR.push(Math.abs(ret[i]) * 100);
  return { n, ret, rv, vr, er, absR };
}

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

function sim(bars, start, cfg, s, horizon) {
  const stopUsd = (cfg.stopPct / 100) * s.capUsd, tp = cfg.tp / 100, step = cfg.step / 100;
  const end = Math.min(bars.length, start + horizon), p0 = bars[start].c;
  const mk = (px, dir) => ({ dir, base: px, qty: s.ns[0] / px, not: s.ns[0], k: 1, rounds: 0 });
  const Lo = mk(p0, 1), Sh = mk(p0, -1);
  let realized = 0, peakM = 0, maxLayer = 1, stopped = false, stuck = 0, gridProfit = 0;
  const mtm = (d, px) => d.not ? (d.dir === 1 ? d.not * (px / (d.not / d.qty) - 1) : d.not * (1 - px / (d.not / d.qty))) : 0;
  const close = (d, px) => { if (!d.not) return; const p = mtm(d, px); realized += p - d.not * FEE * 2; gridProfit += p; d.not = 0; d.qty = 0; d.k = 0; };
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
    if (Lo.not > 0) { const a = Lo.not / Lo.qty; if (b.h >= a * (1 + tp)) { close(Lo, a * (1 + tp)); reopen(Lo, a * (1 + tp)); } }
    if (Sh.not > 0) { const a = Sh.not / Sh.qty; if (b.l <= a * (1 - tp)) { close(Sh, a * (1 - tp)); reopen(Sh, a * (1 - tp)); } }
    maxLayer = Math.max(maxLayer, Lo.k || 0, Sh.k || 0);
    if (Lo.k >= s.filled && Lo.not > 0) stuck += 1;
    const m = (Lo.not + Sh.not) / cfg.lev; if (m > peakM) peakM = m;
    if (realized + mtm(Lo, b.c) + mtm(Sh, b.c) <= -stopUsd) { close(Lo, b.c); close(Sh, b.c); stopped = true; break; }
  }
  const c = bars[end - 1].c;
  const openPnl = mtm(Lo, c) + mtm(Sh, c);
  close(Lo, c); close(Sh, c);
  return { pnl: realized, gridProfit, openPnl, stopped, peakM, maxLayer, rounds: Lo.rounds + Sh.rounds, stuck };
}

function agg(rows) {
  if (rows.length < 5) return { n: rows.length, note: 'too few' };
  const p = rows.map((r) => r.pnl), mu = mean(p);
  const sd = Math.sqrt(mean(p.map((x) => (x - mu) ** 2))), se = sd / Math.sqrt(p.length);
  return { n: rows.length, mean: r4(mu), median: r4(pct(p, 50)), p05: r4(pct(p, 5)), p95: r4(pct(p, 95)),
    min: r4(Math.min(...p)), max: r4(Math.max(...p)),
    ci: [r4(mu - 1.96 * se), r4(mu + 1.96 * se)], sig: mu - 1.96 * se > 0 ? 'POS' : mu + 1.96 * se < 0 ? 'NEG' : 'ns',
    lossProb: r4(rows.filter((r) => r.pnl < 0).length / rows.length),
    stopRate: r4(rows.filter((r) => r.stopped).length / rows.length),
    rounds: r3(mean(rows.map((r) => r.rounds))), layer: r3(mean(rows.map((r) => r.maxLayer))),
    peakM: r2(Math.max(...rows.map((r) => r.peakM))),
    stuckRate: r4(rows.filter((r) => r.stuck > 0).length / rows.length),
    gridPart: r4(mean(rows.map((r) => r.gridProfit))), openPart: r4(mean(rows.map((r) => r.pnl - r.gridProfit))) };
}

// 去趋势：把对数价格减去线性漂移，保留同一份残差波动
function detrend(bars) {
  const n = bars.length, out = [];
  const l0 = Math.log(bars[0].c), l1 = Math.log(bars[n - 1].c);
  const slope = (l1 - l0) / (n - 1);
  for (let i = 0; i < n; i++) {
    const k = Math.exp(slope * i);
    out.push({ ts: bars[i].ts, o: bars[i].o / k, h: bars[i].h / k, l: bars[i].l / k, c: bars[i].c / k, vq: bars[i].vq });
  }
  return out;
}

const out = { generatedAt: new Date().toISOString(), eq: EQ, cfg: CFG, stride: STRIDE, horizons: HORIZONS, coins: {} };
for (const [coin, spec] of Object.entries(COINS)) {
  const raw = load(path.join(RPT, spec.f));
  const px = raw[raw.length - 1].c;
  const s = solve(CFG, spec, px);
  const res = { lastPx: px, sizing: { n1: r2(s.ns[0]), margin: r2(s.margin), filled: s.filled }, variants: {} };
  for (const variant of ['raw', 'detrend']) {
    const bars = variant === 'raw' ? raw : detrend(raw);
    const sg = signals(bars);
    const rvP90 = pct(Array.from(sg.rv).slice(60), 90), rvP50 = pct(Array.from(sg.rv).slice(60), 50);
    const erP50 = pct(Array.from(sg.er).slice(60), 50);
    const vrP90 = pct(Array.from(sg.vr).slice(60), 90);
    const maxH = Math.max(...HORIZONS);
    const starts = [];
    for (let i = 400; i < bars.length - maxH - 1; i += STRIDE) starts.push(i);
    const GATES = {
      all: () => true,
      rvHigh: (i) => sg.rv[i] >= rvP90,
      rvLow: (i) => sg.rv[i] < rvP50,
      erLow: (i) => sg.er[i] < erP50,
      erHigh: (i) => sg.er[i] >= erP50,
      volBurst: (i) => sg.vr[i] >= vrP90,
    };
    res.variants[variant] = { rvP50: r4(rvP50), rvP90: r4(rvP90), erP50: r3(erP50), vrP90: r2(vrP90), startCount: starts.length, rows: [] };
    for (const h of HORIZONS) for (const [gk, gf] of Object.entries(GATES)) {
      const idx = starts.filter(gf);
      const rows = idx.map((i) => sim(bars, i, CFG, s, h));
      res.variants[variant].rows.push({ horizon: h, gate: gk, ...agg(rows) });
    }
  }
  out.coins[coin] = res;
}
fs.writeFileSync(path.join(RPT, 'grid-rolling.json'), JSON.stringify(out, null, 1));

for (const [coin, res] of Object.entries(out.coins)) {
  console.log(`\n########## ${coin} lastPx=${res.lastPx} n1=$${res.sizing.n1} 保证金 $${res.sizing.margin} 层 ${res.sizing.filled}`);
  for (const [v, d] of Object.entries(res.variants)) {
    console.log(`\n--- ${v.toUpperCase()}  σ1m P50 ${d.rvP50} P90 ${d.rvP90} | ER50 ${d.erP50} | 量比P90 ${d.vrP90} | 起点 ${d.startCount}`);
    console.log('  H      gate      n     mean      med      p05     worst    CI95                 sig loss  stop 层   轮   卡住率  网格部分  敞口部分');
    for (const r of d.rows) {
      if (r.note) { console.log(`  ${String(r.horizon).padStart(5)}m ${r.gate.padEnd(9)} ${String(r.n).padStart(4)}  too few`); continue; }
      console.log(`  ${String(r.horizon).padStart(5)}m ${r.gate.padEnd(9)} ${String(r.n).padStart(4)} ${String(r.mean).padStart(8)} ${String(r.median).padStart(8)} ${String(r.p05).padStart(8)} ${String(r.min).padStart(8)}  [${String(r.ci[0]).padStart(7)},${String(r.ci[1]).padStart(6)}] ${r.sig.padEnd(3)} ${String(r.lossProb).padStart(5)} ${String(r.stopRate).padStart(5)} ${String(r.layer).padStart(4)} ${String(r.rounds).padStart(5)} ${String(r.stuckRate).padStart(6)} ${String(r.gridPart).padStart(9)} ${String(r.openPart).padStart(9)}`);
    }
  }
}