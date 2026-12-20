// 100 USDT 预算下的可行配置扫描：capPct × 层数，含取整、峰值保证金、分周稳健性、最大连亏
// 运行：node scripts/liquidation-lab/grid-capacity.mjs
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const FEE = 0.0005, MMR = 0.005, HORIZON = 120, EQ = 100;
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return null; const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));
const loadBars = (sym) => fs.readFileSync(path.join(DIR, sym + '_kline_1m_30d.ndjson'), 'utf8').trim().split('\n').map((l) => { const a = JSON.parse(l); return Array.isArray(a) ? { ts: +a[0], o: +a[1], h: +a[2], l: +a[3], c: +a[4], vq: +a[7] } : a; });
function detectEvents(bars) {
  const n = bars.length, ret = new Array(n).fill(0);
  for (let i = 1; i < n; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
  const absThr = q(ret.map(Math.abs), 0.995);
  const med = new Array(n).fill(NaN);
  for (let i = 60; i < n; i++) med[i] = q(bars.slice(i - 60, i).map((b) => b.vq), 0.5);
  const ratio = bars.map((b, i) => (Number.isFinite(med[i]) && med[i] > 0 ? b.vq / med[i] : NaN));
  const ratioThr = q(ratio.filter(Number.isFinite), 0.99);
  const ev = [];
  for (let i = 61; i < n - HORIZON; i++) if (Math.abs(ret[i]) >= absThr && ratio[i] >= ratioThr) { if (!ev.length || i - ev[ev.length - 1] >= HORIZON) ev.push(i); }
  return ev;
}
function simGrid(bars, startIdx, n1, P, horizon) {
  const p0 = bars[startIdx].o, end = Math.min(bars.length, startIdx + horizon);
  const w = Array.from({ length: P.L }, (_, i) => P.scale ** i);
  const capUsd = (EQ * P.capPct) / 100;
  let Lo = { dir: 1, layers: 0, not: 0, sq: 0 }, Sh = { dir: -1, layers: 0, not: 0, sq: 0 };
  const add = (s, px, n) => { s.layers++; s.not += n; s.sq += n / px; };
  const avg = (s) => s.not / s.sq;
  const upnl = (s, px) => s.dir > 0 ? s.not * (px / avg(s) - 1) : s.not * (1 - px / avg(s));
  add(Lo, p0, n1); add(Sh, p0, n1);
  let realized = 0, rounds = 0, maxL = 1, stop = 0, liq = 0, peakM = (Lo.not + Sh.not) / P.lev, droppedMax = 0;
  const rearm = (dir) => { const s = { dir, layers: 0, not: 0, sq: 0 }; add(s, p0, n1); return s; };
  for (let i = startIdx; i < end; i++) {
    const b = bars[i];
    const uW = (Lo.layers ? upnl(Lo, b.l) : 0) + (Sh.layers ? upnl(Sh, b.h) : 0);
    const mNow = (Lo.not + Sh.not) / P.lev; peakM = Math.max(peakM, mNow);
    if (uW <= (-P.stopPct / 100) * capUsd) { realized += uW - (Lo.not + Sh.not) * FEE; stop = 1; break; }
    for (const [s, wp] of [[Lo, b.l], [Sh, b.h]]) {
      if (!s.layers) continue;
      const a = avg(s), lp = s.dir > 0 ? a * (1 - 1 / P.lev + MMR) : a * (1 + 1 / P.lev - MMR);
      if ((s.dir > 0 && wp <= lp) || (s.dir < 0 && wp >= lp)) liq = 1;
    }
    if (liq) { realized -= (Lo.not + Sh.not) / P.lev; break; }
    for (const [s, wp] of [[Lo, b.l], [Sh, b.h]]) {
      while (s.layers < P.L) {
        const trig = p0 * (1 - s.dir * P.step / 100) ** s.layers;
        if (!(s.dir > 0 ? wp <= trig : wp >= trig)) break;
        if ((Lo.not + Sh.not + n1 * w[s.layers]) / P.lev > capUsd) { droppedMax = Math.max(droppedMax, s.layers + 1); break; }
        add(s, trig, n1 * w[s.layers]); maxL = Math.max(maxL, s.layers);
      }
    }
    for (const [s, bp] of [[Lo, b.h], [Sh, b.l]]) {
      if (!s.layers) continue;
      const a = avg(s), tpPx = s.dir > 0 ? a * (1 + P.tp / 100) : a * (1 - P.tp / 100);
      if (!(s.dir > 0 ? bp >= tpPx : bp <= tpPx)) continue;
      realized += s.not * (P.tp / 100) - s.not * FEE * 2; rounds++;
      if (rounds < 12) { if (s.dir > 0) Lo = rearm(1); else Sh = rearm(-1); } else { s.layers = 0; s.not = 0; s.sq = 0; }
    }
  }
  if (Lo.layers || Sh.layers) { const last = bars[end - 1].c; realized += (Lo.layers ? upnl(Lo, last) : 0) + (Sh.layers ? upnl(Sh, last) : 0) - (Lo.not + Sh.not) * FEE; }
  return { pnl: realized, rounds, maxL, stop, liq, peakM, droppedMax };
}
let s0 = 2463534242, s1 = 123456789, s2 = 987654321, s3 = 456789123;
const rnd = () => { const t = s0 ^ (s0 << 11); s0 = s1; s1 = s2; s2 = s3; s3 = (s3 ^ (s3 >>> 19)) ^ (t ^ (t >>> 8)); return (s3 >>> 0) / 4294967296; };
const boot = (arr, n = 3000) => { const o = []; for (let i = 0; i < n; i++) { let s = 0; for (let k = 0; k < arr.length; k++) s += arr[Math.floor(rnd() * arr.length)]; o.push(s / arr.length); } return [q(o, 0.025), q(o, 0.975)]; };
const MIN_NOT = { 'BTC-USDT-SWAP': 4.435, 'ETH-USDT-SWAP': 1.393 };
const out = { generatedAt: new Date().toISOString(), eq: EQ, horizon: HORIZON };

for (const sym of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const bars = loadBars(sym), events = detectEvents(bars), mn = MIN_NOT[sym];
  const rows = [];
  for (const capPct of [20, 30, 45, 60, 75]) for (const Lyt of [3, 4, 6]) for (const [step, tp] of [[2.0, 1.5], [3.0, 1.5]]) {
    const P = { capPct, lev: 5, L: Lyt, step, scale: 1.4, tp, stopPct: 12 };
    const wsum = (1.4 ** Lyt - 1) / 0.4;
    const n1i = ((EQ * capPct) / 100 * P.lev) / (2 * wsum);
    const n1 = Math.ceil(n1i / mn) * mn;
    const rs = events.map((i) => simGrid(bars, i, n1, P, HORIZON));
    const p = rs.map((x) => x.pnl), b = boot(p);
    // 满层所需保证金（两侧）
    const full = 2 * Array.from({ length: Lyt }, (_, i) => Math.ceil((n1 * 1.4 ** i) / mn) * mn).reduce((a, c) => a + c, 0) / P.lev;
    rows.push({ capPct, L: Lyt, step, tp, n1: r2(n1), n1_ideal: r2(n1i), ceilLiftPct: r2((n1 / n1i - 1) * 100), fullMarginTwoSide: r2(full), marginFitsCap: full <= (EQ * capPct) / 100, mean: r2(mean(p)), median: r2(q(p, 0.5)), worst: r2(Math.min(...p)), lossProb: r3(p.filter((x) => x < 0).length / p.length), ci95: [r2(b[0]), r2(b[1])], rounds: r2(mean(rs.map((x) => x.rounds))), avgMaxLayer: r2(mean(rs.map((x) => x.maxL))), avgPeakMargin: r2(mean(rs.map((x) => x.peakM))), stopRate: r3(rs.filter((x) => x.stop).length / rs.length), cappedLayer: r2(mean(rs.map((x) => x.droppedMax))) });
  }
  // 分周稳健性（基准配置 capPct 30 L6 step2 tp1.5）
  const P0 = { capPct: 30, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5, stopPct: 12 };
  const n1x = Math.ceil((((EQ * 30) / 100 * 5) / (2 * ((1.4 ** 6 - 1) / 0.4))) / mn) * mn;
  const t0 = bars[0].ts;
  const weeks = {};
  for (const i of events) { const wk = Math.floor((bars[i].ts - t0) / (7 * 86400000)); (weeks[wk] ||= []).push(i); }
  const weekly = Object.keys(weeks).sort((a, b) => +a - +b).map((wk) => {
    const p = weeks[wk].map((i) => simGrid(bars, i, n1x, P0, HORIZON).pnl);
    return { week: +wk, events: p.length, sum: r2(p.reduce((a, c) => a + c, 0)), mean: r2(mean(p)), wins: p.filter((x) => x > 0).length };
  });
  // 连亏与回撤（按事件顺序）
  const seq = events.map((i) => simGrid(bars, i, n1x, P0, HORIZON).pnl);
  let cum = 0, peak = 0, mdd = 0, streak = 0, maxStreak = 0;
  for (const x of seq) { cum += x; peak = Math.max(peak, cum); mdd = Math.min(mdd, cum - peak); if (x < 0) { streak++; maxStreak = Math.max(maxStreak, streak); } else streak = 0; }
  out[sym] = { events: events.length, n1Base: r2(n1x), rows, weekly, equity: { total: r2(cum), maxDD: r2(mdd), maxLossStreak: maxStreak, perEventMean: r2(mean(seq)) } };
}
fs.writeFileSync(path.join(DIR, 'grid-capacity.json'), JSON.stringify(out, null, 1));
for (const sym of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const r = out[sym];
  console.log('=== ' + sym + ' events=' + r.events + ' n1Base=' + r.n1Base);
  for (const x of r.rows) console.log(`cap${x.capPct}% L${x.L} step${x.step} tp${x.tp} | n1 ${x.n1}(+${x.ceilLiftPct}%) fullM ${x.fullMarginTwoSide} fits=${x.marginFitsCap} | mean ${x.mean} med ${x.median} worst ${x.worst} loss ${x.lossProb} ci[${x.ci95}] rounds ${x.rounds} maxL ${x.avgMaxLayer} peakM ${x.avgPeakMargin} stop ${x.stopRate}`);
  console.log('weekly: ' + JSON.stringify(r.weekly));
  console.log('equity: ' + JSON.stringify(r.equity));
}