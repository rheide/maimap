"""Surface extraction with a one-block context border and saved sky-light visibility."""
from array import array
from collections import Counter
from anvil import byte_or, decode_chunk, NONZERO
from materials import shape

DIRS = [(1,0,0),(-1,0,0),(0,1,0),(0,-1,0),(0,0,1),(0,0,-1)]
FULL = {'cube','glass','leaf','water','lava'}
ZERO = bytes(2048)


def connections(kind, state, near, kinds, names):
    mask = 0
    name = names.get(state>>4,'')
    for bit, i in enumerate((0,1,4,5)):
        other = near[i]
        k = kinds.get(other>>4, 'cube')
        if not other or k=='air': continue
        same = k == kind
        if kind=='fence' and same:
            same = ('nether_brick' in name) == ('nether_brick' in names.get(other>>4,''))
        if kind=='pane' and same:
            same = ('iron_bars' in name) == ('iron_bars' in names.get(other>>4,''))
        if same or k=='cube' or (kind=='pane' and k=='glass') or (kind in ('wall','fence') and k=='gate'):
            mask |= 1<<bit
    if kind=='wall' and near[2]: mask |= 16
    return mask


def stair_parts(state, near, kinds):
    """Four high quadrants, with the vanilla outer/inner corner guard."""
    facing = state & 3
    dirs = (0,1,4,5)
    halves = (10,5,12,3)  # bits indexed by x + 2*z
    result = halves[facing]
    def compatible(s):
        return kinds.get(s>>4)=='stairs' and (s & 4)==(state & 4)
    for outer in (True,False):
        other = near[dirs[facing if outer else facing^1]]
        turn = other & 3
        if not compatible(other) or turn//2==facing//2: continue
        guard = near[dirs[turn^1 if outer else turn]]
        if compatible(guard) and guard & 3 == facing: continue
        return result & halves[turn] if outer else result | halves[turn]
    return result


def ctm_mask(grid,pos,state,u,v,normal):
    # Bit order follows the texture UV axes, including all four diagonals.
    return sum(1<<i for i,d in enumerate((-u,u,-v,v,-u-v,u-v,-u+v,u+v))
               if grid[pos+d]==state and grid[pos+d+normal]!=state)


def exterior_air(states, skylight, width, depth, reach):
    """Extend saved skylight through a bounded number of open cells."""
    plane = width*width
    volume = plane*depth
    packed = memoryview(states).cast('B')[:4*volume]
    occupied = byte_or(byte_or(bytes(packed[::4]),bytes(packed[1::4])),
                       byte_or(bytes(packed[2::4]),bytes(packed[3::4])))
    # Only real air can carry the search, and the padded outer edges do not wrap.
    open_air = occupied.translate(bytes([1])+bytes(255))
    wall = (bytes([0])+bytes([1])*(width-2)+bytes([0]))*(width-2)
    interior = int.from_bytes((bytes(width)+wall+bytes(width))*depth,'little')
    open_mask = int.from_bytes(open_air,'little') & interior
    visible = int.from_bytes(skylight,'little')
    frontier = visible & open_mask
    for _ in range(reach):
        adjacent = ((frontier<<8)|(frontier>>8)|(frontier<<(8*width))|(frontier>>(8*width))|
                    (frontier<<(8*plane))|(frontier>>(8*plane)))
        frontier = adjacent & open_mask & ~visible
        if not frontier: break
        visible |= frontier
    return visible.to_bytes(volume,'little')


def expose_partial_cells(states, light, width, kind):
    """The open portion of a surface slab can reveal a neighboring cube's side."""
    stride=width*width
    result=bytearray(light)
    previous=0
    current=int.from_bytes(light[:stride],'little')
    for start in range(0,len(light),stride):
        following=int.from_bytes(light[start+stride:start+2*stride],'little')
        adjacent=previous|following|(current>>8)|(current<<8)|(current>>(8*width))|(current<<(8*width))
        shell=(adjacent & ~current).to_bytes(stride+width,'little')
        for match in NONZERO.finditer(shell,0,stride):
            pos=start+match.start()
            if states[pos] and kind(states[pos]) not in ('cube','air'):
                result[pos]=1
        previous,current=current,following
    return result


