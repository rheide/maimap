const launch=el('launcher'), seedLabel=el('seedState')??document.createElement('span'), query=new URLSearchParams(location.search);
const seedDirs=[[1,0,0],[-1,0,0],[0,1,0],[0,-1,0],[0,0,1],[0,0,-1]];
const seedCubes=new Set(['cube','glass','leaf','water','lava']);
let session,cacheDB,serial=0;
const decoder=new TextDecoder();
const inlineWorker='/*WORKER_BASE64*/';
async function unpack(blob){return new Response(blob.stream().pipeThrough(new DecompressionStream('gzip')))}
async function openRemoteBundle(path,signal){
    const url=new URL(path,location.href).href;
    const read=async(start,end)=>{
        const r=await fetch(url,{headers:{Range:'bytes='+start+'-'+end},signal});
        if(!r.ok)throw Error('Generator download failed ('+r.status+')');
        return r;
    };
    const first=await read(0,11);
    if(first.status===200)return openBundle(await first.blob());
    const size=Number(first.headers.get('Content-Range')?.split('/')[1]);
    const prefix=new Uint8Array(await first.arrayBuffer());
    if(prefix.length!==12||decoder.decode(prefix.slice(0,8))!=='MAIMAP01')throw Error('Invalid generator bundle');
    const length=new DataView(prefix.buffer).getUint32(8,true),base=12+length;
    if(length>32*1024*1024||base>size)throw Error('Invalid bundle directory');
    const directory=await read(12,base-1);
    if(directory.status!==206)throw Error('Inconsistent range response');
    const {metadata,files}=await directory.json();
    for(const [offset,bytes] of Object.values(files))
        if(!Number.isSafeInteger(offset)||!Number.isSafeInteger(bytes)||offset<0||bytes<0||base+offset+bytes>size)throw Error('Invalid bundle entry');
    return {url,base,files,metadata,async part(key){
        const [offset,bytes]=files[key];if(!bytes)return new Blob([]);
        const response=await read(base+offset,base+offset+bytes-1);
        if(response.status!==206)throw Error('Inconsistent asset response');
        return response.blob();
    }};
}
async function openBundle(blob){
    const prefix=new Uint8Array(await blob.slice(0,12).arrayBuffer());
    if(decoder.decode(prefix.slice(0,8))!=='MAIMAP01')throw Error('Choose an exported Maimap bundle.');
    const length=new DataView(prefix.buffer).getUint32(8,true);
    if(length>32*1024*1024||length>blob.size-12)throw Error('Invalid bundle directory.');
    const {metadata,files}=JSON.parse(await blob.slice(12,length+12).text());
    const base=length+12;
    for(const [offset,size] of Object.values(files))
        if(!(Number.isSafeInteger(offset)&&Number.isSafeInteger(size)&&offset>=0&&size>=0&&offset+size<=blob.size-base))throw Error('Truncated bundle');
    return {bundle:blob,metadata,files,base,part(key){const [offset,size]=files[key];return blob.slice(base+offset,base+offset+size)}};
}
function seed64(text){
    if(/^[+-]?\d+$/.test(text)){
        const n=BigInt(text);
        if(n===BigInt.asIntN(64,n))return n.toString();
    }
    let hash=0;
    for(let i=0;i<text.length;i++)hash=(Math.imul(31,hash)+text.charCodeAt(i))|0;
    return String(hash);
}
function cacheOpen(){
    return new Promise(resolve=>{
        try{
            const r=indexedDB.open('maimap-worldgen-1',1);
            r.onupgradeneeded=()=>r.result.createObjectStore('chunks');
            r.onsuccess=()=>resolve(r.result);r.onerror=()=>resolve(null);
        }catch{resolve(null)}
    });
}
async function cached(key,bytes){
    const db=await cacheDB;if(!db)return;
    return new Promise(resolve=>{
        try{
            const s=db.transaction('chunks',bytes?'readwrite':'readonly').objectStore('chunks');
            const r=bytes?s.put(bytes,key):s.get(key);
            r.onsuccess=()=>resolve(r.result);r.onerror=()=>resolve();
        }catch{resolve()}
    });
}
function readSeedChunk(buffer){
    const d=new DataView(buffer);let offset=0;
    const i32=()=>{const n=d.getInt32(offset);offset+=4;return n};
    const u16=()=>{const n=d.getUint16(offset);offset+=2;return n};
    const cx=i32(),cz=i32(),height=u16(),count=u16(),palette=[''];
    for(let n=0;n<count;n++){
        const len=u16();palette.push(decoder.decode(new Uint8Array(buffer,offset,len)));offset+=len;
    }
    const biomes=new Uint8Array(buffer,offset,256);offset+=256;
    if(height>256||buffer.byteLength-offset!==height*512)throw Error('Invalid chunk extent');
    const states=new Uint16Array(height*256);
    for(let i=0;i<states.length;i++)states[i]=u16();
    return {cx,cz,height,palette,states,biomes};
}
async function addMaterial(s,key){
    if(s.resources)return officialMaterial(s,key);
    if(s.materials.has(key))return s.materials.get(key);
    const [name,metaText]=key.split(' '),meta=Number(metaText);
    const assets=s.files['render-assets.gz']?await (s.assetPage??=Promise.resolve(s.part('render-assets.gz')).then(unpack).then(r=>r.json())):null;
    let row;
    if(s.files['model/'+name]){
        if(!s.blocks.has(name))s.blocks.set(name,assets?assets[0][name]:await (await unpack(await s.part('model/'+name))).json());
        const [metas,variants]=s.blocks.get(name);
        row=structuredClone(variants[metas[meta]]);
    }else row={name,kind:'cube',faces:Array(6).fill(-1)};
    row.meta=meta;
    const mapTexture=async idx=>{
        if(idx<0)return -1;
        if(!s.textures.has(idx)){
            let encoded=assets?.[1][idx];
            if(encoded===undefined){
                const bytes=new Uint8Array(await (await s.part('texture/'+idx)).arrayBuffer());
                let str='';
                for(let i=0;i<bytes.length;i+=16384)str+=String.fromCharCode(...bytes.subarray(i,i+16384));
                encoded=btoa(str);
            }
            s.textures.set(idx,s.images.length);
            s.images.push([String(idx),encoded]);
        }
        return s.textures.get(idx);
    };
    for(let i=0;i<row.faces.length;i++)row.faces[i]=await mapTexture(row.faces[i]);
    for(const list of [row.quads??[],...(row.parts??[]).map(p=>p[2])])
        for(const q of list)q[1]=await mapTexture(q[1]);
    if(row.ctm!==undefined)row.ctm=await mapTexture(row.ctm);
    const index=s.rows.push(row)-1;s.materials.set(key,index);return index;
}
function stateAt(s,x,y,z){
    if(y<0)return -2;
    const chunk=s.chunks.get(Math.floor(x/16)+','+Math.floor(z/16));
    if(!chunk)return -2;
    if(y>=chunk.height)return -1;
    return chunk.ids[chunk.states[(y*16+(z&15))*16+(x&15)]];
}
function seedRows(s,c){
    const rows=[];
    for(let z=0;z<16;z++)for(let x=0;x<16;x++){
        const wx=c.cx*16+x,wz=c.cz*16+z;
        let surface=-1;
        for(let y=c.height-1;y>=0;y--){
            const mat=c.ids[c.states[(y*16+z)*16+x]];
            if(mat<0)continue;
            const m=s.rows[mat];
            if(m.kind==='air')continue;
            if(surface<0&&m.kind==='cube')surface=y;
            if(surface>=0&&y<surface-12)break;
            const near=seedDirs.map(([dx,dy,dz])=>stateAt(s,wx+dx,y+dy,wz+dz));
            const visible=near.map((id,f)=>id===-1||(id===-2&&f!==3&&(surface<0||y>=surface-2))||(id>=0&&s.rows[id].kind!=='cube'&&!(id===mat&&['water','lava','glass','leaf'].includes(m.kind))));
            if(!visible.some(Boolean))continue;
            let aux=0;
            if(['wall','pane','fence'].includes(m.kind)){
                [0,1,4,5].forEach((f,i)=>{if(near[f]>=0)aux|=1<<i});
            }else if(m.kind==='stairs')aux=[10,5,12,3][m.meta&3];
            else if(m.parts)near.forEach((n,i)=>{if(n>=0&&s.rows[n].name===m.name)aux|=1<<i});
            if(m.biomeColors)aux=c.biomes[z*16+x];
            if(seedCubes.has(m.kind)){
                for(let f=0;f<6;f++)if(visible[f])rows.push([wx-active.x,y,wz-active.z,f,1,1,mat,aux]);
            }else rows.push([wx-active.x,y,wz-active.z,6,1,1,mat,aux]);
        }
    }
    return rows;
}
async function acceptChunk(s,payload){
    if(s.metadata.publicVanilla&&seedSpacing()){
        s.inflight=null;queueSeedChunks();return;
    }
    const raw=await (await unpack(new Blob([payload]))).arrayBuffer(),c=readSeedChunk(raw);
    c.ids=[-1];
    if(session!==s)return;
    for(const key of c.palette.slice(1))c.ids.push(await addMaterial(s,key));
    if(session!==s)return;
    if(c.cx+','+c.cz!==s.inflight)throw Error('Generator returned a different chunk');
    s.chunks.set(s.inflight,c);
    if(!s.first&&data.seedMode){
        s.first=true;
        let top=0;
        for(let y=0;y<c.height;y++)if(c.states[y*256+136])top=y+1;
        target[1]=top;active.height=top;
    }
    const center=[Math.floor((active.x+target[0])/16),Math.floor((active.z+target[2])/16)];
    const dirty=new Set();
    const mark=(x,z)=>{for(const [dx,dz] of [[0,0],[1,0],[-1,0],[0,1],[0,-1]])dirty.add((x+dx)+','+(z+dz))};
    mark(c.cx,c.cz);
    for(const [key,t] of s.chunks)if(Math.max(Math.abs(t.cx-center[0]),Math.abs(t.cz-center[1]))>4){
        s.chunks.delete(key);mark(t.cx,t.cz);
    }
    const catalog={materials:s.rows,images:s.images};
    await uploadSeedAtlas(s,catalog);
    if(session!==s)return;
    for(const key of dirty){
        const existing=s.parts.get(key);if(existing){releaseMesh(existing);s.parts.delete(key)}
        const chunk=s.chunks.get(key);if(!chunk)continue;
        const part=makeMesh(seedRows(s,chunk),false,catalog);
        part.bounds={center:[chunk.cx*16+8-active.x,chunk.height/2,chunk.cz*16+8-active.z],radius:[9,chunk.height/2+1,9]};
        s.parts.set(key,part);
    }
    s.mesh={parts:[...s.parts.values()],sunDirty:true,sunCenter:target.slice(),sunRadius:90};
    if(data.seedMode){atlas=s.atlas;mesh=s.mesh}
    else generatedLayer={mesh:s.mesh,atlas:s.atlas};
    statusBox.hidden=true;activeStep=1;requestDraw();s.inflight=null;
    seedLabel.textContent=s.chunks.size+' chunks in view';queueSeedChunks();
}
async function uploadSeedAtlas(s,catalog){
    if(s.uploaded!==s.images.length){
        const next=await textures(catalog);
        if(session!==s){gl.deleteTexture(next);return}
        if(s.atlas)gl.deleteTexture(s.atlas);
        s.atlas=next;s.uploaded=s.images.length;
    }
}
function nearbySeedChunks(){
    const cx=Math.floor((active.x+target[0])/16),cz=Math.floor((active.z+target[2])/16);
    const radius=clamp(Math.ceil(span/(32*Math.sin(pitch))),1,4),offsets=[];
    for(let z=-radius;z<=radius;z++)for(let x=-radius;x<=radius;x++)offsets.push([x,z]);
    offsets.sort((a,b)=>(a[0]*a[0]+a[1]*a[1])-(b[0]*b[0]+b[1]*b[1]));
    return offsets.map(([dx,dz])=>[cx+dx,cz+dz]);
}
async function queueSeedChunks(){
    const s=session;
    if(!s||!active)return;
    // A JVM request may finish after a zoom. Keep its cache key, but allow the
    // new view to display cached terrain while the generator is still busy.
    if(s.workerJob&&s.workerJob===s.inflight&&s.metadata.publicVanilla){
        const desired=seedSpacing(),requested=s.workerJob.startsWith('sample/')?Number(s.workerJob.split('/')[1]):0;
        if(requested!==desired)s.inflight=null;
    }
    if(s.inflight)return;
    if(s.metadata.publicVanilla){
        const step=seedSpacing();
        if(step)return sampleQueue(s,step);
        if(s.mode){
            for(const part of s.samples.values())releaseMesh(part);
            s.samples.clear();s.sampleView=null;s.mode=0;
            mesh=s.mesh||null;atlas=s.atlas;activeStep=1;requestDraw();
        }
    }
    let missing=false;
    for(const [x,z] of nearbySeedChunks()){
        const key=x+','+z;
        if(s.chunks.has(key)||(!data.seedMode&&!canPredict(x,z)))continue;
        if(Math.max(Math.abs(x),Math.abs(z))>1874999)continue;
        s.inflight=key;
        try{
            const existing=await cached(s.namespace+key);
            if(session!==s)return;
            if(existing){await acceptChunk(s,existing);return}
            const starter='starter/'+s.seed+'/'+key;
            if(s.files[starter]){
                const payload=await (await s.part(starter)).arrayBuffer();
                if(session===s)await acceptChunk(s,payload);
                return;
            }
            if(!s.ready||s.workerJob){
                missing=true;s.inflight=null;
                continue;
            }
            seedLabel.textContent='Generating chunk '+x+', '+z;
            s.workerJob=key;s.worker.postMessage({type:'request',x,z});
        }catch(e){s.inflight=null;if(session===s)fail(e)}
        return;
    }
    if(missing&&!s.booted){
        s.booted=true;seedLabel.textContent='Starting the '+s.metadata.profile+' generator for uncached terrain…';s.boot();
    }
}
function resetSeedCamera(){az=radians(45);pitch=radians(30);span=42;target=[8,active.height,8];requestDraw()}
async function startSeed(e){
    e.preventDefault();
    const run=++serial;
    const old=session;session=null;old?.worker?.terminate();
    if(old)for(const part of [...old.parts.values(),...old.samples.values()])releaseMesh(part);
    if(old?.atlas){gl.deleteTexture(old.atlas);atlas=null;mesh=null}
    launch.querySelector('button[type=submit]').disabled=true;
    try{
        const profile=el('profile').value,local=el('bundle').files[0];
        if(!data.publicVanilla&&profile==='vanilla'&&!local&&location.protocol!=='file:'){
            const url=new URL('vanilla/',location.href);url.search=location.search;
            url.searchParams.set('seed',el('seedValue').value);location.assign(url);return;
        }
        el('startError').textContent=local?'Opening local bundle…':'Opening '+profile+' bundle…';
        if(!local&&location.protocol==='file:')throw Error('Select the downloaded .maimap bundle.');
        const parts=local?await openBundle(local):await openRemoteBundle(profile==='vanilla'&&launch.dataset.vanillaBundle?launch.dataset.vanillaBundle:profile+'.maimap');
        if(parts.metadata.profile!==profile||parts.metadata.version!==el('version').value)throw Error('Bundle does not match the selected version and modpack.');
        if(data.publicVanilla&&!parts.metadata.publicVanilla)throw Error('Choose the game-free vanilla runtime bundle.');
        if(parts.metadata.publicVanilla){
            el('startError').textContent='Opening official Minecraft resources…';
            const [client,server]=await Promise.all([officialJar('client'),officialJar('server')]);
            parts.resources=await openClientResources(client);parts.serverJar=server;
        }
        const seed=seed64(el('seedValue').value);
        if(run!==serial)return;
        startWorker(parts,profile,seed);
        releaseMesh(mesh);mesh=null;
        active={x:Math.floor(Number(query.get('x')||0)/16)*16,z:Math.floor(Number(query.get('z')||0)/16)*16,size:128,height:70};
        resetSeedCamera();
        if(data.publicVanilla){
            const initialSpan=Number(query.get('span'));
            if(initialSpan>0)span=clamp(initialSpan,3,Math.max(3072,canvas.clientHeight*32));
            for(const [axis,index] of [['x',0],['z',2]]){
                const n=Number(query.get(axis));
                if(query.has(axis)&&Number.isFinite(n))target[index]=n-active[axis];
            }
        }
        launch.hidden=true;statusBox.hidden=true;el('startError').textContent='';queueSeedChunks();
    }catch(err){el('startError').textContent=err.message;launch.hidden=false;if(el('jarOptions'))el('jarOptions').open=true}
    finally{launch.querySelector('button[type=submit]').disabled=false}
}
function startWorker(parts,profile,seed){
    const s={...parts,seed,materials:new Map(),blocks:new Map(),samples:new Map(),textures:new Map(),chunks:new Map(),parts:new Map(),
        rows:[],images:[],ready:false,uploaded:-1,namespace:parts.metadata.signature+':'+seed+':'};
    session=s;
    seedLabel.textContent='Looking for prepared chunks…';
    const workerError=message=>{
        if(session!==s)return;
        if(data.seedMode)fail(Error(message));
        else {stopDistrict();seedLabel.textContent=message}
    };
    s.boot=()=>{
        const url=inlineWorker?URL.createObjectURL(new Blob([Uint8Array.from(atob(inlineWorker),v=>v.charCodeAt(0))],{type:'text/javascript'})):new URL('seed/generator-worker.js',document.baseURI).href;
        const worker=new Worker(url);if(inlineWorker)URL.revokeObjectURL(url);
        s.worker=worker;
        worker.onerror=e=>workerError(e.message);
        worker.onmessage=async({data:msg})=>{
            if(session!==s)return;
            try{
                if(msg.type==='error')throw Error(msg.message);
                if(msg.type==='ready'){
                    s.ready=true;seedLabel.textContent='Generator ready';queueSeedChunks();
                }
                if(msg.type==='status')seedLabel.textContent=msg.message;
                if(msg.type==='sample'||msg.type==='chunk'){
                    const key=s.workerJob;
                    await cached(s.namespace+key,msg.payload);
                    s.workerJob=null;
                    if(session!==s)return;
                    if(s.inflight!==key){queueSeedChunks();return}
                    if(msg.type==='sample')await acceptSample(s,msg.payload);
                    else await acceptChunk(s,msg.payload);
                }
            }catch(err){workerError(err.message)}
        };
        const cfg=parts.metadata;
        const settings=['server-port=0','online-mode=false','max-tick-time=-1','level-name=world','generate-structures='+cfg.features,
            'level-type='+cfg.generator,'generator-settings='+cfg.settings,'level-seed='+seed].join('\n')+'\n';
        worker.postMessage({type:'boot',profile,seed,settings,serverJar:parts.serverJar,url:parts.url,bundle:parts.bundle,files:parts.files,base:parts.base});
    };
}
let occupancy=null,checkingDistrict=false;
const bakedPredictions=new WeakMap();
function canPredict(cx,cz){
    if(!occupancy)return false;
    const key=Math.floor(cx/32)+','+Math.floor(cz/32),i=(cz&31)*32+(cx&31);
    if(active?.predictedChunks&&!bakedPredictions.has(active)){
        bakedPredictions.set(active,Object.fromEntries(Object.entries(active.predictedChunks).map(([k,v])=>[k,atob(v)])));
    }
    const hasChunk=bits=>bits&&(bits.charCodeAt(i>>3)&(1<<(i&7)));
    return !hasChunk(occupancy[key])&&!hasChunk(bakedPredictions.get(active)?.[key]);
}
let generationEnabled=false,generationAbort;
async function districtUpdate(){
    if(!generationEnabled||!occupancy||!active?.tiles||checkingDistrict)return;
    if(session)return queueSeedChunks();
    if(!nearbySeedChunks().some(([x,z])=>canPredict(x,z))){
        seedLabel.textContent='No unexplored chunks near this camera';return;
    }
    const controller=generationAbort;
    checkingDistrict=true;
    try{
        seedLabel.textContent='Opening Forge generator index…';
        const parts=await openRemoteBundle('seed/forge.maimap',controller.signal);
        if(controller.signal.aborted)return;
        startWorker(parts,parts.metadata.profile,parts.metadata.seed);
        await queueSeedChunks();
    }catch(e){
        if(!controller.signal.aborted){stopDistrict();seedLabel.textContent=e.message}
    }finally{
        checkingDistrict=false;
        if(controller!==generationAbort&&generationEnabled)districtUpdate();
    }
}
function stopDistrict(){
    generationEnabled=false;generationAbort?.abort();
    const old=session;session=null;old?.worker?.terminate();
    if(old)for(const part of [...old.parts.values(),...old.samples.values()])releaseMesh(part);
    if(old?.mesh)releaseMesh(old.mesh);
    if(old?.atlas)gl.deleteTexture(old.atlas);
    generatedLayer=null;seedLabel.textContent='';requestDraw();
    el('render-chunk').setAttribute('aria-pressed','false');
}
async function toggleDistrict(){
    if(generationEnabled){stopDistrict();return}
    generationEnabled=true;
    const controller=new AbortController();generationAbort=controller;
    el('render-chunk').setAttribute('aria-pressed','true');
    seedLabel.textContent='Opening generator index…';
    try{
        if(!occupancy){
            const res=await fetch('seed/regions.gz',{signal:controller.signal});
            if(!res.ok)throw Error('Missing saved chunk index');
            const index=await (await unpack(await res.blob())).json();
            occupancy=Object.fromEntries(Object.entries(index).map(([k,v])=>[k,atob(v)]));
        }
        if(!controller.signal.aborted)await districtUpdate();
    }catch(e){
        if(!controller.signal.aborted){stopDistrict();seedLabel.textContent=e.message}
    }
}
cacheDB=cacheOpen();
if(data.seedMode){
statusBox.hidden=true;
if(query.get('profile')==='forge')el('profile').value='forge';
if(query.has('seed'))el('seedValue').value=query.get('seed');
launch.onsubmit=startSeed;
el('changeSeed').onclick=()=>{launch.hidden=false;el('startError').textContent=''};
init().catch(fail);

}else{
    seedLabel.id='district-seed-state';document.querySelector('footer').prepend(seedLabel);
    el('render-chunk').textContent='Generate unexplored chunks';
    el('render-chunk').setAttribute('aria-pressed','false');
    window.maimapDistrict={update:districtUpdate,open:toggleDistrict};
}
