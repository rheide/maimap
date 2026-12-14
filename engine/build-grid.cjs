// Rebuild with Node and wabt 1.0.37 after changing merge-grid.wat.
const fs=require('node:fs'),path=require('node:path');
require('wabt')().then(wabt=>{
    const module=wabt.parseWat('merge-grid',fs.readFileSync(path.join(__dirname,'merge-grid.wat'),'utf8'));
    module.validate();
    const base64=Buffer.from(module.toBinary({}).buffer).toString('base64');
    const file=path.join(__dirname,'../viewer.js'),source=fs.readFileSync(file,'utf8');
    if(!source.includes("const gridCode='"))throw Error('Missing grid kernel');
    fs.writeFileSync(file,source.replace(/const gridCode='[^']*'/,"const gridCode='"+base64+"'"));
});
