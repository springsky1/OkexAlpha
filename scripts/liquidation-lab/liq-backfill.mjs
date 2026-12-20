#!/usr/bin/env node
/**
 * 强平明细回溯采集 —— 用 details[].ts 作为 after 游标（订单级 ts 字段不存在）
 * 用法: node liq-backfill.mjs --inst BTC-USDT-SWAP,ETH-USDT-SWAP --hours 48 --out reports/liquidation-lab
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
const INSTS = String(argv.inst || 'BTC-USDT-SWAP').split(',').map(s => s.trim()).filter(Boolean);
const HOURS = Number(argv.hours || 48);
const OUT = path.resolve(argv.out || 'reports/liquidation-lab');
const SLEEP_MS = Number(argv.sleep || 120);
const BASE = 'https://www.okx.com';
const sleep = ms => new Promise(r => setTimeout(r, ms));
const nowIso = () => new Date().toISOString();

async function get(u) {
  for (let i = 0; i < 6; i++) {
    try {
      const r = await fetch(BASE + u, { headers: { accept: 'application/json' } });
      const t = await r.text();
      let j = null;
      try { j = JSON.parse(t); } catch (e) { await sleep(1500); continue; }
      if (j.code !== '0') { await sleep(2000); continue; }
      return j.data || [];
    } catch (e) { await sleep(1200); }
  }
  return null;
}

async function backfill(fam, hours) {
  const t0 = Date.now();
  const cutoff = t0 - hours * 3600000;
  let cur = null, pages = 0, total = 0, oldest = null, stop = 'target-reached';
  const rows = [];
  const heartbeat = [];
  while (pages < 5000) {
    let u = '/api/v5/public/liquidation-orders?instType=SWAP&instFamily=' + fam + '&state=filled&limit=100';
    if (cur !== null) u += '&after=' + cur;
    const d = await get(u);
    pages++;
    if (d === null) { stop = 'request-failed@' + pages; break; }
    if (!d.length) { stop = 'empty-page@' + pages; break; }
    let mn = Infinity, n = 0;
    for (const ord of d) {
      for (const det of (ord.details || [])) {
        const ts = Number(det.ts);
        if (ts < mn) mn = ts;
        n++;
        rows.push({ instId: ord.instId, instFamily: ord.instFamily || fam, uly: ord.uly || null, ts, time: Number(det.time || det.ts), bkPx: Number(det.bkPx), sz: Number(det.sz), side: det.side, posSide: det.posSide, bkLoss: Number(det.bkLoss || 0), ccy: det.ccy || '' });
      }
    }
    total += n;
    if (!n) { stop = 'no-details@' + pages; break; }
    if (cur !== null && mn >= cur) { stop = 'no-progress@' + pages; break; }
    oldest = mn;
    if (pages % 50 === 0) {
      heartbeat.push({ page: pages, total, backHours: +(((t0 - mn) / 3600000).toFixed(2)), elapsedSec: +(((Date.now() - t0) / 1000).toFixed(0)) });
      process.stderr.write('[' + nowIso() + '] ' + fam + ' page=' + pages + ' details=' + total + ' backH=' + ((t0 - mn) / 3600000).toFixed(2) + '\n');
    }
    if (mn < cutoff) { stop = 'cutoff-reached@' + pages; break; }
    cur = mn - 1;
    await sleep(SLEEP_MS);
  }
  return { family: fam, pages, details: total, oldestTs: oldest, oldestUtc: oldest ? new Date(oldest).toISOString() : null, backHours: oldest ? +(((Date.now() - oldest) / 3600000).toFixed(2)) : null, stopReason: stop, elapsedSec: +(((Date.now() - t0) / 1000).toFixed(1)), heartbeat, rows };
}

async function main() {
  fs.mkdirSync(OUT, { recursive: true });
  const report = { startedAt: nowIso(), requestedHours: HOURS, perFamily: {} };
  for (const inst of INSTS) {
    const fam = inst.split('-').slice(0, 2).join('-');
    if (report.perFamily[fam]) continue;
    const r = await backfill(fam, HOURS);
    const file = path.join(OUT, fam + '_liq_backfill.ndjson');
    const fd = fs.openSync(file, 'w');
    const rows = r.rows.sort((a, b) => a.ts - b.ts);
    for (const x of rows) fs.writeSync(fd, JSON.stringify(x) + '\n');
    fs.closeSync(fd);
    delete r.rows;
    r.file = path.basename(file);
    report.perFamily[fam] = r;
    process.stderr.write('[' + nowIso() + '] ' + fam + ' DONE pages=' + r.pages + ' details=' + r.details + ' backH=' + r.backHours + ' stop=' + r.stopReason + '\n');
  }
  report.finishedAt = nowIso();
  fs.writeFileSync(path.join(OUT, 'liq_backfill_meta.json'), JSON.stringify(report, null, 1));
  console.log(JSON.stringify(report.perFamily));
}
main().catch(e => { console.error(e); process.exit(1); });
