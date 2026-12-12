"""Schedule private Forge captures as the live publisher consumes saved chunks."""
import argparse
from concurrent.futures import ThreadPoolExecutor, wait, FIRST_COMPLETED
from contextlib import ExitStack, closing
import fcntl
import gzip
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import time
import traceback

from anvil import level
from capture_area import capture_positions, visit
from capture_preview import pack_matching
from live_capture import connected_blocks, snapshot
from live_refresh import DATA, publish


def install(db):
    # The publisher acknowledges bridge events only after observing a saved
    # chunk. Synthetic rebuilds have latest=0 and must never feed back.
    db.executescript("""
        CREATE TABLE IF NOT EXISTS dirty(x,z,first,latest,primary key(x,z));
        CREATE TABLE IF NOT EXISTS render_queue(
            x INTEGER, z INTEGER, version INTEGER, retry INTEGER DEFAULT 0,
            PRIMARY KEY(x,z));
        CREATE TABLE IF NOT EXISTS render_inputs(
            x INTEGER, z INTEGER, digest BLOB, PRIMARY KEY(x,z));
        CREATE TRIGGER IF NOT EXISTS render_after_save AFTER DELETE ON dirty
        WHEN OLD.latest>0 BEGIN
            INSERT INTO render_queue(x,z,version) VALUES(OLD.x,OLD.z,1)
            ON CONFLICT(x,z) DO UPDATE SET version=version+1;
        END;
        CREATE TRIGGER IF NOT EXISTS render_intermediate_save AFTER UPDATE OF first ON dirty
        WHEN NEW.latest>0 AND NEW.first>OLD.first BEGIN
            INSERT INTO render_queue(x,z,version) VALUES(NEW.x,NEW.z,1)
            ON CONFLICT(x,z) DO UPDATE SET version=version+1;
        END;
    """)


def neighborhood(x,z,scene):
    # Disjoint chunk outputs let workers finish in any order. Include joins
    # across edges, including diagonals and partial tiles at the map boundary.
    for cx in range(x-1,x+2):
        for cz in range(z-1,z+2):
            left=max(cx*16,scene['x'])
            front=max(cz*16,scene['z'])
            right=min(cx*16+15,scene['x']+scene['size']-1)
            back=min(cz*16+15,scene['z']+scene['size']-1)
            if left<=right and front<=back:
                yield (cx,cz),(left,0,front,right,255,back)


def check_blocks(path,lines):
    for record in json.loads(path.read_text()):
        pos=tuple(str(v).encode() for v in record['position'])
        expected=lines[pos].split()[3].decode()
        if record['block']!=expected:
            raise ValueError(f"Unloaded or stale client at {record['position']}: expected {expected}, got {record['block']}")


