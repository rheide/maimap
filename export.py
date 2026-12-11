"""Export 1.12.2 world generation inputs and browser assets from a server installation."""
import argparse
import base64
import gzip
import hashlib
import json
from pathlib import Path
from os.path import relpath
import shutil
import struct
import subprocess
import sys
import urllib.request
import tempfile
from anvil import level
from materials import Catalog
from native_assets import find_client
from seed.runtime import runtime
from seed.vanilla_pack import render_asset_page

HERE=Path(__file__).resolve().parent
# These directories hold world generation settings for the supported pack.
PACK_CONFIG=('biomesoplenty','cofh/world','justenoughdimensions','lostcities','thaumcraft_world.cfg','overworld-0.cfg')
def compact(value):
    return json.dumps(value,separators=(',',':'),ensure_ascii=True).encode()

def compressed(value):
    return gzip.compress(compact(value),compresslevel=3,mtime=0)

def put_bundle(path,metadata,files):
    index={};offset=0
    for name,source in files.items():
        size=source.stat().st_size if isinstance(source,Path) else len(source)
        index[name]=[offset,size]
        offset+=size
    header=compact(dict(metadata=metadata,files=index))
    with tempfile.NamedTemporaryFile(dir=path.parent,delete=False) as out:
        temp=Path(out.name)
        try:
            out.write(b'MAIMAP01'+struct.pack('<I',len(header))+header)
            for source in files.values():
                if isinstance(source,Path):
                    with source.open('rb') as stream:shutil.copyfileobj(stream,out)
                else:out.write(source)
            out.flush()
            temp.replace(path)
        finally:temp.unlink(missing_ok=True)

def render_assets(server,registry,client,tint_file=None):
    catalog=Catalog(server,registry,client=client,native_only=True,tint_file=tint_file)
    catalog.generic_assets=True
    files={};missing={}
    for bid,name in sorted(registry.items()):
        rows=[];unique=[];seen={}
        for meta in range(16):
            idx=catalog.material(bid*16+meta)
            row=dict(catalog.rows[idx])
            row.pop('meta')
            if row['source']=='unresolved':missing.setdefault(name,[]).append(meta)
            value=compact(row)
            if value not in seen:
                seen[value]=len(unique);unique.append(row)
            rows.append(seen[value])
        files['model/'+name]=compressed([rows,unique])
        catalog.ids.clear();catalog.rows.clear()
    for i,(name,data) in enumerate(catalog.assets):files['texture/'+str(i)]=base64.b64decode(data)
    return files,missing

def prewarm_vanilla(cache,vm,binaries,metadata):
    import os
    from shlex import split
    settings='\n'.join(['server-port=0','online-mode=false','max-tick-time=-1','level-name=world',
                        'generate-structures='+str(metadata['features']).lower(),'level-type='+metadata['generator'],
                        'generator-settings='+metadata['settings'],'level-seed=1'])+'\n'
    worker=(HERE/'seed/worker.js').read_text().replace('/*GUEST_SCRIPT*/',json.dumps((HERE/'seed/guest.sh').read_text()))
    signature=hashlib.sha256(compact([metadata['signature'],settings,hashlib.sha256(vm).hexdigest(),worker])).hexdigest()
    output=cache/('vanilla-preworld-'+signature+'.gz')
    if output.is_file():return output
    with tempfile.TemporaryDirectory(dir=cache) as tmp:
        root=Path(tmp);(root/'worker.js').write_text(worker);(root/'vm.cjs').write_bytes(vm)
        files={};offset=0
        for key,body in binaries.items():
            (root/key).write_bytes(body);files[key]=[offset,len(body)];offset+=len(body)
        (root/'job.json').write_bytes(compact(dict(type='boot',profile='vanilla',seed='1',prepare=True,files=files,base=0,settings=settings)))
        subprocess.run([*split(os.environ.get('MAIMAP_NODE','node')),str(HERE/'seed/prewarm.cjs'),str(root),str(root/'checkpoint.gz')],check=True)
        (root/'checkpoint.gz').replace(output)
    return output

