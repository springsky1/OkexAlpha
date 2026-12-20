// 双向网格马丁：观察窗口敏感性（60/120/360/1440/2880 分钟）+ 自由退出 vs 强制平仓。
// 目的：文档的测试窗口是 6h 与 2 天，必须按这两个窗口的口径验证，而不是 120 分钟。
// 口径：BTC 1 张=$443.5，lot 0.01 张=$4.435；ETH 1 张=$139.34，lot 0.01 张=$1.393。
// 运行：node scripts/liquidation-lab/grid-horizon.mjs
import fs from 'node:fs';
import path from 'node:path';
const RPT = path.resolve('reports/liquidation-lab');
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));
const r4 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(4));
const FEE = 0.0005, EQ = 100, HORIZONS = [60, 120, 360, 1440, 2880], MAX_ROUNDS = 50;
const COINS = { BTC: { f: 'BTC-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.01, lot: 0.01 },
                ETH: { f: 'ETH-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.1, lot: 0.01 } };
const CFG = { id: 'G-A', capPct: 30, L: 3, step: 3.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 };
const CFG2 = { id: 'G-C', capPct: 30, L: 3, step: 3.0, scale: 1.4, tp: 1.0, lev: 5, stopPct: 12 };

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
  const per = spec.ctVal * px, capUsd = (EQ * cfg.capPct) / 100, budget = (capUsd * cfg.lev) / 2;
  const w = Array.from({ length: cfg.L }, (_, i) => cfg.scale ** i), W = w.reduce((a, b) => a + b, 0);
  const n1Ideal = budget / W;
  let lots = [Math.max(spec.lot, Math.floor(n1Ideal / per / spec.lot) * spec.lot)];
  for (let i = 1; i < cfg.L; i++) lots.push(Math.max(spec.lot, Math.ceil(lots[0] * w[i] / spec.lot - 1e-9) * spec.lot));
  lots = lots.map((x) => +x.toFixed(2));
  let ns = lots.map((l) => +(l * per).toFixed(4));
  let margin = (2 * ns.reduce((a, b) => a + b, 0)) / cfg.lev, filled = ns.length;
  while (margin > capUsd + 1e-9 && filled > 1) { filled--; ns = ns.slice(0, filled); margin = (2 * ns.reduce((a, b) => a + b, 0)) / cfg.lev; }
  return { capUsd, ns, filled, margin, fits: margin <= capUsd + 1e-9 };
}

function sim(bars, start, cfg, s, horizon, forceClose) {
  const stopUsd = (cfg.stopPct / 100) * s.capUsd, tp = cfg.tp / 100, step = cfg.step / 100;
  const end = Math.min(bars.length, start + horizon), p0 = bars[start].c;
  const mk = (px, dir) => ({ dir, base: px, qty: s.ns[0] / px, not: s.ns[0], k: 1, rounds: 0 });
  const Lo = mk(p0, 1), Sh = mk(p0, -1);
  let realized = 0, peakM = 0, maxLayer = 1, stopped = false, rounds = 0;
  const mtm = (d, px) => d.not ? (d.dir === 1 ? d.not * (px / (d.not / d.qty) - 1) : d.not * (1 - px / (d.not / d.qty))) : 0;
  const close = (d, px) => { if (!d.not) return; realized += mtm(d, px) - d.not * FEE * 2; d.not = 0; d.qty = 0; d.k = 0; };
  const reopen = (d, px) => { d.base = px; d.qty = s.ns[0] / px; d.not = s.ns[0]; d.k = 1; d.rounds++; rounds++; };
  for (let i = start + 1; i < end; i++) {
    const b = bars[i];
    for (const d of [Lo, Sh]) {
      while (d.not > 0 && d.k < s.filled) {
        const trig = d.base * (d.dir === 1 ? (1 - step) ** d.k : (1 + step) ** d.k);
        if (!(d.dir === 1 ? b.l <= trig : b.h >= trig)) break;
        d.qty += s.ns[d.k] / trig; d.not += s.ns[d.k]; d.k++;
      }
    }
    if (Lo.not > 0) { const avg = Lo.not / Lo.qty; if (b.h >= avg * (1 + tp)) { close(Lo, avg * (1 + tp)); if (Lo.rounds < MAX_ROUNDS) reopen(Lo, avg * (1 + tp)); } }
    if (Sh.not > 0) { const avg = Sh.not / Sh.qty; if (b.l <= avg * (1 - tp)) { close(Sh, avg * (1 - tp)); if (Sh.rounds < MAX_ROUNDS) reopen(Sh, avg * (1 - tp)); } }
    maxLayer = Math.max(maxLayer, Lo.k || 0, Sh.k || 0);
    const m = (Lo.not + Sh.not) / cfg.lev; if (m > peakM) peakM = m;
    if (realized + mtm(Lo, b.c) + mtm(Sh, b.c) <= -stopUsd) { close(Lo, b.c); close(Sh, b.c); stopped = true; break; }
  }
  const lastC = bars[end - 1].c;
  const openUnreal = mtm(Lo, lastC) + mtm(Sh, lastC);
  if (forceClose) { close(Lo, lastC); close(Sh, lastC); }
  return { pnl: realized + (forceClose ? 0 : openUnreal), realized, stopped, peakM, maxLayer, rounds, held: !forceClose && (Lo.not > 0 || Sh.not > 0) };
}

function agg(rows) {
  if (!rows.length) return null;
  const p = rows.map((r) => r.pnl), mu = mean(p);
  const sd = Math.sqrt(mean(p.map((x) => (x - mu) ** 2))), se = sd / Math.sqrt(p.length);
  return { n: rows.length, mean: r4(mu), median: r4(pct(p, 50)), p05: r4(pct(p, 5)), p95: r4(pct(p, 95)),
    min: r4(Math.min(...p)), max: r4(Math.max(...p)),
    ci: [r4(mu - 1.96 * se), r4(mu + 1.96 * se)], sig: mu - 1.96 * se > 0 ? 'POS' : mu + 1.96 * se < 0 ? 'NEG' : 'ns',
    lossProb: r4(rows.filter((r) => r.pnl < 0).length / rows.length),
    stopRate: r4(rows.filter((r) => r.stopped).length / rows.length),
    rounds: r3(mean(rows.map((r) => r.rounds))), layer: r3(mean(rows.map((r) => r.maxLayer))),
    peakM: r2(Math.max(...rows.map((r) => r.peakM))),
    pnlPerRound: r4(mu / Math.max(1e-9, mean(rows.map((r) => r.rounds)))) };
}

const out = { generatedAt: new Date().toISOString(), eq: EQ, horizons: HORIZONS, configs: [CFG, CFG2], coins: {} };
for (const [coin, spec] of Object.entries(COINS)) {
  const bars = load(path.join(RPT, spec.f));
  const sg = signals(bars), px = bars[bars.length - 1].c;
  const absThr = pct(sg.absR, 99.5), vrThr = pct(Array.from(sg.vr).slice(60), 99);
  const maxH = Math.max(...HORIZONS);
  const ev = [];
  for (let i = 60; i < bars.length - maxH - 1; i++) if (Math.abs(sg.ret[i]) * 100 >= absThr && sg.vr[i] >= vrThr) ev.push(i);
  const res = { lastPx: px, absThrPct: r4(absThr), vrThr: r2(vrThr), events: ev.length, byHorizon: [] };
  for (const cfg of [CFG, CFG2]) {
    const s = solve(cfg, spec, px);
    for (const h of HORIZONS) {
      const fc = ev.map((i) => sim(bars, i, cfg, s, h, true));
      const fr = ev.map((i) => sim(bars, i, cfg, s, h, false));
      res.byHorizon.push({ cfg: cfg.id, horizon: h, sizing: { n1: r2(s.ns[0]), margin: r2(s.margin), filled: s.filled }, forced: agg(fc), free: agg(fr) });
    }
  }
  out.coins[coin] = res;
}
fs.writeFileSync(path.join(RPT, 'grid-horizon.json'), JSON.stringify(out, null, 1));

for (const [coin, res] of Object.entries(out.coins)) {
  console.log(`\n########## ${coin} lastPx=${res.lastPx} 事件 ${res.events} |r|>=${res.absThrPct}% 量比>=${res.vrThr}`);
  for (const row of res.byHorizon) {
    const f = row.forced, r = row.free;
    console.log(`\n[${row.cfg}] ${String(row.horizon).padStart(4)}min  n1 $${row.sizing.n1} M $${row.sizing.margin} 层 ${row.sizing.filled}`);
    console.log(`   强制平仓 mean ${String(f.mean).padStart(8)} med ${String(f.median).padStart(8)} p05 ${String(f.p05).padStart(7)} p95 ${String(f.p95).padStart(7)} worst ${String(f.min).padStart(8)} CI[${f.ci}] ${f.sig} 亏损率 ${f.lossProb} 轮 ${f.rounds} 层 ${f.layer} 每轮 ${f.pnlPerRound}`);
    console.log(`   自由退出 mean ${String(r.mean).padStart(8)} med ${String(r.median).padStart(8)} p05 ${String(r.p05).padStart(7)} p95 ${String(r.p95).padStart(7)} worst ${String(r.min).padStart(8)} CI[${r.ci}] ${r.sig} 亏损率 ${r.lossProb} 轮 ${r.rounds} 层 ${r.layer} 每轮 ${r.pnlPerRound}`);
  }
}