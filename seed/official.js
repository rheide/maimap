// The launcher pins these exact Mojang objects for Minecraft Java 1.12.2.
const officialFiles={
    client:['0f275bc1547d01fa5f56ba34bdc87d981ee12daf',10180113],
    server:['886945bfb2b978778c3a0288fd7fab09d315b25f',30222121]
};
function officialURL(role){return 'https://piston-data.mojang.com/v1/objects/'+officialFiles[role][0]+'/'+role+'.jar'}
async function jarDigest(bytes){
    if(globalThis.crypto?.subtle)return Array.from(new Uint8Array(await crypto.subtle.digest('SHA-1',bytes)),b=>b.toString(16).padStart(2,'0')).join('');
    // Web Crypto is unavailable on plain HTTP LAN origins.
    const size=bytes.byteLength,padded=new Uint8Array(Math.ceil((size+9)/64)*64);
    padded.set(new Uint8Array(bytes));padded[size]=128;
    const view=new DataView(padded.buffer);view.setUint32(padded.length-4,size*8);
    const state=new Uint32Array([0x67452301,0xefcdab89,0x98badcfe,0x10325476,0xc3d2e1f0]),w=new Uint32Array(80);
    const rot=(n,s)=>(n<<s)|(n>>>(32-s));
    for(let p=0;p<padded.length;p+=64){
        let [a,b,c,d,e]=state;
        for(let i=0;i<80;i++){
            w[i]=i<16?view.getUint32(p+i*4):rot(w[i-3]^w[i-8]^w[i-14]^w[i-16],1);
            const f=i<20?(b&c)|(~b&d):i<40?b^c^d:i<60?(b&c)|(b&d)|(c&d):b^c^d;
            const k=i<20?0x5a827999:i<40?0x6ed9eba1:i<60?0x8f1bbcdc:0xca62c1d6;
            const t=(rot(a,5)+f+e+k+w[i])|0;e=d;d=c;c=rot(b,30);b=a;a=t;
        }
        state[0]+=a;state[1]+=b;state[2]+=c;state[3]+=d;state[4]+=e;
    }
    return Array.from(state,n=>n.toString(16).padStart(8,'0')).join('');
}
async function officialJar(role){
    const [hash,size]=officialFiles[role],key='official-1.12.2:'+hash;
    let jar=el(role+'Jar').files[0];
    if(!jar){jar=await cached(key);if(jar)return jar;
        try{
            const res=await fetch(officialURL(role),{credentials:'omit',referrerPolicy:'no-referrer'});
            if(!res.ok)throw Error(res.status);jar=await res.blob();
        }catch{throw Error('Choose your official 1.12.2 '+role+' JAR below. Your browser could not fetch it directly.')}
    }
    if(jar.size!==size||await jarDigest(await jar.arrayBuffer())!==hash)throw Error('The '+role+' JAR does not match Minecraft 1.12.2.');
    await cached(key,jar);return jar;
}
async function openClientResources(blob){
    const bytes=await blob.arrayBuffer(),v=new DataView(bytes),entries=new Map();
    let end=bytes.byteLength-22;
    while(end>=0&&v.getUint32(end,true)!==0x06054b50)end--;
    if(end<0)throw Error('Missing JAR directory');
    let p=v.getUint32(end+16,true);
    for(let i=0;i<v.getUint16(end+10,true);i++){
        if(v.getUint32(p,true)!==0x02014b50)throw Error('Invalid JAR directory');
        const n=v.getUint16(p+28,true),name=decoder.decode(new Uint8Array(bytes,p+46,n));
        if(name.startsWith('assets/minecraft/'))entries.set(name.slice(17),[v.getUint32(p+42,true),v.getUint32(p+20,true),v.getUint16(p+10,true)]);
        p+=46+n+v.getUint16(p+30,true)+v.getUint16(p+32,true);
    }
    async function read(path){
        const [offset,size,method]=entries.get(path);
        const start=offset+30+v.getUint16(offset+26,true)+v.getUint16(offset+28,true);
        const data=blob.slice(start,start+size);
        if(method===0)return data;
        if(method!==8)throw Error('Unexpected JAR compression');
        return new Response(data.stream().pipeThrough(new DecompressionStream('deflate-raw'))).blob();
    }
    const documents=new Map();
    async function json(path){
        if(!entries.has(path))return {};
        if(!documents.has(path))documents.set(path,read(path).then(b=>b.text()).then(JSON.parse));
        return documents.get(path);
    }
    return {entries,read,json};
}
async function officialMaterial(s,key){
    if(s.materials.has(key))return s.materials.get(key);
    const [id,metaText,props='']=key.split(' '),meta=Number(metaText),name=id.replace(/^minecraft:/,'');
    const properties=Object.fromEntries(props.split(',').filter(Boolean).map(pair=>pair.split('=')));
    const type=properties.variant||properties.type||properties.color||'';
    const woods=['oak','spruce','birch','jungle','acacia','dark_oak'];
    const wood=woods[name==='planks'?meta%6:(meta&3)+(name.endsWith('2')?4:0)];
    const special={tallgrass:['dead_bush','tall_grass','fern'][meta],snow_layer:'snow_layer',
        yellow_flower:'dandelion',red_flower:properties.type};
    const locations=[special[name],properties.color&&properties.color+'_'+name,/^(log2?|leaves2?|planks)$/.test(name)&&wood+'_'+name.replace(/2$/,''),
        type&&type+'_'+name,type,name].filter(Boolean);
    const jar=s.resources,loc=locations.find(n=>jar.entries.has('blockstates/'+n+'.json'))||name;
    const doc=await jar.json('blockstates/'+loc+'.json'),variants=doc.variants||{};
    const matches=k=>k.split(',').every(pair=>{const [n,v]=pair.split('=');return properties[n]===v});
    const variant=Object.keys(variants).find(matches)??('normal' in variants?'normal':Object.keys(variants)[0]);
    let choice=variants[variant]??doc.multipart?.find(p=>!p.when)?.apply??{};
    if(Array.isArray(choice))choice=choice[0];
    const loadModel=async(ref,depth=0)=>{
        if(depth>16)return {};
        const m=await jar.json('models/block/'+ref.replace(/^(minecraft:)?(block\/)?/,'')+'.json');
        const parent=m.parent?await loadModel(m.parent,depth+1):{};
        return {...parent,...m,textures:{...parent.textures,...m.textures}};
    };
    const model=await loadModel(choice.model||loc);
    async function sprite(ref){
        for(let i=0;i<16&&ref?.startsWith('#');i++)ref=model.textures?.[ref.slice(1)];
        if(!ref)return -1;
        const path='textures/'+ref.replace(/^minecraft:/,'')+'.png';
        if(!jar.entries.has(path))return -1;
        if(!s.textures.has(path)){
            const raw=new Uint8Array(await (await jar.read(path)).arrayBuffer());
            let str='';for(let i=0;i<raw.length;i+=8192)str+=String.fromCharCode(...raw.subarray(i,i+8192));
            s.textures.set(path,s.images.length);s.images.push([path,btoa(str)]);
        }
        return s.textures.get(path);
    }
    const liquid=name.includes('water')&&['water','flowing_water'].includes(name)?'water':['lava','flowing_lava'].includes(name)?'lava':null;
    const faces=Array(6).fill(await sprite(liquid?'blocks/'+liquid+'_still':'#particle')),quads=[];
    const sides=['east','west','up','down','south','north'];
    for(const element of model.elements||[]){
        const [x,y,z]=element.from,[X,Y,Z]=element.to;
        const corners=[[[X,y,z],[X,Y,z],[X,Y,Z],[X,y,Z]],[[x,y,z],[x,Y,z],[x,Y,Z],[x,y,Z]],[[x,Y,z],[X,Y,z],[X,Y,Z],[x,Y,Z]],[[x,y,z],[X,y,z],[X,y,Z],[x,y,Z]],[[x,y,Z],[X,y,Z],[X,Y,Z],[x,Y,Z]],[[x,y,z],[X,y,z],[X,Y,z],[x,Y,z]]];
        for(const [dir,f] of Object.entries(element.faces||{})){
            const side=sides.indexOf(dir),tex=await sprite(f.texture);if(side<0||tex<0)continue;
            const points=corners[side].map(p=>p.slice());
            const uv=points.map(([a,b,c])=>[[16-c,16-b],[c,16-b],[a,c],[a,16-c],[a,16-b],[16-a,16-b]][side]);
            const us=uv.map(q=>q[0]),vs=uv.map(q=>q[1]);
            for(const q of uv)for(let k=0;k<2;k++){
                const coords=k?vs:us,lo=Math.min(...coords),hi=Math.max(...coords);
                q[k]=(f.uv?f.uv[k]+(q[k]-lo)*(f.uv[k+2]-f.uv[k])/(hi-lo||1):q[k])/16;
            }
            for(const p of points){
                for(const r of [element.rotation,{axis:'x',angle:-choice.x,origin:[8,8,8]},{axis:'y',angle:-choice.y,origin:[8,8,8]}]){
                    if(!r?.angle)continue;
                    const i=('xyz'.indexOf(r.axis)+1)%3,j=(i+1)%3,a=r.angle*Math.PI/180,u=p[i]-r.origin[i],v=p[j]-r.origin[j],scale=r.rescale?1/Math.cos(a):1;
                    p[i]=r.origin[i]+(u*Math.cos(a)-v*Math.sin(a))*scale;p[j]=r.origin[j]+(u*Math.sin(a)+v*Math.cos(a))*scale;
                }
                for(let i=0;i<3;i++)p[i]/=16;
            }
            const shift=(f.rotation||0)/90;
            faces[side]=tex;quads.push([side,tex,points,uv.slice(shift).concat(uv.slice(0,shift))]);
        }
    }
    const native=quads.length&&(choice.x||choice.y||model.elements.some(e=>e.rotation||e.from.some(v=>v!==0)||e.to.some(v=>v!==16)));
    const kind=liquid||(name.includes('leaves')?'leaf':name.includes('glass')&&!native?'glass':native?'native':'cube');
    const row={name:id,meta,kind,faces,quads},index=s.rows.push(row)-1;
    s.materials.set(key,index);return index;
}
