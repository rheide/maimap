"""Read the existing Dynmap surface tile payloads touched by a sample."""
from contextlib import closing
import math
import sqlite3


def surface_tiles(path,faces,x0,z0):
    # Installed iso_SE_30_hires, 128px tiles, 16px/block. Coefficients verified
    # by transforming the three unit vectors with Dynmap's own Matrix3D.
    a=math.sqrt(128)
    b=a/2
    c=8*math.sqrt(3)
    keys=set()
    for x,y,z in {(r[0]+x0,r[1],r[2]+z0) for r in faces}:
        u=a*(x-z)
        v=c*y-b*(x+z)
        keys.update((i,j) for i in range(math.floor((u-a)/128),math.floor((u+a)/128)+1)
                    for j in range(math.floor((v-2*b)/128),math.floor((v+c)/128)+1))
    with closing(sqlite3.connect(path.resolve().as_uri()+'?mode=ro',uri=True,timeout=.5)) as db:
        db.execute('BEGIN')
        mid=db.execute("SELECT ID FROM Maps WHERE WorldID='world' AND MapID='t' AND Variant='STANDARD'").fetchone()[0]
        sizes=[row[0] for x,y in keys for row in db.execute('SELECT COALESCE(ImageLen,length(Image)) FROM Tiles WHERE MapID=? AND x=? AND y=? AND zoom=0',(mid,x,y))]
    return dict(projected=len(keys),present=len(sizes),payload_bytes=sum(sizes))