def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server',type=Path,required=True)
    parser.add_argument('--world',type=Path)
    parser.add_argument('--server-jar',type=Path,help='Path to the vanilla 1.12.2 server JAR')
    parser.add_argument('--area',nargs=3,type=int,metavar=('X','Z','WIDTH'),help='Include a saved district centered at X/Z (128–5000 blocks wide)')
    parser.add_argument('--worker-game',type=Path,help='Export registered block colors and optional camera captures from a matching render worker')
    parser.add_argument('--tints',type=Path,help='Reuse an exported block-tints.json')
    parser.add_argument('--capture-region',action='store_true',help='Capture the entire --area through the private render worker')
    parser.add_argument('--flowing-water',action='store_true',help='Capture spreading and falling vanilla water and its immediate neighbours in --area')
    parser.add_argument('--capture-block',action='append',help='Capture every saved instance of a registry name in --area (repeatable)')
    parser.add_argument('--camera',nargs=3,type=int,action='append',metavar=('X','Y','Z'))
    parser.add_argument('--capture',type=Path,help='Matching Minecraft render-worker capture for saved geometry')
    parser.add_argument('--output',type=Path,default=HERE/'seed-export')
    parser.add_argument('--client',type=Path,default=find_client())
    parser.add_argument('--vanilla-starter-seed',type=int,action='append',default=[],help='Include exact vanilla origin chunks for this seed (repeatable)')
    parser.add_argument('--prewarm-vanilla',action='store_true',help='Prepare a reusable browser VM before Minecraft reads the seed (requires Node)')
    parser.add_argument('--cache',type=Path,default=Path.home()/'.cache/maimap/runtime')
    parser.add_argument('--javac',default=shutil.which('javac'))
    parser.add_argument('--config',action='append',default=[],help='Additional config path relative to server/config to include in the offline pack')
    args=parser.parse_args();root=args.server.resolve()
    if not args.javac:
        jdks=sorted((Path.home()/'.var/app/org.prismlauncher.PrismLauncher').glob('**/java-runtime-*/bin/javac'))
        args.javac=str(jdks[-1]) if jdks else None
    if not args.javac:parser.error('Install a JDK or pass --javac')
    if not args.client or not args.client.is_file():parser.error('Pass --client pointing to a matching 1.12.2 client JAR')
    serverjar=args.server_jar or next((f for f in [root/'minecraft_server.1.12.2.jar',root/'server.jar'] if f.is_file()),None)
    if not serverjar or not serverjar.is_file():parser.error('Pass --server-jar for this installation')
    if args.world is None:
        properties=root/'server.properties'
        values=dict(line.split('=',1) for line in properties.read_text(errors='replace').splitlines() if '=' in line and not line.startswith('#')) if properties.is_file() else {}
        args.world=root/values.get('level-name','world')
    world=level(args.world)
    if world['Data'].get('Version',{}).get('Name')!='1.12.2':parser.error('This exporter supports 1.12.2')
    forge_version=next((m['ModVersion'] for m in world.get('FML',{}).get('ModList',[]) if m['ModId']=='forge'),None)
    forge=root/('forge-1.12.2-'+forge_version+'-universal.jar') if forge_version else None
    if forge and not forge.is_file():parser.error('Missing the Forge JAR recorded by the save: '+forge.name)
    # The instrumentation agent uses ASM. A vanilla-only installation may supply it via the JDK class path separately.
    asm=next(iter((root/'libraries').rglob('asm-debug-all-5.2.jar')),None)
    if not asm:
        asm=args.cache/'asm-debug-all-5.2.jar'
        if not asm.is_file():
            args.cache.mkdir(parents=True,exist_ok=True)
            payload=urllib.request.urlopen('https://repo.maven.apache.org/maven2/org/ow2/asm/asm-debug-all/5.2/asm-debug-all-5.2.jar',timeout=60).read()
            if hashlib.sha256(payload).hexdigest()!='254b82bec9da4f8efbc8b1f93ab2b87f7465227a82b36cf3d05d9e77a0e8dd2e':raise ValueError('ASM checksum mismatch')
            asm.write_bytes(payload)
    if args.flowing_water and not (args.worker_game and args.area):parser.error('--flowing-water needs --area and --worker-game')
    if args.capture_region and (not args.worker_game or not args.area or args.camera or args.capture):parser.error('--capture-region needs --area and --worker-game')
    if args.capture_block and (not args.worker_game or not args.area or args.camera or args.capture or args.capture_region):parser.error('--capture-block needs --area and --worker-game and its own capture output')
    if args.camera and not (args.worker_game and args.area):parser.error('--camera needs --worker-game and --area')
    if args.worker_game:
        from capture_area import collect,collect_region,collect_matching,export_tints
        folder=args.output.with_suffix('.capture')
        if args.capture_block:
            x,z,width=args.area
            args.capture=collect_matching(root,args.world,args.worker_game,(x-width//2,z-width//2,width,width),args.capture_block,folder/'capture.json')
            args.tints=folder/'block-tints.json'
        elif args.capture_region:
            x,z,width=args.area
            args.capture=collect_region(root,args.world,args.worker_game,(x-width//2,z-width//2,width,width),folder/'capture.json')
            args.tints=folder/'block-tints.json'
        elif args.camera:
            if args.capture:parser.error('Use an existing capture or request camera captures')
            args.capture=collect(root,args.world,args.worker_game,args.camera,folder/'capture.json')
            args.tints=folder/'block-tints.json'
        elif not args.flowing_water:
            args.tints=export_tints(args.worker_game,folder/'block-tints.json')
        if args.flowing_water and not args.capture_region:
            x,z,width=args.area
            bounds=(x-width//2,z-width//2,width,width)
            water=collect_matching(root,args.world,args.worker_game,bounds,{'minecraft:water','minecraft:flowing_water'},
                                   folder/'water'/'capture.json',flowing=True)
            if args.capture and args.capture.resolve()!=water.resolve():
                inputs=[relpath(source.resolve(),folder.resolve()) for source in (args.capture,water)]
                with tempfile.NamedTemporaryFile('w',dir=folder,delete=False) as tmp:
                    json.dump({'captures':inputs},tmp)
                digest=hashlib.sha256(compact(inputs)).hexdigest()[:16]
                args.capture=folder/f'with-water-{digest}.json'
                Path(tmp.name).replace(args.capture)
            else:
                args.capture=water
            args.tints=args.tints or water.parent/'block-tints.json'
    elif args.capture and not args.tints and (args.capture.parent/'block-tints.json').is_file():
        args.tints=args.capture.parent/'block-tints.json'
    site=args.output
    if args.area:
        if not 128<=args.area[2]<=5000:parser.error('Area width must be 128–5000')
        args.output=site/'seed'
    args.output.mkdir(exist_ok=True,parents=True)
    private_vanilla=bool(args.prewarm_vanilla or args.vanilla_starter_seed)
    build_public_vanilla(args.output/'vanilla',args.cache,asm,args.javac)
    binaries=runtime(args.cache,serverjar,asm,args.javac) if forge or private_vanilla else {}
    vm=binaries.pop('vm.js',None)
    entries=world.get('FML',{}).get('Registries',{}).get('minecraft:blocks',{}).get('ids',[])
    if entries:
        registry={v['V']:v['K'] for v in entries}
    else:
        with tempfile.TemporaryDirectory() as tmp:
            classes=Path(tmp)
            subprocess.run([args.javac,'-source','8','-target','8','-Xlint:-options','-d',classes,HERE/'seed/VanillaRegistry.java'],check=True)
            java=Path(args.javac).resolve().with_name('java')
            output=classes/'blocks.tsv'
            subprocess.run([java,'-cp',str(classes)+':'+str(serverjar.resolve()),'local.maimap.seed.VanillaRegistry',output],cwd=classes,check=True)
            registry={int(key):name for key,name in (line.split('\t') for line in output.read_text().splitlines())}
    profiles=(['vanilla'] if private_vanilla else [])+(['forge'] if forge else [])
    for profile in profiles:
        is_forge=profile=='forge'
        info=world['Data']
        selected=registry if is_forge else {i:n for i,n in registry.items() if n.startswith('minecraft:')}
        with tempfile.TemporaryDirectory() as empty:
            assets,missing=render_assets(root if is_forge else Path(empty),selected,args.client,args.tints if is_forge or not forge else None)
        metadata=dict(profile=profile,version='1.12.2',generator=info['generatorName'] if is_forge or not forge else 'DEFAULT',
                      settings=info.get('generatorOptions','') if is_forge or not forge else '',
                      features=bool(info.get('MapFeatures',1)) if is_forge else True,seed=str(info['RandomSeed']))
        files={**binaries,**assets}
        if not is_forge:
            files['render-assets.gz']=render_asset_page(assets,assets.__getitem__)
        if is_forge:
            files['pack/forge.jar']=forge
            for folder in ('mods','libraries'):
                for f in sorted((root/folder).rglob('*.jar')):
                    if folder=='mods' and f.name.lower().startswith(('dynmap','surfaceatlas-bridge')):continue
                    files['pack/'+f.relative_to(root).as_posix()]=f
            for relative in [*PACK_CONFIG,*args.config]:
                cfg=(root/'config'/relative).resolve()
                if not cfg.is_relative_to(root/'config'):parser.error('Config path must be inside server/config')
                for f in (sorted(cfg.rglob('*')) if cfg.is_dir() else [cfg]):
                    if f.is_file() and not f.is_symlink():files['pack/'+f.relative_to(root).as_posix()]=f
        report=dict(metadata=metadata,unresolved=missing,models=len(selected),textures=sum(k.startswith('texture/') for k in assets),
                    inputs={k:hashlib.file_digest(v.open('rb'),'sha256').hexdigest() for k,v in files.items() if isinstance(v,Path)})
        metadata['signature']=hashlib.sha256(compact([report['inputs'],hashlib.sha256(binaries['initrd.gz']).hexdigest(),metadata])).hexdigest()
        if profile=='vanilla' and args.prewarm_vanilla:
            files['preworld.gz']=prewarm_vanilla(args.cache,vm,binaries,metadata)
        files['report.json']=compact(report)
        bundle=args.output/(profile+'.maimap')
        put_bundle(bundle,metadata,files)
        if not is_forge and args.vanilla_starter_seed:
            cmd=[sys.executable,str(HERE/'seed/vanilla_pack.py'),str(bundle),str(bundle)]
            for seed in args.vanilla_starter_seed:cmd+=['--seed',str(seed)]
            subprocess.run(cmd,check=True)
        (args.output/(profile+'-report.json')).write_bytes(compact(report))
        print(profile,len(selected),'blocks,',len(missing),'with one or more unresolved metadata values',flush=True)
    index={}
    for region in (args.world or root/'world').joinpath('region').glob('r.*.*.mca'):
        _,rx,rz,_=region.name.split('.')
        with region.open('rb') as f:header=f.read(4096)
        if len(header)!=4096:raise ValueError('Truncated region header: '+str(region))
        bits=bytearray(128)
        for i in range(1024):
            if any(header[i*4:i*4+3]):bits[i>>3]|=1<<(i&7)
        if any(bits):index[rx+','+rz]=base64.b64encode(bits).decode()
    (args.output/'regions.gz').write_bytes(compressed(index))
    if vm:write_page(args.output,vm)
    else:(args.output/'index.html').write_text('<meta charset=utf-8><script>location.replace("vanilla/"+location.search)</script><a href="vanilla/">Vanilla seed explorer</a>')
    if args.area:
        x,z,width=args.area
        cmd=[sys.executable,str(HERE/'district.py'),'--server',str(root),'--world',str(args.world or root/'world'),'--center',str(x),str(z),'--size',str(width),'--site',str(site),'--verify']
        if args.tints:cmd.extend(['--tints',str(args.tints)])
        if args.capture:cmd.extend(['--capture',str(args.capture)])
        subprocess.run(cmd,check=True)


def build_public_vanilla(output,cache,asm,javac):
    files=runtime(cache,None,asm,javac)
    vm=files.pop('vm.js')
    metadata=dict(profile='vanilla',publicVanilla=True,version='1.12.2',generator='DEFAULT',settings='',features=True,
                  signature='public-v1-'+hashlib.sha256(files['initrd.gz']).hexdigest())
    output.mkdir(parents=True,exist_ok=True)
    put_bundle(output/'runtime.maimap',metadata,files)
    (output/'runtime.maimap').chmod(0o644)
    write_page(output,vm,public=True)


def write_page(output,vm,vanilla_bundle='vanilla.maimap',public=False):
    template=(HERE/'viewer.html').read_text()
    form=(HERE/'seed/form.html').read_text().replace('<form id="launcher">',f'<form id="launcher" data-vanilla-bundle="{vanilla_bundle}">').replace('href="vanilla.maimap"',f'href="{vanilla_bundle}"')
    if public:
        form=form.split('</style>')[0]+'</style>'+(HERE/'seed/public-form.html').read_text()
    scripts=(HERE/'seed/explorer.js').read_text()
    if public:scripts=(HERE/'seed/official.js').read_text()+'\n'+(HERE/'seed/sampling.js').read_text()+'\n'+scripts
    worker=(HERE/'seed/worker.js').read_text().replace('/*GUEST_SCRIPT*/',json.dumps((HERE/'seed/guest.sh').read_text()))
    # All executable scripts are included in this HTML so file:// works offline.
    page=template.replace('<header>',form+'<header>').replace('/*DATASET*/','{"scenes":[],"materials":[],"images":[],"seedMode":true}').replace('/*VIEWER*/',(HERE/'viewer.js').read_text().replace('init().catch(fail);','')+'\n'+scripts)
    encoded=base64.b64encode(vm+b'\n'+worker.encode()).decode()
    page=page.replace('/*WORKER_BASE64*/',encoded).replace('Surface Atlas','Maimap')
    if public:page=page.replace('"seedMode":true','"seedMode":true,"publicVanilla":true')
    (output/'index.html').write_text(page)
    if public:return
    (output/'generator-worker.js').write_bytes(vm+b'\n'+worker.encode())
    (output/'district-client.js').write_text((HERE/'seed/explorer.js').read_text().replace('/*WORKER_BASE64*/',''))

if __name__=='__main__':main()
