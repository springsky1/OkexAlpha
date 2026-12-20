// 补齐实时强平流覆盖时段的 1m K 线（30d 文件只到 02:18Z，流跑到 03:02Z）
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const BASE = 'https://www.okx.com';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function get(p) { for (let k = 0; k < 4; k++) { try { const r = await fetch(BASE + p); const j = await r.json(); if (j.code === '0') return j.data; } catch (e) {} await sleep(400); } return []; }
async function grab(instId, want) {
  const out = []; let after = null;
  while (out.length < want) {
    const q = '/api/v5/market/history-candles?instId=' + instId + '&bar=1m&limit=300' + (after ? '&after=' + after : '');
    const d = await get(q); if (!d.length) break;
    for (const r of d) out.push({ ts: +r[0], o: +r[1], h: +r[2], l: +r[3], c: +r[4], v: +r[5], vq: +r[7] });
    after = d[d.length - 1][0]; await sleep(120);
  }
  out.sort((a, b) => a.ts - b.ts);
  const seen = new Set(); const ded = out.filter((x) => (seen.has(x.ts) ? false : (seen.add(x.ts), true)));
  return ded.slice(-want);
}
for (const sym of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const bars = await grab(sym, 300);
  fs.writeFileSync(path.join(DIR, sym + '_kline_1m_recent.ndjson'), bars.map((b) => JSON.stringify(b)).join('\n'));
  console.log(sym, bars.length, new Date(bars[0].ts).toISOString(), '->', new Date(bars[bars.length - 1].ts).toISOString());
}