'use strict';
let data=JSON.parse(document.querySelector('#data').textContent);
document.querySelector('#data').remove();
const el=id=>document.getElementById(id);
const brandIcon=document.querySelector("img.mark");
if(brandIcon){
    const link=document.createElement("link");
    link.rel="icon";link.href=brandIcon.src;document.head.append(link);
}
const canvas=el('view'), area=el('area'), statusBox=el('status');
// iOS omits deviceMemory. Use an explicit mobile rendering policy rather than
// interpreting a missing memory hint as desktop capacity.
const memoryHint=navigator.deviceMemory;
const compactMobile=/iPhone|iPad|iPod|Android/i.test(navigator.userAgent)||
    (navigator.platform==='MacIntel'&&navigator.maxTouchPoints>1)||memoryHint<=2;
const gl=canvas.getContext('webgl2',{alpha:true,antialias:!compactMobile});
const radians=d=>d*Math.PI/180;
const clamp=(x,a,b)=>Math.max(a,Math.min(b,x));
const requestDraw=()=>{if(!pending){pending=true;requestAnimationFrame(draw)}};
let generatedLayer=null;
let pending=false, active, mesh, az, pitch, span, target, shadows=true, selection=0;
function fail(e){statusBox.hidden=false;statusBox.textContent=e.message||String(e);console.error(e)}

