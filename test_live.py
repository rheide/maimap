from contextlib import closing
import gzip
import json
from pathlib import Path
import sqlite3
import tempfile
import unittest

from live_refresh import Rebuilder,read_events,DATA


class LivePublicationTest(unittest.TestCase):
    def test_empty_capture_survives_reopening_without_a_mesh_record(self):
        from types import SimpleNamespace
        with tempfile.TemporaryDirectory() as tmp:
            builder=Rebuilder.__new__(Rebuilder)
            builder.site=Path(tmp)/'map'
            builder.scene=dict(x=-3,z=7)
            packet=dict(sprites={},shapes={'shape':[]},appearances=[['fixture:part','shape','']],
                        placements=[[126,9,8,0]])
            builder.site.with_suffix('.live-capture.json.gz').write_bytes(gzip.compress(json.dumps(packet).encode()))
            catalog=SimpleNamespace(assets=[],rows=[],ids={})
            tiles=builder.load_position_captures(catalog)
            token=tiles[125,7][126,9,8]
            self.assertTrue(catalog.capture_rows[0]['emptyPass'])
            catalog.rows=list(catalog.capture_rows)
            self.assertEqual(builder.load_position_captures(catalog),tiles)
            self.assertEqual(catalog.ids[token],0)

    def test_live_model_supersedes_same_block_at_same_position(self):
        from types import SimpleNamespace
        with tempfile.TemporaryDirectory() as tmp:
            builder=Rebuilder.__new__(Rebuilder)
            builder.site=Path(tmp)/'map'
            builder.scene=dict(x=0,z=0)
            for source in ('capture','render'):
                packet=dict(sprites={},shapes={source:[]},appearances=[['fixture:panel',source,'']],
                            placements=[[3,65,5,0]])
                path=builder.site.with_suffix('.live-'+source+'.json.gz')
                path.write_bytes(gzip.compress(json.dumps(packet).encode()))
            catalog=SimpleNamespace(assets=[],rows=[],ids={})
            tiles=builder.load_position_captures(catalog)
            token=tiles[0,0][3,65,5]
            self.assertEqual(catalog.capture_rows[token-(1<<20)]['shapeKey'],'render')

    def test_directional_parts_include_neighbors_without_tile_entities(self):
        from live_capture import snapshot
        from unittest.mock import patch
        blocks=bytearray(4096)
        blocks[0]=1
        blocks[1]=2
        section=dict(Y=4,Blocks=blocks,Data=bytes(2048))
        registry={0:'fixture:air',1:'fixture:beam',2:'fixture:post'}
        with patch('live_capture.chunk',side_effect=lambda w,x,z,r: {'Sections':[section]} if x==z==0 else None):
            coords,body=snapshot(None,registry,(0,64,0,0,64,0),{1})
        self.assertEqual(coords,[(0,64,0)])
        self.assertIn(b'1 64 0 fixture:post 0',body)

    def test_render_queue_coalesces_saves_and_preserves_changes_during_capture(self):
        from render_queue import install,finish
        with tempfile.TemporaryDirectory() as tmp,closing(sqlite3.connect(':memory:')) as db:
            install(db)
            for stamp in (100,200):
                db.execute('insert into dirty values(1,-2,?,?)',(stamp,stamp))
                db.execute('delete from dirty')
            finish(db,Path(tmp)/'site',[(1,-2,1)],{},None)
            self.assertEqual(db.execute('select version from render_queue').fetchone(),(2,))
            finish(db,Path(tmp)/'site',[(1,-2,2)],{},None)
            db.execute('insert into dirty values(1,-2,0,0)')
            db.execute('delete from dirty')
            self.assertEqual(db.execute('select * from render_queue').fetchall(),[])

    def test_empty_client_chunk_cannot_replace_saved_model(self):
        from render_queue import check_blocks
        with tempfile.TemporaryDirectory() as tmp:
            path=Path(tmp)/'blocks.json'
            lines={(b'2',b'74',b'-1'):b'2 74 -1 fixture:panel 0'}
            record=dict(position=[2,74,-1],block='minecraft:air',quads=[])
            path.write_text(json.dumps([record]))
            with self.assertRaisesRegex(ValueError,'stale client'):
                check_blocks(path,lines)
            record['block']='fixture:panel'
            path.write_text(json.dumps([record]))
            check_blocks(path,lines)

    def test_snapshot_retries_unloaded_block_after_moving_fixture(self):
        from render_queue import render
        from unittest.mock import patch
        def capture(game,coords,path,snapshot):
            if not visit.called:raise ValueError('Snapshot block did not load at position')
            path.write_text(json.dumps([dict(position=coords[0],block='fixture:panel',quads=[])]))
        with tempfile.TemporaryDirectory() as tmp, patch('render_queue.visit') as visit, \
                patch('render_queue.snapshot',return_value=([(2,74,-1)],b'2 74 -1 fixture:panel 0\n')), \
                patch('render_queue.capture_positions',side_effect=capture) as capture_mock:
            game=Path(tmp)
            folder=game/'maimap-capture'
            folder.mkdir()
            changed,packet=render(game,None,{},set(),{(0,-1):((0,0,-16,15,255,-1),None)})
            visit.assert_called_once_with(game,2,-1)
            self.assertEqual(capture_mock.call_count,2)
            self.assertEqual(set(changed),{(0,-1)})
            self.assertEqual(packet['placements'],[[2,74,-1,0]])
            self.assertFalse((folder/'capture-snapshot.txt').exists())

    def test_capture_merges_disjoint_chunks_and_removes_displaced_models(self):
        from render_queue import combine,neighborhood
        old=dict(placements=[[-1,80,0,0],[1,80,0,0]],appearances=[['fixture:panel','s','']],
                 shapes={'s':[]},sprites={})
        out=combine(old,None,{(-1,0)})
        self.assertEqual(out['placements'],[[1,80,0,0]])
        bounds=dict(neighborhood(0,0,dict(x=-1,z=0,size=16)))
        self.assertEqual(bounds[(-1,0)],(-1,0,0,-1,255,15))
        self.assertEqual(bounds[(0,0)],(0,0,0,14,255,15))

    def test_import_clips_partial_tiles_at_each_live_corner(self):
        from merge_regions import subtract
        core=(-1,-1,3,3)
        for x in range(-4,5):
            for z in range(-4,5):
                parts=subtract(dict(x=x,z=z,width=3,depth=3),core)
                cells=[(i,j) for a,b,c,d in parts for i in range(a,c) for j in range(b,d)]
                expected=[(i,j) for i in range(x,x+3) for j in range(z,z+3)
                          if not (-1<=i<3 and -1<=j<3)]
                self.assertCountEqual(cells,expected)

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
