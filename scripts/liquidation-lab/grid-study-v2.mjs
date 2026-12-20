// 双向网格马丁：在【正确的合约粒度】下重跑事件 / 消融 / 预算三组实验。
// 关键口径：BTC-USDT-SWAP 1 张 = 0.01 BTC ≈ $443.5；最小下单 0.01 张 = $4.435。
//            ETH-USDT-SWAP 1 张 = 0.1 ETH ≈ $139.34；最小下单 0.01 张 = $1.393。
// 运行：node scripts/liquidation-lab/grid-study-v2.mjs
import fs from 'node:fs';
import path from 'node:path';
const RPT = path.resolve('reports/liquidation-lab');

const r2 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(2));
const r3 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(3));
const r4 = (x) => (x == null || !Number.isFinite(x) ? null : +x.toFixed(4));

const FEE = 0.0005, MMR = 0.005, EQ = 100;
const HORIZON = 120, MAX_ROUNDS = 8;

const COINS = {
  BTC: { file: 'BTC-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.01, lot: 0.01 },
  ETH: { file: 'ETH-USDT-SWAP_kline_1m_30d.ndjson', ctVal: 0.1, lot: 0.01 },
};

const CFG = [
  { id: 'G-A', capPct: 30, L: 3, step: 3.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
  { id: 'G-B', capPct: 30, L: 3, step: 2.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
  { id: 'G-C', capPct: 30, L: 3, step: 3.0, scale: 1.4, tp: 1.0, lev: 5, stopPct: 12 },
  { id: 'G-D', capPct: 45, L: 3, step: 3.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
  { id: 'G-E', capPct: 30, L: 6, step: 2.0, scale: 1.4, tp: 1.5, lev: 5, stopPct: 12 },
];

function loadNdjson(fp) {
  const out = [];
  for (const line of fs.readFileSync(fp, 'utf8').split('\n')) {
    const s = line.trim();
    if (!s) continue;
    let a;
    try { a = JSON.parse(s); } catch { continue; }
    if (Array.isArray(a)) out.push({ ts: +a[0], o: +a[1], h: +a[2], l: +a[3], c: +a[4], vq: +(a[7] ?? a[6] ?? 0) });
    else out.push({ ts: +a.ts, o: +a.o, h: +a.h, l: +a.l, c: +a.c, vq: +(a.vq ?? 0) });
  }
  out.sort((x, y) => x.ts - y.ts);
  return out;
}

function pct(arr, p) {
  const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b);
  if (!s.length) return NaN;
  const i = Math.min(s.length - 1, Math.max(0, Math.round((p / 100) * (s.length - 1))));
  return s[i];
}
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const median = (a) => pct(a, 50);

function buildSignals(bars) {
  const n = bars.length;
  const ret = new Float64Array(n);
  for (let i = 1; i < n; i++) ret[i] = bars[i].c / bars[i - 1].c - 1;
  const rv = new Float64Array(n).fill(NaN);   // σ1m in %
  for (let i = 60; i < n; i++) {
    let s = 0, s2 = 0;
    for (let j = i - 59; j <= i; j++) { s += ret[j]; s2 += ret[j] * ret[j]; }
    const m = s / 60;
    rv[i] = Math.sqrt(Math.max(0, s2 / 60 - m * m)) * 100;
  }
  const vr = new Float64Array(n).fill(NaN);   // 成交额 / 滚动 60m 中位
  for (let i = 60; i < n; i++) {
    const w = [];
    for (let j = i - 59; j <= i; j++) w.push(bars[j].vq);
    const md = pct(w, 50);
    vr[i] = md > 0 ? bars[i].vq / md : NaN;
  }
  const absR = [];
  for (let i = 60; i < n; i++) if (Number.isFinite(ret[i])) absR.push(Math.abs(ret[i]) * 100);
  const absThr = pct(absR, 99.5);
  const vrThr = pct(Array.from(vr).slice(60), 99);
  const rvArr = Array.from(rv).slice(60);
  const rvP50 = pct(rvArr, 50), rvP90 = pct(rvArr, 90), rvP95 = pct(rvArr, 95), rvP99 = pct(rvArr, 99);
  const events = [];
  for (let i = 60; i < n; i++) {
    if (!Number.isFinite(ret[i]) || !Number.isFinite(vr[i])) continue;
    if (Math.abs(ret[i]) * 100 >= absThr && vr[i] >= vrThr) events.push(i);
  }
  return { n, ret, rv, vr, absThr, vrThr, rvP50, rvP90, rvP95, rvP99, events };
}

// 参数求解：lot 粒度，首仓 floor，后续 ceil，超 cap 逐层裁掉
function solveLots(cfg, ctVal, lot, px) {
  const perContract = ctVal * px;
  const capUsd = (EQ * cfg.capPct) / 100;
  const perSideBudget = (capUsd * cfg.lev) / 2;
  const w = Array.from({ length: cfg.L }, (_, i) => cfg.scale ** i);
  const W = w.reduce((a, b) => a + b, 0);
  const n1Ideal = perSideBudget / W;
  let lots = [Math.max(lot, Math.floor(n1Ideal / perContract / lot) * lot)];
  for (let i = 1; i < cfg.L; i++) lots.push(Math.max(lot, Math.ceil(lots[0] * w[i] / lot - 1e-9) * lot));
  lots = lots.map((x) => +x.toFixed(2));
  let notionals = lots.map((l) => +(l * perContract).toFixed(4));
  let margin = (2 * notionals.reduce((a, b) => a + b, 0)) / cfg.lev;
  let filled = notionals.length;
  while (margin > capUsd + 1e-9 && filled > 1) {
    filled--; notionals = notionals.slice(0, filled);
    margin = (2 * notionals.reduce((a, b) => a + b, 0)) / cfg.lev;
  }
  return {
    capUsd, perContract, minNotional: lot * perContract,
    n1Ideal, lots: lots.slice(0, filled), notionals, margin, filled,
    fits: margin <= capUsd + 1e-9,
    W: r2(W), perSideNotional: r2(notionals.reduce((a, b) => a + b, 0)),
    effScale: notionals.slice(1).map((v, i) => r2(v / notionals[i])),
    quantErrPct: r2((notionals[0] / n1Ideal - 1) * 100),
  };
}

// 单路径模拟：双向网格，两侧各自 tp 后重新武装
function simulate(bars, start, sig, cfg, sizing) {
  const { notionals, filled, capUsd } = sizing;
  const stopUsd = (cfg.stopPct / 100) * capUsd;
  const tpFrac = cfg.tp / 100, stepFrac = cfg.step / 100;
  const end = Math.min(bars.length, start + HORIZON);
  const mkSide = (px0, dir) => ({
    dir, layers: [{ n: notionals[0], px: px0 }],
    qty: notionals[0] / px0, notional: notionals[0], base: px0, rounds: 0, filledLayers: 1,
  });
  const p0 = bars[start].c;
  const long = mkSide(p0, 1), short = mkSide(p0, -1);
  let realized = 0, peakMargin = 0, maxLayerL = 1, maxLayerS = 1, stopped = false, fullFillMin = null;
  const mtm = (side, px) => (side.dir === 1 ? side.notional * (px / (side.notional / side.qty) - 1)
                                          : side.notional * (1 - px / (side.notional / side.qty)));
  const closeSide = (side, px, why) => {
    if (!side.notional) return 0;
    const pnl = mtm(side, px);
    realized += pnl - side.notional * FEE * 2;
    side.notional = 0; side.qty = 0; side.layers = [];
    return pnl;
  };
  const reopen = (side, px) => {
    side.base = px; side.layers = [{ n: notionals[0], px }];
    side.qty = notionals[0] / px; side.notional = notionals[0]; side.rounds++; side.filledLayers = 1;
  };

  for (let i = start + 1; i < end; i++) {
    const b = bars[i];
    // 1) 挂单成交
    for (const side of [long, short]) {
      while (side.notional > 0 && side.filledLayers < filled) {
        const k = side.filledLayers;
        const trig = side.base * (side.dir === 1 ? (1 - stepFrac) ** k : (1 + stepFrac) ** k);
        const hit = side.dir === 1 ? b.l <= trig : b.h >= trig;
        if (!hit) break;
        side.layers.push({ n: notionals[k], px: trig });
        side.qty += notionals[k] / trig; side.notional += notionals[k]; side.filledLayers++;
      }
    }
    // 2) 止盈
    if (long.notional > 0) {
      const avg = long.notional / long.qty;
      if (b.h >= avg * (1 + tpFrac)) {
        closeSide(long, avg * (1 + tpFrac));
        if (long.rounds < MAX_ROUNDS) reopen(long, avg * (1 + tpFrac));
      }
    }
    if (short.notional > 0) {
      const avg = short.notional / short.qty;
      if (b.l <= avg * (1 - tpFrac)) {
        closeSide(short, avg * (1 - tpFrac));
        if (short.rounds < MAX_ROUNDS) reopen(short, avg * (1 - tpFrac));
      }
    }
    maxLayerL = Math.max(maxLayerL, long.filledLayers || 0);
    maxLayerS = Math.max(maxLayerS, short.filledLayers || 0);
    if (fullFillMin == null && (long.filledLayers === filled || short.filledLayers === filled)) fullFillMin = i - start;
    // 3) 保证金与熔断
    const m = (long.notional + short.notional) / cfg.lev;
    if (m > peakMargin) peakMargin = m;
    const un = (long.notional ? mtm(long, b.c) : 0) + (short.notional ? mtm(short, b.c) : 0);
    if (realized + un <= -stopUsd) {
      closeSide(long, b.c); closeSide(short, b.c); stopped = true; break;
    }
  }
  // 4) 窗口末强制平仓
  if (!stopped) { const c = bars[end - 1].c; closeSide(long, c); closeSide(short, c); }
  return {
    pnl: realized, stopped, peakMargin, maxLayer: Math.max(maxLayerL, maxLayerS),
    rounds: long.rounds + short.rounds, fullFillMin,
  };
}

function runGroup(bars, sig, idxs, cfg, sizing) {
  const rows = [];
  for (const i of idxs) {
    if (i + 1 >= bars.length) continue;
    rows.push(simulate(bars, i, sig, cfg, sizing));
  }
  if (!rows.length) return null;
  const pnls = rows.map((r) => r.pnl);
  const mu = mean(pnls), sd = Math.sqrt(mean(pnls.map((p) => (p - mu) ** 2)));
  return {
    n: rows.length, mean: r4(mu), median: r4(median(pnls)),
    p05: r4(pct(pnls, 5)), p95: r4(pct(pnls, 95)), min: r4(Math.min(...pnls)), max: r4(Math.max(...pnls)),
    sd: r4(sd), ci95: [r4(mu - 1.96 * sd / Math.sqrt(rows.length)), r4(mu + 1.96 * sd / Math.sqrt(rows.length))],
    lossProb: r4(rows.filter((r) => r.pnl < 0).length / rows.length),
    stopRate: r4(rows.filter((r) => r.stopped).length / rows.length),
    avgRounds: r3(mean(rows.map((r) => r.rounds))),
    avgMaxLayer: r3(mean(rows.map((r) => r.maxLayer))),
    peakMarginMax: r2(Math.max(...rows.map((r) => r.peakMargin))),
    fullFillRate: r4(rows.filter((r) => r.fullFillMin != null).length / rows.length),
    avgFullFillMin: rows.filter((r) => r.fullFillMin != null).length
      ? r2(mean(rows.filter((r) => r.fullFillMin != null).map((r) => r.fullFillMin))) : null,
  };
}

function pickIdxs(cand, k, seed) {
  const a = cand.slice();
  let s = seed >>> 0 || 12345;
  for (let i = a.length - 1; i > 0; i--) { s ^= s << 13; s >>>= 0; s ^= s >> 17; s >>>= 0; s ^= s << 5; s >>>= 0; const j = s % (i + 1); [a[i], a[j]] = [a[j], a[i]]; }
  return a.slice(0, Math.min(k, a.length)).sort((x, y) => x - y);
}

const out = { generatedAt: new Date().toISOString(), eq: EQ, fee: FEE, horizonMin: HORIZON, maxRounds: MAX_ROUNDS, configs: CFG, coins: {} };

for (const [coin, spec] of Object.entries(COINS)) {
  const bars = loadNdjson(path.join(RPT, spec.file));
  const sig = buildSignals(bars);
  const lastPx = bars[bars.length - 1].c;
  const res = {
    bars: bars.length,
    range: [new Date(bars[0].ts).toISOString(), new Date(bars[bars.length - 1].ts).toISOString()],
    lastPx, absThrPct: r4(sig.absThr), volRatioThr: r2(sig.vrThr),
    rv: { p50: r4(sig.rvP50), p90: r4(sig.rvP90), p95: r4(sig.rvP95), p99: r4(sig.rvP99) },
    events: sig.events.length,
    groups: {},
    byConfig: [],
  };
  // 入场点分组
  const evSet = new Set(sig.events);
  const nearEv = (i) => { for (let d = -HORIZON; d <= HORIZON; d++) if (evSet.has(i + d)) return true; return false; };
  const rvHighCand = [], rvLowCand = [], anyCand = [];
  for (let i = 200; i < bars.length - HORIZON - 1; i++) {
    if (!Number.isFinite(sig.rv[i])) continue;
    anyCand.push(i);
    if (sig.rv[i] >= sig.rvP90 && !nearEv(i)) rvHighCand.push(i);
    if (sig.rv[i] < sig.rvP50) rvLowCand.push(i);
  }
  const eventIdx = sig.events.filter((i) => i + HORIZON < bars.length);
  res.groups = { event: eventIdx.length, rvHigh: rvHighCand.length, rvLow: rvLowCand.length, any: anyCand.length };

  for (const cfg of CFG) {
    const sizing = solveLots(cfg, spec.ctVal, spec.lot, lastPx);
    const row = { id: cfg.id, sizing, groups: {} };
    row.groups.event = runGroup(bars, sig, eventIdx, cfg, sizing);
    if (cfg.id === 'G-A' || cfg.id === 'G-C' || cfg.id === 'G-E') {
      row.groups.rvHigh = runGroup(bars, sig, pickIdxs(rvHighCand, 800, 7), cfg, sizing);
      row.groups.rvLow = runGroup(bars, sig, pickIdxs(rvLowCand, 800, 11), cfg, sizing);
      row.groups.any = runGroup(bars, sig, pickIdxs(anyCand, 800, 13), cfg, sizing);
    }
    // 熔断线距离：价格还要再走多远才触发 stop
    if (sizing.notionals.length) {
      const p0 = lastPx, capUsd = sizing.capUsd, stopUsd = (cfg.stopPct / 100) * capUsd;
      const n = sizing.notionals, L = n.length;
      const trg = Array.from({ length: L }, (_, k) => p0 * (1 - cfg.step / 100) ** k);
      const f = (p) => {
        let Ln = 0, Lq = 0;
        for (let k = 0; k < L; k++) { if (trg[k] >= p) { Ln += n[k]; Lq += n[k] / trg[k]; } }
        if (!Ln) return 0;
        const tot = Ln * (p / (Ln / Lq) - 1);
        const sN = n[0], sQ = n[0] / p0;
        return tot + sN * (1 - p / (sN / sQ));
      };
      let lo = p0 * 0.5, hi = p0;
      if (f(lo) > -stopUsd) { row.stopDistPct = null; row.stopReachUsdAtHalf = r2(f(lo)); }
      else { for (let it = 0; it < 60; it++) { const mid = (lo + hi) / 2; if (f(mid) <= -stopUsd) lo = mid; else hi = mid; } row.stopDistPct = r3((lo / p0 - 1) * 100); }
      row.ddAtLastLayerPctOfCap = r2((f(trg[L - 1]) / capUsd) * 100);
    }
    res.byConfig.push(row);
  }
  out.coins[coin] = res;
}

fs.writeFileSync(path.join(RPT, 'grid-study-v2.json'), JSON.stringify(out, null, 1));

for (const [coin, res] of Object.entries(out.coins)) {
  console.log(`\n########## ${coin}  bars=${res.bars}  ${res.range[0].slice(0, 16)} ~ ${res.range[1].slice(0, 16)}  lastPx=${res.lastPx}`);
  console.log(`  σ1m P50/P90/P95/P99 = ${res.rv.p50}/${res.rv.p90}/${res.rv.p95}/${res.rv.p99}  |r|门槛 ${res.absThrPct}%  量比门槛 ${res.volRatioThr}`);
  console.log(`  事件 ${res.events}  分组样本 ${JSON.stringify(res.groups)}`);
  for (const row of res.byConfig) {
    const s = row.sizing;
    console.log(`\n[${row.id}] cap $${s.capUsd} fill ${s.filled}/${s.filled} n1Ideal $${r2(s.n1Ideal)} n1 $${r2(s.notionals[0])} (${s.quantErrPct}%) 张数 [${s.lots}] 名义 [${s.notionals.map(r2)}] 倍数 [${s.effScale}]`);
    console.log(`  保证金 $${r2(s.margin)} (${r2((s.margin / EQ) * 100)}% eq) fits=${s.fits} | 熔断线 $${r2((row.groups.event ? 1 : 1) * 0 + (out.configs.find((c) => c.id === row.id).stopPct / 100) * s.capUsd)} 需再走 ${row.stopDistPct == null ? '永不触发' : row.stopDistPct + '%'} | 到最外层浮亏 ${row.ddAtLastLayerPctOfCap}% of cap`);
    for (const [g, m] of Object.entries(row.groups)) {
      if (!m) continue;
      console.log(`  ${g.padEnd(7)} n=${String(m.n).padStart(4)} mean ${String(m.mean).padStart(7)} med ${String(m.median).padStart(7)} p05 ${String(m.p05).padStart(7)} worst ${String(m.min).padStart(7)} 亏损率 ${m.lossProb} stop率 ${m.stopRate} 轮 ${m.avgRounds} 层 ${m.avgMaxLayer} 满层率 ${m.fullFillRate} 峰值M $${m.peakMarginMax} CI[${m.ci95}]`);
    }
  }
}