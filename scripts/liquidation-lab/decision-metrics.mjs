// 决策指标基线：ADX 分布、效率比 ER、突破幅度、按档位的深度与吃单滑点
import fs from 'node:fs';
import path from 'node:path';
const DIR = path.resolve('reports/liquidation-lab');
const rd = (f) => fs.readFileSync(path.join(DIR, f), 'utf8').trim().split('\n').map((l) => JSON.parse(l));
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const q = (arr, p) => { const s = arr.filter(Number.isFinite).slice().sort((a, b) => a - b); if (!s.length) return NaN; const i = (s.length - 1) * p, lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };

function adxSeries(bars, period = 14) {
  const out = new Array(bars.length).fill(NaN);
  let atr = 0, pdm = 0, ndm = 0; const dx = [];
  for (let i = 1; i < bars.length; i++) {
    const up = bars[i].h - bars[i - 1].h, dn = bars[i - 1].l - bars[i].l;
    const pd = up > dn && up > 0 ? up : 0, nd = dn > up && dn > 0 ? dn : 0;
    const tr = Math.max(bars[i].h - bars[i].l, Math.abs(bars[i].h - bars[i - 1].c), Math.abs(bars[i].l - bars[i - 1].c));
    if (i <= period) { atr += tr; pdm += pd; ndm += nd; if (i === period) { atr /= period; pdm /= period; ndm /= period; } continue; }
    atr = (atr * (period - 1) + tr) / period; pdm = (pdm * (period - 1) + pd) / period; ndm = (ndm * (period - 1) + nd) / period;
    const pdi = atr > 0 ? 100 * pdm / atr : 0, ndi = atr > 0 ? 100 * ndm / atr : 0, s = pdi + ndi;
    dx.push(s > 0 ? 100 * Math.abs(pdi - ndi) / s : 0);
    if (dx.length >= period) { let a = mean(dx.slice(0, period)); for (let k = period; k < dx.length; k++) a = (a * (period - 1) + dx[k]) / period; out[i] = a; }
  }
  return out;
}
const er = (bars, i, n) => { if (i < n) return NaN; const seg = bars.slice(i - n, i + 1).map((x) => x.c);
  const net = Math.abs(seg[seg.length - 1] - seg[0]);
  let sum = 0; for (let k = 1; k < seg.length; k++) sum += Math.abs(seg[k] - seg[k - 1]); return sum > 0 ? Math.min(1, net / sum) : NaN; };

const out = {};
for (const inst of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const ccy = inst.split('-')[0];
  const bars = rd(inst + '_kline_1m_30d.ndjson');
  const bars5 = [];
  for (let i = 0; i + 5 <= bars.length; i += 5) { const s = bars.slice(i, i + 5);
    bars5.push({ ts: s[0].ts, o: s[0].o, h: Math.max(...s.map((x) => x.h)), l: Math.min(...s.map((x) => x.l)), c: s[4].c }); }
  const adx5 = adxSeries(bars5, 14).filter(Number.isFinite);
  const adx15 = adxSeries(bars5.filter((_, i) => i % 3 === 0), 14).filter(Number.isFinite);
  // ER 在 5m 序列上：30m = 6 根, 4h = 48 根
  const er30 = [], er4h = [];
  for (let i = 6; i < bars5.length; i++) er30.push(er(bars5, i, 6));
  for (let i = 48; i < bars5.length; i++) er4h.push(er(bars5, i, 48));
  // 突破幅度：近 20 根 5m 的高低点突破（以 ATR 归一）
  const brk = [];
  for (let i = 20; i < bars5.length; i++) {
    const hi = Math.max(...bars5.slice(i - 20, i).map((x) => x.h)), lo = Math.min(...bars5.slice(i - 20, i).map((x) => x.l));
    const c = bars5[i].c;
    brk.push(Math.max((c - hi) / c, (lo - c) / c) * 100);
  }
  const posBrk = brk.filter((x) => x > 0);
  out[ccy] = {
    adx5m: { p10: +q(adx5, 0.1).toFixed(1), p50: +q(adx5, 0.5).toFixed(1), p75: +q(adx5, 0.75).toFixed(1), p90: +q(adx5, 0.9).toFixed(1), p95: +q(adx5, 0.95).toFixed(1), p99: +q(adx5, 0.99).toFixed(1), n: adx5.length, last: +adx5[adx5.length - 1].toFixed(1) },
    adx15m: { p50: +q(adx15, 0.5).toFixed(1), p90: +q(adx15, 0.9).toFixed(1), p99: +q(adx15, 0.99).toFixed(1), last: +adx15[adx15.length - 1].toFixed(1) },
    er30m: { p10: +q(er30, 0.1).toFixed(3), p50: +q(er30, 0.5).toFixed(3), p90: +q(er30, 0.9).toFixed(3), p99: +q(er30, 0.99).toFixed(3) },
    er4h: { p10: +q(er4h, 0.1).toFixed(3), p50: +q(er4h, 0.5).toFixed(3), p90: +q(er4h, 0.9).toFixed(3), p99: +q(er4h, 0.99).toFixed(3) },
    breakout20Pct: { p50: +q(posBrk, 0.5).toFixed(3), p90: +q(posBrk, 0.9).toFixed(3), p99: +q(posBrk, 0.99).toFixed(3), freq: +(posBrk.length / brk.length).toFixed(3) },
  };
}

