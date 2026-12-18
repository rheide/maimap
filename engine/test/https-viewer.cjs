// Run with Electron against a trusted, local HTTPS mirror. Each trial uses
// an empty in-memory browser profile. Include explicit camera coordinates.
const {app,BrowserWindow}=require('electron');
const assert=require('node:assert/strict');
const sleep=ms=>new Promise(resolve=>setTimeout(resolve,ms));
async function trial(address,n){
    const url=new URL(address);
    assert.equal(url.protocol,'https:');
    assert.equal(url.hostname,'127.0.0.1');
    const win=new BrowserWindow({show:false,width:1100,height:700,useContentSize:true,
        webPreferences:{offscreen:true,partition:'trial'+n,backgroundThrottling:false,sandbox:true}});
    const wc=win.webContents,js=s=>wc.executeJavaScript(s);
    try{
        const results={port:url.port};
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
        results.protocol=await js('performance.getEntriesByType("navigation")[0].nextHopProtocol');
        const interrupt=process.env.MAIMAP_INTERRUPT==='1';
        if(interrupt){
            while(!await js('!!atlas&&statusBox.hidden&&!!mesh?.parts?.length')){
                assert(Date.now()-start<60000,'No visible terrain');
                await sleep(30);
            }
            results.firstTerrain=Date.now()-start;
            results.busy=await js('!!(loadingKey||pending)');
        }else await settle('load',start);
        start=Date.now();
        assert(await js(`(()=>{const old=span;
            canvas.dispatchEvent(new WheelEvent("wheel",{deltaY:480,clientX:500,clientY:350,cancelable:true}));
            return span>old})()`));
        if(!interrupt)await settle('zoom',start);
        start=Date.now();
        const old=await js('target[0]');
        for(let i=0;i<=10;i++){
            wc.sendInputEvent({type:i===0?'mouseDown':i===10?'mouseUp':'mouseMove',
                button:'left',modifiers:i===10?[]:['leftButtonDown'],clickCount:1,x:900-i*68,y:350});
            await sleep(16);
            if(interrupt&&i===2)results.inputMs=await js('target[0]')!==old?Date.now()-start:null;
        }
        await settle('pan',start);
        assert.notEqual(await js('target[0]'),old);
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
