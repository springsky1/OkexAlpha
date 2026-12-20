#!/usr/bin/env node
/**
 * OKX 公开 REST 数据采集器 —— 爆仓/波动率实验数据底稿
 * 用法:
 *   node collect.mjs --inst BTC-USDT-SWAP,ETH-USDT-SWAP --bars 4320 --out reports/liquidation-lab --liq-minutes 12
 */
import fs from 'node:fs';
import path from 'node:path';

const BASE = process.env.OKX_BASE || 'https://www.okx.com';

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
const INSTS = String(argv.inst || 'BTC-USDT-SWAP').split(',').map(s => s.trim()).filter(Boolean);
const BARS = Number(argv.bars || 4320);
const OUT = path.resolve(argv.out || 'reports/liquidation-lab');
const LIQ_MIN = Number(argv['liq-minutes'] === undefined ? 0 : argv['liq-minutes']);
const RPS = Math.min(Number(argv.rps || 4), 5);
const RATE_MS = Math.ceil(1000 / RPS);

const sleep = ms => new Promise(r => setTimeout(r, ms));
const nowIso = () => new Date().toISOString();

let nextSlot = 0;
async function slot() {
  const t = Date.now();
  const at = Math.max(t, nextSlot);
  nextSlot = at + RATE_MS;
  if (at > t) await sleep(at - t);
}

const stats = { requests: 0, retries: 0, errors: [] };

async function getJson(url, tries) {
  tries = tries || 6;
  let lastErr = null;
  for (let i = 0; i < tries; i++) {
    await slot();
    stats.requests++;
    try {
      const r = await fetch(url, { headers: { accept: 'application/json', 'user-agent': 'liq-lab/1.0' } });
      const txt = await r.text();
      let j = null;
      try { j = JSON.parse(txt); } catch (e) { lastErr = 'bad-json:' + txt.slice(0, 80); }
      if (r.status === 429) { lastErr = 'http-429'; await sleep(1200 * (i + 1)); stats.retries++; continue; }
      if (!j) { await sleep(400 * (i + 1)); stats.retries++; continue; }
      if (j.code && j.code !== '0') {
        lastErr = 'okx-code:' + j.code + ':' + (j.msg || '');
        if (j.code === '50011') { await sleep(1500 * (i + 1)); stats.retries++; continue; }
        if (j.code === '51001' || j.code === '51000') return { ok: false, code: j.code, msg: j.msg, data: [] };
        await sleep(400 * (i + 1)); stats.retries++; continue;
      }
      return { ok: true, code: '0', data: j.data || [] };
    } catch (e) {
      lastErr = String((e && e.message) || e);
      await sleep(600 * (i + 1));
      stats.retries++;
    }
  }
  stats.errors.push({ url, err: lastErr });
  return { ok: false, code: 'client', msg: lastErr, data: [] };
}

const q = p => BASE + p;

async function pageCandles(instId, bar, want, mark) {
  const ep = mark ? '/api/v5/market/history-mark-price-candles' : '/api/v5/market/history-candles';
  const seen = new Map();
  let cursor = null;
  let pages = 0;
  let stopReason = 'target';
  while (seen.size < want) {
    const lim = Math.min(100, want - seen.size);
    let url = q(ep + '?instId=' + instId + '&bar=' + bar + '&limit=' + lim);
    if (cursor) url += '&after=' + cursor;
    const j = await getJson(url);
    pages++;
    if (!j.ok) { stopReason = 'error:' + j.msg; break; }
    const d = j.data;
    if (!d.length) { stopReason = 'empty-page'; break; }
    let added = 0;
    for (const row of d) {
      if (!seen.has(row[0])) { seen.set(row[0], row); added++; }
    }
    const oldest = d[d.length - 1][0];
    if (!added || (cursor && Number(oldest) >= Number(cursor))) { stopReason = 'no-progress'; break; }
    cursor = oldest;
    if (pages > 400) { stopReason = 'page-cap'; break; }
  }
  const rows = [...seen.values()].sort((a, b) => Number(a[0]) - Number(b[0]));
  return { rows, pages, stopReason };
}

