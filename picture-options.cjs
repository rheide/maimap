'use strict';
const fs=require('node:fs'),path=require('node:path'),http=require('node:http');
const {once}=require('node:events');

function dynmapCenter(center,az,pitch,zoom){
    const a=az*Math.PI/180,t=pitch*Math.PI/180;
    const right=[Math.cos(a),0,-Math.sin(a)];
    const up=[-Math.sin(a)*Math.sin(t),Math.cos(t),-Math.cos(a)*Math.sin(t)];
    const [x,y,z]=center,stride=128*2**zoom;
    const dot=axis=>16*axis.reduce((n,v,i)=>n+center[i]*v,0);
    // Exact published coefficients matter at ceil() boundaries.
    const standard=(az%360+360)%360===45&&pitch===30;
    const u=standard?11.31370849898476*x-11.313708498984761*z:dot(right);
    const v=standard?-5.6568542494923815*x+13.856406460551018*y-5.656854249492381*z:dot(up);
    const du=(Math.ceil(u/stride)*stride-u)/16,dv=(Math.ceil((v-128)/stride)*stride+128-stride-v)/16;
    return center.map((coord,i)=>coord+du*right[i]+dv*up[i]);
}
function overworldSun(ticks){
    const phase=((ticks/24000-.25)%1+1)%1;
    const angle=2*Math.PI*(phase*2+(1-Math.cos(phase*Math.PI))/2)/3;
    return [Math.sin(angle)<0?90:270,Math.asin(Math.cos(angle))*180/Math.PI];
}
function options(args){
    const o={site:process.env.MAP_SITE,output:'surface.png'};
    while(args.length){
        let flag=args.shift();
        const eq=flag.indexOf('=');
        if(eq>=0){args.unshift(flag.slice(eq+1));flag=flag.slice(0,eq)}
        if(flag==='-o')flag='--output';
        if(!flag.startsWith('--'))throw Error('Unexpected argument '+flag);
        const k=flag.slice(2);
        if(['no-shadows','dynmap-grid'].includes(k)){o[k]=true;continue}
        if(!args.length)throw Error('Missing value for '+flag);
        if(['output','site','view'].includes(k)){o[k]=args.shift();continue}
        const n=k==='center'?3:['pixels','tiles'].includes(k)?2:1;
        if(n===1&&!['span','zoom','az','pitch','sun-az','sun-alt','world-time'].includes(k))throw Error('Unknown option '+flag);
        const values=args.splice(0,n).map(Number);
        if(values.length!==n||!values.every(Number.isFinite))throw Error('Invalid '+flag);
        o[k]=n===1?values[0]:values;
    }
    if(!o.site)throw Error('Provide --site or set MAP_SITE');
    const index=fs.readFileSync(path.join(o.site,'index.html'),'utf8');
    const data=index.match(/<script id="data" type="application\/json">([\s\S]*?)<\/script>/)?.[1];
    if(!data)throw Error('Missing published map');
    const scene=JSON.parse(data).scenes[0];
    if(!scene?.tiles?.length)throw Error('Expected a tiled map');
    const query=new URL(o.view||'http://localhost/').searchParams;
    if(o.view&&(o.tiles||o.zoom!=null||!['x','y','z','span'].every(k=>query.has(k))))throw Error('Use --view with x, y, z and span, without --tiles or --zoom');
    const get=(k,v)=>Number(query.get(k)??v);
    const [x,z]=scene.home??[scene.x+scene.size/2,scene.z+scene.size/2];
    let center=o.center??[get('x',x),get('y',scene.height),get('z',z)];
    const az=o.az??get('az',45),pitch=o.pitch??get('pitch',30),zoom=o.zoom??0;
    const [width,height]=o.pixels??o.tiles?.map(n=>n*256)??[1920,1080];
    const span=o.span??get('span',o.tiles||o.zoom!=null?(o.tiles?o.tiles[1]*256:height)*2**zoom/16:scene.focusSpan??192);
    if(![...center,az,pitch,span].every(Number.isFinite)||span<=0||pitch<12||pitch>85||
       ![width,height,...(o.tiles??[])].every(n=>Number.isInteger(n)&&n>0)||!Number.isInteger(zoom)||zoom<0||zoom>8)
        throw Error('Invalid camera, dimensions or zoom');
    if(o['dynmap-grid']){
        if(!o.tiles||o.zoom==null||o.span!=null)throw Error('--dynmap-grid needs --tiles and --zoom without --span');
        center=dynmapCenter(center,az,pitch,zoom);
    }
    const ticks=o['world-time'];
    if(ticks!=null&&(o['sun-az']!=null||o['sun-alt']!=null||!Number.isInteger(ticks)))throw Error('Choose integer --world-time or explicit sun angles');
    const sun=ticks!=null?overworldSun(ticks):[o['sun-az']??get('sunAz',225),o['sun-alt']??get('sunAlt',49)];
    if(!sun.every(Number.isFinite)||ticks==null&&(sun[1]<0||sun[1]>90))throw Error('Invalid sun angle');
    sun[0]=(sun[0]%360+360)%360;
    return {width,height,center,span,az,pitch,sun,shadows:!o['no-shadows']&&sun[1]>0,output:path.resolve(o.output),site:path.resolve(o.site),data};
}
async function render(job,capture){
    const {site,data,output}=job;
    delete job.site;delete job.data;
    const page=fs.readFileSync(path.join(__dirname,'viewer.html'),'utf8')
        .replace('/*DATASET*/',()=>data).replace('/*VIEWER*/',()=>'window.requestAnimationFrame=()=>0;\n'+fs.readFileSync(path.join(__dirname,'viewer.js'),'utf8'));
    // Use the same published-name allowlist as the Java web host.
    let db,lookup;
    if(fs.existsSync(site+'.sqlite')){
        const {DatabaseSync}=require('node:sqlite');
        db=new DatabaseSync(site+'.sqlite',{readOnly:true});
        db.exec('PRAGMA busy_timeout=10000');
        if(db.prepare("SELECT 1 FROM sqlite_master WHERE type='table' AND name='published'").get())
            lookup=db.prepare('SELECT body FROM published JOIN blobs USING(hash) WHERE name=?');
    }
    const server=http.createServer((req,res)=>{
        if(req.url==='/export.html'){res.writeHead(200,{'Content-Type':'text/html; charset=utf-8'});res.end(page);return}
        if(!/^\/pack-[a-f0-9]{64}\.bin$/.test(req.url)&&!/^\/[a-z0-9-]+-[a-f0-9]{64}\.(bin|json)\.gz$/.test(req.url)){res.writeHead(404);res.end();return}
        if(lookup){
            try{
                const row=lookup.get(req.url.slice(1));
                if(row){res.end(row.body);return}
            }catch(e){console.error(e.message);res.writeHead(503);res.end();return}
        }
        const stream=fs.createReadStream(path.join(site,req.url.slice(1)));
        stream.on('error',()=>{res.writeHead(404);res.end()});stream.pipe(res);
    });
    fs.mkdirSync(path.dirname(output),{recursive:true});
    const temp=fs.mkdtempSync(path.join(path.dirname(output),'.maimap-picture-'));
    try{
        server.listen(0,'127.0.0.1');await once(server,'listening');
        job.url='http://127.0.0.1:'+server.address().port+'/export.html';
        job.output=path.join(temp,'image.png');
        await capture();
        fs.renameSync(job.output,output);
        console.log('Saved '+job.width+' × '+job.height+' PNG to '+output);
    }finally{server.close();db?.close();fs.rmSync(temp,{recursive:true,force:true})}
}
module.exports={options,render,dynmapCenter,overworldSun};
