"""Export cardinal beam tracks from Immersive Railroading's saved placements and OBJ packs."""
import argparse
import base64
import gzip
import hashlib
import json
import math
from collections import defaultdict
from pathlib import Path, PurePosixPath
from zipfile import ZipFile

from anvil import chunk


def resource(identifier):
    namespace, path = identifier.split(':', 1)
    return f'assets/{namespace}/{path}'


def load_model(archive, track, gauge, grouped=False):
    definition = json.loads(archive.read(resource(track)))
    matches = [(float(rule[1:]), model) for rule, model in definition['models'].items()
               if rule.startswith('>') and gauge > float(rule[1:])]
    if not matches:
        return None
    path = PurePosixPath(resource(max(matches)[1]))
    vertices, uv, faces, textures = [], [], [], {}
    material = None
    group = ""
    for line in archive.read(str(path)).decode().splitlines():
        fields = line.split()
        if not fields:
            continue
        op, args = fields[0], fields[1:]
        if op in ('g','o'):group=' '.join(args)
        elif op == 'v':
            vertices.append(tuple(map(float, args[:3])))
        elif op == 'vt':
            u, v = map(float, args[:2])
            uv.append([u, 1-v])
        elif op == 'mtllib':
            for item in archive.read(str(path.parent/' '.join(args))).decode().splitlines():
                if item.startswith('newmtl '):
                    material = item[7:].strip()
                elif item.startswith('map_Kd '):
                    textures[material] = str(path.parent/item[7:].strip())
        elif op == 'usemtl':
            material = ' '.join(args)
        elif op == 'f':
            ids = [pair.split('/') for pair in args]
            if material not in textures or any(len(v)<2 or not v[1] for v in ids):
                return None
            for i in range(1,len(ids)-1):
                corners = [ids[j] for j in (0,i,i+1,i+1)]
                faces.append((textures[material], [vertices[int(v[0])-1] for v in corners],
                              [uv[int(v[1])-1] for v in corners]))
                if grouped:faces[-1]=(*faces[-1],group)
    return faces


