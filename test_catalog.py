import base64
import gzip
import json
from pathlib import Path
import struct
from tempfile import TemporaryDirectory
import unittest

from archive_catalog import encode_materials, decode_materials
from catalog_files import publish_catalog
from lod import facade_bands


class BrowserCatalogTest(unittest.TestCase):
    def test_repeated_capture_uses_one_shape_and_preserves_appearance(self):
        quads=[[4,0,[[0,0,0]]*4,[[0,0]]*4,True,[1,1,1],[[1,0,0,.5]]*4]]
        row=dict(name='test:glass',kind='captured',variants={0:quads})
        blue=bytes([0,0,255,128])*4
        rows=[row,row,dict(kind='captured',geometryRef=1,packedColors=base64.b64encode(blue).decode())]
        with TemporaryDirectory() as temp:
            root=Path(temp)
            catalog=publish_catalog(root,dict(materials=rows,images=[]))
            page=gzip.decompress((root/catalog['pages'][0]).read_bytes())
            end=4+struct.unpack_from('<I',page)[0]
            items=json.loads(page[4:end])
            self.assertIn('variants',items[0])
            self.assertEqual([m['geometryRef'] for m in items[1:]],[0,0])
            self.assertEqual(items[0]['lightRange'],items[1]['lightRange'])
            offset,size=items[2]['lightRange']
            self.assertEqual(page[end+offset:end+offset+size],blue)

    def test_archive_restores_exact_lighting_and_legacy_catalogs(self):
        quad=[2,5,[[0,0,0]]*4,[[0,0]]*4,False,[1,1,1],[[.8726,.1,.3]]*4]
        materials=[dict(kind='captured',variants={'0':[quad,quad[:5]]},packedColors='AAEC'),
                   dict(kind='captured',variants={'0':[quad[:6],quad[:5]]},packedColors='')]
        old=json.dumps(materials)
        for payload in [old,gzip.compress(old.encode()),encode_materials(materials)]:
            self.assertEqual(decode_materials(payload),materials)

    def test_glass_facade_keeps_its_own_material_and_floor_band(self):
        faces=[(1,y,z,0,1,1,4 if y<6 else 9,11) for z in range(2) for y in range(2,8)]
        heights={(0,0):7,(2,0):1}
        data=facade_bands(faces,heights,4,2)
        bands=[r[3:] for r in struct.iter_unpack('<5BHH',data) if r[:3]==(0,0,0)]
        self.assertEqual(bands,[(2,5,4,11),(6,7,9,11)])
