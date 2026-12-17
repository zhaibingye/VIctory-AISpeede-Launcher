# SPDX-License-Identifier: GPL-3.0-only
"""Isolated Windows test. Every archive passed to unpack.exe is generated here."""
from pathlib import Path
import hashlib, os, struct, subprocess, sys, tempfile, time, zipfile, zlib
ROOT = Path(__file__).resolve().parents[3]
EXE = Path(sys.argv[1]).resolve() if len(sys.argv)>1 else ROOT / 'build/native/unpack.exe'
SEVEN = ROOT / '.build-tools/7zip/7z.exe'
def digest(path):
    with path.open('rb') as f:
        return hashlib.file_digest(f, 'sha256').digest()

def rar4(path, file):
    def header(data):
        return struct.pack('<H',zlib.crc32(data)&65535)+data
    data=file.read_bytes()
    name=file.name.encode()
    with path.open('wb') as f:
        f.write(b'Rar!\x1a\x07\x00'+header(struct.pack('<BHHHI',0x73,0,13,0,0)))
        f.write(header(struct.pack('<BHHIIBIIBBHI',0x74,0x8000,32+len(name),len(data),len(data),2,
                                   zlib.crc32(data),0,20,0x30,len(name),32)+name))
        f.write(data)
        f.write(header(struct.pack('<BHH',0x7b,0,7)))

def wait(job, proc, phases):
    last=''
    until=time.monotonic()+100
    while time.monotonic()<until:
        try: value=(job/'status').read_text(encoding='utf-8').split('\t')
        except OSError: value=['...']
        if value[0]!=last:
            print(value,flush=True)
            last=value[0]
        if value[0] in phases: return value
        if proc.poll() is not None:
            raise AssertionError((proc.returncode,(job/'status').read_text(encoding='utf-8') if (job/'status').exists() else ''))
        time.sleep(.016)
    raise AssertionError(last)

def run(job, files, kind, output, passwords=(), resume=False):
    (job/'status').unlink(missing_ok=True)
    proc=subprocess.Popen([EXE,'--unpack'],cwd=job,stdin=subprocess.PIPE)
    message=['resume' if resume else 'new',kind,output,len(files),*files,len(passwords),*passwords]
    proc.stdin.write((''.join(str(s)+'\n' for s in message)).encode('utf-8'))
    proc.stdin.flush()
    return proc

def go(p,fast):
    p.stdin.write(b'GO EXTREME\n' if fast else b'GO STABLE\n')
    p.stdin.close()

def rejected(base):
    for i,entry in enumerate(('../escape','AUX.txt','bad:stream','valid','existing','linked','mixed')):
        job=base/('reject%d'%i)
        job.mkdir()
        file=job/'original.zip'
        out=job/'unpacked'
        with zipfile.ZipFile(file,'w') as z:
            z.writestr(entry,b'original'*200)
            if entry=='mixed': z.writestr('MIXED',b'other')
        if entry=='existing': out.mkdir()
        if entry=='linked': os.link(file,job/'link.zip')
        if entry=='valid':
            content=bytearray(file.read_bytes())
            content[120]^=1
            file.write_bytes(content)
        before=digest(file)
        with run(job,[file],'zip',out) as p: wait(job,p,['error'])
        assert digest(file)==before and not (job/'escape').exists()
    print('PASS: refused invalid paths, corrupted entry, existing destination, hard link and case conflict')

def single_large_file(base,source):
    job=base/'single'
    job.mkdir()
    archive=job/'一份大文件.zip'
    out=job/'target'
    with zipfile.ZipFile(archive,'w') as z:
        with z.open('big.bin','w',force_zip64=True) as dst:
            for i in range(8): dst.write(source.read_bytes())
    with run(job,[archive],'zip',out) as p:
        ready=wait(job,p,['ready'])
        assert int(ready[4])<int(ready[2])//2
        go(p,True)
        seen=False
        while p.poll() is None:
            try: result=(job/'status').read_text(encoding='utf-8').split('\t')
            except OSError: continue
            if result[0]=='running' and int(result[6])>0 and int(result[5])<int(result[2]):
                seen=True
                print('Actual freed bytes while writing one file:',result[6],'of',result[2],flush=True)
                break
            time.sleep(.015)
        wait(job,p,['done'])
        assert seen and not archive.exists()
    with (out/'big.bin').open('rb') as f:
        block=source.read_bytes()
        for i in range(8): assert f.read(len(block))==block
        assert f.read(1)==b''
    print('PASS: single ZIP64 member reclaimed space before file completion')

def test():
    with tempfile.TemporaryDirectory(dir=ROOT/'build',prefix='原地 解压-') as work:
        base=Path(work)
        source=base/'original'
        source.mkdir()
        for i in range(3):
            (source/('file%d.bin'%i)).write_bytes(os.urandom(36*1024*1024))
        (source/'中文目录').mkdir()
        (source/'中文目录/进度.txt').write_bytes('测试'.encode())
        rejected(base)
        single_large_file(base,source/'file0.bin')
        for i,(fmt,options,fast) in enumerate([
            ('zip',['-mx=0'],False), ('zip',['-mx=1','-ptryme','-mem=AES256'],True),
            ('7z.001',['-v30m','-ptryme','-mhe=on','-mx=0'],True),
            ('zip.001',['-v30m','-mx=0'],False), ('7z',['-mx=1','-ms=1g'],True),('rar',[],True)]):
            root=base/str(i)
            job=root/'job'
            job.mkdir(parents=True)
            typ=fmt.split('.')[0]
            file=root/('大包.'+typ)
            if fmt=='rar': rar4(file,source/'file0.bin')
            else: subprocess.run([SEVEN,'a','-bso0','-bsp0',*options,file,'*'],cwd=source,check=True)
            files=sorted(root.glob('大包.*'))
            out=root/'out'
            passwords=['wrong','tryme'] if '-ptryme' in options else []
            before=[digest(f) for f in files]
            if passwords:
                with run(job,files,fmt,out) as p: wait(job,p,['password'])
            if i==0:
                with run(job,files,fmt,out) as p:
                    wait(job,p,['ready'])
                    p.stdin.close()
                assert [digest(f) for f in files]==before and not out.exists()
            with run(job,files,fmt,out,passwords) as p:
                ready=wait(job,p,['ready'])
                assert not out.exists()
                if i==0: (job/'pause').touch()
                go(p,fast)
                if i==0:
                    wait(job,p,['paused'])
                    (job/'pause').unlink()
                    wait(job,p,['running'])
                    (job/'stop').touch()
                    stopped=wait(job,p,['stopped'])
                    assert int(stopped[6])>0
                else: wait(job,p,['done'])
            if i==0:
                (job/'stop').unlink()
                with run(job,files,fmt,out,resume=True) as p:
                    wait(job,p,['ready'])
                    go(p,False)
                    wait(job,p,['done'])
            assert not any(f.exists() for f in files)
            for entry in source.rglob('*'):
                if entry.is_file() and (fmt!='rar' or entry.name=='file0.bin'):
                    assert digest(entry)==digest(out/entry.relative_to(source))
            print('PASS',fmt,options,flush=True)
if __name__=='__main__': test()
