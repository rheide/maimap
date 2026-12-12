"""Recapture saved tile entities in a bounded area using a private Forge client."""
import argparse
import base64
import gzip
import hashlib
import json
from pathlib import Path
import sqlite3
import tempfile
import time
import traceback

from archive_catalog import decode_materials
from anvil import NBT, chunk, nibble, level, ZERO_NIBBLES
from capture_area import capture_positions
from capture_preview import pack_matching
from live_refresh import publish


class SnapshotReader(NBT):
    def value(self,tag):
        start=self.pos
        value=super().value(tag)
        if tag==10 and all(k in value for k in ('id','x','y','z')):
            # Preserve NBT tag widths and nested compounds exactly as Forge saved them.
            value['_raw']=b'\x0a\x00\x00'+self.raw[start:self.pos]
        return value


def connected_blocks(site,registry):
    """Include models with conditional directional parts, even without a tile entity."""
    with sqlite3.connect(site.with_suffix('.sqlite')) as db:
        body=db.execute('select materials from catalog where id=1').fetchone()[0]
    names={m['name'] for m in decode_materials(body) if m.get('parts')}
    return {i for i,name in registry.items() if name in names}


def block_id(section,i):
    return (section['Blocks'][i]+256*nibble(section.get('Add',ZERO_NIBBLES),i)
            +4096*nibble(section.get('Add2',ZERO_NIBBLES),i))


def snapshot(world,registry,bounds,connected):
    x0,y0,z0,x1,y1,z1=bounds
    positions={}
    sections={}
    low_bytes={bid&255 for bid in connected}
    for cx in range((x0-1)//16,(x1+1)//16+1):
        for cz in range((z0-1)//16,(z1+1)//16+1):
            saved=chunk(world,cx,cz,SnapshotReader)
            if not saved:continue
            for section in saved['Sections']:
                sections[cx,section['Y'],cz]=section
                base=section['Y']*16
                if base>y1 or base+15<y0:continue
                for i,low in enumerate(section['Blocks']):
                    if low not in low_bytes or block_id(section,i) not in connected:continue
                    x,y,z=cx*16+i%16,base+i//256,cz*16+(i//16)%16
                    if x0<=x<=x1 and y0<=y<=y1 and z0<=z<=z1:
                        positions[x,y,z]=None
            for tile in saved.get('TileEntities',[]):
                x,y,z=tile['x'],tile['y'],tile['z']
                if x0<=x<=x1 and y0<=y<=y1 and z0<=z<=z1:
                    positions[x,y,z]=tile['_raw']
    cells=set(positions)
    for x,y,z in positions:
        cells.update(((x-1,y,z),(x+1,y,z),(x,y-1,z),(x,y+1,z),(x,y,z-1),(x,y,z+1)))
    lines=[]
    for x,y,z in sorted(cells):
        if not 0<=y<=255:continue
        section=sections.get((x//16,y//16,z//16))
        name,meta='minecraft:air',0
        if section:
            i=(y%16)*256+(z%16)*16+x%16
            bid=block_id(section,i)
            name,meta=registry[bid],nibble(section['Data'],i)
        line=f'{x} {y} {z} {name} {meta}'
        if positions.get((x,y,z)):
            line+=' '+base64.b64encode(gzip.compress(positions[x,y,z],mtime=0)).decode()
        lines.append(line)
    return sorted(positions),('\n'.join(lines)+'\n').encode()


def refresh(site,game,world,registry,bounds,connected):
    coords,body=snapshot(world,registry,bounds,connected)
    digest=hashlib.sha256(body).hexdigest()
    marker=site.with_suffix('.live-render.state')
    output=site.with_suffix('.live-render.json.gz')
    if output.exists() and marker.exists() and marker.read_text()==digest:return
    x0,_,z0,x1,_,z1=bounds
    with tempfile.TemporaryDirectory(dir=site.parent) as tmp:
        folder=Path(tmp)
        groups=[]
        if coords:
            request=game/'maimap-capture'/'capture-snapshot.txt'
            publish(request,body)
            try:
                capture_positions(game,coords,folder/'blocks.json',snapshot=True)
            finally:
                request.unlink(missing_ok=True)
            groups.append('blocks.json')
        manifest=folder/'capture.json'
        manifest.write_text(json.dumps(dict(captures=groups)))
        pack_matching(manifest,folder/'models.gz')
        (folder/'models.gz').replace(output)
    with sqlite3.connect(site.with_suffix('.live.sqlite'),timeout=30) as db:
        for cx in range(x0//16,x1//16+1):
            for cz in range(z0//16,z1//16+1):
                db.execute('insert into dirty values(?,?,0,0) on conflict(x,z) do update set first=0',(cx,cz))
    publish(marker,digest.encode())
    print('Refreshed',len(coords),'positioned models',flush=True)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    for arg in ('site','game','world'):parser.add_argument('--'+arg,type=Path,required=True)
    parser.add_argument('--bounds',type=int,nargs=6,required=True)
    parser.add_argument('--watch',action='store_true')
    args=parser.parse_args()
    registry={e['V']:e['K'] for e in level(args.world)['FML']['Registries']['minecraft:blocks']['ids']}
    connected=connected_blocks(args.site,registry)
    while True:
        try:refresh(args.site,args.game,args.world,registry,args.bounds,connected)
        except Exception:
            if not args.watch:raise
            traceback.print_exc()
        if not args.watch:return
        time.sleep(15)


if __name__=='__main__':main()
