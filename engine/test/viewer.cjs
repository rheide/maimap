// electron engine/test/viewer.cjs http://localhost:8139/
// Run against a trusted live development archive with a connected clock.
const {app,BrowserWindow}=require('electron');
const assert=require('node:assert/strict');
const wait=ms=>new Promise(resolve=>setTimeout(resolve,ms));
app.whenReady().then(async()=>{
    const base=new URL(process.argv.at(-1));
    assert(['127.0.0.1','localhost','[::1]'].includes(base.hostname));
    const w=new BrowserWindow({show:false,width:1152,height:768,
        webPreferences:{sandbox:true,backgroundThrottling:false,offscreen:true}});
    const js=source=>w.webContents.executeJavaScript(source);
    async function open(query){
        const url=new URL(base);
        url.search=query;
        await w.loadURL(url.href);
        for(let i=0;i<400;i++){
            if(await js('!!mesh&&!pending&&!loadingKey&&clockGeneration>0'))return;
            await wait(100);
        }
        throw Error('Viewer did not settle');
    }
    await open('?x=1193.3006&y=149&z=-11960.5182&az=40.4997&pitch=33.7502&span=12.3732&sunAz=307');
    assert.equal(await js("el('sun-follow').checked"),false);
    assert.equal(await js('sunBearing'),307);
    // The client captured horizontal overlays at these heights, 0.0001 blocks apart.
    for(let i=0;i<4;i++){
        const separated=await js(`(()=>{
            az+=.0002;requestDraw();draw();
            const m=gl.getUniform(terrainProgram,uniforms.camera);
            const d=y=>Math.round((m[6]*Math.fround(y)+m[14]+1)*.5*(2**gl.getParameter(gl.DEPTH_BITS)-1));
            return d(69.002)<d(69.0019)&&d(69.0019)<d(69)&&gl.getError()===0;
        })()`);
        assert(separated,'Overlay depth collision');
    }
    await open('?x=1281.4926&y=149&z=-12088.1945&az=45.25&pitch=26.5844&span=14.8404');
    for(let i=0;i<60&&!await js('!!serverClock');i++)await wait(100);
    assert.equal(await js("el('sun-follow').checked"),true);
    const manual=await js("el('sun-follow').click();location.search");
    assert.equal(new URLSearchParams(manual).get('sunSync'),'0');
    await open(manual);
    assert.equal(await js("el('sun-follow').checked"),false);
    assert(await js(`(()=>{
        const m=shadowSlots[shadowIndex].matrix;
        const x=1168-active.x,z=-12198-active.z;
        return m&&[0,1,2].every(i=>Math.abs(m[i]*x+m[i+4]*69+m[i+8]*z+m[i+12])<1);
    })()`),'Ground beneath wall sign outside shadow projection');
    await open('?x=2870.1771&y=149&z=-13134.3449&az=45&pitch=30&span=25.8395&sunSync=1');
    assert(await js(`(()=>{
        setSun(270,60,true);
        const get=capture=>{
            const original=pixelViewKey;
            try{
                pixelViewKey=()=>capture?'test'+Math.random():null;
                shadowBlendStart=-1e6;
                draw();
                const a=new Uint8Array(canvas.width*canvas.height*4);
                gl.readPixels(0,0,canvas.width,canvas.height,gl.RGBA,gl.UNSIGNED_BYTE,a);
                return a;
            }finally{pixelViewKey=original}
        };
        get(false);
        const a=get(false),b=get(true);
        return pixelViews.at(-1)?.pad===0&&a.every((v,i)=>v===b[i])&&gl.getError()===0;
    })()`),'Live sun moved geometry between shadow blend and cached frame');
    await js('cursor=[575,383];queueCursor()');
    for(let i=0;i<50&&!await js('cursorLabel.includes(" · ")');i++)await wait(100);
    assert.match(await js('cursorLabel'),/Z -\d+ +· +\w/);
    console.log('Overlay depth, shadow coverage, server clock manual override, sun frame consistency and biome hover passed');
    app.quit();
}).catch(error=>{console.error(error);app.exit(1)});
