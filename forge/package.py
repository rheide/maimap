"""Bundle the compiled bridge and Linux and Windows x86-64 runtimes."""
from pathlib import Path
import sys
import hashlib
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZIP_DEFLATED

HERE=Path(__file__).resolve().parent
MODULES="""anvil archive_catalog atlas_sprite bridge_spool capture_preview catalog_files
database district geometry history_store host live_refresh lod map_platform materials native_assets
snapshot space_glass storage wide_lod serve""".split()


# https://www.python.org/ftp/python/3.13.12/python-3.13.12-embed-amd64.zip
WINDOWS_SHA256='76f238f606250c87c6beac75dccd35ee99070a13490555936abb6cb64ecce3d0'


def sources(bundle):
    for name in [m+'.py' for m in MODULES]+['viewer.html','viewer.js']:
        bundle.write(HERE.parent/name,name)


def package(runtime,windows):
    if hashlib.sha256(windows.read_bytes()).hexdigest()!=WINDOWS_SHA256:
        raise ValueError('Expected the official Python 3.13.12 embeddable amd64 ZIP')
    lib=Path('lib/python3.12')
    with TemporaryDirectory() as tmp:
        payload=Path(tmp)/'maimap-runtime.zip'
        with ZipFile(payload,'w',ZIP_DEFLATED) as bundle:
            bundle.write(runtime/'bin/python3.12','bin/python3')
            bundle.writestr(str(lib/'lib-dynload/.keep'),b'')
            bundle.write(runtime/lib/'LICENSE.txt',str(lib/'LICENSE.txt'))
            for path in sorted((runtime/lib).rglob('*.py')):
                rel=path.relative_to(runtime)
                if not set(rel.parts)&{'site-packages','test','tests','idlelib','tkinter','turtledemo','ensurepip'}:
                    bundle.write(path,rel)
            sources(bundle)
        win=Path(tmp)/'maimap-windows.zip'
        with ZipFile(windows) as source, ZipFile(win,'w',ZIP_DEFLATED) as bundle:
            for name in source.namelist():
                bundle.writestr(name,source.read(name))
            sources(bundle)
        write_jar('maimap.jar',payload,win)
        write_jar('maimap-linux.jar',payload)
        write_jar('maimap-windows.jar',win)
        slim=Path(tmp)/'maimap-app.zip'
        with ZipFile(slim,'w',ZIP_DEFLATED) as bundle:
            sources(bundle)
        write_jar('maimap-slim.jar',slim)


def write_jar(filename,*payloads):
    with ZipFile(HERE/'maimap-bridge.jar') as bridge, ZipFile(HERE/filename,'w') as jar:
        jar.writestr('META-INF/MANIFEST.MF','Manifest-Version: 1.0\r\nMain-Class: local.maimap.MapService\r\n\r\n')
        for name in bridge.namelist():
            if name!='META-INF/MANIFEST.MF':
                jar.writestr(name,bridge.read(name),compress_type=ZIP_DEFLATED)
        jar.write(HERE/'maimap.properties','maimap.properties')
        for payload in payloads:
            jar.write(payload,payload.name)


if __name__=='__main__':
    if len(sys.argv)!=3:raise SystemExit('Usage: package.py LINUX_CPYTHON_PREFIX WINDOWS_EMBED_ZIP')
    package(Path(sys.argv[1]).resolve(),Path(sys.argv[2]).resolve())
