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
    assert.deepEqual(spans.get(0),[[0,68,0,2,2,2,41,0,76]]);
    const rows=[[0,76,0,2,2,2,23,0],[2,76,0,2,2,2,23,0]];
    stitch(rows,2,new Map([[2,[0,68]],[8194,[2,68]]]),null,0,0,palette,tile,spans);
    assert.deepEqual(rows.slice(2),[[0,76,1,4,2,1,23,0],[2,69,1,4,2,8,23,0]]);
}
// An arch spans the deck and the deck spans the river. Preserve both
// holes across facade bands and keep a beam that hangs below the deck.
for(const step of [2,4]){
    const dx=-128,dz=256,key=dx*4096+dz;
    const deck=[[0,104,0,6,1,1,0,0],[0,85,0,6,1,1,0,0],
        [0,84,0,2,step,step,0,0],[0,84,0,3,step,step,0,0],
        [step-1,82,step-1,6,1,1,0,0]];
    const lower=[0,62,0,2,step,step,1,0];
    const spans=openings([...deck,lower],new Set([0]),step,dx,dz,palette,tile);
    assert.deepEqual(spans.get(key).map(r=>[r[1],r[8]]),[[62,82],[85,104]]);
    const rows=[[dx,105,dz,2,step,step,23,0]];
    stitch(rows,step,new Map([[key+step,[0,62]]]),new Map([[4,[[66,90,1,5]]]]),dx,dz,palette,tile,spans);
    assert.deepEqual(rows.slice(1),[[dx,82,dz+step-1,4,step,4,41,5],[dx,104,dz+step-1,4,step,2,23,0]]);
    // An adjacent room with a wall or a solid pier lacks an exposed floor
    // under one strip. A gap in the next column must not punch through it.
    const blocked=openings([...deck,[0,62,0,2,step-1,step,1,0]],new Set([0]),step,dx,dz,palette,tile);
    assert.deepEqual(blocked.get(key).map(r=>r[1]),[85]);
}
// A floating hull has internal openings above an uneven hillside. The
// highest ground and lowest underside jointly delimit the clear region.
for(const step of [2,4]){
    const detail=[[0,66,0,2,step-1,step,1,0],[step-1,72,0,2,1,step,1,0],
        [0,181,0,3,step-1,step,0,0],[step-1,189,0,3,1,step,0,0],
        [0,181,0,2,1,1,0,0],[0,201,0,3,1,1,0,0]];
    const spans=openings(detail,new Set([0]),step,0,0,palette,tile);
    assert.deepEqual(spans.get(0).map(r=>[r[1],r[8]]),[[72,181],[181,201]]);
}
// Two uneven floors beneath the edge of a hull. The median terrain grid
// samples a top below the higher underside. The lower underside still fits.
{
    const detail=[[0,84,0,2,2,4,0,0],[0,192,0,3,2,4,0,0],
        [2,70,0,2,2,4,1,0],[2,184,0,3,2,4,0,0]];
    const spans=openings(detail,new Set([0]),4,0,0,palette,tile,new Map([[0,[0,186]]]));
    assert.deepEqual(spans.get(0).map(r=>[r[1],r[8]]),[[84,184]]);
}
// Different underside heights over the same water. A cable at 106
// used to hide the lower deck at 88 when scanned first, so a cell
// sampled at 93 grew a solid side all the way down to the river.
for(const step of [2,4])for(const cableFirst of [true,false]){
    const detail=[[0,62,0,2,step,step,1,0],
        [cableFirst?0:1,106,0,3,1,1,0,0],[cableFirst?1:0,88,0,3,1,1,0,0]];
    const spans=openings(detail,new Set([0]),step,0,0,palette,tile);
    assert.equal(spans.get(0)[0][8],88);
    const rows=[[0,93,0,2,step,step,23,0]];
    stitch(rows,step,new Map([[step,[0,62]]]),null,0,0,palette,tile,spans);
    assert.deepEqual(rows.slice(1),[[0,88,step-1,4,step,6,23,0]]);
    detail[2][1]=62+(step===2?4:16);
    assert.equal(openings(detail,new Set([0]),step,0,0,palette,tile).get(0)[0][8],detail[2][1]);
}
// A room has the same floor-to-ceiling gap as an open deck, but a
// column of renderer placements along its outside edge seals that wall.
const restoreTopData=extract('restoreTopData','    ');
for(const step of [2,4]){
    const room=[[0,69,0,6,1,1,0,0],[0,98,0,6,1,1,0,0]];
    const wall=Array.from({length:29},(_,i)=>[step-1,70+i,0,6,1,1,1,0]);
    const cells=detail=>openings(detail,new Set([0]),step,0,0,palette,tile);
    assert.equal(cells([...room,...wall]).size,0);
    assert.equal(cells([...room,...wall.slice(-2)]).size,1);
    const dx=-128,dz=256,top=[dx,68,dz,2,step,step,23,0],next=[dx+step,68,dz,2,step,step,23,11];
    const grid=new Map([[dx*4096+dz,top],[(dx+step)*4096+dz,next]]);
    restoreTopData([[0,68,0,6,1,1,0,1],[0,68,0,2,1,1,1,3],[0,40,0,2,1,1,0,12]],grid,dx,dz,palette,step);
    assert.equal(top[7],0);
    restoreTopData([[1,68,1,2,step,1,0,90]],grid,dx,dz,palette,step);
    assert.equal(top[7],90);
    assert.equal(next[7],11);
}
// A thin rib crosses a sampled deck, a cell that already kept its arch
// and a cell with no opening. Clip both horizontal faces and vertical runs.
const aboveDeck=extract('aboveDeck','    ');
{
    const dx=-32,dz=64,k=dx*4096+dz;
    const gap=[[dx,62,dz,2,4,4,23,0,84]];
    const spans=new Map([[k,gap],[k+4,gap]]);
    const tops=new Map([[k,[dx,85]],[k+4,[dx,105]],[k+8,[dx,85]]]);
    const detail=[[1,104,2,2,1,9,0,7],[1,83,2,0,9,10,1,9],[2,96,3,5,6,2,0,1],
        [3,85,1,2,1,1,1,0],[1,90,1,6,1,1,0,0]];
    assert.deepEqual(aboveDeck(detail,spans,tops,dx,dz,palette,4),[
        [dx+1,104,dz+2,2,1,2,23,7],[dx+1,86,dz+2,0,2,7,41,9],[dx+2,96,dz+3,5,2,2,23,1]]);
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
// The skin alone lets the street show through a tower. Even when CTM
// splits the facade into two-block runs, retain the real glazing and
// floor behind it. Never bridge an empty span with an invented floor.
const interiors=extract('interiorFaces','    ');
for(const step of [2,4])for(const f of [0,1,4,5]){
    const dir=f%2?1:-1,dx=-128,dz=1024;
    const wall=[dx+20,100,dz+20,f,1,2,23,0];
    const rows=[0,2,4,6].map(v=>[wall[0],100+v,wall[2],f,1,2,23,v]);
    const a=20+(f<2?dir*3:0),b=20+(f<2?0:dir*3);
    const faces=[[20,100,20,f,1,8,0,9],[a,104,b,2,1,1,1,0],
        [a,40,b,2,1,1,1,0],[80,104,80,2,1,1,1,0],[a,102,b,6,1,1,1,0]];
    const mats={23:{kind:'glass'},41:{kind:'cube'}};
    assert.deepEqual(interiors(rows,faces,dx,dz,palette,mats,step),
        [[20+dx,100,20+dz,f,1,8,23,9],[a+dx,104,b+dz,2,1,1,41,0]]);
    assert.equal(rows.length,0);
    assert.deepEqual(interiors([[...wall.slice(0,5),12,41,0]],faces,dx,dz,palette,mats,step),[]);
}
function capture(q){
    const model={kind:'captured',faces:Array(6).fill(0),variants:{0:Array(4).fill(q)}};
    return packMesh([0,3].map(x=>[x,1,1,6,1,1,0,0]),false,{images:[0],materials:[model]},false,true);
}
const repeated=capture([...face,false]);
assert.deepEqual(repeated.groups.map(g=>[g.modelKey,g.copies,g.count]),[[0,2,16]]);
assert.equal(capture([...face,true]).groups.length,0);
assert.equal(capture([2,0,face[2].map(([x,y,z])=>[x+.1,y,z]),face[3],false]).groups.length,1);
// Never use a rounded template if translating it changes even one bit.
const fraction=.50000012+2e-9;
const unsafe=Array.from({length:1000},(_,i)=>fraction+i*.000013)
    .find(v=>Math.fround(3+v)!==Math.fround(3+Math.fround(v)));
assert.ok(unsafe);
assert.equal(capture([2,0,face[2].map(([x,y,z])=>[x+unsafe,y,z]),face[3],false]).groups.length,0);
const mixed={kind:'captured',faces:Array(6).fill(0),variants:{0:[[...face,true],...Array(4).fill([...face,false])]}};
const glass=packMesh([0,3].map(x=>[x,1,1,6,1,1,0,0]),false,{images:[0],materials:[mixed]},false,true);
assert.deepEqual(glass.groups.map(g=>[g.copies,g.count]),[[2,16]]);
assert.equal(glass.centers.length,6);
assert.equal(glass.all.length,32*(16+8));
console.log('Glazed interiors and captured instances passed');
const north=extract('pointNorth'),project=extract('matrix');
for(const [width,height] of [[390,844],[1920,1080]])for(const tilt of [12,30,85]){
    for(const az of [0,45,90,111,180,224,270,359]){
        const m=project(az*Math.PI/180,tilt*Math.PI/180,[10,65,-120],width,height,500);
        const arrow=north(m,width,height)+Math.PI/4;
        const dx=(m[12]-m[8])*width-m[12]*width,dy=m[13]*height-(m[13]-m[9])*height;
        assert(Math.abs(Math.sin(arrow)-dx/Math.hypot(dx,dy))<1e-6);
        assert(Math.abs(-Math.cos(arrow)-dy/Math.hypot(dx,dy))<1e-6);
    }
}
console.log('Projected north matches the logo arrow in portrait and landscape');
const structureLayer=extract('structureLayer');
assert.equal(structureLayer({type:'Stronghold'},false),null);
assert.equal(structureLayer({type:'Stronghold',predicted:true,verified:true},false),null);
assert.equal(structureLayer({type:'Temple',subtype:'igloo',verified:true},false),'igloo');
assert.equal(structureLayer({type:'Temple',subtype:'witch_hut'},true),'witch_hut');
const underDeck=extract('underDeck','    ');
for(const step of [2,4]){
    // The outer balcony has air under it. The inset solid tower has no
    // opening hint of its own. Keep the source wall, never extrude the rim.
    const k=16*4096+32;
    const spans=new Map([[k,[[16,73,32,2,step,step,23,0,122]]]]);
    const tops=new Map([[k,[16,124]],[k+step*4096,[16+step,140]]]);
    const faces=[[step,68,0,1,step,64,1,0],[0,124,0,2,step,step,0,0]];
    assert.deepEqual(underDeck(faces,spans,tops,16,32,palette,step),[[16+step,73,32,1,step,49,41,0]]);
    assert.deepEqual(underDeck([],spans,tops,16,32,palette,step),[]);
}

// Snapshot URLs must survive region selection even when multiple regions are visible.
{
    const regionOf=new WeakMap();
    const stream=Function('regionOf','return '+extract('streamRegions').toString())(regionOf);
    const hashes=['a'.repeat(64),'b'.repeat(64)];
    const groups=['47244640229','42949672933','47244640228','42949672932','-1']
        .map(id=>({name:'history-region/2026-12-14T23-00-00Z/'+id}));
    const selected=groups.map(tile=>{regionOf.set(tile,tile);return {tile};});
    stream(selected);
    for(const group of groups)assert.equal(group.batch,undefined);
    const live=hashes.map(hash=>({name:'region-'+hash+'.json.gz'}));
    for(const group of live){regionOf.set(group,group);selected.push({tile:group});}
    stream(selected);
    for(const group of groups)assert.equal(group.batch,undefined);
    live.forEach((group,i)=>assert.equal(group.batch,'batch/regions/'+hashes.join('-')+'#'+i));
    console.log('Historical region routing and live region batching passed');
}
// A raw capture uses its own sprite. A projected face of the same material
// needs its overview sprite even when a model preceded it in this bucket.
for(const reverse of [true,false]){
    const rows=[[0,1,1,6,1,1,0,0],[1,1,1,2,1,1,0,0]];
    const model={kind:'captured',name:'test',faces:Array(6).fill(-1),variants:{0:[[...face,false]]}};
    const pack=packMesh(reverse?rows.reverse():rows,false,{images:[0],materials:[model]},false,true);
    assert.equal(new DataView(pack.rect.buffer,pack.rect.byteOffset).getUint16(20,true),0);
}
console.log('Projected surface and model appearance cache separation passed');

// Predictions must not warm the whole ring or compete with visible work.
{
    const sent=[],focuses=[];
    const state={active:{tiles:[]},activeStep:1,document:{hidden:false},compactMobile:false,
        navigator:{connection:{}},meshDB:{},sharedMeshes:new Set(['a','b','c','d','e']),
        data:{catalogFiles:{}},captureDate:null,coverageStep:0,loadingKey:'',lastInteraction:0,
        target:[10,0,0],velocityX:1,velocityZ:0,meshKeys:new Set(['a']),wantedKeys:new Set(['b']),
        tileMeshes:new Map(),tileStream:{available:()=>true,has:()=>false,ask:id=>sent.push(id)},
        tileNeighbors:()=>[],meshKey:(_,tiles)=>Promise.resolve(tiles[0]),
        selectDistrictTiles:(_s,_step,_margin,focus)=>{
            focuses.push(focus);
            return [...state.sharedMeshes].map(key=>({key,tile:key}));
        }};
    const predict=require('node:vm').runInNewContext('('+extract('predictNeighbors').toString()+')',state);
    (async()=>{
        predict(true);await Promise.resolve();
        assert.deepEqual(sent,['c','d']);assert(focuses[0][0]>10);
        sent.length=0;predict(false);state.lastInteraction++;await Promise.resolve();
        assert.equal(sent.length,0);
        state.compactMobile=true;predict(false);
        state.compactMobile=false;state.navigator.connection.saveData=true;predict(true);
        state.navigator.connection.saveData=false;state.loadingKey='busy';predict(true);
        assert.equal(focuses.length,2);
        console.log('Pan prediction, stale selection and speculative request limits passed');
    })().catch(e=>{console.error(e);process.exitCode=1});
}

// The Tidewick camera should refine after previewing, without raising the
// mobile budget or turning the entire continent into a four-block mesh.
{
    const wide={16:[{}],32:[{}],64:[{}],128:[{}],256:[{}]};
    const active={tiles:[],wide},detailMenu={
        options:[0,1,2,4,8].map(value=>({value:String(value)})),value:'0',
        add(option){this.options.push(option)},
        remove(i){this.options.splice(i,1)},
        get selectedIndex(){return this.options.findIndex(o=>o.value===this.value)}
    };
    const context={active,detailMenu,el:()=>detailMenu,levelFiles:()=>({4:true,8:true}),
        span:2412.1349,canvas:{clientWidth:1600,clientHeight:900},pitch:Math.PI/6,
        coverageStep:8,compactMobile:false,Option:class{constructor(label,value){this.value=value}}};
    for(const fn of ['groundArea','targetStep','desiredStep','updateDetailOptions'])
        context[fn]=require('node:vm').runInNewContext('('+extract(fn).toString()+')',context);
    assert.equal(context.desiredStep(),8);
    context.coverageStep=0;
    assert.equal(context.desiredStep(),4);
    context.compactMobile=true;
    assert(context.desiredStep()>=8);
    context.compactMobile=false;
    context.span=2900;assert.equal(context.desiredStep(),8);
    context.span=12041;assert(context.desiredStep()>=16);
    for(const step of Object.keys(wide)){
        context.updateDetailOptions(active,step);
        assert.equal(context.desiredStep(),Number(step));
        assert.equal(detailMenu.options.length,10);
    }
    context.updateDetailOptions({tiles:[]});
    assert.equal(detailMenu.options.length,5);
    assert.equal(detailMenu.value,'0');
    console.log('Wide desktop refinement, mobile budget and map-specific detail controls passed');
}

// Cut a block out of each orientation of a merged face without dropping
// untouched rectangles. Newly exposed and placed faces use global IDs.
{
    const patch=extract('previewRows');
    for(let f=0;f<6;f++){
        const face=[-40,55,312,f,4,3,9,7],u=f<2?2:0,v=f===2||f===3?2:1;
        const changed=[0,55,0,-1,0,0];changed[u]+=2;changed[v]++;
        const parts=patch([face],[changed],-40,312);
        assert.equal(parts.reduce((n,r)=>n+r[4]*r[5],0),11);
        for(const r of parts){
            assert.deepEqual(r.slice(6),[9,7]);
            assert(!(r[u]<=face[u]+2&&r[u]+r[4]>face[u]+2&&r[v]<=face[v]+1&&r[v]+r[5]>face[v]+1));
        }
    }
    const model=patch([[10,32,-40,6,1,1,10,0]],[[0,32,0,99,64,7]],10,-40);
    assert.deepEqual(model,[[10,32,-40,6,1,1,99,7]]);
    assert.equal(patch(model,[[0,32,0,1,63,0]],10,-40).length,6);
    assert.deepEqual(patch(model,[[0,32,0,1,128|63,0]],10,-40),model);
    assert.deepEqual(patch(model,[[0,32,0,99,128|64,3]],10,-40),[[10,32,-40,6,1,1,99,3]]);
    console.log('Preview placement, removal, neighbor masks and merged rectangle cuts passed');
}

// An appended opaque sprite needs its own full mip chain. It cannot rely
// on regenerating the whole GPU atlas on each live edit.
assert(!src.includes('location.reload('));
const opaqueTile=new Uint8Array(32*32*4).fill(255);
const appended=extract('spriteMips')(opaqueTile,true);
assert.deepEqual(appended.map(m=>m.length),[1024,256,64,16,4]);
assert(appended.every(m=>m.every(v=>v===255)));
