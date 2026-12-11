"""Lossless material catalog encoding for SQLite. Browser atlases are derived separately."""
import base64
import gzip
import json
import struct


def encode_materials(materials):
    shapes, indexes, rows = [], {}, []
    lighting, positions = bytearray(), {}
    def intern(variants):
        key=json.dumps(variants,separators=(',',':'))
        if key not in indexes:
            indexes[key]=len(shapes)
            shapes.append(variants)
        return indexes[key]
    for material in materials:
        row=material.copy()
        if row.get('kind')=='captured' and 'variants' in row:
            variants=row.pop('variants')
            shape={}
            extras={}
            for key,faces in variants.items():
                shape[key]=[face[:6] for face in faces]
                if any(len(face)>6 for face in faces):extras[key]=[face[6:] for face in faces]
            row['archivedShape']=intern(shape)
            if extras:row['quadExtras']=extras
        if row.get('packedColors'):
            encoded=row.pop('packedColors')
            if encoded not in positions:
                body=base64.b64decode(encoded,validate=True)
                positions[encoded]=(len(lighting),len(body))
                lighting.extend(body)
            row['archivedLight']=positions[encoded]
        rows.append(row)
    header=json.dumps([rows,shapes],separators=(',',':')).encode()
    return gzip.compress(b'MC01'+struct.pack('<I',len(header))+header+lighting,compresslevel=6,mtime=0)


def decode_materials(body):
    if isinstance(body,str):return json.loads(body)
    raw=gzip.decompress(body)
    if not raw.startswith(b'MC01'):return json.loads(raw)
    end=8+struct.unpack_from('<I',raw,4)[0]
    rows,shapes=json.loads(raw[8:end])
    for row in rows:
        if 'archivedShape' in row:
            shape=shapes[row.pop('archivedShape')]
            extras=row.pop('quadExtras',{})
            row['variants']={key:[face+tail for face,tail in zip(faces,extras[key])] if key in extras else faces
                             for key,faces in shape.items()}
        if 'archivedLight' in row:
            pos,size=row.pop('archivedLight')
            row['packedColors']=base64.b64encode(raw[end+pos:end+pos+size]).decode()
    return rows
