// electron engine/test/timeline.cjs 'http://localhost:8139/?x=...&z=...&span=...'
// Use a trusted local map with terrain here in the two most recent captures.
// Serve the working tree viewer over the existing archive without installing a JAR.
const {app,BrowserWindow,net}=require('electron');
const assert=require('node:assert/strict');
const fs=require('node:fs');
const path=require('node:path');
const wait=ms=>new Promise(resolve=>setTimeout(resolve,ms));
app.whenReady().then(async()=>{
    const url=new URL(process.argv.at(-1));
    assert(url.protocol==='http:'&&['127.0.0.1','localhost','[::1]'].includes(url.hostname));
    const read=name=>fs.readFileSync(path.join(__dirname,'../..',name),'utf8');
    const page=read('viewer.html').replace('/*VIEWER*/',()=>read('viewer.js'));
    const w=new BrowserWindow({show:false,width:960,height:540,
        webPreferences:{partition:'timeline-test',sandbox:true,backgroundThrottling:false,offscreen:true}});
    const wc=w.webContents,js=source=>wc.executeJavaScript(source);
    let loads=0;
    wc.on('did-finish-load',()=>loads++);
    wc.session.protocol.handle('http',async request=>{
        const target=new URL(request.url);
        if(target.origin!==url.origin)return new Response('',{status:403});
        const reply=await net.fetch(request,{bypassCustomProtocolHandlers:true});
        if(target.pathname!==url.pathname)return reply;
        const match=(await reply.text()).match(/<script id="data" type="application\/json">([\s\S]*?)<\/script>/);
        return new Response(page.replace('/*DATASET*/',()=>match[1]),{headers:{'Content-Type':'text/html; charset=utf-8'}});
    });
    async function ready(){
        for(let i=0;i<600;i++){
            if(await js('!!mesh&&!pending&&!loadingKey&&clockGeneration>0&&!timelineBusy'))return;
            await wait(100);
        }
        throw Error('Viewer did not settle');
    }
    url.searchParams.delete('at');url.searchParams.delete('play');url.searchParams.delete('sunSync');
    await w.loadURL(url.href);
    await ready();
    assert(await js('captureDates.length>=2'));
    const camera='[active.x+target[0],target[1],active.z+target[2],az,pitch,span]';
    const start=await js(camera);
    async function click(id){
        await js(`el('${id}').click()`);
        await ready();
        assert.equal(loads,1);
        assert.deepEqual(await js(camera),start);
    }
    await click('previous-capture');
    assert(await js('captureDate===captureDates.at(-1)&&placesPanel.hidden'));
    await click('previous-capture');
    assert(await js('captureDate===captureDates.at(-2)'));
    await click('next-capture');
    assert(await js('captureDate===captureDates.at(-1)'));
    // Pause the replacement immediately before meshing. A scheduled draw
    // must leave the displayed pixels intact even with no new mesh yet.
    await wait(250);
    const pixels=async()=> (await wc.capturePage()).toBitmap();
    const before=await pixels();
    await js(`window.savedLoad=loadDistrictView;window.savedMesh=mesh;
        loadDistrictView=()=>new Promise((_,reject)=>{window.rejectLoad=reject;requestDraw()});
        el('previous-capture').click()`);
    for(let i=0;i<300&&!await js('!!window.rejectLoad');i++)await wait(100);
    assert(await js('stagingCapture'));
    await wait(200);
    assert(before.equals(await pixels()),'Frame changed while loading');
    await js('loadDistrictView=window.savedLoad;window.rejectLoad(Error("test failure"))');
    await ready();
    assert(await js('mesh===window.savedMesh&&!canvas.inert&&!!el("timeline-status").textContent'));
    await click('latest-capture');
    assert(await js('!captureDate&&!placesPanel.hidden&&!mapParams().has("at")'));
    await click('play-captures');
    assert(await js('playing&&!!captureDate'));
    await click('play-captures');
    await wait(2700);
    assert(await js('!playing&&!timelineBusy&&!mapParams().has("play")'));
    await click('latest-capture');
    assert(await js('!captureDate&&canFollowSun&&!placesPanel.hidden'));
    console.log('Timeline navigation, retained frame, rollback and playback passed');
    app.quit();
}).catch(error=>{console.error(error);app.exit(1)});