async function decode(scene,step,raw){
    if(!raw && scene.files)raw=await catalogBuffer(scene.files[step]);
    if(!raw){
        const encoded=step===1?scene.geometry:scene.levels[step];
        const source=new Blob([Uint8Array.from(atob(encoded),c=>c.charCodeAt(0))]);
        raw=await new Response(source.stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer();
    }
    const d=new DataView(raw), rows=[];
    const row=(p,x,y,z)=>[x+d.getUint8(p),y+d.getUint8(p+1),z+d.getUint8(p+2),d.getUint8(p+3),d.getUint8(p+4),d.getUint8(p+5),d.getUint16(p+6,true),d.getUint16(p+8,true)];
    // J and G store signed world heights and 32-bit palette indices.
    if(d.getUint8(0)===74){
        const n=(d.byteLength-1)/15,field=(r,i)=>d.getUint8(1+i*n+r);
        if(!Number.isInteger(n))throw Error('Truncated detail tile');
        const word=(r,i)=>field(r,i)|(field(r,i+1)<<8),int=(r,i)=>word(r,i)|(word(r,i+2)<<16);
        for(let r=0;r<n;r++)rows.push([field(r,0),int(r,1),field(r,5),field(r,6),field(r,7),field(r,8),int(r,9)>>>0,word(r,13)]);
        return rows;
    }
    if(d.getUint8(0)===83){
        const n=(d.byteLength-1)/10, field=(r,i)=>d.getUint8(1+i*n+r);
        for(let r=0;r<n;r++){
            rows.push([field(r,0),field(r,1),field(r,2),field(r,3),field(r,4),field(r,5),
                field(r,6)+256*field(r,7),field(r,8)+256*field(r,9)]);
        }
        return rows;
    }
    const extended=d.getUint8(0)===71;
    if(extended||d.getUint8(0)===76){
        const yAt=p=>extended?d.getInt32(p,true):d.getUint8(p);
        const matAt=p=>extended?d.getUint32(p+4,true):d.getUint16(p+1,true);
        const bytes=extended?10:5;
        const size=d.getUint8(1),stride=d.getUint8(2),cols=Math.ceil(size/stride);
        const width=scene.width??size,depth=scene.depth??size;
        const slot=(x,z)=>3+bytes*(z*cols+x);
        for(let j=0;j<cols;j++)for(let i=0;i<cols;i++){
            const p=slot(i,j),m=matAt(p);if(!m)continue;
            const x=i*stride,z=j*stride,y=yAt(p),w=Math.min(width-x,stride),h=Math.min(depth-z,stride),aux=d.getUint16(p+bytes-2,true);
            if(w<=0||h<=0)continue;
            rows.push([x,y,z,2,w,h,m-1,aux]);
            if(scene.palette)continue; // District sides are stitched after loading adjacent groups.
            for(const [f,di,dj] of [[0,1,0],[1,-1,0],[4,0,1],[5,0,-1]]){
                const ni=i+di,nj=j+dj;if(ni<0||nj<0||ni>=cols||nj>=cols)continue;
                const q=slot(ni,nj),low=yAt(q);
                if(matAt(q)&&y>low)rows.push([x+(f===0?w-1:0),low+1,z+(f===4?h-1:0),f,f<2?h:w,y-low,m-1,aux]);
            }
        }
        const bands=new Map();
        for(let p=3+cols*cols*bytes;p<d.byteLength;p+=9){
            const key=(d.getUint8(p)*256+d.getUint8(p+1))*8+d.getUint8(p+2);
            let list=bands.get(key);
            if(!list)bands.set(key,list=[]);
            list.push([d.getUint8(p+3),d.getUint8(p+4),d.getUint16(p+5,true),d.getUint16(p+7,true)]);
        }
        rows.facades=bands;
        return rows;
    }
    let p=1;
    if(d.getUint8(0)===77 || d.getUint8(0)===80){
        if(d.getUint8(0)===80){
            const n=d.getUint32(p,true);p+=4;
            for(let i=0;i<n;i++,p+=10)rows.push(row(p,0,0,0));
        }
        const count=d.getUint32(p,true),patterns=[];p+=4;
        for(let i=0;i<count;i++){const length=d.getUint32(p,true);p+=4;patterns.push([p,p+length]);p+=length}
        for(;p<d.byteLength;p+=5){
            const [start,end]=patterns[d.getUint16(p+3,true)];
            for(let j=start;j<end;j+=10)rows.push(row(j,d.getUint8(p),d.getUint8(p+1),d.getUint8(p+2)));
        }
    }else{
        if(d.getUint8(0)===72){
            const s=d.getUint8(p++);
            for(let z=0;z<s;z++)for(let x=0;x<s;x++,p+=5){
                const m=d.getUint16(p+1,true);if(m)rows.push([x,d.getUint8(p),z,2,1,1,m-1,d.getUint16(p+3,true)]);
            }
        }
        for(;p<d.byteLength;p+=10)rows.push(row(p,0,0,0));
    }
    return rows;
}

const vertexSource=`#version 300 es
layout(location=0) in vec3 pos;layout(location=7) in vec3 instanceOffset;
layout(location=1) in vec2 uv;
layout(location=2) in float layer;
layout(location=3) in vec3 tint;
layout(location=4) in float face;
layout(location=5) in float opacity;
layout(location=9) in float packedMask;layout(location=6) in vec2 joinData;flat out ivec2 joinInfo;
layout(location=8) in vec4 placement;
layout(location=10) in vec4 railX;layout(location=11) in vec4 railY;layout(location=12) in vec4 railZ;
uniform bool railPass;uniform bool useTemplates;uniform float pointPixels;
uniform highp sampler2D templates;
vec4 readVertex(int texel){
    int width=textureSize(templates,0).x;
    return texelFetch(templates,ivec2(texel%width,texel/width),0);
}
uniform mat4 camera, sun, oldSun;
out vec3 tex;out vec3 color;out vec4 lightPos, oldLightPos;out float alpha;
void main(){
vec3 p=pos+instanceOffset;float side=face;
joinInfo=ivec2(joinData.x,joinData.y+packedMask);tex=vec3(uv,layer);color=tint;alpha=opacity;
// Instanced rectangle: four unit corners share two endpoints, a layer
// and lighting. The texture coordinates remain in world space.
if(face>=8.){
    side=face-8.;
    p=instanceOffset;
    if(side<2.){
        if(pos.x>0.)p.y=uv.x;
        if(pos.y>0.)p.z=uv.y;
    }else{
        if(pos.x>0.)p.x=uv.x;
        if(pos.y>0.){if(side<4.)p.z=uv.y;else p.y=uv.y;}
    }
    tex.xy=vec2(side<2.?p.z:p.x,side==2.||side==3.?p.z:-p.y);
}
if(useTemplates){
    int i=int(placement.w)*16+gl_VertexID*4;
    vec4 a=readVertex(i),b=readVertex(i+1),c=readVertex(i+2),d=readVertex(i+3);
    p=a.xyz+placement.xyz;tex=vec3(a.w,b.xy);color=vec3(b.zw,c.x);
    side=c.y;alpha=c.z;joinInfo=ivec2(c.w,d.x);
    if(pointPixels>0.){
        vec4 farCorner=readVertex(i+8);
        p=(a.xyz+farCorner.xyz)*.5+placement.xyz;
        gl_PointSize=clamp(pointPixels*1.3,1.,4.);
    }
}
if(side==-3.){
    vec3 right=normalize(vec3(camera[0][0],camera[1][0],camera[2][0]));
    vec3 up=normalize(vec3(camera[0][1],camera[1][1],camera[2][1]));
    p+=right*float(joinInfo.x)/1024.+up*float(joinInfo.y-32768)/1024.;joinInfo=ivec2(-1,0);
}
if(railPass){vec4 local=vec4(p,1.);p=vec3(dot(railX,local),dot(railY,local),dot(railZ,local));}
gl_Position=camera*vec4(p,1.);lightPos=sun*vec4(p,1.);oldLightPos=oldSun*vec4(p,1.);
float shade=side<0.?1.:side<1.5?.6:side<2.5?1.:side<3.5?.5:.8;
color*=shade;}`;
const fragSource=`#version 300 es
precision highp float;precision highp sampler2DArray;
flat in ivec2 joinInfo;uniform sampler2DArray atlas;uniform sampler2D depth,oldDepth;uniform float shadowMix,shadowStrength;uniform float pointPixels;uniform float atlasGrid;uniform bool shadowPass, shadows, pickPass;
in vec3 tex;in vec3 color;in vec4 lightPos, oldLightPos;in float alpha;out vec4 outputColor;
float occlusion(sampler2D texDepth,vec4 pos){
vec3 p=pos.xyz*.5+.5;
float shade=0.;
{
    // Compare against the receiver plane at the center of each shadow texel.
    vec3 dx=dFdx(p),dy=dFdy(p);
    float determinant=dx.x*dy.y-dx.y*dy.x;
    vec2 slope=abs(determinant)>1e-10
        ?clamp(vec2(dx.z*dy.y-dy.z*dx.y,dx.x*dy.z-dy.x*dx.z)/determinant,vec2(-4.),vec2(4.))
        :vec2(0.);
    if(all(greaterThan(p,vec3(0.))) && all(lessThan(p,vec3(1.)))){
        vec2 resolution=vec2(textureSize(texDepth,0));
        for(int x=-1;x<=1;x++)for(int y=-1;y<=1;y++){
            vec2 uv=(floor(p.xy*resolution)+vec2(x,y)+.5)/resolution;
            float receiver=p.z+dot(slope,uv-p.xy);
            shade+=float(texture(texDepth,uv).r<receiver-.00012);
        }
    }
}
return shade;
}
void main(){
// Minecraft culls back faces of its terrain quads, including blended surfaces.
if(joinInfo.x==-2 && !gl_FrontFacing)discard;
vec3 sampleAt=tex;
if(joinInfo.x>=0 && joinInfo.y!=0){
    vec2 uv=fract(tex.xy);ivec2 q=ivec2(floor(uv*2.));int m=joinInfo.y;
    bool h=(m & (1<<q.x))!=0, v=(m & (1<<(2+q.y)))!=0, diag=(m & (1<<(4+q.x+2*q.y)))!=0;
    if(h||v){
        int k=q.x+4*q.y+((h&&v&&diag)?0:((h?8:0)+(v?2:0)));
        sampleAt=vec3((vec2(k%4,k/4)+fract(uv*2.))*.25,float(joinInfo.x));
    }
}
if(atlasGrid>1.){
    float layer=floor(sampleAt.z+.5);
    vec2 cell=vec2(mod(layer,atlasGrid),mod(floor(layer/atlasGrid),atlasGrid));
    sampleAt=vec3((cell+fract(sampleAt.xy))/atlasGrid,floor(layer/(atlasGrid*atlasGrid)));
}
vec4 c=pointPixels>0.?textureLod(atlas,sampleAt,clamp(log2(32./pointPixels),0.,5.)):textureGrad(atlas,sampleAt,dFdx(tex.xy)/atlasGrid,dFdy(tex.xy)/atlasGrid);if(c.a<.32 && alpha>=1.)discard;
if(pickPass){
    if(c.a*alpha<.05)discard;
    highp uint d=uint(round(gl_FragCoord.z*16777215.));
    outputColor=vec4(float(d>>16u),float((d>>8u)&255u),float(d&255u),255.)/255.;return;
}
if(shadowPass){outputColor=vec4(1.);return;}
float shade=shadows?occlusion(depth,lightPos):0.;
if(shadows && shadowMix<1.)shade=mix(occlusion(oldDepth,oldLightPos),shade,shadowMix);
outputColor=vec4(c.rgb*color*(1.-shade*.039*shadowStrength),alpha<1.?c.a*alpha:1.);}`;
function program(vertex=vertexSource,fragment=fragSource){
    const prog=gl.createProgram();
    for(const [type,src] of [[gl.VERTEX_SHADER,vertex],[gl.FRAGMENT_SHADER,fragment]]){
        const shader=gl.createShader(type);gl.shaderSource(shader,src);gl.compileShader(shader);
        if(!gl.getShaderParameter(shader,gl.COMPILE_STATUS))throw Error(gl.getShaderInfoLog(shader));gl.attachShader(prog,shader);
    }
    gl.linkProgram(prog);if(!gl.getProgramParameter(prog,gl.LINK_STATUS))throw Error(gl.getProgramInfoLog(prog));
    gl.useProgram(prog);return prog;
}

let uniforms, depthBuffer, depthTex, shadowSize, atlas;
const atlasGrids=new WeakMap(),atlasCapacity=new WeakMap();
// Filter straight-alpha sprites in premultiplied space so transparent black
// never bleeds into a leaf or crop when a block covers only a few pixels.
function spriteMips(pixels,all=false){
    let covered=0,cutout=true;
    for(let i=3;i<pixels.length;i+=4){
        if(pixels[i])covered++;
        if(pixels[i]!==0&&pixels[i]!==255)cutout=false;
    }
    if(!all&&(covered===pixels.length/4||!covered))return [];
    const coverage=covered/(pixels.length/4),levels=[];
    for(let width=16;width>=1;width/=2){
        const next=new Uint8Array(width*width*4);
        for(let y=0;y<width;y++)for(let x=0;x<width;x++){
            const dest=4*(y*width+x),src=8*(y*2*width+x),stride=width*8;
            let a=0,r=0,g=0,b=0;
            for(const i of [src,src+4,src+stride,src+stride+4]){
                const weight=pixels[i+3];a+=weight;
                r+=weight*pixels[i];g+=weight*pixels[i+1];b+=weight*pixels[i+2];
            }
            if(a){next[dest]=Math.round(r/a);next[dest+1]=Math.round(g/a);next[dest+2]=Math.round(b/a)}
            next[dest+3]=Math.round(a/4);
        }
        pixels=next;
        const result=next.slice();
        if(cutout&&coverage<1&&width>1){
            const values=next.filter((_,index)=>index%4===3).sort();
            const boundary=values[Math.min(values.length-1,Math.floor((1-coverage)*values.length))];
            if(boundary>0)for(let i=3;i<result.length;i+=4)result[i]=Math.min(255,Math.round(result[i]*82/boundary));
        }
        levels.push(result);
    }
    return levels;
}
// Share compressed downloads between workers and keep only a bounded set.
// Blob slices let each worker decompress just the requested member.
// Live URLs identify an ordered set of immutable assets. The HTTP server
// concatenates just those files and prepends their end offsets. Static packs
// already know their offsets, so both paths share readPack and decompression.
function batchFiles(names,limit){
    const groups=new Map(),result=names.slice();
    for(const [i,name] of names.entries()){
        const m=/^(models|sprites|structure|lod-\d+)-([a-f0-9]{64})\.bin\.gz$/.exec(name);
        if(!m)continue;
        if(!groups.has(m[1]))groups.set(m[1],new Map());
        const group=groups.get(m[1]);
        if(!group.has(m[2]))group.set(m[2],[]);
        group.get(m[2]).push(i);
    }
    for(const [kind,group] of groups){
        const keys=[...group.keys()];
        for(let i=0;i<keys.length;i+=limit){
            const hashes=keys.slice(i,i+limit);
            if(hashes.length===1)continue;
            const url='batch/'+kind+'/'+hashes.join('-');
            hashes.forEach((hash,n)=>{
                for(const pos of group.get(hash))result[pos]=url+'#'+n;
            });
        }
    }
    return result;
}
function originalMember(url){
    const match=typeof url==='string'&&/batch\/([a-z0-9-]+)\/([a-f0-9-]+)#(\d+)$/.exec(url);
    if(!match)return url;
    const hash=match[2].split('-')[Number(match[3])];
    if(match[1]==='regions')return url.slice(0,match.index)+'region-'+hash+'.json.gz';
    return url.slice(0,match.index)+(match[1]==='mesh1'?'models':match[1]==='atlas1'?'sprites':match[1])+'-'+hash+'.bin.gz';
}
function batchCatalog(files){
    return {...files,pages:batchFiles(files.pages,4).map(p=>p.replace('batch/models/','batch/mesh1/')),sprites:batchFiles(files.sprites,8).map(p=>files.rgba?p:p.replace('batch/sprites/','batch/atlas1/'))};
}
function batchTerrain(tiles){
    const levels=new Set(tiles.flatMap(t=>Object.keys(t.files)));
    for(const level of levels){
        const names=batchFiles(tiles.map(t=>t.files[level]),level==='1'?2:level==='structure'?4:16);
        names.forEach((name,i)=>{if(name)tiles[i].files[level]=name});
    }
}
function batchWide(wide){
    for(const pages of Object.values(wide??{})){
        const regions=new Map();
        for(const t of pages){
            const key=Math.floor(t.x/(4*t.width))+','+Math.floor(t.z/(4*t.depth));
            if(!regions.has(key))regions.set(key,[]);
            regions.get(key).push(t);
        }
        for(const tiles of regions.values())batchTerrain(tiles);
    }
    return wide;
}
function prepareRegions(data){
    data.catalogFiles=batchCatalog(data.catalogFiles);
    const scene=data.scenes[0];
    batchWide(scene.wide);
    if(data.directory){
        scene.tiles=[];
        liveBins.set(scene,new Map());
        const pages=new Map();
        for(const [key,url] of Object.entries(data.directory)){
            const [x,z]=key.split(',').map(Number);
            // Include the adjacent terrain needed for stitching at page edges.
            const bounds=tileBounds({x:x*2048-256,z:z*2048-256,width:2560,depth:2560,
                ymin:scene.minY??0,ymax:scene.maxY??256},scene);
            pages.set(key,{url,bounds});
        }
        directories.set(scene,{names:data.regions,pages,pending:new Map(),
            files:Object.fromEntries(data.levels.map(step=>[step,true]))});
        delete data.directory;
        return;
    }
    if(data.tileBins?.length){
        const files=Object.fromEntries(data.levels.map(step=>[step,true]));
        const bins=new Map();
        scene.tiles=[];
        data.tileBins.forEach((raw,id)=>{
            const key=raw.slice(0,raw.indexOf(',',raw.indexOf(',')+1));
            bins.set(key,{id,raw,files});
        });
        delete data.tileBins;
        liveBins.set(scene,bins);
        openBin(scene,bins.values().next().value);
        return;
    }
    const groups=data.regions.map(name=>({name,tiles:[]}));
    const files=Object.fromEntries(data.levels.map(step=>[step,true]));
    scene.tiles=scene.tiles.map(([x,z,width,depth,ymin,ymax,id,liveVersion],ordinal)=>{
        const tile={x,z,width,depth,ymin,ymax,liveVersion,files,ordinal,regionId:id};
        const group=groups[id];
        group.tiles.push(tile);
        regionOf.set(tile,group);
        return tile;
    });
}
// Do not put group members on tile objects sent through structured clone.
const regionOf=new WeakMap();
function streamRegions(selected){
    const groups=new Set();
    for(const {tile} of selected){
        const group=regionOf.get(tile);
        // Only live region files have hashes. Historical regions use a
        // timestamp and signed region ID and load directly via loadRegion.
        if(group&&!group.loading&&!group.batch&&/^region-[a-f0-9]{64}\.json\.gz$/.test(group.name))groups.add(group);
    }
    const list=[...groups];
    for(let i=0;i<list.length;i+=12){
        const part=list.slice(i,i+12);
        if(part.length<2)continue;
        const path='batch/regions/'+part.map(g=>g.name.slice(7,71)).join('-');
        part.forEach((g,n)=>g.batch=path+'#'+n);
    }
}
function loadRegion(tile){
    const group=regionOf.get(tile);
    if(!group)return;
    if(!group.loading)group.loading=(async()=>{
        const members=JSON.parse(new TextDecoder().decode(await catalogBuffer(group.batch??group.name)));
        batchTerrain(members);
        members.forEach((row,i)=>{
            const t=group.tiles[i];
            // An edit may have arrived while this original region was in flight.
            if(!regionOf.has(t))return;
            Object.assign(t,row);
            regionOf.delete(t);
            const sections=mobileDetailTiles.get(t);
            if(sections)for(const part of sections){
                const {x,z,width,depth,section}=part;
                Object.assign(part,t,{x,z,width,depth,section,rails:sectionRails(t,...section)});
                regionOf.delete(part);
            }
        });
    })().catch(error=>{group.loading=null;throw error});
    return group.loading;
}
function sectionRails(tile,x,z,width,depth){
    return tile.rails?.filter(([a,,b])=>x<=a&&a<x+width&&z<=b&&b<z+depth);
}
function tileNeighbors(scene,tile,step){
    return step<=1||tile.wide?[]:tilesNear(scene,tile.x,tile.z,128,128).filter(n=>
        (n.x<tile.x+tile.width&&tile.x<n.x+n.width&&(n.z+n.depth===tile.z||tile.z+tile.depth===n.z))||
        (n.z<tile.z+tile.depth&&tile.z<n.z+n.depth&&(n.x+n.width===tile.x||tile.x+tile.width===n.x)));
}

function packReader(fetchBlob,limit,budget=0,wholeKey=false){
    // Cache the compressed, content-addressed packs by bytes. A couple of
    // large models shouldn't push out dozens of small terrain batches.
    const sizes=new Map();
    let bytes=0;

    function trim(){
        while(cache.size>limit||bytes>budget){
            const first=cache.keys().next().value;
            bytes-=sizes.get(first)??0;sizes.delete(first);cache.delete(first);
        }
    }

    const cache=new Map();
    return url=>{
        const key=wholeKey?url:url.split('#')[0];
        let pending=cache.get(key);
        if(pending)cache.delete(key);
        else pending=fetchBlob(key).catch(error=>{
            if(cache.get(key)===pending)cache.delete(key);
            throw error;
        });
        cache.set(key,pending);
        if(budget&&!sizes.has(key)){
            sizes.set(key,0);
            pending.then(blob=>{
                if(cache.get(key)!==pending)return;
                sizes.set(key,blob.size);bytes+=blob.size;trim();
            },()=>{if(!cache.has(key))sizes.delete(key)});
        }
        trim();
        return pending;
    };
}
// Keep independent, cacheable HTTP streams. The first four bytes per member
// are cumulative offsets; release each gzip member as soon as it arrives.
async function streamedBatch(response,count){
    const size=Number(response.headers.get('Content-Length'));
    if(!response.body||!Number.isInteger(size)||size<=4*count||size>(/\/batch\/(atlas1|mesh1|parts1|geometry)\//.test(response.url)?16777216:4194304))
        throw Error('Invalid batch length');
    const reader=response.body.getReader(),pending=[];
    const members=Array.from({length:count},()=>{
        const promise=new Promise((resolve,reject)=>pending.push({resolve,reject}));
        promise.catch(()=>{}); // Not every member is needed by this viewport.
        return promise;
    });
    (async()=>{
        let pos=0,index=0,start=count*4,ends;
        const header=new Uint8Array(start),parts=[];
        try{
            for(;;){
                const {done,value}=await reader.read();
                if(done)break;
                if(pos+value.length>size)throw Error('Oversized batch');
                let p=0;
                if(!ends){
                    p=Math.min(value.length,header.length-pos);
                    header.set(value.subarray(0,p),pos);pos+=p;
                    if(pos<header.length)continue;
                    const view=new DataView(header.buffer);
                    ends=members.map((_,i)=>view.getUint32(4*i,true));
                    if(ends[count-1]!==size||ends.some((v,i)=>v<=(i?ends[i-1]:start)))throw Error('Invalid batch offsets');
                }
                while(p<value.length){
                    const n=Math.min(ends[index]-pos,value.length-p);
                    parts.push(value.subarray(p,p+n));p+=n;pos+=n;
                    if(pos===ends[index]){
                        pending[index++].resolve(new Blob(parts));parts.length=0;
                    }
                }
            }
            if(index!==count)throw Error('Truncated batch');
        }catch(error){
            for(const item of pending)item.reject(error);
            reader.cancel().catch(()=>{});
        }finally{reader.releaseLock()}
    })();
    return {members,size};
}
// Neighboring tiles share uncompressed grids, even when built by different
// workers. Limit this cache to the current working set.
const sharedGrid=packReader(async url=>{
    const buffer=await catalogBuffer(url);
    return {buffer,size:buffer.byteLength};
},192,8*1024*1024,true);
const fetchPack=async url=>{
    const res=await fetch(url,typeof url==='string'&&url.startsWith('batch/geometry/')?{signal:AbortSignal.timeout(3500)}:{cache:'force-cache'});
    if(!res.ok)throw Error('Map download failed ('+res.status+') '+url);
    if(/(?:^|\/)batch\//.test(url)&&res.body&&res.headers.has('Content-Length'))
        return streamedBatch(res,url.slice(url.lastIndexOf('/')+1).split('-').length);
    return res.blob();
};
// Share compressed model groups across workers. A cold group falls back
// to its single parent page while the host prepares smaller responses.
// One read-only session per live map. Tile selection and cache checks stay
// local: the server only receives missing content IDs, cancellations and ACKs.
function openTileStream(){
    const mode=mapParams().get('stream');
    if(!data.tileStream||mode==='0'||mapParams().get('meshCache')==='0'||data.staticDemo||captureDate||compactMobile||!window.WebSocket)return;
    const dim=location.pathname.match(/^\/d\/([a-zA-Z0-9_-]+)\//)?.[1]??'_';
    const address=(location.protocol==='https:'?'wss://':'ws://')+location.host+'/_maimap/'+dim;
    const jobs=new Map(),byKey=new Map(),warm=new Map();
    const stats={received:0,cancelled:0,bytes:0,misses:0,predicted:0,hits:0};
    let socket,serial=0,retry=0,timeout,warmBytes=0;
    const ack=Uint8Array.of(4);
    function finish(job,value){
        jobs.delete(job.id);byKey.delete(job.key);
        job.resolve(value);
        if(!jobs.size)clearTimeout(timeout);
    }
    function fail(ws){
        if(socket!==ws)return;
        socket=null;retry=performance.now()+5000;
        ws.close();
        for(const job of jobs.values())finish(job,undefined);
    }
    function watchdog(ws){
        clearTimeout(timeout);
        if(jobs.size)timeout=setTimeout(()=>fail(ws),3500);
    }
    function connect(){
        if(socket||performance.now()<retry)return;
        let ws;
        try{ws=new WebSocket(address,'maimap.v1')}catch{retry=Infinity;return}
        socket=ws;ws.binaryType='arraybuffer';
        ws.onopen=()=>{if(ws===socket&&data.liveUpdates)ws.send(Uint8Array.of(5))};
        ws.onerror=()=>fail(ws);
        ws.onclose=()=>{
            if(ws!==socket)return;
            if(jobs.size||!ws.protocol)fail(ws);
            else socket=null;
        };
        ws.onmessage=({data:frame})=>{
            if(ws!==socket)return;
            if(frame.byteLength<8||frame.byteLength>61448)return fail(ws);
            const view=new DataView(frame),job=jobs.get(view.getUint32(0)),size=view.getUint32(4);
            if(frame.byteLength===8&&!view.getUint32(0)&&!size){scheduleLiveCheck();return}
            ws.send(ack);
            stats.bytes+=frame.byteLength;
            if(!job)return; // A cancelled frame can still be in flight.
            watchdog(ws);
            if(size>16777216||(job.size!==undefined&&job.size!==size)||job.used+frame.byteLength-8>size)return fail(ws);
            job.size=size;
            job.parts.push(new Uint8Array(frame,8));job.used+=frame.byteLength-8;
            if(job.used!==size)return;
            if(!size){stats.misses++;finish(job,null);return}
            const blob=new Blob(job.parts);
            stats.received++;
            if(job.tile){
                warm.set(job.key,{blob,predicted:!!job.predictedUntil});warmBytes+=size;
                while(warmBytes>12*1024*1024){
                    const first=warm.keys().next().value;
                    warmBytes-=warm.get(first).blob.size;warm.delete(first);
                }
            }
            finish(job,blob);
        };
    }
    function available(){
        if(captureDate||!data.tileStream)return false;
        connect();
        return socket?.readyState===WebSocket.OPEN;
    }
    function ask(key,tile,predict=false){
        if(warm.has(key)){
            const cached=warm.get(key);
            if(!predict&&cached.predicted){stats.hits++;cached.predicted=false}
            return cached.blob;
        }
        const existing=byKey.get(key);
        if(existing){
            if(!predict&&existing.predictedUntil){existing.predictedUntil=0;stats.hits++}
            return existing.promise;
        }
        if(!available()||jobs.size>=32)return;
        if(predict){
            if(jobs.size>=2||navigator.connection?.saveData)return;
            stats.predicted++;
        }
        const id=++serial,cmd=new Uint8Array(tile?37:38);
        cmd[0]=tile?1:2;
        new DataView(cmd.buffer).setUint32(1,id);
        for(let i=5;i<cmd.length;i++)cmd[i]=parseInt(key.slice(2*i-10,2*i-8),16);
        const job={id,key,tile,parts:[],used:0,predictedUntil:predict?performance.now()+150:0};
        job.promise=new Promise(resolve=>job.resolve=resolve);
        jobs.set(id,job);byKey.set(key,job);
        if(jobs.size===1)watchdog(socket);
        socket.send(cmd);
        return job.promise;
    }
    function retain(keys,step){
        const now=performance.now();
        for(const job of jobs.values())if(job.tile&&!keys.has(job.tile)){
            if(step===2&&moving&&previousZoom&&job.predictedUntil>now)continue;
            const cmd=Uint8Array.of(3,0,0,0,0);
            new DataView(cmd.buffer).setUint32(1,job.id);
            if(socket?.readyState===WebSocket.OPEN)socket.send(cmd);
            stats.cancelled++;finish(job,false);
        }
    }
    window.addEventListener('pagehide',()=>socket?.close());
    connect();
    return {ask,retain,available,stats,has:key=>warm.has(key)||byKey.has(key),models:mode==='all'};
}
let tileStream;
const queuedParts=[];
const modelPart=packReader(key=>new Promise((resolve,reject)=>{
    function http(){
        queuedParts.push({key,resolve,reject});
        if(queuedParts.length===1)setTimeout(flushParts,2);
    }
    const request=tileStream?.models&&tileStream.ask(key);
    if(request)request.then(blob=>blob===undefined?http():blob?resolve(blob):reject(Error('Cold group')));
    else http();
}),compactMobile?256:2048,(compactMobile?4:32)*1024*1024);
function flushParts(){
    while(queuedParts.length){
        const batch=queuedParts.splice(0,16);
        const url='batch/parts1/'+batch.map(r=>r.key).join('-');
        fetchPack(url).then(pack=>{
            batch.forEach(({resolve,reject},i)=>{
                if(!pack.members){reject(Error('No model stream'));return}
                pack.members[i].then(blob=>blob.size>1?resolve(blob):reject(Error('Cold group')),reject);
            });
        },error=>batch.forEach(r=>r.reject(error)));
    }
}
const terrainPacks=packReader(fetchPack,compactMobile?12:512,(compactMobile?4:32)*1024*1024);
const modelPacks=packReader(fetchPack,256,(data.modelParts?32:64)*1024*1024);
const readPack=url=>(!compactMobile&&url.includes('batch/mesh1/')?modelPacks:terrainPacks)(url);
readPack.member=async url=>{
    const pack=await readPack(url);
    const index=Number(url.slice(url.lastIndexOf('#')+1));
    if(pack.members)return pack.members[index];
    const count=url.slice(url.lastIndexOf('/')+1,url.indexOf('#')).split('-').length;
    const offsets=new DataView(await pack.slice(0,4*count).arrayBuffer());
    return pack.slice(index?offsets.getUint32((index-1)*4,true):4*count,offsets.getUint32(index*4,true));
};
async function catalogBuffer(url){
    const range=/#(\d+)(?:-(\d+))?$/.exec(url);
    if(range){
        let blob;
        try{
            if(range[2]===undefined&&readPack.member){
                const part=await readPack.member(url);
                return await new Response(part.stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer();
            }
            blob=await readPack(url);
        }
        catch(error){
            // Large assets can exceed the server's batch cap. Immutable
            // members also have individual URLs on live servers.
            const member=originalMember(url);
            if(member===url)throw error;
            return catalogBuffer(member);
        }
        let start=Number(range[1]),end=Number(range[2]);
        if(range[2]===undefined){
            const count=url.slice(url.lastIndexOf('/')+1,url.indexOf('#')).split('-').length;
            const cache=catalogBuffer.headers??=new WeakMap();
            let header=cache.get(blob);
            if(!header){
                header=blob.slice(0,4*count).arrayBuffer().then(buffer=>new DataView(buffer));
                cache.set(blob,header);
            }
            const table=await header;
            end=table.getUint32(4*start,true);
            start=start?table.getUint32(4*(start-1),true):4*count;
        }
        if(start>=end||end>blob.size)throw Error('Invalid map data range');
        return new Response(blob.slice(start,end).stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer();
    }
    const response=await fetch(url,{cache:'force-cache'});
    if(!response.ok)throw Error('Catalog request failed ('+response.status+') '+url);
    return new Response(response.body.pipeThrough(new DecompressionStream('gzip'))).arrayBuffer();
}
async function textures(catalog=data,reuse=null,first=0){
    const layers=catalog.images.length+1,filtered=[];
    // Reserve two small pages on live maps. New captures append sprites
    // without changing any existing layer indices or refetching old pages.
    const capacity=layers+(catalog.liveUpdates?128:0);
    const grid=reuse?atlasGrids.get(reuse):Math.ceil(Math.sqrt(capacity/gl.getParameter(gl.MAX_ARRAY_TEXTURE_LAYERS)));
    if(grid*32>gl.getParameter(gl.MAX_TEXTURE_SIZE))throw Error('Texture catalog exceeds the GPU texture limit');
    const t=reuse??gl.createTexture();
    if(!reuse){
        gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D_ARRAY,t);
        gl.texStorage3D(gl.TEXTURE_2D_ARRAY,6,gl.RGBA8,32*grid,32*grid,Math.ceil(capacity/(grid*grid)));
        atlasGrids.set(t,grid);atlasCapacity.set(t,capacity);
    }
    try{
    const tile=document.createElement('canvas');tile.width=tile.height=32;const ctx=tile.getContext('2d',{willReadFrequently:true});ctx.imageSmoothingEnabled=false;
    let spritePage,spriteBatch,rawCells=false,rawIndices;
    const stride=catalog.catalogFiles&&catalog.regions&&!compactMobile?64:16;
    for(let offset=Math.floor(first/64)*64;offset<layers;offset+=stride){
        if(catalog.catalogFiles && offset<layers-1 && offset%64===0){
            const page=offset/64;
            rawCells=catalog.catalogFiles.rgba&&!catalog.catalogFiles.pngPages?.includes(page);
            if(!spriteBatch||page%4===0)spriteBatch=await Promise.all(catalog.catalogFiles.sprites.slice(page-page%4,page+4).map((url,i)=>i<page%4?null:catalogBuffer(url)));
            const raw=spriteBatch[page%4];spriteBatch[page%4]=null;
            const view=new DataView(raw);spritePage=[];
            rawIndices=new Set();
            for(let p=0;p<raw.byteLength;){
                // A negative length denotes a ready-to-upload RGBA cell.
                const length=rawCells?-4096:view.getInt32(p,true);if(!rawCells)p+=4;
                if(length===-4096)rawIndices.add(spritePage.length);
                const size=Math.abs(length);
                spritePage.push(new Uint8Array(raw,p,size));p+=size;
            }
        }
        const images=rawCells?[]:await Promise.all(Array.from({length:Math.min(stride,layers-1-offset)},async (_,j)=>{
            if(offset+j<first||rawIndices?.has((offset+j)%64))return null;
            const i=offset+j,name=catalog.catalogFiles?i:catalog.images[i][0];
            const bytes=catalog.catalogFiles?spritePage[i%64]:Uint8Array.from(atob(catalog.images[i][1]),c=>c.charCodeAt(0));
            try{return await createImageBitmap(new Blob([bytes],{type:'image/png'}))}
            catch(error){console.warn('Using fallback for unreadable texture',name);return null}
        }));
        gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D_ARRAY,t);
        for(let i=Math.max(first,offset);i<Math.min(offset+stride,layers);i++){
            const img=images[i-offset];
            let pixels;
            if(rawIndices?.has(i%64)&&i<layers-1)pixels=spritePage[i%64];
            else{
                ctx.clearRect(0,0,32,32);
                if(img)ctx.drawImage(img,0,0,img.width,Math.min(img.width,img.height),0,0,32,32);
                else{ctx.fillStyle='#d5cab6';ctx.fillRect(0,0,32,32);ctx.fillStyle='#c5baa8';ctx.fillRect(2,5,5,2);ctx.fillRect(9,11,3,2)}
                pixels=ctx.getImageData(0,0,32,32).data;
            }
            const mips=spriteMips(pixels,!!reuse);if(mips.length)filtered.push([i,mips]);
            img?.close();
            gl.texSubImage3D(gl.TEXTURE_2D_ARRAY,0,(i%grid)*32,(Math.floor(i/grid)%grid)*32,Math.floor(i/(grid*grid)),32,32,1,gl.RGBA,gl.UNSIGNED_BYTE,pixels);
        }
    }
    if(!reuse)gl.generateMipmap(gl.TEXTURE_2D_ARRAY);
    for(const [i,mips] of filtered)mips.forEach((pixels,j)=>{
        const level=j+1,size=32>>level;
        gl.texSubImage3D(gl.TEXTURE_2D_ARRAY,level,(i%grid)*size,(Math.floor(i/grid)%grid)*size,Math.floor(i/(grid*grid)),size,size,1,gl.RGBA,gl.UNSIGNED_BYTE,pixels);
    });
    gl.texParameteri(gl.TEXTURE_2D_ARRAY,gl.TEXTURE_MIN_FILTER,gl.NEAREST_MIPMAP_LINEAR);
    gl.texParameteri(gl.TEXTURE_2D_ARRAY,gl.TEXTURE_MAG_FILTER,gl.NEAREST);return t;
    }catch(error){
        if(!reuse)gl.deleteTexture(t);
        throw error;
    }
}
let shadowSlots=[],shadowIndex=0,shadowBlendStart=-Infinity;
function initShadow(){
    shadowSize=Math.min(compactMobile?1024:2048,gl.getParameter(gl.MAX_TEXTURE_SIZE));
    for(let i=0;i<2;i++){
    depthBuffer=gl.createFramebuffer();depthTex=gl.createTexture();
    gl.activeTexture(gl.TEXTURE1);gl.bindTexture(gl.TEXTURE_2D,depthTex);
    gl.texImage2D(gl.TEXTURE_2D,0,gl.DEPTH_COMPONENT24,shadowSize,shadowSize,0,gl.DEPTH_COMPONENT,gl.UNSIGNED_INT,null);
    for(const pname of [gl.TEXTURE_MIN_FILTER,gl.TEXTURE_MAG_FILTER])gl.texParameteri(gl.TEXTURE_2D,pname,gl.NEAREST);
    for(const pname of [gl.TEXTURE_WRAP_S,gl.TEXTURE_WRAP_T])gl.texParameteri(gl.TEXTURE_2D,pname,gl.CLAMP_TO_EDGE);
    gl.bindFramebuffer(gl.FRAMEBUFFER,depthBuffer);gl.framebufferTexture2D(gl.FRAMEBUFFER,gl.DEPTH_ATTACHMENT,gl.TEXTURE_2D,depthTex,0);
    gl.drawBuffers([gl.NONE]);gl.readBuffer(gl.NONE);
    if(gl.checkFramebufferStatus(gl.FRAMEBUFFER)!==gl.FRAMEBUFFER_COMPLETE)throw Error('Shadow buffer unavailable');
    shadowSlots.push({buffer:depthBuffer,texture:depthTex,matrix:null});
    }
    gl.bindFramebuffer(gl.FRAMEBUFFER,null);
}

// Orthographic view-projection, with the target at clip-space origin.
function matrix(angle,tilt,center,sx,sy,sz){
    const a=Math.sin(angle),b=Math.cos(angle),s=Math.sin(tilt),c=Math.cos(tilt);
    const axes=[[b,0,-a],[-a*s,c,-b*s],[-a*c,-s,-b*c]], scales=[sx,sy,sz];
    const out=new Float32Array(16);out[15]=1;
    axes.forEach((axis,i)=>{axis.forEach((v,j)=>{out[j*4+i]=v/scales[i];out[12+i]-=v*center[j]/scales[i]})});
    return out;
}

function appearance(m,f,aux,catalog,overviewFace=true){
    const tex=m.textureVariants?.[aux]??m.faces[f], name=m.name;
    // Overview cells have no model placement. Project the actual model faces
    // onto each cell side, retaining the dominant sprite and its vertex color.
    if(overviewFace && tex<0 && m.kind==='captured' && f<6){
        if(!m.overviewFaces){
            const quads=(m.variants??catalog.materials[m.geometryRef]?.variants)?.[0]??[];
            const sides=Array.from({length:6},()=>new Map());
            const colors=m.decodedColors??(m.packedColors?Uint8Array.from(atob(m.packedColors),c=>c.charCodeAt(0)):null);
            quads.forEach(([side,sprite,p,uv,transparent,tint,lit],index)=>{
                if(sprite<0)return;
                const a=(Math.floor(side/2)+1)%3,b=(a+1)%3;
                let area=0;
                for(let j=0;j<4;j++){
                    const k=(j+1)%4;
                    area+=p[j][a]*p[k][b]-p[k][a]*p[j][b];
                }
                area=Math.abs(area);
                if(!area)return;
                const sum=sides[side].get(sprite)??[0,0,0,0];
                sum[0]+=area;
                for(let c=0;c<3;c++){
                    let value=tint?.[c]??1;
                    if(colors||lit){
                        value=0;
                        for(let j=0;j<4;j++)value+=colors?colors[index*16+j*4+c]/1020:lit[j][c]/4;
                    }
                    sum[c+1]+=area*value;
                }
                sides[side].set(sprite,sum);
            });
            const strongest=choices=>Array.from(choices).sort((a,b)=>b[1][0]-a[1][0])[0];
            const fallback=strongest(sides.flatMap(side=>Array.from(side)));
            m.overviewFaces=sides.map(side=>{
                const best=strongest(side)??fallback;
                return best?[best[0],best[1].slice(1).map(c=>c/best[1][0]),1]:null;
            });
        }
        if(m.overviewFaces[f])return m.overviewFaces[f];
    }
    let color=[1,1,1], alpha=1;
    if(m.kind==='leaf'||(m.kind==='plant'&&/grass|fern/.test(name))||(name==='minecraft:grass'&&f===2))
        color=[[.51,.74,.36],[.72,.73,.36],[.43,.65,.48],[.40,.55,.30]][aux&3];
    if(m.kind==='water'){
        alpha=.999; // Retain the liquid sprite's own alpha in the blended pass.
        const rgb=m.lightmap?.[aux-256];
        if(rgb!==undefined)color=[(rgb>>16)&255,(rgb>>8)&255,rgb&255].map(v=>v/255);
    }
    if(m.kind==='space glass')alpha=.75;
    if(m.kind==='glass'||(m.kind==='pane'&&name.includes('glass')))alpha=.65;
    const biome=m.biomeColors?.[aux]?.[f];
    const tinted=biome!=null?[(biome>>16)&255,(biome>>8)&255,biome&255].map(v=>v/255):m.faceTints?.[f]??color;
    return [tex>=0?tex:catalog.images.length,tinted,alpha];
}

// Coordinates follow Minecraft X east, Y up, Z south. UVs repeat once per block.
function makeMesh(rows,preview=false,catalog=data){return uploadMesh(packMesh(rows,preview,catalog))}
function packMesh(rows,preview,catalog,template=false,rectangles=false){
    // World positions and UVs keep their float precision. Texture IDs, masks
    // and lighting use the same integer domains as the stored map.
    const compact=!template&&catalog.images.length<32767;
    const stride=compact?32:52;
    class Vertices {
        constructor(capacity){this.length=0;this.allocate(capacity)}
        allocate(capacity){
            const raw=new ArrayBuffer(capacity*stride),bytes=new Uint8Array(raw);
            if(this.bytes)bytes.set(this.bytes);
            this.bytes=bytes;this.floats=new Float32Array(raw);
            if(compact){this.words=new Uint16Array(raw);this.signed=new Int8Array(raw)}
        }
        vertex(x,y,z,u,vertical,texture,color,face,alpha,ctm,mask,light,offset){
            const index=this.length/13;
            if(index*stride===this.bytes.length)this.allocate(Math.max(64,index*2));
            const v=this.floats,i=index*(stride/4);
            v[i]=x;v[i+1]=y;v[i+2]=z;v[i+3]=u;v[i+4]=vertical;
            const r=light?light[offset]/255:color[0],g=light?light[offset+1]/255:color[1],b=light?light[offset+2]/255:color[2];
            if(compact){
                const k=index*32;
                this.words[k/2+10]=texture;
                this.bytes[k+22]=Math.round(r*255);this.bytes[k+23]=Math.round(g*255);this.bytes[k+24]=Math.round(b*255);
                this.signed[k+25]=face;this.words[k/2+13]=Math.round(alpha*65535);
                this.words[k/2+14]=ctm;this.words[k/2+15]=mask;
            }else{
                v[i+5]=texture;v[i+6]=r;v[i+7]=g;v[i+8]=b;v[i+9]=face;
                v[i+10]=alpha;v[i+11]=ctm;v[i+12]=mask;
            }
            this.length+=13;
        }
        used(){return this.bytes.subarray(0,this.length/13*stride)}
    }
    // A grid quad can use one rectangle. A single captured placement can
    // expand into hundreds of quads. Count those during spatial bucketing.
    // A 24-block bucket index fits in 22 bits across the world border.
    const buckets=new Map(),counts=new Map();
    function fits(checks,row){
        if(!checks)return false;
        for(const [axis,v] of checks){
            const t=row[axis];
            if(Math.fround(Math.fround(v)+t)!==Math.fround(v+t))return false;
        }
        return true;
    }
    let solid=0,blend=0,placements=false;
    for(const row of rows){
        const key=catalog.wide?0:Math.floor(row[0]/24)*4194304+Math.floor(row[2]/24);
        let bucket=buckets.get(key);
        if(!bucket)buckets.set(key,bucket=[]);
        bucket.push(row);
        if(row[3]!==6||template)continue;
        placements=true;
        const id=row[6],variant=row[7],model=catalog.materials[id];
        if(model.kind!=='captured'&&model.kind!=='space glass')continue;
        const code=id*65536+variant;
        let count=counts.get(code);
        if(!count){
            const faces=(model.variants??catalog.materials[model.geometryRef]?.variants)?.[variant];
            if(!faces)continue;
            let transparent=0;
            for(const q of faces)if(q[4]||q[7])transparent++;
            // Share opaque faces only. Keep translucent and billboard order.
            const checks=[];
            const eligible=compact&&model.kind==='captured'&&faces.length-transparent>=4&&
                faces.every(q=>q[4]||q[7]||q[3]&&q[2].every(p=>p.every((v,axis)=>{
                    if(v< -1||v>2)return false;
                    if(Math.fround(v)!==v)checks.push([axis,v]);
                    return true;
                })));
            count=[4*(faces.length-transparent),4*transparent,eligible?checks:null,0];
            counts.set(code,count);
        }
        if(!fits(count[2],row)||++count[3]===1)solid+=count[0];
        blend+=count[1];
    }
    const initial=compact&&rectangles?(placements?Math.min(8192,rows.length*4):0):Math.min(65536,Math.max(256,rows.length*4));
    const opaque=new Vertices(template?16:solid?solid+Math.min(8192,rows.length):initial);
    const transparent=new Vertices(template?4:blend?blend+rows.length:64);
    const centers=[],instances=new Map();
    const rect=compact&&rectangles?new Vertices(Math.min(32768,rows.length)):null,rectRanges=[];
    let mat,aux,m,faceTextures, appearanceCache=new Map();
    function quad(points,f,uv,layerOpacity,vertexTint,lit,ox=0,oy=0,oz=0,sx=1,sy=1,sz=1,light=null,offset=0){
        const key=(mat*65536+aux)*16+f+(faceTextures===null?8:0);
        let surface=appearanceCache.get(key);
        if(!surface){surface=appearance(m,f,aux,catalog,faceTextures===null);appearanceCache.set(key,surface)}
        const [tex,tint,opacity]=surface;
        const alpha=preview?1:(layerOpacity??opacity),dest=alpha<1?transparent:opaque;
        if(alpha<1)centers.push(ox+(points[0][0]+points[2][0])*sx/2,
            oy+(points[0][1]+points[2][1])*sy/2,oz+(points[0][2]+points[2][2])*sz/2);
        const texture=Math.max(0,faceTextures?.[f]??tex);
        const ctm=m.kind==='captured'&&layerOpacity<1?-2:(m.ctm??-1);
        for(let j=0;j<4;j++){
            const p=points[j],x=ox+p[0]*sx,y=oy+p[1]*sy,z=oz+p[2]*sz;
            const a=light?light[offset+j*4+3]/255:(lit?.[j]?.[3]??1);
            dest.vertex(x,y,z,uv?uv[j][0]:(f<2?z:x),uv?uv[j][1]:(f===2||f===3?z:-y),
                texture,lit?.[j]??vertexTint??tint,lit||light?-1:f,alpha*a,ctm,aux,light,offset+j*4);
        }
    }
    const planes=[[[0,0,0],[0,1,0],[0,1,1],[0,0,1]],[[0,0,0],[1,0,0],[1,0,1],[0,0,1]],
                  [[0,0,0],[1,0,0],[1,1,0],[0,1,0]]];
    function face(x,y,z,X,Y,Z,f){
        if(rect){
            const key=(mat*65536+aux)*16+f+(faceTextures===null?8:0);
            let surface=appearanceCache.get(key);
            if(!surface){surface=appearance(m,f,aux,catalog,faceTextures===null);appearanceCache.set(key,surface)}
            const [tex,tint,alpha]=surface;
            if(alpha===1){
                rect.vertex(f===0?X:x,f===2?Y:y,f===4?Z:z,f<2?Y:X,f<4?Z:Y,
                    Math.max(0,faceTextures?.[f]??tex),tint,f+8,1,m.ctm??-1,aux);
                return;
            }
        }
        quad(planes[f>>1],f,null,undefined,null,null,f===0?X:x,f===2?Y:y,f===4?Z:z,X-x,Y-y,Z-z);
    }
    // Reuse opaque vertex attributes in their original draw order. Copy the
    // bytes already emitted for this exact material and variant, then place
    // vertices from the original doubles to avoid world-coordinate drift.
    const capturedStarts=new Map();
    function repeatOpaque(faces,x,y,z){
        const id=mat*65536+aux;
        const start=opaque.length/13,first=capturedStarts.get(id);
        if(first===undefined){
            const reusable=faces.every(q=>q[3]&&!q[4]&&!q[7]);
            capturedStarts.set(id,reusable?start:-1);
            return false;
        }
        if(first<0)return false;
        const end=start+4*faces.length;
        if(end*stride>opaque.bytes.length)opaque.allocate(Math.max(end,start*2));
        opaque.bytes.copyWithin(start*stride,first*stride,(first+4*faces.length)*stride);
        const floats=opaque.floats;
        let i=start*8;
        for(let j=0;j<faces.length;j++){
            const points=faces[j][2];
            for(let k=0;k<4;k++,i+=8){
                const p=points[k];
                floats[i]=x+p[0];floats[i+1]=y+p[1];floats[i+2]=z+p[2];
            }
        }
        opaque.length=end*13;
        return true;
    }
    function emitCapture(faces,x,y,z,pass=0){
        if(m.packedColors&&!m.decodedColors)m.decodedColors=Uint8Array.from(atob(m.packedColors),c=>c.charCodeAt(0));
        let offset=0;
        for(const [side,tex,points,uv,translucent,tint,sourceLight,billboard] of faces){
            if(pass&&!!(translucent||billboard)!==(pass===2)){offset+=16;continue}
            if(billboard){
                const [center,offsets]=billboard,world=[x+center[0],y+center[1],z+center[2]];
                centers.push(...world);
                for(let j=0;j<4;j++){
                    const light=m.decodedColors,a=light?light[offset+j*4+3]/255:1;
                    transparent.vertex(...world,...uv[j],tex,sourceLight?.[j]??tint??[1,1,1],-3,.999*a,
                        Math.round(offsets[j][0]*1024),32768+Math.round(offsets[j][1]*1024),light,offset+j*4);
                }
                offset+=16;continue;
            }
            faceTextures??=[];faceTextures[side]=tex<0?catalog.images.length:tex;
            quad(points,side,uv,translucent?(m.kind==='captured'?.999:.93):1,tint,sourceLight,x,y,z,1,1,1,m.decodedColors,offset);
            offset+=16;
        }
    }
    const ranges=[];
    for(const batch of buckets.values()){
        const start=opaque.length/13,firstRect=rect?rect.length/13:0;
        let xmin=Infinity,ymin=Infinity,zmin=Infinity,xmax=-Infinity,ymax=-Infinity,zmax=-Infinity;
        for(const [x,y,z,f,w,h,material,extra] of batch){
        xmin=Math.min(xmin,x);ymin=Math.min(ymin,y);zmin=Math.min(zmin,z);
        xmax=Math.max(xmax,x+(f<2?1:w));ymax=Math.max(ymax,y+(f===2||f===3?1:h));zmax=Math.max(zmax,z+(f<2?w:f<4?h:1));
        mat=material;aux=extra;m=catalog.materials[mat];faceTextures=null;
        if(f===6&&(m.variants||m.geometryRef!==undefined)&&(m.kind==='space glass'||m.kind==='captured')){
            const variants=m.variants??catalog.materials[m.geometryRef].variants;
            const id=mat*65536+aux,entry=counts.get(id);
            if(entry?.[2]&&(entry[3]>1||entry[0]>=1024)&&fits(entry[2],[x,y,z])){
                if(!instances.has(id))instances.set(id,[]);
                instances.get(id).push(x,y,z);
                if(entry[1])emitCapture(variants[aux],x,y,z,2);
                continue;
            }
            if(compact&&m.kind==='captured'&&variants[aux].length>=4&&repeatOpaque(variants[aux],x,y,z))continue;
            emitCapture(variants[aux],x,y,z);
            continue;
        }
        if(m.kind==='native'&&f===6){
            // Only masks affecting a connected part, biome tint or CTM
            // change a native model. Other placements share a draw call.
            let mask=0;
            if(m.ctm!=null||m.biomeColors||m.textureVariants)mask=aux;
            else if(m.parts)for(const part of m.parts)mask|=aux&(1<<part[0]);
            const key=mat*65536+mask;
            if(!instances.has(key))instances.set(key,[]);
            instances.get(key).push(x,y,z);continue;
        }
        if(f<6){
            const liquid=m.kind==='water'||m.kind==='lava';
            const drop=liquid?(1+(m.meta<8?m.meta:0))/9:0;
            face(x,y,z,x+(f<2?1:w),y+(f===2||f===3?1:h)-(f===3?0:drop),z+(f<2?w:f<4?h:1),f);
            continue;
        }
        function box(a,b,c,A,B,C){for(let side=0;side<6;side++)face(x+a,y+b,z+c,x+A,y+B,z+C,side)}
        if(m.kind==='model'){
            for(const [a,b,c,A,B,C,faces] of m.boxes){
                faceTextures=faces;
                for(let side=0;side<6;side++)if(faces[side]>=0)face(x+a,y+b,z+c,x+A,y+B,z+C,side);
            }
        }else if(['wall','pane','fence'].includes(m.kind)){
            const wall=m.kind==='wall',pane=m.kind==='pane';
            const radius=wall?.25:pane?1/16:1/8,lo=.5-radius,hi=.5+radius;
            if(!wall||![3,12].includes(aux))box(lo,0,lo,hi,1,hi);
            const arm=(side,b,B,r)=>{
                const low=.5-r,high=.5+r;
                if(side===0)box(.5,b,low,1,B,high);
                if(side===1)box(0,b,low,.5,B,high);
                if(side===2)box(low,b,.5,high,B,1);
                if(side===3)box(low,b,0,high,B,.5);
            };
            for(let side=0;side<4;side++)if(aux&(1<<side)){
                if(wall)arm(side,0,.8125,.1875);
                else if(pane)arm(side,0,1,.0625);
                else{arm(side,.375,.5625,.0625);arm(side,.75,.9375,.0625)}
            }
        }else if(m.kind==='stairs'){
            const up=!!(m.meta&4);box(0,up?.5:0,0,1,up?1:.5,1);
            for(let i=0;i<4;i++)if(aux&(1<<i)){let a=(i&1)/2,c=(i>>1)/2;box(a,up?0:.5,c,a+.5,up?.5:1,c+.5)}
        }else if(m.kind==='slab'){const b=(m.meta&8)?.5:0;box(0,b,0,w,b+.5,h)}
        else if(m.kind==='layer'){box(0,0,0,w,m.name.endsWith('snow_layer')?(1+(m.meta&7))/8:.0625,h)}
        else if(m.kind==='torch')box(.43,0,.43,.57,.65,.57);
        else if(m.kind==='gate'){
            const alongX=!(m.meta&1),open=!!(m.meta&4);
            const beam=(a,b,c,A,B,C)=>alongX?box(a,b,c,A,B,C):box(c,b,a,C,B,A);
            for(const a of [0,.875])beam(a,.3,.42,a+.125,1,.58);
            for(const b of [.4,.8]){
                if(open){for(const a of [.06,.81])beam(a,b,(m.meta&2)?0:.5,a+.12,b+.12,(m.meta&2)?.5:1)}
                else beam(.125,b,.45,.875,b+.12,.55);
            }
        }else{
            quad([[x,y,z],[x+1,y,z+1],[x+1,y+1,z+1],[x,y+1,z]],4);
            quad([[x,y,z+1],[x+1,y,z],[x+1,y+1,z],[x,y+1,z+1]],5);
        }
    }
        const count=opaque.length/13-start;
        const rectCount=rect?rect.length/13-firstRect:0;
        if(!count&&!rectCount)continue;
        const bounds={center:[(xmin+xmax)/2,(ymin+ymax)/2,(zmin+zmax)/2],
            radius:[(xmax-xmin)/2+2,(ymax-ymin)/2+2,(zmax-zmin)/2+2]};
        if(count)ranges.push({start,count,...bounds});
        if(rectCount)rectRanges.push({start:firstRect,count:rectCount,...bounds});
    }
    const countOpaque=opaque.length/13, groups=[];
    let capacity=countOpaque;
    for(const key of instances.keys()){
        const model=catalog.materials[Math.floor(key/65536)];
        if(model.kind==='captured'){capacity+=counts.get(key)[0];continue}
        capacity+=4*model.quads.length;
        if(model.parts)for(const [f,on,quads] of model.parts)if(!!((key%65536)&(1<<f))===on)capacity+=4*quads.length;
    }
    if(capacity*stride>opaque.bytes.length)opaque.allocate(capacity);
    for(const [key,offsets] of instances){
        mat=Math.floor(key/65536);aux=key%65536;m=catalog.materials[mat];const start=opaque.length/13;
        if(m.kind==='captured'){
            faceTextures=null;
            emitCapture((m.variants??catalog.materials[m.geometryRef].variants)[aux],0,0,0,1);
        }else{
            const selected=[m.quads,...(m.parts||[]).filter(([f,on])=>!!(aux&(1<<f))===on).map(p=>p[2])];
            for(const set of selected)for(const [side,tex,points,uv] of set){faceTextures=[];faceTextures[side]=tex;quad(points,side,uv)}
        }
        // Instances arrive in spatial bucket order. Keep contiguous runs for frustum culling.
        const runs=[];
        for(let first=0;first<offsets.length;){
            const bx=Math.floor(offsets[first]/24),bz=Math.floor(offsets[first+2]/24);
            let low=offsets[first+1],high=low,end=first+3;
            while(end<offsets.length && Math.floor(offsets[end]/24)===bx && Math.floor(offsets[end+2]/24)===bz){
                low=Math.min(low,offsets[end+1]);high=Math.max(high,offsets[end+1]);end+=3;
            }
            runs.push({start:first/3,count:(end-first)/3,center:[bx*24+12,(low+high+1)/2,bz*24+12],
                radius:[14,(high-low+1)/2+2,14]});first=end;
        }
        groups.push({modelKey:key,start,count:opaque.length/13-start,offsets:new Float32Array(offsets),copies:offsets.length/3,runs});
    }
    const solids=opaque.used(),blends=transparent.used();
    let bytes;
    if(!blends.length&&solids.length===solids.buffer.byteLength)bytes=solids;
    else if(!solids.length&&blends.length===blends.buffer.byteLength)bytes=blends;
    else{
        bytes=new Uint8Array(solids.length+blends.length);
        bytes.set(solids);bytes.set(blends,solids.length);
    }
    const all=compact?bytes:new Float32Array(bytes.buffer);
    const used=rect?.used();
    return {rect:used&&used.byteLength===used.buffer.byteLength?used:used?.slice(),rectRanges,groups,all,compact,centers:new Float32Array(centers),ranges,countOpaque,transparentStart:opaque.length/13};
}
// All lanes share one upload allowance while dragging. Large transfers
// yield between slices. A stopped camera immediately resumes full speed.
let uploadFrame,uploaded=0;
async function reserveUpload(size,obsolete){
    const limit=(compactMobile?1:4)*1024*1024;
    while(moving&&!obsolete()){
        if(!uploadFrame)uploadFrame=new Promise(done=>requestAnimationFrame(()=>{
            uploaded=0;uploadFrame=null;done();
        }));
        if(!uploaded||uploaded+size<=limit){uploaded+=size;break}
        await uploadFrame;
    }
}
// Immutable catalog IDs include state, texture, lighting and variant.
// Keep a model resident only while one or more tiles reference it.
const modelPools=new WeakMap();
async function uploadTile(pack,obsolete,catalog){
    let pool;
    if(catalog&&pack.compact&&pack.groups.length&&pack.groups.every(g=>Number.isSafeInteger(g.modelKey))){
        pool=modelPools.get(catalog);
        if(!pool)modelPools.set(catalog,pool=new Map());
    }
    if(moving){
        await reserveUpload((pack.rect?.byteLength??0)+Math.min(pack.all.byteLength,1048576),obsolete);
        if(obsolete())return null;
    }
    // Cached meshes are self-contained. Upload only the terrain and sorted
    // transparent faces here. Shared model vertices stay in their own buffers.
    let bytes=new Uint8Array(pack.all.buffer,pack.all.byteOffset,pack.all.byteLength);
    if(pool){
        const first=pack.countOpaque*32,last=pack.transparentStart*32;
        if(last===bytes.length)bytes=bytes.subarray(0,first);
        else{
            const terrain=new Uint8Array(first+bytes.length-last);
            terrain.set(bytes.subarray(0,first));terrain.set(bytes.subarray(last),first);
            bytes=terrain;
        }
    }
    const gpu=gl.createBuffer();
    try{
        if(bytes.length<=(moving?1:4)*1024*1024){
            gl.bindBuffer(gl.ARRAY_BUFFER,gpu);gl.bufferData(gl.ARRAY_BUFFER,bytes,gl.STATIC_DRAW);
            return uploadMesh(pack,gpu,pool);
        }
        gl.bindBuffer(gl.ARRAY_BUFFER,gpu);gl.bufferData(gl.ARRAY_BUFFER,bytes.length,gl.STATIC_DRAW);
        for(let offset=0;offset<bytes.length;){
            if(obsolete()){gl.deleteBuffer(gpu);return null}
            const size=Math.min(bytes.length-offset,(moving?1:4)*1024*1024);
            gl.bindBuffer(gl.ARRAY_BUFFER,gpu);
            gl.bufferSubData(gl.ARRAY_BUFFER,offset,bytes,offset,size);offset+=size;
            if(offset<bytes.length){
                if(moving)await reserveUpload(Math.min(1048576,bytes.length-offset),obsolete);
                else await new Promise(resolve=>setTimeout(resolve,0));
            }
        }
        return uploadMesh(pack,gpu,pool);
    }catch(error){gl.deleteBuffer(gpu);throw error}
}
let quadElements,quadCapacity=0;
function reserveQuadElements(count){
    if(count<=quadCapacity)return;
    quadCapacity=2**Math.ceil(Math.log2(Math.max(256,count)));
    const indices=new Uint32Array(quadCapacity*6);
    for(let q=0;q<quadCapacity;q++){
        const v=q*4,k=q*6;
        indices[k]=v;indices[k+1]=v+1;indices[k+2]=v+2;
        indices[k+3]=v;indices[k+4]=v+2;indices[k+5]=v+3;
    }
    quadElements??=gl.createBuffer();gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,quadElements);
    gl.bufferData(gl.ELEMENT_ARRAY_BUFFER,indices,gl.STATIC_DRAW);
}
let unitQuad;
// Bind a run of rectangles in the same 32-byte layout as a compact
// vertex. Instance offset supplies the origin, UV the two far endpoints.
function rectangleOffset(first){
    const base=32*first;
    gl.vertexAttribPointer(7,3,gl.FLOAT,false,32,base);
    gl.vertexAttribPointer(1,2,gl.FLOAT,false,32,base+12);
    gl.vertexAttribPointer(2,1,gl.UNSIGNED_SHORT,false,32,base+20);
    gl.vertexAttribPointer(3,3,gl.UNSIGNED_BYTE,true,32,base+22);
    gl.vertexAttribPointer(4,1,gl.BYTE,false,32,base+25);
    gl.vertexAttribPointer(5,1,gl.UNSIGNED_SHORT,true,32,base+26);
    gl.vertexAttribPointer(6,1,gl.SHORT,false,32,base+28);
    gl.vertexAttribPointer(9,1,gl.UNSIGNED_SHORT,false,32,base+30);
}
function uploadRectangles(rect,rectRanges){
    if(!rect?.length)return {};
    const rectVao=gl.createVertexArray(),rectBuffer=gl.createBuffer();
    gl.bindVertexArray(rectVao);
    if(!unitQuad){
        unitQuad=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,unitQuad);
        gl.bufferData(gl.ARRAY_BUFFER,new Float32Array([0,0,1,0,1,1,0,1]),gl.STATIC_DRAW);
    }
    gl.bindBuffer(gl.ARRAY_BUFFER,unitQuad);
    gl.enableVertexAttribArray(0);gl.vertexAttribPointer(0,2,gl.FLOAT,false,0,0);
    gl.bindBuffer(gl.ARRAY_BUFFER,rectBuffer);gl.bufferData(gl.ARRAY_BUFFER,rect,gl.STATIC_DRAW);
    for(const i of [1,2,3,4,5,6,7,9]){
        gl.enableVertexAttribArray(i);gl.vertexAttribDivisor(i,1);
    }
    rectangleOffset(0);
    return {rectBuffer,rectVao,rectRanges,rectFirst:0,rectCount:rect.length/32};
}
function vertexLayout(compact){
    const layout=compact?[[0,3,gl.FLOAT,0],[1,2,gl.FLOAT,12],[2,1,gl.UNSIGNED_SHORT,20],
        [3,3,gl.UNSIGNED_BYTE,22,true],[4,1,gl.BYTE,25],[5,1,gl.UNSIGNED_SHORT,26,true],[6,1,gl.SHORT,28]]
        :[[0,3,gl.FLOAT,0],[1,2,gl.FLOAT,12],[2,1,gl.FLOAT,20],[3,3,gl.FLOAT,24],[4,1,gl.FLOAT,36],[5,1,gl.FLOAT,40],[6,2,gl.FLOAT,44]];
    for(const [i,n,type,offset,normalized=false] of layout){
        gl.enableVertexAttribArray(i);gl.vertexAttribPointer(i,n,type,normalized,compact?32:52,offset);
    }
    if(compact){
        gl.enableVertexAttribArray(9);gl.vertexAttribPointer(9,1,gl.UNSIGNED_SHORT,false,32,30);
    }
}
function uploadMesh({rect,rectRanges,groups,all,compact,centers,ranges,countOpaque,transparentStart},readyBuffer,pool){
    const vao=gl.createVertexArray();gl.bindVertexArray(vao);
    const maxVertices=pool?groups.reduce((max,g)=>Math.max(max,g.count),countOpaque):transparentStart;
    reserveQuadElements(Math.max(1,maxVertices/4));
    const vbo=readyBuffer??gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,vbo);
    if(!readyBuffer)gl.bufferData(gl.ARRAY_BUFFER,all,gl.STATIC_DRAW);
    vertexLayout(compact);
    let positions=null,cursor=0;
    if(groups.length){
        positions=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,positions);
        const values=new Float32Array(groups.reduce((n,g)=>n+g.offsets.length,0));
        for(const g of groups){values.set(g.offsets,cursor);cursor+=g.offsets.length}
        gl.bufferData(gl.ARRAY_BUFFER,values,gl.STATIC_DRAW);
        cursor=0;
    }
    const gpuGroups=groups.map(({offsets,...group})=>{
        group.firstByte=cursor;cursor+=offsets.byteLength;
        if(pool){
            const key=group.modelKey;
            let model=pool.get(key);
            if(!model){
                model={vao:gl.createVertexArray(),vbo:gl.createBuffer(),refs:0,bytes:group.count*32};
                gl.bindVertexArray(model.vao);gl.bindBuffer(gl.ARRAY_BUFFER,model.vbo);
                gl.bufferData(gl.ARRAY_BUFFER,all.subarray(group.start*32,(group.start+group.count)*32),gl.STATIC_DRAW);
                vertexLayout(true);
                gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,quadElements);
                gl.enableVertexAttribArray(7);gl.vertexAttribDivisor(7,1);
                tileBytes+=model.bytes;
                pool.set(key,model);
            }
            model.refs++;group.model=model;group.start=0;
        }
        return group;
    });
    const shared=pool?(transparentStart-countOpaque)*32:0;
    return {...uploadRectangles(rect,rectRanges),vao,vbo,ranges,opaque:countOpaque,transparentStart:pool?countOpaque:transparentStart,
        positions,pool,shared,groups:gpuGroups,centers,ebo:gl.createBuffer(),sunDirty:true};
}
function inView(range,projection){
    for(let axis=0;axis<3;axis++){
        let center=projection[12+axis],extent=0;
        for(let j=0;j<3;j++){
            const t=projection[j*4+axis];
            center+=t*range.center[j];extent+=Math.abs(t)*range.radius[j];
        }
        if(Math.abs(center)>1+extent)return false;
    }
    return true;
}
function visibleRuns(ranges,projection,draw){
    let first=0,count=0;
    for(const range of ranges){
        if(inView(range,projection)){
            if(!count)first=range.start;
            count+=range.count;
        }else if(count){draw(first,count);count=0}
    }
    if(count)draw(first,count);
}
// Multiple track types can share OBJ groups. Each tile uploads only the affine
// transforms returned by the matching pack's rail builder for its instances.
const railMeshes=new Map();
function uploadRails(groups){
    return groups.map(({key,faces,transforms})=>{
        let model=railMeshes.get(key);
        if(!model){
            const material={name:'track',kind:'captured',faces:[-1,-1,-1,-1,-1,-1],variants:{0:faces}};
            model=makeMesh([[0,0,0,6,1,1,0,0]],false,{materials:[material],images:data.images});
            railMeshes.set(key,model);
        }
        const buffer=gl.createBuffer();gl.bindBuffer(gl.ARRAY_BUFFER,buffer);
        gl.bufferData(gl.ARRAY_BUFFER,transforms,gl.STATIC_DRAW);
        return {model,buffer,count:transforms.length/12};
    });
}
function drawRails(groups){
    gl.uniform1i(uniforms.railPass,1);
    for(const {model,buffer,count} of groups){
        gl.bindVertexArray(model.vao);gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,quadElements);
        gl.bindBuffer(gl.ARRAY_BUFFER,buffer);
        for(let i=0;i<3;i++){
            gl.enableVertexAttribArray(10+i);gl.vertexAttribDivisor(10+i,1);
            gl.vertexAttribPointer(10+i,4,gl.FLOAT,false,48,i*16);
        }
        gl.drawElementsInstanced(gl.TRIANGLES,model.opaque/4*6,gl.UNSIGNED_INT,0,count);
    }
    gl.uniform1i(uniforms.railPass,0);
}
function drawSolid(mesh,projection){
    if(mesh.parts){
        for(const part of mesh.parts){
            if(projection&&!inView(part.bounds,projection))continue;
            gl.bindVertexArray(part.vao);drawSolid(part,projection);
            if(part.rails?.length)drawRails(part.rails);
        }
        return;
    }
    if(mesh.table){drawOverview(mesh,false);return}
    if(mesh.rectVao){
        gl.bindVertexArray(mesh.rectVao);
        const draw=(first,count)=>{
            if(mesh.rectFirst!==first){
                gl.bindBuffer(gl.ARRAY_BUFFER,mesh.rectBuffer);
                rectangleOffset(first);mesh.rectFirst=first;
            }
            gl.drawArraysInstanced(gl.TRIANGLE_FAN,0,4,count);
        };
        if(projection)visibleRuns(mesh.rectRanges,projection,draw);else draw(0,mesh.rectCount);
        gl.bindVertexArray(mesh.vao);
    }
    gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,quadElements);
    gl.disableVertexAttribArray(7);gl.vertexAttrib3f(7,0,0,0);if(!projection)gl.drawElements(gl.TRIANGLES,mesh.opaque/4*6,gl.UNSIGNED_INT,0);
    else visibleRuns(mesh.ranges,projection,(first,count)=>gl.drawElements(gl.TRIANGLES,count/4*6,gl.UNSIGNED_INT,first*6));
    if(!mesh.positions)return;
    gl.bindBuffer(gl.ARRAY_BUFFER,mesh.positions);
    if(!mesh.pool){gl.enableVertexAttribArray(7);gl.vertexAttribDivisor(7,1)}
    for(const g of mesh.groups){
        const draw=(first,count)=>{
            if(g.model){gl.bindVertexArray(g.model.vao);g.model.positions=mesh.positions}
            gl.vertexAttribPointer(7,3,gl.FLOAT,false,0,g.firstByte+first*12);
            gl.drawElementsInstanced(gl.TRIANGLES,g.count/4*6,gl.UNSIGNED_INT,g.start*6,count);
        };
        if(projection)visibleRuns(g.runs,projection,draw);else draw(0,g.copies);
    }
    if(mesh.pool)gl.bindVertexArray(mesh.vao);
    else{gl.vertexAttribDivisor(7,0);gl.disableVertexAttribArray(7)}
    gl.vertexAttrib3f(7,0,0,0);
}
let moving=false, settleTimer;
let motionScale=1, samplingMotion=false, slowFrames=0, lastTileSelection=0;
function renderScale(){
    if(!moving){slowFrames=0;motionScale=1;return 1}
    if(!samplingMotion){
        samplingMotion=true;
        const start=performance.now();
        requestAnimationFrame(()=>{
            samplingMotion=false;
            if(!moving)return;
            slowFrames=performance.now()-start>32?slowFrames+1:0;
            if(slowFrames>=2){motionScale=Math.max(.45,motionScale*.7);slowFrames=0}
        });
    }
    return motionScale;
}
function releaseMesh(mesh){
    if(!mesh||mesh.parts)return;
    if(mesh.table)gl.deleteTexture(mesh.table);
    for(const rail of mesh.rails??[])gl.deleteBuffer(rail.buffer);
    if(mesh.rectVao){gl.deleteVertexArray(mesh.rectVao);gl.deleteBuffer(mesh.rectBuffer)}
    gl.deleteVertexArray(mesh.vao);gl.deleteBuffer(mesh.vbo);gl.deleteBuffer(mesh.ebo);
    if(mesh.pool)for(const {model,modelKey} of mesh.groups){
        if(--model.refs===0){
            gl.deleteVertexArray(model.vao);gl.deleteBuffer(model.vbo);
            mesh.pool.delete(modelKey);tileBytes-=model.bytes;
        }else if(model.positions===mesh.positions){
            // VAOs keep deleted buffers alive until their bindings change.
            gl.bindVertexArray(model.vao);gl.bindBuffer(gl.ARRAY_BUFFER,model.vbo);
            gl.vertexAttribPointer(7,3,gl.FLOAT,false,0,0);model.positions=null;
        }
    }
    if(mesh.positions)gl.deleteBuffer(mesh.positions);
    gl.bindVertexArray(null);
}
// HTMLPreview treats the entire query string as the source file URL.
function usesPreviewFragment(url){
    return url.hostname==='htmlpreview.github.io';
}
function mapParams(url=new URL(location.href)){
    return usesPreviewFragment(url)?new URLSearchParams(url.hash.slice(1)):url.searchParams;
}
function syncCameraUrl(){
    if(!active?.tiles || !target || !['http:', 'https:'].includes(location.protocol))return;
    const url=new URL(location.href);
    const params=mapParams(url);
    const camera={x:active.x+target[0],y:target[1],z:active.z+target[2],
        az:((az*180/Math.PI)%360+360)%360,pitch:pitch*180/Math.PI,span};
    for(const [key,value] of Object.entries(camera)){
        params.set(key,String(Number(value.toFixed(4))));
    }
    // Share the chosen setting, never the transient grid used during loading.
    const detail=el('detail').value;
    if(detail==='0')params.delete('detail');else params.set('detail',detail);
    for(const [key,value,defaultValue] of [['sunAz',el('sun-bearing').value,'225'],['sunAlt',el('sun-alt').value,'49'],['sunSync',canFollowSun&&el('sun-follow').checked?'1':'','']]){
        if(value===defaultValue)params.delete(key);else params.set(key,value);
    }
    if(usesPreviewFragment(url))url.hash=params.toString();
    if(url.href!==location.href)history.replaceState(history.state,'',url);
}
function settle(){
    syncCameraUrl();
    moving=false;
    loadScene(true).catch(fail);
    idleNeighbors();requestDraw();
}
let lastInteraction=-Infinity;
function interact(){
    lastInteraction=performance.now();
    cursorLabel='';
    moving=true;
    if(data.seedMode&&active)queueSeedChunks();
    else if(active?.tiles&&window.maimapDistrict)window.maimapDistrict.update();
    if(settleTimer)clearTimeout(settleTimer);
    settleTimer=pointers.size?0:setTimeout(settle,160);
    requestDraw();
}
// Rendered views are evicted by retained RGBA bytes, in least-recently-used order.
const pixelViews=[];
const cacheOverride=mapParams().get('pixelCacheMiB');
const autoPixelMiB=compactMobile?0:Number.isFinite(memoryHint)?(memoryHint<4?24:memoryHint<8?96:128):64;
const pixelBudget=(cacheOverride!==null&&/^\d+$/.test(cacheOverride)?clamp(Number(cacheOverride),0,256):autoPixelMiB)*1024*1024;
let pixelDisplay,pixelVao,pixelRect,terrainProgram,pixelHits=0,pixelCaptures=0;
function trimPixelViews(extra=0){
    let used=pixelViews.reduce((sum,v)=>sum+v.bytes,0);
    while(pixelViews.length&&used+extra>pixelBudget){
        const v=pixelViews.shift();used-=v.bytes;gl.deleteTexture(v.texture);
    }
}
function pixelViewKey(w,h,lit){
    if(!pixelBudget||!active?.tiles||generatedLayer||desiredStep()!==activeStep)return null;
    return [w,h,activeStep,az,pitch,lit?sunBearing:'off',lit?sunAltitude:0].join('|');
}
function lookupPixels(key,w,h){
    if(!key)return;
    const selection=loadingKey||loadedKey;
    let best=-1,bestRatio=Infinity,offset;
    for(let i=pixelViews.length-1;i>=0;i--){
        const v=pixelViews[i];
        if(v.scene!==active||v.key!==key)continue;
        const ratio=Math.abs(span-v.span)<1e-10?1:span/v.span;
        if(v.selection!==selection && !(moving&&v.revision===liveRevision))continue;
        if(ratio<1||ratio>=bestRatio||(!moving&&ratio!==1))continue;
        const [x,y,z]=target.map((n,j)=>n-v.target[j]);
        const a=Math.sin(az),b=Math.cos(az),s=Math.sin(pitch),c=Math.cos(pitch);
        const dx=(b*x-a*z)*h/v.span,dy=(-a*s*x+c*y-b*s*z)*h/v.span;
        if(Math.abs(dx)+w*ratio/2>v.w/2||Math.abs(dy)+h*ratio/2>v.h/2)continue;
        if(!moving&&(Math.abs(dx-Math.round(dx))>.001||Math.abs(dy-Math.round(dy))>.001))continue;
        best=i;bestRatio=ratio;offset=[dx,dy];
        if(ratio===1)break;
    }
    if(best>=0){
        const [v]=pixelViews.splice(best,1);pixelViews.push(v);pixelHits++;
        return [v,...offset];
    }
}
function displayPixels(v,dx,dy,w,h){
    if(!pixelDisplay){
        pixelDisplay=program(`#version 300 es
out vec2 uv;
void main(){uv=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(uv*2.-1.,0.,1.);}`,
            `#version 300 es
precision highp float;uniform sampler2D image;uniform vec4 rect;in vec2 uv;out vec4 color;
void main(){color=texture(image,rect.xy+uv*rect.zw);}`);
        pixelVao=gl.createVertexArray();pixelRect=gl.getUniformLocation(pixelDisplay,'rect');
    }
    gl.bindFramebuffer(gl.FRAMEBUFFER,null);gl.viewport(0,0,w,h);
    gl.useProgram(pixelDisplay);gl.bindVertexArray(pixelVao);
    gl.disable(gl.BLEND);gl.disable(gl.DEPTH_TEST);
    gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,v.texture);
    const sw=w*span/v.span,sh=h*span/v.span;
    gl.uniform4f(pixelRect,(v.w/2+dx-sw/2)/v.w,(v.h/2+dy-sh/2)/v.h,sw/v.w,sh/v.h);
    gl.drawArrays(gl.TRIANGLES,0,3);
    gl.bindTexture(gl.TEXTURE_2D,null);gl.bindVertexArray(null);gl.useProgram(terrainProgram);
}
let pixelSamples,pixelLimit,visiblePixelHeight;
function beginPixelCapture(key,w,h){
    if(!key||coverageStep||moving||pointers.size||loadingKey||!wantedTiles.length||mesh.parts.length!==wantedTiles.length)return null;
    if(pixelSamples===undefined){
        pixelSamples=gl.getParameter(gl.SAMPLES);
        pixelLimit=gl.getParameter(gl.MAX_RENDERBUFFER_SIZE);
    }
    let pad=Math.min(384,Math.ceil(Math.max(w,h)*.18),Math.floor(pixelMargin()*h/span));
    // Resizing the visible canvas twice for overscan can block the input
    // thread behind outstanding GPU work. Cache the viewport alone if the
    // padded offscreen attachments would exceed their budget.
    const pixels=(w+2*pad)*(h+2*pad);
    if(pixels*4>pixelBudget||Math.max(w,h)+2*pad>pixelLimit||
       pixels*8*Math.max(1,pixelSamples)>Math.min(48*1024*1024,pixelBudget*1.5))pad=0;
    const W=w+2*pad,H=h+2*pad,bytes=W*H*4;
    if(bytes>pixelBudget)return null;
    trimPixelViews(bytes);
    const v={w:W,h:H,pad,bytes,scene:active,span,revision:liveRevision,selection:loadedKey,target:target.slice(),key,texture:gl.createTexture()};
    gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,v.texture);
    gl.texStorage2D(gl.TEXTURE_2D,1,gl.RGBA8,W,H);
    gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.LINEAR);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MAG_FILTER,gl.LINEAR);
    gl.bindTexture(gl.TEXTURE_2D,null);
    if(!pad)return v;
    v.frame=gl.createFramebuffer();gl.bindFramebuffer(gl.FRAMEBUFFER,v.frame);
    v.buffers=[];
    for(const [at,format] of [[gl.COLOR_ATTACHMENT0,gl.RGBA8],[gl.DEPTH_ATTACHMENT,gl.DEPTH_COMPONENT24]]){
        const buffer=gl.createRenderbuffer();v.buffers.push(buffer);gl.bindRenderbuffer(gl.RENDERBUFFER,buffer);
        gl.renderbufferStorageMultisample(gl.RENDERBUFFER,pixelSamples,format,W,H);
        gl.framebufferRenderbuffer(gl.FRAMEBUFFER,at,gl.RENDERBUFFER,buffer);
    }
    gl.bindRenderbuffer(gl.RENDERBUFFER,null);
    if(gl.checkFramebufferStatus(gl.FRAMEBUFFER)!==gl.FRAMEBUFFER_COMPLETE){
        gl.bindFramebuffer(gl.FRAMEBUFFER,null);gl.deleteFramebuffer(v.frame);
        v.buffers.forEach(b=>gl.deleteRenderbuffer(b));gl.deleteTexture(v.texture);return null;
    }
    return v;
}
function finishPixelCapture(v,w,h){
    if(v.frame){
        const dest=gl.createFramebuffer();gl.bindFramebuffer(gl.DRAW_FRAMEBUFFER,dest);
        gl.framebufferTexture2D(gl.DRAW_FRAMEBUFFER,gl.COLOR_ATTACHMENT0,gl.TEXTURE_2D,v.texture,0);
        gl.blitFramebuffer(0,0,v.w,v.h,0,0,v.w,v.h,gl.COLOR_BUFFER_BIT,gl.NEAREST);
        gl.bindFramebuffer(gl.FRAMEBUFFER,null);
        gl.deleteFramebuffer(dest);gl.deleteFramebuffer(v.frame);v.buffers.forEach(b=>gl.deleteRenderbuffer(b));
        delete v.frame;delete v.buffers;
        displayPixels(v,0,0,w,h);
    }else{
        gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D,v.texture);
        gl.copyTexSubImage2D(gl.TEXTURE_2D,0,0,0,0,0,v.w,v.h);gl.bindTexture(gl.TEXTURE_2D,null);
    }
    pixelViews.push(v);pixelCaptures++;trimPixelViews();
}
function pointNorth(projection,width,height){
    // Project Minecraft north (-Z) to screen pixels. The original arrow
    // already points 45 degrees clockwise from the top of the artwork.
    return Math.atan2(-projection[8]*width,-projection[9]*height)-Math.PI/4;
}
function draw(){
    pending=false;
    // Keep the compositor's last complete frame until all visible tiles are ready.
    if(stagingCapture)return;
    if(moving && active?.tiles && mesh?.parts && performance.now()-lastTileSelection>90){
        lastTileSelection=performance.now();
        loadDistrictView(active).catch(fail);
    }
    const frameMesh=mesh;
    if(!frameMesh||!atlas)return;
    gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D_ARRAY,atlas);gl.uniform1f(uniforms.atlasGrid,atlasGrids.get(atlas));
    if(!frameMesh.parts)gl.bindVertexArray(frameMesh.vao);
    const fullShadows=shadows && sunVisible;
    const dpr=Math.min(compactMobile?1:1.5,devicePixelRatio),cw=canvas.clientWidth,ch=canvas.clientHeight;
    const W=Math.round(cw*dpr),H=Math.round(ch*dpr),key=pixelViewKey(W,H,fullShadows);
    const hit=lookupPixels(key,W,H);
    const scale=hit?1:renderScale(),width=Math.round(cw*dpr*scale),height=Math.round(ch*dpr*scale);
    if(canvas.width!==width||canvas.height!==height){canvas.width=width;canvas.height=height}
    visiblePixelHeight=height;
    const sy=span/2,sx=sy*width/height,reach=Math.max(600,active.size*1.5,data.publicVanilla?span*8:0);
    const screenProjection=matrix(az,pitch,target,sx,sy,reach);
    if(brandIcon){
        const rotation='rotate('+pointNorth(screenProjection,width,height)+'rad)';
        if(brandIcon.style.transform!==rotation)brandIcon.style.transform=rotation;
    }
    positionPlayers(screenProjection);
    positionPlaces(screenProjection);
    if(!loadingKey&&!cursorLabel)queueCursor();
    if(hit){displayPixels(...hit,width,height);updateCameraLabels();return}

    gl.enable(gl.DEPTH_TEST);gl.depthMask(true);gl.disable(gl.BLEND);
    gl.activeTexture(gl.TEXTURE1);
    if(fullShadows&&frameMesh.sunDirty&&(!frameMesh.parts||(!moving&&!loadingKey))){
        const fit=frameMesh.sunCenter?{center:frameMesh.sunCenter,radius:frameMesh.sunRadius}:
            frameMesh.parts?fitShadow(frameMesh.parts,screenProjection,sx,sy):null;
        const radius=fit?.radius??active.size;
        const nextSun=matrix(radians(180-sunBearing),radians(Math.max(1,sunAltitude)),
            fit?.center??[active.size/2,active.height,active.size/2],radius,radius,fit?radius*2:300);
        shadowIndex=1-shadowIndex;
        const slot=shadowSlots[shadowIndex];
        gl.activeTexture(gl.TEXTURE2);gl.bindTexture(gl.TEXTURE_2D,null);
        gl.activeTexture(gl.TEXTURE1);gl.bindTexture(gl.TEXTURE_2D,null);gl.bindFramebuffer(gl.FRAMEBUFFER,slot.buffer);
        gl.viewport(0,0,shadowSize,shadowSize);gl.clear(gl.DEPTH_BUFFER_BIT);gl.uniform1i(uniforms.shadowPass,1);
        gl.uniformMatrix4fv(uniforms.camera,false,nextSun);
        gl.enable(gl.POLYGON_OFFSET_FILL);gl.polygonOffset(2.5,4);
        drawSolid(frameMesh,nextSun);
        gl.disable(gl.POLYGON_OFFSET_FILL);
        slot.matrix=nextSun;slot.scene=active;
        shadowBlendStart=performance.now();
        frameMesh.sunDirty=false;
    }
    gl.bindFramebuffer(gl.FRAMEBUFFER,null);
    const current=shadowSlots[shadowIndex],previous=shadowSlots[1-shadowIndex];
    const blend=previous.scene===active?Math.min(1,(performance.now()-shadowBlendStart)/140):1;
    gl.activeTexture(gl.TEXTURE2);gl.bindTexture(gl.TEXTURE_2D,previous.texture);
    gl.activeTexture(gl.TEXTURE1);gl.bindTexture(gl.TEXTURE_2D,current.texture);
    gl.uniformMatrix4fv(uniforms.sun,false,current.matrix??screenProjection);
    gl.uniformMatrix4fv(uniforms.oldSun,false,previous.matrix??screenProjection);
    gl.uniform1f(uniforms.shadowMix,blend);
    // Attenuate grazing direct light at sunrise and sunset. Manual angles
    // remain deterministic for still images.
    gl.uniform1f(uniforms.shadowStrength,serverClock&&el('sun-follow').checked?clamp(sunAltitude/15,0,1):1);
    if(fullShadows && blend<1)requestDraw();
    const capture=(!fullShadows||(!frameMesh.sunDirty&&blend>=1))?beginPixelCapture(width===W&&height===H?key:null,width,height):null;
    gl.viewport(0,0,capture?.w??width,capture?.h??height);gl.clearColor(0,0,0,0);gl.clear(gl.COLOR_BUFFER_BIT|gl.DEPTH_BUFFER_BIT);
    gl.uniform1i(uniforms.shadowPass,0);gl.uniform1i(uniforms.shadows,fullShadows && current.scene===active);
    const projection=capture?.pad?matrix(az,pitch,target,sx*capture.w/width,sy*capture.h/height,reach):screenProjection;
    // On a downward orthographic ray, higher Y is always closer. Use height
    // for depth to preserve thin overlays regardless of the district width.
    // Keep the ordinary projection for culling, picking and shadow rendering.
    const camera=new Float32Array(projection);
    const bottom=Math.min(-128,(active.minY??active.ymin??0)-32);
    const top=Math.max(384,(active.maxY??active.ymax??320)+32);
    camera[2]=camera[10]=0;camera[6]=-2/(top-bottom);camera[14]=(top+bottom)/(top-bottom);
    gl.uniformMatrix4fv(uniforms.camera,false,camera);drawSolid(frameMesh,projection);
    if(generatedLayer){
        gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D_ARRAY,generatedLayer.atlas);gl.uniform1f(uniforms.atlasGrid,atlasGrids.get(generatedLayer.atlas));
        if(!generatedLayer.mesh.parts)gl.bindVertexArray(generatedLayer.mesh.vao);
        drawSolid(generatedLayer.mesh,projection);drawTranslucent(generatedLayer.mesh,projection);
        gl.disable(gl.BLEND);
        gl.bindTexture(gl.TEXTURE_2D_ARRAY,atlas);gl.uniform1f(uniforms.atlasGrid,atlasGrids.get(atlas));if(!frameMesh.parts)gl.bindVertexArray(frameMesh.vao);
    }
    drawTranslucent(frameMesh,projection);
    if(capture)finishPixelCapture(capture,width,height);
    updateCameraLabels();
}
function updateCameraLabels(){
    if(!moving&&placesPanel.open&&nearestFirst&&
        (sortX!==active.x+target[0]||sortZ!==active.z+target[2]))showResults();
    showCoords();
    const heading=((Math.round(az*180/Math.PI)%360)+360)%360;
    const compass=el('compass'),label='View from '+['S','SE','E','NE','N','NW','W','SW'][Math.round(heading/45)%8]+' · '+Math.round(pitch*180/Math.PI)+'° · '+(activeStep===-1?'Full structural detail':activeStep===1?(active.tiles?'Full detail nearby':'Full detail'):activeStep+'-block grid');
    if(compass.textContent!==label)compass.textContent=label;
}
// Preserve stable back-to-front order, including ties across signed zero.
// The Float32 depth scratch is disposable after this sort.
function sortDepths(order,depths){
    const n=order.length;
    if(n<256){order.sort((a,b)=>depths[a]-depths[b]);return}
    const keys=new Uint32Array(depths.buffer,depths.byteOffset,n);
    let src=order,dst=new Uint32Array(n);
    const counts=new Uint32Array(256);
    for(let i=0;i<n;i++){
        const u=keys[i];
        keys[i]=u>0x80000000?~u:u|0x80000000;
    }
    for(let shift=0;shift<32;shift+=8){
        counts.fill(0);
        for(let i=0;i<n;i++)counts[(keys[i]>>>shift)&255]++;
        if(counts[(keys[0]>>>shift)&255]===n)continue;
        for(let i=0,sum=0;i<256;i++){
            const count=counts[i];counts[i]=sum;sum+=count;
        }
        for(let i=0;i<n;i++){
            const index=src[i];
            dst[counts[(keys[index]>>>shift)&255]++]=index;
        }
        const swap=src;src=dst;dst=swap;
    }
    if(src!==order)order.set(src);
}
function drawTranslucent(frameMesh,projection,picking=false){
    if(frameMesh.parts){
        const parts=frameMesh.parts.filter(p=>p.centers.length&&inView(p.bounds,projection));
        const depth=p=>p.bounds.center[0]*Math.sin(az)*Math.cos(pitch)+p.bounds.center[1]*Math.sin(pitch)+p.bounds.center[2]*Math.cos(az)*Math.cos(pitch);
        for(const part of parts.sort((a,b)=>depth(a)-depth(b))){
            gl.bindVertexArray(part.vao);drawTranslucent(part,null,picking);
        }
        return;
    }
    if(frameMesh.table){if(frameMesh.blended.length)drawOverview(frameMesh,true,picking);return}
    if(frameMesh.centers.length){
        const sortAz=az;
        const sortPitch=pitch;
        if(frameMesh.sortAz===undefined||(!moving&&(frameMesh.sortAz!==sortAz||frameMesh.sortPitch!==sortPitch))){
            const dir=[Math.sin(sortAz)*Math.cos(sortPitch),Math.sin(sortPitch),Math.cos(sortAz)*Math.cos(sortPitch)];
            const points=frameMesh.centers,n=points.length/3,depths=new Float32Array(n),order=new Uint32Array(n);
            for(let i=0;i<n;i++){order[i]=i;depths[i]=dir[0]*points[i*3]+dir[1]*points[i*3+1]+dir[2]*points[i*3+2]}
            sortDepths(order,depths);
            const indices=new Uint32Array(order.length*6);
            const corners=[0,1,2,0,2,3];
            for(let k=0;k<n;k++){
                const start=frameMesh.transparentStart+order[k]*4;
                for(let j=0;j<6;j++)indices[k*6+j]=start+corners[j];
            }
            gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,frameMesh.ebo);gl.bufferData(gl.ELEMENT_ARRAY_BUFFER,indices,gl.DYNAMIC_DRAW);
            frameMesh.sortAz=sortAz;frameMesh.sortPitch=sortPitch;
        }
        gl.enable(gl.BLEND);gl.blendFuncSeparate(gl.SRC_ALPHA,gl.ONE_MINUS_SRC_ALPHA,gl.ONE,gl.ONE_MINUS_SRC_ALPHA);gl.depthMask(picking);
        gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,frameMesh.ebo);
        gl.drawElements(gl.TRIANGLES,frameMesh.centers.length*2,gl.UNSIGNED_INT,0);gl.depthMask(true);
    }
}
function reset(fit=false){
    if(data.seedMode&&active){resetSeedCamera();return}
    if(!active)return;
    az=radians(45);pitch=radians(30);const height=active.ymax-active.ymin;
    const screenHeight=Math.sin(pitch)*Math.SQRT2*active.size+Math.cos(pitch)*height;
    span=1.12*Math.max(screenHeight,Math.SQRT2*active.size*canvas.clientHeight/canvas.clientWidth);
    if(active.tiles&&!fit)span=active.focusSpan*Math.max(1,.8*canvas.clientHeight/canvas.clientWidth);
    const home=fit?null:active.home;
    target=[home?home[0]-active.x:active.size/2,active.tiles?active.height:(active.ymax+active.ymin)/2,
        home?home[1]-active.z:active.size/2];
    requestDraw();

}
let activeStep=0,coverageStep=0;
function desiredStep(){
    return active?.tiles&&!Number(el('detail').value)&&coverageStep?coverageStep:targetStep();
}
// Projected ground area limits geometry at low pitch and on ultrawide monitors.
function groundArea(){
    return span*span*canvas.clientWidth/canvas.clientHeight/Math.sin(pitch);
}
function targetStep(){
    if(!active.tiles&&active.levels&&!Object.keys(active.levels).length)return 1;
    const manual=Number(el('detail').value);
    const pixels=canvas.clientHeight/span;
    if(manual)return manual===1&&active.tiles&&pixels<2?-1:manual;
    // Keep the projected cell size similar as the footprint grows. Bound
    // geometry on ultrawide displays and at grazing camera angles as well.
    if(active.wide){
        const area=groundArea();
        const spacing=compactMobile?Math.max(3/pixels,Math.sqrt(area/45000)):
            Math.max(1.4/pixels,Math.sqrt(area/540000));
        for(const step of [256,128,64,32,16])if(spacing>=step/2&&active.wide[step])return step;
        // Bridge the 16-block overview and detailed terrain without a jump to millions of cells.
        if(!compactMobile&&area>26000000&&levelFiles(active)[8])return 8;
    }
    if(levelFiles(active)[16] && pixels<.1)return 16;
    if(active.tiles){
        // Limit the visible footprint on ultrawide and shallow camera views.
        // Keep individual blocks where they still occupy multiple screen pixels.
        const width=span*canvas.clientWidth/Math.max(1,canvas.clientHeight);
        const depth=span/Math.max(.1,Math.sin(pitch));
        if(compactMobile){
            if(pixels>=3&&width*depth<=3*128*128)return 1;
            return pixels>=2&&width*depth<=8*128*128?2:pixels>=.65?4:pixels>=.25?8:16;
        }
        // Keep full models through the 395-block zoom stop at the standard
        // isometric pitch, including widescreen displays. Bound shallow angles.
        if(pixels>=1.75 && width*depth<=48*128*128)return 1;
        return pixels>=.73&&width*depth<=9400000?2:pixels>=.28?4:8;
    }
    return Math.max(manual,pixels>=2?1:pixels>=.35?2:pixels>=.18?4:8);
}
function stitch(rows,step,tops,facades,originX,originZ,palette,tile,spans){
    for(const [x,y,z,,w,h,mat,aux] of rows.slice()){
        for(const f of [0,1,4,5]){
            const edge=f===0?x+w===originX+tile.width:f===1?x===originX:
                f===4?z+h===originZ+tile.depth:z===originZ;
            const X=f===0?x+w:f===1?x-(edge?1:step):x;
            const Z=f===4?z+h:f===5?z-(edge?1:step):z;
            const len=f<2?h:w,key=X*4096+Z,delta=f<2?1:4096;
            for(let startAt=0,endAt;startAt<len;startAt=endAt){
                const other=tops.get(key+startAt*delta);
                endAt=edge?startAt+1:len;
                while(endAt<len&&tops.get(key+endAt*delta)===other)endAt++;
                if(!other||other[1]>=y)continue;
                let low=other[1]+1;
                const emit=(from,to,m,a)=>rows.push([x+(f===0?w-1:f>=4?startAt:0),from,
                    z+(f===4?h-1:f<2?startAt:0),f,endAt-startAt,to-from+1,m,a]);
                const openings=spans?.get(x*4096+z);
                const push=(from,to,m,a)=>{
                    if(openings)for(const gap of openings){
                        if(gap[8]>y||to<=gap[1]||from>=gap[8])continue;
                        if(from<=gap[1])emit(from,gap[1],m,a);
                        from=gap[8];
                    }
                    if(from<=to)emit(from,to,m,a);
                };
                const bands=facades?.get(((x-originX)*256+z-originZ)*8+f);
                if(bands)for(const [start,end,local,mask] of bands){
                    if(end<low||start>y)continue;
                    if(start>low)push(low,start-1,mat,aux);
                    push(Math.max(start,low),Math.min(end,y),palette[local],mask);
                    low=end+1;
                }
                if(low<=y)push(low,y,mat,aux);
            }
        }
    }
}
// Each worker builds one tile at a time. Only transferable vertex buffers cross into WebGL.
// A wide view uses the same quads as close zoom. A placement identifies a block
// position and a range of vertices in a tile-local table shared by its copies.
function packOverview(rows,catalog){
    const definitions=new Map(),batches=new Map(),motion=new Map(),blended=[],centers=[];
    let vertices=new Float32Array(4096),used=0;
    const cache=catalog.templateCache??=new Map();
    for(const [x,y,z,f,w,h,mat,aux] of rows){
        const key=[f,w,h,mat,aux].join(',');
        let template=definitions.get(key);
        if(!template){
            let model=cache.get(key);
            if(!model){
                model=packMesh([[0,0,0,f,w,h,mat,aux]],false,catalog,true);
                cache.set(key,model);
                catalog.templateBytes=(catalog.templateBytes??0)+model.all.byteLength+model.centers.byteLength+256;
                while(catalog.templateBytes>6*1024*1024){
                    const oldest=cache.keys().next().value,entry=cache.get(oldest);
                    catalog.templateBytes-=entry.all.byteLength+entry.centers.byteLength+256;cache.delete(oldest);
                }
            }
            const first=used/64,solid=model.transparentStart/4;
            const end=used+model.all.length/13*16;
            if(end>vertices.length){
                const next=new Float32Array(Math.max(vertices.length*2,end));next.set(vertices);vertices=next;
            }
            for(let i=0;i<model.all.length;i+=13){
                for(let j=0;j<13;j++)vertices[used+j]=model.all[i+j];
                used+=16;
            }
            let motionFirst=first,motionCount=solid;
            // Represent a subpixel model by a sample of its largest face during a
            // gesture. Multi-block models retain their complete geometry.
            if(f===6 && solid>3){
                const best=[-1,-1,-1],area=[0,0,0],v=model.all;
                let small=true;
                for(let q=0;q<solid;q++){
                    const i=q*52;
                    for(let c=0;c<4;c++)for(let k=0;k<3;k++)if(v[i+c*13+k]<-.5||v[i+c*13+k]>1.5)small=false;
                    const a=[v[i+13]-v[i],v[i+14]-v[i+1],v[i+15]-v[i+2]];
                    const b=[v[i+39]-v[i],v[i+40]-v[i+1],v[i+41]-v[i+2]];
                    for(let k=0;k<3;k++){
                        const u=(k+1)%3,w=(k+2)%3,weight=Math.abs(a[u]*b[w]-a[w]*b[u]);
                        if(weight>area[k]){area[k]=weight;best[k]=q}
                    }
                }
                if(small){
                    const direction=area.indexOf(Math.max(...area));
                    if(best[direction]>=0){motionFirst=first+best[direction];motionCount=-1}

                }
            }
            template={first,solid,motionFirst,motionCount,centers:model.centers};
            definitions.set(key,template);
        }
        if(template.solid){
            if(!batches.has(template.solid))batches.set(template.solid,[]);
            batches.get(template.solid).push(x,y,z,template.first);
        }
        if(template.motionCount){
            if(!motion.has(template.motionCount))motion.set(template.motionCount,[]);
            motion.get(template.motionCount).push(x,y,z,template.motionFirst);
        }
        for(let i=0;i<template.centers.length;i+=3){
            const c=template.centers;
            blended.push(x,y,z,template.first+template.solid+i/3);centers.push(x+c[i],y+c[i+1],z+c[i+2]);
        }
    }
    const Index=rows.some(([x,y,z])=>y<0||y>65535||x<0||z<0||x>65535||z>65535)?Float32Array:used/64<=65536?Uint16Array:Uint32Array;
    const groups=[],motionGroups=[],placements=new Index([...batches.values(),...motion.values()].reduce((n,a)=>n+a.length,0));
    let offset=0;
    for(const [quads,instances] of batches){
        groups.push({quads,offset,count:instances.length/4});placements.set(instances,offset);offset+=instances.length;
    }
    for(const [quads,instances] of motion){
        motionGroups.push({quads,offset,count:instances.length/4});placements.set(instances,offset);offset+=instances.length;
    }
    const width=Math.min(512,Math.max(16,used/4)),height=Math.max(1,Math.ceil(used/(width*4)));
    const table=new Float32Array(width*height*4);table.set(vertices.subarray(0,used));
    return {table,width,height,halfTable:catalog.images.length<=2048,placements,groups,motionGroups,blended:new Index(blended),points:new Float32Array(centers)};
}

