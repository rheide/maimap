let machine, bundle, url, files, base, line='', ready=false, outstanding=false;
const bytes=async name=>{
    const [offset,size]=files[name];
    if(url){
        if(!size)return new Uint8Array();
        const r=await fetch(url,{headers:{Range:'bytes='+(base+offset)+'-'+(base+offset+size-1)}});
        if(r.status!==206)throw Error('Cannot read generator asset '+name);
        return new Uint8Array(await r.arrayBuffer());
    }
    return new Uint8Array(await bundle.slice(base+offset,base+offset+size).arrayBuffer());
};
const send=(type,fields={})=>postMessage({type,...fields});
async function boot(msg){
    ({bundle,url,files,base}=msg);
    send('status',{message:'Loading the browser runtime…'});
    const wasm=await bytes('wasm');
    const warm=!!files['preworld.gz']&&!msg.prepare;
    const inflate=async key=>new Response(new Blob([await bytes(key)]).stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer();
    const bootFiles=warm?{}:{bzimage:{buffer:(await bytes('kernel')).buffer},initrd:{buffer:await inflate('initrd.gz')}};
    machine=new V86({wasm_fn:async imports=>(await WebAssembly.instantiate(wasm,imports)).instance.exports,
        bios:{buffer:(await bytes('bios')).buffer},vga_bios:{buffer:(await bytes('vga')).buffer},...bootFiles,
        memory_size:(msg.profile==='forge'?2040:640)*1024*1024,filesystem:{},
        cmdline:'console=ttyS0 tsc=reliable mitigations=off random.trust_cpu=on',autostart:false,
        disable_keyboard:true,disable_mouse:true,disable_speaker:true});
    await new Promise(resolve=>machine.add_listener('emulator-ready',resolve));
    const put=(path,value)=>machine.create_file('/'+path,new TextEncoder().encode(value));
    if(msg.prepare)await put('prepare-world','1');
    if(msg.serverJar)await machine.create_file('/official-server.jar',new Uint8Array(await msg.serverJar.arrayBuffer()));
    await put('settings',msg.settings);
    await put('start',/*GUEST_SCRIPT*/);
    await put('seed',msg.seed);
    const pack=Object.keys(files).filter(k=>k.startsWith('pack/'));
    const safe=k=>!k.split('/').some(v=>!v||v==='..'||v==='.')&&!/[\0\n\r]/.test(k);
    if(!pack.every(safe))throw Error('Invalid pack paths');
    const quote=s=>"'"+s.replaceAll("'","'\\''")+"'";
    const dirs=new Set(pack.map(n=>n.slice(0,n.lastIndexOf('/'))));
    await put('dirs',Array.from(dirs,d=>'mkdir -p '+quote('/mnt/'+d)).join('\n')+'\n');
    const launch='hostname maimap; ifconfig lo 127.0.0.1 up; mount --bind /proc /j/proc; mount --bind /sys /j/sys; mount --bind /dev /j/dev; mount --bind /mnt /j/exchange; mount -t tmpfs none /j/game; mount -t tmpfs none /j/tmp; chroot /j /bin/sh /exchange/start; echo ATLAS_EXIT\n';
    let started=warm;
    const diagnostics=[];
    async function serial(raw){
        if(raw){diagnostics.push(raw);if(diagnostics.length>20)diagnostics.shift();}
        if(raw==='MAIMAP_DIRS'){
            for(let i=0;i<pack.length;i+=4){
                await Promise.all(pack.slice(i,i+4).map(async k=>machine.create_file('/'+k,await bytes(k))));
                if(i%32===0)send('status',{message:'Loading pack files '+Math.min(i+4,pack.length)+' / '+pack.length});
            }
            send('status',{message:'Pack loaded. Starting Forge and registering mods…'});
            machine.serial0_send(launch);return;
        }
        if(raw.includes('ATLAS_SEED_GATE')&&msg.prepare){
            await machine.stop();
            const state=await machine.save_state();
            const compressed=await new Response(new Blob([state]).stream().pipeThrough(new CompressionStream('gzip'))).arrayBuffer();
            postMessage({type:'prepared',state:compressed},[compressed]);return;
        }
        if(raw.includes('ATLAS_READY')){ready=true;send('ready')}
        else if(raw.includes('ATLAS_SAMPLE ')){
            const payload=await machine.read_file('/sample.gz');
            outstanding=false;postMessage({type:'sample',payload},[payload.buffer]);
        }else if(raw.includes('ATLAS_CHUNK ')){
            const payload=await machine.read_file('/chunk.gz');
            outstanding=false;postMessage({type:'chunk',payload},[payload.buffer]);
        }else if(raw.includes('ATLAS_FAILED')||raw==='ATLAS_EXIT'||raw.includes('Out of memory: Killed process'))throw Error('Generator stopped. '+diagnostics.slice(-12).join(' '));
        else if(raw.includes('[Server thread/')||raw.includes('Loading tweak class')||raw.includes('Forge Mod Loader'))
            send('status',{message:raw.split(']: ').at(-1).slice(0,150)});
    }
    machine.add_listener('serial0-output-byte',b=>{
        if(b===10){const raw=line.trim();line='';serial(raw).catch(report);return}
        if(b!==13)line=(line+String.fromCharCode(b)).slice(-1000);
        if(!started&&line.endsWith('~% ')){
            started=true;
            if(pack.length)machine.serial0_send('sh /mnt/dirs && echo MAIMAP_DIRS\n');
            else{send('status',{message:'Starting Minecraft in the browser…'});machine.serial0_send(launch)}
        }
    });
    if(warm){
        send('status',{message:'Restoring Minecraft before world creation…'});
        await machine.restore_state(await inflate('preworld.gz'));
        await put('world-seed',msg.seed);
    }
    machine.run();
}
function report(e){send('error',{message:e.message||String(e)})}
onmessage=async({data})=>{
    try{
        if(data.type==='boot')await boot(data);
        else if(data.type==='request'&&ready&&!outstanding){
            outstanding=true;
            await machine.create_file('/request',new TextEncoder().encode([data.x,data.z,...(data.step?[data.step]:[])].join(' ')));
        }
    }catch(e){report(e)}
};
