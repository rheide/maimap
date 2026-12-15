const {app,BrowserWindow,nativeImage}=require('electron');
const {options,render}=require('./picture-options.cjs');
const {spawn}=require('node:child_process');
const {once}=require('node:events');
let job;
try{job=options(process.argv.slice(process.argv.indexOf(__filename)+1))}
catch(e){console.error(e.message);process.exit(1)}
const edge=Math.min(1024,Math.max(job.width,job.height));
app.commandLine.appendSwitch('force-device-scale-factor','1');
app.commandLine.appendSwitch('use-angle','swiftshader');
app.commandLine.appendSwitch('enable-unsafe-swiftshader');

// Runs in the trusted, local viewer. Keep the same light projection across the mosaic.
async function prepare(job,edge){
    if(!gl)throw Error('WebGL 2 is unavailable');
    const deadline=performance.now()+120000;
    while(!active||loadingKey||!mesh){
        if(performance.now()>deadline||(!statusBox.hidden&&!statusBox.textContent.startsWith('Opening')))
            throw Error(statusBox.textContent||'Timed out opening the map');
        await new Promise(resolve=>setTimeout(resolve,40));
    }
    el('sun-follow').checked=false;el('sun-follow').dispatchEvent(new Event('change'));
    shadows=job.shadows;setSun(...job.sun,true);
    az=radians(job.az);pitch=radians(job.pitch);
    const base=[job.center[0]-active.x,job.center[1],job.center[2]-active.z];
    const scale=job.span/job.height;
    const tiled=Math.max(job.width,job.height)>edge;
    if(shadows&&tiled){
        target=base;span=scale*Math.max(job.width,job.height);
        await loadDistrictTiles(active,span<=512?desiredStep():Math.max(8,desiredStep()));
        mesh.sunCenter=base;mesh.sunRadius=Math.max(128,span+active.ymax-active.ymin);
        mesh.sunDirty=true;draw();
    }
    window.capturePatch=async(left,top)=>{
        // A fixed square viewport lets edge patches be cropped without changing pixel scale.
        const right=(left+edge/2-job.width/2)*scale, up=(job.height/2-top-edge/2)*scale;
        const a=Math.sin(az),b=Math.cos(az),s=Math.sin(pitch),c=Math.cos(pitch);
        target=[base[0]+right*b-up*a*s,base[1]+up*c,base[2]-right*a-up*b*s];
        span=edge*scale;
        // Slide cameras along their sightline to keep tall mosaics inside the depth range.
        const shift=(base[1]-target[1])/s;
        target=[target[0]+shift*a*c,base[1],target[2]+shift*b*c];
        await loadDistrictTiles(active,desiredStep());
        if(!mesh.parts.length)return null;
        if(tiled)mesh.sunDirty=false;
        shadowBlendStart=-Infinity;draw();
        const error=gl.getError();if(error)throw Error('WebGL error '+error);
        return canvas.toDataURL('image/png');
    };
}

async function capture(){
    const w=new BrowserWindow({show:false,width:edge,height:edge,useContentSize:true,
        webPreferences:{backgroundThrottling:false,sandbox:true,nodeIntegration:false}});
    w.webContents.setWindowOpenHandler(()=>({action:'deny'}));
    await w.loadURL(job.url);
    const js=source=>w.webContents.executeJavaScript(source);
    await js('('+prepare.toString()+')('+JSON.stringify(job)+','+edge+')');
    const encoder=spawn('ffmpeg',['-v','error','-f','rawvideo','-pixel_format','bgra','-video_size',job.width+'x'+job.height,
        '-i','pipe:0','-frames:v','1','-pix_fmt','rgb24','-c:v','png','-threads','1','-y',job.output],{stdio:['pipe','ignore','inherit']});
    const finished=once(encoder,'close');
    encoder.stdin.on('error',()=>{}); // write callbacks propagate a closed encoder.
    let hasPixels=false;
    try{
        for(let top=0;top<job.height;top+=edge){
            const rows=Math.min(edge,job.height-top),band=Buffer.alloc(job.width*rows*4);
            for(let left=0;left<job.width;left+=edge){
                const png=await js('capturePatch('+left+','+top+')');
                if(!png)continue;
                const img=nativeImage.createFromDataURL(png);
                if(img.getSize().width!==edge||img.getSize().height!==edge)throw Error('Unexpected WebGL framebuffer size');
                const bitmap=img.toBitmap(),columns=Math.min(edge,job.width-left);
                for(let y=0;y<rows;y++)bitmap.copy(band,(y*job.width+left)*4,y*edge*4,(y*edge+columns)*4);
            }
            if(!hasPixels)hasPixels=new Uint32Array(band.buffer,band.byteOffset,band.length/4).some(pixel=>pixel!==0);
            await new Promise((resolve,reject)=>encoder.stdin.write(band,e=>e?reject(e):resolve()));
            console.log('Rendered '+Math.min(job.height,top+rows)+' / '+job.height+' rows');
        }
        if(!hasPixels)throw Error('The camera does not intersect any published map tiles');
        encoder.stdin.end();const [code]=await finished;if(code!==0)throw Error('PNG encoder exited with '+code);
    }finally{encoder.stdin.destroy();encoder.kill();w.destroy()}
}
app.whenReady().then(()=>render(job,capture)).then(()=>app.exit(0),e=>{console.error(e);app.exit(1)});