async function pageFunding(instId, want) {
  const seen = new Map();
  let cursor = null;
  let pages = 0;
  let stop = 'target';
  while (seen.size < want) {
    const lim = Math.min(100, want - seen.size);
    let url = q('/api/v5/public/funding-rate-history?instId=' + instId + '&limit=' + lim);
    if (cursor) url += '&after=' + cursor;
    const j = await getJson(url);
    pages++;
    if (!j.ok) { stop = 'error'; break; }
    if (!j.data.length) { stop = 'empty-page'; break; }
    let added = 0;
    for (const r of j.data) { if (!seen.has(r.fundingTime)) { seen.set(r.fundingTime, r); added++; } }
    const oldest = j.data[j.data.length - 1].fundingTime;
    if (!added || (cursor && Number(oldest) >= Number(cursor))) { stop = 'no-progress'; break; }
    cursor = oldest;
    if (pages > 40) { stop = 'page-cap'; break; }
  }
  return { rows: [...seen.values()].sort((a, b) => Number(a.fundingTime) - Number(b.fundingTime)), pages, stop };
}

function writeNdjson(file, rows) {
  const fd = fs.openSync(file, 'w');
  for (const r of rows) fs.writeSync(fd, JSON.stringify(r) + '\n');
  fs.closeSync(fd);
  return rows.length;
}

function csvLine(cols) { return cols.map(c => (c === null || c === undefined ? '' : String(c))).join(','); }
function writeCsv(file, header, rows) {
  const fd = fs.openSync(file, 'w');
  fs.writeSync(fd, csvLine(header) + '\n');
  for (const r of rows) fs.writeSync(fd, csvLine(r) + '\n');
  fs.closeSync(fd);
  return rows.length;
}

async function probeLiqDepth(family) {
  const probe = { endpoint: '/api/v5/public/liquidation-orders', family, pages: [], stopReason: null };
  const first = await getJson(q('/api/v5/public/liquidation-orders?instType=SWAP&instFamily=' + family + '&state=filled&limit=100'));
  probe.firstCallOk = first.ok;
  probe.msg = first.msg || null;
  if (!first.ok) { probe.stopReason = 'error:' + first.msg; return probe; }
  probe.t0 = Date.now();
  probe.firstPageOrders = first.data.length;
  probe.firstPageDetails = first.data.reduce((a, x) => a + (x.details ? x.details.length : 0), 0);
  let cur = first.data.length ? Number(first.data[first.data.length - 1].ts) : Date.now();
  probe.pages.push({ page: 1, orders: first.data.length, minTs: first.data.length ? Math.min(...first.data.map(x => Number(x.ts))) : null, maxTs: first.data.length ? Math.max(...first.data.map(x => Number(x.ts))) : null });
  for (let i = 2; i <= 24; i++) {
    const j = await getJson(q('/api/v5/public/liquidation-orders?instType=SWAP&instFamily=' + family + '&state=filled&limit=100&after=' + cur));
    if (!j.ok) { probe.stopReason = 'error:' + j.msg; break; }
    if (!j.data.length) { probe.stopReason = 'empty-page@' + i; break; }
    const mn = Math.min(...j.data.map(x => Number(x.ts)));
    probe.pages.push({ page: i, orders: j.data.length, minTs: mn, maxTs: Math.max(...j.data.map(x => Number(x.ts))) });
    if (mn >= cur) { probe.stopReason = 'no-progress@' + i; break; }
    cur = mn;
  }
  probe.oldestTs = cur;
  probe.backfillMinutes = +(((probe.t0 - cur) / 60000).toFixed(2));
  probe.totalPages = probe.pages.length;
  probe.totalOrders = probe.pages.reduce((a, p) => a + p.orders, 0);
  return probe;
}

async function pollLiquidations(instIds, minutes, outDir) {
  const families = [...new Set(instIds.map(i => i.split('-').slice(0, 2).join('-')))];
  const store = new Map();
  const pollLog = [];
  const t0 = Date.now();
  const deadline = t0 + minutes * 60000;
  let round = 0;
  while (Date.now() < deadline) {
    round++;
    const rl = { round, at: Date.now(), families: {} };
    for (const fam of families) {
      const j = await getJson(q('/api/v5/public/liquidation-orders?instType=SWAP&instFamily=' + fam + '&state=filled&limit=100'));
      let added = 0, details = 0;
      if (j.ok) {
        for (const ord of j.data) {
          for (const d of (ord.details || [])) {
            details++;
            const key = [ord.instId, d.ts, d.side, d.posSide, d.bkPx, d.sz].join('|');
            if (!store.has(key)) { store.set(key, Object.assign({ instId: ord.instId, instFamily: fam, ordTs: Number(ord.ts) }, d)); added++; }
          }
        }
      }
      rl.families[fam] = { ok: j.ok, orders: j.data.length, details, added, msg: j.msg || null };
    }
    pollLog.push(rl);
    await sleep(Math.max(4000, families.length * RATE_MS));
  }
  const t1 = Date.now();
  const perInst = {};
  for (const inst of instIds) {
    const rows = [...store.values()].filter(d => d.instId === inst).sort((a, b) => Number(a.ts) - Number(b.ts));
    const f = path.join(outDir, inst + '_liq_observed.ndjson');
    writeNdjson(f, rows);
    perInst[inst] = { file: path.basename(f), n: rows.length, firstTs: rows.length ? Number(rows[0].ts) : null, lastTs: rows.length ? Number(rows[rows.length - 1].ts) : null };
  }
  return {
    windowStart: t0, windowEnd: t1, windowMinutes: +(((t1 - t0) / 60000).toFixed(2)),
    rounds: pollLog.length,
    roundsWithData: pollLog.filter(r => Object.values(r.families).some(f => f.details > 0)).length,
    emptyRounds: pollLog.filter(r => Object.values(r.families).every(f => f.details === 0)).length,
    perInst, pollLog
  };
}

