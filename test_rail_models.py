import gzip
import json
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch
from zipfile import ZipFile

from rail_models import export


class TrackModelTest(unittest.TestCase):
    def test_pack_model_and_saved_grade(self):
        with TemporaryDirectory() as tmp:
            root = Path(tmp)
            with ZipFile(root/'pack.zip','w') as pack:
                pack.writestr('assets/example/track.json',json.dumps({'models':{'>0':'example:beam.obj'}}))
                pack.writestr('assets/example/beam.obj',
                              'mtllib beam.mtl\nv -.5 0 0\nv .5 0 0\nv 0 0 .25\n'
                              'vt 0 0\nvt 1 0\nvt .5 1\nusemtl metal\nf 1/1 2/2 3/3\n')
                pack.writestr('assets/example/beam.mtl','newmtl metal\nmap_Kd steel.png\n')
                pack.writestr('assets/example/steel.png',b'sprite')
            start = dict(placementPosition=dict(x=.5,y=0,z=0),yaw=0)
            info = dict(settings=dict(track='example:track.json',type=6,gauge=1.435,
                                      bedItem={'id':'minecraft:air'}),placement=start,
                        custom=dict(placementPosition=dict(x=.5,y=1,z=2),yaw=180))
            def tile(x,z,h):
                parent = x==0 and z==0
                return dict(x=x,y=80,z=z,instanceId='immersiverailroading:block_rail'+('' if parent else '_gag'),
                            instanceData=dict(parent=dict(X=-x,Y=0,Z=-z),height=h,**({'info':info} if parent else {})))
            tiles = [tile(0,0,0),tile(0,1,.5),tile(1,1,.5)]
            output = root/'capture.gz'
            with patch('rail_models.chunk',return_value={'TileEntities':tiles}):
                export(root,root,[0,0,16,16],output)
            with gzip.open(output,'rt') as f:
                data = json.load(f)
            shapes = [data['shapes'][data['appearances'][i][1]] for *_,i in data['placements']]
            self.assertEqual(shapes[2],[])
            self.assertEqual(shapes[0][0][2][1][1],shapes[1][0][2][0][1])
            self.assertEqual(shapes[0][0][3][:3],[[0,1],[1,1],[.5,0]])
            self.assertIn(shapes[0][0][1],data['sprites'])
