"""Preview Forge's captured quads and texture sprites in the map viewer."""
import argparse
import base64
import gzip
import hashlib
import json
from pathlib import Path
from storage import flat

HERE=Path(__file__).resolve().parent
SIDES=('east','west','up','down','south','north')



def pack_matching(source,output):
    """Separate repeated captured geometry from position-specific vertex lighting."""
    shapes={};images={};materials=[];material_ids={};positions=[]
    for group in json.loads(source.read_text())['captures']:
        path=source.parent/group
        batch=json.loads(path.read_text())
        ids=[];local_images={}
        if isinstance(batch,list):
            templates=batch
            placements=([*b['position'],i] for i,b in enumerate(templates))
        else:
            templates=json.loads((path.parent/batch['models']).read_text())
            placements=batch['placements']
        for block in templates:
            faces=[];colors=bytearray()
            for q in block['quads']:
                file=q['png']
                if Path(file).name!=file:raise ValueError('Invalid sprite filename')
                if file not in local_images:
                    raw=(path.parent/file).read_bytes()
                    identifier=q['sprite']+'@'+hashlib.sha256(raw).hexdigest()
                    local_images[file]=identifier
                    if identifier not in images:images[identifier]=[q['sprite'],base64.b64encode(raw).decode()]
                v=q['vertices']
                faces.append([SIDES.index(q['face']),local_images[file],[p[:3] for p in v],[p[3:] for p in v],
                              q['layer']=='TRANSLUCENT',[(q['tint']>>k&255)/255 for k in (16,8,0)]])
                if 'billboard' in q:faces[-1].extend([None,q['billboard']])
                for color in q.get('litColors',[]):
                    colors.extend(round(min(1,max(0,c))*255) for c in color)
                    if len(color)==3:colors.append(255)
            shape=hashlib.sha256(json.dumps(faces,separators=(',',':')).encode()).hexdigest()
            shapes.setdefault(shape,faces)
            key=block['block'],shape,bytes(colors)
            if key not in material_ids:
                material_ids[key]=len(materials)
                materials.append([block['block'],shape,base64.b64encode(colors).decode()])
            ids.append(material_ids[key])
        positions.extend([x,y,z,ids[m]] for x,y,z,m in placements)
    payload=dict(shapes=shapes,sprites=images,appearances=materials,placements=positions)
    tmp=output.with_suffix('.part')
    with gzip.open(tmp,'wt') as file:json.dump(payload,file,separators=(',',':'))
    tmp.replace(output)