function uploadOverview(pack){
    const table=gl.createTexture();gl.activeTexture(gl.TEXTURE3);gl.bindTexture(gl.TEXTURE_2D,table);
    gl.texImage2D(gl.TEXTURE_2D,0,pack.halfTable?gl.RGBA16F:gl.RGBA32F,pack.width,pack.height,0,gl.RGBA,gl.FLOAT,pack.table);
    gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MIN_FILTER,gl.NEAREST);gl.texParameteri(gl.TEXTURE_2D,gl.TEXTURE_MAG_FILTER,gl.NEAREST);
    const vao=gl.createVertexArray();gl.bindVertexArray(vao);
    gl.enableVertexAttribArray(8);gl.vertexAttribDivisor(8,1);
    reserveQuadElements(Math.max(1,...pack.groups.map(g=>g.quads)));
    const vbo=gl.createBuffer(),ebo=gl.createBuffer();
    gl.bindBuffer(gl.ARRAY_BUFFER,vbo);gl.bufferData(gl.ARRAY_BUFFER,pack.placements,gl.STATIC_DRAW);
    return {table,vao,vbo,ebo,fieldSize:pack.placements.BYTES_PER_ELEMENT,type:pack.placements instanceof Float32Array?gl.FLOAT:pack.placements.BYTES_PER_ELEMENT===2?gl.UNSIGNED_SHORT:gl.UNSIGNED_INT,batches:pack.groups,motionBatches:pack.motionGroups,blended:pack.blended,centers:pack.points,groups:[]};
}
function drawOverview(part,transparent,picking=false){
    gl.bindVertexArray(part.vao);gl.uniform1i(uniforms.useTemplates,1);
    gl.activeTexture(gl.TEXTURE3);gl.bindTexture(gl.TEXTURE_2D,part.table);
    gl.bindBuffer(gl.ELEMENT_ARRAY_BUFFER,quadElements);
    if(transparent){
        gl.bindBuffer(gl.ARRAY_BUFFER,part.ebo);
        if(part.sortAz===undefined||(!moving&&(part.sortAz!==az||part.sortPitch!==pitch))){
            const dir=[Math.sin(az)*Math.cos(pitch),Math.sin(pitch),Math.cos(az)*Math.cos(pitch)];
            const n=part.centers.length/3,order=new Uint32Array(n),depths=new Float32Array(n);
            for(let i=0;i<n;i++){
                order[i]=i;depths[i]=part.centers[3*i]*dir[0]+part.centers[3*i+1]*dir[1]+part.centers[3*i+2]*dir[2];
            }
            sortDepths(order,depths);
            const sorted=new part.blended.constructor(n*4);
            order.forEach((idx,i)=>{for(let j=0;j<4;j++)sorted[4*i+j]=part.blended[4*idx+j]});
            gl.bufferData(gl.ARRAY_BUFFER,sorted,gl.DYNAMIC_DRAW);part.sortAz=az;part.sortPitch=pitch;
        }
        gl.vertexAttribPointer(8,4,part.type,false,0,0);
        gl.enable(gl.BLEND);gl.blendFuncSeparate(gl.SRC_ALPHA,gl.ONE_MINUS_SRC_ALPHA,gl.ONE,gl.ONE_MINUS_SRC_ALPHA);
        gl.depthMask(picking);gl.drawElementsInstanced(gl.TRIANGLES,6,gl.UNSIGNED_INT,0,part.blended.length/4);gl.depthMask(true);
    }else{
        gl.bindBuffer(gl.ARRAY_BUFFER,part.vbo);
        for(const group of (moving?part.motionBatches:part.batches)){
            gl.vertexAttribPointer(8,4,part.type,false,0,group.offset*part.fieldSize);
            if(group.quads<0){
                gl.uniform1f(uniforms.pointPixels,visiblePixelHeight/span);
                gl.drawArraysInstanced(gl.POINTS,0,1,group.count);gl.uniform1f(uniforms.pointPixels,0);
            }else gl.drawElementsInstanced(gl.TRIANGLES,group.quads*6,gl.UNSIGNED_INT,0,group.count);
        }
    }
    gl.uniform1i(uniforms.useTemplates,0);gl.activeTexture(gl.TEXTURE0);
}

