"""Generate a speculative area in an isolated Forge process and export only the map."""
import argparse
import gzip
import math
import json
from pathlib import Path
import queue
import re
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import time
from anvil import chunk,level

HERE=Path(__file__).resolve().parent


def prepare(server,world,scratch,x,z,*,move_spawn=True):
    # Copy mod configs as mods can rewrite them even during startup.
    for folder in ('config','libraries'):
        shutil.copytree(server/folder,scratch/folder)
    for folder in ('scripts','resources','structures'):
        if (server/folder).is_dir():shutil.copytree(server/folder,scratch/folder)
    (scratch/'mods').mkdir()
    for jar in (server/'mods').glob('*.jar'):
        if jar.name.lower().startswith('dynmap'):continue
        shutil.copy2(jar,scratch/'mods'/jar.name)
    metadata=level(world)
    version=next((mod['ModVersion'] for mod in metadata.get('FML',{}).get('ModList',[]) if mod['ModId']=='forge'),None)
    if not version:raise ValueError('The overworld save has no recorded Forge version')
    forge=server/f'forge-1.12.2-{version}-universal.jar'
    if not forge.is_file():raise FileNotFoundError(f'Missing matching Forge server JAR: {forge}')
    for path in (forge,server/'minecraft_server.1.12.2.jar',server/'eula.txt'):
        shutil.copy2(path,scratch/path.name)
    (scratch/'server.properties').write_text('server-ip=127.0.0.1\nserver-port=0\nlevel-name=world\nonline-mode=true\nwhite-list=true\nenable-rcon=false\nenable-query=false\nallow-nether=false\nview-distance=3\nmax-tick-time=-1\n')
    out=scratch/'world'
    out.mkdir()
    raw=gzip.decompress((world/'level.dat').read_bytes())
    data=metadata['Data']
    for key,value in ([('SpawnX',x),('SpawnZ',z)] if move_spawn else []):
        tag=b'\x03'+struct.pack('>H',len(key))+key.encode()
        # Match both the NBT tag header and the original world-spawn value.
        original=tag+struct.pack('>i',data[key])
        if raw.count(original)!=1:raise ValueError(f'Ambiguous {key} in level.dat')
        raw=raw.replace(original,tag+struct.pack('>i',value),1)
    (out/'level.dat').write_bytes(gzip.compress(raw))
    for name in ('jed_level.dat','DimensionalControlPreset.txt'):
        if (world/name).exists():shutil.copy2(world/name,out/name)
    if (world/'data').is_dir():shutil.copytree(world/'data',out/'data')
    return forge.name


def generate(server,world,scratch,x,z,size,java,*,batches=None,regions=None):
    jar=prepare(server,world,scratch,x,z,move_spawn=batches is None)
    if regions is not None:shutil.copytree(regions,scratch/'world/region')
    if batches is None:batches=[(x,z,(math.ceil(size/16)+6)**2)]
    jobs=iter(batches)
    messages=queue.Queue()
    with (scratch/'generator.log').open('w') as log:
        process=subprocess.Popen([java,'-Xms512m','-Xmx5g','-XX:ActiveProcessorCount=4','-Djava.awt.headless=true','-jar',jar,'nogui'],
                cwd=scratch,stdin=subprocess.PIPE,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,errors='replace')
        def read():
            for line in process.stdout:
                log.write(line)
                if re.search(r'Done \(|Finished generating|Failed to bind|FAILED TO BIND|Failed to start|Exception|Missing Mods',line):
                    messages.put(line.strip())
            messages.put(None)
        reader=threading.Thread(target=read,daemon=True)
        reader.start()
        completed=0
        done=False;last='starting Forge';deadline=time.monotonic()+360
        try:
            while time.monotonic()<deadline:
                try:line=messages.get(timeout=1)
                except queue.Empty:continue
                if line is None:break
                last=line
                if 'Done (' in line or 'Finished generating' in line:
                    if 'Finished generating' in line:
                        completed+=1
                        print(f'Generated batch {completed}/{len(batches)}',flush=True)
                    job=next(jobs,None)
                    if job is None:
                        process.stdin.write('save-all flush\nstop\n');process.stdin.flush()
                        process.wait(timeout=180);done=True;break
                    bx,bz,count=job
                    deadline=time.monotonic()+max(360,count*2)
                    process.stdin.write(f'forge generate {bx} 70 {bz} {count} 0 100\n');process.stdin.flush()
            if not done or process.returncode:
                raise RuntimeError('Isolated Forge generation failed: '+last)
        finally:
            if process.poll() is None:
                process.terminate()
                try:process.wait(timeout=15)
                except subprocess.TimeoutExpired:process.kill();process.wait()
            reader.join(timeout=5)
        log.flush()


