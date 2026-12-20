// 实时强平流采集：每 3 秒轮询 OKX liquidation-orders，向后翻页补齐，去重写 ndjson
// 用法: node live-liq-capture.mjs [分钟数=45]
import fs from 'node:fs';
import path from 'node:path';

const MINUTES = Number(process.argv[2] ?? 45);
const FAMILIES = ['BTC-USDT', 'ETH-USDT'];
const BASE = 'https://www.okx.com';
const OUT_DIR = path.resolve('reports/liquidation-lab');
fs.mkdirSync(OUT_DIR, { recursive: true });
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));

const seen = new Set();
const out = fs.createWriteStream(path.join(OUT_DIR, 'liq_stream.ndjson'), { flags: 'a' });
let total = 0;

async function fetchPage(family, after) {
  const q = '/api/v5/public/liquidation-orders?instType=SWAP&instFamily=' + family +
    '&state=filled&limit=100' + (after ? '&after=' + after : '');
  for (let i = 0; i < 3; i++) {
    try {
      const r = await fetch(BASE + q, { headers: { 'User-Agent': 'okexalpha-lab/1.0' } });
      const t = await r.json();
      if (t.code === '0') return t.data ?? [];
      if (i === 2) return [];
    } catch { /* retry */ }
    await sleep(300 * (i + 1));
  }
  return [];
}

async function pollOnce(family) {
  let after = '';
  for (let page = 0; page < 8; page++) {
    const data = await fetchPage(family, after);
    if (!data.length) break;
    let minTs = null, added = 0;
    for (const d of data) {
      for (const x of d.details ?? []) {
        const ts = Number(x.ts);
        const key = family + '|' + ts + '|' + x.bkPx + '|' + x.sz + '|' + x.side + '|' + x.posSide;
        if (!minTs || ts < minTs) minTs = ts;
        if (seen.has(key)) continue;
        seen.add(key);
        out.write(JSON.stringify({
          family, instId: d.instId, ts, iso: new Date(ts).toISOString(),
          side: x.side, posSide: x.posSide, bkPx: Number(x.bkPx), sz: Number(x.sz),
          bkLoss: Number(x.bkLoss), ccy: x.ccy,
        }) + '\n');
        added++; total++;
      }
    }
    if (minTs == null) break;
    after = String(minTs - 1);
    if (added === 0) break;
    await sleep(150);
  }
}

const t0 = Date.now();
const deadline = t0 + MINUTES * 60_000;
let round = 0;
while (Date.now() < deadline) {
  round++;
  for (const f of FAMILIES) await pollOnce(f);
  const el = Math.round((Date.now() - t0) / 1000);
  process.stdout.write('t=' + el + 's round=' + round + ' total=' + total + '\n');
  await sleep(3000);
}
out.end();
console.log('DONE total=' + total + ' elapsed=' + Math.round((Date.now() - t0) / 1000) + 's');
