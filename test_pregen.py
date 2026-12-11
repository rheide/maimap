"""The overlay writes generated chunks only to empty slots in a private region."""
from pathlib import Path
import base64
import runpy
from district import prediction_coverage
import tempfile
import unittest

fill_region=runpy.run_path(str(Path(__file__).with_name('pregen-map-tiles')))['fill_region']


class PredictionTest(unittest.TestCase):
    def test_preserves_saved_sectors_and_uses_negative_chunk_coordinates(self):
        with tempfile.TemporaryDirectory() as tmp:
            copied=Path(tmp)/'copy';fresh=Path(tmp)/'generated'
            original=bytearray(3*4096);original[:4]=bytes([0,0,2,1]);original[8192:]=b's'*4096
            copied.write_bytes(original)
            gen=bytearray(3*4096);gen[4092:4096]=bytes([0,0,2,1])
            gen[8188:8192]=b'time';gen[8192:]=b'g'*4096;fresh.write_bytes(gen)
            fill_region(copied,fresh,[(-1,-1)])
            result=copied.read_bytes()
            self.assertEqual(result[:4],original[:4])
            self.assertEqual(result[4092:4096],bytes([0,0,3,1]))
            self.assertEqual(result[8188:8192],b'time')
            self.assertEqual(result[8192:],b's'*4096+b'g'*4096)
            with self.assertRaisesRegex(ValueError,'overwrite saved'):
                fill_region(copied,fresh,[(-1,-1)])

    def test_extended_chunk_keeps_trailing_sector(self):
        with tempfile.TemporaryDirectory() as tmp:
            copied=Path(tmp)/'copy';fresh=Path(tmp)/'generated'
            count=256
            header=bytearray(8192);header[:4]=bytes([0,0,2,255])
            body=bytearray(count*4096);body[:4]=(len(body)-4).to_bytes(4,'big');body[-4:]=b'last'
            fresh.write_bytes(header+body)
            fill_region(copied,fresh,[(0,0)])
            self.assertEqual(copied.read_bytes(),header+body)


    def test_prediction_columns_clip_at_negative_district_edges(self):
        bits=bytearray(128);bits[-1]=128
        # The [-4,12) square intersects the last chunk of region -1,-1 at four columns per axis.
        self.assertEqual(prediction_coverage({'-1,-1':base64.b64encode(bits)},-4,-4,16),(1,16))
