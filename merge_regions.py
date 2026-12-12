"""Stage verified district exports alongside a live district, preserving its newer tiles."""
import argparse
import base64
import copy
import gzip
import hashlib
import json
import os
from pathlib import Path
import sqlite3

from archive_catalog import decode_materials, encode_materials
from catalog_files import publish_catalog
from wide_lod import publish_wide
from history_store import manifest, publication_lock, references
from live_refresh import compact, publish
from lod import overviews, publish_structures
from storage import stream_encoding, unpack_geometry


def subtract(tile,core):
    x,z=tile['x'],tile['z']
    end=x+tile['width']
    bottom=z+tile['depth']
    a,b,c,d=core
    if x>=c or z>=d or end<=a or bottom<=b:
        yield x,z,end,bottom
        return
    if x<a:yield x,z,a,bottom
    if end>c:yield c,z,end,bottom
    if z<b:yield max(x,a),z,min(end,c),b
    if bottom>d:yield max(x,a),d,min(end,c),bottom


def remap(row,image,material):
    row=copy.deepcopy(row)
    if 'geometryRef' in row:row['geometryRef']=material(row['geometryRef'])
    for field in ('faces','textureVariants'):
        if field in row:row[field]=[image(i) for i in row[field]]
    if 'ctm' in row:row['ctm']=image(row['ctm'])
    for box in row.get('boxes',[]):box[-1]=[image(i) for i in box[-1]]
    for quads in [row.get('quads',[])]+list(row.get('variants',{}).values())+[part[2] for part in row.get('parts',[])]:
        for quad in quads:quad[1]=image(quad[1])
    return row


def fingerprint(row):
    return hashlib.sha256(json.dumps(row,sort_keys=True,separators=(',',':')).encode()).digest()


