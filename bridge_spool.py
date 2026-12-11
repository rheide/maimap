"""Temporary bridge journals for a live map, rotated without modifying an open writer."""
from pathlib import Path
import os

def consume(db,bridge,scene,since,now,reader,keep_hours=2):
    hour=int(now//3600)
    db.execute('create table if not exists rotation(id integer primary key,hour integer)')
    last=db.execute('select hour from rotation where id=1').fetchone()
    spool=bridge/'maimap-spool'
    if not bridge.is_dir():return
    if last is None or hour>last[0]:
        spool.mkdir(exist_ok=True)
        for name in ('updates.tsv','block-updates.jsonl'):
            src=bridge/name;out=spool/f'{hour}.{name}'
            if src.exists() and not out.exists():os.rename(src,out)
        with db:db.execute('insert or replace into rotation values(1,?)',(hour,))
    for file in sorted(spool.glob('*.updates.tsv')):
        reader(db,file,scene,since)
        suffix=file.name.split('.',1)[0]
        if not suffix.isdigit() or int(suffix)>hour-keep_hours:continue
        stat=file.stat()
        cursor=db.execute('select offset from journal_offsets where inode=?',(stat.st_ino,)).fetchone()
        if cursor and cursor[0]==stat.st_size and stat.st_mtime<now-3600:
            file.unlink()
            with db:db.execute('delete from journal_offsets where inode=?',(stat.st_ino,))
    for file in spool.glob('*.block-updates.jsonl'):
        prefix=file.name.split('.',1)[0]
        if prefix.isdigit() and int(prefix)<=hour-keep_hours and file.stat().st_mtime<now-3600:file.unlink()
    reader(db,bridge/'updates.tsv',scene,since)
