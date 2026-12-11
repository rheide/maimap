// Run with Electron, passing the published district URL as the last argument.
const {app,BrowserWindow}=require('electron');
const assert=require('node:assert/strict');
app.commandLine.appendSwitch('use-angle','swiftshader');
app.commandLine.appendSwitch('enable-unsafe-swiftshader');
app.whenReady().then(async()=>{
    const w=new BrowserWindow({show:false,useContentSize:true,width:960,height:640,
        webPreferences:{backgroundThrottling:false}});
    const js=source=>w.webContents.executeJavaScript(source);
    const pause=ms=>new Promise(resolve=>setTimeout(resolve,ms));
    async function until(check){
        const start=Date.now();
        while(!await check()){
            if(Date.now()-start>60000)throw Error('Timed out waiting for terrain');
            await pause(25);
        }
    }
    const held=[],requests=[];
    let zoomed=false,hold=true;
    w.webContents.session.webRequest.onBeforeRequest((req,done)=>{
        const match=req.url.match(/\/lod-(\d+)-/);
        if(match&&zoomed)requests.push({step:Number(match[1]),time:Date.now()});
        if(match?.[1]==='1'&&hold){held.push(done);return}
        done({});
    });
    try{
        const url=new URL(process.argv.at(-1));url.searchParams.set('span','34');
        await w.loadURL(url.href);await until(()=>held.length>0);
        zoomed=true;const start=Date.now();
        for(let i=0;i<12;i++){
            await js('canvas.dispatchEvent(new WheelEvent("wheel",{deltaY:130}));true');
            await pause(18);
        }
        await until(()=>js('!moving&&!coverageStep&&!loadingKey&&activeStep===4&&mesh.parts.length>0&&wantedTiles.every(t=>tileMeshes.has(t.key))'));
        assert.ok(requests.some(r=>r.step>=8));
        assert.equal(requests.filter(r=>r.step===1).length,0);
        console.log('First overview request in',requests[0].time-start,'ms. Settled grid tiles:',
            await js('mesh.parts.length'),'; full-detail requests after zoom:',0);
        hold=false;held.forEach(f=>f({cancel:true}));
        await js('zoom(34/span);true');
        await until(()=>js('activeStep===1&&mesh.parts.some(p=>p.key.includes(":1:"))'));
        assert.equal(await js('gl.getError()'),0);
    }catch(error){console.error(error);process.exitCode=1}
    finally{app.exit(process.exitCode||0)}
});
