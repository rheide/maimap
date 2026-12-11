// Run with Electron and the HTTP URL of the standalone vanilla directory.
const {app,BrowserWindow}=require('electron');
const assert=require('node:assert/strict');
app.commandLine.appendSwitch('use-angle','swiftshader');
app.commandLine.appendSwitch('enable-unsafe-swiftshader');
app.whenReady().then(async()=>{
    const window=new BrowserWindow({show:false,width:800,height:540,useContentSize:true,webPreferences:{backgroundThrottling:false}});
    const wc=window.webContents,js=source=>wc.executeJavaScript(source);
    async function until(check,timeout){
        const end=Date.now()+timeout;
        while(Date.now()<end){
            if(await js(check))return;
            const error=await js('el("startError").textContent');
            if(error&&!error.startsWith('Opening'))throw Error(error);
            await new Promise(resolve=>setTimeout(resolve,150));
        }
        throw Error('Timeout waiting for '+check);
    }
    const launch=()=>js("document.querySelector('[type=checkbox][required]').checked=true;launch.requestSubmit()");
    try{
        const url=new URL(process.argv.at(-1));url.searchParams.set('seed','12345');
        await wc.loadURL(url.href);await launch();
        await until('session?.chunks.size>0',900000);
        await js('zoom(1500/span);true');
        await until('session?.samples.size>0',300000);
        let remote=0;
        wc.session.webRequest.onBeforeRequest({urls:['https://*.mojang.com/*']},(_request,done)=>{remote++;done({cancel:true})});
        url.searchParams.set('span','1500');
        await wc.loadURL(url.href);await launch();
        await until('session?.samples.size>0',45000);
        await js('zoom(42/span);true');
        await until('session?.chunks.size>0&&activeStep===1',45000);
        assert.equal(remote,0);assert.equal(await js('gl.getError()'),0);
        console.log('Rendered exact and sampled terrain, then reused both with official downloads blocked.');
    }catch(error){console.error(error);process.exitCode=1}
    finally{app.exit(process.exitCode||0)}
});
