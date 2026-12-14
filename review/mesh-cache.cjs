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
        meshDB.close();
    })()`);
    console.log('Mesh codec, invalidation, fallback and eviction passed');
    window.destroy();app.quit();
}).catch(e=>{console.error(e);app.exit(1)});
