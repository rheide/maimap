"""Hourly rendered-map captures, daily rollup, and garbage collection for retired live assets."""
import argparse
from collections import defaultdict
from contextlib import closing,contextmanager
from datetime import datetime,timezone,timedelta
from map_platform import exclusive
import gzip
import json
import os
from pathlib import Path
import re
import sqlite3
from tempfile import NamedTemporaryFile

STAMP='%Y-%m-%dT%H-%M-%SZ'
DATE=re.compile(r'\d{4}-\d\d-\d\dT\d\d-\d\d-\d\dZ')
OBJECT=re.compile(r'(?:(?:lod-\d+|models|sprites|structure)-[0-9a-f]{64}\.bin|(?:catalog|live)-[0-9a-f]{64}\.json)\.gz')
DATA=re.compile(r'<script id="data" type="application/json">(.*?)</script>',re.S)

@contextmanager
def publication_lock(site):
    with site.with_suffix('.publish.lock').open('a') as lock:
        exclusive(lock,wait=True)
        yield

def manifest(path):
    if path.suffix=='.gz':return json.loads(gzip.decompress(path.read_bytes()))
    match=DATA.search(path.read_text())
    if not match:raise ValueError(f'Missing map manifest in {path}')
    return json.loads(match[1])

def references(data):
    files=set()
    if 'catalogFiles' in data:
        for k in ('pages','sprites'):files.update(data['catalogFiles'][k])
    elif 'catalog' in data:files.add(data['catalog'])
    if data.get('liveRevision'):files.add(data['liveRevision'])
    for scene in data['scenes']:
        for tile in scene.get('tiles',[]):files.update(tile['files'].values())
        for level in scene.get('wide',{}).values():
            for page in level:files.update(page['files'].values())
    return files

def captures(site):
    folder=site/'snapshots'
    return {p.name.split('.')[0]:p for ext in ('*.json.gz','*.html') for p in folder.glob(ext)
            if DATE.fullmatch(p.name.split('.')[0])}

def hourly(site,now):
    now=now.astimezone(timezone.utc);stamp=now.strftime(STAMP)
    with publication_lock(site):
        history=captures(site)
        if any(date[:13]==stamp[:13] for date in history):return None
        data=manifest(site/'index.html')
        for name in references(data):
            if Path(name).name!=name or not (site/name).is_file():raise ValueError('Missing map asset '+name)
        for scene in data['scenes']:scene['predict']=False
        data.pop('liveUpdates',None);data.pop('liveRevision',None)
        raw=json.dumps(data,separators=(',',':')).encode()
        body=gzip.compress(raw,compresslevel=5,mtime=0)
        folder=site/'snapshots';folder.mkdir(exist_ok=True)
        path=folder/(stamp+'.json.gz')
        previous=next((history[k] for k in sorted(history,reverse=True) if history[k].suffix=='.gz'),None)
        if previous and previous.stat().st_size==len(body) and previous.read_bytes()==body:
            os.link(previous,path)
        else:
            with NamedTemporaryFile(dir=folder,delete=False) as tmp:tmp.write(body)
            Path(tmp.name).replace(path)
        return path

def rollup_plan(history,now,hours):
    cutoff=(now-timedelta(hours=hours)).astimezone(timezone.utc).strftime(STAMP)
    days=defaultdict(list)
    for stamp,path in history.items():
        if path.suffix=='.gz':days[stamp[:10]].append(stamp)
    return {stamp for group in days.values() for stamp in group if stamp<cutoff and stamp!=max(group)}

def retire(db,names,when):
    db.execute('create table if not exists live_retired(name text primary key,stamp integer not null)')
    db.executemany('insert or replace into live_retired values(?,?)',
                   ((name,when) for name in set(names) if OBJECT.fullmatch(name)))

def cleanup(site,now,hours,apply=False):
    with publication_lock(site):
        history=captures(site);drop=rollup_plan(history,now,hours)
        dbfile=site.with_suffix('.sqlite')
        removed=[];byte_count=0
        if apply:
            for stamp in drop:history[stamp].unlink()
        if dbfile.is_file():
            with closing(sqlite3.connect(dbfile)) as db:
                tracked=db.execute("select 1 from sqlite_master where name='live_retired'").fetchone()
                candidates=dict(db.execute('select name,stamp from live_retired where stamp<=?',(now.timestamp()-86400,))) if tracked else {}
                if candidates:
                    keep=references(manifest(site/'index.html'))
                    for stamp,p in history.items():
                        if stamp not in drop:keep.update(references(manifest(p)))
                    for name in candidates.keys()-keep:
                        if not OBJECT.fullmatch(name):continue
                        path=site/name
                        if path.is_file():
                            byte_count+=path.stat().st_size
                            if apply:path.unlink()
                        removed.append(name)
                if apply:
                    # Historical maps read their immutable web objects, independently of the latest DB.
                    refs=json.loads(db.execute('select images from catalog where id=1').fetchone()[0])
                    db.execute('create temp table keep(hash blob primary key)')
                    db.executemany('insert or ignore into keep values(?)',((bytes.fromhex(h),) for _,h in refs))
                    db.execute('delete from blobs where hash not in (select hash from keep union select hash from scenes union select hash from lods)')
                    if tracked:db.executemany('delete from live_retired where name=?',((n,) for n in removed))
                    db.commit()
        return dict(expiredCaptures=sorted(drop),retiredObjects=len(removed),retiredBytes=byte_count)

def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('site',type=Path);p.add_argument('--keep-hourly-hours',type=int,default=48)
    p.add_argument('--apply',action='store_true',help='Apply the rollup and reclaim unreferenced objects')
    args=p.parse_args()
    if args.keep_hourly_hours<1:p.error('Hourly retention must be positive')
    print(json.dumps(cleanup(args.site,datetime.now(timezone.utc),args.keep_hourly_hours,args.apply),indent=2))
if __name__=='__main__':main()
