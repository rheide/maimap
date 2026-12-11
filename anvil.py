"""Read legacy Forge Anvil chunks without loading them into Minecraft."""
import gzip
import re
import struct
import zlib
from array import array
from pathlib import Path
from functools import lru_cache
import sys


class NBT:
    def __init__(self, raw):
        self.raw = raw
        self.pos = 0

    def take(self, size):
        start = self.pos
        self.pos += size
        if size < 0 or self.pos > len(self.raw):
            raise ValueError("Invalid NBT length")
        return self.raw[start:self.pos]

    def num(self, fmt):
        return struct.unpack(fmt, self.take(struct.calcsize(fmt)))[0]

    def string(self):
        return self.take(self.num(">H")).decode("utf-8", "replace")

    def value(self, tag):
        if 1 <= tag <= 6:
            return self.num((">b", ">h", ">i", ">q", ">f", ">d")[tag-1])
        if tag == 8:
            return self.string()
        if tag == 10:
            result = {}
            while child := self.num("B"):
                name = self.string()
                result[name] = self.value(child)
            return result
        if tag == 9:
            child = self.num("B")
            return [self.value(child) for _ in range(self.num(">i"))]
        if tag in (7, 11, 12):
            return self.take(self.num(">i") * {7:1, 11:4, 12:8}[tag])
        raise ValueError(f"Unknown NBT tag {tag}")

    def root(self):
        tag = self.num("B")
        self.string()
        return self.value(tag)


def chunk(world, x, z, reader=NBT):
    path = Path(world) / 'region' / f'r.{x//32}.{z//32}.mca'
    if not path.exists():
        return None
    with path.open('rb') as region:
        region.seek(4*((x%32)+(z%32)*32))
        sector = int.from_bytes(region.read(3), 'big')
        if not sector:
            return None
        region.seek(sector*4096)
        size, codec = struct.unpack('>IB', region.read(5))
        raw = region.read(size-1)
    data = reader({1:gzip.decompress, 2:zlib.decompress, 3:bytes}[codec](raw)).root()['Level']
    if (data['xPos'], data['zPos']) != (x,z):
        raise ValueError(f"Unexpected chunk at {x},{z}")
    return data


def level(world):
    return NBT(gzip.decompress((Path(world)/'level.dat').read_bytes())).root()


def nibble(data, index):
    return (data[index//2] >> (4*(index%2))) & 15


LOW = bytes(v & 15 for v in range(256))
HIGH = bytes(v >> 4 for v in range(256))
SHIFT = bytes((v << 4) & 255 for v in range(256))
ZERO_NIBBLES = bytes(2048)


def expand_nibbles(packed):
    result = bytearray(len(packed)*2)
    result[::2] = packed.translate(LOW)
    result[1::2] = packed.translate(HIGH)
    return result


def byte_or(left, right):
    return (int.from_bytes(left,'little') | int.from_bytes(right,'little')).to_bytes(len(left),'little')


def decode_chunk(task):
    world,cx,cz=task[:3]
    with_block_light=len(task)>3 and task[3]
    data=chunk(world,cx,cz)
    if data is None:
        return cx,cz,None
    states=array('I',[0])*65536
    sky=bytearray(65536)
    for i,h in enumerate(struct.unpack('>256i',data['HeightMap'])):
        start=max(0,min(256,h))
        sky[start*256+i::256]=bytes([15])*(256-start)
    high=0
    state_bytes=memoryview(states).cast('B')
    for sec in data['Sections']:
        base=sec['Y']*4096
        ids=sec['Blocks']
        meta=expand_nibbles(sec['Data'])
        add=expand_nibbles(sec.get('Add',ZERO_NIBBLES))
        add2=expand_nibbles(sec.get('Add2',ZERO_NIBBLES))
        # Minecraft ignores metadata on air. Only these positions need scalar work.
        id_present=byte_or(byte_or(ids,add),add2)
        for i in (match.start() for match in NONZERO.finditer(meta)):
            if not id_present[i]: meta[i]=0
        state_bytes[4*base:4*(base+4096):4]=byte_or(ids.translate(SHIFT),meta)
        state_bytes[4*base+1:4*(base+4096):4]=byte_or(ids.translate(HIGH),add.translate(SHIFT))
        state_bytes[4*base+2:4*(base+4096):4]=add2
        sky[base:base+4096]=expand_nibbles(sec.get('SkyLight',ZERO_NIBBLES))
        if with_block_light:
            block_light=expand_nibbles(sec.get('BlockLight',ZERO_NIBBLES))
            sky[base:base+4096]=byte_or(sky[base:base+4096],block_light.translate(SHIFT))
        high=max(high,sec['Y']*16+15)
    if sys.byteorder=='big':states.byteswap()
    return cx,cz,(states,sky,data['Biomes'],high)


NONZERO = re.compile(rb'[^\x00]')
cached_chunk = lru_cache(maxsize=48)(decode_chunk)
