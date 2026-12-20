// 资金费率、标记价基差、taker 失衡、成交额基线
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;

const out = {};
for (const ccy of ['BTC', 'ETH']) {
  // funding
  const fr = fs.readFileSync(path.join(DIR, ccy + '-USDT-SWAP_funding.csv'), 'utf8').trim().split('\n').slice(1)
    .map((l) => { const [t, r] = l.split(','); return { ts: +t, rate: +r * 100 }; }).sort((a, b) => a.ts - b.ts);
  const rates = fr.map((x) => x.rate);
  const ann = rates.map((x) => x * 3 * 365);
  // mark vs last 基差
  const markRaw = fs.readFileSync(path.join(DIR, ccy + '-USDT-SWAP_mark_1m.ndjson'), 'utf8').trim().split('\n').map((l) => JSON.parse(l));
  const lastRaw = fs.readFileSync(path.join(DIR, ccy + '-USDT-SWAP_kline_1m.ndjson'), 'utf8').trim().split('\n').map((l) => JSON.parse(l));
  const mark = markRaw.map((x) => (Array.isArray(x) ? { ts: +x[0], o: +x[1], h: +x[2], l: +x[3], c: +x[4] } : x));
  const last = lastRaw.map((x) => (Array.isArray(x) ? { ts: +x[0], o: +x[1], h: +x[2], l: +x[3], c: +x[4], vq: +x[7] } : x));
  const lastSorted = [...last].sort((a, b) => a.ts - b.ts), markSorted = [...mark].sort((a, b) => a.ts - b.ts);
  const basis = [];
  const n = Math.min(lastSorted.length, markSorted.length);
  for (let i = 0; i < n; i++) { const m = markSorted[markSorted.length - n + i], c = lastSorted[lastSorted.length - n + i]; if (c && m && c.c > 0) basis.push((m.c / c.c - 1) * 1e4); }
  // taker 1H 失衡
  const taker = fs.readFileSync(path.join(DIR, ccy + '-USDT-SWAP_taker_1H.csv'), 'utf8').trim().split('\n').slice(1)
    .map((l) => { const [t, s, b] = l.split(','); return { ts: +t, sell: +s, buy: +b }; });
  const imb = taker.filter((x) => x.buy + x.sell > 0).map((x) => (x.buy - x.sell) / (x.buy + x.sell));
  const volUsd = taker.map((x) => x.buy + x.sell);
  // 1m 成交额基线
  const bars = fs.readFileSync(path.join(DIR, ccy + '-USDT-SWAP_kline_1m_30d.ndjson'), 'utf8').trim().split('\n').map((l) => JSON.parse(l));
  const vq = bars.map((b) => b.vq);
  const hourly = []; for (let i = 0; i + 60 <= vq.length; i += 60) hourly.push(vq.slice(i, i + 60).reduce((a, b) => a + b, 0));
  out[ccy] = {
    funding: { n: fr.length, from: new Date(fr[0].ts).toISOString(), to: new Date(fr[fr.length - 1].ts).toISOString(),
      last: +rates[rates.length - 1].toFixed(4), p1: +q(rates, 0.01).toFixed(4), p50: +q(rates, 0.5).toFixed(4), p99: +q(rates, 0.99).toFixed(4),
      min: +Math.min(...rates).toFixed(4), max: +Math.max(...rates).toFixed(4),
      annP50: +q(ann, 0.5).toFixed(1), annP99: +q(ann, 0.99).toFixed(1), annMax: +Math.max(...ann).toFixed(1),
      pctPositive: +(rates.filter((x) => x > 0).length / rates.length).toFixed(3) },
    basisBps: { n: basis.length, p1: +q(basis, 0.01).toFixed(2), p50: +q(basis, 0.5).toFixed(2), p99: +q(basis, 0.99).toFixed(2), min: +Math.min(...basis).toFixed(2), max: +Math.max(...basis).toFixed(2) },
    takerImbalance1H: { n: imb.length, p10: +q(imb, 0.1).toFixed(3), p50: +q(imb, 0.5).toFixed(3), p90: +q(imb, 0.9).toFixed(3), last: +imb[imb.length - 1].toFixed(3) },
    hourlyVolUsd: { n: hourly.length, p10: Math.round(q(hourly, 0.1)), p50: Math.round(q(hourly, 0.5)), p90: Math.round(q(hourly, 0.9)), p99: Math.round(q(hourly, 0.99)), last: Math.round(hourly[hourly.length - 1]) },
  };
}
console.log(JSON.stringify(out, null, 1));
