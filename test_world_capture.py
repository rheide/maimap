"""Camera-dependent quads and openings in the surface LOD."""
from math import cos, radians, sin
from types import SimpleNamespace
import unittest

from capture_area import flowing_positions, mark_billboards, region_positions
from unittest.mock import patch
from lod import open_spans


class CaptureTest(unittest.TestCase):
    def test_region_includes_hidden_tile_entities_and_clips_edges(self):
        saved={'TileEntities':[dict(x=-1,y=5,z=2),dict(x=-2,y=5,z=2),dict(x=0,y=8,z=2)]}
        with patch('capture_area.chunk',return_value=saved):
            positions=region_positions(None,-1,2,2,1,[(1,8,0)])
        self.assertEqual(positions,[(-1,5,2),(0,8,2)])

    def test_falling_water_selects_adjacent_sources_across_export_boundary(self):
        # A falling block at x=15 lies just outside this export. Its neighbour
        # at x=16 still needs the shared corner heights from Minecraft.
        ids=bytearray(4096)
        levels=bytearray(2048)
        edge=256+15
        ids[edge]=8
        levels[edge//2]=9<<4
        section={'Y':0,'Blocks':ids,'Data':levels}
        states=[0]*65536
        sky=bytearray(65536)
        for index in [256,257,272,512]:
            states[index]=9<<4
        sky[256]=sky[257]=sky[512]=15
        def read_chunk(world,cx,cz):
            return {'Sections':[section]} if (cx,cz)==(0,0) else None
        def decoded(key):
            return 1,0,(states,sky,None,None)
        with patch('capture_area.level',return_value={}),patch('capture_area.chunk',side_effect=read_chunk),patch('capture_area.cached_chunk',side_effect=decoded):
            selected=flowing_positions(None,{'minecraft:water','minecraft:flowing_water'},(16,0,16,16))
        self.assertEqual(set(selected),{(16,1,0),(16,2,0)})

    def test_billboards_require_two_distinct_facing_planes(self):
        def capture(yaw):
            angle, pitch = radians(yaw), radians(30)
            right = (-cos(angle), 0, -sin(angle))
            up = (-sin(angle)*sin(pitch), cos(pitch), cos(angle)*sin(pitch))
            vertices = [[.5+x*right[i]+y*up[i] for i in range(3)]
                        for x,y in [(-1,-1),(-1,1),(1,1),(1,-1)]]
            return [{'position':[0,0,0], 'quads':[{'png':'particle.png','vertices':vertices}]}]
        first = capture(135)
        mark_billboards(first, capture(135))
        self.assertNotIn('billboard', first[0]['quads'][0])
        mark_billboards(first, capture(45))
        quad = first[0]['quads'][0]
        self.assertEqual(quad['layer'], 'TRANSLUCENT')
        for coordinate in quad['billboard'][0]:
            self.assertAlmostEqual(coordinate,.5)

    def test_open_spans_require_broad_lit_air_and_a_lower_surface(self):
        w=16
        area=SimpleNamespace(w=w,halo=0,states=bytearray(w*w*20),light=bytearray(w*w*20))
        faces=[]
        for x in range(12):
            area.states[2*w*w+x]=1
            area.light[3*w*w+x]=13
            faces.append((x,12,0,3,0,0,0,0))
        materials=[{'kind':'cube'}]
        self.assertEqual(open_spans(area,faces,materials),[[0,0,10]])
        self.assertEqual(open_spans(area,faces[:11],materials),[])
        area.light=bytearray(len(area.light))
        self.assertEqual(open_spans(area,faces,materials),[])
