// electron engine/test/viewer.cjs http://localhost:8139/
// Run against a trusted live development archive with a connected clock.
const {app,BrowserWindow}=require('electron');
const assert=require('node:assert/strict');
const wait=ms=>new Promise(resolve=>setTimeout(resolve,ms));
app.whenReady().then(async()=>{
    const base=new URL(process.argv.at(-1));
    assert(['127.0.0.1','localhost','[::1]'].includes(base.hostname));
    const w=new BrowserWindow({show:false,width:1152,height:768,
        webPreferences:{partition:'viewer-test',sandbox:true,backgroundThrottling:false,offscreen:true}});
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
    assert.equal(await js("el('sun-follow').checked"),false);
    assert.equal(await js("performance.getEntriesByType('resource').some(r=>r.name.includes('clock.json'))"),false);
    const follow=await js("el('sun-follow').click();location.search");
    assert.equal(new URLSearchParams(follow).get('sunSync'),'1');
    for(let i=0;i<60&&!await js('!!serverClock');i++)await wait(100);
    assert(await js('!!serverClock'));
    assert.equal(await js("el('sun-follow').checked"),true);
    const manual=await js("el('sun-follow').click();location.search");
    assert.equal(new URLSearchParams(manual).get('sunSync'),null);
    await open(manual);
    assert.equal(await js("el('sun-follow').checked"),false);
    assert(await js(`(()=>{
        const m=shadowSlots[shadowIndex].matrix;
        const x=1168-active.x,z=-12198-active.z;
        return m&&[0,1,2].every(i=>Math.abs(m[i]*x+m[i+4]*69+m[i+8]*z+m[i+12])<1);
    })()`),'Ground beneath wall sign outside shadow projection');
    await open('?x=2870.1771&y=149&z=-13134.3449&az=45&pitch=30&span=25.8395&sunSync=1');
    assert.equal(await js("el('sun-follow').checked"),true);
    assert(await js(`(()=>{
        setSun(270,60,true);
        const original=pixelViewKey,margin=pixelMargin,finish=finishPixelCapture;
        const capture=mode=>{
            // The blend and retained frame both use overscan. Compare with
            // identical lighting and discard the transient frame as in draw().
            pixelViewKey=()=>mode==='direct'?null:'test-'+mode;
            finishPixelCapture=(v,w,h,keep)=>finish(v,w,h,mode!=='transient'&&keep);
            shadowBlendStart=-1e6;
            draw();
            const a=new Uint8Array(canvas.width*canvas.height*4);
            gl.readPixels(0,0,canvas.width,canvas.height,gl.RGBA,gl.UNSIGNED_BYTE,a);
            return a;
        };
        const same=(a,b)=>a.length===b.length&&a.every((v,i)=>v===b[i]);
        try{
            capture('direct');
            const transient=capture('transient'),cached=capture('retained'),hits=pixelHits;
            if(!same(transient,cached)||!same(cached,capture('retained'))||pixelHits!==hits+1)return false;
            // Also compare direct rendering with a zero-margin capture.
            pixelMargin=()=>0;
            return same(capture('direct'),capture('zero'))&&pixelViews.at(-1)?.pad===0&&gl.getError()===0;
        }finally{pixelViewKey=original;pixelMargin=margin;finishPixelCapture=finish}
    })()`),'Live sun moved geometry between shadow blend and cached frame');
    await js('cursor=[575,383];queueCursor()');
    for(let i=0;i<50&&!await js('cursorLabel.includes(" · ")');i++)await wait(100);
    assert.match(await js('cursorLabel'),/Z -\d+ +· +\w/);
    console.log('Overlay depth, shadow coverage, server clock manual override, sun frame consistency and biome hover passed');
    assert(await js(`(()=>{
        const help=el('help-panel'),places=el('places');
        el('help-button').click();
        const opened=!help.hidden&&help.clientHeight<=390&&help.scrollHeight>help.clientHeight&&
            help.querySelector('a').href==='https://github.com/rheide/maimap#readme'&&
            places.nextElementSibling.id==='map-help';
        help.scrollTop=help.scrollHeight;
        const scrolled=help.scrollTop>0;
        window.dispatchEvent(new KeyboardEvent('keydown',{key:'Escape'}));
        return opened&&scrolled&&help.hidden&&el('help-button').getAttribute('aria-expanded')==='false';
    })()`),'Scrollable help and Escape dismissal');
    const detailLink=await js("detailMenu.value='4';detailMenu.dispatchEvent(new Event('change'));location.search");
    assert.equal(new URLSearchParams(detailLink).get('detail'),'4');
    await open(detailLink);
    assert.equal(await js('detailMenu.value+":"+activeStep'),'4:4');
    assert.equal(await js("detailMenu.value='0';detailMenu.dispatchEvent(new Event('change'));mapParams().has('detail')"),false);
    await open(detailLink.replace('detail=4','detail=invalid'));
    assert.equal(await js('detailMenu.value'),'0');
    // Exercise the real Places menu without writing to the map or leaving a preference.
    assert(await js(`(()=>{
        const before=localStorage.getItem(preferenceKey);
        try{
            hiddenGroups.clear();
            marks=[{name:'East',x:1,y:64,z:1,category:'Rail Stations'},
                {name:'West',x:2,y:64,z:2,category:'rail stations'},
                {name:'Tower',x:3,y:64,z:3}];
            showResults();
            const groups=document.querySelectorAll('.place-category');
            if(groups.length!==2)return false;
            groups[0].querySelector('button').click();
            if(groups[0].nextElementSibling.children.length!==2)return false;
            groups[0].querySelector('input').click();
            if(shownPlaces.length!==1||shownPlaces[0].name!=='Tower')return false;
            searchPlaces.value='rail';
            showResults();
            return document.querySelectorAll('.place-items:not([hidden]) button').length===2&&
                !document.querySelector('.place-category input').checked;
        }finally{
            if(before===null)localStorage.removeItem(preferenceKey);
            else localStorage.setItem(preferenceKey,before);
        }
    })()`),'Placemark categories, filtering and visibility');
    assert(await js(`(async()=>{
        serverMarks=[{name:'Station',x:20,y:80,z:5}];
        el('new-place').click();
        el('pin-name').value='Station';el('pin-category').value='Rail';
        el('save-pin').click();
        localMarks.clear();readPins();
        if(localMarks.size!==1||marks.length!==2)return false;
        const upload=async entries=>{
            const input=el('places-file'),transfer=new DataTransfer();
            transfer.items.add(new File([JSON.stringify(entries)],'pins.json'));
            input.files=transfer.files;await input.onchange({target:input});
        };
        const pin={name:'North',x:24,y:80,z:1};
        await upload([pin,{name:'Invalid'}]);
        if(localMarks.size!==1)return false;
        await upload([pin,{...pin,name:'station'}]);
        let download;
        const click=HTMLAnchorElement.prototype.click;
        try{
            HTMLAnchorElement.prototype.click=function(){download=fetch(this.href).then(r=>r.json())};
            el('export-places').click();
            const pins=await download;
            return pins.length===2&&pins[0].category==='Rail'&&pins[1].name==='North';
        }finally{HTMLAnchorElement.prototype.click=click}
    })()`),'Local pin persistence, import validation, duplicates and export isolation');
    console.log('Placemark categories and browser storage passed');
    app.quit();
}).catch(error=>{console.error(error);app.exit(1)});
