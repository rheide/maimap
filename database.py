"""Bounded single-writer queue and atomic publication of a complete atlas."""
import base64
from contextlib import closing
import hashlib
from archive_catalog import encode_materials, decode_materials
import json
from queue import Queue, Full
import sqlite3
from threading import Thread


class Writer:
    def __init__(self, path, compact=False):
        self.compact=compact
        self.path=path
        self.queue=Queue(4)
        self.error=None
        self.thread=Thread(target=self.run,name='surface-map-db')

    def __enter__(self):
        self.thread.start()
        return self

    def put(self, item):
        while self.thread.is_alive():
            try:
                self.queue.put(item,timeout=.2)
                return
            except Full: pass
        raise RuntimeError('Map database writer exited') from self.error

    def __exit__(self, typ, value, tb):
        try:
            if self.thread.is_alive(): self.put(('abort' if typ else 'commit',))
        finally: self.thread.join()
        if self.error: raise RuntimeError('Map database write failed') from self.error

    def run(self):
        try:
            with closing(sqlite3.connect(self.path,timeout=10)) as db:
                db.execute('PRAGMA foreign_keys=ON')
                # Only our own schema may be rebuilt.
                appid=db.execute('PRAGMA application_id').fetchone()[0]
                occupied=db.execute('SELECT count(*) FROM sqlite_master').fetchone()[0]
                if occupied and appid!=0x53415431: raise ValueError('Not a Surface Atlas database')
                db.execute('BEGIN IMMEDIATE')
                db.execute('PRAGMA application_id=1396790321')
                db.execute('CREATE TABLE IF NOT EXISTS blobs(hash BLOB PRIMARY KEY, body BLOB NOT NULL) WITHOUT ROWID')
                db.execute('CREATE TABLE IF NOT EXISTS scenes(id INTEGER PRIMARY KEY, meta TEXT NOT NULL, hash BLOB REFERENCES blobs)')
                db.execute('CREATE TABLE IF NOT EXISTS catalog(id INTEGER PRIMARY KEY, materials TEXT, images TEXT)')
                db.execute('CREATE TABLE IF NOT EXISTS lods(scene INTEGER REFERENCES scenes, step INTEGER, hash BLOB REFERENCES blobs, PRIMARY KEY(scene,step))')
                db.execute('DROP TABLE IF EXISTS live_publication')
                db.execute('DELETE FROM lods')
                db.execute('DELETE FROM scenes')
                while True:
                    item=self.queue.get()
                    if item[0]=='abort': return
                    if item[0]=='commit': break
                    if item[0]=='scene':
                        _,meta,blob,*levels=item
                        key=hashlib.sha256(blob).digest()
                        db.execute('INSERT OR IGNORE INTO blobs VALUES(?,?)',(key,blob))
                        scene=db.execute('INSERT INTO scenes(meta,hash) VALUES(?,?)',(json.dumps(meta),key)).lastrowid
                        for step,body in (levels[0] if levels else {}).items():
                            key=hashlib.sha256(body).digest()
                            db.execute('INSERT OR IGNORE INTO blobs VALUES(?,?)',(key,body))
                            db.execute('INSERT INTO lods VALUES(?,?,?)',(scene,step,key))
                    elif item[0]=='catalog':
                        _,materials,images=item
                        refs=[]
                        for name,encoded in images:
                            body=base64.b64decode(encoded)
                            key=hashlib.sha256(body).digest()
                            db.execute('INSERT OR IGNORE INTO blobs VALUES(?,?)',(key,body))
                            refs.append([name,key.hex()])
                        db.execute('INSERT OR REPLACE INTO catalog VALUES(1,?,?)',(encode_materials(materials),json.dumps(refs)))
                db.execute('CREATE TEMP TABLE keep(hash BLOB PRIMARY KEY)')
                db.executemany('INSERT OR IGNORE INTO keep VALUES(?)',[(bytes.fromhex(h),) for _,h in refs])
                db.execute('DELETE FROM blobs WHERE hash NOT IN (SELECT hash FROM scenes UNION SELECT hash FROM lods UNION SELECT hash FROM keep)')
                db.commit()
                if self.compact:db.execute('VACUUM')
        except Exception as exc: self.error=exc


def dataset(path):
    with closing(sqlite3.connect(path.resolve().as_uri()+'?mode=ro',uri=True)) as db:
        db.execute('BEGIN')
        materials,refs=db.execute('SELECT materials,images FROM catalog WHERE id=1').fetchone()
        images=[]
        for name,key in json.loads(refs):
            body=db.execute('SELECT body FROM blobs WHERE hash=?',(bytes.fromhex(key),)).fetchone()[0]
            images.append([name,base64.b64encode(body).decode()])
        scenes=[]
        for ident,m,body in db.execute('SELECT id,meta,body FROM scenes JOIN blobs USING(hash) ORDER BY id'):
            scene=dict(json.loads(m),geometry=base64.b64encode(body).decode())
            levels={s:base64.b64encode(b).decode() for s,b in db.execute(
                'SELECT step,body FROM lods JOIN blobs USING(hash) WHERE scene=?',(ident,))}
            if levels:scene['levels']=levels
            scenes.append(scene)
        return dict(materials=decode_materials(materials),images=images,scenes=scenes)
