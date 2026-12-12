"""Saved-world service for the Forge bundle and java -jar."""
from contextlib import ExitStack
from datetime import datetime, timezone
import fcntl
from functools import partial
import json
import os
from pathlib import Path
import resource
import signal
import subprocess
import sys
from threading import Event, Thread
from urllib.parse import urlsplit

from anvil import level
from district import existing_tasks
from history_store import DATE, OBJECT, hourly, cleanup
from live_refresh import DATA, compact, publish
from serve import Handler, PlayerFeed, ThreadingHTTPServer

HERE=Path(__file__).resolve().parent


class SavedHandler(Handler):
    def do_POST(self):
        self.send_error(404)

    def do_HEAD(self):
        self.send_error(405)

    def do_GET(self):
        route=urlsplit(self.path).path
        site=Path(self.directory)
        if route in ('/','/index.html'):
            if not self.server.ready:
                return self.send_body(b'<!doctype html><meta charset=utf-8><meta http-equiv=refresh content=5>'
                    b'<title>MaiMap</title><p>Waiting for saved terrain or building the first map. '
                    b'This page refreshes automatically.</p>',503)
            route='/index.html'
        if route.startswith('/timeline/') and DATE.fullmatch(route[10:]):
            if (site/'snapshots').is_symlink() or any((site/'snapshots'/(route[10:]+ext)).is_symlink()
                                                      for ext in ('.json.gz','.html')):
                return self.send_error(404)
        elif route not in ('/timeline.json','/clock.json','/players.json'):
            if route not in ('/index.html','/live-revision.json') and not OBJECT.fullmatch(route[1:]):
                return self.send_error(404)
            path=site/route[1:]
            if path.is_symlink() or not path.is_file():return self.send_error(404)
        super().do_GET()


def run_worker(stop,script,args):
    cmd=[sys.executable,'-E','-s','-B',str(HERE/script),*map(str,args)]
    with subprocess.Popen(cmd,stdin=subprocess.DEVNULL,start_new_session=True) as child:
        while child.poll() is None:
            if stop.wait(.25):
                try:
                    os.killpg(child.pid,signal.SIGTERM)
                    child.wait(timeout=3)
                except subprocess.TimeoutExpired:
                    os.killpg(child.pid,signal.SIGKILL)
                except ProcessLookupError:
                    pass
                return False
        if child.returncode:
            raise RuntimeError(f'{script} exited with status {child.returncode}')
        return True


def history(stop,site,hours):
    previous=None
    while not stop.is_set():
        now=datetime.now(timezone.utc)
        try:
            hourly(site,now)
            if previous!=now.hour:
                cleanup(site,now,hours,True)
                previous=now.hour
        except Exception as error:
            print('[MaiMap] History retry:',error,flush=True)
        stop.wait(60)


def map_directory(options,world):
    """Lock one map. Accept older flat exports without moving their sidecar files."""
    # Read previous releases' properties when upgrading an existing installation.
    directory=options.get('dataDir',options.get('existingSite') or options.get('data','maimap'))
    if not directory:raise ValueError('Empty dataDir')
    base=Path(directory).resolve()
    if base==world or world in base.parents:raise ValueError('Keep dataDir outside the save')
    base.mkdir(parents=True,exist_ok=True)
    flat=(base/'index.html').is_file()
    site=base if flat else base/'overworld'
    if site.is_symlink():raise ValueError('Invalid map directory')
    marker=base/'maimap.json'
    existing=(site/'index.html').is_file()
    if existing:
        for file in (site.with_suffix('.sqlite'),site.with_suffix('.json')):
            if not file.is_file():raise ValueError(f'Missing map file {file}')
    elif not marker.exists() and any(base.iterdir()):
        raise ValueError('Expected an empty dataDir or a MaiMap map')
    if flat:
        lock=site.with_suffix('.host.lock').open('a')
        fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
    else:
        lock=marker.open('a+')
        try:
            fcntl.flock(lock,fcntl.LOCK_EX|fcntl.LOCK_NB)
            lock.seek(0)
            old=lock.read()
            if old:
                settings=json.loads(old)
                if settings.get('config',settings)['world']!=str(world):
                    raise ValueError('Different world. Choose another dataDir.')
            else:
                json.dump(dict(world=str(world)),lock)
                lock.flush()
        except Exception:
            lock.close()
            raise
    return site,lock


