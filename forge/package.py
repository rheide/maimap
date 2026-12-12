"""Bundle the compiled bridge and a relocatable Linux x86-64 CPython 3.12 distribution."""
from pathlib import Path
import sys
from tempfile import TemporaryDirectory
from zipfile import ZipFile, ZIP_DEFLATED

HERE=Path(__file__).resolve().parent
MODULES="""anvil archive_catalog atlas_sprite bridge_spool capture_preview catalog_files
database district geometry history_store host live_refresh lod materials native_assets
snapshot space_glass storage wide_lod serve""".split()


def package(runtime):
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
            for name in [m+'.py' for m in MODULES]+['viewer.html','viewer.js']:
                bundle.write(HERE.parent/name,name)
        with ZipFile(HERE/'surfaceatlas-bridge.jar') as bridge, ZipFile(HERE/'maimap.jar','w') as jar:
            jar.writestr('META-INF/MANIFEST.MF','Manifest-Version: 1.0\r\nMain-Class: local.surfaceatlas.MapService\r\n\r\n')
            for name in bridge.namelist():
                if name!='META-INF/MANIFEST.MF':jar.writestr(name,bridge.read(name))
            jar.write(HERE/'maimap.properties','maimap.properties')
            jar.write(payload,payload.name)


if __name__=='__main__':
    package(Path(sys.argv[1]).resolve())
