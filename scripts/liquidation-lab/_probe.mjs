
const BASE='https://www.okx.com';
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function get(path){
  for(let i=0;i<4;i++){
    try{
      const r=await fetch(BASE+path,{headers:{'accept':'application/json'}});
      const t=await r.text();
      let j=null; try{j=JSON.parse(t);}catch(e){}
      return {status:r.status,json:j,raw:t.slice(0,200)};
    }catch(e){ await sleep(500*(i+1)); }
  }
  return {status:-1,json:null,raw:'fetch failed'};
}
const out={};
function note(k,v){out[k]=v;}
(async()=>{
  // 1m candles page size
  let g=await get('/api/v5/market/candles?instId=BTC-USDT-SWAP&bar=1m&limit=300'); await sleep(250);
  note('candles_300', {status:g.status, n:(g.json&&g.json.data||[]).length, code:g.json&&g.json.code, first:(g.json&&g.json.data||[])[0]});
  g=await get('/api/v5/market/history-candles?instId=BTC-USDT-SWAP&bar=1m&limit=100'); await sleep(250);
  note('hist_candles_100', {status:g.status, n:(g.json&&g.json.data||[]).length, code:g.json&&g.json.code, sample:(g.json&&g.json.data||[])[0]});
  g=await get('/api/v5/market/history-candles?instId=BTC-USDT-SWAP&bar=1H&limit=100'); await sleep(250);
  note('hist_candles_1H', {status:g.status, n:(g.json&&g.json.data||[]).length, first:(g.json&&g.json.data||[])[0], last:(g.json&&g.json.data||[]).slice(-1)[0]});
  g=await get('/api/v5/market/history-mark-price-candles?instId=BTC-USDT-SWAP&bar=1m&limit=100'); await sleep(250);
  note('mark_1m', {status:g.status, n:(g.json&&g.json.data||[]).length, sample:(g.json&&g.json.data||[])[0]});
  // liquidation
  const now=Date.now();
  g=await get('/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100'); await sleep(250);
  const ld=(g.json&&g.json.data)||[];
  note('liq_now', {status:g.status, n:ld.length, code:g.json&&g.json.code, firstDetail:ld[0]&&ld[0].details&&ld[0].details[0], ts:ld[0]&&ld[0].ts});
  // try paging back
  let cursor = ld.length && ld[ld.length-1].ts ? ld[ld.length-1].ts : now;
  let pages=0, oldest=Number(cursor), total=0, emptyAt=null;
  for(let i=0;i<12;i++){
    const r=await get('/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100&after='+oldest);
    await sleep(250);
    const d=(r.json&&r.json.data)||[];
    if(!d.length){ emptyAt=oldest; break; }
    pages++; total+=d.length;
    const t=Math.min(...d.map(x=>Number(x.ts)));
    if(t>=oldest){ emptyAt=oldest; break; }
    oldest=t;
  }
  note('liq_paging', {pages, total, oldest, now, spanMin: ((now-oldest)/60000).toFixed(1), emptyAt});
  // rubik
  g=await get('/api/v5/rubik/stat/contracts/open-interest-volume?ccy=BTC&period=5m'); await sleep(250);
  let d=(g.json&&g.json.data)||[];
  note('rubik_oi_5m', {status:g.status, n:d.length, oldest:d.length?d[d.length-1]:null, newest:d[0], code:g.json&&g.json.code});
  g=await get('/api/v5/rubik/stat/contracts/open-interest-volume?ccy=BTC&period=1H'); await sleep(250);
  d=(g.json&&g.json.data)||[];
  note('rubik_oi_1H', {status:g.status, n:d.length, oldest:d[d.length-1], newest:d[0]});
  g=await get('/api/v5/rubik/stat/taker-volume?ccy=BTC&instType=CONTRACTS&period=5m'); await sleep(250);
  d=(g.json&&g.json.data)||[];
  note('taker_5m', {status:g.status, n:d.length, oldest:d[d.length-1], newest:d[0], code:g.json&&g.json.code});
  // funding
  g=await get('/api/v5/public/funding-rate-history?instId=BTC-USDT-SWAP&limit=100'); await sleep(250);
  d=(g.json&&g.json.data)||[];
  note('funding', {status:g.status, n:d.length, oldest:d[d.length-1], newest:d[0]});
  // oi & books & instruments
  g=await get('/api/v5/public/open-interest?instType=SWAP&instId=BTC-USDT-SWAP'); await sleep(250);
  note('oi_now', g.json&&g.json.data);
  g=await get('/api/v5/market/books?instId=BTC-USDT-SWAP&sz=400'); await sleep(250);
  const bd=g.json&&g.json.data&&g.json.data[0];
  note('books', {status:g.status, bids:bd&&bd.bids.length, asks:bd&&bd.asks.length, topBid:bd&&bd.bids[0], topAsk:bd&&bd.asks[0], b0:bd&&bd.bids[399]});
  g=await get('/api/v5/public/instruments?instType=SWAP&instId=ETH-USDT-SWAP'); await sleep(250);
  const ins=g.json&&g.json.data&&g.json.data[0];
  note('eth_spec', ins?{ctVal:ins.ctVal, ctValCcy:ins.ctValCcy, tickSz:ins.tickSz, lotSz:ins.lotSz}:null);
  g=await get('/api/v5/public/instruments?instType=SWAP&instId=BTC-USDT-SWAP'); await sleep(250);
  const ins2=g.json&&g.json.data&&g.json.data[0];
  note('btc_spec', ins2?{ctVal:ins2.ctVal, ctValCcy:ins2.ctValCcy, tickSz:ins2.tickSz}:null);
  console.log(JSON.stringify(out,null,1));
})();
