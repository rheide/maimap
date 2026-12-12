import gzip
from pathlib import Path
import struct
import tempfile
import unittest

from history_store import references
from wide_lod import CELL, EMPTY, N, STEPS, publish_wide, representative


class WideTest(unittest.TestCase):
    def test_page_edges_incremental_updates_and_retention(self):
        with tempfile.TemporaryDirectory() as folder:
            site=Path(folder)
            materials=[dict(kind='cube',name='stone',faces=[0]*6)]
            def tile(x,h):
                name=f'{h}.gz'
                body=b'L'+bytes((128,16))+struct.pack('<BHH',h,1,0)*64
                (site/name).write_bytes(gzip.compress(body))
                return dict(x=x,z=0,width=128,depth=128,files={'16':name},palette=[0])
            # The shared cut at x=3 does not coincide with the page boundary.
            scene=dict(size=4096,tiles=[tile(-125,62),tile(3,80)])
            publish_wide(scene,site,materials)
            def page(x):
                name=next(p['files']['16'] for p in scene['wide']['16'] if p['x']==x)
                return gzip.decompress((site/name).read_bytes())
            left=page(-1024)
            self.assertEqual(CELL.unpack_from(left,(N-1)*CELL.size),(62,1,0))
            self.assertEqual(struct.unpack_from('<H',left,len(EMPTY))[0],81)
            self.assertEqual(struct.unpack_from('<H',page(0),len(EMPTY)+2*N)[0],63)
            self.assertEqual(set(scene['wide']),set(map(str,STEPS)))
            before=references(dict(scenes=[scene]))
            scene['tiles'][1]=tile(3,85)
            publish_wide(scene,site,materials,changed=scene['tiles'][1:])
            self.assertEqual(struct.unpack_from('<H',page(-1024),len(EMPTY))[0],86)
            self.assertNotEqual(before,references(dict(scenes=[scene])))
            incremental=scene['wide']
            publish_wide(scene,site,materials)
            self.assertEqual(scene['wide'],incremental)

    def test_dominant_cover_preserves_height_and_tint(self):
        self.assertEqual(representative([]),(0,0,0))
        self.assertEqual(representative([(20,1,7),(70,1,7),(71,2,0),(90,3,1)]),(70,1,7))
