#!/usr/bin/env node
/**
 * OKX 爆仓/波动率实验 —— 数据分析器
 * 用法: node analyze.mjs --dir reports/liquidation-lab [--long-dir reports/liquidation-lab/long] [--insts BTC-USDT-SWAP,ETH-USDT-SWAP]
 */
import fs from 'node:fs';
import path from 'node:path';

function parseArgs(argv) {
  const o = {};
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (!a.startsWith('--')) continue;
    const k = a.slice(2);
    const nxt = argv[i + 1];
    if (nxt === undefined || nxt.startsWith('--')) o[k] = 'true';
    else { o[k] = nxt; i++; }
  }
  return o;
}
const argv = parseArgs(process.argv.slice(2));
const DIR = path.resolve(argv.dir || 'reports/liquidation-lab');
const LONG = argv['long-dir'] ? path.resolve(argv['long-dir']) : null;

const MIN_PER_YEAR = 365 * 24 * 60;

function readNdjson(f) {
  if (!fs.existsSync(f)) return [];
  return fs.readFileSync(f, 'utf8').split('\n').filter(Boolean).map(l => JSON.parse(l));
}
function readCsv(f) {
  if (!fs.existsSync(f)) return [];
  const lines = fs.readFileSync(f, 'utf8').split('\n').filter(Boolean);
  if (!lines.length) return [];
  const hdr = lines[0].split(',');
  return lines.slice(1).map(l => {
    const c = l.split(',');
    const o = {};
    hdr.forEach((h, i) => { o[h] = c[i] === '' ? null : Number(c[i]); });
    return o;
  });
}
function readJson(f) { return fs.existsSync(f) ? JSON.parse(fs.readFileSync(f, 'utf8')) : null; }

function q(sorted, p) {
  if (!sorted.length) return null;
  const idx = (sorted.length - 1) * p;
  const lo = Math.floor(idx), hi = Math.ceil(idx);
  if (lo === hi) return sorted[lo];
  return sorted[lo] + (sorted[hi] - sorted[lo]) * (idx - lo);
}
function quantiles(arr, ps) {
  const s = arr.filter(v => v !== null && Number.isFinite(v)).slice().sort((a, b) => a - b);
  const o = { n: s.length };
  for (const p of ps) o['P' + p] = s.length ? +q(s, p / 100).toFixed(6) : null;
  o.max = s.length ? +s[s.length - 1].toFixed(6) : null;
  o.mean = s.length ? +(s.reduce((a, b) => a + b, 0) / s.length).toFixed(6) : null;
  return o;
}
function ranks(arr) {
  const idx = arr.map((v, i) => [v, i]).sort((a, b) => a[0] - b[0]);
  const r = new Array(arr.length).fill(0);
  let i = 0;
  while (i < idx.length) {
    let j = i;
    while (j + 1 < idx.length && idx[j + 1][0] === idx[i][0]) j++;
    const avg = (i + j) / 2 + 1;
    for (let k = i; k <= j; k++) r[idx[k][1]] = avg;
    i = j + 1;
  }
  return r;
}
function pearson(x, y) {
  const n = x.length;
  if (n < 3) return null;
  const mx = x.reduce((a, b) => a + b, 0) / n, my = y.reduce((a, b) => a + b, 0) / n;
  let sxy = 0, sxx = 0, syy = 0;
  for (let i = 0; i < n; i++) { const dx = x[i] - mx, dy = y[i] - my; sxy += dx * dy; sxx += dx * dx; syy += dy * dy; }
  if (sxx === 0 || syy === 0) return null;
  return sxy / Math.sqrt(sxx * syy);
}
function spearman(x, y) { return pearson(ranks(x), ranks(y)); }

function isoUtc(ms) { return new Date(ms).toISOString().replace('.000Z', 'Z'); }
function isoCst(ms) { return new Date(ms + 8 * 3600000).toISOString().replace('.000Z', '+08:00').replace('T', ' '); }
function span(a, b) { return { utc: isoUtc(a) + ' ~ ' + isoUtc(b), cst: isoCst(a) + ' ~ ' + isoCst(b), hours: +((b - a) / 3600000).toFixed(2) }; }

