// 用 24h 真实强平明细做阈值扫描：分钟强平名义额 → 未来 1h RV 抬升概率（in-sample，仅 1430 分钟）
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const rd = (f) => fs.readFileSync(path.join(DIR, f), 'utf8').trim().split('\n').filter(Boolean).map((l) => JSON.parse(l));
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };
const out = {};
for (const [fam, ctVal, kf] of [['BTC-USDT', 0.01, 'BTC-USDT-SWAP_kline_1m_30d.ndjson'], ['ETH-USDT', 0.1, 'ETH-USDT-SWAP_kline_1m_30d.ndjson']]) {
  const liq = rd(fam + '_liq_backfill.ndjson');
  const bars = rd(kf).map((a) => Array.isArray(a) ? { ts: +a[0], c: +a[4] } : a);
  const idxOf = new Map(bars.map((b, i) => [b.ts, i]));
  const ret = new Array(bars.length).fill(0); for (let i = 1; i < bars.length; i++) ret[i] = Math.log(bars[i].c / bars[i - 1].c);
  const rv = (s, e) => sd(ret.slice(s, e)) * 100;
  const m = new Map();
  for (const r of liq) { const k = Math.floor(Number(r.ts) / 60000) * 60000; m.set(k, (m.get(k) || 0) + Number(r.bkPx) * Number(r.sz) * ctVal); }
  const tsList = [...m.keys()].sort((a, b) => a - b);
  const c0 = tsList[0], c1 = tsList[tsList.length - 1];
  const liqArr = bars.map((b) => m.get(b.ts) ?? 0);
  // 事件：分钟名义额 >= X，且 前 1h RV 未处于高位（避免"已经高波动"重复计数，间隔 60 分钟冷却）
  const rows = [];
  let lastEvt = -1e18;
  for (let i = 65; i < bars.length - 60; i++) {
    if (bars[i].ts < c0 || bars[i].ts > c1) continue;
    if (bars[i].ts - lastEvt < 3600000) continue;
    const pre = rv(i - 60, i), post = rv(i, i + 60);
    const jump = post / pre;
    rows.push({ i, liq: liqArr[i], pre, post, jump, up: jump >= 1.5 });
    if (liqArr[i] > 0) lastEvt = bars[i].ts;
  }
  const base = rows.filter((r) => r.up).length / rows.length;
  const scan = [];
  for (const p of [0.5, 0.75, 0.9, 0.95, 0.99]) {
    const thr = q(rows.map((r) => r.liq), p);
    const sel = rows.filter((r) => r.liq >= thr && r.liq > 0);
    const hit = sel.filter((r) => r.up).length / Math.max(1, sel.length);
    scan.push({ pctile: p, thrUsd: Math.round(thr), n: sel.length, hitRate: +hit.toFixed(3), lift: +(hit / base).toFixed(2), medianJump: +q(sel.map((r) => r.jump), 0.5).toFixed(2), preRVmedian: +q(sel.map((r) => r.pre), 0.2).toFixed(3) });
  }
  // 绝对阈值扫描（USDT）
  const absScan = [];
  for (const thr of [100e3, 250e3, 500e3, 1e6, 2e6, 5e6]) {
    const sel = rows.filter((r) => r.liq >= thr);
    if (sel.length < 5) { absScan.push({ thrUsd: thr, n: sel.length, note: 'too few' }); continue; }
    const hit = sel.filter((r) => r.up).length / sel.length;
    absScan.push({ thrUsd: thr, n: sel.length, hitRate: +hit.toFixed(3), lift: +(hit / base).toFixed(2), medianJump: +q(sel.map((r) => r.jump), 0.5).toFixed(2), p90Jump: +q(sel.map((r) => r.jump), 0.9).toFixed(2) });
  }
  out[fam] = { coverageMin: Math.round((c1 - c0) / 60000), baseRate: +base.toFixed(3), nMinuteRows: rows.length, pctlScan: scan, absScan };
}
fs.writeFileSync(path.join(DIR, 'liq-threshold-24h.json'), JSON.stringify({ generatedAt: new Date().toISOString(), out }, null, 1));
console.log(JSON.stringify(out, null, 1));
