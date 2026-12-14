// Local operator tool. No renderer has filesystem access or an upload API.
const {app,BrowserWindow}=require('electron');
const fs=require('node:fs'),path=require('node:path'),z=require('node:zlib');
const {setTimeout:delay}=require('node:timers/promises');
const [site,view,mib='128']=process.argv.slice(process.argv.indexOf(__filename)+1);
const valid=k=>/^[0-9a-f]{64}$/.test(k);
async function run(){
    const url=new URL(view),limit=Number(mib)*1048576;
    if(!Number.isInteger(Number(mib))||limit<1048576||limit>4096*1048576)throw Error('Expected 1 to 4096 MiB');
    if(url.hostname!=='127.0.0.1'||url.protocol!=='http:'||url.pathname!=='/'||url.username||url.password||
       url.hash||url.searchParams.has('at'))throw Error('Use the local live HTTP map on 127.0.0.1');
    if(!fs.statSync(path.join(site,'index.html')).isFile())throw Error('Expected a published site');
    const dir=path.resolve(site,'browser-geometry-v1');
    fs.mkdirSync(dir,{recursive:true});
    if(!fs.lstatSync(dir).isDirectory())throw Error('Invalid cache directory');
    const win=new BrowserWindow({show:false,width:2194,height:1600,useContentSize:true,
        webPreferences:{partition:'warm',sandbox:true,nodeIntegration:false,contextIsolation:true,backgroundThrottling:false}});
    win.webContents.setWindowOpenHandler(()=>({action:'deny'}));
    win.webContents.session.webRequest.onBeforeRequest((d,done)=>{
        const resource=new URL(d.url);
        done({cancel:resource.origin!==url.origin&&resource.protocol!=='data:'});
    });
    url.searchParams.set('sharedMeshes','0');
    url.searchParams.delete('meshCache');
    const js=s=>win.webContents.executeJavaScript(s);
    await win.loadURL(url.href);
    const until=Date.now()+120000;
    let state;
    do{
        await delay(100);
        state=await js('({ready:!!(atlas&&mesh?.parts?.length&&!loadingKey&&!buildingTile&&!coverageStep&&!meshPending),step:activeStep,tiles:mesh?.parts?.length})');
        if(Date.now()>until)throw Error('Timed out rendering view');
    }while(!state.ready);
    // A busy compression queue can skip a tile. One reload reuses the first
    // pass from IndexedDB and gives only those misses another chance.
    if(await js('meshKeys?.size>0&&meshKeys.size<mesh.parts.length')){
        await win.loadURL(url.href);
        do{
            await delay(100);
            if(Date.now()>until)throw Error('Timed out completing cache');
        }while(!await js('!!(atlas&&mesh?.parts?.length&&!loadingKey&&!buildingTile&&!coverageStep&&!meshPending)'));
    }
    const keys=await js('Array.from(meshKeys??[])');
    if(!keys.length)throw Error('No reusable geometry. Choose a live desktop view at detail 1, 2 or 4.');
    const file=name=>path.join(dir,name);
    function write(name,bytes){
        const tmp=file('.tmp-'+process.pid);
        fs.writeFileSync(tmp,bytes,{flag:'wx'});
        try{fs.renameSync(tmp,file(name))}finally{fs.rmSync(tmp,{force:true})}
    }
    const entries=new Map();
    let used=0;
    for(const name of fs.readdirSync(dir)){
        if(!/^[0-9a-f]{64}\.gz$/.test(name))continue;
        const stat=fs.lstatSync(file(name));
        if(stat.isFile()){entries.set(name.slice(0,64),stat);used+=stat.size}
    }
    const sorted=[...entries].sort((a,b)=>a[1].mtimeMs-b[1].mtimeMs);
    const sizes=new Map();
    let count=0;
    function trim(){
        while(sizes.size>4096||used>limit){
            const [key,size]=sizes.entries().next().value;
            fs.unlinkSync(file(key+'.gz'));sizes.delete(key);used-=size;
        }
    }
    for(const [k,v] of sorted)sizes.set(k,v.size);
    trim();
    for(const key of keys){
        if(!valid(key))throw Error('Invalid cache key');
        const buf=await js("new Promise((resolve,reject)=>{const q=meshDB.transaction('tiles').objectStore('tiles').get('"+key+"');q.onsuccess=()=>resolve(q.result);q.onerror=reject})");
        if(!buf)continue;
        const data=z.gzipSync(Buffer.from(buf));
        if(data.length>Math.min(limit,8388608))continue;
        write(key+'.gz',data);
        used+=data.length-(sizes.get(key)||0);
        sizes.delete(key);sizes.set(key,data.length);trim();count++;
    }
    write('index.gz',z.gzipSync(JSON.stringify([...sizes.keys()])));
    console.log('Rendered',state.tiles,'tiles at detail',state.step,'and wrote',count,'meshes. Cache holds',sizes.size,'meshes in',used,'bytes.');
}
app.whenReady().then(run).then(()=>app.exit(0),e=>{console.error(e);app.exit(1)});
