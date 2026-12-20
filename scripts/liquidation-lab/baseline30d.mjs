// 30 天 1H 基线 + 盘口流动性 + 5m 领先滞后（自采，独立于 subagent 脚本）
// 口径：RV = 1H 对数收益的滚动标准差（%）；分位基于过去 30 天自身样本
const BASE = 'https://www.okx.com';
const sleep = (ms) => new Promise(r => setTimeout(r, ms));
async function j(path, tries = 4) {
  for (let i = 0; i < tries; i++) {
    try {
      const r = await fetch(BASE + path, { headers: { 'User-Agent': 'okexalpha-lab/1.0' } });
      const t = await r.json();
      if (t.code === '0') return t.data;
      if (i === tries - 1) throw new Error(path + ' code=' + t.code + ' msg=' + t.msg);
    } catch (e) { if (i === tries - 1) throw e; }
    await sleep(400 * (i + 1));
  }
}
async function candles(instId, bar, want) {
  const out = [];
  let after = '';
  while (out.length < want) {
    const d = await j('/api/v5/market/history-candles?instId=' + instId + '&bar=' + bar + '&limit=100' + (after ? '&after=' + after : ''));
    if (!d.length) break;
    for (const c of d) out.push({ ts: +c[0], o: +c[1], h: +c[2], l: +c[3], c: +c[4], vol: +c[5], volCcyQuote: +c[7] });
    after = d[d.length - 1][0];
    await sleep(120);
  }
  out.sort((a, b) => a.ts - b.ts);
  const dedup = []; const seen = new Set();
  for (const x of out) if (!seen.has(x.ts)) { seen.add(x.ts); dedup.push(x); }
  return dedup;
}
const pct = (arr, p) => { const s = [...arr].filter(Number.isFinite).sort((a, b) => a - b); if (!s.length) return null; const i = (s.length - 1) * p; const lo = Math.floor(i), hi = Math.ceil(i); return s[lo] + (s[hi] - s[lo]) * (i - lo); };
const mean = (a) => a.reduce((x, y) => x + y, 0) / a.length;
const sd = (a) => { const m = mean(a); return Math.sqrt(a.reduce((s, x) => s + (x - m) ** 2, 0) / (a.length - 1)); };
const corr = (a, b) => { const n = Math.min(a.length, b.length); const x = a.slice(0, n), y = b.slice(0, n);
  const mx = mean(x), my = mean(y); let sxy = 0, sxx = 0, syy = 0;
  for (let i = 0; i < n; i++) { sxy += (x[i] - mx) * (y[i] - my); sxx += (x[i] - mx) ** 2; syy += (y[i] - my) ** 2; }
  return sxy / Math.sqrt(sxx * syy); };
const pctlOf = (arr, v) => { const s = arr.filter(Number.isFinite).sort((a, b) => a - b); let k = 0; while (k < s.length && s[k] < v) k++; return k / s.length; };

