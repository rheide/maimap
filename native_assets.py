"""Read ordinary 1.12 client resources, with inherited textures and JSON elements."""
from functools import lru_cache
import json
import math
import os
from pathlib import Path
from zipfile import ZipFile

SIDES=('east','west','up','down','south','north')


def find_client():
    if configured:=os.environ.get('MAIMAP_CLIENT_JAR'):
        return Path(configured)
    home=Path.home()
    locations=[home/'.minecraft/versions/1.12.2/1.12.2.jar',
               home/'.local/share/PrismLauncher/libraries/com/mojang/minecraft/1.12.2/minecraft-1.12.2-client.jar',
               home/'.var/app/org.prismlauncher.PrismLauncher/data/PrismLauncher/libraries/com/mojang/minecraft/1.12.2/minecraft-1.12.2-client.jar']
    if os.name=='nt':
        roaming=Path(os.environ.get('APPDATA',home/'AppData/Roaming'))
        locations.extend([roaming/'.minecraft/versions/1.12.2/1.12.2.jar',
                          roaming/'PrismLauncher/libraries/com/mojang/minecraft/1.12.2/minecraft-1.12.2-client.jar'])
    return next((p for p in locations if p.is_file()),None)


def resource(name,default='minecraft'):
    parts=name.split(':',1)
    return parts if len(parts)==2 else (default,name)


def rotate(pt,axis,angle,origin,rescale=False):
    if not angle:return pt
    a,b={'x':(1,2),'y':(2,0),'z':(0,1)}[axis]
    xyz=list(pt);u,v=xyz[a]-origin[a],xyz[b]-origin[b]
    c,s=math.cos(math.radians(angle)),math.sin(math.radians(angle))
    scale=1/abs(c) if rescale and abs(c)>1e-7 else 1
    xyz[a]=origin[a]+(u*c-v*s)*scale
    xyz[b]=origin[b]+(u*s+v*c)*scale
    return xyz


@lru_cache(maxsize=48)
def archive(path):
    return ZipFile(path)


