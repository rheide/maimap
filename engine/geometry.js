// Only evaluated by the isolated cache worker. The build appends the same
// functions used in the browser, including districtWorker and packMesh.
'use strict';
const compactMobile=false;
const self={};
const atob=base64=>base64Decode(base64);
class TextDecoder{
    decode(bytes){return utf8(bytes.buffer,bytes.byteOffset,bytes.byteLength)}
}
async function catalogBuffer(name){return new ArrayBuffer(asset(name))}
function configure(json){
    const files=JSON.parse(json);
    districtWorker();
    self.onmessage({data:{catalog:{materials:[],images:{length:files.imageCount},
        budget:2*1024*1024,compactMobile:false,files}}});
    return JSON.stringify(batchCatalog(files));
}
function generate(json){
    let output;
    self.postMessage=pack=>{
        if(pack.error)throw Error(pack.error);
        if(!pack.compact||!pack.rect)return;
        const {all,rect,centers,groups,rails,...meta}=pack;
        const arrays=[all,rect,centers,...groups.map(g=>g.offsets),...rails.map(r=>r.transforms)];
        meta.groups=groups.map(({offsets,...g})=>g);
        meta.rails=rails.map(({transforms,...r})=>r);
        meta.lengths=arrays.map(a=>a.byteLength);
        output=[JSON.stringify(meta),...arrays];
    };
    return self.onmessage({data:JSON.parse(json)}).then(()=>output);
}
