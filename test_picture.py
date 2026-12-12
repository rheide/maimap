import runpy
import unittest
from pathlib import Path


align = runpy.run_path(str(Path(__file__).with_name('gen-surface-pic')))['dynmap_center']


class DynmapGridTest(unittest.TestCase):
    def test_mosaic_centre_in_base_map_pixels(self):
        # Expected base-map grid intersections from the TimeMachine tile ranges.
        for point, zoom, expected in [
            ((0, 0, 0), 0, (0, -128)),
            ((0, 0, 0), 2, (0, -384)),
            ((-64, 0, 64), 2, (-1024, -384)),
            ((0, 64, 0), 3, (0, 128)),
        ]:
            with self.subTest(point=point, zoom=zoom):
                x,y,z=align(point,45,30,zoom)
                u=11.31370849898476*x-11.313708498984761*z
                v=-5.6568542494923815*x+13.856406460551018*y-5.656854249492381*z
                self.assertAlmostEqual(u,expected[0])
                self.assertAlmostEqual(v,expected[1])


class LightingTest(unittest.TestCase):
    def test_overworld_sun(self):
        sun=runpy.run_path(str(Path(__file__).with_name('gen-surface-pic')))['overworld_sun']
        self.assertEqual(sun(6000)[1],90)
        self.assertEqual(sun(18000)[1],-90)
        self.assertEqual(sun(3000)[0],90)
        self.assertEqual(sun(9000)[0],270)
        self.assertAlmostEqual(sun(3000)[1],sun(9000)[1])
        self.assertEqual(sun(3000),sun(27000))
