// 双向网格马丁：爆仓激增之后「吃来回」到底能不能成立
// 逻辑：事件时刻在 P0 挂双向阶梯。下方第 k 档 = P0*(1-step)^k 加多，
//       上方第 k 档 = P0*(1+step)^k 加空；每侧独立止盈 tp%；每侧止盈后重新武装（可多轮）
// 约束：两侧合计保证金 ≤ capUsd；合计浮亏 ≤ stopPct*capUsd 熔断；窗口末强制平仓
// 运行：node scripts/liquidation-lab/grid-event-study.mjs
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');

const HORIZON = 120, RUNS = 2000, FEE = 0.0005, MMR = 0.005;
const EQ = 100;                       // 100 USDT 预算
const P = { capPct: 30, lev: 5, L: 6, step: 2.0, scale: 1.4, tp: 1.5, stopPct: 12 };
const capUsd = (EQ * P.capPct) / 100;   // $30 两侧合计保证金上限
const w = Array.from({ length: P.L }, (_, i) => P.scale ** i);
const wsum = w.reduce((a, b) => a + b, 0);

const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return null; const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));
const r4 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(4));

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
  return { events: ev, absThr, ratioThr, ret };
}

// 单侧阶梯状态机（用于双向复用）
function newSide(dir, p0) {
  return { dir, layers: 0, notional: 0, contracts: 0, sumQty: 0, filled: [], dropped: 0 };
}
function addLayer(side, px, n) {
  side.layers += 1;
  side.notional += n;
  side.contracts += 1;
  side.sumQty += n / px;
}
function avgPx(side) { return side.notional / side.sumQty; }
function unrealPnl(side, px) { return side.dir > 0 ? side.notional * (px / avgPx(side) - 1) : side.notional * (1 - px / avgPx(side)); }

function simGrid(bars, startIdx, n1, opts) {
  const o = Object.assign({ roundTrip: true, maxRounds: 6 }, opts || {});
  const p0 = bars[startIdx].o;
  const end = Math.min(bars.length, startIdx + HORIZON);
  let long = newSide(1, p0), short = newSide(-1, p0);
  // 首层：进场即两侧各开一层（对称起始 = 中性头寸）
  addLayer(long, p0, n1); addLayer(short, p0, n1);
  let realized = 0, rounds = 0, layerMax = 1, liqHit = false, stopped = false, broke = false;
  let peakMargin = 0, adverseWorst = 0;

  const rearm = (side) => { const s = newSide(side.dir, p0); addLayer(s, p0, n1); return s; };

  for (let i = startIdx; i < end; i++) {
    const b = bars[i];
    // 1) 先按最差价判熔断/强平（保守口径：同一分钟内先走不利方向）
    const uLong = long.layers ? unrealPnl(long, b.l) : 0;
    const uShort = short.layers ? unrealPnl(short, b.h) : 0;
    const uWorst = uLong + uShort;
    adverseWorst = Math.min(adverseWorst, uWorst);
    const marginNow = (long.notional + short.notional) / P.lev;
    peakMargin = Math.max(peakMargin, marginNow);
    if (uWorst <= (-P.stopPct / 100) * capUsd) {
      realized += uWorst - (long.notional + short.notional) * FEE;
      stopped = true; break;
    }
    if (marginNow > capUsd) { broke = true; break; }
    for (const [side, worstPx] of [[long, b.l], [short, b.h]]) {
      if (!side.layers) continue;
      const a = avgPx(side);
      const liqPx = side.dir > 0 ? a * (1 - 1 / P.lev + MMR) : a * (1 + 1 / P.lev - MMR);
      if ((side.dir > 0 && worstPx <= liqPx) || (side.dir < 0 && worstPx >= liqPx)) { liqHit = true; }
    }
    if (liqHit) { realized -= (long.notional + short.notional) / P.lev; break; }

    // 2) 加层：价格触发第 layers+1 档（用最差价判，保守）
    for (const [side, worstPx] of [[long, b.l], [short, b.h]]) {
      while (side.layers < P.L) {
        const trig = p0 * (1 - side.dir * P.step / 100) ** side.layers;
        const hit = side.dir > 0 ? worstPx <= trig : worstPx >= trig;
        if (!hit) break;
        if ((long.notional + short.notional + n1 * w[side.layers]) / P.lev > capUsd) { side.dropped += 1; break; }
        addLayer(side, trig, n1 * w[side.layers]);
        layerMax = Math.max(layerMax, side.layers);
      }
    }

    // 3) 止盈（用最优价判）
    for (const [side, bestPx] of [[long, b.h], [short, b.l]]) {
      if (!side.layers) continue;
      const a = avgPx(side);
      const tpPx = side.dir > 0 ? a * (1 + P.tp / 100) : a * (1 - P.tp / 100);
      const hit = side.dir > 0 ? bestPx >= tpPx : bestPx <= tpPx;
      if (!hit) continue;
      realized += side.notional * (P.tp / 100) - side.notional * FEE * 2;
      rounds += 1;
      if (o.roundTrip && rounds < o.maxRounds * 2) {
        if (side.dir > 0) long = rearm(side); else short = rearm(side);
      } else {
        side.layers = 0; side.notional = 0; side.contracts = 0; side.sumQty = 0;
      }
    }
  }
  if (long.layers || short.layers) {
    const last = bars[end - 1].c;
    const u = (long.layers ? unrealPnl(long, last) : 0) + (short.layers ? unrealPnl(short, last) : 0);
    realized += u - (long.notional + short.notional) * FEE;
  }
  return { pnl: realized, rounds, maxLayer: layerMax, liq: liqHit ? 1 : 0, stop: stopped ? 1 : 0, capBreach: broke ? 1 : 0, peakMargin, worstUnreal: adverseWorst };
}