def export(world, packs, bounds, output):
    x0,z0,width,depth = bounds
    groups = defaultdict(list)
    for cz in range(z0//16,(z0+depth-1)//16+1):
        for cx in range(x0//16,(x0+width-1)//16+1):
            data = chunk(world,cx,cz)
            for tile in data['TileEntities'] if data else ():
                name = tile.get('instanceId')
                if name not in ('immersiverailroading:block_rail','immersiverailroading:block_rail_gag'):
                    continue
                pos = tuple(tile[k] for k in 'xyz')
                delta = tile['instanceData']['parent']
                parent = tuple(v+delta[k] for v,k in zip(pos,'XYZ'))
                groups[parent].append((pos,name,tile['instanceData']))
    archives = [ZipFile(path) for path in sorted(packs.glob('*.zip'))]
    sprites, shapes, materials, ids, placements, models = {}, {}, [], {}, [], {}
    try:
        for parent, cells in groups.items():
            anchor = next((d for p,_,d in cells if p==parent and 'info' in d),None)
            if not anchor:
                continue
            info = anchor['info']
            settings = info['settings']
            if settings['type'] not in (0,6) or settings['bedItem']['id']!='minecraft:air':
                continue
            start = info['placement']
            end = info.get('custom',start)
            yaw = start['yaw']%360
            if yaw%90:
                continue
            along_z = yaw%180==0
            across = 0 if along_z else 2
            along = 2-across
            first = start['placementPosition']
            last = end['placementPosition']
            key = 'xyz'[across]
            if settings['type']==6 and (first[key]!=last[key] or (end['yaw']-yaw)%180):
                continue
            gauge = settings['gauge']
            track = settings['track']
            if (track,gauge) not in models:
                archive = next((a for a in reversed(archives) if resource(track) in a.namelist()),None)
                mesh = load_model(archive,track,gauge) if archive else None
                models[track,gauge] = mesh
                for tex in {f[0] for f in mesh or ()}:
                    sprites[tex] = [tex,base64.b64encode(archive.read(tex)).decode()]
            mesh = models[track,gauge]
            if not mesh or gauge!=1.435:
                continue
            center = parent[across]+first[key]
            heights = {p[along]:p[1]+d['height'] for p,_,d in cells if p[across]==math.floor(center)}
            if not heights:
                continue
            for pos,name,d in cells:
                if not (x0<=pos[0]<x0+width and z0<=pos[2]<z0+depth):
                    continue
                faces = []
                if pos[across]==math.floor(center):
                    t = pos[along]
                    h = heights[t]
                    lo,hi = heights.get(t-1),heights.get(t+1)
                    lo = (lo+h)/2 if lo is not None else h-(hi-h)/2 if hi is not None else h
                    hi = (hi+h)/2 if hi is not None else 2*h-lo
                    sign = 1 if yaw in (0,90) else -1
                    for texture,points,uv in mesh:
                        corners = []
                        for a,b,c in points:
                            axis = .5+a*sign
                            cross = center-pos[across]+c*sign*(-1 if along_z else 1)
                            y = lo+(hi-lo)*axis-pos[1]+b
                            corners.append([round(v,4) for v in ((cross,y,axis) if along_z else (axis,y,cross))])
                        A,B,C = corners[:3]
                        u,v = [[p[i]-A[i] for i in range(3)] for p in (B,C)]
                        n = [u[(i+1)%3]*v[(i+2)%3]-u[(i+2)%3]*v[(i+1)%3] for i in range(3)]
                        i = max(range(3),key=lambda k:abs(n[k]))
                        faces.append([2*i+int(n[i]<0),texture,corners,uv,False,[1,1,1]])
                digest = hashlib.sha256(json.dumps(faces,separators=(',',':')).encode()).hexdigest()
                shapes.setdefault(digest,faces)
                if (name,digest) not in ids:
                    ids[name,digest] = len(materials)
                    materials.append([name,digest,''])
                placements.append([*pos,ids[name,digest]])
    finally:
        for archive in archives:
            archive.close()
    if not sprites or not placements:
        raise ValueError('No supported beam track placements found')
    with gzip.open(output,'wt') as f:
        json.dump(dict(shapes=shapes,sprites=sprites,appearances=materials,placements=placements),f,separators=(',',':'))
    print(len(placements),'track cells,',len(shapes)-1,'segment shapes')


def export_paths(world,packs,bounds,game,output):
    """Ask the installed rail builder for segment transforms; share one texture mesh per group."""
    import tempfile
    import time
    x0,z0,width,depth=bounds
    groups=defaultdict(list)
    for cz in range(z0//16,(z0+depth-1)//16+1):
        for cx in range(x0//16,(x0+width-1)//16+1):
            data=chunk(world,cx,cz)
            for t in data['TileEntities'] if data else ():
                name=t.get('instanceId','')
                if name not in ('immersiverailroading:block_rail','immersiverailroading:block_rail_gag'):continue
                pos=tuple(t[k] for k in 'xyz');d=t['instanceData']
                parent=tuple(v+d['parent'][k] for v,k in zip(pos,'XYZ'))
                groups[parent].append((pos,name,d))
    anchors={}
    for parent,cells in groups.items():
        d=next((d for pos,_,d in cells if pos==parent),None)
        if d is None:
            x,y,z=parent
            c=chunk(world,x//16,z//16)
            d=next((t.get('instanceData') for t in c['TileEntities'] if (t['x'],t['y'],t['z'])==parent),None) if c else None
        if d and 'info' in d:anchors[parent]=d['info']
    folder=game/'maimap-capture'
    request=folder/'rail-path-request.json'
    if request.exists():raise RuntimeError('The rail render worker is busy')
    with tempfile.NamedTemporaryFile('w',dir=folder,delete=False) as draft:
        json.dump([{'info':info} for info in anchors.values()],draft)
    Path(draft.name).replace(request)
    deadline=time.monotonic()+180
    while request.exists():
        if time.monotonic()>deadline:raise TimeoutError('Private client did not process the rail path request')
        time.sleep(.1)
    paths=json.loads((folder/'rail-path-result.json').read_text())
    if not isinstance(paths,list) or len(paths)!=len(anchors):raise ValueError(f'Invalid path export: {str(paths)[:120]}')
    models={};sprites={};variants={};filters={};placements=[];materials=[];ids={}
    from contextlib import ExitStack
    with ExitStack() as stack:
        archives=[stack.enter_context(ZipFile(p)) for p in sorted(packs.glob('*.zip'))]
        for (parent,info),segments in zip(anchors.items(),paths):
            settings=info['settings'];track=settings['track'];gauge=settings['gauge']
            model=track+'@'+str(gauge)
            if settings['bedItem']['id']!='minecraft:air' or not segments:continue
            if model not in models:
                archive=next((a for a in reversed(archives) if resource(track) in a.namelist()),None)
                models[model]=load_model(archive,track,gauge,True) if archive else None
                for texture in {q[0] for q in models[model] or ()}:
                    sprites[texture]=[texture,base64.b64encode(archive.read(texture)).decode()]
                variants[model]={};filters[model]={}
            mesh=models[model]
            if not mesh:continue
            cells=groups[parent];assigned=defaultdict(list);by_xz=defaultdict(list)
            for pos,_,_ in cells:by_xz[pos[0],pos[2]].append(pos)
            for ox,oy,oz,yaw,pitch,length,names in segments:
                wx,wy,wz=parent[0]+ox,parent[1]+oy,parent[2]+oz
                if not (x0<=wx<x0+width and z0<=wz<z0+depth):continue
                candidates=by_xz.get((math.floor(wx),math.floor(wz))) or [p for p,_,_ in cells]
                pos=min(candidates,key=lambda p:(p[0]+.5-wx)**2+(p[1]-wy)**2+(p[2]+.5-wz)**2)
                selected=tuple(names)
                if selected not in filters[model]:
                    group=filters[model][selected]=len(filters[model])
                    variants[model][group]=[[2,texture,points,uv,False] for texture,points,uv,name in mesh
                                             if not names or any(prefix in name for prefix in names)]
                scale=gauge/1.435
                row=[filters[model][selected],wx-pos[0],wy-pos[1],wz-pos[2],yaw,pitch,
                     scale if length==-1 else length,scale]
                assigned[pos].append([round(v,5) for v in row])
            for pos,name,_ in cells:
                if not (x0<=pos[0]<x0+width and z0<=pos[2]<z0+depth):continue
                parts=assigned[pos]
                key=(name,model,json.dumps(parts))
                if key not in ids:
                    ids[key]=len(materials);materials.append([name,model,parts])
                placements.append([*pos,ids[key]])
    if not placements:raise ValueError('No supported saved rail models')
    result=dict(railModels=variants,sprites=sprites,railMaterials=materials,placements=placements)
    with tempfile.NamedTemporaryFile(dir=output.parent,delete=False) as draft:
        with gzip.GzipFile(fileobj=draft,mode='wb',mtime=0) as stream:
            stream.write(json.dumps(result,separators=(',',':')).encode())
    Path(draft.name).replace(output)
    print(len(anchors),'anchors;',len(placements),'cells;',sum(len(p) for p in paths),'render segments')


if __name__=='__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--world',type=Path,required=True)
    parser.add_argument('--packs',type=Path,required=True)
    parser.add_argument('--bounds',nargs=4,type=int,required=True)
    parser.add_argument('--output',type=Path,required=True)
    parser.add_argument('--worker-game',type=Path,help='Private matching client for all installed track paths')
    args = parser.parse_args()
    if args.worker_game:export_paths(args.world,args.packs,args.bounds,args.worker_game,args.output)
    else:export(args.world,args.packs,args.bounds,args.output)
