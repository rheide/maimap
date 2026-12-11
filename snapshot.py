"""Archive one published district manifest while sharing its immutable terrain files."""
import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
from tempfile import NamedTemporaryFile
import os
import re
from history_store import captures,publication_lock


def dates(site):
    return sorted(captures(site))


def archive(site,when):
    with publication_lock(site):
        return archive_locked(site,when)


def archive_locked(site, when):
    html=(site/'index.html').read_text()
    match=re.search(r'<script id="data" type="application/json">(.*?)</script>',html,re.S)
    if not match:raise ValueError('District manifest missing from index.html')
    data=json.loads(match[1])
    catalog=data.get('catalogFiles')
    assets=set(catalog['pages']+catalog['sprites']) if catalog else {data['catalog']}
    for scene in data['scenes']:
        for tile in scene['tiles']:
            assets.update(tile['files'].values())
    for filename in assets:
        if Path(filename).name!=filename or not (site/filename).is_file():
            raise ValueError('Missing published object '+filename)
    directory=site/'snapshots'
    directory.mkdir(exist_ok=True)
    name=when.astimezone(timezone.utc).strftime('%Y-%m-%dT%H-%M-%SZ')
    path=directory/(name+'.html')
    # The archived entry point resolves every terrain object from the same directory
    # as the latest entry point. Identical payloads are referenced by their hashes.
    # A saved-terrain snapshot must not load today's generator or its occupancy index.
    for scene in data['scenes']:
        if 'predict' in scene:scene['predict']=False
    data.pop("liveUpdates",None);data.pop("liveRevision",None)
    archived_data=json.dumps(data,separators=(',',':')).replace('<','\\u003c')
    snapshot=html[:match.start(1)]+archived_data+html[match.end(1):]
    snapshot=snapshot.replace('<script src="seed/district-client.js"></script>','')
    snapshot=snapshot.replace('<head>','<head><base href="../">',1)
    if path.exists():
        if path.read_text()!=snapshot:raise ValueError('Timestamp already has a different snapshot')
        return path
    with NamedTemporaryFile(dir=directory,delete=False) as out:
        out.write(snapshot.encode());temp=Path(out.name)
    try:
        os.link(temp,path)
    except FileExistsError:
        if path.read_text()!=snapshot:raise ValueError('Timestamp already has a different snapshot')
    finally:temp.unlink()
    return path


def main():
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('site',type=Path)
    parser.add_argument('--at',type=datetime.fromisoformat,help='ISO timestamp with timezone')
    args=parser.parse_args()
    when=args.at or datetime.now(timezone.utc)
    if when.tzinfo is None:parser.error('--at must include a timezone')
    print(archive(args.site,when))


if __name__=='__main__':main()
