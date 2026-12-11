function seedSpacing(){
    if(!session?.metadata.publicVanilla)return 0;
    const pixels=canvas.clientHeight/span;
    // Enter the overview below half a pixel per block. Sample every 3–6 pixels.
    return pixels>.5?0:clamp(2**Math.floor(Math.log2(6/pixels)),4,128);
}
function sampleView(s,step){
    const key=[step,...target,az,pitch,span,canvas.clientWidth,canvas.clientHeight].join(',');
    if(s.sampleView?.key===key)return s.sampleView;
    const size=8*step,h=span/2,w=h*canvas.clientWidth/canvas.clientHeight;
    const x=active.x+target[0],z=active.z+target[2];
    const radius=Math.hypot(w,h/Math.sin(pitch))+256/Math.tan(pitch)+size;
    const projection=matrix(az,pitch,target,w,h,Math.max(65536,span*8));
    const tiles=[];
    for(let j=Math.floor((z-radius)/size);j<=Math.floor((z+radius)/size);j++)
        for(let i=Math.floor((x-radius)/size);i<=Math.floor((x+radius)/size);i++){
            if((Math.max(Math.abs(i),Math.abs(j))+1)*size>30000000)continue;
            const bounds={center:[(i+.5)*size-active.x,128,(j+.5)*size-active.z],radius:[size/2,128,size/2]};
            if(inView(bounds,projection))tiles.push({x:i,z:j,step,key:'sample/'+step+'/'+i+','+j,bounds,
                distance:(bounds.center[0]-target[0])**2+(bounds.center[2]-target[2])**2});
        }
    tiles.sort((a,b)=>a.distance-b.distance);
    const keys=new Set(tiles.map(t=>t.key));
    for(const [id,part] of s.samples)if(!keys.has(id)){releaseMesh(part);s.samples.delete(id)}
    return s.sampleView={key,tiles,keys};
}
async function sampleQueue(s,step){
    const view=sampleView(s,step);
    if(s.mode!==step||s.visibleSamples!==view){
        s.mode=step;s.visibleSamples=view;
        mesh=s.samples.size?{parts:[...s.samples.values()],sunDirty:true,sunCenter:target.slice(),sunRadius:span}:s.mesh;
        activeStep=step;requestDraw();
    }
    const tile=view.tiles.find(t=>!s.samples.has(t.key));if(!tile)return;
    s.inflight=tile.key;s.sampleTile=tile;
    try{
        const raw=await cached(s.namespace+tile.key);
        if(session!==s)return;
        if(raw){await acceptSample(s,raw);return}
        if(!s.ready||s.workerJob){
            s.inflight=null;
            if(!s.booted){s.booted=true;s.boot()}
            return;
        }
        seedLabel.textContent='Sampling terrain every '+step+' blocks';
        s.workerJob=tile.key;s.worker.postMessage({type:'request',x:tile.x,z:tile.z,step});
    }catch(err){s.inflight=null;if(session===s)fail(err)}
}
async function acceptSample(s,payload){
    const tile=s.sampleTile,step=tile.step;
    if(seedSpacing()===step&&sampleView(s,step).keys.has(tile.key)){
        const bytes=await (await unpack(new Blob([payload]))).arrayBuffer(),d=new DataView(bytes);
        if(d.getInt32(0)!==tile.x||d.getInt32(4)!==tile.z||d.getInt32(8)!==step)throw Error('Unexpected terrain sample');
        const points=[],rows=[];
        let p=12;
        for(let n=0;n<81;n++){
            const y=d.getUint8(p),biome=d.getUint8(p+1),len=d.getUint16(p+2);p+=4;
            const mat=await addMaterial(s,decoder.decode(new Uint8Array(bytes,p,len)));p+=len;
            points.push({y,mat,biome});
        }
        if(p!==d.byteLength)throw Error('Invalid terrain sample length');
        for(let j=0;j<8;j++)for(let i=0;i<8;i++){
            const x=(tile.x*8+i)*step-active.x,z=(tile.z*8+j)*step-active.z,n=j*9+i,a=points[n];
            rows.push([x,a.y,z,2,step,step,a.mat,a.biome]);
            for(const [neighbor,f] of [[points[n+1],0],[points[n+9],4]]){
                if(a.y===neighbor.y)continue;
                const high=a.y>neighbor.y?a:neighbor;
                const face=a===high?f:f+1,edge=step-(a===high?1:0);
                rows.push([x+(f===0?edge:0),Math.min(a.y,neighbor.y)+1,z+(f===4?edge:0),face,step,Math.abs(a.y-neighbor.y),high.mat,high.biome]);
            }
        }
        const catalog={materials:s.rows,images:s.images};
        await uploadSeedAtlas(s,catalog);
        if(session!==s)return;
        if(seedSpacing()===step&&sampleView(s,step).keys.has(tile.key)){
            const part=makeMesh(rows,false,catalog);part.bounds=tile.bounds;s.samples.set(tile.key,part);
            mesh={parts:[...s.samples.values()],sunDirty:true,sunCenter:target.slice(),sunRadius:span};
            atlas=s.atlas;activeStep=step;statusBox.hidden=true;requestDraw();
        }
    }
    s.inflight=null;queueSeedChunks();
}