// ---------- 单品种分析 ----------
function analyzeInst(inst, dir, longDir, ctx) {
  const spec = ctx.specs[inst];
  const ctVal = spec ? spec.ctVal : null;
  const res = { instId: inst, spec: spec || null, dataGaps: [] };

  const kl = readNdjson(path.join(dir, inst + '_kline_1m.ndjson'))
    .map(r => ({ ts: Number(r[0]), o: +r[1], h: +r[2], l: +r[3], c: +r[4], vol: +r[5], volCcy: +r[6], volUsd: +r[7], confirm: r[8] }))
    .sort((a, b) => a.ts - b.ts);
  // 丢掉未收线的一根
  const closed = kl.filter(b => b.confirm === '1');
  const bars = closed.length ? closed : kl;
  if (!bars.length) { res.error = 'no kline'; return res; }

  const t0 = bars[0].ts, t1 = bars[bars.length - 1].ts + 60000;
  res.window1m = Object.assign({ bars: bars.length, firstTs: t0, lastTs: bars[bars.length - 1].ts }, span(t0, t1));

  // 1) 收益 / RV / ATR
  const r = bars.map((b, i) => i === 0 ? null : Math.log(b.c / bars[i - 1].c));
  const tr = bars.map((b, i) => {
    if (i === 0) return null;
    const pc = bars[i - 1].c;
    return Math.max(b.h - b.l, Math.abs(b.h - pc), Math.abs(b.l - pc));
  });
  function rvAt(i, w) {
    if (i - w + 1 < 1) return null;
    let s = 0, n = 0;
    for (let k = i - w + 1; k <= i; k++) { if (r[k] !== null) { s += r[k] * r[k]; n++; } }
    return Math.sqrt(s) * 100; // 百分比口径：窗口中 sqrt(sum r^2) * 100
  }
  const rv15 = bars.map((b, i) => rvAt(i, 15));
  const rv60 = bars.map((b, i) => rvAt(i, 60));
  const rv240 = bars.map((b, i) => rvAt(i, 240));
  // ATR(14) Wilder
  const atr14 = new Array(bars.length).fill(null);
  let atr = null;
  for (let i = 1; i < bars.length; i++) {
    if (i === 14) { let s = 0; for (let k = 1; k <= 14; k++) s += tr[k]; atr = s / 14; atr14[i] = atr; }
    else if (i > 14) { atr = (atr * 13 + tr[i]) / 14; atr14[i] = atr; }
  }
  const atrPct = atr14.map((a, i) => a === null ? null : a / bars[i].c * 100);
  const trPct = tr.map((t, i) => t === null ? null : t / bars[i].c * 100);

  res.returns = {
    perBar: '1m log return r_t = ln(C_t / C_{t-1})',
    std_pct: (() => { const s = r.filter(v => v !== null); const m = s.reduce((a, b) => a + b, 0) / s.length; return +(Math.sqrt(s.reduce((a, v) => a + (v - m) * (v - m), 0) / (s.length - 1)) * 100).toFixed(5); })(),
    mean_bps: +(((r.filter(v => v !== null)).reduce((a, b) => a + b, 0) / (r.length - 1)) * 10000).toFixed(4),
    quantiles: quantiles(r.map(v => v === null ? null : v * 10000), [1, 5, 25, 50, 75, 95, 99])
  };
  res.realizedVol = {
    definition: 'rv(w) = sqrt(sum_{i=t-w+1..t} r_i^2) * 100 ，即该窗口内的 1σ 价格变动百分比（非年化）。年化口径 rv_ann = rv(w) * sqrt(525600 / w)。',
    rv15m_pct: quantiles(rv15, [50, 75, 90, 95, 99]),
    rv1h_pct: quantiles(rv60, [50, 75, 90, 95, 99]),
    rv4h_pct: quantiles(rv240, [50, 75, 90, 95, 99]),
    rv1h_ann_pct: quantiles(rv60.map(v => v === null ? null : v * Math.sqrt(MIN_PER_YEAR / 60)), [50, 75, 90]),
    latest: { rv15m_pct: rv15[rv15.length - 1], rv1h_pct: rv60[rv60.length - 1], rv4h_pct: rv240[rv240.length - 1] }
  };
  res.atr = {
    atr14_pct: quantiles(atrPct, [50, 75, 90, 95, 99]),
    tr_pct: quantiles(trPct, [50, 75, 90, 95, 99]),
    atr14_pct_latest: atrPct[atrPct.length - 1]
  };

  // 2) 小时级 RV 分位表
  function hourlyRV(barsArr, retArr) {
    const buckets = new Map();
    for (let i = 0; i < barsArr.length; i++) {
      if (retArr[i] === null) continue;
      const h = Math.floor(barsArr[i].ts / 3600000) * 3600000;
      if (!buckets.has(h)) buckets.set(h, []);
      buckets.get(h).push(retArr[i]);
    }
    const out = [];
    for (const [h, rs] of buckets) {
      if (rs.length < 45) continue; // 至少 45 个 1m 收益，避免残缺小时
      out.push({ hour: h, rv: Math.sqrt(rs.reduce((a, v) => a + v * v, 0)) * 100, n: rs.length });
    }
    out.sort((a, b) => a.hour - b.hour);
    return out;
  }
  const hrv3d = hourlyRV(bars, r);
  res.hourlyRV_3d = {
    window: Object.assign({ hours: hrv3d.length, firstTs: hrv3d.length ? hrv3d[0].hour : null, lastTs: hrv3d.length ? hrv3d[hrv3d.length - 1].hour : null }, hrv3d.length ? span(hrv3d[0].hour, hrv3d[hrv3d.length - 1].hour + 3600000) : {}),
    quantiles: quantiles(hrv3d.map(x => x.rv), [50, 75, 90, 95, 99])
  };

  if (longDir) {
    const lk = readNdjson(path.join(longDir, inst + '_kline_1m.ndjson'))
      .map(r => ({ ts: Number(r[0]), o: +r[1], h: +r[2], l: +r[3], c: +r[4], confirm: r[8] }))
      .sort((a, b) => a.ts - b.ts).filter(b => b.confirm === '1');
    if (lk.length > bars.length) {
      const lr = lk.map((b, i) => i === 0 ? null : Math.log(b.c / lk[i - 1].c));
      const hrvL = hourlyRV(lk, lr);
      res.hourlyRV_long = {
        window: Object.assign({ hours: hrvL.length, firstTs: hrvL[0].hour, lastTs: hrvL[hrvL.length - 1].hour }, span(hrvL[0].hour, hrvL[hrvL.length - 1].hour + 3600000)),
        source: path.basename(longDir) + '/' + inst + '_kline_1m.ndjson',
        quantiles: quantiles(hrvL.map(x => x.rv), [50, 75, 90, 95, 99])
      };
      // 小时 RV 一阶自相关（持续性）
      const xs = hrvL.map(x => x.rv), ys = hrvL.slice(1).map(x => x.rv), xa = xs.slice(0, -1);
      res.hourlyRV_long.autocorr1 = spearman(xa, ys);
    }
  }

  // 3) 盘口
  const snap = readJson(path.join(dir, inst + '_book_snapshot.json'));
  if (snap && snap.bids.length && snap.asks.length) {
    const bids = snap.bids, asks = snap.asks;
    const bb = bids[0][0], ba = asks[0][0];
    const mid = (bb + ba) / 2;
    const notional = (px, sz) => px * sz * (ctVal || 0);
    function depthWithin(side, pct) {
      let usd = 0, qty = 0;
      for (const [px, sz] of side) {
        if (side === bids && px < mid * (1 - pct)) break;
        if (side === asks && px > mid * (1 + pct)) break;
        usd += notional(px, sz); qty += sz * (ctVal || 0);
      }
      return { usd: +usd.toFixed(0), base: +qty.toFixed(4) };
    }
    function slippage(side, targetUsd) {
      let usd = 0, base = 0;
      for (const [px, sz] of side) {
        const lvlUsd = notional(px, sz);
        const lvlBase = sz * (ctVal || 0);
        if (usd + lvlUsd <= targetUsd) { usd += lvlUsd; base += lvlBase; }
        else {
          const need = targetUsd - usd;
          const frac = lvlUsd > 0 ? need / lvlUsd : 0;
          usd += need; base += lvlBase * frac;
          break;
        }
      }
      const avg = base > 0 ? usd / base : null;
      return { filledUsd: +usd.toFixed(0), avgPx: avg ? +avg.toFixed(2) : null, slipBps: avg ? +(((avg / mid) - 1) * 10000).toFixed(3) : null };
    }
    res.orderBook = {
      ts: snap.ts, tsUtc: isoUtc(snap.ts), tsCst: isoCst(snap.ts),
      levels: { bids: bids.length, asks: asks.length },
      bestBid: bb, bestAsk: ba, mid: +mid.toFixed(2),
      spreadBps: +(((ba - bb) / mid) * 10000).toFixed(3),
      depth: {
        bid_0p5pct: depthWithin(bids, 0.005), bid_1pct: depthWithin(bids, 0.01), bid_2pct: depthWithin(bids, 0.02),
        ask_0p5pct: depthWithin(asks, 0.005), ask_1pct: depthWithin(asks, 0.01), ask_2pct: depthWithin(asks, 0.02)
      },
      slippage: {
        buy_10k: slippage(asks, 10000), buy_50k: slippage(asks, 50000), buy_200k: slippage(asks, 200000),
        sell_10k: slippage(bids, 10000), sell_50k: slippage(bids, 50000), sell_200k: slippage(bids, 200000)
      },
      bookRange: { bidPxLowest: bids[bids.length - 1][0], askPxHighest: asks[asks.length - 1][0], bidRangePct: +(((bids[bids.length - 1][0] / mid) - 1) * 100).toFixed(3), askRangePct: +(((asks[asks.length - 1][0] / mid) - 1) * 100).toFixed(3) }
    };
  }

  // 4) 强平
  const liq = readNdjson(path.join(dir, inst + '_liq_observed.ndjson'));
  const cov = readJson(path.join(dir, 'liq_poll_coverage.json'));
  if (cov) {
    const w = cov.perInst && cov.perInst[inst];
    const winMin = cov.windowMinutes;
    const rows = liq.filter(x => x.bkPx && x.sz).map(x => ({
      ts: Number(x.ts), px: +x.bkPx, sz: +x.sz, side: x.side, posSide: x.posSide,
      usd: +(+x.bkPx * +x.sz * (ctVal || 0)).toFixed(2)
    })).sort((a, b) => a.ts - b.ts);
    const perMin = new Map();
    for (const r2 of rows) {
      const m = Math.floor(r2.ts / 60000) * 60000;
      const o = perMin.get(m) || { count: 0, usd: 0, buyUsd: 0, sellUsd: 0 };
      o.count++; o.usd += r2.usd;
      if (r2.side === 'buy') o.buyUsd += r2.usd; else o.sellUsd += r2.usd;
      perMin.set(m, o);
    }
    const minutesObserved = Math.max(1, Math.round(winMin));
    // 完整分钟序列（含 0 强平的空分钟），用于真实基线分布
    const m0 = Math.floor((cov.windowStart || 0) / 60000) * 60000;
    const fullMinuteCounts = [], fullMinuteUsd = [];
    for (let m = m0; m <= m0 + (minutesObserved - 1) * 60000; m += 60000) {
      const o = perMin.get(m);
      fullMinuteCounts.push(o ? o.count : 0);
      fullMinuteUsd.push(o ? +o.usd.toFixed(2) : 0);
    }
    res.liquidations = {
      source: 'GET /api/v5/public/liquidation-orders?instType=SWAP&instFamily=' + inst.split('-').slice(0, 2).join('-') + '&state=filled (12s-4s 轮询实测)',
      window: Object.assign({ minutes: winMin, rounds: cov.rounds, roundsWithData: cov.roundsWithData, emptyRounds: cov.emptyRounds, firstTs: w ? w.firstTs : null, lastTs: w ? w.lastTs : null }, cov.windowStart ? span(cov.windowStart, cov.windowEnd) : {}),
      details: rows.length,
      notionalUsdTotal: +rows.reduce((a, b) => a + b.usd, 0).toFixed(2),
      perMinuteCount: Object.assign({}, quantiles(fullMinuteCounts, [50, 90, 99]), { zeroMinutes: fullMinuteCounts.filter(v => v === 0).length, minutesWithAny: perMin.size, observedMinutes: minutesObserved, max: Math.max(0, ...fullMinuteCounts) }),
      perMinuteUsd: Object.assign({}, quantiles(fullMinuteUsd, [50, 90, 99])),
      baselinePerMinuteCount: +(rows.length / minutesObserved).toFixed(4),
      baselinePerMinuteUsd: +(rows.reduce((a, b) => a + b.usd, 0) / minutesObserved).toFixed(2),
      singleEventUsd: quantiles(rows.map(x => x.usd), [50, 90, 99]),
      warning: '窗口仅 ' + winMin + ' 分钟，且 API 仅返回 filled 状态、只能回溯约 15-20 分钟；不可作为 30 日基线使用，只能作为“同一时段内量级参考”。'
    };
  }

  // 5) 5m 层面的相关性
  const rub5 = readCsv(path.join(dir, inst + '_rubik_oi_5m.csv'));
  const taker5 = readCsv(path.join(dir, inst + '_taker_5m.csv'));
  if (rub5.length > 10) {
    const b5 = new Map();
    // 从 1m 聚合 5m RV
    for (let i = 0; i < bars.length; i++) {
      if (r[i] === null) continue;
      const k = Math.floor(bars[i].ts / 300000) * 300000;
      const o = b5.get(k) || { sum: 0, n: 0, volUsd: 0 };
      o.sum += r[i] * r[i]; o.n++; o.volUsd += bars[i].volUsd;
      b5.set(k, o);
    }
    const rows = rub5.map(x => ({ ts: x.ts, oi: x.oiUsd, vol: x.volUsd })).filter(x => b5.has(x.ts));
    const tk = new Map(taker5.map(x => [x.ts, x]));
    const prevOi = new Map();
    rows.forEach((x, i) => { prevOi.set(x.ts, i > 0 ? rows[i - 1].oi : null); });
    const X = [], Y = [], VOLX = [], TKX = [], TS = [];
    for (const x of rows) {
      const b = b5.get(x.ts);
      if (!b || b.n < 4) continue;
      const rv = Math.sqrt(b.sum) * 100;
      const poi = prevOi.get(x.ts);
      if (poi === null || poi === undefined || poi <= 0) continue;
      X.push((x.oi - poi) / poi);
      VOLX.push(x.vol);
      Y.push(rv);
      TS.push(x.ts);
      const t = tk.get(x.ts);
      TKX.push(t && (t.buyVolUsd + t.sellVolUsd) > 0 ? (t.buyVolUsd - t.sellVolUsd) / (t.buyVolUsd + t.sellVolUsd) : null);
    }
    // 成交额相对 24h 基线（过去 288 根 5m 的中位数）
    const volRel = VOLX.map((v, i) => {
      if (i < 288) return null;
      const win = VOLX.slice(i - 288, i).slice().sort((a, b) => a - b);
      const med = win[Math.floor(win.length / 2)];
      return med > 0 ? v / med : null;
    });
    const pairs = (a, b) => {
      const ax = [], by = [];
      for (let i = 0; i < a.length; i++) if (a[i] !== null && b[i] !== null && Number.isFinite(a[i]) && Number.isFinite(b[i])) { ax.push(a[i]); by.push(b[i]); }
      return { n: ax.length, pearson: pearson(ax, by), spearman: spearman(ax, by) };
    };
    res.corr5m = {
      window: TS.length ? Object.assign({ bars: TS.length, firstTs: TS[0], lastTs: TS[TS.length - 1] }, span(TS[0], TS[TS.length - 1] + 300000)) : {},
      note: 'y = 该 5m bar 内 sqrt(sum r^2)*100；ΔOI 为相对上一根 5m 的百分比变化；imbalance=(buy-sell)/(buy+sell)。',
      dOi_vs_rv: pairs(X, Y),
      volRel24h_vs_rv: pairs(volRel, Y),
      takerImbalance_vs_rv: pairs(TKX, Y),
      lag: (() => {
        const out = [];
        for (let k = -6; k <= 6; k++) {
          const ax = [], by = [];
          for (let i = 0; i < Y.length; i++) {
            const j = i + k;
            if (j < 0 || j >= Y.length) continue;
            if (X[i] === null || !Number.isFinite(X[i])) continue;
            ax.push(X[i]); by.push(Y[j]);
          }
          out.push({ lag: k, meaning: k === 0 ? '同步' : (k > 0 ? 'ΔOI 领先 RV ' + k + ' 根 5m' : 'RV 领先 ΔOI ' + (-k) + ' 根 5m'), n: ax.length, spearman: ax.length > 5 ? +spearman(ax, by).toFixed(4) : null });
        }
        return out;
      })()
    };
  }

  // 6) 1H 层面（3 天窗口，用 taker 1H + rubik 1H + 1m 聚合 RV）
  const rub1h = readCsv(path.join(dir, inst + '_rubik_oi_1H.csv'));
  const taker1h = readCsv(path.join(dir, inst + '_taker_1H.csv'));
  if (rub1h.length > 12) {
    const hrv = new Map(hrv3d.map(x => [x.hour, x.rv]));
    const tk = new Map(taker1h.map(x => [x.ts, x]));
    const rows = rub1h.filter(x => hrv.has(x.ts));
    const A = [], B = [], C = [], H = [];
    for (let i = 1; i < rows.length; i++) {
      const x = rows[i], p = rows[i - 1];
      if (!p.oi) continue;
      const t = tk.get(x.ts);
      A.push((x.oi - p.oi) / p.oi);
      B.push(hrv.get(x.ts));
      C.push(t && (t.buyVolUsd + t.sellVolUsd) > 0 ? (t.buyVolUsd - t.sellVolUsd) / (t.buyVolUsd + t.sellVolUsd) : null);
      H.push(x.ts);
    }
    const pairsH = (a, b) => {
      const ax = [], by = [];
      for (let i = 0; i < a.length; i++) if (a[i] !== null && b[i] !== null && Number.isFinite(a[i]) && Number.isFinite(b[i])) { ax.push(a[i]); by.push(b[i]); }
      return { n: ax.length, pearson: ax.length > 3 ? +pearson(ax, by).toFixed(4) : null, spearman: ax.length > 3 ? +spearman(ax, by).toFixed(4) : null };
    };
    res.corr1h = {
      window: H.length ? Object.assign({ bars: H.length, firstTs: H[0], lastTs: H[H.length - 1] }, span(H[0], H[H.length - 1] + 3600000)) : {},
      dOi_vs_rv1h: pairsH(A, B),
      takerImbalance_vs_rv1h: pairsH(C, B),
      lag: (() => {
        const out = [];
        for (let k = -6; k <= 6; k++) {
          const ax = [], by = [];
          for (let i = 0; i < B.length; i++) {
            const j = i + k;
            if (j < 0 || j >= B.length) continue;
            if (!Number.isFinite(A[i])) continue;
            ax.push(A[i]); by.push(B[j]);
          }
          out.push({ lag: k, n: ax.length, spearman: ax.length > 5 ? +spearman(ax, by).toFixed(4) : null });
        }
        return out;
      })()
    };
    // 资金费率
    const fund = readCsv(path.join(dir, inst + '_funding.csv'));
    if (fund.length) {
      res.funding = {
        window: span(fund[0].fundingTime, fund[fund.length - 1].fundingTime),
        n: fund.length,
        rate: quantiles(fund.map(x => x.fundingRate * 100), [5, 50, 95]),
        annualized_pct: quantiles(fund.map(x => x.fundingRate * 100 * 3 * 365), [5, 50, 95])
      };
      // 资金费率与下一时段 RV
      const fmap = new Map(fund.map(x => [Math.floor(x.fundingTime / 3600000) * 3600000, x.fundingRate * 10000]));
      const fxA = [], fxB = [];
      for (const h of H) { if (fmap.has(h) && hrv.has(h)) { fxA.push(fmap.get(h)); fxB.push(hrv.get(h)); } }
      if (fxA.length > 5) res.funding.rateVsRv1h = { n: fxA.length, spearman: +spearman(fxA, fxB).toFixed(4) };
    }
  }

  return res;
}

function main() {
  const meta = readJson(path.join(DIR, 'meta.json'));
  const instsArg = argv.insts ? String(argv.insts).split(',') : (meta ? Object.keys(meta.insts) : []);
  const result = {
    generatedAt: new Date().toISOString(),
    dir: DIR,
    longDir: LONG,
    specs: meta ? meta.specs : null,
    collectMeta: meta ? { collectedAt: meta.collectedAt, requests: meta.requests, retries: meta.retries, errors: meta.errors } : null,
    insts: {}
  };
  for (const inst of instsArg) {
    try { result.insts[inst] = analyzeInst(inst, DIR, LONG, { specs: meta ? meta.specs : {} }); }
    catch (e) { result.insts[inst] = { error: String(e && e.message || e), stack: String(e && e.stack || '').slice(0, 400) }; }
  }
  fs.writeFileSync(path.join(DIR, 'analysis.json'), JSON.stringify(result, null, 1));
  console.log(JSON.stringify({ wrote: path.join(DIR, 'analysis.json'), insts: Object.keys(result.insts) }));
}
main();
