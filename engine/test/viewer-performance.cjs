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
const wallStrips=extract('wallStrips','    ');
// A transparent roof above a framed facade. Preserve the missing band
// below the wall and use tile-local faces even at negative scene offsets.
for(const step of [2,4])for(const f of [0,1,4,5]){
    const dx=-128,dz=256,sign=f%2?-1:1;
    const roof=[dx,100,dz,2,step,step,99,0],lintel=[dx,66,dz,f,2,1,99,0];
    const rows=[roof,lintel,[dx+4,80,dz+4,f,2,21,99,0]];
    const inset=[4-(f<2?sign:0),80,4-(f>=4?sign:0),f,2,21,0,3];
    wallStrips(rows,1,[inset,[4,88,4,6,1,1,1,0],[4,67,4,f,2,13,1,0]],dx,dz,palette,step);
    assert.deepEqual(rows,[roof,lintel,[dx+4,80,dz+4,f,1,8,23,3],
        [dx+4,88,dz+4,f,1,1,41,0],[dx+4,89,dz+4,f,1,12,23,3],
        [dx+(f<2?4:5),80,dz+(f<2?5:4),f,1,21,23,3]]);
}
console.log('Grid facade materials and openings passed');
// Repeated native placements with irrelevant bits share geometry. A part,
// connected texture, biome tint or texture variant must remain distinct.
const packMesh=Function('appearance','return '+src.slice(src.indexOf('function packMesh('),src.indexOf('// All lanes share')))(extract('appearance'));
const face=[2,0,[[0,1,0],[0,1,1],[1,1,1],[1,1,0]],[[0,0],[0,1],[1,1],[1,0]]];
function native(extra,masks,rectangles=true){
    const model={kind:'native',faces:Array(6).fill(0),quads:[face],...extra};
    return packMesh(masks.map((mask,i)=>[i,70,-i,6,1,1,0,mask]),false,
        {images:[0],materials:[model]},false,rectangles);
}
for(const rectangles of [true,false]){
    const mesh=native({parts:[[2,true,[face]]]},[0,1,4,6],rectangles);
    assert.deepEqual(mesh.groups.map(g=>[g.copies,g.count]),[[2,4],[2,8]]);
    assert.equal(mesh.all.byteLength,12*32);
    for(const key of ['ctm','biomeColors','textureVariants'])
        assert.equal(native({[key]:key==='ctm'?0:{}},[0,1,256],rectangles).groups.length,3);
}
console.log('Native model grouping and mask checks passed');
