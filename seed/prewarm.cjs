// Run the same offline browser worker up to the pre-world seed gate.
const fs=require('node:fs');
const path=require('node:path');
const [directory,output]=process.argv.slice(2);
const {V86}=require(path.join(directory,'vm.cjs'));
const message=JSON.parse(fs.readFileSync(path.join(directory,'job.json'),'utf8'));
const source=fs.readFileSync(path.join(directory,'worker.js'),'utf8');
const handler=new Function('V86','postMessage',source+';return onmessage;')(V86,msg=>{
    if(msg.type==='prepared'){fs.writeFileSync(output,new Uint8Array(msg.state));process.exit(0)}
    if(msg.type==='error'){console.error(msg.message);process.exit(1)}
    if(msg.type==='status')console.log(msg.message);
});
const entries=Object.keys(message.files);
message.bundle={slice(offset,size){
    const key=entries.find(k=>message.files[k][0]===offset);
    return new Blob([fs.readFileSync(path.join(directory,key))]);
}};
handler({data:message});
