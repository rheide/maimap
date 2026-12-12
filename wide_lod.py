"""Bundle 64x64 overview cells, their edge heights and surface textures per request."""
import gzip
import hashlib
import json
import struct
from collections import defaultdict
from functools import lru_cache
from tempfile import NamedTemporaryFile
from pathlib import Path

N = 64
STEPS = (16, 32, 64, 128, 256)
CELL = struct.Struct('<BIH')  # height, global material + 1, auxiliary tint
EMPTY = bytes(CELL.size*N*N)


def representative(values):
    """Pick an actual surface near the median height, preferring the common cover."""
    if not values:
        return (0,0,0)
    if len(values)==1 or values.count(values[0])==len(values):
        return values[0]
    middle=sorted(v[0] for v in values)[len(values)//2]
    covers=[v[1:] for v in values]
    return max(values,key=lambda v:(covers.count(v[1:]),-abs(v[0]-middle)))


def surface(row, materials):
    # Keep only attributes used by the overview shader. A large model can
    # share its surface sprite with thousands of differently lit placements.
    result={k:row[k] for k in ('name','kind','meta','faces','faceTints','textureVariants','biomeColors') if k in row}
    if row['kind']=='captured':
        shape=materials[row['geometryRef']] if 'geometryRef' in row else row
        variants=shape.get('variants',{})
        weights=[defaultdict(float) for _ in range(6)]
        for side,sprite,points,*_ in variants.get(0,variants.get('0',[])):
            if sprite<0:continue
            a,b=(side//2+1)%3,(side//2+2)%3
            area=abs(sum(p[a]*q[b]-p[b]*q[a] for p,q in zip(points,points[1:]+points[:1])))
            if area:weights[side][sprite]+=area
        usual=max(((w,i) for side in weights for i,w in side.items()),default=(0,-1))[1]
        result['faces']=[max(side,key=side.get) if side else usual for side in weights]
        result['kind']='cube'
    return result


def source_cells(tile,site,base):
    name=tile['files'].get(16) or tile['files']['16']
    path=site/name
    raw=gzip.decompress((path if path.exists() else base/name).read_bytes())
    if raw[:1]!=b'L' or raw[2]!=16:raise ValueError('Expected a 16-block surface grid')
    cols=(raw[1]+15)//16
    # Sample on one shared lattice, even when independent exports have
    # different origins. Only one tile owns a given cell centre.
    for z in range((8-tile['z'])%16,tile['depth'],16):
        for x in range((8-tile['x'])%16,tile['width'],16):
            y,m,a=struct.unpack_from('<BHH',raw,3+5*(z//16*cols+x//16))
            if m:yield (tile['x']+x)//16,(tile['z']+z)//16,(y,tile['palette'][m-1]+1,a)


def parent(children):
    out=bytearray(len(EMPTY))
    for (dx,dz),body in children.items():
        if body==EMPTY:continue
        for z in range(0,N,2):
            for x in range(0,N,2):
                i=z*N+x
                samples=[v for j in (i,i+1,i+N,i+N+1) if (v:=CELL.unpack_from(body,j*CELL.size))[1]]
                if samples:
                    dest=((dz*N+z)//2*N+(dx*N+x)//2)*CELL.size
                    CELL.pack_into(out,dest,*representative(samples))
    return bytes(out)


def publish_wide(scene,site,materials,changed=None,base=None):
    """Rebuild affected pages, the neighboring edge heights and their ancestors."""
    if scene['size']<2048:return
    base=base or site
    previous=scene.get('wide',{})
    full=changed is None or not previous
    pages=defaultdict(list)
    def keys(t):
        for x in range(t['x']//1024,(t['x']+t['width']-1)//1024+1):
            for z in range(t['z']//1024,(t['z']+t['depth']-1)//1024+1):
                yield x,z
    dirty=None if full else {k for t in changed for k in keys(t)}
    for t in scene['tiles']:
        for k in keys(t):
            if full or k in dirty:pages[k].append(t)
    if full:dirty=set(pages)
    @lru_cache(maxsize=48)
    def read(name):
        return gzip.decompress((site/name).read_bytes())[:len(EMPTY)]
    @lru_cache(maxsize=4096)
    def desc(i):return surface(materials[i],materials)
    levels={}
    lower={}
    for step in STEPS:
        size=step*N
        entries={} if full else {(p['x']//size,p['z']//size):p for p in previous[str(step)]}
        def load(mapping,k,stride):
            return read(mapping[k]['files'][str(stride)]) if k in mapping else EMPTY
        fresh={}
        for x,z in dirty:
            if step==16:
                buf=bytearray(len(EMPTY))
                for tile in pages[x,z]:
                    for a,b,value in source_cells(tile,site,base):
                        if (a//N,b//N)==(x,z):CELL.pack_into(buf,((b%N)*N+a%N)*CELL.size,*value)
                fresh[x,z]=bytes(buf)
            else:
                fresh[x,z]=parent({(i,j):load(lower,(2*x+i,2*z+j),step//2)
                                   for i in range(2) for j in range(2)})
        def grid(k):return fresh[k] if k in fresh else load(entries,k,step)
        edges=((1,0,0,N),(-1,0,N-1,N),(0,1,0,1),(0,-1,N*(N-1),1))
        affected=dirty|{(x+i,z+j) for x,z in dirty for i,j,_,_ in edges if (x+i,z+j) in entries}
        for x,z in sorted(affected):
            raw=grid((x,z))
            if raw==EMPTY:
                entries.pop((x,z),None)
                continue
            edge=bytearray()
            for i,j,start,stride in edges:
                neighbor=grid((x+i,z+j))
                for n in range(N):
                    y,m,_=CELL.unpack_from(neighbor,(start+n*stride)*CELL.size)
                    edge.extend(struct.pack('<H',y+1 if m else 0))
            ids=sorted({m-1 for y,m,a in CELL.iter_unpack(raw) if m})
            palette=json.dumps({i:desc(i) for i in ids},separators=(',',':')).encode()
            body=gzip.compress(raw+edge+palette,compresslevel=4,mtime=0)
            name=f'lod-{step}-{hashlib.sha256(body).hexdigest()}.bin.gz'
            if not (site/name).exists():
                with NamedTemporaryFile(dir=site,delete=False) as tmp:tmp.write(body)
                Path(tmp.name).replace(site/name)
            entries[x,z]=dict(x=x*size,z=z*size,width=size,depth=size,ymin=0,ymax=256,
                              wide=True,files={str(step):name})
        levels[str(step)]=[entries[k] for k in sorted(entries)]
        lower=entries
        dirty={(x//2,z//2) for x,z in dirty}
    scene['wide']=levels
