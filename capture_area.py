"""Collect actual client quads at saved surface blocks in orthographic review views."""
import argparse
import hashlib
import re
from collections import defaultdict
import json
import math
from pathlib import Path
import shutil
import tempfile
import time
import uuid

from anvil import cached_chunk, chunk, level, nibble, ZERO_NIBBLES
from geometry import Area
from materials import Catalog

class Reads:
    def map(self, _, jobs):
        return map(cached_chunk,jobs)

def positions(server,world,cameras):
    registry={row['V']:row['K'] for row in level(world)['FML']['Registries']['minecraft:blocks']['ids']}
    catalog=Catalog(server,registry)
    x0=min(v[0] for v in cameras)-52;z0=min(v[2] for v in cameras)-52
    size=max(max(v[0]-x0 for v in cameras),max(v[2]-z0 for v in cameras))+53
    if size>192:raise ValueError('Review cameras must fit in a 192-block area')
    area=Area(world,x0,z0,size,catalog,Reads(),air_reach=10)
    rows,_=area.extract(1)
    result=set()
    for lx,y,lz,*_ in rows:
        x,z=x0+lx,z0+lz
        for cx,cy,cz in cameras:
            dx,dy,dz=x+.5-cx,y+.5-cy,z+.5-cz
            if abs((dx-dz)/math.sqrt(2))<=31 and abs(dy*math.cos(math.pi/6)-(dx+dz)/math.sqrt(8))<=21:
                result.add((x,y,z))
    return sorted(result)

def export_tints(game,output):
    folder=game/'surface-atlas'
    output.parent.mkdir(parents=True,exist_ok=True)
    tint_request=folder/'tint-request'
    tint_request.touch()
    deadline=time.monotonic()+60
    while tint_request.exists():
        if time.monotonic()>deadline:raise TimeoutError('Render worker did not export the block colors')
        time.sleep(.1)
    shutil.copyfile(folder/'block-tints.json',output)
    for filename in ('state-models.json','lightmap.json','biome-tints.json'):
        source=folder/filename
        if source.is_file():shutil.copyfile(source,output.with_name(filename))
    return output

def capture_batches(game,coords,snapshot=False):
    folder=game/'surface-atlas';request=folder/'capture-request.txt'
    if not folder.is_dir():raise ValueError('Render worker must be running with surfaceatlas.capture enabled')
    for offset in range(0,len(coords),128):
        if request.exists():raise RuntimeError('A capture request is already active')
        batch=coords[offset:offset+128]
        with tempfile.NamedTemporaryFile('w',dir=folder,delete=False) as draft:
            if snapshot:draft.write('snapshot\n')
            draft.writelines('%d %d %d\n'%p for p in batch)
        Path(draft.name).replace(request)
        deadline=time.monotonic()+60
        while request.exists():
            if time.monotonic()>deadline:raise TimeoutError('Render worker did not consume its request')
            time.sleep(.1)
        blocks=json.loads((folder/'capture-result.json').read_text())
        if not isinstance(blocks,list) or [tuple(b['position']) for b in blocks]!=batch:
            raise ValueError('Render worker returned a different capture batch: '+str(blocks)[:120])
        yield blocks


def capture_positions(game,coords,output,snapshot=False):
    folder=game/'surface-atlas'
    output.parent.mkdir(parents=True,exist_ok=True)
    result=[block for batch in capture_batches(game,coords,snapshot) for block in batch]
    for name in {q['png'] for b in result for q in b['quads']}:
        if Path(name).name!=name:raise ValueError('Unexpected sprite path')
        shutil.copyfile(folder/name,output.parent/name)
    with tempfile.NamedTemporaryFile('w',dir=output.parent,delete=False) as draft:
        json.dump(result,draft,separators=(',',':'))
    Path(draft.name).replace(output)
    return output

def collect(server,world,game,cameras,output):
    export_tints(game,output.parent/'block-tints.json')
    return capture_positions(game,positions(server,world,cameras),output)