class Merger:
    def __init__(self,site,stage,db):
        self.site=site
        self.stage=stage
        self.db=db
        self.data=manifest(site/'index.html')
        self.scene=self.data['scenes'][0]
        s=self.scene
        if 'coreBounds' not in s:
            s['coreBounds']=[s['x'],s['z'],s['x']+s['size'],s['z']+s['size']]
            s['home']=[s['x']+s['size']/2,s['z']+s['size']/2]
        self.core=s['coreBounds']
        self.db.execute('create table if not exists imported_regions(name text primary key, columns integer)')
        self.done={r[0] for r in self.db.execute('select name from imported_regions')}
        rows,refs=db.execute('select materials,images from catalog where id=1').fetchone()
        self.materials=decode_materials(rows)
        self.ids={fingerprint(row):i for i,row in enumerate(self.materials)}
        self.images=json.loads(refs)
        self.sprites={tuple(ref):i for i,ref in enumerate(self.images)}
        self.names=references(self.data)
        self.keys={(t['x'],t['z']) for t in s['tiles']}

    def put(self,body):
        digest=hashlib.sha256(body).digest()
        self.db.execute('insert or ignore into blobs values(?,?)',(digest,body))
        return digest

    def asset(self,source,name):
        path=source/name
        if Path(name).name!=name or hashlib.sha256(path.read_bytes()).hexdigest() not in name:
            raise ValueError(f'Invalid asset {path}')
        if name not in self.names:
            if not (self.stage/name).exists():os.link(path,self.stage/name)
            self.names.add(name)

    def cropped(self,tile,bounds,folder):
        x,z,right,bottom=bounds
        width,depth=right-x,bottom-z
        dx,dz=x-tile['x'],z-tile['z']
        source=unpack_geometry(gzip.decompress((folder/tile['files']['1']).read_bytes()))
        rows=[(a-dx,y,b-dz,*rest) for a,y,b,*rest in source if dx<=a<dx+width and dz<=b<dz+depth]
        local=[self.materials[i] for i in tile['palette']]
        rails=[[a,y,b,i] for a,y,b,_,__,___,i,v in rows if local[i]['kind']=='rail']
        land=[r for r in rows if local[r[6]]['kind']!='rail']
        mask=bytearray(130*130)
        for b in range(depth):mask[(b+1)*130+1:(b+1)*130+1+width]=bytes([1])*width
        bodies=overviews(land,128,local,mask,steps=(2,4,8,16),facades=True,width=width,depth=depth)
        bodies[1]=stream_encoding(rows,128)[0][1]
        t=dict(tile,x=x,z=z,width=width,depth=depth,columns=width*depth,files={})
        t.pop('rails',None)
        if rails:t['rails']=rails
        for key in ('openSpans','layered'):
            cells={}
            for a,b,h in tile.get(key,[]):
                for i in range(max(0,a-dx)//16,min(width,a+16-dx-1)//16+1):
                    for j in range(max(0,b-dz)//16,min(depth,b+16-dz-1)//16+1):
                        cells[i,j]=max(cells.get((i,j),0),h)
            t[key]=[[i*16,j*16,h] for (i,j),h in cells.items() if i*16<width and j*16<depth]
        for step,body in bodies.items():
            name=f'lod-{step}-{hashlib.sha256(body).hexdigest()}.bin.gz'
            t['files'][str(step)]=name
            if not (self.stage/name).exists():
                if (self.site/name).exists():os.link(self.site/name,self.stage/name)
                else:(self.stage/name).write_bytes(body)
            self.names.add(name)
        publish_structures(t,self.stage)
        self.names.update(t['files'].values())
        return t

    def insert(self,t,folder):
        key=t['x'],t['z']
        if key in self.keys:raise ValueError(f'Duplicate tile {key}')
        self.keys.add(key)
        hashes={}
        for step,name in t['files'].items():
            if step=='structure':continue
            hashes[int(step)]=self.put((folder/name).read_bytes())
        meta={k:v for k,v in t.items() if k not in ('files','layered')}
        scene=self.db.execute('insert into scenes(meta,hash) values(?,?)',(compact(meta),hashes.pop(1))).lastrowid
        self.db.executemany('insert into lods values(?,?,?)',((scene,k,h) for k,h in hashes.items()))
        self.scene['tiles'].append(t)

    def region(self,folder):
        src=manifest(folder/'index.html')['scenes'][0]
        with sqlite3.connect(folder.with_suffix('.sqlite').as_uri()+'?mode=ro',uri=True) as part:
            encoded,images=part.execute('select materials,images from catalog').fetchone()
            rows=decode_materials(encoded)
            refs=json.loads(images)
            material_ids={}
            def image(i):
                if i<0:return i
                ref=tuple(refs[i])
                if ref not in self.sprites:
                    body=part.execute('select body from blobs where hash=?',(bytes.fromhex(ref[1]),)).fetchone()[0]
                    if self.put(body).hex()!=ref[1]:raise ValueError('Sprite digest mismatch')
                    self.sprites[ref]=len(self.images)
                    self.images.append(ref)
                return self.sprites[ref]
            def material(i):
                if i not in material_ids:
                    row=remap(rows[i],image,material)
                    h=fingerprint(row)
                    if h not in self.ids:
                        self.ids[h]=len(self.materials)
                        self.materials.append(row)
                    material_ids[i]=self.ids[h]
                return material_ids[i]
            added=0
            for t in src['tiles']:
                parts=list(subtract(t,self.core))
                if not parts:continue
                t['palette']=[material(i) for i in t['palette']]
                for bounds in parts:
                    x,z,right,bottom=bounds
                    added+=(right-x)*(bottom-z)
                    # Regrid partial cells from geometry at import, including
                    # region edges that do not intersect the live district.
                    if (right-x==t['width'] and bottom-z==t['depth']
                            and not (t['width']%16 or t['depth']%16)):
                        for name in t['files'].values():self.asset(folder,name)
                        self.insert(t,folder)
                    else:self.insert(self.cropped(t,bounds,folder),self.stage)
        a,b,c,d=self.core
        overlap=max(0,min(c,src['x']+src['size'])-max(a,src['x']))*max(0,min(d,src['z']+src['size'])-max(b,src['z']))
        if added+overlap!=src['size']**2:raise ValueError('Incomplete coverage')
        self.db.execute('insert into imported_regions values(?,?)',(folder.name,added))
        bits=self.scene.setdefault('predictedChunks',{})
        for key,value in src.get('predictedChunks',{}).items():
            old=base64.b64decode(bits[key]) if key in bits else bytes(128)
            bits[key]=base64.b64encode(bytes(a|b for a,b in zip(old,base64.b64decode(value)))).decode()

    def finish(self,bounds):
        s=self.scene
        tiles=s['tiles']
        low,high=bounds
        if any(t['x']<low or t['z']<low or t['x']+t['width']>high+1 or t['z']+t['depth']>high+1 for t in tiles):
            raise ValueError('Archive bounds do not cover the merged tiles')
        s.update(x=low,z=low,size=high-low+1,ymin=min(t['ymin'] for t in tiles),ymax=max(t['ymax'] for t in tiles))
        images=[]
        for name,h in self.images:
            body=self.db.execute('select body from blobs where hash=?',(bytes.fromhex(h),)).fetchone()[0]
            images.append([name,base64.b64encode(body).decode()])
        self.db.execute('update catalog set materials=?,images=? where id=1',(encode_materials(self.materials),compact(self.images)))
        publish_wide(s,self.stage,self.materials,base=self.site)
        catalog=publish_catalog(self.stage,dict(materials=self.materials,images=images))
        self.data['catalogFiles']=catalog
        patch=compact(dict(tiles={},catalogFiles=catalog)).encode()
        revision='live-'+hashlib.sha256(patch).hexdigest()+'.json.gz'
        publish(self.stage/revision,gzip.compress(patch,mtime=0))
        self.db.execute('create table if not exists live_publication(id integer primary key,revision text not null)')
        self.db.execute('insert or replace into live_publication values(1,?)',(revision,))
        self.data['liveRevision']=revision
        publish(self.stage/'live-revision.json',compact(dict(revision=revision)).encode())
        publish(self.stage/'manifest.json',compact(self.data).encode())
        print(len(tiles),'tiles',sum(t['columns'] for t in tiles),'columns',len(self.materials),'materials',len(images),'sprites',flush=True)


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('site',type=Path)
    parser.add_argument('archive',type=Path)
    parser.add_argument('stage',type=Path)
    args=parser.parse_args()
    site=args.site.resolve()
    stage=args.stage.resolve()
    bounds=json.loads((args.archive/'start.json').read_text())['bounds']
    stage.mkdir()
    db=sqlite3.connect(stage/'merged.sqlite')
    with publication_lock(site),sqlite3.connect(site.with_suffix('.sqlite').as_uri()+'?mode=ro',uri=True) as source:
        source.backup(db)
        publish(stage/'original.sha256',hashlib.sha256((site/'index.html').read_bytes()).hexdigest().encode())
        merger=Merger(site,stage,db)
    markers=sorted(args.archive.resolve().glob('area-*.done'))
    for i,marker in enumerate(markers):
        if marker.stem in merger.done:continue
        merger.region(marker.with_suffix(''))
        db.commit()
        print(i+1,len(markers),marker.stem,flush=True)
    merger.finish(bounds)
    db.commit()
    if db.execute("pragma quick_check").fetchall()!=[("ok",)]:raise ValueError("Database integrity check failed")
    if db.execute("pragma foreign_key_check").fetchone():raise ValueError("Dangling map reference")
    db.close()
    (stage/"verified").touch()


if __name__=='__main__':main()