def render(game,world,registry,connected,regions):
    changed={}
    points=set()
    lines={}
    for key,(bounds,old) in regions.items():
        coords,body=snapshot(world,registry,bounds,connected)
        digest=hashlib.sha256(body).digest()
        if digest==old:continue
        changed[key]=digest
        points.update(coords)
        for line in body.splitlines():
            fields=line.split()
            if not fields:continue
            pos=tuple(fields[:3])
            if pos not in lines or len(fields)==6:lines[pos]=line
    if not points:return changed,None
    coords=sorted(points)
    with tempfile.TemporaryDirectory() as tmp:
        folder=Path(tmp)
        request=game/'maimap-capture'/'capture-snapshot.txt'
        publish(request,b'\n'.join(lines.values())+b'\n')
        try:
            for attempt in range(2):
                try:
                    capture_positions(game,coords,folder/'blocks.json',snapshot=True)
                    check_blocks(folder/'blocks.json',lines)
                    break
                except ValueError as exc:
                    message=str(exc).lower()
                    if attempt or not any(hint in message for hint in ('unloaded','outside loaded','did not load')):raise
                    x,_,z=coords[len(coords)//2]
                    visit(game,x,z)
        finally:
            request.unlink(missing_ok=True)
        manifest=folder/'capture.json'
        manifest.write_text('{"captures":["blocks.json"]}')
        pack_matching(manifest,folder/'models.gz')
        return changed,json.loads(gzip.decompress((folder/'models.gz').read_bytes()))


def combine(old,new,changed):
    result=dict(shapes={},sprites={},appearances=[],placements=[])
    indices={}
    for packet in (old,new):
        if not packet:continue
        for x,y,z,i in packet['placements']:
            if packet is old and (x//16,z//16) in changed:continue
            name,shape,colors=packet['appearances'][i]
            if shape not in result['shapes']:
                faces=packet['shapes'][shape]
                result['shapes'][shape]=faces
                for face in faces:
                    result['sprites'][face[1]]=packet['sprites'][face[1]]
            key=name,shape,colors
            if key not in indices:
                indices[key]=len(indices)
                result['appearances'].append(key)
            result['placements'].append([x,y,z,indices[key]])
    return result


def finish(db,site,jobs,changed,packet):
    path=site.with_suffix('.live-render.json.gz')
    if changed:
        old=json.loads(gzip.decompress(path.read_bytes())) if path.exists() else None
        if packet or old and any((x//16,z//16) in changed for x,y,z,i in old['placements']):
            merged=combine(old,packet,changed)
            publish(path,gzip.compress(json.dumps(merged,separators=(',',':')).encode(),mtime=0))
            with db:
                db.executemany('insert into dirty values(?,?,0,0) on conflict(x,z) do update set first=0',changed)
    with db:
        db.executemany('insert or replace into render_inputs values(?,?,?)',
                       ((x,z,digest) for (x,z),digest in changed.items()))
        db.executemany('delete from render_queue where x=? and z=? and version=?',jobs)


def run(db,site,scene,games,world,registry,connected):
    running={}
    free=list(games)
    with ThreadPoolExecutor(len(games)) as pool:
        while True:
            busy=set()
            for game,jobs,regions in running.values():busy.update(regions)
            queue=db.execute('select x,z,version from render_queue where retry<=? order by rowid',(time.time(),)).fetchall()
            while free and queue:
                jobs=[]
                regions={}
                for job in queue:
                    x,z,_=job
                    if jobs and max(abs(x-jobs[0][0]),abs(z-jobs[0][1]))>2:continue
                    area=dict(neighborhood(x,z,scene))
                    if busy.isdisjoint(area):
                        jobs.append(job)
                        regions.update(area)
                if not jobs:break
                for job in jobs:queue.remove(job)
                busy.update(regions)
                for key,bounds in regions.items():
                    row=db.execute('select digest from render_inputs where x=? and z=?',key).fetchone()
                    regions[key]=(bounds,row[0] if row else None)
                game=free.pop()
                future=pool.submit(render,game,world,registry,connected,regions)
                running[future]=game,jobs,regions
            if not running:
                time.sleep(2)
                continue
            done,_=wait(running,timeout=2,return_when=FIRST_COMPLETED)
            for future in done:
                game,jobs,regions=running.pop(future)
                free.append(game)
                try:
                    changed,packet=future.result()
                    finish(db,site,jobs,changed,packet)
                    if packet:print('Rendered',len(packet['placements']),'positions near',jobs[0][:2],flush=True)
                except Exception:
                    traceback.print_exc()
                    with db:
                        db.executemany('update render_queue set retry=? where x=? and z=?',
                                       ((time.time()+30,x,z) for x,z,_ in jobs))


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--game',type=Path,action='append',required=True)
    parser.add_argument('--world',type=Path,required=True)
    parser.add_argument('--site',type=Path,required=True)
    args=parser.parse_args()
    site=args.site.resolve()
    scene=json.loads(DATA.search((site/'index.html').read_text())[2])['scenes'][0]
    if scene.get('dimension',0):parser.error('Use an overworld fixture and overworld map')
    registry={e['V']:e['K'] for e in level(args.world)['FML']['Registries']['minecraft:blocks']['ids']}
    with ExitStack() as stack:
        for path in [site.with_suffix('.render.lock')]+[game/'maimap-capture'/'render.lock' for game in args.game]:
            lock=stack.enter_context(path.open('a'))
            fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        db=stack.enter_context(closing(sqlite3.connect(site.with_suffix('.live.sqlite'),timeout=30)))
        install(db)
        run(db,site,scene,args.game,args.world,registry,connected_blocks(site,registry))


if __name__=='__main__':main()