// A merged face may span many edited blocks. Split just the affected
// rectangles, keeping the original coordinates, material and orientation.
function previewRows(rows,edits,dx,dz){
    const cells=new Set(),planes=[new Set(),new Set(),new Set()];
    const key=(x,y,z)=>x+128*z+16384*y;
    // A neighbor's visibility may change, but its saved Forge capture
    // outranks the generic material available to the preview writer.
    const neighbor=new Map();
    for(const [x,y,z,m,flags] of edits){
        if(flags&128)neighbor.set(key(x,y,z),m);
        cells.add(key(x,y,z));planes[0].add(x);planes[1].add(y);planes[2].add(z);
    }
    if(neighbor.size)for(const r of rows)if(r[3]===6){
        const k=key(r[0]-dx,r[1],r[2]-dz);
        if(neighbor.has(k)&&neighbor.get(k)!==r[6])cells.delete(k);
    }
    const out=[];
    for(const r of rows){
        const x=r[0]-dx,y=r[1],z=r[2]-dz,f=r[3];
        if(f===6||r[4]===1&&r[5]===1){
            if(!cells.has(key(x,y,z)))out.push(r);
            continue;
        }
        const normal=f>>1,u=f<2?2:0,v=normal===1?2:1;
        if(!planes[normal].has(normal===0?x:normal===1?y:z)){out.push(r);continue}
        const base=key(x,y,z),du=u===2?128:1,dv=v===1?16384:128;
        let start=0;
        function emit(i,j,w,h){
            if(!w||!h)return;
            const part=r.slice();
            part[u]+=i;part[v]+=j;part[4]=w;part[5]=h;
            out.push(part);
        }
        for(let j=0;j<r[5];j++){
            let from=0;
            for(let i=0;i<r[4];i++){
                if(!cells.has(base+i*du+j*dv))continue;
                if(!from)emit(0,start,r[4],j-start);
                emit(from,j,i-from,1);from=i+1;
            }
            if(from){emit(from,j,r[4]-from,1);start=j+1}
        }
        if(!start)out.push(r);else emit(0,start,r[4],r[5]-start);
    }
    for(const [x,y,z,m,faces,aux] of edits)if(cells.has(key(x,y,z)))for(let f=0;f<=6;f++)
        if(faces&(1<<f))out.push([dx+x,y,dz+z,f,1,1,m,aux]);
    return out;
}
function districtWorker(){
    let catalog;
    const pages=new Map();
    let pageBytes=0;
    const surfaces=new Map();
    const summaries=new Map();
    async function gridMaterial(id){
        const page=Math.floor(id/catalog.files.pageSize);
        const name=catalog.files.pages[page];
        if(!name.includes('batch/mesh1/'))return;
        let ready=summaries.get(page);
        if(!ready){
            ready=catalogBuffer(name.replace('batch/mesh1/','batch/grid1/')).then(buffer=>{
                const size=new DataView(buffer).getUint32(0,true);
                return JSON.parse(decoder.decode(new Uint8Array(buffer,4,size)));
            }).catch(()=>[]);
            if(summaries.size>=64)summaries.delete(summaries.keys().next().value);
            summaries.set(page,ready);
        }
        return (await ready)[id%catalog.files.pageSize];
    }
    // A grid face only uses the texture, tint, alpha, CTM and liquid fields.
    // Preserve actual model placements in the regular, full catalog.
    async function gridCatalog(rows){
        const ids=new Map();
        for(const row of rows)if(!ids.has(row[6])||row[3]===6)ids.set(row[6],row);
        const needed=[],materials=Object.create(null),refs=new Set();
        for(const [id,r] of ids){
            if(r[3]===6||!surfaces.has(id))needed.push(r);
            else materials[id]=surfaces.get(id);
        }
        if(catalog.files.grid&&needed.length){
            await Promise.all(needed.map(async r=>{
                if(r[3]!==6)materials[r[6]]=await gridMaterial(r[6]);
            }));
            for(let i=needed.length-1;i>=0;i--){
                const id=needed[i][6],m=materials[id];
                if(!m)continue;
                if(surfaces.size>=4096)surfaces.delete(surfaces.keys().next().value);
                surfaces.set(id,m);needed[i]=needed[needed.length-1];needed.pop();
            }
        }
        if(needed.length)await loadMaterials(needed);
        for(const r of needed){
            const id=r[6],m=catalog.materials[id];
            if(r[3]!==6&&m.kind==='captured'&&!m.overviewFaces){
                const f=m.faces.findIndex(tex=>tex<0);
                if(f>=0)appearance(m,f,0,catalog);
            }
            if(r[3]===6||(m.kind==='captured'&&!m.overviewFaces)){
                materials[id]=m;
                if(m.geometryRef!==undefined)refs.add(m.geometryRef);
                continue;
            }
            const {name,kind,meta,faces,faceTints,biomeColors,textureVariants,overviewFaces,ctm,lightmap}=m;
            const item=materials[id]={name,kind,meta,faces,faceTints,biomeColors,textureVariants,overviewFaces,ctm,lightmap};
            if(!lightmap&&!textureVariants&&!biomeColors){
                if(surfaces.size>=2048)surfaces.delete(surfaces.keys().next().value);
                surfaces.set(id,item);
            }
        }
        // A full placement can use a grid material as its geometry source.
        for(const ref of refs)materials[ref]=catalog.materials[ref];
        return {materials,images:catalog.images};
    }
    const hot=new Map(),decoder=new TextDecoder();
    let hotBytes=0;
    // Decode only the material IDs referenced by this tile. The palette keeps
    // exact coordinates and lighting values in a shared Float64Array.
    function modelPage(buffer){
        const view=new DataView(buffer),length=view.getUint32(0,true);
        if(length!==0xb14d4d01){
            const list=JSON.parse(decoder.decode(new Uint8Array(buffer,4,length)));
            return i=>[list[i],4+length,Math.ceil(length/list.length)];
        }
        const count=view.getUint32(4,true),dictionary=view.getUint32(8,true);
        const shapes=view.getUint32(12,true),lighting=view.getUint32(16,true);
        const offsets=new Uint32Array(buffer,20,count);
        const values=new Float64Array(buffer,dictionary,(shapes-dictionary)/8);
        return i=>{
            const a=i?offsets[i-1]:0,b=offsets[i];
            if(b===undefined)throw Error('Missing material');
            const m=JSON.parse(decoder.decode(new Uint8Array(buffer,20+4*count+a,b-a)));
            let bytes=b-a;
            if(m.meshRanges){
                m.variants={};
                for(const [key,[offset,n]] of Object.entries(m.meshRanges)){
                    const faces=m.variants[key]=[],q=new Uint16Array(buffer,shapes+m.meshOffset+offset,n*42);
                    bytes+=n*256;
                    const rgb=p=>[values[q[p]],values[q[p+1]],values[q[p+2]]];
                    for(let j=0;j<q.length;j+=42){
                        const flags=q[j],uv=[],points=[],lit=flags&32?[]:null;
                        for(let k=0;k<4;k++){
                            points.push(rgb(j+2+k*3));
                            const u=j+14+k*2;
                            uv.push([values[q[u]],values[q[u+1]]]);
                            if(lit){
                                const c=j+25+k*4,col=rgb(c);
                                if(q[j+41]&(1<<k))col.push(values[q[c+3]]);
                                lit.push(col);
                            }
                        }
                        faces.push([flags&7,q[j+1]-1,points,uv,!!(flags&8),flags&16?rgb(j+22):null,lit]);
                    }
                }
            }
            return [m,lighting,bytes];
        };
    }
    let requestParts;
    async function loadMaterials(rows){
        if(!catalog.files)return;

        const size=catalog.files.pageSize,active=new Set();
        let need=new Set(rows.map(r=>r[6]));
        while(need.size){
            const byPage=new Map(),more=new Set();
            function bind(id,m){
                catalog.materials[id]=m;
                active.add(id);
                if(m.geometryRef!==undefined&&!active.has(m.geometryRef))more.add(m.geometryRef);
            }
            for(const id of need){
                if(active.has(id))continue;
                const entry=hot.get(id);
                if(entry){hot.delete(id);hot.set(id,entry);bind(id,entry.m);continue}
                const page=Math.floor(id/size);
                if(!byPage.has(page))byPage.set(page,[]);
                byPage.get(page).push(id);
            }
            const groups=new Map(),list=[];
            for(const [page,ids] of byPage){
                const hash=requestParts&&/models-([a-f0-9]{64})[.]bin[.]gz$/.exec(originalMember(catalog.files.pages[page]))?.[1];
                if(!hash||pages.has(page)){list.push([page,ids]);continue}
                for(const id of ids){
                    const part=Math.floor(id%size/16);
                    const key=hash+part.toString(16).padStart(2,'0');
                    if(!groups.has(key))groups.set(key,[page,[]]);
                    groups.get(key)[1].push(id);
                }
            }
            const keys=Array.from(groups.keys()).filter(k=>!pages.has(k));
            const parts=keys.length?await requestParts(keys):[];
            const fallback=new Map();
            let index=0;
            for(const [key,[page,ids]] of groups){
                const blob=pages.has(key)?null:parts[index++];
                if(blob||pages.has(key))list.push([key,ids,blob,pages.get(key)]);
                else{
                    if(!fallback.has(page))fallback.set(page,[]);
                    fallback.get(page).push(...ids);
                }
            }
            list.push(...fallback);
            async function read([page,ids,blob,held]){
                let buf=pages.get(page);
                if(buf)pages.delete(page);
                else{
                    // The LRU can evict a queued group while earlier groups inflate.
                    if(held)buf=held;
                    else if(blob)buf=await new Response(blob.stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer();
                    else{
                        const url=catalog.files.pages[page];
                        const single=requestParts&&originalMember(url).replace(/models-([a-f0-9]{64})[.]bin[.]gz$/,'batch/mesh1/$1#0');
                        buf=await catalogBuffer(requestParts?single:url);
                    }
                    pageBytes+=buf.byteLength;
                }
                pages.set(page,buf);
                while(pageBytes>catalog.budget){
                    const key=pages.keys().next().value;
                    pageBytes-=pages.get(key).byteLength;pages.delete(key);
                }
                const get=modelPage(buf);
                for(const id of ids){
                    const [m,lighting,cost]=get(id%(typeof page==='string'?16:size));
                    if(m.lightRange)m.decodedColors=new Uint8Array(buf,lighting+m.lightRange[0],m.lightRange[1]).slice();
                    const bytes=cost+256+(m.decodedColors?.length??0);
                    hot.set(id,{m,bytes});hotBytes+=bytes;bind(id,m);
                }
            }
            const parallel=catalog.compactMobile?2:6;
            for(let i=0;i<list.length;i+=parallel)await Promise.all(list.slice(i,i+parallel).map(read));
            need=more;
        }
        for(const [id,entry] of hot){
            if(hotBytes<=catalog.budget)break;
            if(!catalog.compactMobile&&active.has(id))continue;
            hot.delete(id);hotBytes-=entry.bytes;
            if(!active.has(id))delete catalog.materials[id];
        }
    }
    const grids=new Map();
    function grid(tile,step){
        if(tile.grid)return tile.grid;
        const url=tile.files[step];
        if(!grids.has(url)){
            grids.set(url,catalogBuffer(url));
            if(grids.size>48)grids.delete(grids.keys().next().value);
        }
        return grids.get(url);
    }
    function railInstances(rows){
        const groups=new Map();
        for(const [x,y,z,,,,id] of rows){
            const m=catalog.materials[id],source=m.geometryRef??id;
            for(const [variant,ox,oy,oz,yaw,pitch,length,scale] of m.railParts){
                const key=source+':'+variant;
                if(!groups.has(key))groups.set(key,{key,faces:catalog.materials[source].variants[variant],values:[]});
                const ya=yaw*Math.PI/180,pi=pitch*Math.PI/180;
                const cy=Math.cos(ya),sy=Math.sin(ya),cp=Math.cos(pi),sp=Math.sin(pi);
                // Minecraft applies yaw, pitch, then the OBJ's -90 degree Y rotation.
                groups.get(key).values.push(sy*cp*length,sy*sp*scale,-cy*scale,x+ox,
                    -sp*length,cp*scale,0,y+oy,cy*cp*length,cy*sp*scale,sy*scale,z+oz);
            }
        }
        return Array.from(groups.values(),g=>({key:g.key,faces:g.faces,transforms:new Float32Array(g.values)}));
    }
    // Older grids dropped the top face auxiliary value (biome tint,
    // texture variant or light). Match the source material within the
    // same footprint. Never copy placement masks or buried face data.
    function restoreTopData(detail,tops,dx,dz,palette,step){
        for(const r of detail){
            if(r[3]!==2||!r[7])continue;
            const [x,y,z,,w,h,m,aux]=r,material=palette[m];
            for(let a=x&-step;a<x+w;a+=step)for(let b=z&-step;b<z+h;b+=step){
                const top=tops.get((dx+a)*4096+dz+b);
                if(top&&!top[7]&&top[6]===material&&top[1]===y)top[7]=aux;
            }
        }
    }
    // A span hint covers a whole chunk. Only remove the wall between
    // adjacent exposed surfaces in the same column. A model placement
    // (face 6) can be the deck or the floor of a modded bridge.
    function openings(rows,regions,step,dx,dz,palette,tile,tops){
        const columns=new Array(128*128),spans=new Map(),gap=step===2?4:16;
        for(const r of rows){
            const [x,,z,f,w,h]=r;
            if(f!==2&&f!==3&&f!==6)continue;
            for(let b=z;b<z+(f===6?1:h);b++)for(let a=x;a<x+(f===6?1:w);a++){
                if(regions.has((b>>4)*8+(a>>4)))(columns[b*128+a]??=[]).push(r);
            }
        }
        const descending=(a,b)=>b[1]-a[1]||a[3]-b[3];
        for(let i=0;i<columns.length;i++){
            const col=columns[i];
            if(!col||col.length<2)continue;
            col.sort(descending);
            for(let j=1;j<col.length;j++){
                const roof=col[j-1],floor=col[j];
                if(roof[3]===2||floor[3]===3||roof[1]-floor[1]<gap)continue;
                const x=(i%128)&-step,z=(i>>7)&-step,k=(dx+x)*4096+dz+z;
                let gaps=spans.get(k);
                if(!gaps)spans.set(k,gaps=[]);
                // Within a coarse cell the same floor may be covered by
                // both a cable and a lower deck. Only their common clearance
                // is open, independent of the order the columns were read.
                const same=gaps.find(r=>r[1]===floor[1]);
                if(same)same[8]=Math.min(same[8],roof[1]);
                else gaps.push([dx+x,floor[1],dz+z,2,Math.min(step,tile.width-x),
                        Math.min(step,tile.depth-z),palette[floor[6]],floor[7],roof[1]]);
            }
        }
        // A lower gap must be clear over the whole footprint. Do not
        // punch through a supporting column or the wall of a room because
        // a neighboring block happens to contain an air gap.
        for(const [rKey,gaps] of spans){
            // A room behind a modelled wall and a true opening both
            // expose a roof and a floor. Reject the room when a stack
            // of placements occupies the same coarse cell as the void.
            let keep=0;
            gapLoop:for(const r of gaps){
                const needed=Math.ceil((r[8]-r[1])/2);
                for(let z=r[2]-dz;z<r[2]-dz+r[5];z++)for(let x=r[0]-dx;x<r[0]-dx+r[4];x++){
                    const col=columns[z*128+x];
                    if(!col||col.length<needed)continue;
                    let occupied=0,last=r[8];
                    for(const face of col){
                        if(face[1]<=r[1])break;
                        if(face[3]!==6||face[1]>=last)continue;
                        last=face[1];
                        if(++occupied>=needed)continue gapLoop;
                    }
                }
                gaps[keep++]=r;
            }
            gaps.length=keep;
            if(!keep){spans.delete(rKey);continue}
            if(gaps.length===1)continue;
            gaps.sort((a,b)=>b[1]-a[1]);
            let used=1;
            candidate:for(let j=1;j<gaps.length;j++){
                const r=gaps[j];
                // Clip the common clearance to the lowest beam or hanging fixture.
                const upper=gaps[used-1],ceiling=upper[1];
                // Overlapping spans on sloped ground share the lower
                // underside, even when their floor levels differ.
                if(upper[8]>tops?.get(rKey)?.[1]&&r[8]-ceiling>=gap)upper[8]=Math.min(upper[8],r[8]);
                for(let z=r[2]-dz;z<r[2]-dz+r[5];z++)for(let x=r[0]-dx;x<r[0]-dx+r[4];x++){
                    const col=columns[z*128+x];
                    if(!col)continue candidate;
                    let floor=false;
                    for(const face of col){
                        if(face[1]>=r[8])continue;
                        if(face[1]>r[1]){r[8]=face[1];continue}
                        // Columns can land on different terrain heights. The
                        // highest floor bounds the shared opening. A downward
                        // face alone is not evidence of ground beneath it.
                        floor=face[3]!==3;
                        break;
                    }
                    if(!floor||r[8]-r[1]<gap)continue candidate;
                }
                // Compare after clipping to the lowest underside in the cell.
                if(r[8]<=ceiling)gaps[used++]=r;
            }
            gaps.length=used;
            gaps.reverse();
        }
        return spans;
    }
    // A roof can hide a narrower support several cells inside its perimeter.
    // Retain exposed source walls below broad overhangs, even in solid cells
    // where there is no floor/ceiling pair to flag the support itself.
    function underDeck(detail,spans,tops,dx,dz,palette,step){
        const bands=new Map(),output=[];
        for(const [key,gaps] of spans)for(const g of gaps){
            if(g[8]-g[1]<20||!(tops.get(key)?.[1]>=g[8]))continue;
            for(let a=-2*step;a<=2*step;a+=step)for(let b=-2*step;b<=2*step;b+=step){
                const k=key+a*4096+b;
                if(!(tops.get(k)?.[1]>=g[8]-step))continue;
                const range=bands.get(k);
                if(range){range[0]=Math.min(range[0],g[1]);range[1]=Math.max(range[1],g[8])}
                else bands.set(k,[g[1],g[8]]);
            }
        }
        if(!bands.size)return output;
        for(const [x,y,z,f,w,h,m,a] of detail){
            if(f===2||f===3||f===6)continue;
            for(let j=0;j<w;){
                const X=x+(f<2?0:j),Z=z+(f<2?j:0);
                const range=bands.get((dx+(X&-step))*4096+dz+(Z&-step));
                const len=Math.min(w-j,step-((f<2?Z:X)&(step-1)));
                j+=len;
                if(!range)continue;
                const start=Math.max(y,range[0]),end=Math.min(y+h,range[1]);
                if(end>start)output.push([dx+X,start,dz+Z,f,len,end-start,palette[m],a]);
            }
        }
        return output;
    }
    // A broad deck can win the four-block height vote even when a thin
    // arch rises above it. Clip the original exposed rectangles to cells
    // that sampled the deck, without instancing every model on the deck.
    function aboveDeck(detail,spans,tops,dx,dz,palette,step){
        const output=[],cells=new Map();
        for(const [key,gaps] of spans){
            const y=tops.get(key)?.[1],underside=gaps[0][8];
            if(y>=underside-step/2&&y<=underside+step)cells.set(key,y);
        }
        if(!cells.size)return output;
        for(const [x,y,z,f,w,h,m,a] of detail){
            if(f===6)continue;
            const side=f<2||f>=4;
            const endX=x+(f<2?1:w),endZ=z+(f<2?w:side?1:h);
            for(let col=x&-step;col<endX;col+=step)for(let row=z&-step;row<endZ;row+=step){
                const top=cells.get((dx+col)*4096+dz+row);
                if(top===undefined)continue;
                const start=Math.max(y,top+1),end=y+(side?h:1);
                if(end<=start)continue;
                const X=Math.max(x,col),Z=Math.max(z,row);
                const W=Math.min(endX,col+step)-X,H=Math.min(endZ,row+step)-Z;
                output.push([dx+X,start,dz+Z,f,f<2?H:W,side?end-start:H,palette[m],a]);
            }
        }
        return output;
    }
    // Grid walls default to the top material. A narrow rim can otherwise
    // stretch a skylight over a whole tower. Sample the existing surface
    // faces along steep edges, without instancing any full models.
    function wallStrips(rows,begin,detail,dx,dz,palette,step){
        let columns;
        const strips=[];
        // Bound temporary memory even on maps with extreme height differences.
        let remaining=65536;
        for(let i=begin;i<rows.length;i++){
            const [x,y,z,f,w,h]=rows[i];
            if(h<12||w*h>remaining||f===2||f===3||f===6)continue;
            remaining-=w*h;
            for(let j=0;j<w;j++){
                const a=x+(f<2?0:j),b=z+(f<2?j:0),direction=f%2?-1:1;
                const strip={i,a,b,f,y,h,cells:new Array(h),scores:new Int8Array(h).fill(127)};
                strips.push(strip);
                // The real face may overhang the grid by one block or be inset.
                for(let d=-1;d<step;d++){
                    const X=a-(f<2?direction*d:0),Z=b-(f<2?0:direction*d);
                    if(X<dx||X>=dx+128||Z<dz||Z>=dz+128)continue;
                    columns??=new Array(128*128);
                    const k=(X-dx)*128+Z-dz;
                    (columns[k]??=[]).push(strip,d);
                }
            }
        }
        if(!strips.length)return;
        for(const r of detail){
            const [x,y,z,f,w,h]=r;
            if(f===2||f===3)continue;
            for(let j=0;j<(f===6?1:w);j++){
                const list=columns[(x+(f===4||f===5?j:0))*128+z+(f<2?j:0)];
                if(!list)continue;
                for(let k=0;k<list.length;k+=2){
                    const strip=list[k],d=list[k+1];
                    if(f!==6&&f!==strip.f)continue;
                    const score=2*d+(f===6?1:0);
                    const end=Math.min(strip.h,y+(f===6?1:h)-strip.y);
                    for(let t=Math.max(0,y-strip.y);t<end;t++){
                        if(score>=strip.scores[t])continue;
                        strip.cells[t]=r;
                        strip.scores[t]=score;
                    }
                }
            }
        }
        let current=-1,fallback;
        for(const {i,a,b,f,y,h,cells} of strips){
            if(current!==i){current=i;fallback=rows[i];rows[i]=null}
            let start=0;
            for(let end=1;end<=h;end++){
                const p=cells[start],n=cells[end];
                if(end<h&&p?.[6]===n?.[6]&&p?.[7]===n?.[7])continue;
                rows.push([a,y+start,b,f,1,end-start,p?palette[p[6]]:fallback[6],p?p[7]:fallback[7]]);
                start=end;
            }
        }
        let used=begin;
        for(let i=begin;i<rows.length;i++)if(rows[i])rows[used++]=rows[i];
        rows.length=used;
    }
    // The height grid keeps one outer skin. For tall glazed strips keep the
    // actual panes, floors and partitions immediately behind them instead.
    function interiorFaces(rows,detail,dx,dz,palette,materials,step){
        const strips=new Map(),bounds=new Map();
        const glazed=m=>{
            const kind=materials[m]?.kind;
            return kind==='glass'||kind==='pane'||kind==='space glass';
        };
        for(const [x,y,z,f,w,h,m] of rows){
            if(f===2||f===3||f===6||!glazed(m))continue;
            for(let i=0;i<w;i++){
                const a=x-dx+(f<2?0:i),b=z-dz+(f<2?i:0),key=(a*128+b)*8+f;
                const s=strips.get(key);
                if(!s)strips.set(key,{a,b,f,low:y,high:y+h,total:h});
                else{s.low=Math.min(s.low,y);s.high=Math.max(s.high,y+h);s.total+=h}
            }
        }
        for(const {a,b,f,low,high,total} of strips.values()){
            if(total<6)continue;
            const dir=f%2?1:-1;
            for(let d=-step;d<=5;d++){
                const x=a+(f<2?dir*d:0),z=b+(f<2?0:dir*d);
                if(x<0||x>=128||z<0||z>=128)continue;
                const key=x*128+z,range=bounds.get(key);
                if(!range)bounds.set(key,[low,high]);
                else{range[0]=Math.min(range[0],low);range[1]=Math.max(range[1],high)}
            }
        }
        if(!bounds.size)return [];
        const result=[],replaced=new Map();
        for(const [x,y,z,f,w,h,m,aux] of detail){
            if(f===6)continue;
            const floor=f===2||f===3;
            for(let j=0;j<(floor?h:1);j++){
                let start=-1;
                for(let i=0;i<=w;i++){
                    const a=x+(f<2?0:i),b=z+(f<2?i:j);
                    const range=i<w&&bounds.get(a*128+b);
                    if(range&&y>=range[0]&&y<range[1]){
                        if(start<0)start=i;
                        if(!floor&&glazed(palette[m]))replaced.set((a*128+b)*8+f,range);
                    }else if(start>=0){
                        result.push([dx+x+(f<2?0:start),y,dz+z+(f<2?start:j),f,i-start,floor?1:h,palette[m],aux]);
                        start=-1;
                    }
                }
            }
        }
        // Remove the projected skin only where the source contains a real
        // glass face. Model-only panes may have no rectangular source face.
        let used=0;
        for(const r of rows){
            const [x,y,z,f,w,h,m]=r;
            if(f!==2&&f!==3&&f!==6&&glazed(m)){
                let covered=true;
                for(let i=0;i<w&&covered;i++){
                    const a=x-dx+(f<2?0:i),b=z-dz+(f<2?i:0);
                    const range=replaced.get((a*128+b)*8+f);
                    covered=range&&y>=range[0]&&y+h<=range[1];
                }
                if(covered)continue;
            }
            rows[used++]=r;
        }
        rows.length=used;
        return result;
    }
    function detailColumns(rows,regions,dx,dz,palette){
        const output=[];
        for(const [x,y,z,f,w,h,m,a] of rows){
            const width=f<2||f===6?1:w,depth=f<2?w:f<4?h:1;
            for(let bz=z>>4;bz<=(z+depth-1)>>4;bz++)for(let bx=x>>4;bx<=(x+width-1)>>4;bx++){
                if(!regions.has(bz*8+bx))continue;
                const X=Math.max(x,bx*16),Z=Math.max(z,bz*16);
                const W=Math.min(x+width,bx*16+16)-X,H=Math.min(z+depth,bz*16+16)-Z;
                output.push([X+dx,y,Z+dz,f,f===6?1:f<2?H:W,f===2||f===3?H:h,palette[m],a]);
            }
        }
        return output;
    }
    function resolveSprites(rows,tile){
        const aliases=catalog.files?.billboards;
        if(!aliases||!tile.palette.some(id=>aliases[id]!==undefined))return rows;
        const seen=new Set(),result=[];
        for(const row of rows){
            const material=aliases[row[6]];
            if(material===undefined){result.push(row);continue}
            // Older tiles store exposed rectangles. Emit one sprite per block.
            const [x,y,z,f,w,h]=row;
            for(let j=0;j<h;j++)for(let i=0;i<w;i++){
                const a=x+(f<2?0:i),b=y+(f===2||f===3?0:j),c=z+(f<2?i:f<4?j:0);
                const key=a+','+b+','+c;
                if(seen.has(key))continue;
                seen.add(key);
                result.push([a,b,c,6,1,1,material,0]);
            }
        }
        return result;
    }
    function mergeSlabs(rows,source=catalog){
        const groups=new Map(),result=[];
        for(const r of rows){
            const [x,y,z,f,,,mat,aux]=r,kind=source.materials[mat].kind;
            if(f!==6||(kind!=='slab'&&kind!=='layer')){result.push(r);continue}
            // Limit rectangles to one culling bucket. Their UVs repeat in world space.
            const bx=Math.floor(x/24),bz=Math.floor(z/24),key=[bx,bz,y,mat,aux].join(',');
            let group=groups.get(key);
            if(!group)groups.set(key,group={x:bx*24,z:bz*24,y,mat,aux,lines:new Uint32Array(24)});
            group.lines[z-group.z]|=1<<(x-group.x);
        }
        for(const g of groups.values()){
            for(let z=0;z<24;z++){
                while(g.lines[z]){
                    const bits=g.lines[z],x=31-Math.clz32(bits&-bits);
                    let w=1,h=1;
                    while((bits>>(x+w))&1)w++;
                    const run=((1<<w)-1)<<x;
                    while(z+h<24&&(g.lines[z+h]&run)===run)h++;
                    for(let j=0;j<h;j++)g.lines[z+j]&=~run;
                    result.push([g.x+x,g.y,g.z+z,6,w,h,g.mat,g.aux]);
                }
            }
        }
        return result;
    }
    // A row is x,y,z,face,width,height,material,aux. Keep the original row
    // objects for downstream catalog lookups. The kernel edits just extents
    // and flags absorbed rows in place. See engine/merge-grid.wat.
    let gridKernel;
    function mergePacked(rows){
        const n=rows.length;
        if(n<512||n>131072||gridKernel===null)return;
        try{
            if(!gridKernel){
                if(typeof WebAssembly==='undefined'){gridKernel=null;return}
                const gridCode='AGFzbQEAAAABCAFgBH9/f38AAwIBAAUDAQAIBxECBm1lbW9yeQIABHBhc3MAAArPAgHMAgEJfyABQQAgAkEBakECdPwLAEEUQRAgAxshDCAMQQRzIQsDQCAEQSBqIQQCQCAEKAIMIQogCkEGTw0AIAMgCkECR3ENAEEIQQAgAyAKQQJJchshCCAIQQhzIQlBsfPd8XlBgQIgBCAJaigCAGwgBCgCBEHBASAEKAIYbGpqbCEGIAYgBkEQdnMhBgJAA0AgASAGIAJxQQJ0aiEHIAcoAgAhBSAFRQ0BIAZBAWohBiAKIAUoAgxHDQAgBCkDGCAFKQMYUg0AIAQoAgQgBSgCBEcNACAEIAlqKAIAIAUgCWooAgBHDQAgBCALaigCACAFIAtqKAIARw0AIAQgCGooAgAgBSAIaigCACAFIAxqKAIAakcNASAFIAxqIAQgDGooAgAgBSAMaigCAGo2AgAgBEF/NgIMDAILCyAHIAQ2AgALIAQgAEEFdEkNAAsL';
                const binary=Uint8Array.from(atob(gridCode),c=>c.charCodeAt(0));
                gridKernel=new WebAssembly.Instance(new WebAssembly.Module(binary)).exports;
            }
            const {pass,memory}=gridKernel;
            const slots=32*(n+1),size=2**Math.ceil(Math.log2(n*2)),end=slots+size*4;
            if(memory.buffer.byteLength<end)memory.grow(Math.ceil((end-memory.buffer.byteLength)/65536));
            const buf=new Int32Array(memory.buffer);
            for(let i=0;i<n;i++){
                const r=rows[i];
                for(let j=0;j<8;j++)buf[i*8+8+j]=r[j];
            }
            pass(n,slots,size-1,0);
            pass(n,slots,size-1,1);
            const out=[];
            for(let i=0;i<n;i++){
                if(buf[i*8+11]===-1)continue;
                const r=rows[i];
                r[4]=buf[i*8+12];r[5]=buf[i*8+13];out.push(r);
            }
            return out;
        }catch{gridKernel=null}
    }
    function mergeGridFaces(rows){
        const packed=mergePacked(rows);
        if(packed)return packed;
        // Join coplanar strips with the same material and lighting. UVs are
        // world-aligned, so adjacent grid cells retain the same texel density.
        function merge(input,vertical){
            const ends=new Map(),result=[];
            for(const r of input){
                const [x,y,z,f,w,h,mat,aux]=r;
                if(f===6||(vertical && f!==2)){result.push(r);continue}
                const axis=vertical||f<2?2:0,extent=vertical?5:4;
                const fixed=axis===2?x:z,length=vertical?w:h;
                // Hash into numeric buckets. Verify every field before joining,
                // including for large coordinates and extended material IDs.
                let key=Math.imul(Math.imul(fixed,257)+y,65537)^Math.imul(mat,193)^Math.imul(aux,31)^Math.imul(length,7919)^Math.imul(f,997);
                while(ends.has(key)){
                    const p=ends.get(key);
                    if(p[3]===f&&p[1]===y&&p[axis===2?0:2]===fixed&&p[vertical?4:5]===length&&p[6]===mat&&p[7]===aux)break;
                    key=(Math.imul(key,5)+1)|0;
                }
                const prev=ends.get(key);
                if(prev && prev[axis]+prev[extent]===r[axis])prev[extent]+=r[extent];
                else{ends.set(key,r);result.push(r)}
            }
            return result;
        }
        return merge(merge(rows,false),true);
    }
    // A wide page owns 64² surface samples, four neighbor height strips,
    // and only the appearance fields needed to texture those faces.
    function wideMesh(buffer,step,dx,dz,signed=false){
        const n=64,stride=signed?10:7,heightBytes=signed?4:1,edge=n*n*stride,view=new DataView(buffer);
        const height=p=>signed?view.getInt32(p,true):view.getUint8(p);
        const materials=JSON.parse(new TextDecoder().decode(new Uint8Array(buffer,edge+(signed?16:8)*n)));
        const rows=[];
        for(let j=0;j<n;j++)for(let i=0;i<n;i++){
            const p=stride*(j*n+i),mat=view.getUint32(p+heightBytes,true)-1;
            if(mat<0)continue;
            const y=height(p),aux=view.getUint16(p+heightBytes+4,true),x=dx+i*step,z=dz+j*step;
            rows.push([x,y,z,2,step,step,mat,aux]);
            for(let side=0;side<4;side++){
                const off=side===0?1:side===1?-1:side===2?n:-n;
                const border=side===0?i===n-1:side===1?i===0:side===2?j===n-1:j===0;
                const q=p+off*stride,index=side*n+(side<2?j:i);
                const low=border?(signed?view.getInt32(edge+4*index,true):view.getUint16(edge+2*index,true)-1):
                    view.getUint32(q+heightBytes,true)?height(q):-2147483648;
                if(low===-2147483648||(!signed&&low<0)||low>=y)continue;
                rows.push([x+(side===0?step-1:0),low+1,z+(side===2?step-1:0),
                    side<2?side:side+2,step,y-low,mat,aux]);
            }
        }
        return packMesh(mergeGridFaces(rows),true,{materials,images:catalog.images,wide:true});
    }
    // Neighboring mobile sections share the decoded disk tile. Retain at most one.
    let lastDetailURL,lastDetailRows;
    self.onmessage=async({data:job})=>{
        if(job.catalog){
            catalog=job.catalog;
            if(job.port){
                const ask=url=>new Promise((resolve,reject)=>{
                const reply=new MessageChannel();
                reply.port1.onmessage=({data})=>{
                    reply.port1.close();
                    if(data.error)reject(Error(data.error));else resolve(data);
                };
                job.port.postMessage(url,[reply.port2]);
                });
                readPack=packReader(ask,catalog.compactMobile?3:8);
                readPack.member=ask;
                if(catalog.files?.parts)requestParts=keys=>ask({keys});
            }
            return;
        }
        try{
            const {tile,step,neighbors,dx,dz,autoGrid}=job;
            if(tile.wide){
                const pack=wideMesh(await catalogBuffer(tile.files[step]),step,dx,dz,tile.signedY);
                self.postMessage(pack,[pack.all.buffer,pack.centers.buffer]);
                return;
            }
            // A two-block grid can hide a four-block opening. Older tiles
            // can carry gap hints without a separate clipped structure file.
            // On phones only decode strong span hints at the four-block
            // grid. Skip the full model and facade passes at that distance.
            const openingsOnly=catalog.compactMobile&&autoGrid&&step===4;
            const regions=new Set();
            if(step>1&&step<=4&&(!autoGrid||tile.files.structure||step===2)){
                if(!openingsOnly)for(const [x,z,depth] of tile.layered??[])if(depth>=step*12)regions.add((z>>4)*8+(x>>4));
                for(const [x,z,gap] of tile.openSpans??[])if(gap>=(step===2?4:16))regions.add((z>>4)*8+(x>>4));
            }else if(step===4){
                // Full-detail tiles are costly at wide zooms. Only request
                // them for exceptional clearances (at least 16 grid cells).
                for(const [x,z,gap] of tile.openSpans??[])if(gap>=64)regions.add((z>>4)*8+(x>>4));
            }
            // Preserve pre-clipped structure pages. A live repair can
            // instead point 'structure' to the entire full-detail tile.
            const project=autoGrid&&(openingsOnly||!tile.files.structure||tile.files.structure===tile.files[1]||tile.fullStructure);
            let source,structure;
            if(!tile.section){lastDetailURL=null;lastDetailRows=null}
            if(tile.section){
                if(lastDetailURL!==tile.files[1]){
                    lastDetailURL=null;lastDetailRows=null;
                    lastDetailRows=await decode(tile,1);
                    lastDetailURL=tile.files[1];
                }
                // Clip crossing faces to each section. A model belongs to its anchor.
                const [x,z,width,depth]=tile.section;
                source=[];
                for(const [a,y,b,f,w,h,m,v] of lastDetailRows){
                    const endX=a+(f<2||f===6?1:w),endZ=b+(f<2?w:f<4?h:1);
                    const X=Math.max(a,x),Z=Math.max(b,z);
                    const W=Math.min(endX,x+width)-X,H=Math.min(endZ,z+depth)-Z;
                    if(W>0&&H>0)source.push([X,y,Z,f,f<2?H:W,f===2||f===3?H:h,m,v]);
                }
            }else if(step>1&&(!catalog.compactMobile||step>=4)){
                const [center,detail]=await Promise.all([grid(tile,step),
                    regions.size&&!project?decode(tile,tile.files.structure?'structure':1):null,
                    ...neighbors.map(n=>grid(n,step))]);
                structure=detail;
                source=await decode(tile,step,center);
            }else source=await decode(tile,step,step>1?await grid(tile,step):null);
            // decode and section clipping both yield private rows. Keep the
            // facade side table, and reuse the row storage during placement.
            let rows=source;
            for(const r of rows){r[0]+=dx;r[2]+=dz;r[6]=tile.palette[r[6]]}
            let rails=[],backing;
            if(tile.rails && !(autoGrid&&step>=8)){
                const placements=tile.rails.map(([x,y,z,m])=>[x+dx,y,z+dz,6,1,1,tile.palette[m],0]);
                await loadMaterials(placements);
                rails=railInstances(placements);
                const ids=new Set(placements.map(r=>r[6]));
                rows=rows.filter(r=>!ids.has(r[6]));
            }
            if(job.edits)rows=previewRows(rows,job.edits,dx+(tile.section?.[0]??0),dz+(tile.section?.[1]??0));
            if(step<=1)rows=resolveSprites(rows,tile);
            if(step===-1){
                await loadMaterials(rows);
                const pack=packOverview(mergeSlabs(rows),catalog);
                pack.rails=rails;self.postMessage(pack,[...rails.map(r=>r.transforms.buffer),pack.table.buffer,pack.placements.buffer,pack.blended.buffer,pack.points.buffer]);return;
            }
            if(step>1){
                const lookup=new Map(rows.map(r=>[r[0]*4096+r[2],r]));
                for(const n of neighbors){
                    const ox=dx+n.x-tile.x,oz=dz+n.z-tile.z;
                    const d=new DataView(await grid(n,step)),cols=Math.ceil(d.getUint8(1)/step);
                    const alongZ=n.x+n.width===tile.x||tile.x+tile.width===n.x;
                    const edge=alongZ?(n.x<tile.x?Math.floor((n.width-1)/step):0)
                        :(n.z<tile.z?Math.floor((n.depth-1)/step):0);
                    for(let i=0;i<Math.ceil((alongZ?n.depth:n.width)/step);i++){
                        const col=alongZ?edge:i,row=alongZ?i:edge,extended=d.getUint8(0)===71,p=3+(extended?10:5)*(row*cols+col);
                        if(!(extended?d.getUint32(p+4,true):d.getUint16(p+1,true)))continue;
                        // Sample the touching edge in block coordinates. Neighbor
                        // grid origins can differ where the live district was cut out.
                        const x=alongZ?(n.x<tile.x?dx-1:dx+tile.width):ox+col*step;
                        const z=alongZ?oz+row*step:(n.z<tile.z?dz-1:dz+tile.depth);
                        const len=Math.min(step,(alongZ?n.depth:n.width)-i*step);
                        const sample=[x,extended?d.getInt32(p,true):d.getUint8(p),z];
                        for(let k=0;k<len;k++)lookup.set(x*4096+z+k*(alongZ?1:4096),sample);
                    }
                }
                const walls=regions.size&&project?await decode(tile,tile.files.structure?'structure':1):null;
                if(walls||structure)restoreTopData(walls||structure,lookup,dx,dz,tile.palette,step);
                const spans=walls?openings(walls,regions,step,dx,dz,tile.palette,tile,lookup):null;
                if(regions.size&&!project)rows=rows.filter(r=>!regions.has(((r[2]-dz)>>4)*8+((r[0]-dx)>>4)));
                const begin=rows.length;
                stitch(rows,step,lookup,source.facades,dx,dz,tile.palette,tile,spans);
                backing=openingsOnly?null:walls;
                if(backing)wallStrips(rows,begin,walls,dx,dz,tile.palette,step);
                if(spans){
                    for(const face of underDeck(walls,spans,lookup,dx,dz,tile.palette,step))rows.push(face);
                    if(step===4)for(const face of aboveDeck(walls,spans,lookup,dx,dz,tile.palette,step))rows.push(face);
                    for(const [k,gaps] of spans)for(const r of gaps)if(lookup.get(k)?.[1]>=r[8])rows.push(r.slice(0,8));
                }else if(regions.size){
                    const detail=detailColumns(structure??await decode(tile,tile.files.structure?'structure':1),regions,dx,dz,tile.palette);
                    const railIds=new Set((tile.rails??[]).map(r=>tile.palette[r[3]]));
                    for(const row of resolveSprites(detail,tile))if(!railIds.has(row[6]))rows.push(row);
                }
            }
            const merged=step>1?mergeGridFaces(rows):rows;
            let local=catalog;
            if(step>1&&catalog.files)local=await gridCatalog(merged);
            else await loadMaterials(merged);
            if(backing){
                const inside=interiorFaces(merged,backing,dx,dz,tile.palette,local.materials,step);
                if(inside.length){
                    const extra=mergeGridFaces(inside);
                    if(catalog.files)Object.assign(local.materials,(await gridCatalog(extra)).materials);
                    else await loadMaterials(extra);
                    for(const r of extra)merged.push(r);
                }
            }
            const packed=packMesh(step===1||tile.layered?mergeSlabs(merged,local):merged,false,local,false,true);
            packed.rails=rails;self.postMessage(packed,[...(packed.rect?[packed.rect.buffer]:[]),...rails.map(r=>r.transforms.buffer),packed.all.buffer,packed.centers.buffer,...packed.groups.map(g=>g.offsets.buffer)]);
        }catch(error){self.postMessage({error:String(error)})}
        finally{if(catalog.compactMobile&&catalog.files)catalog.materials=[]}
    };
}
// The persistent cache is optional. Both GPU programs and the original
// tile inputs must agree before a mesh can be reused after a reload.
// Bump meshFormat whenever the vertex layout or meshing semantics change.
const meshLimit=128*1024*1024,meshFormat=step=>step===4?15:step===2?13:staticDigest?1:4;
let meshWriter,meshKeys,meshReady,staticDigest;
const sharedMeshes=new Set();
let sharedTag,sharedBusy=false,lastSharedCheck=-Infinity;
async function loadSharedMeshes(){
    if((!data.regions&&!data.meshes)||compactMobile||captureDate||
       mapParams().get('meshCache')==='0'||mapParams().get('sharedMeshes')==='0')return;
    try{
        if(data.staticDemo){
            for(const [k,v] of Object.entries(data.meshes)){
                if(/^[a-f0-9]{64}$/.test(k)&&/^pack-[a-f0-9]{64}\.bin#\d+-\d+$/.test(v))sharedMeshes.add(k);
            }
            return;
        }
        if(sharedBusy||performance.now()-lastSharedCheck<15000)return;
        sharedBusy=true;lastSharedCheck=performance.now();
        try{
            const request=await fetch('geometry/index',{headers:sharedTag?{'If-None-Match':sharedTag}:{}});
            if(!request.ok)return;
            const keys=await request.json();
            if(Array.isArray(keys)&&keys.length<=4096&&keys.every(k=>/^[a-f0-9]{64}$/.test(k))){
                sharedTag=request.headers.get('ETag');
                sharedMeshes.clear();
                for(const key of keys)sharedMeshes.add(key);
            }
        }finally{sharedBusy=false}
    }catch{} // Optional. Ordinary meshing is always available.
}
let meshDB,meshCatalog,meshCatalogHash,meshPending=0;
// Plain LAN HTTP lacks SubtleCrypto. Use the same SHA-256 content IDs as
// the Java cache for non-secret mesh keys on those origins.
function meshSHA256(bytes){
    const init=[0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19];
    const constants=[
        0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,
        0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
        0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,
        0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
        0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,
        0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
        0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,
        0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2];
    const n=bytes.length,pad=new Uint8Array(Math.ceil((n+9)/64)*64),view=new DataView(pad.buffer);
    pad.set(bytes);pad[n]=128;view.setUint32(pad.length-8,Math.floor(n/536870912));view.setUint32(pad.length-4,n*8);
    const w=new Int32Array(64),ror=(x,r)=>(x>>>r)|(x<<(32-r));
    for(let p=0;p<pad.length;p+=64){
        let [a,b,c,d,e,f,g,h]=init;
        for(let i=0;i<64;i++){
            if(i<16)w[i]=view.getInt32(p+4*i);
            else{
                const u=w[i-15],v=w[i-2];
                w[i]=w[i-16]+(ror(u,7)^ror(u,18)^(u>>>3))+w[i-7]+(ror(v,17)^ror(v,19)^(v>>>10));
            }
            const t=h+(ror(e,6)^ror(e,11)^ror(e,25))+((e&f)^(~e&g))+constants[i]+w[i];
            const z=(ror(a,2)^ror(a,13)^ror(a,22))+((a&b)^(b&c)^(a&c));
            h=g;g=f;f=e;e=(d+t)|0;d=c;c=b;b=a;a=(t+z)|0;
        }
        const state=[a,b,c,d,e,f,g,h];
        for(let i=0;i<8;i++)init[i]=(init[i]+state[i])>>>0;
    }
    return init.map(x=>x.toString(16).padStart(8,'0')).join('');
}
async function meshDigest(value){
    const data=new TextEncoder().encode(JSON.stringify(value));
    if(!globalThis.crypto?.subtle)return meshSHA256(data);
    const hash=await crypto.subtle.digest('SHA-256',data);
    return Array.from(new Uint8Array(hash),v=>v.toString(16).padStart(2,'0')).join('');
}
function connectMeshes(done){
    if(compactMobile||!(data.regions||data.staticDemo)||
       mapParams().get('meshCache')==='0')return done();
    try{
        const req=indexedDB.open('MaiMap-meshes',1);
        req.onerror=req.onblocked=()=>done();
        req.onupgradeneeded=()=>{
            const db=req.result;
            db.createObjectStore('tiles');
            db.createObjectStore('queue',{autoIncrement:true});
            db.createObjectStore('budget');
        };
        req.onsuccess=()=>{
            meshDB=req.result;
            meshDB.onversionchange=()=>{stopMeshReader();meshDB.close();meshDB=null;meshKeys=null};
            // Avoid a separate read transaction for every miss on a fresh map.
            const keys=meshDB.transaction('tiles').objectStore('tiles').getAllKeys();
            keys.onsuccess=()=>{meshKeys=new Set(keys.result);done()};
            keys.onerror=()=>done();
        };
    }catch{done()} // Sandboxed and private contexts may disable storage.
}
async function meshKey(scene,inputs,step,autoGrid,catalog){
    if(!meshDB||step<1||step>4||!catalog||coverageStep)return;
    if(meshCatalog!==catalog){
        meshCatalog=catalog;
        meshCatalogHash=staticDigest??meshDigest(catalog);
    }
    // Regions are content-addressed. A live edit supplies a newer tile hash.
    // Neighbor heights determine which boundary walls are exposed.
    const versions=inputs.map(t=>[t.x,t.z,t.width,t.depth,t.liveVersion||data.regions?.[t.regionId]||(staticDigest?'static':null)]);
    if(versions.some(v=>!v[4]))return;
    const keyParts=[meshFormat(step),await meshCatalogHash,scene.x,scene.z,step,autoGrid,versions];
    const key=await meshDigest(keyParts);
    // Version 3 stores the same vertices expanded. Serve warm copies while
    // the normal geometry hints populate smaller entries in the background.
    if(step===1&&!staticDigest&&!sharedMeshes.has(key)&&!meshKeys?.has(key)){
        keyParts[0]=3;
        const previous=await meshDigest(keyParts);
        if(sharedMeshes.has(previous)||meshKeys?.has(previous))return previous;
    }
    return key;
}
function storeMesh(key,bytes){
    return new Promise((resolve,reject)=>{
        const tx=meshDB.transaction(['tiles','queue','budget'],'readwrite',{durability:'relaxed'});
        const removed=[];
        tx.oncomplete=()=>{
            for(const id of removed)meshKeys?.delete(id);
            meshKeys?.add(key);
            resolve();
        };
        tx.onabort=reject;
        const tiles=tx.objectStore('tiles'),queue=tx.objectStore('queue'),budget=tx.objectStore('budget');
        const exists=tiles.getKey(key);
        exists.onsuccess=()=>{
            if(exists.result)return;
            const read=budget.get(0);
            read.onsuccess=()=>{
                let {total,count}=read.result??{total:0,count:0};
                total+=bytes.byteLength;count++;
                const fits=()=>total<=meshLimit&&count<=4096;
                function save(){
                    tiles.put(bytes,key);
                    queue.add({key,size:bytes.byteLength});
                    budget.put({total,count},0);
                }
                if(fits())return save();
                const first=queue.openCursor();
                first.onsuccess=()=>{
                    const c=first.result;
                    if(!c){tx.abort();return}
                    removed.push(c.value.key);count--;total-=c.value.size;tiles.delete(c.value.key);c.delete();
                    if(fits())save();else c.continue();
                };
            };
        };
    });
}
// Each word is either unchanged at the same attribute, a dictionary
// reference, or a literal. Vertices and rectangle records are 8 words.
function encodeMesh(arrays){
    const length=arrays.reduce((n,a)=>n+a.byteLength,0);
    const dst=new Uint8Array(4+length+Math.ceil(length/16));
    const view=new DataView(dst.buffer);view.setUint32(0,length,true);
    const table=new Uint32Array(16384),last=new Int32Array(16384).fill(-256);
    const recent=new Uint32Array(8);
    let p=4,index=0,flags;
    for(const array of arrays){
        const src=new Uint32Array(array.buffer,array.byteOffset,array.byteLength/4);
        for(let j=0;j<src.length;j++,index++){
            if(!(index&3))flags=p++;
            const value=src[j],slot=index&7;
            if(value===recent[slot])continue;
            recent[slot]=value;
            const h=Math.imul(value,0x9e3779b1)>>>18;
            let type;
            if(value===table[h]){
                if(index-last[h]<256){type=1;dst[p++]=index-last[h]}
                else{type=2;view.setUint16(p,h,true);p+=2}
            }else{
                type=3;
                table[h]=value;
                view.setUint32(p,value,true);p+=4;
            }
            last[h]=index;
            dst[flags]|=type<<((index&3)*2);
        }
    }
    return dst.buffer.slice(0,p);
}
function decodeMesh(bytes){
    const view=new DataView(bytes),length=view.getUint32(0,true);
    if(!length||length>64*1024*1024||length%4||bytes.byteLength<4+Math.ceil(length/16))throw Error('Invalid mesh');
    const dst=new Uint32Array(length/4),table=new Uint32Array(16384);
    let p=4,flags;
    for(let i=0;i<dst.length;i++){
        if(!(i&3))flags=view.getUint8(p++);
        const type=flags&3;flags>>=2;
        if(!type)dst[i]=i<8?0:dst[i-8];
        else if(type===1)dst[i]=dst[i-view.getUint8(p++)];
        else if(type===2){dst[i]=table[view.getUint16(p,true)];p+=2}
        else{
            const value=view.getUint32(p,true);p+=4;
            dst[i]=table[Math.imul(value,0x9e3779b1)>>>18]=value;
        }
    }
    if(p!==bytes.byteLength)throw Error('Invalid mesh data');
    return dst.buffer;
}

function compressMesh(){
    self.onmessage=({data:{key,pack,size}})=>{
        try{
            const {all,rect,centers,groups,rails,...meta}=pack;
            const arrays=[all,rect,centers,...groups.map(g=>g.offsets),...rails.map(r=>r.transforms)];
            meta.groups=groups.map(({offsets,...g})=>g);
            meta.rails=rails.map(({transforms,...r})=>r);
            meta.lengths=arrays.map(a=>a.byteLength);
            const header=new TextEncoder().encode(JSON.stringify(meta));
            const head=new Uint8Array(4+((header.byteLength+3)&~3));
            new Uint32Array(head.buffer)[0]=header.byteLength;head.set(header,4);
            if(header.byteLength>4*1024*1024)throw Error('Oversized mesh metadata');
            const bytes=encodeMesh([head,...arrays]);
            self.postMessage({key,bytes,size},[bytes]);
        }catch{self.postMessage({size})}
    };
}
function rememberMesh(key,pack){
    if(!key||!meshDB||moving||!pack.compact||!pack.rect)return;
    const size=pack.all.byteLength+pack.rect.byteLength+pack.centers.byteLength+
        pack.groups.reduce((n,g)=>n+g.offsets.byteLength,0)+pack.rails.reduce((n,r)=>n+r.transforms.byteLength,0);
    if(meshPending+size>32*1024*1024)return;
    try{
        if(!meshWriter){
            const code=encodeMesh.toString()+';('+compressMesh.toString()+')()';
            const url=URL.createObjectURL(new Blob([code],{type:'text/javascript'}));
            try{meshWriter=new Worker(url)}finally{URL.revokeObjectURL(url)}
            meshWriter.onmessage=async({data:{key,bytes,size}})=>{
                try{if(bytes&&meshDB)await storeMesh(key,bytes)}
                catch{meshDB?.close();meshDB=null}finally{meshPending-=size}
            };
            meshWriter.onerror=()=>{meshWriter.terminate();meshDB?.close();meshDB=null};
        }
        // Upload finished. Transfer the disposable buffers, keeping sorting
        // centers and culling bounds resident for camera changes.
        meshWriter.postMessage({key,pack,size},[pack.rect.buffer,pack.all.buffer,
            ...pack.groups.map(g=>g.offsets.buffer),...pack.rails.map(r=>r.transforms.buffer)]);
        meshPending+=size;
    }catch{}
}
// Keep IndexedDB result copies and decompression off the input/render thread.
// The main connection has already created the schema before the first hit.
function meshReaderWorker(){
    let connection;
    self.onmessage=async({data:{id,key,member}})=>{
        if(member){
            try{
                const bytes=await new Response(member.stream().pipeThrough(new DecompressionStream('gzip'))).arrayBuffer();
                const raw=decodeMesh(bytes);
                self.postMessage({id,key,raw,bytes},[raw,bytes]);
            }catch{self.postMessage({id})}
            return;
        }
        try{
            if(!connection)connection=new Promise((resolve,reject)=>{
                const q=indexedDB.open('MaiMap-meshes',1);
                q.onupgradeneeded=()=>q.transaction.abort();
                q.onerror=q.onblocked=reject;
                q.onsuccess=()=>{
                    const db=q.result;
                    db.onversionchange=()=>db.close();
                    resolve(db);
                };
            });
            const db=await connection;
            const bytes=await new Promise((resolve,reject)=>{
                const q=db.transaction('tiles').objectStore('tiles').get(key);
                q.onsuccess=()=>resolve(q.result);q.onerror=reject;
            });
            if(bytes){
                const raw=decodeMesh(bytes);
                self.postMessage({id,raw},[raw]);
                return;
            }
        }catch{} // A missing or damaged cache entry is rebuilt normally.
        self.postMessage({id});
    };
}
let meshReader,readSerial=0;
const meshReads=new Map();
function stopMeshReader(){
    meshReader?.terminate();meshReader=null;
    for(const finish of meshReads.values())finish();
    meshReads.clear();
}
function readMeshBuffer(key,member){
    if(meshReader===null)return;
    if(!meshReader){
        const code=decodeMesh.toString()+';('+meshReaderWorker.toString()+')()';
        const url=URL.createObjectURL(new Blob([code],{type:'text/javascript'}));
        try{meshReader=new Worker(url)}catch{stopMeshReader();return}
        finally{URL.revokeObjectURL(url)}
        meshReader.onmessage=({data:{id,key,raw,bytes}})=>{
            if(bytes&&meshDB&&!moving&&meshPending+bytes.byteLength<=32*1024*1024){
                meshPending+=bytes.byteLength;
                storeMesh(key,bytes).catch(()=>{}).finally(()=>{meshPending-=bytes.byteLength});
            }
            meshReads.get(id)?.(raw);
            meshReads.delete(id);
        };
        meshReader.onerror=meshReader.onmessageerror=stopMeshReader;
    }
    return new Promise(resolve=>{
        const id=++readSerial;
        meshReads.set(id,resolve);
        try{meshReader.postMessage({id,key,member})}catch{stopMeshReader()}
    });
}
// A read-only hint names published tile ordinals only. No geometry, asset
// names, hashes, camera position or world data are accepted by the server.
let demandTimer;
function hintGeometry(tiles,step,autoGrid){
    clearTimeout(demandTimer);
    if(!data.regions||stagingCapture||captureDate||compactMobile||coverageStep||![1,2,4].includes(step)||
       mapParams().get('sharedMeshes')==='0'||mapParams().get('meshCache')==='0')return;
    demandTimer=setTimeout(()=>{
        if(document.hidden||tiles!==wantedTiles)return;
        if(moving){hintGeometry(tiles,step,autoGrid);return}
        loadSharedMeshes();
        if(!data.autoGeometry)return;
        const ids=tiles.slice(0,1024).map(t=>t.tile.ordinal).filter(Number.isInteger);
        if(ids.length)fetch('geometry/view?'+step+(autoGrid?'a.':'m.')+ids.join('.'),{cache:'no-store'}).catch(()=>{});
    },650);
}
// Hash missing tiles in selection order. Issue each batch on first use.
function planMeshes(tiles,step,autoGrid,catalog){
    if(!meshDB||coverageStep||step<1||step>4)return;
    const pending=tiles.filter(t=>!t.edits&&!tileMeshes.has(t.key)&&!t.tile.wide);
    // Find expensive cold tiles early. Let one lane fetch their region and
    // model dependencies while the others decode the center of the view.
    if(step===1&&!data.staticDemo&&sharedMeshes.size){
        for(const item of pending.slice(0,18)){
            item.hash=meshKey(item.scene,[item.tile],1,false,catalog).catch(()=>null);
            item.hash.then(id=>{item.cold=id&&!meshKeys?.has(id)&&!sharedMeshes.has(id)});
        }
    }
    const batchSize=step===1&&!data.staticDemo?3:12;
    for(let i=0;i<pending.length;i+=batchSize){
        const group=pending.slice(i,i+batchSize);
        let ready;
        for(const t of group)t.plan=()=>ready??=Promise.all(group.map(async item=>{
            const {tile,scene}=item;
            item.identifier=await (item.hash??meshKey(scene,[tile,...tileNeighbors(scene,tile,step)],step,autoGrid,catalog).catch(()=>null));
        })).then(()=>{
            const remote=group.filter(t=>!meshKeys?.has(t.identifier)&&sharedMeshes.has(t.identifier));
            if(!remote.length)return;
            if(data.staticDemo){
                for(const t of remote)t.geometry=data.meshes[t.identifier];
                return;
            }
            if(step===1&&tileStream?.available()){
                for(const item of remote)item.geometry={tile:item.key};
                // Start nearby members before a worker is free to decode them.
                for(const item of remote)if(wantedKeys.has(item.key))tileStream.ask(item.identifier,item.key);
                return;
            }
            const batch=[];
            for(const t of remote){
                if(tileStream?.has(t.identifier))t.geometry={tile:t.key};
                else batch.push(t);
            }
            const path='batch/geometry/'+batch.map(t=>t.identifier).join('-');
            batch.forEach((t,i)=>t.geometry=path+'#'+i);
        });
    }
}
async function readMesh(key,geometry){
    if(!key||!meshDB)return;
    const shared=meshKeys&&!meshKeys.has(key);
    if(shared&&(!geometry||!sharedMeshes.has(key)))return;
    try{
        let member=null;
        if(shared){
            if(data.staticDemo){
                const [start,end]=geometry.split('#')[1].split('-').map(Number);
                const blob=await readPack(geometry);
                if(start>=end||end>blob.size)return;
                member=blob.slice(start,end);
            }else if(geometry.tile){
                member=await tileStream.ask(key,geometry.tile);
                if(member===false)return;
                if(member===undefined)member=await readPack.member('batch/geometry/'+key+'#0');
                if(!member){sharedMeshes.delete(key);return}
            }else member=await readPack.member(geometry);
        }
        const raw=await readMeshBuffer(key,member);
        if(!raw&&shared)sharedMeshes.delete(key);
        if(!raw){meshKeys?.delete(key);return}
        const n=new Uint32Array(raw,0,1)[0],pack=JSON.parse(new TextDecoder().decode(new Uint8Array(raw,4,n)));
        let p=4+((n+3)&~3),i=0;
        function next(Type){
            const length=pack.lengths[i++],a=new Type(raw,p,length/Type.BYTES_PER_ELEMENT);
            p+=length;return a;
        }
        pack.all=next(Uint8Array);pack.rect=next(Uint8Array);pack.centers=next(Float32Array).slice();
        for(const g of pack.groups)g.offsets=next(Float32Array);
        for(const r of pack.rails)r.transforms=next(Float32Array);
        if(p!==raw.byteLength||i!==pack.lengths.length)return;
        return pack;
    }catch{return}
}

const districtWorkers=[];
let buildingTile;
let tileMeshes=new Map();
let wantedKeys=new Set(),wantedTiles=[],tileBytes=0;
function pixelMargin(){
    return pixelBudget?Math.min(96,Math.max(16,.18*span*Math.max(1,canvas.clientWidth/canvas.clientHeight))):0;
}
// The live district and imported regions have independent tile origins.
const tileBins=new WeakMap(),liveBins=new WeakMap(),directories=new WeakMap();
function levelFiles(scene){
    return directories.get(scene)?.files??scene.tiles?.[0]?.files??{};
}
function openDirectory(scene,key){
    const dir=directories.get(scene),url=dir.pages.get(key)?.url;
    if(!url)return;
    if(!dir.pending.has(key)){
        const request=catalogBuffer(url).then(bytes=>{
            const bins=liveBins.get(scene);
            for(const [id,name,raw] of JSON.parse(new TextDecoder().decode(bytes))){
                const k=raw.slice(0,raw.indexOf(',',raw.indexOf(',')+1));
                dir.names[id]=name;
                bins.set(k,{id,name,raw,files:dir.files});
            }
            dir.pages.delete(key);
        }).finally(()=>dir.pending.delete(key));
        dir.pending.set(key,request);
    }
    return dir.pending.get(key);
}
function viewPages(scene,step){
    const dir=directories.get(scene);
    if(!dir?.pages.size||scene.wide?.[step])return;
    const margin=Math.max(24,pixelMargin()+2),sy=span/2,sx=sy*canvas.clientWidth/Math.max(1,canvas.clientHeight);
    const projection=matrix(az,pitch,target,sx+margin,sy+margin,scene.size*2);
    const requests=[];
    for(const [key,page] of dir.pages){
        if(inView(page.bounds,projection))requests.push(openDirectory(scene,key));
    }
    if(requests.length)return Promise.all(requests);
}
function openBin(scene,bin){
    if(bin.tiles)return bin.tiles;
    const {id,raw,files}=bin,values=JSON.parse('['+raw+']');
    const group={name:bin.name??data.regions[id],tiles:[]};
    // The first row holds world coordinates. Later rows are deltas in
    // publication order, which also determines the neighbor cache key.
    let ordinal=0,x=0,z=0;
    for(let i=2;i<values.length;i+=8){
        ordinal+=values[i];x+=values[i+1];z+=values[i+2];
        const tile={x,z,
            width:values[i+3],depth:values[i+4],ymin:values[i+5],ymax:values[i+6],
            liveVersion:values[i+7]||undefined,files,ordinal,regionId:id};
        group.tiles.push(tile);scene.tiles.push(tile);regionOf.set(tile,group);
    }
    bin.raw=null;
    return bin.tiles=group.tiles;
}
function allTiles(scene){
    const bins=liveBins.get(scene);
    if(bins)for(const bin of bins.values())openBin(scene,bin);
    return scene.tiles;
}
function tilesNear(scene,x,z,rx,rz){
    const live=liveBins.get(scene);
    if(!live&&scene.tiles.length<2000)return scene.tiles;
    let bins=live??tileBins.get(scene);
    if(!bins){
        bins=new Map();
        for(const t of scene.tiles){
            const key=Math.floor(t.x/512)+','+Math.floor(t.z/512);
            if(!bins.has(key))bins.set(key,[]);
            bins.get(key).push(t);
        }
        tileBins.set(scene,bins);
    }
    const nearby=[];
    for(let i=Math.floor((x-rx-128)/512);i<=Math.floor((x+rx)/512);i++){
        for(let j=Math.floor((z-rz-128)/512);j<=Math.floor((z+rz)/512);j++){
            const group=bins.get(i+','+j);
            if(group)nearby.push(...(live?openBin(scene,group):group));
        }
    }
    return nearby;
}
const mobileDetailTiles=new WeakMap();
function detailSections(tile){
    if(!mobileDetailTiles.has(tile)){
        const sections=[];
        for(let z=0;z<tile.depth;z+=32)for(let x=0;x<tile.width;x+=32){
            const width=Math.min(32,tile.width-x),depth=Math.min(32,tile.depth-z);
            const part={...tile,x:tile.x+x,z:tile.z+z,width,depth,section:[x,z,width,depth],
                rails:sectionRails(tile,x,z,width,depth)};
            if(regionOf.has(tile))regionOf.set(part,regionOf.get(tile));
            sections.push(part);
        }
        mobileDetailTiles.set(tile,sections);
    }
    return mobileDetailTiles.get(tile);
}
function selectDistrictTiles(scene,step,margin=compactMobile?0:Math.max(24,pixelMargin()+2),focus=target){
    const sy=span/2,sx=sy*canvas.clientWidth/canvas.clientHeight;
    // Add a margin so a short drag can use already resident full-detail geometry.
    const projection=matrix(az,pitch,focus,sx+margin,sy+margin,scene.size*2);
    const radius=sx+margin+(sy+margin+Math.max(Math.abs(focus[1]-(scene.minY??0)),Math.abs(focus[1]-(scene.maxY??256))))/Math.sin(pitch)+16;
    const candidates=scene.wide?.[step]??(radius>scene.size?allTiles(scene):tilesNear(scene,focus[0]+scene.x,focus[2]+scene.z,radius,radius));
    let visible=candidates.filter(t=>inView(tileBounds(t,scene),projection));
    if(compactMobile&&step===1)visible=visible.flatMap(detailSections).filter(t=>inView(tileBounds(t,scene),projection));
    const selection=visible.map(tile=>({
        tile,step,key:tile.x+','+tile.z+':'+step+':'+(tile.regionId??tile.files[Math.abs(step)])+(step>1&&!Number(el('detail').value)?':grid':'')+(tile.liveVersion??'')+(step>1?tile.neighborKey??'':''),scene
    })).sort((a,b)=>Math.hypot(a.tile.x+a.tile.width/2-scene.x-focus[0],a.tile.z+a.tile.depth/2-scene.z-focus[2])-
                     Math.hypot(b.tile.x+b.tile.width/2-scene.x-focus[0],b.tile.z+b.tile.depth/2-scene.z-focus[2]));
    if(step<=1&&!captureDate&&!timelineBusy&&previewCells.length){
        for(const item of selection){
            const {x,z,width,depth}=item.tile;
            const edits=[];
            for(const [a,y,b,m,f,v] of previewCells)
                if(a>=x&&a<x+width&&b>=z&&b<z+depth)edits.push([a-x,y,b-z,m,f,v]);
            if(edits.length){
                item.edits=edits;
                item.key+=':preview:'+JSON.stringify(edits);
            }
        }
    }
    return selection;
}
function tileBounds(t,scene){
    const pad=t.section?10:2;
    const radius=[t.width/2+pad,(t.ymax-t.ymin)/2+pad,t.depth/2+pad];
    return {radius,center:[t.x-scene.x+t.width/2,(t.ymax+t.ymin)/2,t.z-scene.z+t.depth/2]};
}
let lastTilePaint=-Infinity,displayedTiles=new Set();
// Repainting hundreds of finished tiles per progress update can stall
// the GPU upload queue. Always draw the first and last frame immediately.
function paintInterval(){
    if(moving)return 32;
    if(performance.now()-lastInteraction<1000)return 64;
    return data.regions&&tileBytes>192*1024*1024?180:100;
}
// Fit the light to terrain along the viewing ray. At low pitch the camera
// target can be hundreds of blocks away from the ground under screen center.
function fitShadow(parts,projection,sx,sy){
    let low=Infinity,high=-Infinity;
    for(const {bounds} of parts){
        if(!inView(bounds,projection))continue;
        low=Math.min(low,bounds.center[1]-bounds.radius[1]);
        high=Math.max(high,bounds.center[1]+bounds.radius[1]);
    }
    if(low>high)low=high=target[1];
    const y=(low+high)/2,d=(y-target[1])/Math.tan(pitch);
    const center=[target[0]+Math.sin(az)*d,y,target[2]+Math.cos(az)*d];
    const extent=Math.hypot(sx,sy/Math.sin(pitch))+(high-low)/2/Math.sin(pitch);
    return {center,radius:Math.max(128,span*2,Math.ceil(extent+8))};
}
function showDistrictTiles(){
    if(!mesh?.parts)mesh={parts:[],sunDirty:true};
    const previous=mesh.parts;
    const previousByTile=new Map(previous.map(p=>[p.tile,p]));
    const available=new Set(wantedKeys);
    mesh.parts=wantedTiles.map(t=>tileMeshes.get(t.key)??previousByTile.get(t.tile)).filter(Boolean);
    displayedTiles=new Set(mesh.parts.map(p=>p.tile));
    const stamp=performance.now();
    for(const part of mesh.parts){part.lastUsed=stamp;available.add(part.key)}
    // Never retain superseded provisional GPU buffers in the navigation cache.
    for(const part of previous)if(part.preview&&!available.has(part.key)&&tileMeshes.get(part.key)===part){
        releaseMesh(part);tileMeshes.delete(part.key);tileBytes-=part.bytes;
    }
    if(tileMeshes.size>mesh.parts.length&&(compactMobile||tileBytes>192*1024*1024)){
        for(const item of [...tileMeshes.values()].sort((a,b)=>a.lastUsed-b.lastUsed)){
            if(available.has(item.key))continue;
            releaseMesh(item);tileMeshes.delete(item.key);tileBytes-=item.bytes;
            if(!compactMobile&&tileBytes<=160*1024*1024)break;
        }
    }
    if(previous.length!==mesh.parts.length||previous.some((p,i)=>p!==mesh.parts[i])){
        mesh.sunDirty=true;

    }
    statusBox.hidden=stagingCapture||mesh.parts.length>0||!wantedTiles.length;
    const now=performance.now();
    if(!previous.length||moving||!loadingKey||now-lastTilePaint>=paintInterval()){
        lastTilePaint=now;requestDraw();
    }
}
async function loadDistrictView(scene){
    const step=desiredStep();
    const pages=viewPages(scene,step);
    if(pages){
        await pages;
        if(active!==scene||desiredStep()!==step)return;
        return loadDistrictView(scene);
    }
    await loadDistrictTiles(scene,step);
    if(active===scene&&coverageStep===step&&!moving&&!loadingKey){
        coverageStep=0;
        return loadDistrictView(scene);
    }
}
function cancelTileBuild(){
    for(const worker of districtWorkers.splice(0))worker.terminate();
    if(!buildingTile)return;
    buildingTile.cancelled=true;
    for(const finish of buildingTile.pending.values())finish(null);
    buildingTile=null;
}
async function loadDistrictTiles(scene,step){
    const autoGrid=step>1&&!Number(el('detail').value);
    const selected=coverageStep?selectDistrictTiles(scene,step,0):selectDistrictTiles(scene,step);
    const key=step+':'+selected.map(t=>t.key).sort().join('/');
    if(key!==loadingKey && (loadingKey||key!==loadedKey)){
        if(data.regions&&!moving)streamRegions(selected);
        hintGeometry(selected,step,autoGrid);
        planMeshes(selected,step,autoGrid,data.catalogFiles);
        wantedTiles=selected;wantedKeys=new Set(selected.map(t=>t.key));
        tileStream?.retain(wantedKeys,step);loadingKey=key;activeStep=step;showDistrictTiles();
    }
    if(buildingTile && (buildingTile.step!==step||buildingTile.autoGrid!==autoGrid||buildingTile.catalog!==data.catalogFiles))cancelTileBuild();
    if(buildingTile)return buildingTile.promise;
    if(!loadingKey)return;
    const cores=navigator.hardwareConcurrency??2;
    const count=compactMobile||cores<4||(navigator.deviceMemory??4)<4||!data.catalogFiles?1:
        (data.regions||data.staticDemo)&&cores>=8&&(navigator.deviceMemory??4)>=8?4:2;
    // A fully cached view needs no meshing workers or model catalog copies.
    function startWorkers(){
        if(districtWorkers.length)return;
        const code=[originalMember,packReader,catalogBuffer,decode,appearance,packMesh,packOverview,stitch,previewRows,districtWorker].map(f=>f.toString()).join('\n')+'\nlet readPack;districtWorker();';
        const url=URL.createObjectURL(new Blob([code],{type:'text/javascript'}));
        for(let i=0;i<count;i++){
            const worker=new Worker(url);
            const channel=data.packed?new MessageChannel():null;
            if(channel)channel.port1.onmessage=async({data:url,ports:[reply]})=>{
                try{
                    if(Array.isArray(url.keys)){
                        reply.postMessage(await Promise.all(url.keys.map(k=>modelPart(k).catch(()=>null))));
                        return;
                    }
                    reply.postMessage(await (/#\d+$/.test(url)?readPack.member(url):readPack(url)))
                }catch(error){reply.postMessage({error:String(error)})}
                finally{reply.close()}
            };
            worker.postMessage({port:channel?.port2,catalog:{materials:data.materials??[],images:{length:data.images.length},compactMobile,budget:(compactMobile?1.5:20)*1024*1024/count,
                files:data.catalogFiles?{parts:!!data.modelParts,grid:!!data.gridMaterials,billboards:data.catalogFiles.billboards,pageSize:data.catalogFiles.pageSize,pages:data.catalogFiles.pages.map(name=>new URL(name,document.baseURI).href)}:null}},channel?[channel.port2]:[]);
            districtWorkers.push(worker);
        }
        URL.revokeObjectURL(url);
    }
    const task={step,autoGrid,catalog:data.catalogFiles,cancelled:false,pending:new Map()};
    buildingTile=task;
    const inFlight=new Set();
    async function run(lane){
        let region,worker,detailFile;
        if(lane===count-1&&count>1&&step===1&&sharedMeshes.size)
            await Promise.all(wantedTiles.slice(0,18).map(t=>t.hash));
        while(!task.cancelled){
            const missing=t=>!tileMeshes.has(t.key)&&!inFlight.has(t.key);
            // Finish a nearby region while its decoded neighbors are still hot.
            // Keep the display list in its original camera and transparency order.
            const candidate=t=>missing(t)&&!displayedTiles.has(t.tile);
            const follow=test=>!moving&&(step>1?
                region!=null&&wantedTiles.find(t=>t.tile.regionId===region&&test(t)):
                detailFile&&wantedTiles.find(t=>t.tile.files[1]===detailFile&&test(t)));
            const cold=lane===count-1&&count>1&&step===1&&wantedTiles.find(t=>t.cold&&missing(t));
            const next=cold||(coverageStep&&(follow(candidate)||wantedTiles.find(candidate)))||follow(missing)||wantedTiles.find(missing);
            if(!next)return;
            const {tile,scene,key}=next;
            region=tile.regionId;
            detailFile=tile.section&&typeof tile.files[1]==='string'?tile.files[1]:null;
            inFlight.add(key);
            try{
                const files=t=>t.wide?{[step]:new URL(t.files[step],document.baseURI).href}:({structure:t.files.structure&&new URL(t.files.structure,document.baseURI).href,1:new URL(t.files[1],document.baseURI).href,[step]:new URL(t.files[Math.abs(step)],document.baseURI).href});
                const adjacent=tileNeighbors(scene,tile,step);
                const obsolete=()=>task.cancelled||!wantedKeys.has(key);
                // Projected region and tile hashes suffice for a hit. No model,
                // neighbor grid or region payload is needed until a miss.
                let identifier;
                if(next.plan&&sharedMeshes.size){
                    await next.plan();
                    identifier=next.identifier;
                }else if(!tile.wide&&!next.edits){
                    identifier=await meshKey(scene,[tile,...adjacent],step,autoGrid,task.catalog).catch(()=>null);
                }
                if(obsolete())continue;
                let pack=await readMesh(identifier,next.geometry);
                if(obsolete())continue;
                const fresh=!pack;
                if(fresh){
                    // A fast wheel gesture can pass through dozens of cold
                    // peripheral tiles. Give the next step a chance to cancel
                    // before requesting their potentially large model packs.
                    while(step===1&&moving&&previousZoom&&sharedMeshes.size&&
                        !wantedTiles.slice(0,3).some(t=>t.key===key)){
                        const delay=85-(performance.now()-previousZoom);
                        if(delay<=0)break;
                        await new Promise(done=>setTimeout(done,delay));
                        if(obsolete())break;
                    }
                    if(obsolete())continue;
                    if(data.regions&&!tile.wide){
                        await Promise.all([tile,...adjacent].map(loadRegion));
                        if(obsolete())continue;
                    }
                    const neighbors=adjacent.map(n=>({x:n.x,z:n.z,width:n.width,depth:n.depth,files:files(n)}));
                    const inputs=[{...tile,files:files(tile),fullStructure:!!tile.files.structure&&originalMember(tile.files.structure)===originalMember(tile.files[1])},...neighbors];
                    if((data.regions||data.staticDemo)&&!compactMobile&&step>1&&!tile.wide){
                        await Promise.all(inputs.map(async t=>{t.grid=(await sharedGrid(t.files[step])).buffer}));
                        if(obsolete())continue;
                    }
                    startWorkers();
                    worker=districtWorkers[lane];
                    pack=await new Promise((resolve,reject)=>{
                        task.pending.set(worker,resolve);
                        worker.onmessage=({data})=>data.error?reject(Error(data.error)):resolve(data);
                        worker.onerror=e=>reject(Error(e.message));
                        worker.postMessage({tile:inputs[0],edits:next.edits,dx:tile.x-scene.x-(tile.section?.[0]??0),dz:tile.z-scene.z-(tile.section?.[1]??0),step,neighbors,autoGrid});
                    });
                }
                if(obsolete())continue;
                const bytes=pack.table?pack.table.byteLength/(pack.halfTable?2:1)+pack.placements.byteLength+2*pack.blended.byteLength+pack.points.byteLength:(pack.rect?.byteLength??0)+pack.all.byteLength+3*pack.centers.byteLength+pack.groups.reduce((n,g)=>n+g.offsets.byteLength,0);
                const part=pack.table?uploadOverview(pack):await uploadTile(pack,obsolete,task.catalog);
                if(!part)continue;
                if(obsolete()){releaseMesh(part);continue}
                part.rails=uploadRails(pack.rails??[]);
                if(fresh&&identifier)rememberMesh(identifier,pack);
                Object.assign(part,{tile,key,preview:!!next.edits,bytes:bytes-(part.shared??0)+part.rails.reduce((n,g)=>n+48*g.count,0),bounds:tileBounds(tile,scene)});
                tileMeshes.set(key,part);tileBytes+=part.bytes;
                if(next.edits)showDistrictTiles();
                if(!mesh?.parts?.length||performance.now()-lastTilePaint>=paintInterval())showDistrictTiles();
            }finally{task.pending.delete(worker);inFlight.delete(key)}
        }
    }
    task.promise=(async()=>{
        do{
            const results=await Promise.allSettled(Array.from({length:count},(_,lane)=>run(lane)));
            if(task.cancelled)return;
            const failed=results.find(r=>r.status==='rejected');if(failed)throw failed.reason;
        }while(wantedTiles.some(t=>!tileMeshes.has(t.key)));
        loadedKey=loadingKey;loadingKey='';showDistrictTiles();requestDraw();idleNeighbors();
    })();
    try{await task.promise}catch(error){if(!task.cancelled){loadingKey='';loadedKey='';throw error}}finally{if(buildingTile===task)buildingTile=null}
}

let loadedKey='',loadingKey='';
async function loadScene(keepCamera=false){
    if(data.seedMode){if(active)queueSeedChunks();return}
    const scene=data.scenes[+area.value];
    if(!keepCamera){
        active=scene;activeStep=0;coverageStep=0;
        updateDetailOptions(scene);
        if(el('dimension-name'))el('dimension-name').textContent=scene.dimension?scene.name:'Overworld';loadedKey='';
        releaseMesh(mesh);mesh=null;
        reset();
        const query=mapParams();
        if(scene.tiles&&query.has('x')&&query.has('z')){
            const x=Number(query.get('x')),z=Number(query.get('z'));
            const y=Number(query.get('y')??scene.height);
            const requestedSpan=Number(query.get('span')??scene.focusSpan);
            const heading=Number(query.get('az')??45),inclination=Number(query.get('pitch')??30);
            if([x,y,z,requestedSpan,heading,inclination].every(Number.isFinite)){
                const worldX=scene.predict?clamp(x,-29999984,29999984)-scene.x:clamp(x-scene.x,0,scene.size);
                const worldZ=scene.predict?clamp(z,-29999984,29999984)-scene.z:clamp(z-scene.z,0,scene.size);
                target=[worldX,clamp(y,scene.minY??0,scene.maxY??256),worldZ];
                span=clamp(requestedSpan,3,scene.size*3);
                az=radians(heading%360);pitch=radians(clamp(inclination,12,85));
            }
        }

        if(active!==scene||moving)return;
    }
    // Live desktop grids can load directly, without a second terrain pass.
    // Keep progressive coverage at closer zooms and on memory-limited devices.
    const previewBelow=compactMobile?8:(data.regions||data.staticDemo?2:4);
    const openingPages=viewPages(scene,targetStep())?.catch(()=>{}); // overlap the cache lookup
    let cachedCenter=false;
    if(!mesh&&!keepCamera&&meshReady){
        await meshReady;
        if((meshKeys?.size||sharedMeshes.size)&&span>=128&&targetStep()===1){
            await openingPages;
            if(active!==scene||moving)return;
            const center=selectDistrictTiles(scene,1,0)[0]?.tile;
            const key=center&&await meshKey(scene,[center],1,false,data.catalogFiles).catch(()=>null);
            cachedCenter=meshKeys?.has(key)||sharedMeshes.has(key);
        }
        if(active!==scene||moving)return;
    }
    // Only add a coarse opening pass to the newly expanded desktop range.
    // showDistrictTiles keeps each preview tile until its replacement arrives.
    const final=targetStep();
    const widePreview=!compactMobile&&final===4&&groundArea()>14500000;
    if(!mesh&&!cachedCenter&&data.packed&&span>=128&&!Number(detailMenu.value)&&
       (final<previewBelow||widePreview)&&levelFiles(scene)[8])coverageStep=8;
    if(active.tiles&&window.maimapDistrict)window.maimapDistrict.update();
    const step=desiredStep();
    const tiles=scene.tiles;
    if(tiles)return loadDistrictView(scene);
    const key=step+':'+area.value;
    if(keepCamera && (loadingKey===key || (!loadingKey && loadedKey===key)))return;
    const id=++selection;loadingKey=key;
    if(!mesh){statusBox.hidden=false;statusBox.textContent='Opening '+scene.name+'…'}
    try{
        const rows=await decode(scene,step);
        if(id!==selection)return;
        if(moving){loadingKey='';return}
        releaseMesh(mesh);
        mesh=makeMesh(rows);
        activeStep=step;loadedKey=key;loadingKey='';statusBox.hidden=true;requestDraw();
    }catch(e){if(id===selection){loadingKey='';throw e}}
}
// A fast wheel gesture crossing the last grid level usually continues to
// block detail. Speculate only on the two nearest already-published meshes.
let previousZoom=0;
function predictDetail(f,final){
    const now=performance.now(),rapid=now-previousZoom<110;
    previousZoom=f<1?now:0;
    if(!rapid||f>=1||final!==2||!tileStream?.available()||!meshDB||!sharedMeshes.size||
       span*f*f*f>canvas.clientHeight/1.75||!data.catalogFiles)return;
    const scene=active;
    for(const item of selectDistrictTiles(scene,1,0).slice(0,2)){
        if(tileMeshes.has(item.key))continue;
        meshKey(scene,[item.tile],1,false,data.catalogFiles).then(id=>{
            if(scene===active&&previousZoom===now&&sharedMeshes.has(id)&&!meshKeys?.has(id))
                tileStream.ask(id,item.key,true);
        }).catch(()=>{});
    }
}
function zoom(f){
    if(!active)return;
    const maxSpan=data.publicVanilla?Math.max(3072,canvas.clientHeight*32):active.size*(active.tiles?3:24);
    span=clamp(span*f,3,maxSpan);
    interact();
    if(active.tiles){
        const final=targetStep(),auto=!Number(el('detail').value);
        if(f<=1||!auto||!selectDistrictTiles(active,final,0).some(t=>!tileMeshes.has(t.key)))coverageStep=0;
        else{
            // Even if this wheel tick stays inside the original detail tier, stop
            // building close-ups until all currently visible terrain is represented.
            const grids=levelFiles(active);
            if(active.wide?.[final])coverageStep=0;
            else coverageStep=grids[16]&&final===16?16:grids[8]?8:grids[4]?4:grids[2]?2:0;
        }
        if(coverageStep||active.wide?.[final]||desiredStep()!==activeStep||(final===1&&f<1&&loadingKey))loadDistrictView(active).catch(fail);
        if(auto&&tileStream)predictDetail(f,final);
    }else loadScene(true).catch(fail);
}
// Warm compressed published meshes only. Speculation never builds a mesh,
// requests server work, starts a model download or allocates GPU buffers.
let lastPan=0,velocityX=0,velocityZ=0,nextPrediction=0,idlePrediction;
function predictNeighbors(ahead){
    const scene=active,step=activeStep;
    if(!scene?.tiles||document.hidden||compactMobile||navigator.connection?.saveData||!meshDB||!sharedMeshes.size||
       !data.catalogFiles||captureDate||coverageStep||loadingKey||step<1||step>4||
       !(data.staticDemo||tileStream?.available())||scene.wide?.[step])return;
    const stamp=lastInteraction,auto=step>1&&!Number(el('detail').value);
    const dt=ahead?Math.min(180,192/(Math.hypot(velocityX,velocityZ)||1)):0;
    const focus=[target[0]+velocityX*dt,target[1],target[2]+velocityZ*dt];
    const nearby=selectDistrictTiles(scene,step,ahead?32:96,focus)
        .filter(t=>!wantedKeys.has(t.key)&&!tileMeshes.has(t.key)).slice(0,6);
    let remaining=data.staticDemo?1:2;
    for(const {tile,key} of nearby){
        meshKey(scene,[tile,...tileNeighbors(scene,tile,step)],step,auto,data.catalogFiles).then(id=>{
            if(!remaining||active!==scene||stamp!==lastInteraction||step!==activeStep||loadingKey||
               !sharedMeshes.has(id)||meshKeys?.has(id)||tileStream?.has(id)||wantedKeys.has(key))return;
            remaining--;
            if(data.staticDemo)readPack(data.meshes[id]).catch(()=>{});
            else tileStream.ask(id,key,true);
        }).catch(()=>{});
    }
}
function idleNeighbors(){
    clearTimeout(idlePrediction);
    if(!moving&&!compactMobile)idlePrediction=setTimeout(()=>{if(!moving)predictNeighbors(false)},450);
}
function pan(dx,dy){
    if(el("player-follow").value)el("player-follow").value="";
    const scale=span/canvas.clientHeight;
    const x=target[0],z=target[2];
    target[0]+=scale*(-dx*Math.cos(az)-dy*Math.sin(az)/Math.sin(pitch));
    target[2]+=scale*(dx*Math.sin(az)-dy*Math.cos(az)/Math.sin(pitch));
    const now=performance.now(),dt=now-lastPan;
    velocityX=dt>120?0:velocityX*.55+.45*(target[0]-x)/Math.max(8,dt);
    velocityZ=dt>120?0:velocityZ*.55+.45*(target[2]-z)/Math.max(8,dt);
    lastPan=now;
    if(!compactMobile&&now>=nextPrediction&&Math.hypot(velocityX,velocityZ)>.06){
        nextPrediction=now+140;
        requestAnimationFrame(()=>{if(moving&&performance.now()-lastPan<100)predictNeighbors(true)});
    }
}
// The 1-pixel pass uses the visible geometry,
// including cutouts and translucent surfaces, without retaining a CPU mesh.
let pickBuffer, orbitAnchor;
function surfaceDepth(center){
    if(stagingCapture||!mesh)return null;
    if(!pickBuffer){
        pickBuffer=gl.createFramebuffer();
        gl.bindFramebuffer(gl.FRAMEBUFFER,pickBuffer);
        for(const [attachment,format] of [[gl.COLOR_ATTACHMENT0,gl.RGBA8],[gl.DEPTH_ATTACHMENT,gl.DEPTH_COMPONENT24]]){
            const buffer=gl.createRenderbuffer();
            gl.bindRenderbuffer(gl.RENDERBUFFER,buffer);gl.renderbufferStorage(gl.RENDERBUFFER,format,1,1);
            gl.framebufferRenderbuffer(gl.FRAMEBUFFER,attachment,gl.RENDERBUFFER,buffer);
        }
        gl.bindRenderbuffer(gl.RENDERBUFFER,null);
    }else gl.bindFramebuffer(gl.FRAMEBUFFER,pickBuffer);
    const height=Math.max(Math.abs(center[1]-(active.minY??-64)),Math.abs(center[1]-(active.maxY??320)));
    const reach=Math.max(600,(height+128)/Math.sin(pitch)),radius=span/(2*canvas.clientHeight);
    const projection=matrix(az,pitch,center,radius,radius,reach);
    const pixel=new Uint8Array(4);
    gl.viewport(0,0,1,1);gl.enable(gl.DEPTH_TEST);gl.depthMask(true);gl.disable(gl.BLEND);
    gl.disable(gl.DITHER);gl.clearColor(0,0,0,0);gl.clear(gl.COLOR_BUFFER_BIT|gl.DEPTH_BUFFER_BIT);
    gl.uniformMatrix4fv(uniforms.camera,false,projection);gl.uniform1i(uniforms.pickPass,1);
    try{
        for(const [model,texture] of [[mesh,atlas],...(generatedLayer?[[generatedLayer.mesh,generatedLayer.atlas]]:[])]){
            gl.activeTexture(gl.TEXTURE0);gl.bindTexture(gl.TEXTURE_2D_ARRAY,texture);
            gl.uniform1f(uniforms.atlasGrid,atlasGrids.get(texture));
            if(!model.parts)gl.bindVertexArray(model.vao);
            drawSolid(model,projection);drawTranslucent(model,projection,true);
        }
        gl.readPixels(0,0,1,1,gl.RGBA,gl.UNSIGNED_BYTE,pixel);
    }finally{
        gl.uniform1i(uniforms.pickPass,0);gl.bindFramebuffer(gl.FRAMEBUFFER,null);
        gl.viewport(0,0,canvas.width,canvas.height);gl.enable(gl.DITHER);
    }
    const distance=(pixel[0]*65536+pixel[1]*256+pixel[2])/16777215;
    return pixel[3]?(1-2*distance)*reach:null;
}
function beginOrbit(pointer,x,y,requireHit=false){
    const bounds=canvas.getBoundingClientRect(),scale=span/bounds.height;
    const u=(x-bounds.left-bounds.width/2)*scale,v=(bounds.top+bounds.height/2-y)*scale;
    const a=Math.sin(az),b=Math.cos(az),s=Math.sin(pitch),c=Math.cos(pitch);
    const center=[target[0]+b*u-a*s*v,target[1]+c*v,target[2]-a*u-b*s*v];
    const hit=surfaceDepth(center);
    if(requireHit&&hit===null)return null;
    const distance=hit??(-v*c/s);
    return {pointer,u,v,point:[center[0]+a*c*distance,center[1]+s*distance,center[2]+b*c*distance]};
}
function orbit(dx,dy,anchor){
    az-=dx*.006;pitch=clamp(pitch+dy*.005,radians(12),radians(85));
    const [x,y,z]=anchor.point,a=Math.sin(az),b=Math.cos(az);
    // Solve the camera translation for the original screen offsets at this heading.
    const along=((y-target[1])*Math.cos(pitch)-anchor.v)/Math.sin(pitch);
    target[0]=x-b*anchor.u-a*along;
    target[2]=z+a*anchor.u-b*along;
}

const pointers=new Map();
// Reuse orbit picking, throttling synchronous GPU reads during pointer motion.
let cursor=null,cursorTimer=0,lastPick=0,cursorLabel='';
const biomePages=new Map();
let biomeTimer,biomeRequest,biomePoint;
function hoverBiome(x,y,z){
    if(!canFollowSun)return;
    const key=(x>>4)+'/'+(z>>4),page=biomePages.get(key);
    biomePoint={x,y,z,key};
    if(page&&page.expires>performance.now()){
        const v=page.value;
        const id=v.columns?.[(z&15)*16+(x&15)]??v[y>>4]?.[((y&15)>>2)*16+((z&15)>>2)*4+((x&15)>>2)];
        if(id)cursorLabel+='   ·   '+id.split(':').pop().replace(/_/g,' ').replace(/\b[a-z]/g,c=>c.toUpperCase());
        return;
    }
    if(biomeRequest===key)return;
    clearTimeout(biomeTimer);
    biomeTimer=setTimeout(async()=>{
        if(!cursor||moving||biomePoint?.key!==key)return;
        biomeRequest=key;
        try{
            const response=await fetch('biomes/'+key,{signal:AbortSignal.timeout(3000)});
            if(!response.ok)return;
            const value=await response.json();
            if(biomePages.size>=64)biomePages.delete(biomePages.keys().next().value);
            biomePages.set(key,{value,expires:performance.now()+60000});
            if(cursor&&biomePoint?.key===key&&!moving){
                hoverBiome(biomePoint.x,biomePoint.y,biomePoint.z);showCoords();
            }
        }catch{}finally{if(biomeRequest===key)biomeRequest=null}
    },100);
}
function showCoords(){
    if(!active||!target)return;
    const coords=el('coords'),label=cursorLabel||'Center X '+Math.round(active.x+target[0])+'   /   Z '+Math.round(active.z+target[2]);
    if(coords.textContent!==label)coords.textContent=label;
}
function queueCursor(){
    if(!cursor||cursorTimer||moving||pointers.size||loadingKey||!mesh)return;
    cursorTimer=setTimeout(()=>{
        cursorTimer=0;
        if(!cursor||!active||!mesh||moving||loadingKey||pointers.size||document.hidden)return;
        lastPick=performance.now();
        const hit=beginOrbit(null,...cursor,true);
        biomePoint=null;
        cursorLabel='No terrain';
        if(hit){
            // Step just inside the face so a block's upper face gives its own Y.
            const [x,y,z]=hit.point,d=.005*Math.cos(pitch);
            const bx=Math.floor(active.x+x-d*Math.sin(az)),by=Math.floor(y-.005*Math.sin(pitch)),bz=Math.floor(active.z+z-d*Math.cos(az));
            cursorLabel=(activeStep===1&&!coverageStep?'Block ':'≈ ')+'X '+bx+'   Y '+by+'   Z '+bz;
            hoverBiome(bx,by,bz);
        }
        showCoords();
    },Math.max(0,90+lastPick-performance.now()));
}
canvas.addEventListener('pointermove',e=>{
    if(e.pointerType!=='touch'){cursor=[e.clientX,e.clientY];queueCursor()}
});
canvas.addEventListener('pointerleave',()=>{cursor=null;cursorLabel='';showCoords()});

canvas.onpointerdown=e=>{
    canvas.setPointerCapture(e.pointerId);pointers.set(e.pointerId,[e.clientX,e.clientY]);
    orbitAnchor=active&&pointers.size===1&&(e.button===2||e.shiftKey)?beginOrbit(e.pointerId,e.clientX,e.clientY):null;
};
canvas.onpointerup=canvas.onpointercancel=canvas.onlostpointercapture=e=>{
    if(orbitAnchor?.pointer===e.pointerId)orbitAnchor=null;
    if(!pointers.delete(e.pointerId)||pointers.size||!moving)return;
    clearTimeout(settleTimer);
    settleTimer=setTimeout(settle,80);
};
canvas.onpointermove=e=>{
    if(!active||!pointers.has(e.pointerId))return;
    const before=[...pointers.values()], prev=pointers.get(e.pointerId),dx=e.clientX-prev[0],dy=e.clientY-prev[1];
    pointers.set(e.pointerId,[e.clientX,e.clientY]);
    if(pointers.size===2){const after=[...pointers.values()],dist=p=>Math.hypot(p[1][0]-p[0][0],p[1][1]-p[0][1]);
        zoom(Math.max(1,dist(before))/Math.max(1,dist(after)));pan(dx/2,dy/2)
    }else if(e.shiftKey||e.buttons===2){
        orbitAnchor??=beginOrbit(e.pointerId,...prev);orbit(dx,dy,orbitAnchor);
    }else{orbitAnchor=null;pan(dx,dy)}
    interact();
};
canvas.oncontextmenu=e=>e.preventDefault();canvas.addEventListener('wheel',e=>{e.preventDefault();zoom(Math.exp(clamp(e.deltaY,-150,150)*.002))},{passive:false});
el('plus').onclick=()=>zoom(.75);el('minus').onclick=()=>zoom(1/.75);
const detailMenu=el('detail');
function updateDetailOptions(scene,value=detailMenu.value){
    while(detailMenu.options.length&&Number(detailMenu.options[detailMenu.options.length-1].value)>8)
        detailMenu.remove(detailMenu.options.length-1);
    for(const step of [16,32,64,128,256]){
        if(scene.wide?.[step]?.length||levelFiles(scene)[step])
            detailMenu.add(new Option(step+'-block grid',String(step)));
    }
    detailMenu.value=value;
    if(detailMenu.selectedIndex<0)detailMenu.value='0';
}
detailMenu.onchange=()=>{coverageStep=0;syncCameraUrl();loadScene(true).catch(fail)};
function setOrientation(angle,tilt){
    if(!active)return;
    az=angle;pitch=tilt;
    interact();
}
el('iso').onclick=()=>setOrientation(radians(45),radians(30));
el('left').onclick=()=>setOrientation(az-radians(90),pitch);
el('right').onclick=()=>setOrientation(az+radians(90),pitch);
el('render-chunk').hidden=location.protocol==='file:'||!data.scenes.some(s=>s.tiles&&s.predict);
el('render-chunk').onclick=()=>{
    if(active&&window.maimapDistrict)window.maimapDistrict.open();
};
const mapMenu=el('map-menu'),tools=el('map-tools');
const helpButton=el('help-button'),helpPanel=el('help-panel');
function showHelp(open){
    if(open){closeTools();el('places').open=false}
    helpPanel.hidden=!open;
    if(open)helpPanel.scrollTop=0;
    helpButton.setAttribute('aria-expanded',String(open));
}
helpButton.onclick=()=>showHelp(helpPanel.hidden);
function closeTools(){
    mapMenu.setAttribute('aria-expanded','false');
    for(const panel of tools.querySelectorAll('details[open]'))panel.open=false;
}
mapMenu.onclick=()=>{
    if(mapMenu.getAttribute('aria-expanded')==='true')closeTools();
    else{showHelp(false);el('places').open=false;mapMenu.setAttribute('aria-expanded','true')}
};
for(const panel of tools.querySelectorAll('details'))panel.ontoggle=()=>{
    if(panel.open)for(const other of tools.querySelectorAll('details[open]'))if(other!==panel)other.open=false;
};
document.addEventListener('pointerdown',e=>{
    if(!helpPanel.hidden&&!el('map-help').contains(e.target))showHelp(false);
    if(!tools.contains(e.target)&&!mapMenu.contains(e.target))closeTools();
});
const heldKeys=new Set();
let keyFrame=0,lastKeyTime=0;
function moveKeys(now){
    keyFrame=0;
    if(!heldKeys.size||!active)return;
    const dt=Math.min(50,now-lastKeyTime);lastKeyTime=now;
    const down=(...keys)=>Number(keys.some(k=>heldKeys.has(k)));
    const x=down('arrowleft','a')-down('arrowright','d');
    const y=down('arrowup','w')-down('arrowdown','s');
    const scale=canvas.clientHeight*dt*.00068/Math.max(1,Math.hypot(x,y));
    if(x||y)pan(x*scale,y*scale);
    const tilt=down('pageup')-down('pagedown');
    if(tilt)pitch=clamp(pitch+tilt*dt*.00075,radians(12),radians(85));
    interact();
    keyFrame=requestAnimationFrame(moveKeys);
}
window.addEventListener('keydown',e=>{
    if(stagingCapture||pinEditor.open)return;
    if(e.key==='Escape'){
        if(!helpPanel.hidden){showHelp(false);helpButton.focus()}
        closeTools();heldKeys.clear();return;
    }
    if(!helpPanel.hidden&&el('map-help').contains(e.target))return;
    if(!active||pointers.size||e.defaultPrevented||e.ctrlKey||e.metaKey||e.altKey||e.target.isContentEditable||
       e.target.closest?.('input,textarea,select,[role="textbox"]'))return;
    const k=e.key.toLowerCase();
    if(['arrowup','arrowdown','arrowleft','arrowright','w','a','s','d','pageup','pagedown'].includes(k)){
        if(!heldKeys.size){
            lastKeyTime=performance.now()-24;
            heldKeys.add(k);
            if(!keyFrame)moveKeys(performance.now());
        }else heldKeys.add(k);
    }else if(['+','=','-','q','e','i'].includes(k)){
        if(!e.repeat||'+=-'.includes(k))el(({'+':'plus','=':'plus','-':'minus',q:'left',e:'right',i:'iso'})[k]).click();
    }else return;
    e.preventDefault();
});
window.addEventListener('keyup',e=>heldKeys.delete(e.key.toLowerCase()));
window.addEventListener('blur',()=>heldKeys.clear());
window.addEventListener('focusin',()=>heldKeys.clear());
let sunBearing=225,sunAltitude=49,sunVisible=true,serverClock=null,clockPoll,clockAnimation,clockGeneration=0;
function setSun(bearing,altitude,visible){
    if(Math.abs(sunBearing-bearing)<.15&&Math.abs(sunAltitude-altitude)<.15&&sunVisible===visible)return;
    sunBearing=bearing;sunAltitude=altitude;sunVisible=visible;
    if(mesh)mesh.sunDirty=true;requestDraw();
}
function manualSun(){
    const bearing=+el('sun-bearing').value,altitude=+el('sun-alt').value;
    el('sun-bearing-value').textContent=bearing+'°';el('sun-alt-value').textContent=altitude+'°';
    setSun(bearing,altitude,true);
}
function clockPhase(c,now){
    const seconds=Math.max(0,(now-c.anchor)/1000);
    return c.angle+seconds*c.rate+c.correction*Math.min(1,seconds/30);
}
function displayServerSun(){
    if(moving||pointers.size)return;
    const c=serverClock,now=performance.now();
    if(!el('sun-follow').checked)return;
    if(!c||now-c.received>75000){
        manualSun();el('sun-status').textContent='Waiting for server · manual sun';return;
    }
    const angle=clockPhase(c,now)*Math.PI*2,altitude=Math.asin(Math.cos(angle))*180/Math.PI;
    const bearing=Math.sin(angle)<0?90:270;
    const visible=c.sky&&altitude>0;
    if(visible!==sunVisible||bearing!==sunBearing||Math.abs(altitude-sunAltitude)>=.65)
        setSun(bearing,altitude,visible);
    el('sun-bearing-value').textContent=bearing+'°';el('sun-alt-value').textContent=Math.round(altitude)+'°';
    el('sun-status').textContent=!c.sky?'Dimension has no skylight':altitude<=0?'Server sun below horizon':now-c.received>40000?'Coasting on last server sample':'Following server sun';
}
async function syncServerClock(generation){
    const dimension=active?.dimension??0,started=performance.now();
    try{
        const res=await fetch('clock.json?dimension='+dimension,{cache:'no-store',signal:AbortSignal.timeout(5000)});
        if(!res.ok)return;
        const s=await res.json(),now=performance.now();
        if(clockGeneration!==generation||dimension!==(active?.dimension??0))return;
        if(!s.connected)return; // Keep the last sample through a short stall.
        if(![s.angle,s.turnsPerSecond,s.ageMs].every(Number.isFinite)||s.dimension!==dimension)return;
        const rate=s.turnsPerSecond,angle=s.angle+rate*(s.ageMs+(now-started)/2)/1000;
        const old=serverClock,prior=old?clockPhase(old,now):angle;
        let error=angle-prior;error-=Math.floor(error+.5);
        const smooth=old&&old.session===s.session&&old.revision===s.revision&&rate!==0&&Math.abs(error)<.04;
        serverClock={session:s.session,revision:s.revision,angle:smooth?prior:angle,rate,
            correction:smooth?error:0,anchor:now,received:now,sky:s.hasSky};
    }catch(_){/* A missed sample can coast through one polling interval. */}
    finally{if(clockGeneration===generation)displayServerSun()}
}
function configureSun(){
    clearInterval(clockPoll);clearInterval(clockAnimation);serverClock=null;
    const generation=++clockGeneration,follow=el('sun-follow').checked;
    el('sun-bearing').disabled=el('sun-alt').disabled=follow;
    if(follow){
        displayServerSun();syncServerClock(generation);
        clockPoll=setInterval(()=>syncServerClock(generation),30000);
        clockAnimation=setInterval(displayServerSun,600);
    }else{manualSun();el('sun-status').textContent='Azimuth clockwise from north'}
}
const sunQuery=mapParams();
for(const [id,key] of [['sun-bearing','sunAz'],['sun-alt','sunAlt']]){
    const control=el(id);
    if(sunQuery.has(key)&&Number.isFinite(Number(sunQuery.get(key))))control.value=sunQuery.get(key);
    control.oninput=()=>{el(id+'-value').textContent=control.value+'°'};
    control.onchange=()=>{configureSun();syncCameraUrl()};
}
let captureDate=sunQuery.get('at')||'';
const liveViewer=!data.staticDemo&&!data.seedMode&&/^https?:$/.test(location.protocol)&&!location.pathname.includes('/snapshots/');
let canFollowSun=liveViewer&&!captureDate;
el('sun-follow-label').hidden=!canFollowSun;el('sun-follow').checked=canFollowSun&&sunQuery.get('sunSync')==='1';
el('sun-follow').onchange=()=>{configureSun();syncCameraUrl()};
el('shadow').onclick=()=>{shadows=!shadows;el('shadow').setAttribute('aria-pressed',shadows);requestDraw()};
window.addEventListener('resize',()=>{requestDraw();if(active)loadScene(true).catch(fail)});
// Keep overlay changes independent of terrain and the rendered-view cache.
const placesPanel=el('places'),searchPlaces=el('find-place'),showMarks=el('show-marks');
const placeLayers=new Set(),pinPool=[];
let marks=[],structures=[],shownPlaces=[],lastPlaces='',lastStructures='',structureCheck=0;
const categoryLabel=p=>p.category?.trim()||'Uncategorized';
const categoryKey=p=>categoryLabel(p).toLowerCase();
const hiddenGroups=new Set(),expandedGroups=new Map();
const placeScope=usesPreviewFragment(new URL(location.href))?location.search:location.pathname.replace(/index\.html$/,'');
const preferenceKey='maimap.hiddenPlaces:'+placeScope;
try{
    const saved=JSON.parse(localStorage.getItem(preferenceKey));
    if(Array.isArray(saved))for(const key of saved)hiddenGroups.add(key);
}catch{} // Browsers can disable local storage.
function saveGroups(){
    try{localStorage.setItem(preferenceKey,JSON.stringify([...hiddenGroups]))}catch{}
}
const includeUnverified=el('unverified-structures');
includeUnverified.onchange=()=>{showLayers();refreshPins()};
function structureLayer(p,include){
    return (p.verified&&!p.predicted)||include ? p.subtype||p.type : null;
}
function refreshPins(){
    shownPlaces=showMarks.checked?marks.filter(p=>!hiddenGroups.has(categoryKey(p))):[];
    for(const p of structures)if(placeLayers.has(structureLayer(p,includeUnverified.checked)))shownPlaces.push(p);
    if(active&&target){
        const sy=span/2;
        positionPlaces(matrix(az,pitch,target,sy*canvas.clientWidth/canvas.clientHeight,sy,Math.max(600,active.size*1.5)));
    }
}
function positionPlaces(m){
    if(!shownPlaces.length&&!pinPool.length)return;
    let used=0;
    const occupied=new Set(),w=canvas.clientWidth,h=canvas.clientHeight;
    for(const p of shownPlaces){
        const x=p.x+.5-active.x,y=p.y+1,z=p.z+.5-active.z;
        const u=m[0]*x+m[4]*y+m[8]*z+m[12],v=m[1]*x+m[5]*y+m[9]*z+m[13];
        if(Math.abs(u)>1||Math.abs(v)>1)continue;
        const px=(1+u)*w/2,py=(1-v)*h/2;
        const col=Math.floor(px/75),row=Math.floor(py/20);
        if(occupied.has(row*65536+col))continue;
        for(let i=-1;i<=1;i++)for(let j=-1;j<=1;j++)occupied.add((row+i)*65536+col+j);
        if(!pinPool[used]){
            const pin=document.createElement('div');
            pin.append(document.createElement('span'));el('map-pins').append(pin);pinPool.push(pin);
        }
        const pin=pinPool[used++];
        if(pin.place!==p){
            pin.place=p;
            pin.className='place-pin'+(p.type?' structure':'')+(p.type&&(!p.verified||p.predicted)?' predicted':'')+(!p.type&&localPin(p)?' local':'');
            pin.firstChild.textContent=p.type?structureName(p.subtype||p.type)+(p.predicted?' · Seed':p.verified?'':' · ?'):p.name;
        }
        pin.hidden=false;pin.style.left=px+'px';pin.style.top=py+'px';
        if(used>=120)break;
    }
    for(let i=used;i<pinPool.length;i++)pinPool[i].hidden=true;
}
function goToPlace(p){
    if(!active)return;
    el('player-follow').value='';
    showMarks.checked=true;
    if(hiddenGroups.delete(categoryKey(p))){saveGroups();showResults()}
    marks=[p,...marks.filter(other=>p!==other)];
    placesPanel.open=false;
    target=[p.x+.5-active.x,p.y+1,p.z+.5-active.z];
    span=Math.min(160,span);
    coverageStep=0;refreshPins();interact();syncCameraUrl();
}
let nearestFirst=false,sortX,sortZ;
const placeNames=new Intl.Collator(undefined,{numeric:true,sensitivity:'base'});
function sortPlaces(near){
    nearestFirst=near;
    el('sort-name').setAttribute('aria-pressed',String(!near));
    el('sort-distance').setAttribute('aria-pressed',String(near));
    showResults();
    el('place-list').scrollTop=0;
}
function showResults(){
    const list=el('place-list'),q=searchPlaces.value.trim().toLowerCase();
    list.replaceChildren();
    el('mark-count').textContent=marks.length;
    const byDistance=nearestFirst&&active&&target;
    if(byDistance){sortX=active.x+target[0];sortZ=active.z+target[2]}
    const groups=new Map();
    for(const p of marks){
        const key=categoryKey(p);
        if(q&&!p.name.toLowerCase().includes(q)&&!key.includes(q))continue;
        if(!groups.has(key))groups.set(key,{key,name:categoryLabel(p),items:[]});
        groups.get(key).items.push({p,d:byDistance?Math.hypot(p.x+.5-sortX,p.z+.5-sortZ):0});
    }
    for(const group of groups.values())group.items.sort((a,b)=>a.d-b.d||placeNames.compare(a.p.name,b.p.name));
    const ordered=[...groups.values()].sort((a,b)=>a.items[0].d-b.items[0].d||placeNames.compare(a.name,b.name));
    for(const {key,name,items} of ordered){
        const row=document.createElement('div'),toggle=document.createElement('input'),heading=document.createElement('button');
        const section=document.createElement('div'),count=document.createElement('small');
        row.className='place-category';section.className='place-items';
        toggle.type='checkbox';toggle.checked=!hiddenGroups.has(key);
        toggle.setAttribute('aria-label','Show '+name+' on map');
        toggle.onchange=()=>{
            if(toggle.checked){hiddenGroups.delete(key);showMarks.checked=true}
            else hiddenGroups.add(key);
            saveGroups();refreshPins();
        };
        heading.textContent=name;count.textContent=items.length;heading.append(count);
        row.append(toggle,heading);list.append(row,section);
        let cursor=0;
        function more(){
            const stop=Math.min(cursor+60,items.length);
            while(cursor<stop){
                const {p,d}=items[cursor++];
                const button=document.createElement('button'),coords=document.createElement('small');
                button.textContent=p.name;
                coords.textContent='X '+p.x+'    Y '+p.y+'    Z '+p.z;
                if(byDistance){
                    const blocks=Math.round(d);
                    coords.textContent+=' · '+blocks.toLocaleString()+(blocks===1?' block':' blocks');
                }
                const entry=document.createElement('div'),source=document.createElement('span'),local=localPin(p);
                entry.className=local?'place-entry local':'place-entry';
                source.className='place-source';source.textContent=local?'◆ Local':'Server';
                button.prepend(source);button.append(coords);button.onclick=()=>goToPlace(p);entry.append(button);
                if(local){
                    const edit=document.createElement('button');
                    edit.className='edit-pin';edit.textContent='Edit';edit.setAttribute('aria-label','Edit local pin '+p.name);
                    edit.onclick=()=>editPin(p);entry.append(edit);
                }
                section.append(entry);
            }
            if(cursor<items.length){
                const next=document.createElement('button');
                next.textContent='Show more ('+(items.length-cursor)+')';
                next.onclick=()=>{next.remove();more()};
                section.append(next);
            }
        }
        function expand(open){
            heading.setAttribute('aria-expanded',String(open));section.hidden=!open;
            if(open&&!cursor)more();
        }
        heading.onclick=()=>{
            const open=section.hidden;
            if(!q)expandedGroups.set(key,open);
            expand(open);
        };
        expand(!!q||(expandedGroups.get(key)??groups.size===1));
    }
    if(!groups.size){
        const info=document.createElement('small');
        info.textContent=marks.length?'No matching placemarks.':'No placemarks yet.';
        list.append(info);
    }
}
function structureName(type){
    const key=type.replace(/^minecraft:/,'');
    const icon={desert_pyramid:'▲ ',jungle_temple:'▟ ',jungle_pyramid:'▟ ',igloo:'◓ ',witch_hut:'⌂ ',swamp_hut:'⌂ ',stronghold:'◎ ',Stronghold:'◎ '}[key]||'';
    return icon+key.replaceAll('_',' ').replace(/\b[a-z]/g,c=>c.toUpperCase());
}
function showLayers(){
    const list=el('structure-types'),counts=new Map();
    list.replaceChildren();
    for(const p of structures){
        const type=structureLayer(p,includeUnverified.checked);
        if(type)counts.set(type,(counts.get(type)||0)+1);
    }
    for(const type of [...counts.keys()].sort()){
        const label=document.createElement('label'),input=document.createElement('input'),n=document.createElement('small');
        label.className='place-toggle';input.type='checkbox';input.checked=placeLayers.has(type);
        input.onchange=()=>{if(input.checked)placeLayers.add(type);else placeLayers.delete(type);refreshPins()};
        n.textContent=counts.get(type).toLocaleString();
        label.append(input,document.createTextNode(structureName(type)),n);list.append(label);
    }
    el('structure-note').textContent=!structures.length?'No structure locations indexed.':
        includeUnverified.checked?'Dashed pins are unverified records or seed predictions.':
        'Only sites with supporting blocks are shown. Strongholds mark portal rooms.';
}
// The only source of local pins is this browser. Never trust source flags
// in an imported file or the server response.
const pinKey='maimap.localPlaces:'+placeScope,pinEditor=el('pin-editor');
let serverMarks=[],localMarks=new Map(),editingPin=null,storedPins=null;
const localPin=p=>localMarks.get(p.name.toLowerCase())===p;
function validatePin(p){
    const valid=(s,max)=>typeof s==='string'&&s.trim().length<=max&&!/[\x00-\x1f\x7f]/.test(s);
    if(!p||!valid(p.name,80)||!p.name.trim()||!valid(p.category??'',64)||
        ![p.x,p.y,p.z].every(Number.isInteger)||Math.abs(p.x)>30000000||Math.abs(p.z)>30000000||Math.abs(p.y)>32768)
        throw Error('Use a name, an optional category and integer X, Y and Z coordinates.');
    const pin={name:p.name.trim(),x:p.x,y:p.y,z:p.z};
    if(p.category?.trim())pin.category=p.category.trim();
    return pin;
}
function parsePins(text){
    let list;
    try{list=JSON.parse(text)}catch{throw Error('Choose a valid JSON file.')}
    if(!Array.isArray(list)||list.length>4096)throw Error('Expected a JSON array of up to 4,096 pins.');
    return list.map(validatePin);
}
function updatePlaces(){
    marks=[...localMarks.values(),...serverMarks];
    el('export-places').disabled=!localMarks.size;
    showResults();refreshPins();
}
function readPins(){
    try{
        const raw=localStorage.getItem(pinKey);
        const entries=parsePins(raw??'[]');
        localMarks=new Map(entries.map(p=>[p.name.toLowerCase(),p]));
        storedPins=raw;updatePlaces();
    }catch{el('place-status').textContent='Could not read local pins. Check browser storage.'}
}
function writePins(next){
    if(next.size>4096)throw Error('Limit of 4,096 local pins reached.');
    const text=JSON.stringify([...next.values()]);
    try{
        if(localStorage.getItem(pinKey)!==storedPins)throw Error();
        localStorage.setItem(pinKey,text);
    }catch{throw Error('Not saved. Check browser storage or reload if another tab changed these pins.')}
    storedPins=text;localMarks=next;updatePlaces();
}
function editPin(p){
    editingPin=p;
    el('pin-title').textContent=p?'Edit local pin':'New local pin';
    el('pin-name').value=p?.name??'';
    el('pin-category').value=p?.category??'';
    el('pin-categories').replaceChildren(...[...new Set(marks.map(m=>m.category).filter(Boolean))].map(c=>new Option(c,c)));
    el('pin-x').value=p?.x??Math.floor(active.x+target[0]);
    el('pin-y').value=p?.y??Math.floor(target[1]);
    el('pin-z').value=p?.z??Math.floor(active.z+target[2]);
    el('delete-pin').hidden=!p;el('pin-error').textContent='';
    pinEditor.showModal();
}
function initLocalPins(){
    readPins();
    window.addEventListener('storage',event=>{
        if(event.key===pinKey||event.key===null){
            if(pinEditor.open)pinEditor.close();
            readPins();
        }
    });
    el('new-place').onclick=()=>{if(active&&target)editPin(null)};
    el('cancel-pin').onclick=()=>pinEditor.close();
    el('delete-pin').onclick=()=>{
        if(!editingPin||!confirm('Delete local pin “'+editingPin.name+'”?'))return;
        const next=new Map(localMarks);next.delete(editingPin.name.toLowerCase());
        try{writePins(next);pinEditor.close();el('place-status').textContent='Local pin deleted.'}
        catch(error){el('pin-error').textContent=error.message}
    };
    el('pin-form').onsubmit=e=>{
        e.preventDefault();
        try{
            const p=validatePin({name:el('pin-name').value,category:el('pin-category').value,
                x:el('pin-x').valueAsNumber,y:el('pin-y').valueAsNumber,z:el('pin-z').valueAsNumber});
            const next=new Map(localMarks),key=p.name.toLowerCase();
            if(editingPin)next.delete(editingPin.name.toLowerCase());
            if(next.has(key))throw Error('A local pin already has this name.');
            next.set(key,p);writePins(next);pinEditor.close();
            searchPlaces.value='';expandedGroups.set(categoryKey(p),true);showResults();
            el('place-status').textContent='Saved in this browser.';
        }catch(error){el('pin-error').textContent=error.message}
    };
    el('import-places').onclick=()=>el('places-file').click();
    el('places-file').onchange=async e=>{
        const file=e.target.files[0];e.target.value='';
        if(!file)return;
        try{
            if(file.size>4194304)throw Error('Choose a JSON file up to 4 MiB.');
            const list=parsePins(await file.text()),next=new Map(localMarks);
            for(const p of list)if(!next.has(p.name.toLowerCase()))next.set(p.name.toLowerCase(),p);
            const added=next.size-localMarks.size;
            if(added)writePins(next);
            el('place-status').textContent='Imported '+added+' local pins. Skipped '+(list.length-added)+' duplicate names.';
        }catch(error){el('place-status').textContent=error.message}
    };
    el('export-places').onclick=()=>{
        const a=document.createElement('a');
        a.href=URL.createObjectURL(new Blob([JSON.stringify([...localMarks.values()],null,2)],{type:'application/json'}));
        a.download='maimap-local-places.json';a.click();
        setTimeout(()=>URL.revokeObjectURL(a.href),30000);
    };
}
let loadingPlaces=false;
async function pollPlaces(){
    if(!canFollowSun||loadingPlaces||document.hidden)return;
    loadingPlaces=true;
    try{
        const res=await fetch('places.json',{cache:'no-store'});
        if(res.ok){
            const text=await res.text();
            if(text!==lastPlaces){
                serverMarks=JSON.parse(text);lastPlaces=text;updatePlaces();
            }
        }
        if((placesPanel.open||placeLayers.size)&&Date.now()>=structureCheck){
            structureCheck=Date.now()+60000;
            const res=await fetch('structures.json',{cache:'no-store'});
            if(!res.ok){el('structure-note').textContent='Structure layers unavailable.';return}
            const text=await res.text();
            if(text!==lastStructures){
                structures=JSON.parse(text);lastStructures=text;showLayers();refreshPins();
            }
        }
    }catch{structureCheck=0;el('structure-note').textContent='Could not refresh locations.'}
    finally{loadingPlaces=false}
}
function initPlaces(){
    placesPanel.hidden=false;
    placesPanel.ontoggle=()=>{if(placesPanel.open){showHelp(false);closeTools();if(nearestFirst)showResults();searchPlaces.focus();pollPlaces()}};
    showMarks.onchange=refreshPins;
    el('sort-name').onclick=()=>sortPlaces(false);
    el('sort-distance').onclick=()=>sortPlaces(true);
    searchPlaces.oninput=()=>{showResults();el('place-list').scrollTop=0};
    placesPanel.onkeydown=e=>{
        if(e.key==='Escape')placesPanel.open=false;
        if(e.target===searchPlaces&&e.key==='Enter')el('place-list').querySelector('.place-items:not([hidden]) button')?.click();
    };
    el('place-structures').hidden=!canFollowSun;
    initLocalPins();
    if(!canFollowSun)return;
    pollPlaces();setInterval(pollPlaces,5000);
    document.addEventListener('visibilitychange',pollPlaces);
}


let players=[],playerPollBusy=false;
const playerPins=new Map();
function positionPlayers(m){
    for(const p of players){
        const pin=playerPins.get(p.name);
        if(!pin)continue;
        const x=p.x-active.x,y=p.y+2,z=p.z-active.z;
        const u=m[0]*x+m[4]*y+m[8]*z+m[12],v=m[1]*x+m[5]*y+m[9]*z+m[13];
        pin.hidden=!el('player-visible').checked||Math.abs(u)>1||Math.abs(v)>1;
        if(!pin.hidden){pin.style.left=(50+50*u)+'%';pin.style.top=(50-50*v)+'%'}
    }
}
function followPlayer(){
    const p=players.find(p=>p.name===el('player-follow').value);
    if(!p||!active)return;
    const next=[p.x-active.x,p.y,p.z-active.z];
    if(target.every((n,i)=>n===next[i]))return;
    target=next;interact();syncCameraUrl();
}
async function pollPlayers(){
    if(!canFollowSun||timelineBusy||playerPollBusy||document.hidden||!active?.tiles)return;
    playerPollBusy=true;
    try{
        const response=await fetch('players.json',{cache:'no-store'});
        if(!response.ok)throw Error('Player feed unavailable');
        const sample=await response.json(),panel=el('players-panel');
        if(!canFollowSun||timelineBusy)return;
        if(sample.enabled===false){panel.hidden=true;return}
        panel.hidden=false;
        updatePlayers(sample);
    }catch{updatePlayers({connected:false,players:[]})}
    finally{playerPollBusy=false}
}
function updatePlayers(sample){
    const select=el('player-follow'),selected=select.value;
    players=sample.players.filter(p=>p.dimension===(active.dimension??0));
    const names=new Set(players.map(p=>p.name));
    for(const [name,pin] of playerPins)if(!names.has(name)){pin.remove();playerPins.delete(name)}
    for(const opt of [...select.options])if(opt.value&&!names.has(opt.value))opt.remove();
    for(const p of players)if(!playerPins.has(p.name)){
        const pin=document.createElement('span');pin.className='player-pin';pin.textContent=p.name;
        el('player-markers').append(pin);playerPins.set(p.name,pin);select.add(new Option(p.name,p.name));
    }
    select.value=names.has(selected)?selected:'';
    el('player-status').textContent=sample.connected?(players.length+' in this dimension'):'Player feed unavailable';
    followPlayer();
    const sy=span/2;
    positionPlayers(matrix(az,pitch,target,sy*canvas.clientWidth/canvas.clientHeight,sy,Math.max(600,active.size*1.5)));
}
// Poll a small publication pointer. Immutable tile assets stay in the browser cache.
let liveRevision=data.liveRevision,livePolling=false,liveAgain=false,liveTimer;
let previewCells=[],previewSignature='[]',previewExpiry;
function scheduleLiveCheck(){
    if(!liveTimer)liveTimer=setTimeout(()=>{liveTimer=null;checkLiveTiles()},45);
}
function setPreview(cells){
    clearTimeout(previewExpiry);
    if(cells.length)previewExpiry=setTimeout(()=>{
        if(setPreview([])&&!captureDate&&!timelineBusy&&active?.tiles)loadDistrictView(active).catch(fail);
    },10000);
    const signature=JSON.stringify(cells);
    if(signature===previewSignature)return false;
    previewCells=cells;previewSignature=signature;
    return desiredStep()<=1;
}
async function checkLiveTiles(){
    if(captureDate||timelineBusy||!active?.tiles||document.hidden)return;
    if(livePolling){liveAgain=true;return}
    const opening=active;
    livePolling=true;
    try{
        const res=await fetch('live-changes.json?since='+(liveRevision??''),{cache:'no-store'});
        if(!res.ok)return;
        const {revision,patch:increment,edits=[]}=await res.json();
        if(captureDate||timelineBusy||opening!==active)return;
        const previewChanged=setPreview(edits);
        if(previewChanged&&(!revision||revision===liveRevision))loadDistrictView(active).catch(fail);
        if(!revision||revision===liveRevision||!/^live-[0-9a-f]{64}\.json\.gz$/.test(revision))return;
        const patch=increment??JSON.parse(new TextDecoder().decode(await catalogBuffer(revision)));
        if(captureDate||timelineBusy||opening!==active)return;
        // Validate partial patches against their own bins. Opening every
        // bin for a single edit retains the entire world index on phones.
        const scene=active,dir=directories.get(scene);
        if(dir?.pages.size){
            const keys=patch.complete&&scene.savedOnly?dir.pages.keys():new Set(Object.values(patch.tiles)
                .map(t=>Math.floor(t.x/2048)+','+Math.floor(t.z/2048)));
            await Promise.all(Array.from(keys,k=>openDirectory(scene,k)));
            if(scene!==active||captureDate||timelineBusy)return;
        }
        const bins=liveBins.get(active);
        if(bins)for(const t of Object.values(patch.tiles)){
            const bin=bins.get(Math.floor(t.x/512)+','+Math.floor(t.z/512));
            if(bin&&!bin.tiles)openBin(active,bin);
        }
        const known=active.savedOnly&&new Set((patch.complete?allTiles(active):active.tiles).map(t=>t.x+','+t.z));
        const old=data.catalogFiles,next=data.regions&&patch.catalogFiles?batchCatalog(patch.catalogFiles):patch.catalogFiles;
        const same=(a,b)=>JSON.stringify(a)===JSON.stringify(b);
        if(patch.reload||!old||!next||next.imageCount<old.imageCount||
           !same(old.billboards,next.billboards)||
           (known&&((patch.complete&&known.size!==Object.keys(patch.tiles).length)||
                    Object.keys(patch.tiles).some(k=>!known.has(k))))){
            // Index topology changed. Stage a replacement while retaining the
            // displayed canvas and camera, just as for a timeline transition.
            const latest=await captureData(null);
            if(opening!==active||captureDate||timelineBusy)return;
            timelineBusy=true;
            try{await swapCapture(latest,false);requestDraw()}
            finally{timelineBusy=false}
            return;
        }
        const spritesChanged=old.imageCount!==next.imageCount||old.rgba!==next.rgba||
            !same(old.sprites,next.sprites)||!same(old.pngPages??[],next.pngPages??[]);
        const newModels=old.pageSize!==next.pageSize||!same(old.pages,next.pages);
        if(spritesChanged){
            const append=next.imageCount>old.imageCount&&next.imageCount+1<=atlasCapacity.get(atlas)&&
                old.rgba===next.rgba&&old.sprites.slice(0,Math.floor(old.imageCount/64))
                    .every((url,i)=>originalMember(url)===originalMember(next.sprites[i]));
            const images={length:next.imageCount};
            const prior=atlas;
            const texture=await textures({...data,images,catalogFiles:next},append?prior:null,append?old.imageCount:0);
            if(opening!==active||captureDate||timelineBusy||prior!==atlas){
                if(texture!==prior)gl.deleteTexture(texture);
                return;
            }
            atlas=texture;data.images=images;
            if(texture!==prior)gl.deleteTexture(prior);
        }
        if(newModels||spritesChanged){
            data.catalogFiles=next;
            if(!buildingTile)for(const worker of districtWorkers.splice(0))worker.terminate();
        }
        const changed=[];
        for(const t of active.tiles){
            const update=patch.tiles[t.x+','+t.z];
            if(!update||t.liveVersion===update.liveVersion)continue;
            // A hot edit uses the individual file directly. It doesn't evict
            // the immutable packs that still serve the rest of the region.
            if(data.regions)for(const [level,name] of Object.entries(update.files)){
                if(originalMember(t.files[level])===name)update.files[level]=t.files[level];
            }
            regionOf.delete(t);
            Object.assign(t,update);t.layered=update.layered;t.rails=update.rails;t.openSpans=update.openSpans;
            mobileDetailTiles.delete(t);
            changed.push(t);
        }
        for(const u of changed){
            for(const t of tilesNear(active,u.x,u.z,128,128))
                if(Math.abs(u.x-t.x)+Math.abs(u.z-t.z)<=128)t.neighborKey=revision;
        }
        if(patch.wide){
            active.wide=batchWide(patch.wide);
            updateDetailOptions(active);
        }
        liveRevision=revision;
        if(previewChanged||changed.length||newModels||spritesChanged)loadDistrictView(active).catch(fail);
    }catch(error){console.warn('Live district update will retry',error)}
    finally{livePolling=false;if(liveAgain){liveAgain=false;scheduleLiveCheck()}}
}
let captureDates=[],playTimer,playing=false,timelineBusy=false,stagingCapture=false;
function captureIndex(){
    return captureDate?captureDates.indexOf(captureDate):captureDates.length;
}
function updateTimeline(){
    const index=captureIndex(),panel=el('timeline');
    panel.querySelector('summary').textContent=captureDate?'Timeline · '+captureDate.slice(0,10):'Timeline';
    el('capture-date').value=captureDate;
    el('capture-date').disabled=timelineBusy;
    el('latest-capture').disabled=timelineBusy||!captureDate;
    el('previous-capture').disabled=timelineBusy||index<=0;
    el('next-capture').disabled=timelineBusy||index<0||!captureDate;
    el('play-captures').disabled=timelineBusy&&!playing;
    el('play-captures').textContent=playing?'Stop playback':'Play timeline';
    const url=new URL(location.href);
    if(captureDate)url.searchParams.set('at',captureDate);else url.searchParams.delete('at');
    if(playing)url.searchParams.set('play','1');else url.searchParams.delete('play');
    if(url.href!==location.href)history.replaceState(history.state,'',url);
}
async function captureData(date){
    if(date){
        if(!/^\d{4}-\d\d-\d\dT\d\d-\d\d-\d\dZ$/.test(date))throw Error('Invalid snapshot date');
        const response=await fetch('timeline/'+date+'?packed=1');
        if(!response.ok)throw Error('Snapshot unavailable: '+date);
        return response.json();
    }
    // Latest is embedded in the viewer page. Read only its JSON, including
    // when the visitor opened a historical deep link with no live index.
    const response=await fetch(location.pathname,{cache:'no-store'});
    if(!response.ok)throw Error('Latest map unavailable');
    const page=await response.text(),tag='<script id="data" type="application/json">';
    const start=page.indexOf(tag),end=page.indexOf('</'+'script>',start);
    if(start<0||end<0)throw Error('Missing map index');
    return JSON.parse(page.slice(start+tag.length,end));
}
function disposeTiles(tiles){
    const bytes=tileBytes;
    for(const part of tiles.values())releaseMesh(part);
    tileBytes=bytes; // releaseMesh charges shared models to the current scene.
}
function setCaptureStaging(value){
    stagingCapture=value;
    canvas.inert=detailMenu.inert=placesPanel.inert=el('players-panel').inert=value;
    for(const button of tools.querySelectorAll('button:not(#timeline button)'))button.inert=value;
}
class EmptyCapture extends Error {}
async function swapCapture(next,autoplay){
    prepareRegions(next);
    next.images={length:next.catalogFiles.imageCount};
    const sprites=c=>JSON.stringify([c.imageCount,c.rgba,c.sprites,c.pngPages]);
    const texture=sprites(data.catalogFiles)===sprites(next.catalogFiles)?atlas:await textures(next);
    // Region IDs and worker catalogs are local to each index. Keep the current
    // resources for rollback, but never look them up with the new tile keys.
    const old={data,active,target,mesh,tileMeshes,tileBytes,wantedKeys,wantedTiles,displayedTiles,loadedKey,activeStep};
    setCaptureStaging(true);
    clearTimeout(settleTimer);moving=false;heldKeys.clear();
    cancelTileBuild();
    const previousDetail=detailMenu.value;
    data=next;active=data.scenes[0];
    updateDetailOptions(active);
    target=[target[0]+old.active.x-active.x,target[1],target[2]+old.active.z-active.z];
    mesh=null;tileMeshes=new Map();tileBytes=0;
    loadedKey=loadingKey='';coverageStep=0;
    try{
        await viewPages(active,desiredStep());
        if(!selectDistrictTiles(active,desiredStep(),0).length)throw new EmptyCapture();
        await loadDistrictView(active);
        if(autoplay&&!playing)throw new DOMException('Playback stopped','AbortError');
    }catch(error){
        cancelTileBuild();
        disposeTiles(tileMeshes);
        updateDetailOptions(old.active,previousDetail);
        if(texture!==atlas)gl.deleteTexture(texture);
        ({data,active,target,mesh,tileMeshes,tileBytes,wantedKeys,wantedTiles,displayedTiles,loadedKey,activeStep}=old);
        throw error;
    }finally{
        setCaptureStaging(false);
    }
    disposeTiles(old.tileMeshes);
    trimPixelViews(pixelBudget);
    if(texture!==atlas)gl.deleteTexture(atlas);
    atlas=texture;liveRevision=data.liveRevision;
}
let liveStarted=false;
function startLive(){
    if(liveStarted)return;
    liveStarted=true;
    if(!location.pathname.includes('/snapshots/'))initPlaces();
    if(canFollowSun&&data.liveUpdates){
        scheduleLiveCheck();
        setInterval(checkLiveTiles,tileStream?3000:1000);
        document.addEventListener('visibilitychange',checkLiveTiles);
        el('player-follow').onchange=followPlayer;el('player-visible').onchange=requestDraw;
        pollPlayers();setInterval(pollPlayers,2000);
        document.addEventListener('visibilitychange',pollPlayers);
    }
}
let followLatest=false;
async function gotoCapture(date,autoplay=false){
    if(timelineBusy)return;
    clearTimeout(playTimer);
    playing=autoplay;timelineBusy=true;
    const status=el('timeline-status');
    updateTimeline();
    try{
        for(;;){
            status.textContent='Loading '+(date?date.slice(0,10):'Latest')+'…';
            const next=await captureData(date);
            if(autoplay&&!playing){status.textContent='';return}
            try{
                await swapCapture(next,autoplay);
                break;
            }catch(error){
                if(!playing||!date||!(error instanceof EmptyCapture))throw error;
                date=captureDates[captureDates.indexOf(date)+1]??'';
            }
        }
        if(!captureDate)followLatest=el('sun-follow').checked;
        captureDate=date;
        canFollowSun=!date;
        el('sun-follow-label').hidden=!!date;
        el('sun-follow').checked=!date&&followLatest;
        el('render-chunk').hidden=!!date||!active.predict;
        placesPanel.hidden=el('map-pins').hidden=el('player-markers').hidden=!!date;
        if(date){
            placesPanel.open=false;el('players-panel').hidden=true;
            el('player-follow').value='';
        }else{
            playing=false;startLive();
        }
        cursorLabel='';configureSun();syncCameraUrl();
        status.textContent='';
    }catch(error){
        playing=false;
        if(error.name==='AbortError'){status.textContent='';return}
        status.textContent=error instanceof EmptyCapture?'No terrain here on this date.':'Capture unavailable. Try another date.';
        console.warn('Timeline change failed',error);
    }finally{
        timelineBusy=false;updateTimeline();requestDraw();
        if(!captureDate&&data.liveUpdates)pollPlayers();
        advanceTimeline();
    }
}
async function dimensionMenu(){
    const menu=el('dimension');
    if(!menu||data.staticDemo||data.seedMode||!/^https?:$/.test(location.protocol))return;
    try{
        const reply=await fetch('/dimensions.json',{cache:'no-store'});
        if(!reply.ok)return;
        const maps=await reply.json();
        if(!Array.isArray(maps)||document.activeElement===menu)return;
        menu.replaceChildren();
        for(const m of maps){
            if(!/^\/(?:d\/[a-z0-9_-]+\/)?$/.test(m.url))continue;
            menu.add(new Option(m.name,m.url,false,m.url===location.pathname.replace(/index\.html$/,'')));
        }
        menu.hidden=menu.length<2;el('dimension-name').hidden=!menu.hidden;
        menu.onchange=()=>location.assign(menu.value);
    }catch(e){/* A standalone export does not have a map directory. */}
}
async function setupTimeline(){
    if(!liveViewer)return;
    if(captureDate){
        data=await captureData(captureDate);el('render-chunk').hidden=true;
    }
    try{
        const response=await fetch('timeline.json',{cache:'no-store'});if(!response.ok)return;
        captureDates=await response.json();if(!captureDates.length)return;
        const menu=el('capture-date');
        for(const date of [...captureDates].reverse())menu.add(new Option(date.slice(0,10)+' '+date.slice(11,19).replaceAll('-',':')+' UTC',date));
        menu.onchange=()=>gotoCapture(menu.value);
        el('latest-capture').onclick=()=>gotoCapture('');
        el('previous-capture').onclick=()=>gotoCapture(captureDates[captureIndex()-1]);
        el('next-capture').onclick=()=>gotoCapture(captureDates[captureIndex()+1]??'');
        playing=!!captureDate&&sunQuery.get('play')==='1'&&captureIndex()>=0;
        if(playing)el('timeline').open=true;
        el('play-captures').onclick=()=>{
            if(playing){
                clearTimeout(playTimer);playing=false;updateTimeline();
            }else gotoCapture(captureDates[captureDate?captureIndex()+1:0]??'',true);
        };
    }catch(error){console.warn('Timeline list unavailable',error)}
}
function advanceTimeline(){
    if(!playing)return;
    playTimer=setTimeout(()=>gotoCapture(captureDates[captureIndex()+1]??'',true),2500);
}
async function init(){
    const timeline=setupTimeline();
    tileStream=openTileStream();
    if(!data.staticDemo&&!data.seedMode){
        dimensionMenu();
        setInterval(()=>{if(!document.hidden)dimensionMenu()},30000);
    }
    if(captureDate)await timeline;
    if(!gl)throw Error('This viewer needs WebGL 2. Enable hardware acceleration or open it in a WebGL-capable browser.');
    const prog=terrainProgram=program();uniforms=Object.fromEntries(['camera','sun','oldSun','shadowMix','shadowStrength','shadowPass','pickPass','shadows','atlasGrid','useTemplates','pointPixels','railPass'].map(n=>[n,gl.getUniformLocation(prog,n)]));
    gl.uniform1i(gl.getUniformLocation(prog,'atlas'),0);gl.uniform1i(gl.getUniformLocation(prog,'depth'),1);gl.uniform1i(gl.getUniformLocation(prog,'oldDepth'),2);gl.uniform1i(gl.getUniformLocation(prog,'templates'),3);
    if(!data.regions&&!data.staticDemo)batchWide(data.scenes[0]?.wide);
    if(data.regions){
        prepareRegions(data);
        const sharedReady=loadSharedMeshes();
        // A blocked database must never prevent the map from opening.
        meshReady=Promise.race([Promise.all([new Promise(connectMeshes),sharedReady]),new Promise(ok=>setTimeout(ok,80))]);
    }
    if(data.staticDemo&&data.packed&&!compactMobile&&mapParams().get('meshCache')!=='0'){
        // Snapshot the exact exported inputs before restoring palettes. Packed
        // asset names include their content hashes. Static sites have no API.
        staticDigest=meshDigest([data.catalogFiles,data.scenes,data.palettesGzip]);
        if(data.meshes)loadSharedMeshes();
        meshReady=Promise.race([new Promise(connectMeshes),new Promise(ok=>setTimeout(ok,80))]);
    }
    if(data.catalogFiles)data.images={length:data.catalogFiles.imageCount};
    if(data.catalog){
        const response=await fetch(data.catalog);
        if(!response.ok)throw Error('Could not load material catalog ('+response.status+')');
        const stream=response.body.pipeThrough(new DecompressionStream('gzip'));
        Object.assign(data,await new Response(stream).json());
    }
    // Fetch ahead only the first few batches that every atlas needs.
    if(data.regions)for(const file of data.catalogFiles.sprites.slice(0,48).filter((_,i)=>i%8===0))
        readPack(file).catch(()=>{});
    const openingAtlas=textures();
    if(data.packed&&(!(data.regions||data.staticDemo)||compactMobile)){
        const scene=data.scenes[0];
        const openingSpan=Number(mapParams().get('span')??scene.focusSpan);
        if(openingSpan>=128&&scene.tiles.every(tile=>tile.files[8])){
            const params=mapParams(),x=Number(params.get("x")??scene.x+scene.size/2),z=Number(params.get("z")??scene.z+scene.size/2);
            const center=tilesNear(scene,x,z,0,0).find(t=>x>=t.x&&x<t.x+t.width&&z>=t.z&&z<t.z+t.depth)??scene.tiles[0];
            if(center&&data.regions)loadRegion(center)?.then(()=>{
                if(typeof center.files[8]==='string')
                    readPack(new URL(center.files[8],document.baseURI).href).catch(()=>{});
            }).catch(()=>{});
            for(const file of [center?.files[8],data.catalogFiles.pages[0]].filter(f=>typeof f==='string'&&f.includes('#')))
                readPack(new URL(file,document.baseURI).href).catch(()=>{});
        }
    }
    const restorePalettes=async()=>{
        if(!data.palettesGzip)return;
        const bytes=Uint8Array.from(atob(data.palettesGzip),c=>c.charCodeAt(0));
        delete data.palettesGzip;
        const palettes=await new Response(new Blob([bytes]).stream().pipeThrough(new DecompressionStream("gzip"))).json();
        data.scenes[0].tiles.forEach((t,i)=>t.palette=palettes[i]);
    };
    const overlap=!!(data.regions||data.staticDemo)&&!data.seedMode&&!compactMobile;
    const palettesReady=restorePalettes();
    const ready=Promise.all([openingAtlas,palettesReady]).then(([texture])=>{
        atlas=texture;initShadow();requestDraw();
    });
    if(!overlap)await ready;else await palettesReady;
    // Direct timeline links start with an empty shell. Only the loaded
    // capture knows which overview levels are available.
    if(data.scenes.length)updateDetailOptions(data.scenes[0],mapParams().get('detail')??'0');
    area.hidden=data.scenes.length<2;
    data.scenes.forEach((s,i)=>area.add(new Option(s.name,i)));area.selectedIndex=0;area.onchange=()=>loadScene().catch(fail);
    if(!data.seedMode){
        const opening=loadScene();
        // Texture upload and meshing use independent resources. Drawing waits
        // for both an initialized atlas and an available mesh.
        const sceneReady=Promise.all([ready,opening]);
        if(!captureDate)startLive();
        await sceneReady;await timeline;
        if(captureDates.length){
            el('timeline').hidden=false;updateTimeline();advanceTimeline();
        }
    }
    configureSun();
}
init().catch(fail);