class Area:
    def __init__(self, world, x0, z0, size, catalog, pool, *, width=None, depth=None, air_reach=0):
        self.size, self.catalog = size,catalog
        self.x0,self.z0=x0,z0
        self.width = size if width is None else width
        self.depth = size if depth is None else depth
        self.kinds = {i:shape(n) for i,n in catalog.registry.items()}
        self.air_reach=air_reach
        halo=self.halo=air_reach+1
        w = self.w = size+2*halo
        volume = w*w*258
        self.states = array('I',[0])*volume
        self.light = bytearray(volume)
        self.fluid_light=bytearray(volume) if getattr(catalog,'lightmap',None) else None
        self.biomes = bytearray(w*w)
        self.columns = bytearray(w*w)
        self.max_y = 0
        coords = (((world,cx,cz,True) if self.fluid_light is not None else (world,cx,cz)) for cz in range((z0-halo)//16,(z0+size+halo-1)//16+1)
                  for cx in range((x0-halo)//16,(x0+size+halo-1)//16+1))
        from itertools import islice
        # Bounded batches also work on Python versions before Executor.map(buffersize).
        while batch := list(islice(coords, 16)):
            for cx,cz,decoded in pool.map(decode_chunk,batch):
                if decoded is None: continue
                states,sky,biomes,high=decoded
                if self.fluid_light is not None:
                    packed=sky
                    sky=packed.translate(bytes(v&15 for v in range(256)))
                self.max_y=max(self.max_y,high)
                xbase,zbase=cx*16-x0+halo,cz*16-z0+halo
                ix=max(0,-xbase)
                length=min(16,w-xbase)-ix
                for iz in range(max(0,-zbase),min(16,w-zbase)):
                    src=iz*16+ix
                    dst=(zbase+iz)*w+xbase+ix
                    self.biomes[dst:dst+length]=biomes[src:src+length]
                    self.columns[dst:dst+length]=bytes([1])*length
                    for y in range(256):
                        i,j=y*256+src,(y+1)*w*w+dst
                        self.states[j:j+length]=states[i:i+length]
                        self.light[j:j+length]=sky[i:i+length]
                        if self.fluid_light is not None:self.fluid_light[j:j+length]=packed[i:i+length]
                    j=257*w*w+dst
                    self.light[j:j+length]=bytes([15])*length

    def overview_coverage(self):
        """Return the inner footprint in the overview format's one-cell border."""
        stride=self.size+2
        coverage=bytearray(stride*stride)
        for row in range(self.depth):
            dst=(row+1)*stride+1
            src=(row+self.halo)*self.w+self.halo
            coverage[dst:dst+self.width]=self.columns[src:src+self.width]
        return coverage

    def extract(self, minimum):
        w, grid, light, kinds = self.w,self.states,self.light,self.kinds
        stride = w*w
        offsets=(1,-1,stride,-stride,w,-w)
        faces=[]
        counts=Counter()
        qualify=bytes(int(i>=minimum) for i in range(256))
        light=light[:(self.max_y+3)*stride].translate(qualify)
        if self.air_reach:
            light=exterior_air(grid,light,w,self.max_y+3,self.air_reach)
        light=expose_partial_cells(grid,light,w,self.catalog.kind)
        halo=self.halo
        above=int.from_bytes(light[:stride],'little')
        center=int.from_bytes(light[stride:2*stride],'little')
        for y in range(self.max_y+1):
            below=int.from_bytes(light[(y+2)*stride:(y+3)*stride],'little')
            candidates=(above|below|center|(center>>8)|(center<<8)|
                        (center>>(8*w))|(center<<(8*w)))
            above,center=center,below
            # Positive shifts may extend into the padding above this plane.
            candidate_bytes=candidates.to_bytes(stride+w,'little')
            for z in range(self.depth):
                start=(y+1)*stride+(z+halo)*w+halo
                row=(z+halo)*w+halo
                for match in NONZERO.finditer(candidate_bytes,row,row+self.width):
                    x=match.start()-row
                    pos=start+x
                    state=grid[pos]
                    if not state: continue
                    captured=getattr(self.catalog,'capture_positions',None)
                    if captured:
                        override=captured.get((self.x0+x,y,self.z0+z))
                        if override:
                            material=self.catalog.material(override)
                            expected=self.catalog.rows[material]['name']
                            if self.catalog.registry.get(state>>4)==expected:
                                if self.catalog.rows[material].get('emptyPass'):continue
                                faces.append((x,y,z,6,1,1,material,0))
                                counts['captured']+=1
                                continue
                    kind=self.catalog.kind(state)
                    if kind=='air': continue
                    near=[grid[pos+d] for d in offsets]
                    visible=[]
                    for f,(d,other) in enumerate(zip(offsets,near)):
                        if not (light[pos+d] or light[pos]): continue
                        k=self.catalog.kind(other) if other else 'air'
                        if other and k=='cube': continue
                        if other and k==kind and (kind in ('water','lava') or (kind in ('glass','leaf') and state==other)): continue
                        visible.append(f)
                    if not visible: continue
                    mat=self.catalog.material(state)
                    aux=0
                    if kind in ('pane','wall','fence'):
                        aux=connections(kind,state,near,kinds,self.catalog.registry)
                    elif kind=='space glass':
                        same = [((value>>4)==(state>>4)) for value in near]
                        aux = sum(1<<bit for bit,i in enumerate((0,1,4,5)) if same[i])
                        if not same[3]: aux |= 16
                        if not same[2]: aux |= 32
                    elif kind=='native' and 'parts' in self.catalog.rows[mat]:
                        aux=sum(1<<i for i,v in enumerate(near) if v>>4==state>>4)
                    elif kind=='stairs':
                        aux=stair_parts(state,near,kinds)
                    elif kind in ('leaf','plant') or self.catalog.registry.get(state>>4)=='minecraft:grass':
                        # Coarse legacy biome tint groups for this prototype.
                        biome=self.biomes[(z+halo)*w+x+halo]
                        aux=1 if biome in (2,17,35,36,37,38,39) else 2 if biome in (5,10,11,12,13,30,31) else 3 if biome==6 else 0
                    if 'biomeColors' in self.catalog.rows[mat]:aux=self.biomes[(z+halo)*w+x+halo]
                    variants=self.catalog.rows[mat].get('textureVariants')
                    if variants:
                        # Stable world-coordinate variation that survives tile boundaries.
                        key=(x+self.x0)*3129871 ^ (z+self.z0)*116129781 ^ y
                        aux=(key*key*42317861+key*11 >> 16) % len(variants)
                    counts[kind]+=1
                    if kind in FULL:
                        for f in visible:
                            mask=aux
                            if kind=='water' and self.fluid_light is not None:
                                # BlockFluidRenderer combines the light at the face and immediately above it.
                                sample=pos if f==2 else pos+d
                                a=self.fluid_light[sample];b=self.fluid_light[min(sample+stride,len(grid)-1)]
                                mask=256+(max(a&15,b&15)<<4)+max(a>>4,b>>4)
                            if 'ctm' in self.catalog.rows[mat]:
                                u,v=(w,-stride) if f<2 else (1,w) if f<4 else (1,-stride)
                                mask=ctm_mask(grid,pos,state,u,v,offsets[f])
                            faces.append((x,y,z,f,1,1,mat,mask))
                    else:
                        faces.append((x,y,z,6,1,1,mat,aux))
        return faces,counts
