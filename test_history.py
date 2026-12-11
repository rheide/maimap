from contextlib import closing
from datetime import datetime,timedelta,timezone
import gzip
import json
import os
from pathlib import Path
import sqlite3
import tempfile
import unittest

from bridge_spool import consume
from history_store import captures,cleanup,hourly,retire,rollup_plan
from live_refresh import read_events
from snapshot import archive

class RetentionTests(unittest.TestCase):
    def test_hourly_anchor_dedup_daily_rollup_and_manual_pin(self):
        with tempfile.TemporaryDirectory() as temp:
            site=Path(temp)/'district';site.mkdir()
            name='lod-1-'+'e'*64+'.bin.gz';(site/name).write_bytes(b'terrain')
            catalog='catalog-'+'a'*64+'.json.gz';(site/catalog).write_bytes(b'catalog')
            data=dict(catalog=catalog,scenes=[dict(tiles=[dict(files={'1':name})])])
            (site/'index.html').write_text('<head></head><script id="data" type="application/json">'+json.dumps(data)+'</script>')
            t=datetime(2026,1,1,22,2,tzinfo=timezone.utc)
            first=hourly(site,t)
            self.assertIsNone(hourly(site,t+timedelta(minutes=52)))
            last=hourly(site,t+timedelta(hours=1))
            self.assertEqual(first.stat().st_ino,last.stat().st_ino)
            pin=archive(site,t+timedelta(minutes=10))
            next_day=hourly(site,t+timedelta(hours=2))
            now=t+timedelta(days=4)
            self.assertEqual(rollup_plan(captures(site),now,48),{first.name.split('.')[0]})
            report=cleanup(site,now,48,False)
            self.assertTrue(first.exists());self.assertEqual(len(report['expiredCaptures']),1)
            cleanup(site,now,48,True)
            self.assertFalse(first.exists())
            self.assertTrue(all(p.exists() for p in [next_day,last,pin,site/name,site/catalog]))
            self.assertEqual(json.loads(gzip.decompress(last.read_bytes()))['catalog'],catalog)

    def test_rotated_journals_survive_reader_restart_and_expire_after_ack(self):
        with tempfile.TemporaryDirectory() as tmp,closing(sqlite3.connect(':memory:')) as db:
            bridge=Path(tmp);scene=dict(x=0,z=0,size=512)
            db.executescript('create table cursor(inode,offset);create table dirty(x,z,first,latest,primary key(x,z));')
            now=1800000000
            raw=bridge/'updates.tsv';raw.write_text('100 0 1 2\n')
            detailed=bridge/'block-updates.jsonl';detailed.write_text('{}\n')
            for p in (raw,detailed):os.utime(p,(now-20,now-20))
            consume(db,bridge,scene,0,now,read_events)
            raw.write_text('101 0 1 2\n102 0 2 3\n')
            consume(db,bridge,scene,0,now+1,read_events)
            spool=bridge/'maimap-spool'
            delayed=next(spool.glob('*.updates.tsv'))
            with delayed.open('a') as f:f.write('103 0 1 2\n')
            os.utime(delayed,(now+1,now+1))
            consume(db,bridge,scene,0,now+3*3600,read_events)
            self.assertEqual(db.execute('select * from dirty order by x').fetchall(),[(1,2,100,103),(2,3,102,102)])
            self.assertFalse(delayed.exists())
            self.assertFalse(list(spool.glob('*.block-updates.jsonl')))

    def test_reclaim_only_retired_unreferenced_assets(self):
        with tempfile.TemporaryDirectory() as tmp:
            site=Path(tmp)/'site';site.mkdir()
            a,b,c=['lod-1-'+v*64+'.bin.gz' for v in 'abc']
            for name in (a,b,c):(site/name).write_bytes(b'x')
            def set_current(name):
                data=dict(catalogFiles=dict(pages=[],sprites=[]),scenes=[dict(tiles=[dict(files={'1':name})])])
                (site/'index.html').write_text('<head></head><script id="data" type="application/json">'+json.dumps(data)+'</script>')
            t=datetime(2026,1,5,tzinfo=timezone.utc)
            set_current(a);archive(site,t);set_current(c)
            with closing(sqlite3.connect(site.with_suffix('.sqlite'))) as db,db:
                db.executescript('create table catalog(id,images);insert into catalog values(1,"[]");create table blobs(hash);create table scenes(hash);create table lods(hash);')
                retire(db,(a,b,c),0)
            self.assertEqual(cleanup(site,t,48,True)['retiredObjects'],1)
            self.assertTrue((site/a).exists());self.assertTrue((site/c).exists());self.assertFalse((site/b).exists())
