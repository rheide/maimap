"""Add a render-asset page and exact starter chunks to a portable vanilla seed bundle."""
import argparse
import base64
import gzip
import json
from pathlib import Path
import queue
import shutil
import struct
import subprocess
import tempfile
import threading


def render_asset_page(files,read):
    models={k[6:]:json.loads(gzip.decompress(read(k))) for k in files if k.startswith('model/')}
    images={k[8:]:base64.b64encode(read(k)).decode() for k in files if k.startswith('texture/')}
    return gzip.compress(json.dumps([models,images],separators=(',',':')).encode(),mtime=0)


def generate(root,metadata,seed,center,radius,java):
    game=root/str(seed);game.mkdir()
    exchange=game/'exchange';exchange.mkdir()
    (game/'eula.txt').write_text('eula=true\n')
    (game/'server.properties').write_text(
        'server-ip=127.0.0.1\nserver-port=0\nonline-mode=false\nmax-tick-time=-1\n'
        +f"level-type={metadata['generator']}\ngenerator-settings={metadata['settings']}\n"
        +f"generate-structures={str(metadata['features']).lower()}\nlevel-seed={seed}\n")
    coords=sorted(((cx,cz) for cx in range(center[0]-radius,center[0]+radius+1)
                    for cz in range(center[1]-radius,center[1]+radius+1)),
                   key=lambda p:((p[0]-center[0])**2+(p[1]-center[1])**2,p[1],p[0]))
    process=subprocess.Popen([java,'-Xmx512m','-XX:ActiveProcessorCount=2',f'-Datlas.seed={seed}',
        f'-Datlas.exchange={exchange}',f'-javaagent:{root}/j/seed-agent.jar','-jar',str(root/'j/minecraft_server.1.12.2.jar'),'nogui'],
        cwd=game,stdout=subprocess.PIPE,stderr=subprocess.STDOUT,text=True,errors='replace')
    events=queue.Queue()
    def read():
        with (game/'worker.log').open('w') as out:
            for line in process.stdout:
                out.write(line)
                if 'ATLAS_' in line:events.put(line)
        events.put('')
    reader=threading.Thread(target=read,daemon=True);reader.start()
    def expect(marker):
        line=events.get(timeout=120)
        if marker not in line:raise RuntimeError('Vanilla worker stopped: '+line)
    try:
        expect('ATLAS_READY')
        for x,z in coords:
            tmp=exchange/'next';tmp.write_text(f'{x} {z}');tmp.replace(exchange/'request')
            expect(f'ATLAS_CHUNK {x} {z}')
            raw=(exchange/'chunk.gz').read_bytes()
            if struct.unpack('>ii',gzip.decompress(raw)[:8])!=(x,z):raise ValueError('Unexpected chunk coordinates')
            yield f'starter/{seed}/{x},{z}',raw
    finally:
        process.kill();process.wait();reader.join()


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('bundle',type=Path);parser.add_argument('output',type=Path)
    parser.add_argument('--seed',type=int,action='append',default=[])
    parser.add_argument('--chunk-center',type=int,nargs=2,default=(0,0))
    parser.add_argument('--radius',type=int,default=4,help='starter radius in chunks')
    parser.add_argument('--java',default='/usr/lib/jvm/java-8-openjdk/jre/bin/java')
    args=parser.parse_args()
    if args.radius<0 or any(not -(2**63)<=s<2**63 for s in args.seed):parser.error('invalid radius or Java seed')
    args.output.parent.mkdir(parents=True,exist_ok=True)
    with args.bundle.open('rb') as src,tempfile.TemporaryDirectory(dir=args.output.parent) as tmp:
        root=Path(tmp).resolve()
        if src.read(8)!=b'MAIMAP01':parser.error('invalid bundle')
        n=struct.unpack('<I',src.read(4))[0];directory=json.loads(src.read(n));base=src.tell()
        files=directory['files'];meta=directory['metadata']
        if (meta['profile'],meta['version'])!=('vanilla','1.12.2'):parser.error('requires vanilla 1.12.2')
        def part(name):
            off,size=files[name];src.seek(base+off);return src.read(size)
        assets=render_asset_page(files,part)
        if args.seed:
            subprocess.run(['bsdtar','-xf','-','-C',str(root),'j/seed-agent.jar','j/minecraft_server.1.12.2.jar'],
                           input=part('initrd.gz'),check=True)
        # Append new entries without changing the relative offsets of the original payloads.
        src.seek(0,2);offset=src.tell()-base
        with (root/'extra').open('wb') as extra:
            def add(key,body):
                files[key]=[offset+extra.tell(),len(body)];extra.write(body)
            add('render-assets.gz',assets)
            for seed in dict.fromkeys(args.seed):
                for key,raw in generate(root,meta,seed,args.chunk_center,args.radius,args.java):add(key,raw)
        header=json.dumps(directory,separators=(',',':')).encode()
        with (root/'bundle').open('wb') as out:
            out.write(b'MAIMAP01'+struct.pack('<I',len(header))+header)
            src.seek(base);shutil.copyfileobj(src,out,1024*1024)
            with (root/'extra').open('rb') as extra:shutil.copyfileobj(extra,out)
        (root/'bundle').replace(args.output)
        print(len(assets),'compressed render asset bytes;',sum(k.startswith('starter/') for k in files),'starter chunks')


if __name__=='__main__':main()
