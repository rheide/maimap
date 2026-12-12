"""Build a tiled 3D district with parallel extraction and a single SQLite writer."""
import argparse
import base64
from concurrent.futures import ProcessPoolExecutor
import hashlib
import gzip
from itertools import islice
import json
import multiprocessing
from pathlib import Path
from time import perf_counter, time

from anvil import cached_chunk, level
from catalog_files import publish_catalog
from wide_lod import publish_wide
from database import Writer, dataset
from geometry import Area
from lod import overviews, layered_columns, open_spans
from materials import Catalog
from storage import stream_encoding, unpack_geometry

HERE = Path(__file__).resolve().parent
TILE_SIZE = 128


def saved_chunks(world,x,z,width,depth,halo=11):
    """Read only the Anvil location tables, including neighboring faces."""
    left,right=(x-halo)//16,(x+width+halo-1)//16
    top,bottom=(z-halo)//16,(z+depth+halo-1)//16
    found=set()
    for rz in range(top//32,bottom//32+1):
        for rx in range(left//32,right//32+1):
            try:
                with (world/'region'/f'r.{rx}.{rz}.mca').open('rb') as region:
                    header=region.read(4096)
            except FileNotFoundError:
                continue
            for cz in range(max(top,rz*32),min(bottom+1,rz*32+32)):
                for cx in range(max(left,rx*32),min(right+1,rx*32+32)):
                    i=4*(cz%32*32+cx%32)
                    if i+4<=len(header) and header[i+3] and int.from_bytes(header[i:i+3],'big')>=2:
                        found.add((cx,cz))
    return found


def existing_tasks(tasks):
    for task in tasks:
        world,x,z,width,depth,_=task
        saved=saved_chunks(world,x,z,width,depth)
        if any(x//16<=a<=(x+width-1)//16 and z//16<=b<=(z+depth-1)//16 for a,b in saved):
            yield (*task,saved)


class LocalReads:
    def __init__(self,saved=None):
        self.saved=saved

    def map(self, _, tasks):
        return (cached_chunk(t) for t in tasks if self.saved is None or t[1:3] in self.saved)


def init_worker(server, registry, capture, world, tints):
    global worker_catalog
    worker_catalog = Catalog(server, registry,capture=capture,world=world,tint_file=tints)


def compile_tile(task):
    world, x, z, width, depth, verify = task[:6]
    # Each tile owns a compact palette. Global asset IDs are assigned by the coordinator.
    worker_catalog.ids.clear()
    worker_catalog.rows.clear()
    worker_catalog.shape_ids.clear()
    start = perf_counter()
    area = Area(world, x, z, TILE_SIZE, worker_catalog, LocalReads(*task[6:]), width=width, depth=depth, air_reach=10)
    scan_seconds = perf_counter() - start
    faces, _ = area.extract(1)
    if not faces:
        return None
    coverage=area.overview_coverage()
    geometry_seconds = perf_counter() - start - scan_seconds
    (codec, body), sizes = stream_encoding(faces, TILE_SIZE)
    if verify:
        from collections import Counter
        import gzip
        if Counter(unpack_geometry(gzip.decompress(body))) != Counter(faces):
            raise ValueError(f'Geometry round trip failed at {x}, {z}')
    rails=[[x,y,z,m] for x,y,z,f,_,__,m,_ in faces if worker_catalog.rows[m]['kind']=='rail']
    landscape=[r for r in faces if worker_catalog.rows[r[6]]['kind']!='rail'] if rails else faces
    spans=open_spans(area,landscape,worker_catalog.rows)
    extras={}
    if rails:extras['rails']=rails
    if spans:extras['openSpans']=spans
    levels = overviews(landscape, TILE_SIZE, worker_catalog.rows, coverage, steps=(2,4,8,16),facades=True,width=width,depth=depth)
    return {
        'x':x,'z':z,'width':width,'depth':depth,**extras,
        'ymin':min(r[1] for r in faces),'ymax':1+max(r[1] for r in faces),
        'columns':sum(coverage),
    }, body, levels, list(worker_catalog.ids), dict(codec=codec,bytes=len(body),candidates=sizes,
                                                   scan=scan_seconds,extract=geometry_seconds)


def prediction_coverage(index,x0,z0,size):
    """Count just the in-bounds columns of each predicted chunk at the district edges."""
    chunks=columns=0
    for key,value in index.items():
        rx,rz=map(int,key.split(','))
        bits=base64.b64decode(value,validate=True)
        if len(bits)!=128:raise ValueError('Invalid predicted chunk bitmap')
        for i in range(1024):
            if not bits[i//8] & (1<<(i%8)):continue
            x=(rx*32+i%32)*16;z=(rz*32+i//32)*16
            width=max(0,min(x+16,x0+size)-max(x,x0))
            depth=max(0,min(z+16,z0+size)-max(z,z0))
            columns+=width*depth
            chunks+=bool(width and depth)
    return chunks,columns


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--server',type=Path,required=True,help='Path to the Minecraft server installation')
    parser.add_argument('--world',type=Path,help='Save root containing level.dat')
    parser.add_argument('--dimension',type=int,default=0)
    parser.add_argument('--dimension-dir',type=Path,help='Dimension folder containing region/ if the pack overrides DIM<id>')
    parser.add_argument('--center',nargs=2,type=int,default=(1856,-12848))
    parser.add_argument('--size',type=int,default=1000,choices=range(16,5001),metavar='16..5000')
    parser.add_argument('--workers',type=int,default=8,choices=range(1,33),metavar='1..32')
    parser.add_argument('--site',type=Path,default=HERE/'glassworks-site')
    parser.add_argument('--tints',type=Path,help='Block colors from the matching Minecraft render worker')
    parser.add_argument('--capture',type=Path,help='Use matching Minecraft client-rendered models at captured positions')
    parser.add_argument('--prediction-index',type=Path,help='Region bitsets identifying seed-predicted chunks in the export')
    parser.add_argument('--saved-only',action='store_true')
    parser.add_argument('--verify',action='store_true')
    args = parser.parse_args()
    if args.saved_only and args.prediction_index:parser.error('Saved-only maps cannot use predictions')
    export_started=int(time()*1000)
    started = perf_counter()
    world = args.world or args.server/'world'
    registry = {r['V']:r['K'] for r in level(world)['FML']['Registries']['minecraft:blocks']['ids']}
    world=args.dimension_dir or (world/f'DIM{args.dimension}' if args.dimension else world)
    if not (world/'region').is_dir():parser.error('No saved region directory in '+str(world))
    catalog = Catalog(args.server,registry,capture=args.capture,world=world,tint_file=args.tints)
    cx,cz = args.center
    x0,z0 = cx-args.size//2,cz-args.size//2
    predictions=None
    if args.prediction_index:
        predictions=json.loads(args.prediction_index.read_text())
        predicted_chunks,predicted_columns=prediction_coverage(predictions,x0,z0,args.size)
    tasks = ((world,x0+i,z0+j,min(TILE_SIZE,args.size-i),min(TILE_SIZE,args.size-j),args.verify)
             for j in range(0,args.size,TILE_SIZE) for i in range(0,args.size,TILE_SIZE))
    if args.saved_only:tasks=existing_tasks(tasks)
    db = args.site.with_suffix('.sqlite')
    stats = []
    with ProcessPoolExecutor(args.workers,mp_context=multiprocessing.get_context('spawn'),
                             initializer=init_worker,initargs=(args.server,registry,args.capture,world,args.tints)) as pool, Writer(db,True) as writer:
        while batch := list(islice(tasks,args.workers*2)):
            for result in pool.map(compile_tile,batch):
                if result is None:
                    continue
                tile,body,levels,states,metrics = result
                tile['palette'] = [catalog.material(s) for s in states]
                writer.put(('scene',tile,body,levels))
                stats.append(metrics)
            print(f'{len(stats)} terrain groups built in {perf_counter()-started:.1f}s',flush=True)
        writer.put(('catalog',catalog.rows,catalog.assets))
    atlas = dataset(db)
    tiles = atlas.pop('scenes')
    if not tiles:
        raise SystemExit('No visible terrain in requested bounds')
    args.site.mkdir(parents=True,exist_ok=True)
    lod_sizes = {}
    for tile in tiles:
        files = {}
        for step,encoded in {1:tile.pop('geometry'),**tile.pop('levels')}.items():
            body = base64.b64decode(encoded)
            name = f'lod-{step}-{hashlib.sha256(body).hexdigest()}.bin.gz'
            path = args.site/name
            if not path.exists():
                path.write_bytes(body)
            files[step] = name
            lod_sizes[step] = lod_sizes.get(step,0)+len(body)
        tile['files'] = files
    layered_columns(tiles,args.site,atlas["materials"])
    center = next((t for t in tiles if t['x']<=cx<t['x']+t['width'] and t['z']<=cz<t['z']+t['depth']),tiles[0])
    scene = dict(name='Glassworks district' if not args.dimension else f'Dimension {args.dimension}',dimension=args.dimension,x=x0,z=z0,size=args.size,tiles=tiles,
                 ymin=min(t['ymin'] for t in tiles),ymax=max(t['ymax'] for t in tiles),
                 height=(center['ymin']+center['ymax'])/2,focusSpan=max(190,center['ymax']-center['ymin']+45))
    publish_wide(scene,args.site,atlas["materials"])
    catalog_files=publish_catalog(args.site,atlas)
    catalog_bytes=sum((args.site/name).stat().st_size for name in set(catalog_files['pages']+catalog_files['sprites']))
    if predictions is not None:scene['predictedChunks']=predictions
    if args.saved_only:scene.update(savedOnly=True,name='Overworld',exportStarted=export_started)
    scene['predict']=not args.saved_only and not args.dimension and (args.site/'seed/district-client.js').is_file()
    encoded = json.dumps(dict(scenes=[scene],catalogFiles=catalog_files),separators=(',',':')).replace('<','\\u003c')
    html = (HERE/'viewer.html').read_text().replace('/*VIEWER*/',(HERE/'viewer.js').read_text()).replace('/*DATASET*/',encoded)
    if scene['predict'] and (args.site/'seed/district-client.js').is_file():
        html=html.replace('</body>','<script src="seed/district-client.js"></script></body>')
    temp=args.site/'index.html.tmp'
    temp.write_text(html)
    temp.replace(args.site/'index.html')
    report=dict(center=[cx,cz],size=args.size,tiles=len(tiles),workers=args.workers,
                seconds=round(perf_counter()-started,2),saved_columns=sum(t['columns'] for t in tiles),lod_bytes=lod_sizes,sqlite_bytes=db.stat().st_size,catalog_download_bytes=catalog_bytes,
                detailed_rectangle_baseline=sum(s['candidates']['rectangles'] for s in stats),groups=stats)
    if predictions is not None:
        report.update(seed_predicted_chunks=predicted_chunks,seed_predicted_columns=predicted_columns,
                      source_saved_columns=report['saved_columns']-predicted_columns)
    args.site.with_suffix('.json').write_text(json.dumps(report,indent=2)+'\n')


if __name__=='__main__':
    main()
