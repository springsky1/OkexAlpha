// 补充分析：基础率(base rate)、分方向不对称、真实强平分位数、持续性
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const rd = (f) => fs.readFileSync(path.join(DIR, f), 'utf8').trim().split('\n').map((l) => JSON.parse(l));
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return NaN; const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const corr = (x, y) => { const n = Math.min(x.length, y.length); const a = x.slice(0, n), b = y.slice(0, n); const ma = mean(a), mb = mean(b); let sab = 0, saa = 0, sbb = 0;
  for (let i = 0; i < n; i++) { sab += (a[i] - ma) * (b[i] - mb); saa += (a[i] - ma) ** 2; sbb += (b[i] - mb) ** 2; } return sab / Math.sqrt(saa * sbb); };

const out = {};
for (const inst of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const ccy = inst.split('-')[0];
  const bars = rd(inst + '_kline_1m_30d.ndjson');
  const n = bars.length;
  const ret = new Array(n).fill(0);
  for (let i = 1; i < n; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
  const rv1h = []; for (let i = 60; i <= n; i++) rv1h.push(sd(ret.slice(i - 60, i)) * 100);
  const p90 = q(rv1h, 0.9);
  // 5m 聚合
  const b5 = [];
  for (let i = 0; i + 5 <= n; i += 5) {
    const s = ret.slice(i, i + 5);
    b5.push({ ts: bars[i].ts,
      rv: sd(s) * 100,
      forced: bars.slice(i, i + 5).reduce((acc, b, k) => acc + b.vq * Math.abs(ret[i + k]), 0),
      vol: bars.slice(i, i + 5).reduce((a, b) => a + b.vq, 0),
      up: bars[i + 4].c > bars[i].o,
      absRet: Math.abs(Math.log(bars[i + 4].c / bars[i].o)) * 100 });
  }
  // 事件定义：future 12 个 5m（1h）的平均 RV 比前 12 个高 30% 且超过 P90
  const isEvent = (i) => { if (i < 12 || i + 12 > b5.length) return false;
    const after = mean(b5.slice(i, i + 12).map((x) => x.rv));
    const before = mean(b5.slice(i - 12, i).map((x) => x.rv));
    return after > before * 1.3 && after > p90; };
  // 基础率：所有时点
  let base = 0, tot = 0;
  for (let i = 12; i + 12 <= b5.length; i++) { tot++; if (isEvent(i)) base++; }
  const baseRate = base / tot;
  // 条件命中率
  const scan = [];
  const forcedSorted = b5.map((x) => x.forced).sort((a, b) => a - b);
  for (const p of [0.5, 0.75, 0.9, 0.95, 0.99]) {
    const th = q(forcedSorted, p);
    let hit = 0, cnt = 0;
    for (let i = 12; i + 12 <= b5.length; i++) { if (b5[i].forced < th) continue; cnt++; if (isEvent(i)) hit++; }
    scan.push({ pctl: p, thresholdUsd: Math.round(th), events: cnt, hitRate: +(hit / cnt).toFixed(3), lift: +(hit / cnt / baseRate).toFixed(2) });
  }
  // 分方向：爆多单（价格跌）后 vs 爆空单（价格涨）后的 RV
  const down = b5.filter((x) => !x.up), up = b5.filter((x) => x.up);
  const dir = {
    downBars: down.length, upBars: up.length,
    downRvMed: +q(down.map((x) => x.rv), 0.5).toFixed(3), upRvMed: +q(up.map((x) => x.rv), 0.5).toFixed(3),
    downForcedMed: Math.round(q(down.map((x) => x.forced), 0.5)), upForcedMed: Math.round(q(up.map((x) => x.forced), 0.5)),
  };
  // 爆仓代理的持续性：事件后的 RV 衰减曲线（0-6 小时）
  const decay = [];
  const evIdx = [];
  for (let i = 12; i + 72 <= b5.length; i++) if (b5[i].forced > q(forcedSorted, 0.99)) evIdx.push(i);
  for (const h of [0, 1, 2, 3, 4, 6]) {
    const vals = [];
    for (const i of evIdx) { const a = i + h * 12, b = Math.min(b5.length, a + 12); if (a >= b5.length) continue; vals.push(mean(b5.slice(a, b).map((x) => x.rv))); }
    decay.push({ hoursAfter: h, medRv: +q(vals, 0.5).toFixed(3), n: vals.length });
  }
  // 5m RV 自相关（持续性）
  const rvSeries = b5.map((x) => x.rv);
  const acf = [1, 2, 3, 6, 12].map((L) => ({ lag5m: L, acf: +corr(rvSeries.slice(0, -L), rvSeries.slice(L)).toFixed(3) }));
  out[ccy] = { baseRate: +baseRate.toFixed(3), baseEventCount: base, totalWindows: tot, p90Rv1h: +p90.toFixed(3), scan, dir, decay, rvAcf: acf, adxBase: null };
}

// 真实强平流分位数（实时采集）
let liveStats = null;
try {
  const rows = rd('liq_stream.ndjson');
  const perMinBTC = new Map();
  for (const r of rows) { if (r.family !== 'BTC-USDT') continue; const m = Math.floor(r.ts / 60000) * 60000; const n2 = r.sz * 0.01 * r.bkPx; perMinBTC.set(m, (perMinBTC.get(m) ?? 0) + n2); }
  const vals = [...perMinBTC.values()];
  liveStats = {
    totalEvents: rows.length, minutesCovered: vals.length,
    perMinuteUsd: { p50: Math.round(q(vals, 0.5)), p90: Math.round(q(vals, 0.9)), p99: Math.round(q(vals, 0.99)), max: Math.round(Math.max(...vals)), sum: Math.round(vals.reduce((a, b) => a + b, 0)) },
    singleOrderUsd: { p50: Math.round(q(rows.map((r) => r.sz * 0.01 * r.bkPx), 0.5)), p90: Math.round(q(rows.map((r) => r.sz * 0.01 * r.bkPx), 0.9)), max: Math.round(Math.max(...rows.map((r) => r.sz * 0.01 * r.bkPx))) },
    longLiquidatedShare: +(rows.filter((r) => r.posSide === 'long').length / rows.length).toFixed(3),
    windowSec: vals.length ? Math.round((Math.max(...perMinBTC.keys()) - Math.min(...perMinBTC.keys())) / 1000) : 0,
  };
} catch (e) { liveStats = { error: String(e.message || e) }; }

const out2 = { generatedAt: new Date().toISOString(), ...out, liveStats };
fs.writeFileSync(path.join(DIR, 'hypothesis-supp.json'), JSON.stringify(out2, null, 1));
console.log(JSON.stringify(out2, null, 1));
