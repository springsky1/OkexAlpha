const fs=require('fs');const R='reports/liquidation-lab/';
const pg=JSON.parse(fs.readFileSync(R+'param-design-grid.json','utf8'));
console.log('pg keys',Object.keys(pg));
console.log('pg.coins?',pg.coins?Object.keys(pg.coins):'none');
console.log(JSON.stringify(pg).slice(0,2200));
const inv=JSON.parse(fs.readFileSync(R+'grid-inventory.json','utf8'));
console.log('\ninv keys',Object.keys(inv));
console.log(JSON.stringify(inv).slice(0,1200));