async function main() {
  fs.mkdirSync(OUT, { recursive: true });
  const meta = { collectedAt: nowIso(), base: BASE, barsTarget: BARS, insts: {}, errors: [] };

  const specs = {};
  for (const inst of INSTS) {
    const j = await getJson(q('/api/v5/public/instruments?instType=SWAP&instId=' + inst));
    const d = j.ok && j.data[0] ? j.data[0] : null;
    specs[inst] = d ? { instId: d.instId, ctVal: Number(d.ctVal), ctValCcy: d.ctValCcy, ctType: d.ctType, tickSz: d.tickSz, lotSz: d.lotSz, minSz: d.minSz, listTime: Number(d.listTime), settleCcy: d.settleCcy } : null;
    if (!d) meta.errors.push({ inst, what: 'instruments', msg: j.msg });
  }
  meta.specs = specs;

  for (const inst of INSTS) {
    const per = { instId: inst };
    process.stderr.write('[' + nowIso() + '] kline1m ' + inst + '\n');
    const k1 = await pageCandles(inst, '1m', BARS, false);
    per.kline1m = { file: inst + '_kline_1m.ndjson', n: writeNdjson(path.join(OUT, inst + '_kline_1m.ndjson'), k1.rows), pages: k1.pages, stop: k1.stopReason, firstTs: k1.rows.length ? Number(k1.rows[0][0]) : null, lastTs: k1.rows.length ? Number(k1.rows[k1.rows.length - 1][0]) : null };

    process.stderr.write('[' + nowIso() + '] mark1m ' + inst + '\n');
    const mk = await pageCandles(inst, '1m', BARS, true);
    per.mark1m = { file: inst + '_mark_1m.ndjson', n: writeNdjson(path.join(OUT, inst + '_mark_1m.ndjson'), mk.rows), pages: mk.pages, stop: mk.stopReason, firstTs: mk.rows.length ? Number(mk.rows[0][0]) : null, lastTs: mk.rows.length ? Number(mk.rows[mk.rows.length - 1][0]) : null };

    process.stderr.write('[' + nowIso() + '] kline1H ' + inst + '\n');
    const k1h = await pageCandles(inst, '1H', 240, false);
    per.kline1h = { file: inst + '_kline_1h.ndjson', n: writeNdjson(path.join(OUT, inst + '_kline_1h.ndjson'), k1h.rows), pages: k1h.pages, stop: k1h.stopReason, firstTs: k1h.rows.length ? Number(k1h.rows[0][0]) : null, lastTs: k1h.rows.length ? Number(k1h.rows[k1h.rows.length - 1][0]) : null };

    const ccy = inst.split('-')[0];
    for (const period of ['5m', '1H', '1D']) {
      const j = await getJson(q('/api/v5/rubik/stat/contracts/open-interest-volume?ccy=' + ccy + '&period=' + period));
      const rows = (j.data || []).map(r => [Number(r[0]), Number(r[1]), Number(r[2])]).sort((a, b) => a[0] - b[0]);
      const f = path.join(OUT, inst + '_rubik_oi_' + period + '.csv');
      writeCsv(f, ['ts', 'oiUsd', 'volUsd'], rows);
      per['rubikOi_' + period] = { file: path.basename(f), n: rows.length, firstTs: rows.length ? rows[0][0] : null, lastTs: rows.length ? rows[rows.length - 1][0] : null, msg: j.ok ? null : j.msg };
    }
    for (const period of ['5m', '1H', '1D']) {
      const j = await getJson(q('/api/v5/rubik/stat/taker-volume?ccy=' + ccy + '&instType=CONTRACTS&period=' + period));
      const rows = (j.data || []).map(r => [Number(r[0]), Number(r[1]), Number(r[2])]).sort((a, b) => a[0] - b[0]);
      const f = path.join(OUT, inst + '_taker_' + period + '.csv');
      writeCsv(f, ['ts', 'sellVolUsd', 'buyVolUsd'], rows);
      per['taker_' + period] = { file: path.basename(f), n: rows.length, firstTs: rows.length ? rows[0][0] : null, lastTs: rows.length ? rows[rows.length - 1][0] : null, msg: j.ok ? null : j.msg };
    }
    const fr = await pageFunding(inst, 400);
    {
      const f = path.join(OUT, inst + '_funding.csv');
      writeCsv(f, ['fundingTime', 'fundingRate', 'realizedRate'], fr.rows.map(r => [Number(r.fundingTime), Number(r.fundingRate), Number(r.realizedRate)]));
      per.funding = { file: path.basename(f), n: fr.rows.length, pages: fr.pages, stop: fr.stop, firstTs: fr.rows.length ? Number(fr.rows[0].fundingTime) : null, lastTs: fr.rows.length ? Number(fr.rows[fr.rows.length - 1].fundingTime) : null };
    }
    const bk = await getJson(q('/api/v5/market/books?instId=' + inst + '&sz=400'));
    if (bk.ok && bk.data[0]) {
      const b = bk.data[0];
      const snap = { instId: inst, ts: Number(b.ts), fetchedAt: Date.now(), bids: b.bids.map(x => [Number(x[0]), Number(x[1])]), asks: b.asks.map(x => [Number(x[0]), Number(x[1])]) };
      fs.writeFileSync(path.join(OUT, inst + '_book_snapshot.json'), JSON.stringify(snap));
      per.bookSnapshot = { file: inst + '_book_snapshot.json', ts: Number(b.ts), bids: snap.bids.length, asks: snap.asks.length };
    } else {
      meta.errors.push({ inst, what: 'books', msg: bk.msg });
      per.bookSnapshot = null;
    }
    const oi = await getJson(q('/api/v5/public/open-interest?instType=SWAP&instId=' + inst));
    per.openInterestNow = oi.ok && oi.data[0] ? { ts: Number(oi.data[0].ts), oi: Number(oi.data[0].oi), oiCcy: Number(oi.data[0].oiCcy), oiUsd: Number(oi.data[0].oiUsd) } : null;
    meta.insts[inst] = per;
  }

  const liqProbes = {};
  for (const inst of INSTS) {
    const fam = inst.split('-').slice(0, 2).join('-');
    if (liqProbes[fam]) continue;
    liqProbes[fam] = await probeLiqDepth(fam);
    process.stderr.write('[' + nowIso() + '] liqDepth ' + fam + ' pages=' + liqProbes[fam].totalPages + ' orders=' + liqProbes[fam].totalOrders + ' backMin=' + liqProbes[fam].backfillMinutes + ' stop=' + liqProbes[fam].stopReason + '\n');
  }
  for (const fam of Object.keys(liqProbes)) {
    fs.writeFileSync(path.join(OUT, fam + '_liq_probe.json'), JSON.stringify(liqProbes[fam], null, 1));
  }
  meta.liqProbes = liqProbes;

  if (LIQ_MIN > 0) {
    process.stderr.write('[' + nowIso() + '] polling liquidations ' + LIQ_MIN + 'min\n');
    const cov = await pollLiquidations(INSTS, LIQ_MIN, OUT);
    const trimmed = Object.assign({}, cov, { pollLog: cov.pollLog.slice(0, 8) });
    trimmed.pollLogNote = 'only first 8 rounds kept here; full log length=' + cov.pollLog.length;
    fs.writeFileSync(path.join(OUT, 'liq_poll_coverage.json'), JSON.stringify(trimmed, null, 1));
    meta.liqPolling = { windowStart: cov.windowStart, windowEnd: cov.windowEnd, windowMinutes: cov.windowMinutes, rounds: cov.rounds, roundsWithData: cov.roundsWithData, emptyRounds: cov.emptyRounds, perInst: cov.perInst };
  }

  meta.requests = stats.requests;
  meta.retries = stats.retries;
  meta.errors = meta.errors.concat(stats.errors);
  fs.writeFileSync(path.join(OUT, 'meta.json'), JSON.stringify(meta, null, 1));
  process.stderr.write('[' + nowIso() + '] DONE requests=' + stats.requests + ' retries=' + stats.retries + '\n');
  console.log(JSON.stringify({ out: OUT, requests: stats.requests }));
}

main().catch(e => { console.error(e); process.exit(1); });