// 盘口深度：按"距 mid 的档数"与"累计名义"，以及针对具体下单量的滑点
const depth = {};
for (const inst of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const ccy = inst.split('-')[0];
  const book = await (await fetch('https://www.okx.com/api/v5/market/books?instId=' + inst + '&sz=400', { headers: { 'User-Agent': 'okexalpha-lab/1.0' } })).json();
  const ob = book.data[0];
  const bids = ob.bids.map((x) => [+x[0], +x[1]]), asks = ob.asks.map((x) => [+x[0], +x[1]]);
  const mid = (bids[0][0] + asks[0][0]) / 2;
  const ctVal = ccy === 'BTC' ? 0.01 : 0.1;
  const cum = (side, levels) => (side === 'bid' ? bids : asks).slice(0, levels).reduce((s, [p, qty]) => s + p * qty * ctVal, 0);
  const slip = (usd, dir) => { let left = usd, cost = 0, qty = 0; const book2 = dir === 'buy' ? asks : bids;
    for (const [p, qn] of book2) { const avail = p * qn * ctVal; const take = Math.min(left, avail); cost += take; qty += take / p; left -= take; if (left <= 1e-9) break; }
    if (left > 1e-9) return null; const avg = cost / qty; return Math.abs(avg / mid - 1) * 1e4; };
  const bestBid = bids[0][0], bestAsk = asks[0][0];
  depth[ccy] = {
    ts: new Date(Number(ob.ts)).toISOString(), mid, bestBid, bestAsk,
    spreadBps: +((bestAsk - bestBid) / mid * 1e4).toFixed(3),
    top5BidUsd: Math.round(cum('bid', 5)), top5AskUsd: Math.round(cum('ask', 5)),
    top20BidUsd: Math.round(cum('bid', 20)), top20AskUsd: Math.round(cum('ask', 20)),
    top50BidUsd: Math.round(cum('bid', 50)), top50AskUsd: Math.round(cum('ask', 50)),
    depthBpsTo: { // 吃穿 top20 / top50 需要的价格偏移
      bid20Bps: +((mid - bids[Math.min(19, bids.length - 1)][0]) / mid * 1e4).toFixed(2),
      ask20Bps: +((asks[Math.min(19, asks.length - 1)][0] - mid) / mid * 1e4).toFixed(2),
      bid50Bps: +((mid - bids[Math.min(49, bids.length - 1)][0]) / mid * 1e4).toFixed(2),
      ask50Bps: +((asks[Math.min(49, asks.length - 1)][0] - mid) / mid * 1e4).toFixed(2),
    },
    slipBps: Object.fromEntries([50, 100, 400, 1000, 5000, 20000].map((u) => [u, { buy: slip(u, 'buy') == null ? null : +slip(u, 'buy').toFixed(2), sell: slip(u, 'sell') == null ? null : +slip(u, 'sell').toFixed(2) }])),
  };
}
const all = { generatedAt: new Date().toISOString(), decisionMetrics: out, depth };
fs.writeFileSync(path.join(DIR, 'decision-metrics.json'), JSON.stringify(all, null, 1));
console.log(JSON.stringify(all, null, 1));
