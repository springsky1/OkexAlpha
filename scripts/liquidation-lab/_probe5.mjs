// 深度回溯实测：用 details[].ts 作为 after 游标，能退回多远？
const BASE='https://www.okx.com';
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function get(u){ for(let i=0;i<4;i++){ try{ const r=await fetch(BASE+u,{headers:{accept:'application/json'}}); const t=await r.text(); const j=JSON.parse(t); if(j.code!=='0'){ await sleep(1200); continue; } return j.data||[]; }catch(e){ await sleep(800);} } return null; }
const fam=process.argv[2]||'BTC-USDT';
const t0=Date.now();
let cur=null, pages=0, totalDetails=0, oldestDetail=null, emptyAt=null, err=null;
const perPage=[];
while(pages<200){
  let u='/api/v5/public/liquidation-orders?instType=SWAP&instFamily='+fam+'&state=filled&limit=100';
  if(cur!==null) u+='&after='+cur;
  const d=await get(u);
  pages++;
  if(d===null){ err='request-failed@'+pages; break; }
  if(!d.length){ emptyAt=pages; break; }
  const det=d.flatMap(x=>(x.details||[]).map(y=>({ts:Number(y.ts)})));
  if(!det.length) break;
  const mn=Math.min(...det.map(x=>x.ts));
  totalDetails+=det.length;
  perPage.push({p:pages,n:det.length,mn,max:Math.max(...det.map(x=>x.ts))});
  if(cur!==null && mn>=cur){ err='no-progress@'+pages; break; }
  cur=mn-1;
  oldestDetail=mn;
  await sleep(200);
}
const out={family:fam,pages,totalDetails,oldestDetail, oldestUtc:new Date(oldestDetail).toISOString(), nowMinusOldestMin:+(((Date.now()-oldestDetail)/60000).toFixed(1)), stopReason:emptyAt?('empty-page@'+emptyAt):(err||'page-cap'), firstPages:perPage.slice(0,3), lastPages:perPage.slice(-3), elapsedSec:+(((Date.now()-t0)/1000).toFixed(1))};
console.log(JSON.stringify(out,null,1));