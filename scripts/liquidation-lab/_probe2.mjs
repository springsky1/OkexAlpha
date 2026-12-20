
const BASE='https://www.okx.com';
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function get(path){
  for(let i=0;i<4;i++){
    try{ const r=await fetch(BASE+path,{headers:{accept:'application/json'}}); const t=await r.text(); let j=null; try{j=JSON.parse(t);}catch(e){} return {status:r.status,json:j,raw:t.slice(0,120)}; }
    catch(e){ await sleep(400*(i+1)); }
  }
  return {status:-1,json:null,raw:'fail'};
}
const out={};
(async()=>{
  let g=await get('/api/v5/public/funding-rate-history?instId=BTC-USDT-SWAP&limit=100'); await sleep(250);
  let d=(g.json&&g.json.data)||[];
  out.funding={n:d.length, newest:d[0], oldest:d[d.length-1]};
  g=await get('/api/v5/public/open-interest?instType=SWAP&instId=BTC-USDT-SWAP'); await sleep(250);
  out.oi_now=g.json&&g.json.data;
  g=await get('/api/v5/market/books?instId=BTC-USDT-SWAP&sz=400'); await sleep(250);
  let bd=g.json&&g.json.data&&g.json.data[0];
  out.books={bids:bd&&bd.bids.length,asks:bd&&bd.asks.length,bb:bd&&bd.bids[0],ba:bd&&bd.asks[0],lastBid:bd&&bd.bids[bd.bids.length-1],lastAsk:bd&&bd.asks[bd.asks.length-1],ts:bd&&bd.ts};
  for(const id of ['BTC-USDT-SWAP','ETH-USDT-SWAP']){
    g=await get('/api/v5/public/instruments?instType=SWAP&instId='+id); await sleep(250);
    const i=g.json&&g.json.data&&g.json.data[0];
    out['spec_'+id]= i?{ctVal:i.ctVal,ctValCcy:i.ctValCcy,ctType:i.ctType,tickSz:i.tickSz,lotSz:i.lotSz,listTime:i.listTime}:null;
  }
  // taker volume periods
  for(const p of ['5m','1H','1D']){
    g=await get('/api/v5/rubik/stat/taker-volume?ccy=BTC&instType=CONTRACTS&period='+p); await sleep(250);
    d=(g.json&&g.json.data)||[];
    out['taker_'+p]={n:d.length,oldest:d[d.length-1],newest:d[0],code:g.json&&g.json.code};
  }
  // rubik OI volume 1D
  g=await get('/api/v5/rubik/stat/contracts/open-interest-volume?ccy=BTC&period=1D'); await sleep(250);
  d=(g.json&&g.json.data)||[];
  out.rubik_1D={n:d.length,oldest:d[d.length-1],newest:d[0]};
  // liquidation paging more carefully with per-page logging
  g=await get('/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100'); await sleep(250);
  d=(g.json&&g.json.data)||[];
  const log=[];
  let cursor=d.length?Number(d[d.length-1].ts):Date.now();
  let t0=Date.now();
  for(let i=0;i<20;i++){
    const r=await get('/api/v5/public/liquidation-orders?instType=SWAP&instFamily=BTC-USDT&state=filled&limit=100&after='+cursor); await sleep(260);
    const dd=(r.json&&r.json.data)||[];
    if(!dd.length){ log.push({page:i,empty:true,after:cursor}); break; }
    const ts=dd.map(x=>Number(x.ts));
    const mn=Math.min(...ts);
    log.push({page:i,n:dd.length,minTs:mn,maxTs:Math.max(...ts),after:cursor});
    if(mn>=cursor) break;
    cursor=mn;
  }
  out.liq_paging={initialN:d.length, log:log.slice(0,8), totalLog:log.length, spanMin:((Date.now()-cursor)/60000).toFixed(1)};
  // history-candles depth: how many pages back for 1m
  let cur=null, pages=0, oldest=null, total=0;
  for(let i=0;i<4;i++){
    const p='/api/v5/market/history-candles?instId=BTC-USDT-SWAP&bar=1m&limit=100'+(cur?('&after='+cur):'');
    const r=await get(p); await sleep(260);
    const dd=(r.json&&r.json.data)||[];
    if(!dd.length) break;
    pages++; total+=dd.length;
    oldest=dd[dd.length-1][0];
    cur=oldest;
  }
  out.candles_page={pages,total,oldest,spanH:oldest?((Date.now()-Number(oldest))/3600000).toFixed(1):null};
  console.log(JSON.stringify(out,null,1));
})();
