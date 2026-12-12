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


class MapDirectoryTest(unittest.TestCase):
    def setUp(self):
        tmp=TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root=Path(tmp.name)
        self.world=self.root/'world'
        self.base=self.root/'map'

    def open(self,**options):
        from host import map_directory
        site,lock=map_directory(dict(dataDir=str(self.base),**options),self.world)
        self.addCleanup(lock.close)
        return site,lock

    def publish(self,site):
        site.mkdir(exist_ok=True)
        for path in (site/'index.html',site.with_suffix('.sqlite'),site.with_suffix('.json')):
            path.touch()

    def test_initialize_then_reopen_with_changed_defaults(self):
        site,lock=self.open()
        self.assertEqual(site,self.base/'overworld')
        self.publish(site)
        lock.close()
        self.assertEqual(self.open(size='1024',centerX='123')[0],site)

    def test_open_export_in_place(self):
        self.publish(self.base)
        self.assertEqual(self.open()[0],self.base)
        self.assertFalse((self.base/'overworld').exists())

    def test_guard_against_partial_maps_and_wrong_world(self):
        self.base.mkdir()
        (self.base/'index.html').touch()
        with self.assertRaisesRegex(ValueError,'Missing map file'):self.open()
        self.base=self.root/'other'
        self.open()[1].close()
        self.world=self.root/'another-save'
        with self.assertRaisesRegex(ValueError,'Different world'):self.open()

    def test_do_not_initialize_in_save(self):
        self.base=self.world/'region'
        with self.assertRaisesRegex(ValueError,'outside the save'):self.open()
        self.assertFalse(self.base.exists())
