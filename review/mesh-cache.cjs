// Run with Electron. The test uses an ephemeral storage partition and no server.
const {app,BrowserWindow}=require('electron');
const fs=require('node:fs'),path=require('node:path');
app.whenReady().then(async()=>{
    const window=new BrowserWindow({show:false,webPreferences:{partition:'mesh-test'}});
    await window.loadFile(path.resolve(__dirname,'../viewer.html'));
    const js=fs.readFileSync(path.resolve(__dirname,'../viewer.js'),'utf8');
    const cache=js.slice(js.indexOf('const meshLimit='),js.indexOf('const districtWorkers='))
        .replace('128*1024*1024','1024');
    await window.webContents.executeJavaScript(`(async()=>{
        const data={regions:['one','two']},compactMobile=false,mapParams=()=>new URLSearchParams();
        let coverageStep=0;
        function check(ok){if(!ok)throw Error('Mesh cache regression')}
        ${cache}
        ${js.slice(js.indexOf('function sortDepths('),js.indexOf('function drawTranslucent('))}
        for(const n of [0,255,256,300,10000]){
            const order=Uint32Array.from({length:n},(_,i)=>i);
            const depths=Float32Array.from(order,i=>i%11===0?-0:i%13===0?0:(i%197-100)/7);
            const expected=order.slice().sort((a,b)=>depths[a]-depths[b]);
            sortDepths(order,depths);
            check(order.every((v,i)=>v===expected[i]));
        }
        ${js.slice(js.indexOf('    let gridKernel;'),js.indexOf('    // A wide page owns'))}
        const rows=Array.from({length:8192},(_,i)=>[i%64-200,Math.floor(i/4096)-32,Math.floor(i/64)%64,2,1,1,100000,3]);
        rows.push([1,7,3,6,1,1,51,12],[4,7,6,0,2,1,5,9],[4,7,8,0,2,1,5,9]);
        const compiled=mergeGridFaces(rows.map(r=>r.slice()));
        check(!!gridKernel);
        gridKernel=null;
        check(JSON.stringify(compiled)===JSON.stringify(mergeGridFaces(rows)));
        await new Promise(connectMeshes);
        check(!!meshDB);
        // Exercise literals, word repetition, short and long references, collisions
        // and an array boundary in the middle of a flag byte.
        const words=new Uint32Array(100003);
        for(let i=0;i<words.length;i++)words[i]=i%17===0?Math.imul(i,2654435761):i%7===0?0:i%4096;
        const encoded=encodeMesh([words.subarray(0,7),words.subarray(7)]);
        const decoded=new Uint32Array(decodeMesh(encoded));
        check(decoded.length===words.length&&decoded.every((v,i)=>v===words[i]));
        let failed=false;
        try{decodeMesh(encoded.slice(0,-1))}catch{failed=true}
        check(failed);
        const tile={x:0,z:0,width:128,depth:128,regionId:0};
        const neighbor={...tile,x:128,regionId:1};
        const scene={x:-64,z:0};
        const key=(a=tile,b=neighbor,step=2,model='m')=>meshKey(scene,[a,b],step,true,{pages:[model]});
        const original=await key();
        check(original&&original===await key());
        check(original!==await key({...tile,liveVersion:'edit'}));
        check(original!==await key(tile,{...neighbor,liveVersion:'edge'}));
        check(original!==await key(tile,neighbor,4));
        check(original!==await key(tile,neighbor,2,'changed'));
        data.regions[1]='changed';
        check(original!==await key());
        await storeMesh('a',new ArrayBuffer(600));
        await storeMesh('a',new ArrayBuffer(600));
        await storeMesh('b',new ArrayBuffer(400));
        check(meshKeys.has('a')&&meshKeys.has('b'));
        await storeMesh('c',new ArrayBuffer(200));
        check(!meshKeys.has('a')&&meshKeys.has('b')&&meshKeys.has('c'));
        check(!await readMesh('c'));
        const header=new TextEncoder().encode(JSON.stringify({lengths:[4,0,0],groups:[],rails:[]}));
        const head=new Uint8Array(4+((header.length+3)&~3));
        new Uint32Array(head.buffer)[0]=header.length;head.set(header,4);
        for(const id of [1,2])await storeMesh('ok'+id,encodeMesh([head,new Uint32Array([id])]));
        const results=await Promise.all([readMesh('ok1'),readMesh('ok2')]);
        check(results.every((pack,i)=>new Uint32Array(pack.all.buffer,pack.all.byteOffset,1)[0]===i+1));
        check(!meshReads.size);
        stopMeshReader();
        check(!await readMesh('ok1'));
        meshDB.close();
    })()`);
    console.log('Grid WebAssembly, mesh codec, invalidation, fallback and eviction passed');
    window.destroy();app.quit();
}).catch(e=>{console.error(e);app.exit(1)});