// 震荡度诊断：事件后窗口内价格穿越多少个 step
function oscillation(bars, startIdx) {
  const p0 = bars[startIdx].o;
  const end = Math.min(bars.length, startIdx + HORIZON);
  const closes = [];
  for (let i = startIdx; i < end; i++) closes.push(bars[i].c);
  let crossings = 0, lastBand = 0;
  for (const c of closes) {
    const band = Math.round(Math.log(c / p0) / Math.log(1 + P.step / 100));
    if (band !== lastBand) { crossings += Math.abs(band - lastBand); lastBand = band; }
  }
  const net = Math.abs(closes[closes.length - 1] - p0);
  let pathLen = 0; for (let i = 1; i < closes.length; i++) pathLen += Math.abs(closes[i] - closes[0]) * 0 + Math.abs(closes[i] - closes[i - 1]);
  const er = pathLen > 0 ? net / pathLen : 0;
  const rets = []; for (let i = 1; i < closes.length; i++) rets.push(Math.log(closes[i] / closes[i - 1]));
  const v1 = rets.reduce((s, x) => s + x * x, 0) / rets.length;
  const k = 5, agg = [];
  for (let i = 0; i + k <= closes.length; i += k) agg.push(Math.log(closes[i + k - 1] / closes[i]));
  const vk = agg.reduce((s, x) => s + x * x, 0) / agg.length;
  const vr = v1 > 0 ? vk / (k * v1) : NaN;   // VR<1 = 均值回复/震荡
  return { crossings, er, vr, rangePct: (q(closes, 0.95) - q(closes, 0.05)) / p0 * 100 };
}

let s0 = 2463534242, s1 = 123456789, s2 = 987654321, s3 = 456789123;
const rnd = () => { const t = s0 ^ (s0 << 11); s0 = s1; s1 = s2; s2 = s3; s3 = (s3 ^ (s3 >>> 19)) ^ (t ^ (t >>> 8)); return (s3 >>> 0) / 4294967296; };

