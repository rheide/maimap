// Run with node engine/test/viewer-performance.cjs. Test the shipped worker functions.
const assert=require('node:assert/strict');
const crypto=require('node:crypto');
const src=require('node:fs').readFileSync(require.resolve('../../viewer.js'),'utf8');
function extract(name,indent=''){
    const start=src.indexOf(indent+'function '+name+'(');
    assert(start>=0);
    const end=src.indexOf('\n'+indent+'}',start);
    return Function('return '+src.slice(start,end+indent.length+2))();
}
const digest=extract('meshSHA256');
for(const size of [0,3,55,56,63,64,65,65536]){
    const data=crypto.randomBytes(size);
    assert.equal(digest(data),crypto.createHash('sha256').update(data).digest('hex'));
}
const openings=extract('openings','    '),stitch=extract('stitch');
const tile={width:128,depth:128},palette=[23,41];
for(const roof of [3,6]){
    const detail=[[1,76,0,roof,1,1,0,0],[0,68,0,2,4,2,1,0],
        [2,76,0,2,2,2,0,0],[18,76,0,roof,1,1,0,0],[18,68,0,2,1,1,1,0]];
    const spans=openings(detail,new Set([0]),2,0,0,palette,tile);
    assert.equal(spans.size,1);
    assert.deepEqual(spans.get(0),[0,68,0,2,2,2,41,0,76]);
    const rows=[[0,76,0,2,2,2,23,0],[2,76,0,2,2,2,23,0]];
    stitch(rows,2,new Map([[2,[0,68]],[8194,[2,68]]]),null,0,0,palette,tile,spans);
    assert.deepEqual(rows.slice(2),[[0,76,1,4,2,1,23,0],[2,69,1,4,2,8,23,0]]);
}
console.log('Grid openings and LAN mesh keys passed');
