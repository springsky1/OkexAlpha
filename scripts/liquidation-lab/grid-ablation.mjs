// 消融实验：双向网格马丁的正期望，是来自「爆仓事件」还是仅仅来自「RV 高」？
// 以及参数敏感性、自助法置信区间、按波动归一化的穿越数
// 运行：node scripts/liquidation-lab/grid-ablation.mjs
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const FEE = 0.0005, MMR = 0.005, HORIZON = 120, EQ = 100;
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return null; const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));
const r4 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(4));

function loadBars(sym) {
  return fs.readFileSync(path.join(DIR, sym + '_kline_1m_30d.ndjson'), 'utf8').trim().split('\n').map((l) => {
    const a = JSON.parse(l);
    return Array.isArray(a) ? { ts: +a[0], o: +a[1], h: +a[2], l: +a[3], c: +a[4], vq: +a[7] } : a;
  });
}
function detectEvents(bars) {
  const n = bars.length;
  const ret = new Array(n).fill(0);
  for (let i = 1; i < n; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
  const abs = ret.map(Math.abs);
  const absThr = q(abs, 0.995);
  const med = new Array(n).fill(NaN);
  for (let i = 60; i < n; i++) med[i] = q(bars.slice(i - 60, i).map((b) => b.vq), 0.5);
  const ratio = bars.map((b, i) => (Number.isFinite(med[i]) && med[i] > 0 ? b.vq / med[i] : NaN));
  const ratioThr = q(ratio.filter(Number.isFinite), 0.99);
  const raw = [];
  for (let i = 61; i < n - HORIZON; i++) if (abs[i] >= absThr && ratio[i] >= ratioThr) raw.push(i);
  const ev = [];
  for (const i of raw) if (!ev.length || i - ev[ev.length - 1] >= HORIZON) ev.push(i);
  return { events: ev, ret, absThr, ratioThr };
}
// 滚动 1h 已实现波动（σ1m = 60 根 1m 对数收益的样本标准差 ×100）
function rv1h(bars) {
  const n = bars.length, ret = new Array(n).fill(0);
  for (let i = 1; i < n; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
  const sd = new Array(n).fill(NaN);
  for (let i = 60; i < n; i++) { let m = 0; for (let k = i - 59; k <= i; k++) m += ret[k]; m /= 60; let v = 0; for (let k = i - 59; k <= i; k++) v += (ret[k] - m) ** 2; sd[i] = Math.sqrt(v / 59) * 100; }
  return sd;
}

function simGrid(bars, startIdx, n1, P, horizon) {
  const p0 = bars[startIdx].o;
  const end = Math.min(bars.length, startIdx + horizon);
  const w = Array.from({ length: P.L }, (_, i) => P.scale ** i);
  const capUsd = (EQ * P.capPct) / 100;
  let L = { dir: 1, layers: 0, not: 0, sq: 0 }, S = { dir: -1, layers: 0, not: 0, sq: 0 };
  const add = (s, px, n) => { s.layers++; s.not += n; s.sq += n / px; };
  const avg = (s) => s.not / s.sq;
  const upnl = (s, px) => s.dir > 0 ? s.not * (px / avg(s) - 1) : s.not * (1 - px / avg(s));
  add(L, p0, n1); add(S, p0, n1);
  let realized = 0, rounds = 0, maxL = 1, stop = 0, liq = 0, breach = 0, peakM = 0, worstU = 0;
  const rearm = (dir) => { const s = { dir, layers: 0, not: 0, sq: 0 }; add(s, p0, n1); return s; };
  for (let i = startIdx; i < end; i++) {
    const b = bars[i];
    const uW = (L.layers ? upnl(L, b.l) : 0) + (S.layers ? upnl(S, b.h) : 0);
    worstU = Math.min(worstU, uW);
    const mNow = (L.not + S.not) / P.lev; peakM = Math.max(peakM, mNow);
    if (uW <= (-P.stopPct / 100) * capUsd) { realized += uW - (L.not + S.not) * FEE; stop = 1; break; }
    if (mNow > capUsd) { breach = 1; break; }
    for (const [s, wp] of [[L, b.l], [S, b.h]]) {
      if (!s.layers) continue;
      const a = avg(s), lp = s.dir > 0 ? a * (1 - 1 / P.lev + MMR) : a * (1 + 1 / P.lev - MMR);
      if ((s.dir > 0 && wp <= lp) || (s.dir < 0 && wp >= lp)) liq = 1;
    }
    if (liq) { realized -= (L.not + S.not) / P.lev; break; }
    for (const [s, wp] of [[L, b.l], [S, b.h]]) {
      while (s.layers < P.L) {
        const trig = p0 * (1 - s.dir * P.step / 100) ** s.layers;
        if (!(s.dir > 0 ? wp <= trig : wp >= trig)) break;
        if ((L.not + S.not + n1 * w[s.layers]) / P.lev > capUsd) break;
        add(s, trig, n1 * w[s.layers]); maxL = Math.max(maxL, s.layers);
      }
    }
    for (const [s, bp] of [[L, b.h], [S, b.l]]) {
      if (!s.layers) continue;
      const a = avg(s), tpPx = s.dir > 0 ? a * (1 + P.tp / 100) : a * (1 - P.tp / 100);
      if (!(s.dir > 0 ? bp >= tpPx : bp <= tpPx)) continue;
      realized += s.not * (P.tp / 100) - s.not * FEE * 2; rounds++;
      if (rounds < 12) { if (s.dir > 0) L = rearm(1); else S = rearm(-1); } else { s.layers = 0; s.not = 0; s.sq = 0; }
    }
  }
  if (L.layers || S.layers) {
    const last = bars[end - 1].c;
    realized += (L.layers ? upnl(L, last) : 0) + (S.layers ? upnl(S, last) : 0) - (L.not + S.not) * FEE;
  }
  return { pnl: realized, rounds, maxL, stop, liq, breach, peakM, worstU };
}

let s0 = 2463534242, s1 = 123456789, s2 = 987654321, s3 = 456789123;
const rnd = () => { const t = s0 ^ (s0 << 11); s0 = s1; s1 = s2; s2 = s3; s3 = (s3 ^ (s3 >>> 19)) ^ (t ^ (t >>> 8)); return (s3 >>> 0) / 4294967296; };
const boot = (arr, n = 4000) => { const out = []; for (let i = 0; i < n; i++) { let s = 0; for (let k = 0; k < arr.length; k++) s += arr[Math.floor(rnd() * arr.length)]; out.push(s / arr.length); } return { lo: q(out, 0.025), hi: q(out, 0.975) }; };

const BASE = { capPct: 30, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5, stopPct: 12 };
const MIN_NOT = { 'BTC-USDT-SWAP': 4.435, 'ETH-USDT-SWAP': 1.393 };
const out = { generatedAt: new Date().toISOString(), eq: EQ, base: BASE, horizon: HORIZON };

for (const sym of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const bars = loadBars(sym);
  const { events } = detectEvents(bars);
  const rv = rv1h(bars);
  const rvThr = q(rv.filter(Number.isFinite), 0.90);
  const mn = MIN_NOT[sym];
  const n1 = Math.ceil(((EQ * BASE.capPct / 100) * BASE.lev) / (2 * ((1.4 ** 6 - 1) / 0.4)) / mn) * mn;
  const res = { symbols: sym, events: events.length, rvThr: r3(rvThr), n1: r2(n1) };

  // ---- 1) 事件组 vs RV 匹配对照组 vs 全随机组 ----
  const evPnl = events.map((i) => simGrid(bars, i, n1, BASE, HORIZON).pnl);
  const evFull = events.map((i) => simGrid(bars, i, n1, BASE, HORIZON));
  const evSet = new Set(); for (const e of events) for (let k = -HORIZON; k <= HORIZON; k++) evSet.add(e + k);

  // RV 匹配：从 rv>=P90 且远离事件的分钟里抽；每个事件匹配 20 个时点
  const rvCand = []; for (let i = 61; i < bars.length - HORIZON; i++) if (!evSet.has(i) && rv[i] >= rvThr) rvCand.push(i);
  // 低 RV 对照：rv < P50
  const rvThr50 = q(rv.filter(Number.isFinite), 0.50);
  const loCand = []; for (let i = 61; i < bars.length - HORIZON; i++) if (!evSet.has(i) && rv[i] < rvThr50) loCand.push(i);
  const anyCand = []; for (let i = 61; i < bars.length - HORIZON; i++) if (!evSet.has(i)) anyCand.push(i);

  const draw = (cand, k) => { const a = []; for (let r = 0; r < k; r++) a.push(cand[Math.floor(rnd() * cand.length)]); return a; };
  const rvHi = draw(rvCand, 3000).map((i) => simGrid(bars, i, n1, BASE, HORIZON));
  const rvLo = draw(loCand, 3000).map((i) => simGrid(bars, i, n1, BASE, HORIZON));
  const rvAny = draw(anyCand, 3000).map((i) => simGrid(bars, i, n1, BASE, HORIZON));

  const pack = (arr, label) => {
    const p = arr.map((x) => (typeof x === 'number' ? x : x.pnl));
    const b = boot(p, 3000);
    return { label, n: p.length, mean: r2(mean(p)), median: r2(q(p, 0.5)), p05: r2(q(p, 0.05)), worst: r2(Math.min(...p)), lossProb: r3(p.filter((x) => x < 0).length / p.length), ci95: [r2(b.lo), r2(b.hi)], retOnCapPct: r2((mean(p) / (EQ * BASE.capPct / 100)) * 100) };
  };
  res.groups = [
    pack(evPnl, 'event'),
    pack(rvHi, 'rvHigh_matched'),
    pack(rvLo, 'rvLow_control'),
    pack(rvAny, 'anyRandom'),
  ];
  res.eventDetail = { avgRounds: r2(mean(evFull.map((x) => x.rounds))), avgMaxLayer: r2(mean(evFull.map((x) => x.maxL))), stopRate: r3(evFull.filter((x) => x.stop).length / evFull.length), avgPeakMargin: r2(mean(evFull.map((x) => x.peakM))) };
  res.rvHighDetail = { avgRounds: r2(mean(rvHi.map((x) => x.rounds))), avgMaxLayer: r2(mean(rvHi.map((x) => x.maxL))), stopRate: r3(rvHi.filter((x) => x.stop).length / rvHi.length) };

  // ---- 2) 参数敏感性（事件组，逐档扫） ----
  const sweep = [];
  for (const step of [1.5, 2.0, 3.0]) for (const tp of [1.0, 1.5, 2.0]) for (const Lyt of [4, 6]) {
    const P = Object.assign({}, BASE, { step, tp, L: Lyt, capPct: 30 });
    const wsumL = (P.scale ** Lyt - 1) / (P.scale - 1);
    const n1x = Math.ceil(((EQ * P.capPct / 100) * P.lev) / (2 * wsumL) / mn) * mn;
    const p = events.map((i) => simGrid(bars, i, n1x, P, HORIZON));
    const pv = p.map((x) => x.pnl);
    sweep.push({ step, tp, L: Lyt, n1: r2(n1x), mean: r2(mean(pv)), median: r2(q(pv, 0.5)), p05: r2(q(pv, 0.05)), worst: r2(Math.min(...pv)), lossProb: r3(pv.filter((x) => x < 0).length / pv.length), rounds: r2(mean(p.map((x) => x.rounds))) });
  }
  res.sweep = sweep;

  // ---- 3) 穿越数归一化：单位价格行程内的档位穿越 ----
  const cross = (i) => {
    const p0 = bars[i].o, end = Math.min(bars.length, i + HORIZON);
    let c = 0, last = 0, path = 0, prev = p0;
    for (let k = i; k < end; k++) { const band = Math.round(Math.log(bars[k].c / p0) / Math.log(1 + BASE.step / 100)); if (band !== last) { c += Math.abs(band - last); last = band; } path += Math.abs(bars[k].c - prev) / p0 * 100; prev = bars[k].c; }
    return { crosses: c, pathPct: path, perPct: path > 0 ? c / path : 0 };
  };
  const ce = events.map(cross), ch = draw(rvCand, 1500).map(cross), cl = draw(loCand, 1500).map(cross);
  res.crossDensity = {
    event: { crosses: r2(q(ce.map((x) => x.crosses), 0.5)), pathPct: r2(q(ce.map((x) => x.pathPct), 0.5)), perPct: r2(q(ce.map((x) => x.perPct), 0.5)) },
    rvHigh: { crosses: r2(q(ch.map((x) => x.crosses), 0.5)), pathPct: r2(q(ch.map((x) => x.pathPct), 0.5)), perPct: r2(q(ch.map((x) => x.perPct), 0.5)) },
    rvLow: { crosses: r2(q(cl.map((x) => x.crosses), 0.5)), pathPct: r2(q(cl.map((x) => x.pathPct), 0.5)), perPct: r2(q(cl.map((x) => x.perPct), 0.5)) },
  };
  out[sym] = res;
}
fs.writeFileSync(path.join(DIR, 'grid-ablation.json'), JSON.stringify(out, null, 1));
console.log(JSON.stringify(out, null, 1));