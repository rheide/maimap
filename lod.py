"""View-independent overview grids for a group of chunks."""
from collections import Counter
import gzip
import struct
import hashlib
from tempfile import NamedTemporaryFile
from pathlib import Path


def facade_bands(faces, heights, size, step):
    # Only inspect cells with an exposed wall. On each horizontal strip pick
    # the nearest visible material, then vote across its width and height.
    directions=((1,0,0),(-1,0,1),(0,1,4),(0,-1,5))
    walls={}
    for (x,z),height in heights.items():
        for dx,dz,side in directions:
            neighbor=(x+dx*step,z+dz*step)
            if neighbor in heights:
                low=heights[neighbor]
            elif not (0<=neighbor[0]<size and 0<=neighbor[1]<size):
                low=-1
            else:
                continue
            if height-low>=2:
                walls.setdefault((x,z),{})[side]=(low,height,{})
    for x,y,z,face,_,__,mat,aux in faces:
        cell=(x-x%step,z-z%step)
        sides=walls.get(cell)
        if not sides:continue
        for side,(low,high,samples) in sides.items():
            if face!=6 and face!=side or not low<y<=high:continue
            along,depth=(z%step,x%step) if side<2 else (x%step,z%step)
            if side in (0,4):depth=step-1-depth
            key=(along,y)
            if key not in samples or depth<samples[key][0]:samples[key]=(depth,mat,aux)
    out=bytearray()
    for (x,z),sides in walls.items():
        for side,(_,high,samples) in sides.items():
            bands={}
            for (_,y),(_,mat,aux) in samples.items():
                bands.setdefault(y//step,Counter())[mat,aux]+=1
            runs=[]
            for band,counts in sorted(bands.items()):
                mat,aux=counts.most_common(1)[0][0]
                lo=band*step
                hi=min(high,lo+step-1)
                if runs and runs[-1][1]+1==lo and runs[-1][2:]==[mat,aux]:
                    runs[-1][1]=hi
                else:runs.append([lo,hi,mat,aux])
            for lo,hi,mat,aux in runs:
                out.extend(struct.pack('<5BHH',x,z,side,lo,hi,mat,aux))
    return out


def overviews(faces,size,materials,columns,steps=(2,4,8),facades=False,*,width=None,depth=None):
    # The on-disk grid is square. Padding outside the tile isn't missing terrain.
    width=size if width is None else width
    depth=size if depth is None else depth
    tops={}
    for x,y,z,f,_,__,mat,aux in faces:
        if f not in (2,6):continue
        if materials[mat]['kind'] in ('torch','plant'):continue
        if (x,z) not in tops or tops[x,z][0]<y:tops[x,z]=(y,mat,aux if materials[mat]['kind']=='leaf' else 0)
    levels={}
    for step in steps:
        grid=bytearray(b'L'+bytes((size,step)))
        heights={}
        for z in range(0,size,step):
            for x in range(0,size,step):
                cells=[(i,j) for j in range(z,min(depth,z+step)) for i in range(x,min(width,x+step))]
                values=[tops[c] for c in cells if c in tops]
                if not values or any(not columns[(j+1)*(size+2)+i+1] for i,j in cells):
                    grid.extend(bytes(5));continue
                # The interactive overview retains towers where a cell straddles a roof edge.
                percentile = 3*len(values)//4 if step>=16 else len(values)//2
                height=sorted(v[0] for v in values)[percentile]
                (mat,aux),_=Counter(v[1:] for v in values).most_common(1)[0]
                grid.extend(struct.pack('<BHH',height,mat+1,aux))
                heights[x,z]=height
        if facades:grid.extend(facade_bands(faces,heights,size,step))
        levels[step]=gzip.compress(grid,compresslevel=6,mtime=0)
    return levels


def layered_columns(tiles, site, materials):
    """Keep deep translucent structures in 3D while their facade spans many pixels."""
    translucent=set()
    for i,m in enumerate(materials):
        if m['kind'] in ('glass','space glass'):translucent.add(i)
        elif m['kind']=='captured':
            shape=materials[m['geometryRef']] if 'geometryRef' in m else m
            if any(q[4] for faces in shape.get('variants',{}).values() for q in faces):
                translucent.add(i)
    scores={}
    for tile in tiles:
        filename=tile['files'].get(2) or tile['files']['2']
        raw=gzip.decompress((site/filename).read_bytes())
        cells=(raw[1]+raw[2]-1)//raw[2]
        edges={}
        for x,z,face,lo,hi,mat,_ in struct.iter_unpack('<5BHH',raw[3+cells*cells*5:]):
            if tile['palette'][mat] not in translucent:continue
            key=(tile['x']+x//16*16,tile['z']+z//16*16,face)
            events=edges.setdefault(key,Counter())
            events[lo]+=1
            events[hi+1]-=1
        for (x,z,_),events in edges.items():
            count=last=height=0
            for y,delta in sorted(events.items()):
                if count>=2:height+=y-last
                count+=delta
                last=y
            if height>=24:
                # Include interior floors behind the facade and the edge across tile seams.
                for dx in (-16,0,16):
                    for dz in (-16,0,16):
                        at=(x+dx,z+dz)
                        scores[at]=max(scores.get(at,0),height)
    for tile in tiles:
        regions=[[x,z,scores[tile['x']+x,tile['z']+z]] for x in range(0,tile['width'],16)
                 for z in range(0,tile['depth'],16) if (tile['x']+x,tile['z']+z) in scores]
        if regions:tile['layered']=regions
        publish_structures(tile,site)


def publish_structures(tile,site):
    # Store just rectangles touching a layered facade or an open span. Workers
    # clip crossing rectangles to the selected 16-block cells at draw time.
    from storage import REC, unpack_geometry
    cells={(x//16,z//16) for x,z,h in tile.get('layered',[]) if h>=24}
    cells.update((x//16,z//16) for x,z,h in tile.get('openSpans',[]) if h>=8)
    files=tile['files']=dict(tile['files'])
    files.pop('structure',None)
    if not cells:return
    raw=gzip.decompress((site/(files.get(1) or files['1'])).read_bytes())
    if raw[:1] in (b'R',b'S'):
        body=raw[1:]
        if raw[:1]==b'S':
            n=len(body)//REC.size
            data=bytearray(len(body))
            for i in range(REC.size):data[i::REC.size]=body[i*n:(i+1)*n]
            body=data
        rows=REC.iter_unpack(body)
    else:
        rows=unpack_geometry(raw)
    selected=bytearray()
    for row in rows:
        x,y,z,f,w,h,mat,aux=row
        end_x=x+(w-1 if f in (2,3,4,5) else 0)
        end_z=z+(w-1 if f<2 else h-1 if f<4 else 0)
        if (x//16,z//16) in cells or ((end_x//16,end_z//16)!=(x//16,z//16) and
                any((a,b) in cells for a in range(x//16,end_x//16+1) for b in range(z//16,end_z//16+1))):
            selected.extend(REC.pack(*row))
    blob=gzip.compress(b'S'+b''.join(selected[i::REC.size] for i in range(REC.size)),compresslevel=4,mtime=0)
    name='structure-'+hashlib.sha256(blob).hexdigest()+'.bin.gz'
    if not (site/name).exists():
        with NamedTemporaryFile(dir=site,delete=False) as draft:draft.write(blob)
        Path(draft.name).replace(site/name)
    files['structure']=name


def open_spans(area,faces,materials):
    """Detect daylight beneath a deck using the saved air column and its lower surface."""
    from collections import defaultdict
    cells=defaultdict(dict)
    stride=area.w**2
    for x,y,z,face,_,__,mat,_ in faces:
        kind=materials[mat]['kind']
        if face!=3 and not (face==6 and kind in ('slab','stairs','model','native','captured')):continue
        if kind in ('leaf','water','lava','glass','plant'):continue
        pos=(y+1)*stride+(z+area.halo)*area.w+x+area.halo
        below=pos-stride
        if y<5 or area.states[below]:continue
        gap=0
        while gap<y and not area.states[below]:
            below-=stride;gap+=1
        if gap<4 or not area.light[below+stride]:continue
        group=cells[x//16,z//16]
        group[x,z]=max(group.get((x,z),0),gap)
    # A broad opening needs a 3D footprint. Ignore isolated protruding blocks.
    return [[cx*16,cz*16,sorted(columns.values(),reverse=True)[11]]
            for (cx,cz),columns in cells.items() if len(columns)>=12]