def assemble(source, return_rows=False):
    if source.suffix=='.gz':
        with gzip.open(source,'rt') as packed:blocks=json.load(packed)
    else:blocks=json.loads(source.read_text())
    if return_rows and isinstance(blocks,dict) and 'railModels' in blocks:
        sprites=blocks['sprites'];indices={name:i for i,name in enumerate(sprites)}
        models=blocks['railModels']
        for variants in models.values():
            for faces in variants.values():
                for q in faces:q[1]=indices[q[1]]
        materials=[dict(name=name,kind='rail',meta=0,faces=[-1]*6,shapeKey='rail:'+model,
                        variants=models[model],railParts=parts,emptyPass=not parts,packedColors='')
                   for name,model,parts in blocks['railMaterials']]
        return materials,list(sprites.values()),[(x,y,z,6,1,1,m,0) for x,y,z,m in blocks['placements']],0,0
    if return_rows and isinstance(blocks,dict) and 'shapes' in blocks:
        sprites=blocks['sprites'];indices={name:i for i,name in enumerate(sprites)}
        for shape in blocks['shapes'].values():
            for q in shape:q[1]=indices[q[1]]
        materials=[dict(name=name,kind='captured',meta=0,faces=[-1]*6,shapeKey=key,
                        variants={0:blocks['shapes'][key]},packedColors=colors,emptyPass=not blocks['shapes'][key])
                   for name,key,colors in blocks['appearances']]
        return materials,list(sprites.values()),[(x,y,z,6,1,1,m,0) for x,y,z,m in blocks['placements']],0,0
    if return_rows and isinstance(blocks,dict) and 'placements' in blocks:
        materials,images,samples,_,_=assemble(source.parent/blocks['models'],True)
        positions=[(x,y,z,6,1,1,samples[model][6],0) for x,y,z,model in blocks['placements']]
        return materials,images,positions,0,0
    if return_rows and isinstance(blocks,dict) and 'captures' in blocks:
        materials=[];images=[];image_ids={};positions={}
        for relative in blocks['captures']:
            source_materials,source_images,rows,x0,z0=assemble(source.parent/relative,True)
            indices={}
            for i,(name,raw) in enumerate(source_images):
                if (name,raw) not in image_ids:
                    image_ids[name,raw]=len(images);images.append([name,raw])
                indices[i]=image_ids[name,raw]
            offset=len(materials)
            remapped=set()
            for m in source_materials:
                for quads in m['variants'].values():
                    if id(quads) in remapped:continue
                    remapped.add(id(quads))
                    for q in quads:q[1]=indices.get(q[1],-1)
                materials.append(m)
            for x,y,z,_,__,___,m,_ in rows:positions[x+x0,y,z+z0]=offset+m
        return materials,images,[(x,y,z,6,1,1,m,0) for (x,y,z),m in positions.items()],0,0
    if not isinstance(blocks,list):raise ValueError(f'Capture failed: {blocks}')
    if not blocks:raise ValueError('Capture contains no blocks')
    x0=min(b['position'][0] for b in blocks)
    z0=min(b['position'][2] for b in blocks)
    size=max(max(b['position'][0]-x0,b['position'][2]-z0) for b in blocks)+1
    if not return_rows and size>192:raise ValueError('Captured coordinates must fit in a 192-block square')
    images=[];sprites={};materials=[];definitions={};rows=[]
    for block in blocks:
        x,y,z=block['position']
        if not 0<=y<=255:raise ValueError('Captured Y outside Minecraft 1.12 bounds')
        quads=[]
        for quad in block['quads']:
            name=quad['png']
            if Path(name).name!=name or not name.endswith('.png'):raise ValueError('Invalid sprite path')
            if name not in sprites:
                path=source.parent/name
                if path.is_file():
                    sprites[name]=len(images)
                    images.append([quad['sprite'],base64.b64encode(path.read_bytes()).decode()])
                else:sprites[name]=-1
            v=quad['vertices']
            tint=quad['tint']
            rgb=[((tint>>shift)&255)/255 for shift in (16,8,0)]
            quads.append([SIDES.index(quad['face']),sprites[name],[[round(c*4096)/4096 for c in p[:3]] for p in v],
                          [[round(c*4096)/4096 for c in p[3:5]] for p in v],quad['layer']=='TRANSLUCENT',rgb]+([[[round(c,4) for c in color] for color in quad['litColors']]] if 'litColors' in quad else []))
        if not quads and not return_rows:continue
        key=json.dumps([block['block'],quads],separators=(',',':'))
        if key not in definitions:
            definitions[key]=len(materials)
            materials.append(dict(name=block['block'],kind='captured',meta=0,faces=[-1]*6,variants={0:quads},emptyPass=not quads))
        rows.append((x-x0,y,z-z0,6,1,1,definitions[key],0))
    if not rows:raise ValueError('Capture contains no baked block models')
    if return_rows:return materials,images,rows,x0,z0
    ymin,ymax=min(r[1] for r in rows),1+max(r[1] for r in rows)
    scene=dict(name='Minecraft client geometry',x=x0,z=z0,size=max(size,4),ymin=ymin,ymax=ymax,
               height=(ymin+ymax)/2,geometry=base64.b64encode(gzip.compress(flat(rows),mtime=0)).decode(),
               levels={})
    return dict(images=images,materials=materials,scenes=[scene])


def sampled_faces(world, materials, positions, registry):
    """Reuse observed sprite and tint only for an unambiguous full cube state."""
    from collections import defaultdict
    from anvil import cached_chunk
    observed=defaultdict(lambda: [set() for _ in SIDES])
    invalid=set()
    for (x,y,z),material in positions.items():
        chunk=cached_chunk((world,x//16,z//16))
        if chunk[2] is None:continue
        states=chunk[2][0]
        state=states[y*256+(z%16)*16+x%16]
        row=materials[material-(1<<20)]
        if registry.get(state>>4)!=row['name'] or 'packedColors' in row:continue
        for side,texture,points,uv,translucent,tint,*lit in row['variants'][0]:
            if lit:continue  # World lighting is local to this position.
            axis=(0,0,1,1,2,2)[side]
            plane=1-(side%2)
            corners={tuple(round(v) for v in point) for point in points}
            if (translucent or texture<0 or len(corners)!=4
                or any(abs(point[axis]-plane)>.001 or any(abs(v-round(v))>.001 or round(v) not in (0,1) for v in point) for point in points)):
                invalid.add(state)
                break
            observed[state][side].add((texture,tuple(tint)))
    return {state:[next(iter(choices)) for choices in sides] for state,sides in observed.items()
            if state not in invalid and all(len(choices)==1 for choices in sides)}


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('capture',type=Path)
    parser.add_argument('output',type=Path)
    args=parser.parse_args()
    data=json.dumps(assemble(args.capture),separators=(',',':')).replace('<','\\u003c')
    args.output.write_text((HERE/'viewer.html').read_text().replace('/*DATASET*/',data)
                           .replace('/*VIEWER*/',(HERE/'viewer.js').read_text()))


if __name__=='__main__':main()
