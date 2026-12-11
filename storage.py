"""Compare lossless encodings of exactly the same exterior geometry."""
import struct
import gzip
from collections import Counter, defaultdict


REC = struct.Struct('<6B2H')
PLACE = struct.Struct('<BBBH')
U32 = struct.Struct('<I')


def rectangles(faces, page):
    planes = defaultdict(set)
    result = []
    for x,y,z,f,_,__,mat,aux in faces:
        if f==6:
            result.append((x,y,z,f,1,1,mat,aux))
            continue
        plane,u,v = (x,z,y) if f<2 else (y,x,z) if f<4 else (z,x,y)
        planes[x//page,z//page,f,plane,mat,aux].add((v,u))
    for (_,__,f,plane,mat,aux), cells in planes.items():
        for v,u in sorted(cells):
            if (v,u) not in cells: continue
            width=1
            while width<255 and (v,u+width) in cells: width+=1
            height=1
            while height<255 and all((v+height,i) in cells for i in range(u,u+width)): height+=1
            for j in range(v,v+height):
                for i in range(u,u+width): cells.remove((j,i))
            x,y,z=(plane,v,u) if f<2 else (u,plane,v) if f<4 else (u,v,plane)
            result.append((x,y,z,f,width,height,mat,aux))
    return sorted(result)


def records(rows):
    return b''.join(REC.pack(*r) for r in rows)


def flat(rows):
    return b'R'+records(rows)


def motifs(faces, size):
    pages = defaultdict(list)
    for row in rectangles(faces,size):
        pages[row[0]//size,row[2]//size].append(row)
    unique={}
    placements=[]
    for (cx,cz),rows in sorted(pages.items()):
        low=min(r[1] for r in rows)
        local=records([(x-cx*size,y-low,z-cz*size,*rest) for x,y,z,*rest in rows])
        if local not in unique: unique[local]=len(unique)
        placements.append(PLACE.pack(cx*size,low,cz*size,unique[local]))
    dictionary=b''.join(U32.pack(len(key))+key for key in unique)
    return b'M'+U32.pack(len(unique))+dictionary+b''.join(placements),len(pages)-len(unique)


def hybrid(faces,size):
    # Highest upward cube face per column occupies a fixed grid slot.
    tops={}
    for r in faces:
        key=(r[0],r[2])
        if r[3]==2 and (key not in tops or tops[key][1]<r[1]): tops[key]=r
    implicit=set(tops.values())
    extra=rectangles((r for r in faces if r not in implicit),size)
    grid=bytearray()
    for z in range(size):
        for x in range(size):
            r=tops.get((x,z))
            grid.extend(struct.pack('<BHH',r[1],r[6]+1,r[7]) if r else bytes(5))
    return b'H'+bytes([size])+grid+records(extra)


def evaluate(faces,size,verify=False):
    expected=Counter(faces) if verify else None
    stats={}
    winner=None
    def add(name,raw,**details):
        nonlocal winner
        if verify and Counter(unpack_geometry(raw))!=expected:
            raise ValueError(f"Geometry changed in {name}")
        blob=gzip.compress(raw,compresslevel=6,mtime=0)
        stats[name]={'bytes':len(blob),**details}
        if winner is None or len(blob)<len(winner[1]): winner=(name,blob)
    add('unit faces',flat(sorted(faces)))
    for page in sorted({16,size}):
        rows=rectangles(faces,page)
        add(f'{page}-block rectangles',flat(rows),records=len(rows),
            largest_face=max((r[4]*r[5] for r in rows if r[3]!=6),default=0))
    # Peel large coplanar faces first so a lake can span the pattern grid.
    large=[r for r in rows if r[3]<6 and r[4]*r[5]>=32]
    covered=set()
    for x,y,z,f,w,h,mat,aux in large:
        for j in range(h):
            for i in range(w):
                a,b,c=(x,y+j,z+i) if f<2 else (x+i,y,z+j) if f<4 else (x+i,y+j,z)
                covered.add((a,b,c,f))
    remaining=[r for r in faces if r[:4] not in covered]
    add('heightfield + rectangles',hybrid(faces,size))
    for p in (3,4,8,16):
        raw,reuse=motifs(faces,p)
        add(f'{p}×{p} patterns',raw,reused=reuse)
        if p in (3,4) and large:
            tail,reuse=motifs(remaining,p)
            raw=b'P'+U32.pack(len(large))+records(large)+tail[1:]
            add(f'large rectangles + {p}×{p} patterns',raw,reused=reuse,large_faces=len(large))
    return winner,stats


def unpack_geometry(raw):
    result=[]
    def unpack_at(body,dx=0,dy=0,dz=0):
        for x,y,z,f,w,h,mat,aux in REC.iter_unpack(body):
            for j in range(h):
                for i in range(w):
                    a,b,c=(x,y+j,z+i) if f<2 else (x+i,y,z+j) if f<4 else (x+i,y+j,z)
                    result.append((dx+a,dy+b,dz+c,f,1,1,mat,aux))
    kind,tail=raw[:1],raw[1:]
    if kind==b'P':
        count,=U32.unpack_from(tail)
        stop=4+count*REC.size
        unpack_at(tail[4:stop])
        kind,tail=b'M',tail[stop:]
    if kind==b'H':
        size=tail[0]
        stop=1+5*size*size
        for i,(y,mat,aux) in enumerate(struct.iter_unpack('<BHH',tail[1:stop])):
            if mat:result.append((i%size,y,i//size,2,1,1,mat-1,aux))
        tail=tail[stop:]
        kind=b'R'
    if kind==b'S':
        count=len(tail)//REC.size
        raw=bytearray(len(tail))
        for i in range(REC.size):raw[i::REC.size]=tail[i*count:(i+1)*count]
        kind,tail=b'R',raw
    if kind==b'R':unpack_at(tail)
    else:
        count,=U32.unpack_from(tail)
        offset=4
        keys=[]
        for _ in range(count):
            length,=U32.unpack_from(tail,offset);offset+=4
            keys.append(tail[offset:offset+length]);offset+=length
        for x,y,z,i in PLACE.iter_unpack(tail[offset:]):unpack_at(keys[i],x,y,z)
    return result



def stream_encoding(faces,size):
    """Reorder rectangle bytes by field so gzip sees longer runs."""
    raw=records(rectangles(faces,size))
    shuffled=b'S'+b''.join(raw[i::REC.size] for i in range(REC.size))
    candidates=[('rectangles',gzip.compress(b'R'+raw,compresslevel=4,mtime=0)),
                ('field-ordered rectangles',gzip.compress(shuffled,compresslevel=4,mtime=0))]
    patterns,_=motifs(faces,3)
    candidates.append(('3×3 patterns',gzip.compress(patterns,compresslevel=4,mtime=0)))
    return min(candidates,key=lambda pair:len(pair[1])),dict((name,len(blob)) for name,blob in candidates)
