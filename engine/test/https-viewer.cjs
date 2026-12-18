// Run with Electron against a trusted, local HTTPS mirror. Each trial uses
// an empty in-memory browser profile. Include explicit camera coordinates.
const {app,BrowserWindow}=require('electron');
const assert=require('node:assert/strict');
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
async function trial(address,n){
    const url=new URL(address);
    assert.equal(url.protocol,'https:');
    assert.equal(url.hostname,process.env.MAIMAP_TEST_HOST||'127.0.0.1');
    const win=new BrowserWindow({show:false,width:1100,height:700,useContentSize:true,
        webPreferences:{offscreen:true,partition:'trial'+n,backgroundThrottling:false,sandbox:true}});
    const wc=win.webContents,js=s=>wc.executeJavaScript(s);
    try{
        const results={port:url.port};
        const connections=new Set();
        wc.debugger.attach();
        wc.debugger.on('message',(_,method,event)=>{
            if(method!=='Network.responseReceived')return;
            const res=event.response;
            if(res.url.startsWith(url.origin+'/')&&!res.fromDiskCache&&res.connectionId)
                connections.add(res.connectionId);
        });
        async function settle(label,start){
            let first;
            while(Date.now()-start<60000){
                await sleep(40);
                const state=await js(`({step:activeStep,parts:mesh?.parts?.length,
                    visible:!!atlas&&statusBox.hidden,ready:!moving&&!loadingKey&&!pending&&
                    shadows&&sunVisible&&!mesh?.sunDirty&&shadowSlots[shadowIndex]?.scene===active})`);
                if(!state.visible||!state.parts)continue;
                if(!first)first=Date.now()-start;
                if(!state.ready)continue;
                await sleep(160);
                if(!await js('!pending&&!moving&&!loadingKey&&!mesh?.sunDirty'))continue;
                await js('gl.finish()');
                results[label]={first,ms:Date.now()-start,step:state.step,parts:state.parts};
                return;
            }
            throw Error(label+' did not settle with shadows');
        }
        let start=Date.now();
        await win.loadURL(url.href);
        await wc.debugger.sendCommand("Network.enable");
        Object.assign(results,await js(`(()=>{
            const n=performance.getEntriesByType('navigation')[0];
            return {protocol:n.nextHopProtocol,beforeConnect:Math.round(n.connectStart),
                tls:Math.round(n.connectEnd-n.secureConnectionStart),
                ttfb:Math.round(n.responseStart-n.requestStart)};
        })()`));
        const interrupt=process.env.MAIMAP_INTERRUPT==='1';
        if(interrupt){
            while(!await js('!!atlas&&statusBox.hidden&&!!mesh?.parts?.length')){
                assert(Date.now()-start<60000,'No visible terrain');
                await sleep(30);
            }
            results.firstTerrain=Date.now()-start;
            results.busy=await js('!!(loadingKey||pending)');
        }else await settle('load',start);
        // Direct links receive an empty scene list until the timeline loads.
        if(url.searchParams.has('at')){
            assert.equal(await js('captureDate'),url.searchParams.get('at'));
            if(url.searchParams.has('detail')){
                const level=url.searchParams.get('detail');
                assert.equal(await js('detailMenu.value'),level);
                if(Number(level)>1)assert.equal(await js('activeStep'),Number(level));
            }
        }
        start=Date.now();
        if(process.env.MAIMAP_ZOOM_IN==='1'){
            const wide=await js('span');
            for(let i=0;i<10;i++){
                await js('canvas.dispatchEvent(new WheelEvent("wheel",{deltaY:-150,cancelable:true}))');
                await sleep(40);
            }
            assert(await js('span')<wide);
        }else{
            assert(await js(`(()=>{const old=span;
                canvas.dispatchEvent(new WheelEvent("wheel",{deltaY:480,clientX:500,clientY:350,cancelable:true}));
                return span>old})()`));
        }
        if(!interrupt)await settle('zoom',start);
        start=Date.now();
        const [old,captures]=await js('[target[0],pixelCaptures]');
        for(let i=0;i<=10;i++){
            if(i===10)assert.equal(await js('pixelCaptures'),captures,'Cache image captured while dragging');
            wc.sendInputEvent({type:i===0?'mouseDown':i===10?'mouseUp':'mouseMove',
                button:'left',modifiers:i===10?[]:['leftButtonDown'],clickCount:1,x:900-i*68,y:350});
            await sleep(16);
            if(interrupt&&i===2)results.inputMs=await js('target[0]')!==old?Date.now()-start:null;
        }
        await settle('pan',start);
        assert.notEqual(await js('target[0]'),old);
        results.connections=connections.size;
        results.stream=await js('typeof tileStream==="undefined"?null:tileStream?.stats');
        if(process.env.MAIMAP_EXPECT_STREAM==='1')assert(results.stream?.received>0,'Expected streamed geometry');
        console.log(JSON.stringify(results));
    }finally{win.destroy()}
}
app.on('window-all-closed',()=>{});
app.whenReady().then(async()=>{
    const urls=process.argv.filter(arg=>arg.startsWith('https://'));
    assert(urls.length);
    for(let n=0;n<urls.length;n++)await trial(urls[n],n);
    app.exit(0);
}).catch(error=>{console.error(error);app.exit(1)});
