"""Build a portable, self-contained 3D map preview from a saved 1.12 overworld."""
import argparse
import base64
from collections import Counter
import json
import multiprocessing
from concurrent.futures import ProcessPoolExecutor
from database import Writer, dataset
from pathlib import Path
from time import perf_counter
import hashlib
from lod import overviews
from reference import surface_tiles
from anvil import level
from geometry import Area
from materials import Catalog
from storage import evaluate

HERE=Path(__file__).resolve().parent
SAMPLES=[('Spawn',-188,250),('Glassworks',1856,-12848),('Coast',0,0),('Highlands',340,-110),('Forest',640,-640)]


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--server',type=Path,required=True,help='Path to the Minecraft server installation')
    p.add_argument('--world',type=Path,help='World with level.dat and region/. Defaults to SERVER/world.')
    p.add_argument('--area',nargs=3,action='append',metavar=('NAME','CENTER_X','CENTER_Z'))
    p.add_argument('--size',type=int,default=96,choices=range(16,193),metavar='16..192')
    p.add_argument('--output',type=Path,default=HERE/'preview.html')
    p.add_argument('--workers',type=int,default=4,choices=range(1,33),metavar='1..32')
    p.add_argument('--database',type=Path,help='MaiMap SQLite file, defaults to OUTPUT.sqlite')
    p.add_argument('--client-jar',type=Path,help='Minecraft 1.12.2 client assets')
    p.add_argument('--native-only',action='store_true',help='Disable all Dynmap asset definitions and bundled textures')
    p.add_argument('--dynmap-db',type=Path,help='Optional read-only baseline for this server’s world/t map')
    p.add_argument('--compact',action='store_true',help='Reclaim unused SQLite pages after publication')
    p.add_argument('--verify-codecs',action='store_true',help='Expand every candidate and compare all faces and join masks')
    p.add_argument('--exterior-air',type=int,choices=range(0,17),default=0,metavar='0..16')
    args=p.parse_args()
    dbpath=args.database or args.output.with_suffix('.sqlite')
    world=args.world or args.server/'world'
    registry=level(world)['FML']['Registries']['minecraft:blocks']['ids']
    cat=Catalog(args.server,{r['V']:r['K'] for r in registry},args.client_jar,args.native_only)

    report=[]
    with ProcessPoolExecutor(args.workers,mp_context=multiprocessing.get_context('spawn')) as pool, Writer(dbpath,args.compact) as writer:
        for title,cx,cz in args.area or SAMPLES:
            x0,z0=int(cx)-args.size//2,int(cz)-args.size//2
            start=perf_counter()
            area=Area(world,x0,z0,args.size,cat,pool,air_reach=args.exterior_air)
            read_time=perf_counter()-start
            thresholds={}
            for cutoff in (12,6,1):
                start=perf_counter()
                faces,counts=area.extract(cutoff)
                thresholds[cutoff]=dict(records=len(faces),seconds=round(perf_counter()-start,3))
            if not faces: raise SystemExit(f'No daylight-visible surface in {title} at {cx}, {cz}')
            (encoding,payload),stats=evaluate(faces,args.size,args.verify_codecs)
            levels=overviews(faces,args.size,cat.rows,area.overview_coverage())
            elevations=[r[1] for r in faces if r[3]==2] or [r[1] for r in faces]
            writer.put(('scene',dict(name=title,x=x0,z=z0,size=args.size,
                height=sorted(elevations)[len(elevations)//2],ymin=min(r[1] for r in faces),ymax=1+max(r[1] for r in faces),
                ),payload,levels))
            report.append(dict(name=title,origin=[x0,z0],size=args.size,encoding=encoding,
                lod_bytes={k:len(v) for k,v in levels.items()},input_seconds=round(read_time,3),thresholds=thresholds,storage=stats,kinds=counts,
                sources=dict(Counter(cat.rows[r[6]]['source'] for r in faces)),
                unavailable_textures=dict(Counter(cat.rows[r[6]]['name'] for r in faces if max(cat.rows[r[6]]['faces'])<0))))
            if args.dynmap_db:report[-1]['dynmap_base_tiles']=surface_tiles(args.dynmap_db,faces,x0,z0)
            print(title,encoding,len(payload),flush=True)
        writer.put(('catalog',cat.rows,cat.assets))
    atlas=dataset(dbpath)
    def page(data):
        encoded=json.dumps(data,separators=(',',':')).replace('<','\\u003c')
        return (HERE/'viewer.html').read_text().replace('/*VIEWER*/',(HERE/'viewer.js').read_text()).replace('/*DATASET*/',encoded)
    args.output.write_text(page(atlas))
    site=args.output.parent/(args.output.stem+'-site')
    site.mkdir(exist_ok=True)
    for scene in atlas['scenes']:
        files={}
        for step,encoded in {1:scene.pop('geometry'),**scene.pop('levels')}.items():
            body=base64.b64decode(encoded)
            name=f'lod-{step}-{hashlib.sha256(body).hexdigest()}.bin.gz'
            if not (site/name).exists():(site/name).write_bytes(body)
            files[step]=name
        scene['files']=files
    # Publish the entry point after the immutable payloads.
    temp=site/'index.html.tmp'
    temp.write_text(page(atlas));temp.replace(site/'index.html')
    info=dict(geometry_bytes=sum(min(v['bytes'] for v in r['storage'].values()) for r in report),
        texture_png_bytes=sum(len(base64.b64decode(image)) for _,image in cat.assets),
        verified_codecs=args.verify_codecs,database_bytes=dbpath.stat().st_size,workers=args.workers,html_bytes=args.output.stat().st_size, scenes=report)
    args.output.with_suffix('.json').write_text(json.dumps(info,indent=2)+'\n')


if __name__=='__main__': main()