def visit(game,x,z,yaw=135,pitch=30):
    # Movement is supported by the explicitly configured, private saved-world fixture.
    marker='region-'+uuid.uuid4().hex
    screenshot=game/'screenshots'/(marker+'.png')
    folder=game/'surface-atlas'
    request=folder/'capture-view.txt'
    if request.exists():raise RuntimeError('Render worker already has a pending camera request')
    with tempfile.NamedTemporaryFile('w',dir=folder,delete=False) as draft:
        draft.write(f'{marker} {x} 150 {z} {yaw} {pitch}\n')
    Path(draft.name).replace(request)
    deadline=time.monotonic()+120
    while not screenshot.is_file():
        if time.monotonic()>deadline:raise TimeoutError('Private render worker did not reach the requested region')
        time.sleep(.2)
    screenshot.unlink()


def region_positions(world,x,z,width,depth,rows):
    positions={(x+r[0],r[1],z+r[2]) for r in rows}
    # An interior tile entity can own the model for an entire structure.
    for cz in range(z//16,(z+depth-1)//16+1):
        for cx in range(x//16,(x+width-1)//16+1):
            saved=chunk(world,cx,cz)
            for tile in (saved or {}).get('TileEntities',[]):
                a,y,b=tile['x'],tile['y'],tile['z']
                if x<=a<x+width and z<=b<z+depth and 0<=y<256:
                    positions.add((a,y,b))
    return sorted(positions)


def collect_region(server,world,game,bounds,output):
    """Capture a saved rectangle in bounded batches, independent of mod names or camera angle."""
    x0,z0,width,depth=bounds
    if width<1 or depth<1:raise ValueError('Capture rectangle must have positive dimensions')
    export_tints(game,output.parent/'block-tints.json')
    registry={row['V']:row['K'] for row in level(world)['FML']['Registries']['minecraft:blocks']['ids']}
    catalog=Catalog(server,registry)
    captures=[]
    for z in range(z0,z0+depth,64):
        for x in range(x0,x0+width,64):
            w=min(64,x0+width-x);d=min(64,z0+depth-z)
            area=Area(world,x,z,64,catalog,Reads(),width=w,depth=d,air_reach=10)
            rows,_=area.extract(1)
            coords=region_positions(world,x,z,w,d,rows)
            if not coords:continue
            visit(game,x+w//2,z+d//2)
            relative=Path(f'{x}_{z}')/'capture.json'
            capture_positions(game,coords,output.parent/relative)
            captures.append(str(relative))
    if not captures:raise ValueError('No saved surface blocks in capture rectangle')
    with tempfile.NamedTemporaryFile('w',dir=output.parent,delete=False) as tmp:
        json.dump({'captures':captures},tmp)
    Path(tmp.name).replace(output)
    return output

def find_saved_blocks(world,names,bounds):
    x0,z0,width,depth=bounds
    registry={r['V']:r['K'] for r in level(world)['FML']['Registries']['minecraft:blocks']['ids'] if r['K'] in names}
    lows=bytes({i&255 for i in registry})
    if not lows:return []
    pattern=re.compile(b'['+re.escape(lows)+b']')
    result=[]
    for cz in range(z0//16,(z0+depth-1)//16+1):
        for cx in range(x0//16,(x0+width-1)//16+1):
            saved=chunk(world,cx,cz)
            if not saved:continue
            for section in saved['Sections']:
                hi=section.get('Add',ZERO_NIBBLES);top=section.get('Add2',ZERO_NIBBLES)
                ids=section['Blocks']
                for hit in pattern.finditer(ids):
                    i=hit.start();bid=ids[i]+(nibble(hi,i)<<8)+(nibble(top,i)<<12)
                    if bid not in registry:continue
                    x=cx*16+i%16;z=cz*16+((i>>4)&15)
                    if x0<=x<x0+width and z0<=z<z0+depth:result.append((x,section['Y']*16+(i>>8),z))
    return result

def flowing_positions(world,names,bounds):
    """Water with a flow level, plus touching liquid that shares its corner heights."""
    x0,z0,width,depth=bounds
    entries=level(world).get('FML',{}).get('Registries',{}).get('minecraft:blocks',{}).get('ids')
    if width<1 or depth<1:raise ValueError('Capture rectangle must have positive dimensions')
    if entries is None:
        entries=[{'V':8,'K':'minecraft:flowing_water'},{'V':9,'K':'minecraft:water'}]
    ids={row['V'] for row in entries if row['K'] in names}
    if not ids:return []
    low_ids=re.compile(b"["+re.escape(bytes(sorted({i&255 for i in ids})))+b"]")
    moving=set()
    for cz in range((z0-1)//16,(z0+depth)//16+1):
        for cx in range((x0-1)//16,(x0+width)//16+1):
            saved=chunk(world,cx,cz)
            if not saved:continue
            for section in saved['Sections']:
                low=section['Blocks']
                add=section.get('Add',ZERO_NIBBLES)
                top=section.get('Add2',ZERO_NIBBLES)
                levels=section['Data']
                if not any(levels):continue
                for match in low_ids.finditer(low):
                    i=match.start()
                    if not nibble(levels,i):continue
                    block_id=low[i]+(nibble(add,i)<<8)+(nibble(top,i)<<12)
                    if block_id not in ids:continue
                    moving.add((cx*16+i%16,section['Y']*16+(i>>8),cz*16+((i>>4)&15)))
    neighbors=defaultdict(set)
    for x,y,z in moving:
        for dz in (-1,0,1):
            for dx in (-1,0,1):
                xx,zz=x+dx,z+dz
                if x0<=xx<x0+width and z0<=zz<z0+depth:
                    neighbors[xx//16,zz//16].update((xx,yy,zz) for yy in range(max(0,y-1),min(255,y+1)+1))
    result=[]
    for (cx,cz),coords in sorted(neighbors.items()):
        decoded=cached_chunk((world,cx,cz))[2]
        if decoded is None:continue
        states,light,_,_=decoded
        for x,y,z in sorted(coords):
            i=y*256+(z%16)*16+x%16
            if states[i]>>4 in ids and (light[i] or (y<255 and light[i+256])):
                result.append((x,y,z))
    return result


def mark_billboards(first,second):
    """Identify quads that face both reference cameras about the same world-space center."""
    def projection(quad,yaw):
        yaw=math.radians(yaw);pitch=math.radians(30)
        right=(-math.cos(yaw),0,-math.sin(yaw))
        up=(-math.sin(yaw)*math.sin(pitch),math.cos(pitch),math.cos(yaw)*math.sin(pitch))
        direction=(math.sin(yaw)*math.cos(pitch),math.sin(pitch),-math.cos(yaw)*math.cos(pitch))
        points=quad['vertices']
        center=[sum(p[i] for p in points)/4 for i in range(3)]
        delta=[[p[i]-center[i] for i in range(3)] for p in points]
        dot=lambda a,b:sum(x*y for x,y in zip(a,b))
        offsets=[[dot(d,right),dot(d,up)] for d in delta]
        radius=max(math.hypot(*off) for off in offsets)
        if radius<.02 or max(abs(dot(d,direction)) for d in delta)>radius*.005:return None
        return center,offsets,radius
    for a,b in zip(first,second):
        if a['position']!=b['position'] or len(a['quads'])!=len(b['quads']):continue
        for q,r in zip(a['quads'],b['quads']):
            if q['png']!=r['png']:continue
            v=projection(q,135);w=projection(r,45)
            if not v or not w or math.dist(v[0],w[0])>.01 or abs(v[2]-w[2])>.02:continue
            if max(math.dist(p[:3],t[:3]) for p,t in zip(q['vertices'],r['vertices']))<.01:continue
            q['billboard']=[v[0],v[1]]
            q['layer']='TRANSLUCENT'


def collect_matching(server,world,game,bounds,names,output,billboards=False,flowing=False):
    """Render every saved occurrence of selected registry entries with its real neighborhood."""
    from capture_preview import pack_matching
    export_tints(game,output.parent/'block-tints.json')
    with tempfile.TemporaryDirectory(dir=output.parent) as scratch:
        raw=Path(scratch)/'groups.json'
        capture_groups(world,game,bounds,names,raw,billboards,flowing)
        packed=output if output.suffix=='.gz' else output.with_name(output.stem+'-models.json.gz')
        pack_matching(raw,packed)
        if packed!=output:
            with tempfile.NamedTemporaryFile('w',dir=output.parent,delete=False) as draft:
                json.dump({'captures':[packed.name]},draft)
            Path(draft.name).replace(output)
    return output


def capture_groups(world,game,bounds,names,output,billboards=False,flowing=False):
    options=game/'options.txt'
    distance=re.search(r'^renderDistance:(\d+)$',options.read_text() if options.is_file() else '',re.M)
    group_size=min(224,max(16,32*(int(distance[1])-2))) if distance else 64
    groups=defaultdict(list)
    select=flowing_positions if flowing else find_saved_blocks
    for x,y,z in select(world,set(names),bounds):
        groups[x//group_size,z//group_size].append((x,y,z))
    if not groups and not flowing:raise ValueError('No matching saved blocks in requested bounds')
    manifest=[]
    for (gx,gz),coords in groups.items():
        visit(game,gx*group_size+group_size//2,gz*group_size+group_size//2)
        directory=output.parent/f'{gx}_{gz}'
        directory.mkdir(exist_ok=True)
        templates=[];seen={};placements=[];images=set()
        batches=capture_batches(game,coords)
        if billboards:
            batches=list(batches)
            visit(game,gx*group_size+group_size//2,gz*group_size+group_size//2,45,30)
            for first,second in zip(batches,capture_batches(game,coords)):mark_billboards(first,second)
        for batch in batches:
            for block in batch:
                pos=block.pop('position')
                if block['block'] not in names:
                    raise ValueError(f'Render worker save differs from source at {pos}: {block["block"]}')
                key=hashlib.sha256(json.dumps(block,separators=(',',':')).encode()).digest()
                if key not in seen:
                    seen[key]=len(templates)
                    templates.append(dict(block,position=pos))
                    images.update(q['png'] for q in block['quads'])
                placements.append([*pos,seen[key]])
        for name in images:
            if Path(name).name!=name:raise ValueError('Unexpected sprite path')
            shutil.copyfile(game/'surface-atlas'/name,directory/name)
        (directory/'models.json').write_text(json.dumps(templates,separators=(',',':')))
        file=directory/'capture.json'
        file.write_text(json.dumps({'models':'models.json','placements':placements},separators=(',',':')))
        manifest.append(str(file.relative_to(output.parent)))
        print(f'{len(manifest)}/{len(groups)} groups: {len(coords)} positions, {len(templates)} models',flush=True)
    with tempfile.NamedTemporaryFile('w',dir=output.parent,delete=False) as draft:
        json.dump({'captures':manifest},draft)
    Path(draft.name).replace(output)
    return output

if __name__=='__main__':
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--server',type=Path,required=True)
    p.add_argument('--world',type=Path)
    p.add_argument('--worker-game',type=Path,required=True)
    extent=p.add_mutually_exclusive_group(required=True)
    extent.add_argument('--camera',action='append',nargs=3,type=int)
    extent.add_argument('--bounds',nargs=4,type=int,metavar=('X','Z','WIDTH','DEPTH'))
    p.add_argument('--block',action='append',help='Capture all occurrences of this registry name within --bounds')
    p.add_argument('--output',type=Path,required=True)
    p.add_argument('--billboards',action='store_true',help='Compare two camera directions when capturing selected blocks')
    p.add_argument('--flowing-water',action='store_true',help='Capture sunlit vanilla water around spreading and falling flows within --bounds')
    a=p.parse_args()
    if a.flowing_water and a.block:p.error('--flowing-water and --block select different captures')
    if a.flowing_water:a.block=['minecraft:water','minecraft:flowing_water']
    if a.block:
        if not a.bounds:p.error('--block requires --bounds')
        collect_matching(a.server,a.world or a.server/'world',a.worker_game,a.bounds,a.block,a.output,a.billboards,a.flowing_water)
    else:(collect_region if a.bounds else collect)(a.server,a.world or a.server/'world',a.worker_game,a.bounds or a.camera,a.output)
