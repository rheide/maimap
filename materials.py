"""Appearance catalog. Read texture assets locally when building the preview."""
import base64
import json
import re
from zipfile import ZipFile
from native_assets import Assets, archive, find_client
from space_glass import PREFIX, variants_for


def shape(name):
    if name.startswith(PREFIX): return 'space glass'
    n = name.split(':')[-1]
    if n in ('bright_air','breatheable_air','bright_breathable_air','air','cave_air','bright_breatheable_air'): return 'air'
    if n.startswith('glasspanedyed') or n=='ironpane': return 'pane'
    if n.endswith('fence_gate'): return 'gate'
    if n.endswith('_fence') or n == 'fence': return 'fence'
    if n in ('iron_bars','glass_pane','stained_glass_pane'): return 'pane'
    if n == 'cobblestone_wall': return 'wall'
    if '_stairs' in n: return 'stairs'
    if 'slab' in n and 'double' not in n: return 'slab'
    if n in ('water','flowing_water'): return 'water'
    if n in ('lava','flowing_lava'): return 'lava'
    if 'leaves' in n: return 'leaf'
    if 'glass' in n: return 'glass'
    if n in ('carpet','snow_layer','waterlily','rail','golden_rail','redstone_wire'): return 'layer'
    if n in ('yellow_flower','red_flower','tallgrass','double_plant','deadbush','sapling','reeds','brown_mushroom','red_mushroom') or n.startswith(('flower_', 'plant_')): return 'plant'
    if n in ('torch','redstone_torch','unlit_redstone_torch'): return 'torch'
    return 'cube'