function agg(list, key) {
  const p = list.map((x) => x.pnl);
  return {
    n: list.length, mean: r2(mean(p)), median: r2(q(p, 0.5)), p05: r2(q(p, 0.05)), p95: r2(q(p, 0.95)),
    worst: r2(Math.min(...p)), lossProb: r3(p.filter((x) => x < 0).length / p.length),
    avgRounds: r2(mean(list.map((x) => x.rounds))), avgMaxLayer: r2(mean(list.map((x) => x.maxLayer))),
    stopRate: r3(list.filter((x) => x.stop > 0).length / list.length),
    liqRate: r3(list.filter((x) => x.liq > 0).length / list.length),
    capBreachRate: r3(list.filter((x) => x.capBreach > 0).length / list.length),
    avgPeakMargin: r2(mean(list.map((x) => x.peakMargin))),
  };
}

const MIN_NOTIONAL = { 'BTC-USDT-SWAP': 4.435, 'ETH-USDT-SWAP': 1.393 };  // 1 张最小下单名义（实测）
const out = { generatedAt: new Date().toISOString(), eq: EQ, params: P, capUsd, horizon: HORIZON };

for (const sym of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const bars = loadBars(sym);
  const { events } = detectEvents(bars);
  const res = { events: events.length };
  const minNot = MIN_NOTIONAL[sym];
  // 理论首仓 = 两侧合计不超 cap 的前提下的均分预算
  const n1Ideal = (capUsd * P.lev) / (2 * wsum);
  const n1Real = Math.ceil(n1Ideal / minNot) * minNot;
  res.n1Ideal = r2(n1Ideal); res.n1Real = r2(n1Real); res.minNotional = minNot;
  res.layerScaleDegraded = Array.from({ length: P.L }, (_, i) => {
    const n = Math.ceil((n1Real * w[i]) / minNot) * minNot; return r2(n / n1Real);
  });
  res.layerNotional = Array.from({ length: P.L }, (_, i) => r2(Math.ceil((n1Real * w[i]) / minNot) * minNot));
  res.fullTwoSideMargin = r2((2 * res.layerNotional.reduce((a, b) => a + b, 0)) / P.lev);

  for (const [tag, n1] of [['ideal', n1Ideal], ['rounded', n1Real]]) {
    res[tag] = agg(events.map((i) => simGrid(bars, i, n1)), tag);
  }
  // 单侧对照（只做多，无空侧）—— 用同样首仓
  const osc = events.map((i) => oscillation(bars, i));
  res.oscillation = {
    crossings: { p10: r2(q(osc.map((o) => o.crossings), 0.1)), p50: r2(q(osc.map((o) => o.crossings), 0.5)), p90: r2(q(osc.map((o) => o.crossings), 0.9)) },
    er: { p10: r2(q(osc.map((o) => o.er), 0.1)), p50: r2(q(osc.map((o) => o.er), 0.5)), p90: r2(q(osc.map((o) => o.er), 0.9)) },
    vr: { p10: r2(q(osc.map((o) => o.vr), 0.1)), p50: r2(q(osc.map((o) => o.vr), 0.5)), p90: r2(q(osc.map((o) => o.vr), 0.9)) },
    rangePct: { p50: r2(q(osc.map((o) => o.rangePct), 0.5)), p90: r2(q(osc.map((o) => o.rangePct), 0.9)) },
  };
  // 随机基线（远离事件）
  const evSet = new Set(); for (const e of events) for (let k = -HORIZON; k <= HORIZON; k++) evSet.add(e + k);
  const cand = []; for (let i = 61; i < bars.length - HORIZON; i++) if (!evSet.has(i)) cand.push(i);
  const rl = []; for (let r = 0; r < RUNS; r++) rl.push(simGrid(bars, cand[Math.floor(rnd() * cand.length)], n1Real));
  res.random = agg(rl);
  res.oscillationRandom = (() => { const o = []; for (let r = 0; r < 800; r++) o.push(oscillation(bars, cand[Math.floor(rnd() * cand.length)])); return { vr: r2(q(o.map((x) => x.vr), 0.5)), er: r2(q(o.map((x) => x.er), 0.5)), crossings: r2(q(o.map((x) => x.crossings), 0.5)) }; })();
  out[sym] = res;
}

fs.writeFileSync(path.join(DIR, 'grid-event-study.json'), JSON.stringify(out, null, 1));
console.log(JSON.stringify(out, null, 1));