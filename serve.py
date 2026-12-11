"""Serve prebuilt groups independently; optionally run one speculative Forge job at a time."""
import argparse
import gzip
import io
import math
from functools import lru_cache
from urllib.request import urlopen
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
from functools import partial
from html import escape
from http.server import SimpleHTTPRequestHandler,ThreadingHTTPServer
from pathlib import Path
import re
from selectors import DefaultSelector, EVENT_READ
import time
import subprocess
import sys
import json
from collections import deque
from anvil import chunk
from threading import Lock,Event,Thread
from datetime import datetime,timezone
from snapshot import archive,dates
from history_store import DATE,hourly,cleanup
from urllib.parse import parse_qs,urlsplit

HERE=Path(__file__).resolve().parent
FORM="""<!doctype html><meta charset=utf-8><title>Render a chunk</title>
<style>body{{font:16px system-ui;background:#1c2923;color:#e5ede4;max-width:34em;margin:12vh auto;padding:1em}}input,button{{padding:.5em;margin:.4em}}</style>
<h1>Render a chunk</h1><p>Enter block coordinates. The viewer opens the containing 16×16 chunk.</p>
<form method=post><label>X <input name=x type=number value="{x}" required></label><label>Z <input name=z type=number value="{z}" required></label><button>Render chunk</button></form><p><a href="/">District map</a></p>"""