for (const inst of ['BTC-USDT-SWAP', 'ETH-USDT-SWAP']) {
  const ccy = inst.split('-')[0];
  const h1 = await candles(inst, '1H', 760);
  const m1 = await candles(inst, '1m', 4320);
  const oi5 = (await j('/api/v5/rubik/stat/contracts/open-interest-volume?ccy=' + ccy + '&period=5m')).map(r => ({ ts: +r[0], oi: +r[1], vol: +r[2] })).sort((a, b) => a.ts - b.ts);
  const rets = h1.slice(1).map((c, i) => Math.log(c.c / h1[i].c));
  const rv = []; // 24h 滚动
  for (let i = 24; i <= rets.length; i++) rv.push(sd(rets.slice(i - 24, i)) * 100);
  const dailySd = (() => { const out = []; for (let d = 0; d + 24 <= rets.length; d += 24) out.push(sd(rets.slice(d, d + 24)) * 100); return out; })();
  const last = rv[rv.length - 1], last24 = rv.slice(-24);
  const m1ret = m1.slice(1).map((c, i) => Math.log(c.c / m1[i].c));
  const absm = m1ret.map(Math.abs).map(x => x * 100);
  // ATR14 (1m), 百分比
  const tr = []; for (let i = 1; i < m1.length; i++) tr.push(Math.max(m1[i].h - m1[i].l, Math.abs(m1[i].h - m1[i - 1].c), Math.abs(m1[i].l - m1[i - 1].c)));
  const atr14 = tr.slice(-14 * 60).reduce((a, b) => a + b, 0) / (14 * 60);
  const atrPct = atr14 / m1[m1.length - 1].c * 100;
  // 5m RV 与 ΔOI / taker 失衡
  const m5 = []; for (let i = 0; i + 5 <= m1ret.length; i += 5) { const s = m1ret.slice(i, i + 5); m5.push({ ts: m1[i * 1].ts, rv: sd(s) * 100, ret: s.reduce((a, b) => a + b, 0) }); }
  const oiMap = new Map(oi5.map(x => [Math.floor(x.ts / 300000) * 300000, x]));
  const pairs = []; let prevOi = null;
  for (const b of m5) { const k = Math.floor(b.ts / 300000) * 300000; const o = oiMap.get(k); if (!o) continue;
    if (prevOi != null) pairs.push({ ts: b.ts, rv: b.rv, dOi: (o.oi - prevOi) / prevOi * 100, vol: o.vol, ret: b.ret }); prevOi = o.oi; }
  const dOiAbs = pairs.map(p => Math.abs(p.dOi));
  const lagCorr = [];
  for (let L = -6; L <= 6; L++) {
    const a = [], b2 = [];
    for (let i = 0; i < pairs.length; i++) { const j2 = i + L; if (j2 < 0 || j2 >= pairs.length) continue; a.push(Math.abs(pairs[j2].dOi)); b2.push(pairs[i].rv); }
    lagCorr.push({ lag5m: L, r: +corr(a, b2).toFixed(3), n: a.length });
  }
  // 盘口
  const bk = await j('/api/v5/market/books?instId=' + inst + '&sz=400');
  const ob = bk[0]; const bids = ob.bids.map(x => [+x[0], +x[1]]), asks = ob.asks.map(x => [+x[0], +x[1]]);
  const mid = (bids[0][0] + asks[0][0]) / 2, ctVal = inst.startsWith('BTC') ? 0.01 : inst.startsWith('ETH') ? 0.1 : 0.1;
  const spreadBps = (asks[0][0] - bids[0][0]) / mid * 1e4;
  const depthUsd = (side, pctBand) => side === 'bid'
    ? bids.filter(([p]) => p >= mid * (1 - pctBand)).reduce((s, [p, q]) => s + p * q * ctVal, 0)
    : asks.filter(([p]) => p <= mid * (1 + pctBand)).reduce((s, [p, q]) => s + p * q * ctVal, 0);
  const slip = (usd, dir) => { // 吃单滑点 bps
    let left = usd, cost = 0, qty = 0; const book = dir === 'buy' ? asks : bids;
    for (const [p, q] of book) { const avail = p * q * ctVal; const take = Math.min(left, avail); cost += take; qty += take / p; left -= take; if (left <= 1e-9) break; }
    if (left > 1e-9) return null;
    const avg = cost / qty; return Math.abs(avg / mid - 1) * 1e4;
  };
  console.log('=== ' + inst + ' ===');
  console.log('1H 样本: ' + h1.length + ' 根, ' + new Date(h1[0].ts).toISOString() + ' ~ ' + new Date(h1[h1.length - 1].ts).toISOString());
  console.log('1m 样本: ' + m1.length + ' 根, ' + new Date(m1[0].ts).toISOString() + ' ~ ' + new Date(m1[m1.length - 1].ts).toISOString());
  console.log('RV24h 当前=' + last.toFixed(2) + '%  分位=' + (pctlOf(rv.slice(0, -1), last) * 100).toFixed(1) + '%');
  console.log('RV24h 分布 P10/25/50/75/90/95/99 = ' + [0.1, 0.25, 0.5, 0.75, 0.9, 0.95, 0.99].map(p => pct(rv, p).toFixed(2)).join(' / '));
  console.log('日 sigma 分布 P50/P90/P99 = ' + [0.5, 0.9, 0.99].map(p => pct(dailySd, p).toFixed(2)).join(' / ') + '  (n=' + dailySd.length + ' 天)');
  console.log('1m |r| P50/P90/P99 = ' + [0.5, 0.9, 0.99].map(p => pct(absm, p).toFixed(3)).join(' / ') + '%  max=' + Math.max(...absm).toFixed(2) + '%');
  console.log('ATR14(1m, 近14小时) = ' + atr14.toFixed(4) + '  = ' + atrPct.toFixed(3) + '% of px');
  console.log('5m ΔOI 与 5m RV 相关: 同期 r=' + corr(dOiAbs, pairs.map(p => p.rv)).toFixed(3) + '  n=' + pairs.length);
  console.log('领先滞后 (lag 为 ΔOI 相对 RV 的 5m 位移, 负=ΔOI 领先): ' + lagCorr.map(x => x.lag5m + ':' + x.r).join(' '));
  console.log('盘口: mid=' + mid + ' 价差=' + spreadBps.toFixed(2) + 'bps');
  console.log('  深度 ±0.5%/±1%/±2%: bid ' + [0.005, 0.01, 0.02].map(p => depthUsd('bid', p).toFixed(0)).join(' / ') + ' | ask ' + [0.005, 0.01, 0.02].map(p => depthUsd('ask', p).toFixed(0)).join(' / '));
  console.log('  吃单滑点 1万/5万/20万美元: buy ' + [1e4, 5e4, 2e5].map(u => { const v = slip(u, 'buy'); return v == null ? 'N/A' : v.toFixed(2); }).join(' / ') + 'bps | sell ' + [1e4, 5e4, 2e5].map(u => { const v = slip(u, 'sell'); return v == null ? 'N/A' : v.toFixed(2); }).join(' / ') + 'bps');
  await sleep(300);
}
