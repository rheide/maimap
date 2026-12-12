"""Rebuild saved, bridge-dirtied chunks against a published district. Run alongside serve.py."""
import argparse
import base64
from contextlib import closing
import gzip
import hashlib
import json
from pathlib import Path
import re
import sqlite3
import struct
import time
import traceback
from tempfile import NamedTemporaryFile

from anvil import cached_chunk, level
from archive_catalog import decode_materials, encode_materials
from capture_preview import assemble
from catalog_files import publish_catalog
from wide_lod import publish_wide
from district import LocalReads, saved_chunks
from geometry import Area
from lod import overviews, open_spans, layered_columns
from materials import Catalog
from native_assets import archive
from storage import stream_encoding, unpack_geometry
from history_store import publication_lock,references,retire
from bridge_spool import consume

DATA=re.compile(r'(<script id="data" type="application/json">)(.*?)(</script>)',re.S)

def compact(obj):
    return json.dumps(obj,separators=(',',':')).replace('<',r'\u003c')

def publish(path,body):
    with NamedTemporaryFile(dir=path.parent,delete=False) as f:
        f.write(body);name=f.name
    Path(name).replace(path)

def saved_at(world,cx,cz):
    path=world/'region'/f'r.{cx//32}.{cz//32}.mca'
    try:
        with path.open('rb') as f:
            slot=(cz%32)*32+cx%32
            f.seek(slot*4)
            if not int.from_bytes(f.read(4),'big'):return 0
            f.seek(4096+slot*4)
            seconds=int.from_bytes(f.read(4),'big')
            return min(seconds*1000+999,path.stat().st_mtime_ns//1_000_000)
    except FileNotFoundError:return 0

def key(tile):return f"{tile['x']},{tile['z']}"

def read_events(db,path,scene,since):
    if not path.exists():return
    import os
    with db,path.open('rb') as f:
        stat=os.fstat(f.fileno())
        db.execute('create table if not exists journal_offsets(inode integer primary key,offset integer)')
        db.execute('insert or ignore into journal_offsets select inode,offset from cursor')
        db.execute('delete from cursor')
        row=db.execute('select offset from journal_offsets where inode=?',(stat.st_ino,)).fetchone()
        f.seek(row[0] if row and row[0]<=stat.st_size else 0)
        for _ in range(20000):
            pos=f.tell();line=f.readline()
            if not line.endswith(b'\n'):f.seek(pos);break
            try:stamp,dim,cx,cz=map(int,line.split())
            except ValueError:continue
            if stamp<since or dim!=scene.get('dimension',0):continue
            if (cx*16+26<scene['x'] or cz*16+26<scene['z'] or cx*16-11>=scene['x']+scene['size'] or cz*16-11>=scene['z']+scene['size']):continue
            db.execute('insert into dirty values(?,?,?,?) on conflict(x,z) do update set latest=max(latest,excluded.latest)',(cx,cz,stamp,stamp))
        db.execute('insert or replace into journal_offsets values(?,?)',(stat.st_ino,f.tell()))

class Rebuilder:
    def __init__(self,site,server,world,tints):
        self.site=site
        self.html=(site/'index.html').read_text()
        self.data=json.loads(DATA.search(self.html)[2]);self.scene=self.data['scenes'][0]
        self.world=world;self.server=server;self.tints=tints;self.catalog=None
        self.save=site.with_suffix('.sqlite')
        self.tiles={key(t):t for t in self.scene['tiles']}
        self.delta={}
        # Recover the browser pointer if the process stopped after the SQLite commit.
        with closing(sqlite3.connect(self.save)) as db:
            exists=db.execute("select 1 from sqlite_master where name='live_publication'").fetchone()
            row=db.execute('select revision from live_publication where id=1').fetchone() if exists else None
        if row and row[0]!=self.data.get('liveRevision'):
            patch=json.loads(gzip.decompress((site/row[0]).read_bytes()))
            self.tiles.update(patch['tiles'])
            self.scene['tiles']=list(self.tiles.values())
            self.data['catalogFiles']=patch['catalogFiles']
            if patch.get('wide'):self.scene['wide']=patch['wide']
            self.publish_revision(row[0])
        if self.data.get('liveRevision'):
            published=json.loads(gzip.decompress((site/self.data['liveRevision']).read_bytes()))['tiles']
            self.delta={k:self.tiles[k] for k in published}

    def load_catalog(self):
        overlay=self.site.with_suffix('.live-render.json.gz')
        version=overlay.stat().st_mtime_ns if overlay.exists() else None
        if self.catalog and self.overlay_version==version:return
        self.overlay_version=version
        save=self.world if (self.world/'level.dat').exists() else self.world.parent
        registry={r['V']:r['K'] for r in level(save)['FML']['Registries']['minecraft:blocks']['ids']}
        # Mod updates can replace a JAR in place while this service stays up.
        # Do not pair fresh resource paths with stale ZIP directory offsets.
        archive.cache_clear()
        c=Catalog(self.server,registry,tint_file=self.tints)
        with closing(sqlite3.connect(self.save)) as db:
            rows,images=db.execute('select materials,images from catalog where id=1').fetchone()
            c.rows=decode_materials(rows)
            for name,digest in json.loads(images):
                blob=db.execute('select body from blobs where hash=?',(bytes.fromhex(digest),)).fetchone()[0]
                c.assets.append([name,base64.b64encode(blob).decode()])
        ids={name:i for i,name in registry.items()}
        for i,r in enumerate(c.rows):
            if r['kind'] not in ('rail','captured') and r['name'] in ids:
                c.ids.setdefault(ids[r['name']]*16+r.get('meta',0),i)
        self.catalog=c
        self.published_rows=len(c.rows)
        self.position_captures=self.load_position_captures(c)
        self.scene_ids={}
        with closing(sqlite3.connect(self.save)) as db:
            for i,meta in db.execute('select id,meta from scenes'):
                self.scene_ids[key(json.loads(meta))]=i

    def load_position_captures(self,c):
        source=self.site.with_suffix('.live-capture.json.gz')
        tiles={}
        overlay=self.site.with_suffix('.live-render.json.gz')
        sources=[p for p in (source,overlay) if p.exists()]
        if not sources:return tiles
        materials=[];rows=[]
        for path in sources:
            batch,images,positions,x0,z0=assemble(path,True)
            self.import_materials(c,batch,images,len(materials))
            for a,y,b,_,__,___,i,_ in positions:
                rows.append((a+x0,y,b+z0,len(materials)+i))
            materials.extend(batch)
        c.capture_rows=materials
        # Imported regions can start on a different 128-block grid. Bin the
        # captures by world coordinates and intersect against real tile bounds.
        sx,sz=self.scene['x'],self.scene['z']
        for x,y,z,i in rows:
            origin=(sx+(x-sx)//128*128,sz+(z-sz)//128*128)
            tiles.setdefault(origin,{})[x,y,z]=(1<<20)+i
        return tiles

    @staticmethod
    def import_materials(c,materials,images,offset):
        assets={tuple(image):i for i,image in enumerate(c.assets)}
        indices={}
        for i,image in enumerate(images):
            key=tuple(image)
            if key not in assets:
                assets[key]=len(c.assets)
                c.assets.append(image)
            indices[i]=assets[key]
        known={r['captureKey']:i for i,r in enumerate(c.rows) if 'captureKey' in r}
        visited=set()
        for i,m in enumerate(materials):
            for quads in m['variants'].values():
                if id(quads) in visited:continue
                visited.add(id(quads))
                for q in quads:q[1]=indices.get(q[1],-1)
            digest=hashlib.sha256(compact(m).encode()).hexdigest()
            m['captureKey']=digest
            if digest in known:c.ids[(1<<20)+offset+i]=known[digest]

    def rebuild(self,chunks):
        with publication_lock(self.site):self.rebuild_locked(chunks)

    def rebuild_locked(self,chunks):
        self.load_catalog()
        c=self.catalog;cached_chunk.cache_clear()
        changes={}
        candidates=self.tiles.copy()
        saved_only=self.scene.get('savedOnly')
        if saved_only:
            sx,sz,size=self.scene['x'],self.scene['z'],self.scene['size']
            for a,b in chunks:
                for x in range(sx+max(0,(a*16-sx)//128)*128,min(sx+size,a*16+16),128):
                    for z in range(sz+max(0,(b*16-sz)//128)*128,min(sz+size,b*16+16),128):
                        candidates.setdefault(f'{x},{z}',dict(x=x,z=z,width=min(128,sx+size-x),
                            depth=min(128,sz+size-z),palette=[]))
        for k,t in candidates.items():
            x,z=t['x'],t['z'];width,depth=t['width'],t['depth']
            boxes=[(a*16-11,b*16-11,a*16+27,b*16+27) for a,b in chunks
                   if a*16-11<x+width and a*16+27>x and b*16-11<z+depth and b*16+27>z]
            if not boxes:continue
            if k not in self.tiles:boxes=[(x,z,x+width,z+depth)]
            old=[] if k not in self.tiles else unpack_geometry(gzip.decompress((self.site/t['files']['1']).read_bytes()))
            palette=t['palette'][:];local={gid:i for i,gid in enumerate(palette)}
            # Restore positioned captures already published at this spot, including rail placements.
            c.capture_positions.clear()
            for a,y,b,f,_,__,i,_ in old:
                gid=palette[i]
                if f==6 and c.rows[gid]['kind'] in ('captured','rail'):
                    token=(1<<32)+gid;c.ids[token]=gid;c.capture_positions[x+a,y,z+b]=token
            sx,sz=self.scene['x'],self.scene['z']
            for bx in range((x-sx)//128,(x+width-1-sx)//128+1):
                for bz in range((z-sz)//128,(z+depth-1-sz)//128+1):
                    c.capture_positions.update(self.position_captures.get((sx+128*bx,sz+128*bz),{}))
            saved=saved_chunks(self.world,x,z,width,depth) if saved_only or getattr(self,"saved_reads",False) else None
            area=Area(self.world,x,z,128,c,LocalReads(saved),width=width,depth=depth,air_reach=10)
            coverage=area.overview_coverage()
            mask={(a,b) for a in range(width) for b in range(depth) if coverage[(b+1)*130+a+1]
                  and any(l<=x+a<r and n<=z+b<s for l,n,r,s in boxes)}
            if not mask:continue
            fresh,_=area.extract(1)
            rows=[r for r in old if (r[0],r[2]) not in mask]
            for a,y,b,f,w,h,gid,aux in fresh:
                if (a,b) not in mask:continue
                if gid not in local:local[gid]=len(palette);palette.append(gid)
                rows.append((a,y,b,f,w,h,local[gid],aux))
            if sorted(rows)==sorted(old):continue
            rails=[(a,y,b,i) for a,y,b,_,__,___,i,_ in rows if c.rows[palette[i]]['kind']=='rail']
            landscape=[r for r in rows if c.rows[palette[r[6]]]['kind']!='rail'] if rails else rows
            for b in range(depth):
                for a in range(width):
                    # The base export may contain predictions for unsaved terrain.
                    if self.scene.get('predictedChunks') and not coverage[(b+1)*130+a+1]:
                        cx=(x+a)//16;cz=(z+b)//16;idx=(cz%32)*32+cx%32
                        bits=self.scene['predictedChunks'].get(f'{cx//32},{cz//32}')
                        if bits and base64.b64decode(bits)[idx//8]&(1<<(idx%8)):coverage[(b+1)*130+a+1]=1
            materials=[c.rows[i] for i in palette]
            bodies=overviews(landscape,128,materials,coverage,steps=(2,4,8,16),facades=True,width=width,depth=depth)
            bodies[1]=stream_encoding(rows,128)[0][1]
            tile={**t,'palette':palette,'files':{},'columns':sum(coverage),'ymin':min((r[1] for r in rows),default=0),'ymax':1+max((r[1] for r in rows),default=0)}
            tile.pop('rails',None)
            if rails:tile['rails']=rails
            old_spans=[r for r in t.get('openSpans',[]) if not any((r[0]+i,r[1]+j) in mask for i in range(16) for j in range(16))]
            new_spans=open_spans(area,[r for r in landscape if (r[0],r[2]) in mask],materials)
            tile['openSpans']=old_spans+new_spans
            for step,body in bodies.items():
                name=f'lod-{step}-{hashlib.sha256(body).hexdigest()}.bin.gz'
                tile['files'][str(step)]=name
                if not (self.site/name).exists():publish(self.site/name,body)
            changes[k]=(tile,bodies)
        if not changes:return
        neighbors={k:dict(t) for k,t in self.tiles.items() if any(abs(t['x']-v['x'])<=256 and abs(t['z']-v['z'])<=256 for v,_ in changes.values())}
        neighbors.update({k:v for k,(v,_) in changes.items()})
        for t in neighbors.values():t.pop('layered',None)
        layered_columns(neighbors.values(),self.site,c.rows)
        old_references=references(self.data)
        with closing(sqlite3.connect(self.save)) as db,db:
            for k,t in neighbors.items():
                if k not in changes and (t.get('layered')==self.tiles[k].get('layered') or not any(abs(t['x']-v['x'])<=128 and abs(t['z']-v['z'])<=128 for v,_ in changes.values())):continue
                # A new pointer invalidates worker meshes even when only the neighboring edge changed.
                t.pop('liveVersion',None)
                t['liveVersion']=hashlib.sha256(compact(t).encode()).hexdigest()
                self.tiles[k]=t;self.delta[k]=t
                meta={n:v for n,v in t.items() if n not in ('files','layered')}
                if k not in self.scene_ids:
                    self.scene_ids[k]=db.execute('insert into scenes(meta) values(?)',(compact(meta),)).lastrowid
                i=self.scene_ids[k];db.execute('update scenes set meta=? where id=?',(compact(meta),i))
                for step,body in changes.get(k,(None,{}))[1].items():
                    digest=hashlib.sha256(body).digest()
                    db.execute('insert or ignore into blobs values(?,?)',(digest,body))
                    if step==1:db.execute('update scenes set hash=? where id=?',(digest,i))
                    else:db.execute('insert or replace into lods values(?,?,?)',(i,step,digest))
            if len(c.rows)!=self.published_rows:
                refs=[]
                for name,encoded in c.assets:
                    raw=base64.b64decode(encoded);digest=hashlib.sha256(raw).digest();refs.append([name,digest.hex()])
                    db.execute('insert or ignore into blobs values(?,?)',(digest,raw))
                db.execute('update catalog set materials=?,images=? where id=1',(encode_materials(c.rows),compact(refs)))
                self.data['catalogFiles']=publish_catalog(self.site,dict(materials=c.rows,images=c.assets))
            self.scene['tiles']=list(self.tiles.values())
            if self.scene.get('wide'):
                publish_wide(self.scene,self.site,c.rows,changed=[t for t,_ in changes.values()])
            patch=compact(dict(tiles=self.delta,catalogFiles=self.data['catalogFiles'],wide=self.scene.get('wide'))).encode()
            revision='live-'+hashlib.sha256(patch).hexdigest()+'.json.gz'
            publish(self.site/revision,gzip.compress(patch,mtime=0))
            new_references=references({**self.data,'liveRevision':revision})
            retire(db,old_references-new_references,int(time.time()))
            db.execute('create table if not exists live_publication(id integer primary key,revision text not null)')
            db.execute('insert or replace into live_publication values(1,?)',(revision,))
        self.published_rows=len(c.rows)
        self.scene['tiles']=list(self.tiles.values())
        self.publish_revision(revision)
        print('Published',len(changes),'changed tiles',revision,flush=True)

    def publish_revision(self,revision):
        self.data['liveRevision']=revision
        self.data['liveUpdates']=True
        entry=self.site/'index.html'
        html=DATA.sub(lambda m:m[1]+compact(self.data)+m[3],entry.read_text(),count=1)
        publish(entry,html.encode())
        publish(self.site/'live-revision.json',compact(dict(revision=revision)).encode())


def main():
    import fcntl
    p=argparse.ArgumentParser(description=__doc__)
    for arg in ('site','server'):p.add_argument('--'+arg,type=Path,required=True)
    p.add_argument('--world',type=Path);p.add_argument('--bridge-dir',type=Path);p.add_argument('--tints',type=Path)
    p.add_argument('--saved-reads',action='store_true',help='Skip missing chunk slots even in previously generated maps')
    p.add_argument('--rotate-bridge-journals',action='store_true',help='Own the shared bridge spool and bound raw event retention')
    args=p.parse_args();site=args.site.resolve()
    with site.with_suffix('.live.lock').open('w') as lock,closing(sqlite3.connect(site.with_suffix('.live.sqlite'))) as db:
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
        engine=Rebuilder(site,args.server,args.world or args.server/'world',args.tints)
        engine.saved_reads=args.saved_reads
        engine.data['liveUpdates']=True
        entry=site/'index.html'
        initial=DATA.sub(lambda m:m[1]+compact(engine.data)+m[3],engine.html,count=1)
        if initial!=engine.html:publish(entry,initial.encode())
        publish(site/'live-revision.json',compact(dict(revision=engine.data.get('liveRevision'))).encode())
        # The immutable base archive represents the world as of its export.
        db.executescript('create table if not exists cursor(inode,offset);create table if not exists dirty(x,z,first,latest,primary key(x,z));create table if not exists base(stamp);')
        if not db.execute('select 1 from base').fetchone():
            db.execute('insert into base values(?)',(engine.scene.get('exportStarted',int(site.with_suffix('.json').stat().st_mtime*1000)-600000),));db.commit()
        since=db.execute('select stamp from base').fetchone()[0]
        journal=(args.bridge_dir or args.server/'surface-atlas')/'updates.tsv'
        while True:
            try:
                if args.rotate_bridge_journals:consume(db,journal.parent,engine.scene,since,time.time(),read_events)
                else:read_events(db,journal,engine.scene,since)
                ready=[(x,z,latest,stamp) for x,z,first,latest in db.execute('select * from dirty order by first') if (stamp:=saved_at(engine.world,x,z))>=first][:8]
                if ready:
                    engine.rebuild([(x,z) for x,z,_,_ in ready])
                    with db:
                        for x,z,latest,stamp in ready:
                            if stamp>=latest:db.execute('delete from dirty where x=? and z=?',(x,z))
                            else:db.execute('update dirty set first=? where x=? and z=?',(stamp+1,x,z))
            except Exception:
                traceback.print_exc()
                # Reopen the last committed manifest before retrying the durable queue.
                engine=Rebuilder(site,args.server,args.world or args.server/'world',args.tints)
                engine.saved_reads=args.saved_reads
            time.sleep(3)
if __name__=='__main__':main()
