// 事件条件马丁回测：爆仓激增之后的窗口里，马丁到底能不能吃到这段波动
// 运行：node scripts/liquidation-lab/martingale-event-study.mjs
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');

const EQ = 1000, FEE = 0.0005, MMR = 0.005, HORIZON = 120, RUNS = 2000;
const P = { capPct: 8, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5, stopPct: 12 };
const capUsd = (EQ * P.capPct) / 100;
const w = Array.from({ length: P.L }, (_, i) => P.scale ** i);
const wsum = w.reduce((a, b) => a + b, 0);
const n1 = (capUsd * P.lev) / wsum;
const notionals = w.map((x) => n1 * x);

const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return null; const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));

function loadBars(sym) {
  const fp = path.join(DIR, sym + '_kline_1m_30d.ndjson');
  return fs.readFileSync(fp, 'utf8').trim().split('\n').map((l) => {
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
  return { events: ev, absThr, ratioThr };
}

// dir = +1 做多（价格下跌加仓）, -1 做空（价格上涨加仓）
function simMart(bars, startIdx, dir) {
  const entry = bars[startIdx].o;
  let layers = 1, filledN = notionals[0], sumInv = notionals[0] / entry;
  let realized = 0, tp = 0, stop = 0, liq = 0, maxL = 1, done = false;
  const end = Math.min(bars.length, startIdx + HORIZON);
  for (let i = startIdx; i < end && !done; i++) {
    const b = bars[i];
    const worst = dir > 0 ? b.l : b.h;
    const best = dir > 0 ? b.h : b.l;
    const avg0 = filledN / sumInv;
    const liqPx = dir > 0 ? avg0 * (1 - 1 / P.lev + MMR) : avg0 * (1 + 1 / P.lev - MMR);
    if ((dir > 0 && worst <= liqPx) || (dir < 0 && worst >= liqPx)) {
      realized -= filledN * (1 / P.lev);
      liq++; done = true; break;
    }
    const unrealWorst = filledN * (dir > 0 ? worst / avg0 - 1 : 1 - worst / avg0);
    if (unrealWorst <= (-P.stopPct / 100) * capUsd) {
      realized += unrealWorst - filledN * FEE * 2;
      stop++; done = true; break;
    }
    while (layers < P.L) {
      const trig = entry * (1 - dir * P.step / 100) ** layers;
      const hit = dir > 0 ? worst <= trig : worst >= trig;
      if (!hit) break;
      layers++;
      filledN += notionals[layers - 1];
      sumInv += notionals[layers - 1] / trig;
      maxL = Math.max(maxL, layers);
    }
    const avg1 = filledN / sumInv;
    const tpPx = dir > 0 ? avg1 * (1 + P.tp / 100) : avg1 * (1 - P.tp / 100);
    if ((dir > 0 && best >= tpPx) || (dir < 0 && best <= tpPx)) {
      realized += filledN * (P.tp / 100) - filledN * FEE * 2;
      tp++; done = true; break;
    }
  }
  if (!done) {
    const lastP = bars[end - 1].c;
    const avg1 = filledN / sumInv;
    const unreal = filledN * (dir > 0 ? lastP / avg1 - 1 : 1 - lastP / avg1);
    realized += unreal - filledN * FEE;
  }
  return { pnl: realized, tp, stop, liq, maxLayer: maxL, closed: done ? 1 : 0 };
}

function simSingle(bars, startIdx, dir) {
  const entry = bars[startIdx].o;
  const not = notionals[0];
  let realized = 0, tp = 0, stop = 0, done = false;
  const end = Math.min(bars.length, startIdx + HORIZON);
  for (let i = startIdx; i < end && !done; i++) {
    const b = bars[i];
    const worst = dir > 0 ? b.l : b.h;
    const best = dir > 0 ? b.h : b.l;
    const unrealWorst = not * (dir > 0 ? worst / entry - 1 : 1 - worst / entry);
    if (unrealWorst <= (-P.stopPct / 100) * capUsd) { realized += unrealWorst - not * FEE * 2; stop++; done = true; break; }
    const tpPx = dir > 0 ? entry * (1 + P.tp / 100) : entry * (1 - P.tp / 100);
    if ((dir > 0 && best >= tpPx) || (dir < 0 && best <= tpPx)) { realized += not * (P.tp / 100) - not * FEE * 2; tp++; done = true; break; }
  }
  if (!done) { const lastP = bars[end - 1].c; realized += not * (dir > 0 ? lastP / entry - 1 : 1 - lastP / entry) - not * FEE; }
  return { pnl: realized, tp, stop };
}

function formOf(bars, startIdx) {
  const entry = bars[startIdx].o;
  const end = Math.min(bars.length, startIdx + HORIZON);
  let mfe = 0, mae = 0;
  for (let i = startIdx; i < end; i++) {
    mfe = Math.max(mfe, (bars[i].h / entry - 1) * 100);
    mae = Math.min(mae, (bars[i].l / entry - 1) * 100);
  }
  const closes = bars.slice(startIdx, end).map((b) => b.c);
  const net = Math.abs(closes[closes.length - 1] - closes[0]);
  let pathLen = 0;
  for (let i = 1; i < closes.length; i++) pathLen += Math.abs(closes[i] - closes[i - 1]);
  const er = pathLen > 0 ? net / pathLen : 0;
  return { mfePct: mfe, maePct: mae, er, retPct: (closes[closes.length - 1] / entry - 1) * 100 };
}

let s0 = 2463534242, s1 = 123456789, s2 = 987654321, s3 = 456789123;
const rnd = () => { const t = s0 ^ (s0 << 11); s0 = s1; s1 = s2; s2 = s3; s3 = (s3 ^ (s3 >>> 19)) ^ (t ^ (t >>> 8)); return (s3 >>> 0) / 4294967296; };

function agg(list) {
  const p = list.map((x) => x.pnl);
  return {
    n: list.length,
    mean: r2(mean(p)),
    median: r2(q(p, 0.5)),
    p05: r2(q(p, 0.05)),
    p95: r2(q(p, 0.95)),
    worst: r2(Math.min(...p)),
    lossProb: r3(p.filter((x) => x < 0).length / p.length),
    winProb: r3(p.filter((x) => x > 0).length / p.length),
    tpRate: r2(mean(list.map((x) => x.tp || 0))),
    stopRate: r2(mean(list.map((x) => x.stop || 0))),
    liqRate: r3(list.filter((x) => x.liq > 0).length / list.length),
    avgMaxLayer: r2(mean(list.map((x) => x.maxLayer || 1))),
  };
}

const out = { generatedAt: new Date().toISOString(), params: P, horizon: HORIZON, runs: RUNS, n1: r2(n1), capUsd };

for (const sym of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const bars = loadBars(sym);
  const n = bars.length;
  const { events, absThr, ratioThr } = detectEvents(bars);
  const res = { absThr: r3(absThr), ratioThr: r2(ratioThr), events: events.length, byDir: {}, pooled: {}, random: {}, form: {}, single: {} };

  // ---- 形态：事件后 120 分钟的 MFE/MAE/ER ----
  const forms = events.map((i) => formOf(bars, i));
  res.form = {
    mfePct: { p50: r2(q(forms.map((f) => f.mfePct), 0.5)), p90: r2(q(forms.map((f) => f.mfePct), 0.9)) },
    maePct: { p50: r2(q(forms.map((f) => f.maePct), 0.5)), p10: r2(q(forms.map((f) => f.maePct), 0.1)) },
    er: { p10: r2(q(forms.map((f) => f.er), 0.1)), p50: r2(q(forms.map((f) => f.er), 0.5)), p90: r2(q(forms.map((f) => f.er), 0.9)) },
    retPct: { p10: r2(q(forms.map((f) => f.retPct), 0.1)), p50: r2(q(forms.map((f) => f.retPct), 0.5)), p90: r2(q(forms.map((f) => f.retPct), 0.9)) },
    upEventShare: r3(forms.filter((f) => f.retPct > 0).length / forms.length),
  };

  // ---- 分方向：事件时是上涨还是下跌（用事件 bar 的收益符号），分别做多/做空 ----
  for (const [name, dir] of [['long', 1], ['short', -1]]) {
    const all = events.map((i) => simMart(bars, i, dir));
    const single = events.map((i) => simSingle(bars, i, dir));
    res.byDir[name] = { mart: agg(all), single: agg(single) };
  }

  // 事件方向条件化：下跌事件做多（接刀）vs 下跌事件做空（顺爆仓方向）
  const retArr = new Array(n).fill(0);
  for (let i = 1; i < n; i++) retArr[i] = Math.log(bars[i].c / bars[i - 1].c);
  const downEv = events.filter((i) => retArr[i] < 0);
  const upEv = events.filter((i) => retArr[i] > 0);
  res.byEventDir = {
    downEvents: downEv.length,
    upEvents: upEv.length,
    downEventLongMart: downEv.length ? agg(downEv.map((i) => simMart(bars, i, 1))) : null,
    downEventShortMart: downEv.length ? agg(downEv.map((i) => simMart(bars, i, -1))) : null,
    upEventLongMart: upEv.length ? agg(upEv.map((i) => simMart(bars, i, 1))) : null,
    upEventShortMart: upEv.length ? agg(upEv.map((i) => simMart(bars, i, -1))) : null,
  };

  // ---- 随机基线：远离事件的时点 ----
  const evSet = new Set();
  for (const e of events) for (let k = -HORIZON; k <= HORIZON; k++) evSet.add(e + k);
  const cand = [];
  for (let i = 61; i < n - HORIZON; i++) if (!evSet.has(i)) cand.push(i);
  for (const [name, dir] of [['long', 1], ['short', -1]]) {
    const list = [];
    for (let r = 0; r < RUNS; r++) list.push(simMart(bars, cand[Math.floor(rnd() * cand.length)], dir));
    res.random[name] = agg(list);
  }
  res.randomCandidateMinutes = cand.length;

  out[sym] = res;
}

fs.writeFileSync(path.join(DIR, 'martingale-event-study.json'), JSON.stringify(out, null, 1));
const strip = (o) => JSON.stringify(o, null, 1);
console.log(strip(Object.fromEntries(Object.entries(out).filter(([k]) => k.startsWith('BTC') || k.startsWith('ETH')).map(([k, v]) => [k, { events: v.events, form: v.form, byDir: v.byDir, byEventDir: v.byEventDir, random: v.random }]))));