class Predictions:
    def __init__(self,blueprint,cache):
        self.blueprint,self.cache=blueprint,cache
        self.pool=ThreadPoolExecutor(1)
        self.lock=Lock()
        self.jobs={}

    def start(self,x,z):
        x,z=(x//16)*16+8,(z//16)*16+8
        world=self.blueprint/'world'
        saved=chunk(world,x//16,z//16) is not None
        key=f'{x}_{z}'+('_saved' if saved else '')
        with self.lock:
            current=self.jobs.get(key)
            if current and not current.done():return key
            render=self.cache/key/'preview.html'
            if render.is_file():
                if not saved:return key
                region=world/'region'/f'r.{x//512}.{z//512}.mca'
                if render.stat().st_mtime_ns>=region.stat().st_mtime_ns:return key
            if any(not f.done() for f in self.jobs.values()):
                raise ValueError('A render is running. Retry after it finishes.')
            self.jobs[key]=self.pool.submit(self.generate,key,x,z,saved)
        return key

    def generate(self,key,x,z,saved):
        target=self.cache/key
        target.mkdir(exist_ok=True)
        draft=target/'build.html'
        output=['--server',str(self.blueprint),'--size','16','--output',str(draft)]
        if saved:
            command=['build.py','--exterior-air','10','--area','Saved chunk',str(x),str(z),*output]
        else:
            command=['seed_preview.py',str(x),str(z),*output]
        with (target/'log').open('w') as log:
            result=subprocess.run([sys.executable,str(HERE/command[0]),*command[1:]],
                                  stdout=log,stderr=log,timeout=600)
        if result.returncode:
            message=(target/'log').read_text(errors='replace').splitlines()
            raise RuntimeError(message[-1] if message else 'Chunk render failed')
        draft.replace(target/'preview.html')



@lru_cache(maxsize=4)
def compressed_page(path,mtime,size):
    return gzip.compress(path.read_bytes(),compresslevel=5,mtime=0)

class PlayerFeed:
    def __init__(self,url,world,dimension):
        self.url,self.world,self.dimension=url,world,dimension
        self.lock=Lock();self.sample=None;self.checked=-float('inf')

    def read(self):
        with self.lock:
            if time.monotonic()-self.checked<1.5:return self.sample
            try:
                # Request only current positions from the configured Dynmap world feed.
                stamp=int(time.time()*1000)
                with urlopen(self.url.replace('{time}',str(stamp)),timeout=2) as src:
                    doc=json.loads(src.read(4*1024*1024))
                players=[]
                for row in doc['players']:
                    if not isinstance(row,dict) or row.get('world')!=self.world:continue
                    name=row.get('account') or row.get('name')
                    if not isinstance(name,str) or not name:continue
                    coords=[row.get(k) for k in 'xyz']
                    if not all(isinstance(n,(float,int)) and math.isfinite(n) for n in coords):continue
                    players.append(dict(name=name,x=coords[0],y=coords[1],z=coords[2],dimension=self.dimension))
                self.sample=dict(connected=True,players=players)
            except (OSError,ValueError,KeyError,TypeError):
                self.sample=dict(connected=False,players=[])
            self.checked=time.monotonic()
            return self.sample


class Handler(SimpleHTTPRequestHandler):
    def send_head(self):
        route=urlsplit(self.path).path
        path=Path(self.translate_path(route))
        if path.is_dir() and route.endswith('/'):path=path/'index.html'
        if path.suffix=='.html' and path.is_file():
            accepted=self.headers.get('Accept-Encoding','').lower().split(',')
            if any(re.fullmatch(r'\s*gzip(?:\s*;\s*q=(?:1(?:\.0*)?|0\.\d*[1-9]\d*))?\s*',v) for v in accepted):
                stat=path.stat();body=compressed_page(path,stat.st_mtime_ns,stat.st_size)
                self.send_response(200);self.send_header('Content-Type','text/html; charset=utf-8')
                self.send_header('Content-Encoding','gzip');self.send_header('Content-Length',str(len(body)))
                self.end_headers();return io.BytesIO(body)
        return super().send_head()

    def end_headers(self):
        if urlsplit(self.path).path.endswith(('/', '.html')):
            self.send_header('Cache-Control','no-cache');self.send_header('Vary','Accept-Encoding')
        super().end_headers()

    def send_body(self,body,status=200):
        self.send_response(status);self.send_header('Content-Type','text/html; charset=utf-8')
        self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)

    def do_POST(self):
        if self.path!='/predict' or not self.server.predictions:return self.send_error(404)
        # Browser forms are accepted only from this local map server.
        origin=self.headers.get('Origin')
        if origin and urlsplit(origin).netloc!=self.headers.get('Host'):return self.send_error(403)
        try:
            n=int(self.headers.get('Content-Length',0))
            if n<1 or n>128:raise ValueError('Invalid request length')
            q=parse_qs(self.rfile.read(n).decode())
            x,z=(int(q[k][0]) for k in ('x','z'))
            if max(abs(x),abs(z))>29999900:raise ValueError('Outside the playable world')
            key=self.server.predictions.start(x,z)
        except (ValueError,KeyError) as exc:return self.send_error(400,str(exc))
        self.send_response(303);self.send_header('Location','/prediction/'+key);self.end_headers()

    def bundle_range(self,route):
        match=re.fullmatch(r'bytes=(\d+)-(\d*)',self.headers.get('Range',''))
        path=Path(self.translate_path(route))
        if not match or not path.is_file():return False
        with path.open('rb') as src:
            size=path.stat().st_size
            start=int(match[1]);end=min(size-1,int(match[2]) if match[2] else size-1)
            if start>end:
                self.send_response(416);self.send_header('Content-Range','bytes */'+str(size));self.end_headers()
                return True
            self.send_response(206)
            self.send_header('Content-Type','application/octet-stream')
            self.send_header('Accept-Ranges','bytes')
            self.send_header('Content-Range',f'bytes {start}-{end}/{size}')
            self.send_header('Content-Length',str(end-start+1));self.end_headers()
            src.seek(start);remaining=end-start+1
            try:
                while remaining:
                    data=src.read(min(remaining,256*1024))
                    if not data:break
                    self.wfile.write(data);remaining-=len(data)
            except (BrokenPipeError,ConnectionResetError):pass
        return True

    def do_GET(self):
        route=urlsplit(self.path).path
        capture=re.fullmatch(r'/timeline/([^/]+)',route)
        if capture and DATE.fullmatch(capture[1]):
            path=Path(self.directory)/'snapshots'/capture[1]
            packed=path.with_suffix('.json.gz')
            if packed.is_file():
                body=gzip.decompress(packed.read_bytes())
            elif path.with_suffix('.html').is_file():
                from history_store import manifest
                body=json.dumps(manifest(path.with_suffix('.html')),separators=(',',':')).encode()
            else:return self.send_error(404)
            if 'gzip' in self.headers.get('Accept-Encoding','').lower():
                body=packed.read_bytes() if packed.is_file() else gzip.compress(body,compresslevel=5,mtime=0)
                encoding=True
            else:encoding=False
            self.send_response(200);self.send_header('Content-Type','application/json')
            if encoding:self.send_header('Content-Encoding','gzip')
            self.send_header('Vary','Accept-Encoding');self.send_header('Content-Length',str(len(body)))
            self.end_headers();self.wfile.write(body);return
        if route=='/timeline.json':
            body=json.dumps(dates(Path(self.directory))).encode()
            self.send_response(200);self.send_header('Content-Type','application/json')
            self.send_header('Cache-Control','no-store');self.send_header('Content-Length',str(len(body)))
            self.end_headers();self.wfile.write(body);return
        if route=='/players.json':
            feed=self.server.players
            body=json.dumps(feed.read() if feed else {'enabled':False,'players':[]}).encode()
            self.send_response(200);self.send_header('Content-Type','application/json')
            self.send_header('Cache-Control','no-store');self.send_header('Content-Length',str(len(body)))
            self.end_headers();self.wfile.write(body);return
        if route=='/clock.json':
            signal={'connected':False}
            try:
                dimension=int(parse_qs(urlsplit(self.path).query).get('dimension',['0'])[0])
                if self.server.bridge is not None:
                    sample=json.loads((self.server.bridge/f'clock-{dimension}.json').read_text())
                    age=round(time.time()*1000)-sample['sampledAt']
                    if sample['dimension']==dimension and -1000<=age<=30000:
                        signal={**sample,'ageMs':max(0,age),'connected':True}
            except (OSError,ValueError,TypeError,KeyError):pass
            body=json.dumps(signal).encode()
            self.send_response(200);self.send_header('Content-Type','application/json')
            self.send_header('Cache-Control','no-store');self.send_header('Content-Length',str(len(body)))
            self.end_headers();self.wfile.write(body);return
        if route.endswith('.maimap') and self.bundle_range(route):return
        predictions=self.server.predictions
        if route=='/predict' and predictions:
            query=parse_qs(urlsplit(self.path).query)
            values={k:escape(query.get(k,[''])[0],quote=True) for k in ('x','z')}
            return self.send_body(FORM.format(**values).encode())
        if route=='/updates.json' and self.server.bridge is not None:
            entries=[]
            spool=self.server.bridge/'maimap-spool'
            files=[self.server.bridge/'updates.tsv',*sorted(spool.glob('*.updates.tsv'),reverse=True)]
            for log in files:
                try:
                    with log.open('rb') as stream:
                        stream.seek(0,2);size=stream.tell();start=max(0,size-128*1024)
                        stream.seek(start)
                        if start:stream.readline()
                        batch=[]
                        for line in deque(stream,maxlen=1000-len(entries)):
                            if not line.endswith(b'\n'):continue
                            try:stamp,dimension,x,z=map(int,line.split())
                            except ValueError:continue
                            batch.append(dict(time=stamp,dimension=dimension,x=x,z=z))
                        entries=batch+entries
                except FileNotFoundError:continue
                if len(entries)>=1000:break
            body=json.dumps(entries).encode()
            self.send_response(200);self.send_header('Content-Type','application/json')
            self.send_header('Content-Length',str(len(body)));self.end_headers();self.wfile.write(body)
            return
        m=re.fullmatch(r'/prediction/(-?\d+_-?\d+(?:_saved)?)',route)
        if m and predictions:
            key=m[1];job=predictions.jobs.get(key)
            file=predictions.cache/key/'preview.html'
            if job is not None and not job.done():
                return self.send_body(b'<!doctype html><meta charset=utf-8><meta http-equiv=refresh content=4><title>Generating terrain</title><p>Generating terrain in an isolated Forge worker&hellip;</p>')
            if job is not None and job.exception():
                return self.send_body(('<p>'+escape(str(job.exception()))+'</p>').encode(),422)
            if not file.is_file():return self.send_error(404)
            return self.send_body(file.read_bytes())
        return super().do_GET()


def main():
    p=argparse.ArgumentParser(description=__doc__)
    p.add_argument('--site',type=Path,default=HERE/'preview-site')
    p.add_argument('--port',type=int,default=8137)
    p.add_argument('--bind',action='append',help='IPv4 address to listen on (repeatable, default 127.0.0.1)')
    p.add_argument('--generator-root',type=Path,help='Optional Forge pack and world metadata for /predict')
    p.add_argument('--bridge-dir',type=Path,help='Shared directory containing the Forge bridge journals and clock samples')
    p.add_argument('--cache',type=Path,default=HERE/'on-demand-cache')
    p.add_argument('--live-updates',action='store_true',help='Rebuild dirtied saved district terrain from the Forge journal')
    p.add_argument('--live-world',type=Path,help='Saved dimension region root for live terrain')
    p.add_argument('--render-game',type=Path,action='append',help='Private Forge capture client directory. Repeat for multiple workers.')
    p.add_argument('--live-tints',type=Path,help='Matching block-tints.json for live terrain')
    p.add_argument('--players-url',help='Published Dynmap world update URL, optionally containing {time}')
    p.add_argument('--players-world',default='world')
    p.add_argument('--players-dimension',type=int,default=0)
    p.add_argument('--snapshot-hours',type=int,help='Capture the current published district at this interval while serving')
    p.add_argument('--hourly-history',action='store_true',help='Capture once per UTC hour and roll older automatic captures into daily history')
    p.add_argument('--keep-hourly-hours',type=int,default=48)
    p.add_argument('--rotate-bridge-journals',action='store_true',help='Bound bridge journals on this server (single consumer)')
    args=p.parse_args()
    if args.render_game and not args.live_updates:p.error('--render-game requires --live-updates')
    if args.keep_hourly_hours<1:p.error('Hourly retention must be positive')
    if args.snapshot_hours and args.hourly_history:p.error('Choose one snapshot schedule')
    if args.rotate_bridge_journals and not args.live_updates:p.error('Journal rotation requires --live-updates')
    if args.snapshot_hours is not None and args.snapshot_hours<1:p.error('--snapshot-hours must be positive')
    if args.live_updates and not args.generator_root:p.error('--live-updates requires --generator-root')
    if not (args.site/'index.html').is_file():p.error('Build the site first')
    if args.generator_root:args.cache.mkdir(parents=True,exist_ok=True)
    handler=partial(Handler,directory=str(args.site.resolve()))
    with ExitStack() as stack:
        selector=stack.enter_context(DefaultSelector())
        predictions=Predictions(args.generator_root.resolve(),args.cache.resolve()) if args.generator_root else None
        if predictions:stack.callback(predictions.pool.shutdown)
        players=PlayerFeed(args.players_url,args.players_world,args.players_dimension) if args.players_url else None
        if args.live_updates:
            cmd=[sys.executable,str(HERE/'live_refresh.py'),'--site',str(args.site),'--server',str(args.generator_root)]
            for flag,value in [('--bridge-dir',args.bridge_dir),('--world',args.live_world),('--tints',args.live_tints)]:
                if value:cmd.extend([flag,str(value)])
            if args.rotate_bridge_journals:cmd.append('--rotate-bridge-journals')
            if args.render_game:
                render=[sys.executable,str(HERE/'render_queue.py'),'--site',str(args.site),
                        '--world',str(args.live_world or args.generator_root/'world')]
                for game in args.render_game:render.extend(['--game',str(game)])
                scheduler=subprocess.Popen(render)
                stack.callback(scheduler.wait)
                stack.callback(scheduler.terminate)
            process=subprocess.Popen(cmd)
            def stop_live():
                process.terminate();process.wait()
            stack.callback(stop_live)
        if args.snapshot_hours or args.hourly_history:
            stop=Event()
            def schedule():
                cleaned_hour=None
                while not stop.is_set():
                    try:
                        if args.hourly_history:
                            now=datetime.now(timezone.utc)
                            hourly(args.site,now)
                            if cleaned_hour!=now.strftime("%Y%m%d%H"):
                                report=cleanup(args.site,now,args.keep_hourly_hours,True)
                                print('History rollup',report,flush=True)
                                cleaned_hour=now.strftime("%Y%m%d%H")
                            stop.wait(60);continue
                        history=dates(args.site)
                        last=datetime.strptime(history[-1],'%Y-%m-%dT%H-%M-%SZ').replace(tzinfo=timezone.utc).timestamp() if history else 0
                        if time.time()-last>=args.snapshot_hours*3600:archive(args.site,datetime.now(timezone.utc))
                    except (OSError,ValueError,KeyError) as error:print('Snapshot retry:',error,flush=True)
                    stop.wait(60)
            thread=Thread(target=schedule,name='map-snapshots',daemon=True);thread.start()
            stack.callback(thread.join);stack.callback(stop.set)
        for address in dict.fromkeys(args.bind or ['127.0.0.1']):
            http=stack.enter_context(ThreadingHTTPServer((address,args.port),handler))
            http.players=players
            http.predictions=predictions
            http.bridge=args.bridge_dir or (args.generator_root/'surface-atlas' if args.generator_root else None)
            selector.register(http,EVENT_READ)
            print(f'Listening on http://{address}:{http.server_port}/',flush=True)
        try:
            while True:
                for key,_ in selector.select():
                    key.fileobj.handle_request()
        except KeyboardInterrupt:pass



if __name__=='__main__':main()