def main(options):
    def number(key,default,low,high):
        value=int(options.get(key,default))
        if not low<=value<=high:raise ValueError(f'{key} must be {low}..{high}')
        return value

    def enabled(key,default):
        return {'true':True,'false':False}[options.get(key,default).lower()]

    limit=number('processMemoryMiB',1536,256,8192)*1024**2
    current,hard=resource.getrlimit(resource.RLIMIT_AS)
    limit=min(v for v in (limit,current,hard) if v!=resource.RLIM_INFINITY)
    resource.setrlimit(resource.RLIMIT_AS,(limit,limit))
    server=Path(options.get('server','.')).resolve()
    world=(server/options.get('world','world')).resolve()
    workers=number('workers',1,1,2)
    live=enabled('liveUpdates','true')
    snapshots=enabled('hourlyHistory','false')
    keep=number('keepHourlyHours',48,1,87600)
    if not (world/'level.dat').is_file():raise ValueError(f'Missing save in {world}')
    bridge=(server/options.get('bridgeDir','maimap-bridge')).resolve()
    if bridge==world or world in bridge.parents:raise ValueError('Keep bridgeDir outside the save')
    site,lock=map_directory(options,world)
    existing=(site/'index.html').is_file()
    if not existing:
        size=number('size',512,16,5000)
        spawn=level(world)['Data']
        cx,cz=[int(spawn['Spawn'+axis] if options.get('center'+axis,'spawn')=='spawn'
                   else options['center'+axis]) for axis in 'XZ']
    common=['--site',site,'--server',server,'--world',world]
    if options.get('clientJar'):
        os.environ['MAIMAP_CLIENT_JAR']=str(Path(options['clientJar']).resolve(strict=True))
    if options.get('tints'):common+=['--tints',Path(options['tints']).resolve(strict=True)]
    stop=Event()
    def parent():
        while os.read(0,1):pass
        stop.set()
    Thread(target=parent,daemon=True).start()
    for sig in (signal.SIGINT,signal.SIGTERM):
        signal.signal(sig,lambda *_:stop.set())
    port=number('port',8139,1,65535)
    addresses=[v.strip() for v in options.get('bind','127.0.0.1').split(',')]
    if not all(addresses):raise ValueError('Empty bind address')
    players=PlayerFeed(options['playersUrl'],options.get('playersWorld','world'),0) if options.get('playersUrl') else None
    with ExitStack() as stack:
        servers=[]
        for address in addresses:
            http=stack.enter_context(ThreadingHTTPServer((address,port),partial(SavedHandler,directory=str(site))))
            http.predictions=None
            http.bridge=bridge
            http.players=players
            http.ready=False
            servers.append(http)
            Thread(target=http.serve_forever,daemon=True).start()
            stack.callback(http.shutdown)
            print(f'[MaiMap] Serving saved terrain on {address}:{port}',flush=True)
        try:
            entry=site/'index.html'
            if not existing:
                bounds=(world,cx-size//2,cz-size//2,size,size,False)
                while not any(existing_tasks([bounds])):
                    if stop.wait(10):return
                if not run_worker(stop,'district.py',common+['--saved-only','--center',cx,cz,'--size',size,'--workers',workers]):return
            data=json.loads(DATA.search(entry.read_text())[2])
            if len(data['scenes'])!=1 or data['scenes'][0].get('dimension',0)!=0:
                raise ValueError('Expected a single overworld map')
            data['scenes'][0]['predict']=False
            if not existing and not data['scenes'][0].get('savedOnly'):raise ValueError('Expected a saved-only map')
            data['liveUpdates']=live
            html=(HERE/'viewer.html').read_text().replace('/*VIEWER*/',(HERE/'viewer.js').read_text())
            publish(entry,html.replace('/*DATASET*/',compact(data)).encode())
            del data,html
            for http in servers:http.ready=True
            if snapshots:Thread(target=history,args=(stop,site,keep),daemon=True).start()
            if live:
                run_worker(stop,'live_refresh.py',common+['--bridge-dir',bridge,'--saved-reads','--rotate-bridge-journals'])
            else:stop.wait()
        finally:
            stop.set()



if __name__=='__main__':
    main(dict(arg.split('=',1) for arg in sys.argv[1:]))