def compare_neighbors(saved,predicted,x,z):
    comparisons=[]
    for cz in range(z//16-8,z//16+9):
        for cx in range(x//16-8,x//16+9):
            original=chunk(saved,cx,cz)
            if not original:continue
            fresh=chunk(predicted,cx,cz)
            if not fresh:continue
            old_h=struct.unpack('>256i',original['HeightMap'])
            new_h=struct.unpack('>256i',fresh['HeightMap'])
            comparisons.append(dict(chunk=[cx,cz],biomes_equal=sum(a==b for a,b in zip(original['Biomes'],fresh['Biomes'])),
                                    heights_equal=sum(a==b for a,b in zip(old_h,new_h))))
            if len(comparisons)==8:return comparisons
    return comparisons


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('x',type=int);p.add_argument('z',type=int)
    p.add_argument('--size',type=int,default=64,choices=range(16,193),metavar='16..192')
    p.add_argument('--server',type=Path,required=True,help='Path to the Minecraft server installation');p.add_argument('--output',type=Path,required=True)
    p.add_argument('--java',default='/usr/lib/jvm/java-8-openjdk/jre/bin/java')
    args=p.parse_args()
    server=args.server.resolve();world=server/'world';s=args.size
    x0,z0=args.x-s//2,args.z-s//2
    for z in range(z0//16,(z0+s-1)//16+1):
        for x in range(x0//16,(x0+s-1)//16+1):
            if chunk(world,x,z) is not None:
                p.error('This preview is for wholly unexplored areas; a saved chunk overlaps the request.')
    with tempfile.TemporaryDirectory(prefix='surface-worldgen-') as tmp:
        scratch=Path(tmp)
        start=time.monotonic()
        try:generate(server,world,scratch,args.x,args.z,s,args.java)
        except Exception:
            log=scratch/'generator.log'
            if log.exists():
                lines=log.read_text(errors='replace').splitlines()
                relevant=[l for l in lines if any(t in l for t in ('Caused by:', 'FAILED TO BIND', 'Encountered an unexpected exception','LoaderException','Missing Mods','missing registry','/FATAL]'))]
                print('\n'.join(relevant[-24:]),file=sys.stderr)
            raise
        for z in range((z0-1)//16,(z0+s)//16+1):
            for x in range((x0-1)//16,(x0+s)//16+1):
                if chunk(scratch/'world',x,z) is None:raise ValueError('Worldgen did not fill the requested context border')
        generation_seconds=round(time.monotonic()-start,1)
        subprocess.run([sys.executable,str(HERE/'build.py'),'--server',str(server),'--world',str(scratch/'world'),
            '--exterior-air','10','--area','Seed prediction',str(args.x),str(args.z),'--size',str(s),'--output',str(args.output)],check=True)
        report=args.output.with_suffix('.json')
        info=json.loads(report.read_text())
        info['prediction']=dict(generator=level(world)['Data']['generatorName'],generation_seconds=generation_seconds,
            saved_neighbor_check=compare_neighbors(world,scratch/'world',args.x,args.z))
        report.write_text(json.dumps(info,indent=2)+'\n')


if __name__=='__main__':main()
