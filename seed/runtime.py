"""Build a disconnected Java 8 guest from pinned inputs."""
from pathlib import Path
from concurrent.futures import ThreadPoolExecutor
from zipfile import ZipFile, ZipInfo, ZIP_DEFLATED
import gzip, hashlib, json, os, shutil, subprocess, tarfile, tempfile, urllib.request

HERE=Path(__file__).resolve().parent

def runtime(cache, serverjar, asm, javac):
    lock=json.loads((HERE/'runtime.lock.json').read_text())
    cache.mkdir(parents=True,exist_ok=True)
    def obtain(item):
        name, spec=item
        target=cache/name
        if not target.exists() or hashlib.file_digest(target.open('rb'),'sha256').hexdigest()!=spec['sha256']:
            with tempfile.NamedTemporaryFile(dir=cache,delete=False) as stage:
                with urllib.request.urlopen(spec['url'],timeout=90) as response:
                    shutil.copyfileobj(response,stage)
            draft=Path(stage.name)
            if hashlib.file_digest(draft.open('rb'),'sha256').hexdigest()!=spec['sha256']:
                draft.unlink()
                raise ValueError('Runtime checksum mismatch for '+name)
            draft.replace(target)
    with ThreadPoolExecutor(6) as pool:list(pool.map(obtain,lock.items()))
    with tempfile.TemporaryDirectory() as temp:
        root=Path(temp); guest=root/'j';guest.mkdir()
        for name in lock:
            if name.endswith('.apk'):
                subprocess.run(['bsdtar','--no-same-owner','-xf',cache/name,'-C',guest],check=True)
        for d in ['game','exchange','tmp','dev','proc','sys']: (guest/d).mkdir(exist_ok=True)
        (guest/'bin/sh').symlink_to('busybox.static')
        (guest/'etc/hosts').write_text('127.0.0.1 localhost maimap (none)\n')
        if serverjar is not None:shutil.copyfile(serverjar,guest/'minecraft_server.1.12.2.jar')
        shutil.copyfile(HERE/'guest.sh',guest/'start')
        classes=root/'classes';classes.mkdir()
        subprocess.run([javac,'-source','8','-target','8','-Xlint:-options','-proc:none','-cp',asm,'-d',classes,HERE/'SeedAgent.java'],check=True)
        with ZipFile(guest/'seed-agent.jar','w',ZIP_DEFLATED) as jar,ZipFile(asm) as lib:
            def entry(name,payload):
                jar.writestr(ZipInfo(name,date_time=(1980,1,1,0,0,0)),payload,compress_type=ZIP_DEFLATED)
            entry('META-INF/MANIFEST.MF','Manifest-Version: 1.0\nPremain-Class: SeedAgent\n\n')
            for f in sorted(classes.glob('*.class')):entry(f.name,f.read_bytes())
            for n in lib.namelist():
                if n.endswith('.class'):entry(n,lib.read(n))
        entries=[guest,*sorted(guest.rglob('*'))]
        for f in entries:os.utime(f,(0,0),follow_symlinks=False)
        names=b'\0'.join(os.fsencode(f.relative_to(root)) for f in entries)+b'\0'
        with (root/'initrd').open('wb') as out:
            subprocess.run(['cpio','--reproducible','--owner=0:0','--null','--quiet','-o','-H','newc'],cwd=root,input=names,stdout=out,check=True)
        initrd=gzip.compress((root/'initrd').read_bytes(),compresslevel=1,mtime=0)
    with tarfile.open(cache/'v86.tgz') as lib:
        def read(n):return lib.extractfile('package/'+n).read()
        return {'bios':(cache/'bios').read_bytes(),'vga':(cache/'vgabios').read_bytes(),
                'kernel':(cache/'kernel').read_bytes(),'initrd.gz':initrd,'wasm':read('build/v86.wasm'),
                'vm.js':read('build/libv86.js'),'v86-LICENSE':read('LICENSE')}