class Assets:
    def __init__(self,archives):
        self.files={}
        self.state_models={}
        for path in archives:
            with ZipFile(path) as jar:
                for key in jar.namelist():
                    if key.startswith('assets/') and key.endswith(('.json','.png','.png.mcmeta')):
                        self.files[key.lower()]=path,key

    @lru_cache(maxsize=4096)
    def read_json(self,key):
        entry=self.files.get(key.lower())
        if not entry:return {}
        try:return json.loads(archive(entry[0]).read(entry[1]))
        except (ValueError,UnicodeError):return {}

    @lru_cache(maxsize=4096)
    def model(self,ns,name,depth=0):
        if depth>12:return {}
        name=name.removeprefix('block/')
        src=self.read_json(f'assets/{ns}/models/block/{name}.json')
        if not src:return {}
        parent=self.model(*resource(src['parent']),depth+1) if src.get('parent') else {}
        return {**parent,**src,'textures':{**parent.get('textures',{}),**src.get('textures',{})}}

    @lru_cache(maxsize=4096)
    def resolve(self,name,meta,forced=None,texture_overrides=()):
        ns,n=resource(name)
        # These vanilla states use different asset paths in the 1.12 client.
        prop=None
        if ns=='minecraft':
            woods=['oak','spruce','birch','jungle','acacia','dark_oak']
            if n in ('log','log2','leaves','leaves2','planks'):
                i=(meta&3)+(4 if n.endswith('2') else 0) if n!='planks' else meta&7
                n=woods[min(i,5)]+('_planks' if n=='planks' else '_log' if 'log' in n else '_leaves')
                if n.endswith('_log'):prop='axis='+['y','x','z','none'][(meta>>2)&3]
            elif n in ('concrete','concrete_powder','stained_glass','stained_glass_pane','wool','carpet'):
                dye=('white orange magenta light_blue yellow lime pink gray silver cyan purple blue brown green red black').split()[meta]
                n=dye+'_'+n
            elif n=='grass':prop='snowy=false'
            elif n=='tallgrass':n=['dead_bush','tall_grass','fern'][min(meta,2)]
            elif n=='dirt':n=['dirt','coarse_dirt','podzol'][min(meta,2)]
            elif n=='stone':n=['stone','granite','smooth_granite','diorite','smooth_diorite','andesite','smooth_andesite'][min(meta,6)]
            elif n=='sand' and meta==1:n='red_sand'
            elif n=='snow_layer':prop='layers='+str((meta&7)+1)
        doc=self.read_json(f'assets/{ns}/blockstates/{n}.json')
        property_entry=None
        location=self.state_models.get(name,{}).get(str(meta))
        if location and not forced:
            path,separator,variant=location.partition('#')
            if separator:
                model_ns,model_name=resource(path)
                registered=self.read_json(f'assets/{model_ns}/blockstates/{model_name}.json')
                # Vanilla variant keys are conjunctions and their order is immaterial.
                match=next((key for key in registered.get('variants',{})
                            if sorted(key.split(','))==sorted(variant.split(','))),None)
                if match is not None:
                    ns,n,doc,prop=model_ns,model_name,registered,match
                elif registered.get('forge_marker')==1:
                    # Forge can declare independent property tables instead of a combined key.
                    selected={}
                    for pair in variant.split(','):
                        key,sep,value=pair.partition('=')
                        table=registered.get('variants',{}).get(key)
                        choice=table.get(value) if sep and isinstance(table,dict) else None
                        if not isinstance(choice,dict) or 'submodel' in choice:break
                        textures={**selected.get('textures',{}),**choice.get('textures',{})}
                        selected.update(choice)
                        if textures:selected['textures']=textures
                    else:
                        ns,n,doc,property_entry=model_ns,model_name,registered,selected
        variants=doc.get('variants',{})
        default=doc.get('defaults',{})
        explicit=next((k for k in (prop,'normal','',f'meta={meta}',f'metadata={meta}') if k in variants),None)
        choices=[k for k in variants if k!='inventory']
        approximate=False
        if property_entry is not None:entry=property_entry
        elif explicit is not None:entry=variants[explicit]
        elif len(choices)==1:entry=variants[choices[0]]
        elif default.get('model') and all(k in SIDES for k in choices):entry={};approximate=bool(choices)
        elif choices:
            entry=variants[choices[0]];approximate=True
        else:entry={}
        if isinstance(entry,list):entry=entry[0] if entry else {}
        if not isinstance(entry,dict):return None
        ref=entry.get('model',default.get('model',n))
        if forced:
            ref=forced;entry={};default={};approximate=False
        if not isinstance(ref,str):return None
        mns,mname=resource(ref,ns if ref==n and not doc else 'minecraft')
        model=self.model(mns,mname)
        textures={**model.get('textures',{}),**default.get('textures',{}),**entry.get('textures',{}),**dict(texture_overrides)}
        def texture(value):
            for _ in range(12):
                if not value.startswith('#'):break
                value=textures.get(value[1:],'')
            tns,t=resource(value)
            t=t.removeprefix('blocks/')
            return (tns,t) if f'assets/{tns}/textures/blocks/{t}.png'.lower() in self.files else None
        faces=[texture('#'+s) or texture('#'+('top' if s=='up' else 'bottom' if s=='down' else 'side')) or texture('#all') for s in SIDES]
        quads=[]
        first_faces={}
        for element in model.get('elements',[]):
            a,b,c=element['from'];A,B,C=element['to']
            corners=[[(A,b,c),(A,B,c),(A,B,C),(A,b,C)],[(a,b,c),(a,B,c),(a,B,C),(a,b,C)],
                     [(a,B,c),(A,B,c),(A,B,C),(a,B,C)],[(a,b,c),(A,b,c),(A,b,C),(a,b,C)],
                     [(a,b,C),(A,b,C),(A,B,C),(a,B,C)],[(a,b,c),(A,b,c),(A,B,c),(a,B,c)]]
            for side,face in element.get('faces',{}).items():
                if side not in SIDES:continue
                i=SIDES.index(side)
                tex=texture(face.get('texture',''))
                if not tex:continue
                faces[i]=first_faces.setdefault(i,tex)
                pts=[]
                uvs=[]
                # Local face UV defaults follow the vanilla block model axes.
                for pt in corners[i]:
                    px,py,pz=pt
                    uv=[(16-pz,16-py),(pz,16-py),(px,pz),(px,16-pz),(px,16-py),(16-px,16-py)][i]
                    uvs.append(uv)
                    r=element.get('rotation')
                    if r:pt=rotate(pt,r['axis'],r['angle'],r['origin'],r.get('rescale',False))
                    for axis in ('x','y'):
                        angle=entry.get(axis,0)
                        if isinstance(angle,(int,float)):
                            pt=rotate(pt,axis,-angle,[8]*3)
                    pts.append([round(v/16,5) for v in pt])
                if 'uv' in face:
                    u0,v0,u1,v1=face['uv']
                    us,vs=zip(*uvs);umin,umax=min(us),max(us);vmin,vmax=min(vs),max(vs)
                    uvs=[(u0+(u-umin)*(u1-u0)/(umax-umin or 1),v0+(v-vmin)*(v1-v0)/(vmax-vmin or 1)) for u,v in uvs]
                shift=(face.get('rotation',0)//90)%4
                uvs=uvs[shift:]+uvs[:shift]
                quads.append((i,tex,pts,[[round(u/16,5),round(v/16,5)] for u,v in uvs]))
        fallback=next((v for k in ('all','cross','side','particle',*textures) if (v:=texture('#'+k))),None)
        faces=[f or fallback for f in faces]
        if not any(faces):return None
        simple=bool(model.get('elements')) and all(e['from']==[0,0,0] and e['to']==[16,16,16]
                                                    and 'rotation' not in e for e in model['elements'])
        parts=[]
        if not forced:
            for side,conditions in variants.items():
                if side not in SIDES or not isinstance(conditions,dict):continue
                for flag in ('false','true'):
                    group=conditions.get(flag,{})
                    if not isinstance(group,dict):continue
                    submodels=group.get('submodel',{})
                    if not isinstance(submodels,dict):continue
                    for sub in submodels.values():
                        if not isinstance(sub,dict) or 'model' not in sub:continue
                        extra=self.resolve(name,meta,sub['model'])
                        if extra and extra[1]:parts.append((SIDES.index(side),flag=='true',extra[1]))
        return faces,(quads if forced or not simple or parts else []),approximate,parts