class Catalog:
    def __init__(self, root, registry, client=None, native_only=False, capture=None, world=None, tint_file=None):
        self.registry = registry
        if not tint_file and capture:
            companion=capture.parent/'block-tints.json'
            if companion.is_file():tint_file=companion
        self.state_tints=json.loads(tint_file.read_text()) if tint_file else {}
        lighting=tint_file.with_name('lightmap.json') if tint_file else None
        self.lightmap=json.loads(lighting.read_text()) if lighting and lighting.is_file() else []
        biome_colors=tint_file.with_name('biome-tints.json') if tint_file else None
        self.biome_colors=json.loads(biome_colors.read_text()) if biome_colors and biome_colors.is_file() else {}
        self.generic_assets=False
        mods=sorted((root/'mods').glob('*.jar'))
        client=client or find_client()
        self.native=Assets(([client] if client else [])+[p for p in mods if not p.name.startswith('Dynmap-')])
        if tint_file:
            state_models=tint_file.with_name('state-models.json')
            if state_models.is_file():self.native.state_models=json.loads(state_models.read_text())
        bundled=next((p for p in mods if p.name.startswith('Dynmap-')),None)
        self.jar=ZipFile(bundled) if bundled and not native_only else None
        self.rules = {}
        for line in (self.jar.read('texture_0.txt').decode().splitlines() if self.jar else []):
            # Select legacy rules applicable to Minecraft 1.12.2.
            version = re.match(r'^\[([^]]+)\]', line)
            if version:
                lo, _, hi = version[1].partition('-')
                def ver(s): return tuple(map(int,(s+'.0.0').split('.')[:3]))
                try:
                    if (lo and ver(lo) > (1,12,2)) or (hi and ver(hi) < (1,12,2)): continue
                except ValueError: continue
                line = line[version.end():]
            if not line.startswith('block:'): continue
            fields = [s.split('=',1) for s in line[6:].split(',') if '=' in s]
            ids = [v for k,v in fields if k=='id']
            metas = [int(v) for k,v in fields if k=='data' and v.isdigit()] or range(16)
            for name in ids:
                for meta in metas:
                    self.rules.setdefault((name,meta),{}).update(fields)
        self.capture_positions = {}
        self.capture_rows = []
        self.shape_ids = {}
        self.sampled_faces = {}
        self.ids = {}
        self.rows = []
        self.kind_cache = {}
        self.images = {}
        self.assets = []
        self.mod_rules = {}
        self.boxes = {}
        installed = {n.partition(':')[0] for n in registry.values()}
        for path in ([] if native_only else sorted((root/'dynmap/renderdata').glob('*/1.12.2/*-texture.txt'))):
            lines = path.read_text(errors='replace').splitlines()
            ns = next((s[8:].strip() for s in lines if s.startswith('modname:')), '')
            if ns not in installed: continue
            aliases = {}
            for line in lines:
                if not line.startswith(('texture:', 'block:')): continue
                fields = dict(pair.split('=',1) for pair in line.split(':',1)[1].split(',') if '=' in pair)
                if line.startswith('texture:'):
                    m=re.fullmatch(r'assets/([^/]+)/textures/blocks/(.+)\.png',fields.get('filename',''))
                    if m: aliases[fields['id']] = m.groups()
                elif fields.get('data','').isdigit():
                    patches={int(k[5:]):aliases[v.split(':')[-1]] for k,v in fields.items()
                             if k.startswith('patch') and k[5:].isdigit() and v.split(':')[-1] in aliases}
                    if patches: self.mod_rules[ns+':'+fields['id'].lstrip('%'),int(fields['data'])]=patches
            models=path.with_name(path.name.replace('-texture','-models'))
            if not models.exists(): continue
            for line in models.read_text(errors='replace').splitlines():
                if 'class=org.dynmap.hdmap.renderer.CuboidRenderer' not in line: continue
                fields=dict(pair.split('=',1) for pair in line.split(':',1)[1].split(',') if '=' in pair)
                if not fields.get('data','').isdigit(): continue
                boxes=[]
                for key,v in fields.items():
                    if not key.startswith('cuboid'): continue
                    parts=v.split('/')
                    if len(parts)!=3: continue
                    bounds=[float(j) for xyz in parts[:2] for j in xyz.split(':')]
                    indices=[int(j) for j in parts[2].split(':')]
                    if len(bounds)==6 and len(indices)==6: boxes.append((bounds,indices))
                if boxes: self.boxes[ns+':'+fields['id'].lstrip('%'),int(fields['data'])]=boxes

        if capture:
            from capture_preview import assemble
            captured,images,positions,x0,z0=assemble(capture,return_rows=True)
            # Capture materials share the atlas texture array with save-derived materials.
            for name,raw in images:
                self.assets.append([name,raw])
            self.capture_rows=captured
            self.capture_positions={(x+x0,y,z+z0):(1<<20)+idx for x,y,z,_,__,___,idx,_ in positions}

            from capture_preview import sampled_faces
            self.sampled_faces=sampled_faces(world or root/'world',captured,self.capture_positions,registry)

    def kind(self,state):
        if state not in self.kind_cache:
            bid,meta=divmod(state,16)
            name=self.registry.get(bid,'unknown:block')
            k=shape(name)
            if self.generic_assets and k=='space glass':k='cube'
            boxes=self.boxes.get((name,meta))
            if k=='cube' and boxes and not any(b==[0,0,0,1,1,1] for b,_ in boxes):
                k='model'
            if k in ('cube','model') and state:
                native=self.native.resolve(name,meta)
                if native and native[1] and (not native[2] or not boxes):
                    k='native'
            self.kind_cache[state]=k
        return self.kind_cache[state]

    def image(self, ns, tex):
        tex=tex.lower()
        key = (ns,tex)
        if key in self.images: return self.images[key]
        entry=self.native.files.get(f'assets/{ns}/textures/blocks/{tex}.png')
        if entry: raw=archive(entry[0]).read(entry[1])
        elif ns == 'minecraft' and self.jar:
            path = f'texturepacks/standard/assets/minecraft/textures/blocks/{tex}.png'
            try: raw = self.jar.read(path)
            except KeyError: return -1
        else: return -1
        self.images[key] = len(self.assets)
        self.assets.append([tex,base64.b64encode(raw).decode()])
        return self.images[key]

    def material(self, state):
        if state in self.ids: return self.ids[state]
        if state>=1<<20 and self.capture_rows:
            self.ids[state]=len(self.rows)
            row=self.capture_rows[state-(1<<20)]
            if 'shapeKey' in row:
                row=row.copy()
                if len(self.rows)==0:self.shape_ids.clear()
                key=row.pop('shapeKey')
                if key in self.shape_ids:
                    del row['variants'];row['geometryRef']=self.shape_ids[key]
                else:self.shape_ids[key]=len(self.rows)
            self.rows.append(row)
            return self.ids[state]
        bid, meta = divmod(state,16)
        name = self.registry.get(bid,f'unknown:id_{bid}')
        ns,n = name.split(':',1)
        kind = self.kind(state)
        if kind=='space glass':
            variants = variants_for(self.native,name)
            if variants:
                rows = {i:[[side,self.image(*tex),points,uv,translucent]
                           for side,tex,points,uv,translucent in quads] for i,quads in variants.items()}
                pane = next(q[1] for q in rows[0] if q[4])
                row = dict(name=name,meta=meta,kind=kind,faces=[pane]*6,
                           source='Galacticraft layered models',variants=rows)
                self.ids[state] = len(self.rows)
                self.rows.append(row)
                return self.ids[state]
        rule = self.rules.get((n,meta),{}) if ns=='minecraft' else {}
        faces = []
        for side in ['east','west','top','bottom','south','north']:
            horizontal = side in ('top','bottom')
            keys = [side, 'topbottom' if horizontal else 'allsides','allfaces','patch0','patch0-1','patch0-2']
            tex = next((rule[k].split(':')[-1] for k in keys if k in rule), n)
            faces.append(self.image(ns,tex))
        patches=self.mod_rules.get((name,meta),{})
        boxes=self.boxes.get((name,meta),[])
        order=[5,4,1,0,3,2]
        if boxes:
            # Cuboid face order is bottom, top, west, east, north, south.
            order=[boxes[0][1][i] for i in (3,2,1,0,5,4)]
        if patches:
            first=next(iter(patches.values()))
            faces=[self.image(*patches.get(i,first)) for i in order]
        source='compatibility' if patches or rule else 'texture filename'
        native=self.native.resolve(name,meta)
        if native and (not native[2] or max(faces)<0 or kind=='native'):
            faces=[self.image(*t) if t else -1 for t in native[0]]
            source='native representative' if native[2] else 'native model'
        missing = all(i<0 for i in faces)
        if missing and ns=='minecraft':
            alt = {'fence':'planks_oak','gate':'planks_oak','wall':'cobblestone','torch':'torch_on','water':'water_still','lava':'lava_still','plant':'tallgrass'}.get(kind)
            if alt: faces = [self.image(ns,alt)]*6
        row = dict(name=name,meta=meta,kind=kind,faces=faces,source=source if max(faces)>=0 else 'unresolved')
        if not self.generic_assets and name=='ceramics:clay_hard' and meta<8:
            names=('porcelain','dark','marine','golden','dragon','lava','rainbow','monochrome')
            doc=self.native.read_json('assets/ceramics/blockstates/clay_hard.json')
            definitions=doc.get('variants',{}).get(f'type={names[meta]}_bricks',[])
            variants=[self.image(ns,v['textures']['all'].split('/blocks/')[-1].split('blocks/')[-1])
                      for v in definitions if 'all' in v.get('textures',{})]
            if variants and min(variants)>=0:
                row.update(faces=[variants[0]]*6,textureVariants=variants,source='native model variants')
        biome_colors=self.biome_colors.get(name,{}).get(str(meta))
        if biome_colors and kind in ('cube','leaf') and 'ctm' not in row:
            row['biomeColors']={b:[v[i] for i in (5,4,1,0,3,2)] for b,v in biome_colors.items()}
        if kind=='water' and self.lightmap:row['lightmap']=self.lightmap
        if kind=='native':
            def render_quads(quads):
                return [[side,self.image(*tex),points,uv] for side,tex,points,uv in quads]
            row['quads']=render_quads(native[1])
            if native[3]: row['parts']=[[side,flag,render_quads(quads)] for side,flag,quads in native[3]]
        if kind=='model':
            row['boxes']=[[*b,[self.image(*patches[j]) if j in patches else -1 for j in (idx[i] for i in (3,2,1,0,5,4))]] for b,idx in boxes]
        if kind in ('cube','glass') and len(set(faces))==1 and faces[0]>=0:
            tex=self.assets[faces[0]][0]
            rule=self.native.read_json(f'assets/{ns}/textures/blocks/{tex}.png.mcmeta').get('ctm',{})
            links=rule.get('textures',[])
            if rule.get('type')=='ctm' and links and isinstance(links[0],str):
                tns,_,path=links[0].partition(':')
                ctm=self.image(tns,path.removeprefix('blocks/'))
                if ctm>=0: row['ctm']=ctm
        if ns=='chisel' and kind in ('cube','glass') and patches:
            source=next(iter(patches.values()))[1]
            sibling=source+'_ct'
            if meta==2 and source.endswith('/framed'): sibling=source+'_fancy_ct'
            ctm=self.image(ns,sibling)
            if ctm>=0: row['ctm']=ctm
        if state in self.sampled_faces and kind in ('cube','leaf'):
            samples=self.sampled_faces[state]
            row.update(faces=[t for t,_ in samples],faceTints=[c for _,c in samples],source='sampled Minecraft cube faces')
        colors=self.state_tints.get(name,{}).get(str(meta))
        if colors:
            # Minecraft EnumFacing order is down, up, north, south, west, east.
            row['faceTints']=[[(colors[i]>>shift&255)/255 for shift in (16,8,0)]
                              if colors[i] is not None else None for i in (5,4,1,0,3,2)]
        self.ids[state] = len(self.rows)
        self.rows.append(row)
        return self.ids[state]
