const BASE='https://www.okx.com';
const sleep=ms=>new Promise(r=>setTimeout(r,ms));
async function get(u){ for(let i=0;i<5;i++){ try{ const r=await fetch(BASE+u,{headers:{accept:'application/json'}}); const t=await r.text(); let j; try{j=JSON.parse(t)}catch(e){ await sleep(1500); continue; } if(j.code!=='0'){ await sleep(2000); continue; } return j.data||[]; }catch(e){ await sleep(1000);} } return null; }
const fam=process.argv[2]||'BTC-USDT';
const MAXP=Number(process.argv[3]||1200);
const t0=Date.now();
let cur=null,pages=0,total=0,oldest=null,stop='page-cap';
const marks=[];
while(pages<MAXP){
  let u='/api/v5/public/liquidation-orders?instType=SWAP&instFamily='+fam+'&state=filled&limit=100';
  if(cur!==null) u+='&after='+cur;
  const d=await get(u); pages++;
  if(d===null){ stop='request-failed@'+pages; break; }
  if(!d.length){ stop='empty-page@'+pages; break; }
  const det=d.flatMap(x=>(x.details||[]).map(y=>Number(y.ts)));
  if(!det.length){ stop='no-details@'+pages; break; }
  const mn=Math.min(...det);
  total+=det.length;
  if(cur!==null && mn>=cur){ stop='no-progress@'+pages; break; }
  cur=mn-1; oldest=mn;
  if(pages%100===0){ marks.push({page:pages,total,oldest,utc:new Date(oldest).toISOString(),backHours:+(((Date.now()-oldest)/3600000).toFixed(1)),elapsedSec:+(((Date.now()-t0)/1000).toFixed(0))}); console.error('page '+pages+' backH='+(((Date.now()-oldest)/3600000).toFixed(1))); }
}
console.log(JSON.stringify({family:fam,pages,totalDetails:total,oldestTs:oldest,oldestUtc:oldest?new Date(oldest).toISOString():null,backHours:oldest?+(((Date.now()-oldest)/3600000).toFixed(2)):null,stopReason:stop,marks,elapsedSec:+(((Date.now()-t0)/1000).toFixed(1))},null,1));