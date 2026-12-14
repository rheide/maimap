// Development dependency only, same compiler as engine/build-grid.cjs.
const fs=require('node:fs'),crypto=require('node:crypto');
process.chdir(__dirname);
require('wabt')().then(async wabt=>{
    const module=wabt.parseWat('floor.wat',fs.readFileSync('floor.wat','utf8'));
    module.validate();
    const binary=module.toBinary({}).buffer;
    const {exports:api}=new WebAssembly.Instance(new WebAssembly.Module(binary));
    const column=new Uint8Array(api.memory.buffer,0,256);
    // SHA-256 of Reference.java output from unmodified vanilla 1.21.1 worlds.
    for(const [seed,x,z,n,expected] of [
        [42n,25,-35,32,'f56860ea721d7524f3492028a70d9232187d279d1d5d659b7eaaba672342d6df'],
        [-8675309n,-256,32,8,'ecb55ffcf73a73d88cd6a9028293eed610d266739d9f24ed85b859cbaf90efd4']
    ]){
        api.seed(seed);
        const digest=crypto.createHash('sha256');
        for(let j=z;j<z+n;j++)for(let i=x;i<x+n;i++){
            api.chunk(i,j);
            digest.update(column);
        }
        if(digest.digest('hex')!==expected)throw Error('Bedrock mismatch for seed '+seed);
        console.log('Matched',n*n*1280,'positions for seed',seed);
    }
    const source=fs.readFileSync('index.html','utf8');
    fs.writeFileSync('index.html',source.replace(/const wasm='[^']*'/,"const wasm='"+Buffer.from(binary).toString('base64')+"'"));
});
