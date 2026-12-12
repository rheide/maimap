from pathlib import Path
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import patch

from district import LocalReads, existing_tasks, saved_chunks


class SavedMapTest(unittest.TestCase):
    def test_skip_empty_tile_even_with_saved_neighbor(self):
        with TemporaryDirectory() as folder:
            world=Path(folder)
            (world/'region').mkdir()
            header=bytearray(4096)
            header[-4:]=bytes([0,0,2,1])
            (world/'region/r.-1.-1.mca').write_bytes(header)
            self.assertEqual(saved_chunks(world,0,0,16,16),{(-1,-1)})
            tasks=[(world,x,z,16,16,False) for x,z in [(0,0),(-16,-16),(512,512)]]
            self.assertEqual(list(existing_tasks(tasks)),[(*tasks[1],{(-1,-1)})])

    def test_skip_missing_slots_before_decode(self):
        with patch('district.cached_chunk',side_effect=lambda t:t) as decoder:
            reads=LocalReads({(0,2)})
            tasks=[(None,0,1),(None,0,2,True),(None,1,2)]
            self.assertEqual(list(reads.map(None,tasks)),[tasks[1]])
            decoder.assert_called_once_with(tasks[1])

    def test_ignore_incomplete_header_and_reserved_sectors(self):
        with TemporaryDirectory() as folder:
            world=Path(folder)
            (world/'region').mkdir()
            (world/'region/r.0.0.mca').write_bytes(bytes([0,0,1,1,0,0,2,0,0,0,4]))
            self.assertFalse(saved_chunks(world,0,0,48,16))
