"""Storage equality, boundary context and single-writer rollback regressions."""
from collections import Counter
from pathlib import Path
from tempfile import TemporaryDirectory
import json
import gzip
import struct
import unittest
from database import Writer,dataset
from array import array
from types import SimpleNamespace
from geometry import expose_partial_cells,Area,exterior_air,connections,ctm_mask,stair_parts
from storage import unpack_geometry,flat,rectangles,motifs,hybrid,evaluate,stream_encoding,REC


def expand(raw):
    return Counter(unpack_geometry(raw))


class GeometryTest(unittest.TestCase):
    def test_overview_partial_edges_exclude_padding_but_require_coverage(self):
        from lod import overviews
        mask=bytearray(130*130)
        faces=[]
        for z in range(77):
            for x in range(77):
                mask[(z+1)*130+x+1]=1
                faces.append((x,62,z,2,1,1,0,0))
        mask[131]=0
        for step,body in overviews(faces,128,[{'kind':'water'}],mask,
                                   (2,4,8,16),width=77,depth=77).items():
            grid=gzip.decompress(body)
            def cell(x,z):
                return struct.unpack_from('<BHH',grid,3+5*((z//step)*(128//step)+x//step))
            self.assertEqual(cell(76,76),(62,1,0))
            self.assertEqual(cell(0,0),(0,0,0))
            self.assertEqual(cell(96,76),(0,0,0))

    def test_bridge_patch_keeps_crossing_faces_and_separate_deck(self):
        from lod import publish_structures
        with TemporaryDirectory() as folder:
            site=Path(folder)
            bridge=[(2,40,6,2,48,1,1,0),(21,31,6,0,1,9,2,0),
                    (2,25,6,2,48,1,3,0),(70,40,70,2,1,1,4,0)]
            (site/'raw.gz').write_bytes(gzip.compress(flat(bridge)))
            tile=dict(files={'1':'raw.gz'},openSpans=[[16,0,14]])
            publish_structures(tile,site)
            rows=unpack_geometry(gzip.decompress((site/tile['files']['structure']).read_bytes()))
            self.assertEqual(Counter(rows),expand(flat(bridge[:-1])))
            tile['openSpans']=[]
            publish_structures(tile,site)
            self.assertNotIn('structure',tile['files'])

    def test_exported_tint_uses_saved_metadata_and_face_order(self):
        from materials import Catalog
        with TemporaryDirectory() as directory:
            root=Path(directory)
            colors=root/'block-tints.json'
            colors.write_text(json.dumps({'fixture:surface':{'4':[None,0x204060,None,None,0,0xffffff]}}))
            catalog=Catalog(root,{1:'fixture:surface'},tint_file=colors)
            row=catalog.rows[catalog.material(16+4)]
            self.assertEqual(row['faceTints'],[[1,1,1],[0,0,0],[32/255,64/255,96/255],None,None,None])
            self.assertNotIn('faceTints',catalog.rows[catalog.material(16)])

    def test_registered_model_variant_preserves_open_state(self):
        from native_assets import Assets
        from zipfile import ZipFile
        with TemporaryDirectory() as directory:
            pack=Path(directory)/'fixture.jar'
            with ZipFile(pack,'w') as jar:
                variants={'open=false,facing=north':{'model':'fixture:closed'},
                          'open=true,facing=north':{'model':'fixture:open'}}
                jar.writestr('assets/fixture/blockstates/panel.json',json.dumps({'variants':variants}))
                for name,height in [('closed',3),('open',16)]:
                    element={'from':[0,0,0],'to':[3,height,16],'faces':{'east':{'texture':'#all'}}}
                    model={'textures':{'all':'fixture:blocks/panel'},'elements':[element]}
                    jar.writestr('assets/fixture/models/block/'+name+'.json',json.dumps(model))
                jar.writestr('assets/fixture/textures/blocks/panel.png',b'')
            assets=Assets([pack])
            for meta,state,height in [(0,'false',3/16),(4,'true',1.)]:
                assets.state_models.setdefault('fixture:door',{})[str(meta)]='fixture:panel#facing=north,open='+state
                _,quads,approximate,_=assets.resolve('fixture:door',meta)
                self.assertFalse(approximate)
                self.assertEqual(max(y for _,_,points,_ in quads for x,y,z in points),height)

    def test_forge_property_tables_combine_model_and_rotation(self):
        from native_assets import Assets
        from zipfile import ZipFile
        with TemporaryDirectory() as directory:
            pack=Path(directory)/'fixture.jar'
            with ZipFile(pack,'w') as jar:
                doc={'forge_marker':1,'variants':{'heading':{'a':{'y':0},'b':{'y':90}},
                     'shape':{'thin':{'model':'fixture:panel'}}}}
                jar.writestr('assets/fixture/blockstates/fixture.json',json.dumps(doc))
                element={'from':[0,0,0],'to':[2,12,16],'faces':{'east':{'texture':'#all'}}}
                jar.writestr('assets/fixture/models/block/panel.json',json.dumps(
                    {'textures':{'all':'fixture:blocks/test'},'elements':[element]}))
                jar.writestr('assets/fixture/textures/blocks/test.png',b'')
            models=Assets([pack])
            models.state_models={'fixture:item':{'0':'fixture:fixture#heading=a,shape=thin',
                                                 '1':'fixture:fixture#heading=b,shape=thin'}}
            def span(meta):
                _,quads,approximate,_=models.resolve('fixture:item',meta)
                self.assertFalse(approximate)
                points=quads[0][2]
                return [max(v[i] for v in points)-min(v[i] for v in points) for i in (0,2)]
            self.assertEqual(span(0),[0,1])
            self.assertEqual(span(1),[1,0])

    def test_captured_geometry_can_share_shape_with_different_lighting(self):
        from capture_preview import assemble,pack_matching
        import base64
        with TemporaryDirectory() as directory:
            root=Path(directory)
            (root/'tile.png').write_bytes(b'sprite')
            q={'face':'up','sprite':'fixture:sprite','png':'tile.png','layer':'TRANSLUCENT','tint':0xffffff,
               'vertices':[[0,1,0,0,0],[0,1,1,0,1],[1,1,1,1,1],[1,1,0,1,0]]}
            samples=[{'block':'fixture:block','position':[x,80,-3],'quads':[dict(q,litColors=[[v,1,1,.5]]*4)]}
                     for x,v in [(0,.3),(1,.8),(2,.3)]]
            (root/'sample.json').write_text(json.dumps(samples))
            (root/'collection.json').write_text(json.dumps({'captures':['sample.json']}))
            pack_matching(root/'collection.json',root/'packed.gz')
            mats,images,rows,_,_=assemble(root/'packed.gz',return_rows=True)
            self.assertEqual(len(images),1)
            self.assertEqual(len(mats),2)
            self.assertIs(mats[0]['variants'][0],mats[1]['variants'][0])
            self.assertEqual([row[6] for row in rows],[0,1,0])
            self.assertEqual([base64.b64decode(mat['packedColors'])[3] for mat in mats],[128,128])

    def test_snapshot_resolves_old_texture_after_rebuild(self):
        from snapshot import archive
        from datetime import datetime,timezone
        import hashlib,re
        with TemporaryDirectory() as directory:
            root=Path(directory)
            def publish(texture):
                content=gzip.compress(json.dumps({'images':[['test',texture]]}).encode(),mtime=0)
                name='catalog-'+hashlib.sha256(content).hexdigest()+'.json.gz'
                (root/name).write_bytes(content)
                manifest={'catalog':name,'scenes':[{'tiles':[{'files':{'1':'terrain.bin'}}]}]}
                (root/'index.html').write_text('<head></head><script id="data" type="application/json">'+json.dumps(manifest)+'</script>')
                return name
            (root/'terrain.bin').write_bytes(b'geometry')
            first=publish('old pixels')
            frozen=archive(root,datetime(2026,1,1,tzinfo=timezone.utc))
            self.assertNotEqual(first,publish('new pixels'))
            archived=json.loads(re.search(r'type="application/json">(.*?)</script>',frozen.read_text())[1])
            self.assertEqual(json.loads(gzip.decompress((root/archived['catalog']).read_bytes()))['images'][0][1],'old pixels')

    def test_lake(self):
        lake=[(x,64,z,2,1,1,8,0) for z in range(100) for x in range(100)]
        self.assertEqual(rectangles(lake,100),[(0,64,0,2,100,100,8,0)])
        island=lake[:5000]+lake[5001:]
        self.assertEqual(expand(flat(rectangles(island,100))),Counter(island))

    def test_pattern_translation_and_join_identity(self):
        rows=[(x,55+x//3,0,6,1,1,7,3 if x<6 else 4) for x in range(9)]
        encoded,reused=motifs(rows,3)
        self.assertEqual(reused,1)
        self.assertEqual(expand(encoded),Counter(rows))

    def test_all_encodings(self):
        rows=[(x,64,z,2,1,1,10,0) for x in range(20) for z in range(20)]
        rows+= [(3,63,2,f,1,1,12,31) for f in range(7)]
        rows+= [(x,y,0,4,1,1,1,0) for x in range(5) for y in range(256)]
        for encoded in [hybrid(rows,20),flat(rectangles(rows,20)),motifs(rows,4)[0],gzip.decompress(evaluate(rows,20)[0][1])]:
            self.assertEqual(expand(encoded),Counter(rows))

    def test_field_ordered_rectangles_preserve_joins(self):
        rows = [(x, 64, z, 2, 1, 1, 310, (x + z) % 4)
                for x in range(30) for z in range(30)]
        rows += [(0,65,0,6,1,1,800,255)]
        body = flat(rectangles(rows,32))[1:]
        shuffled = b'S'+b''.join(body[i::REC.size] for i in range(REC.size))
        self.assertEqual(expand(shuffled),Counter(rows))
        winner,_ = stream_encoding(rows,32)
        self.assertEqual(expand(gzip.decompress(winner[1])),Counter(rows))

    def test_unlit_road_slab_exposes_neighboring_curb(self):
        # 3x3 planes: an unlit slab and adjacent full curb, both below skylit air.
        states=array('I',[0])*27
        states[13]=16;states[14]=32
        light=bytearray(27);light[22]=light[23]=1
        result=expose_partial_cells(states,light,3,lambda state:'slab' if state==16 else 'cube')
        self.assertTrue(result[13])
        self.assertFalse(result[14])
        self.assertFalse(result[4])

    def test_join_context(self):
        # X=15 and X=16 occupy adjacent positions in the assembled halo.
        near=[16,16,0,0,0,0]
        self.assertEqual(connections('fence',16,near,{1:'fence'},{1:'minecraft:fence'}),3)
        self.assertEqual(connections('wall',32,[32,32,16,0,0,0],{2:'wall',1:'cube'},{}),19)
        self.assertEqual(stair_parts(48,[50,0,0,0,0,0],{3:'stairs'}).bit_count(),1)
        grid=[0]*500; pos=200
        for d in (1,17,18):grid[pos+d]=8
        self.assertEqual(ctm_mask(grid,pos,8,1,17,60),2+8+128)
        grid[pos+18+60]=8
        self.assertEqual(ctm_mask(grid,pos,8,1,17,60),2+8)

    def test_exterior_air_preserves_shaded_opening(self):
        width=9
        cells=array('I',[1])*(width*width*4)
        seed=bytearray(len(cells))
        opening=width*width+4*width+2
        cells[opening:opening+4]=array('I',[0])*4
        seed[opening]=1
        sealed=opening+6
        cells[sealed]=0
        result=exterior_air(cells,seed,width,4,3)
        self.assertEqual(result[opening:opening+4],bytes([1])*4)
        self.assertFalse(result[sealed])

    def test_extraction_reads_neighbor_across_region_border(self):
        # Last column of region 0 joins a fence in the halo of region 1.
        class Pool:
            def map(self,func,batch):
                for _,cx,cz in batch:
                    states=array('I',[0])*65536
                    if cx in (31,32) and cz==0:
                        states[64*256+(15 if cx==31 else 0)]=16
                    yield cx,cz,(states,bytes([15])*65536,bytes(256),64)
        catalog=SimpleNamespace(registry={1:'minecraft:fence'},rows=[{}],
            kind=lambda s:'fence' if s else 'air',material=lambda s:0)
        area=Area(None,496,0,16,catalog,Pool())
        rows,_=area.extract(1)
        self.assertEqual(rows,[(15,64,0,6,1,1,0,1)])

    def test_writer_rollback_and_reuse(self):
        with TemporaryDirectory() as tmp:
            path=Path(tmp)/'atlas.sqlite'
            for _ in range(2):
                with Writer(path) as w:
                    w.put(('scene',{'name':'published'},b'abc'))
                    w.put(('catalog',[],[]))
            with self.assertRaises(ValueError):
                with Writer(path) as w:
                    w.put(('scene',{'name':'partial'},b'zzz'))
                    raise ValueError('failed producer')
            self.assertEqual(dataset(path)['scenes'],[{'name':'published','geometry':'YWJj'}])


if __name__=='__main__':unittest.main()
