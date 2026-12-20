// 30 天 1m K 线深抓（每币 43200 根位），用于构造"级联代理"与 30 日事件研究
import fs from 'node:fs';
const BASE = 'https://www.okx.com';
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
async function j(path, tries = 5) {
  for (let i = 0; i < tries; i++) {
    try {
      const r = await fetch(BASE + path, { headers: { 'User-Agent': 'okexalpha-lab/1.0' } });
      const t = await r.json();
      if (t.code === '0') return t.data;
      if (i === tries - 1) throw new Error(t.code + ' ' + t.msg);
    } catch (e) { if (i === tries - 1) throw e; }
    await sleep(500 * (i + 1));
  }
}
for (const inst of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const out = new Map();
  let after = '';
  const want = 43200;
  let pages = 0;
  while (out.size < want) {
    const d = await j('/api/v5/market/history-candles?instId=' + inst + '&bar=1m&limit=300' + (after ? '&after=' + after : ''));
    if (!d || !d.length) break;
    for (const c of d) out.set(+c[0], { ts: +c[0], o: +c[1], h: +c[2], l: +c[3], c: +c[4], v: +c[5], vq: +c[7] });
    after = d[d.length - 1][0];
    pages++;
    if (pages % 20 === 0) process.stdout.write(inst + ' pages=' + pages + ' bars=' + out.size + ' oldest=' + new Date(Math.min(...out.keys())).toISOString() + '\n');
    await sleep(140);
    if (d.length < 300) break;
  }
  const arr = [...out.values()].sort((a, b) => a.ts - b.ts);
  fs.writeFileSync('reports/liquidation-lab/' + inst + '_kline_1m_30d.ndjson', arr.map((x) => JSON.stringify(x)).join('\n') + '\n');
  console.log(inst + ' saved bars=' + arr.length + ' ' + new Date(arr[0].ts).toISOString() + ' ~ ' + new Date(arr[arr.length - 1].ts).toISOString());
  await sleep(400);
}
