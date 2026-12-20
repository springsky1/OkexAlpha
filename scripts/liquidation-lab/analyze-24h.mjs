// 24h 强平明细（9,229 条 BTC / 11,475 ETH）→ 分钟级名义额分布、阈值扫描、与 RV 的相关与领先滞后
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const rd = (f) => fs.readFileSync(path.join(DIR, f), 'utf8').trim().split('\n').filter(Boolean).map((l) => JSON.parse(l));
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return NaN; const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };

const contracts = { 'BTC-USDT': { ctVal: 0.01, kline: 'BTC-USDT-SWAP_kline_1m_30d.ndjson' }, 'ETH-USDT': { ctVal: 0.1, kline: 'ETH-USDT-SWAP_kline_1m_30d.ndjson' } };
const out = {};
for (const [fam, cfg] of Object.entries(contracts)) {
  const liq = rd(fam + '_liq_backfill.ndjson');
  // 探测字段
  const sample = liq[0];
  const px = Number(sample.bkPx ?? sample.px ?? 0);
  const rows = liq.map((r) => { const p = Number(r.bkPx ?? 0), sz = Number(r.sz ?? 0); return { ts: Number(r.ts), notional: p * sz * cfg.ctVal, side: r.side, posSide: r.posSide, px: p }; }).filter((r) => r.ts > 0 && r.notional > 0);
  const bars = rd(cfg.kline).map((a) => Array.isArray(a) ? { ts: +a[0], c: +a[4], vq: +a[7] } : a);
  const bmap = new Map(bars.map((b, i) => [b.ts, i]));
  const ret = new Array(bars.length).fill(0); for (let i = 1; i < bars.length; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
  const rv1h = new Array(bars.length).fill(NaN); for (let i = 60; i < bars.length; i++) rv1h[i] = sd(ret.slice(i - 60, i)) * 100;
  // 分钟聚合成交强平名义
  const m = new Map();
  for (const r of rows) { const k = Math.floor(r.ts / 60000) * 60000; const cur = m.get(k) || { n: 0, notional: 0, longLiq: 0, shortLiq: 0 }; cur.n++; cur.notional += r.notional; if (r.posSide === 'long') cur.longLiq += r.notional; else cur.shortLiq += r.notional; m.set(k, cur); }
  const covered = [...m.keys()].filter((k) => bmap.has(k));
  const liqSeries = bars.map((b) => m.get(b.ts)?.notional ?? 0);
  const cntSeries = bars.map((b) => m.get(b.ts)?.n ?? 0);
  // 5m 聚合
  const liq5 = [], rv5 = [], r56 = [];
  for (let i = 0; i + 5 <= bars.length; i += 5) {
    let s = 0; for (let k = i; k < i + 5; k++) s += liqSeries[k];
    liq5.push(s); rv5.push(sd(ret.slice(Math.max(1, i - 55), i + 5)) * 100); r56.push(Math.abs(ret.slice(i, i + 5).reduce((a, b) => a + b, 0)));
  }
  const covStart = Math.min(...covered), covEnd = Math.max(...covered);
  const covMin = (covEnd - covStart) / 60000;
  const liqMin = [...m.values()].map((x) => x.notional).filter((x) => x > 0);
  // 覆盖窗口内每分钟名义额分布
  const perMin = []; for (let k = covStart; k <= covEnd; k += 60000) perMin.push(m.get(k)?.notional ?? 0);
  // 事件定义：分钟名义额 >= P90/P95/P99
  const tot = liqMin.reduce((a, b) => a + b, 0);
  // 相关性：覆盖窗口内，分钟强平名义 vs |1m ret|，vs rv1h
  const xs = [], ys = [], zs = [], cs = [];
  for (let i = 0; i < bars.length; i++) { if (bars[i].ts < covStart || bars[i].ts > covEnd) continue; xs.push(liqSeries[i]); ys.push(Math.abs(ret[i])); zs.push(rv1h[i]); cs.push(cntSeries[i]); }
  const corr = (a, b) => { const ma = mean(a), mb = mean(b); let n1 = 0, d1 = 0, d2 = 0; for (let i = 0; i < a.length; i++) { n1 += (a[i] - ma) * (b[i] - mb); d1 += (a[i] - ma) ** 2; d2 += (b[i] - mb) ** 2; } return n1 / Math.sqrt(d1 * d2); };
  const lx = xs.map((x) => Math.log(1 + x));
  out[fam] = {
    details: rows.length, covStartUtc: new Date(covStart).toISOString(), covEndUtc: new Date(covEnd).toISOString(), covMin: +covMin.toFixed(0),
    totalNotionalUsd: Math.round(tot), perMinMedianUsd: Math.round(q(perMin, 0.5)), perMinP90: Math.round(q(perMin, 0.9)), perMinP95: Math.round(q(perMin, 0.95)), perMinP99: Math.round(q(perMin, 0.99)), perMinMax: Math.round(Math.max(...perMin)),
    perOrderMedian: Math.round(q(rows.map((r) => r.notional), 0.5)), perOrderP90: Math.round(q(rows.map((r) => r.notional), 0.9)), perOrderMax: Math.round(Math.max(...rows.map((r) => r.notional))),
    longLiqShare: +(rows.filter((r) => r.posSide === 'long').reduce((a, b) => a + b.notional, 0) / tot).toFixed(3),
    corr_liq_absRet: +corr(xs, ys).toFixed(3), corr_liq_rv1h: +corr(xs, zs).toFixed(3), corr_logliq_rv1h: +corr(lx, zs).toFixed(3),
    activeMinutes: perMin.filter((x) => x > 0).length, totalMinutes: perMin.length,
    liq5Quantiles: [0.5, 0.75, 0.9, 0.95, 0.99].map((p) => Math.round(q(liq5, p))),
  };
}
fs.writeFileSync(path.join(DIR, 'liq-24h-analysis.json'), JSON.stringify({ generatedAt: new Date().toISOString(), out }, null, 1));
console.log(JSON.stringify(out, null, 1));
