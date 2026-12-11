"""Content-addressed browser catalog. Each material page owns its binary lighting."""
import base64
import gzip
import hashlib
import json
import struct
from pathlib import Path
from tempfile import NamedTemporaryFile
from atlas_sprite import sprite_reader


PAGE_SIZE = 512


def publish_catalog(site, atlas):
    def put(prefix, body):
        body = gzip.compress(body, compresslevel=6, mtime=0)
        name = f'{prefix}-{hashlib.sha256(body).hexdigest()}.bin.gz'
        path = site/name
        if not path.exists():
            with NamedTemporaryFile(dir=site,delete=False) as draft:
                draft.write(body)
            Path(draft.name).replace(path)
        return name

    pages = []
    rows = atlas['materials']
    shapes = {}
    canonical = {}

    for start in range(0,len(rows),PAGE_SIZE):
        colors = bytearray()
        offsets = {}
        materials = []
        for index,original in enumerate(rows[start:start+PAGE_SIZE],start):
            row = original.copy()
            encoded = row.pop('packedColors',None)
            raw=base64.b64decode(encoded,validate=True) if encoded else None
            if row.get('kind')=='captured' and 'variants' in row:
                faces=row['variants'].get('0',row['variants'].get(0,[]))
                if faces and all(len(q)==7 and len(q[6])==4 and
                                 all(len(color) in (3,4) and all(0<=v<=1 for v in color) for color in q[6])
                                 for q in faces):
                    raw=bytes(round(255*v) for q in faces for color in q[6]
                              for v in (*color,1)[:4])
                    row['variants']={0:[q[:6] for q in faces]}
                key=hashlib.sha256(json.dumps(row['variants'],separators=(',',':')).encode()).digest()
                if key in shapes:
                    row['geometryRef']=shapes[key]
                    del row['variants']
                else:shapes[key]=index
                canonical[index]=shapes[key]
            elif 'geometryRef' in row:
                row['geometryRef']=canonical.get(row['geometryRef'],row['geometryRef'])
            if raw:
                if raw not in offsets:
                    offsets[raw] = [len(colors),len(raw)]
                    colors.extend(raw)
                row['lightRange'] = offsets[raw]
            materials.append(row)
        header = json.dumps(materials,separators=(',',':')).encode()
        pages.append(put('models',struct.pack('<I',len(header))+header+colors))

    sprites = []
    read=sprite_reader()
    png_pages=[]
    for start in range(0,len(atlas['images']),64):
        originals=[base64.b64decode(encoded,validate=True) for _,encoded in atlas['images'][start:start+64]]
        batch=None
        if read:
            try:batch=b''.join(read(raw) for raw in originals)
            except ValueError:png_pages.append(len(sprites))
        if batch is None:batch=b''.join(struct.pack('<I',len(raw))+raw for raw in originals)
        sprites.append(put('sprites',batch))
    result=dict(pageSize=PAGE_SIZE,pages=pages,sprites=sprites,rgba=bool(read),imageCount=len(atlas['images']))
    if png_pages:result['pngPages']=png_pages
    return result
