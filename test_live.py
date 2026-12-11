from contextlib import closing
import gzip
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from live_refresh import Rebuilder,read_events,DATA


class LivePublicationTest(unittest.TestCase):
    def test_incomplete_journal_record_and_repeated_events(self):
        with tempfile.TemporaryDirectory() as tmp,closing(sqlite3.connect(':memory:')) as db:
            log=Path(tmp)/'updates.tsv'
            db.executescript('create table cursor(inode,offset);create table dirty(x,z,first,latest,primary key(x,z));')
            scene=dict(x=-16,z=-16,size=32)
            log.write_bytes(b'100 0 -1 0\n101 2 -1 0\n102 0 -1 0')
            read_events(db,log,scene,90)
            self.assertEqual(db.execute('select * from dirty').fetchall(),[(-1,0,100,100)])
            with log.open('ab') as f:f.write(b'\n103 0 4500 4500\n')
            read_events(db,log,scene,90)
            self.assertEqual(db.execute('select * from dirty').fetchall(),[(-1,0,100,102)])

    def test_reopens_committed_tile_revision_after_interrupted_publication(self):
        with tempfile.TemporaryDirectory() as tmp:
            root=Path(tmp);site=root/'district';site.mkdir()
            old=dict(x=0,z=0,ymax=34);updated={**old,'ymax':45}
            data=dict(scenes=[dict(tiles=[old])],catalogFiles={'pages':[]})
            (site/'index.html').write_text('<script id="data" type="application/json">'+json.dumps(data)+'</script>')
            revision='live-test.json.gz'
            patch=dict(tiles={'0,0':updated},catalogFiles={'pages':['new']})
            (site/revision).write_bytes(gzip.compress(json.dumps(patch).encode()))
            with closing(sqlite3.connect(site.with_suffix('.sqlite'))) as db,db:
                db.execute('create table live_publication(id,revision)')
                db.execute('insert into live_publication values(1,?)',(revision,))
            builder=Rebuilder(site,root,root,None)
            persisted=json.loads(DATA.search((site/'index.html').read_text())[2])
            self.assertEqual(persisted['scenes'][0]['tiles'],[updated])
            self.assertEqual(persisted['catalogFiles'],patch['catalogFiles'])
            self.assertEqual(builder.delta,patch['tiles'])
            self.assertEqual(json.loads((site/'live-revision.json').read_text())['revision'],revision)
