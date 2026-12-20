"""Offline recovery of a verified OpenPGP ZIP. Only run a copy you trust."""
from pathlib import Path
import argparse,hashlib,sys,shutil,os,subprocess,json,zipfile,tempfile
def digest(f):
    h=hashlib.sha256()
    while block:=f.read(2**20):h.update(block)
    return h.hexdigest()
def main():
    ap=argparse.ArgumentParser(description='Check volumes and recover the original project ZIP outside this checkout.')
    ap.add_argument('keys',type=Path,help='Separate RECOVERY-KEYS.txt file')
    ap.add_argument('output',type=Path,help='New ZIP path outside the repository')
    ap.add_argument('--source',type=Path,default=Path(__file__).resolve().parent)
    args=ap.parse_args()
    base=args.source.resolve()
    info=json.loads((base/'volumes.json').read_text('utf8'))
    repo=info['repo'].split('/')[-1]
    if args.output.exists() or base in args.output.resolve().parents:sys.exit('Choose a new ZIP path outside this folder.')
    if base in args.keys.resolve().parents:sys.exit('Keep keys outside the checkout.')
    gpg=shutil.which('gpg')
    if not gpg and os.name=='nt':
        for parent in [Path(os.environ.get('LOCALAPPDATA',''))/'Programs',Path(os.environ.get('PROGRAMFILES','C:/Program Files'))]:
            f=parent/'Git/usr/bin/gpg.exe'
            if f.is_file():gpg=str(f);break
    if not gpg:sys.exit('Install GnuPG 2.2+ first and put gpg on PATH.')
    keys={k:v for k,v in (line.split() for line in args.keys.read_text('utf-8-sig').splitlines() if line.strip() and not line.startswith('#'))}
    key_id=info.get('key_id',repo)
    if key_id not in keys:sys.exit('Missing key for '+repo)
    args.output.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.TemporaryDirectory(dir=args.output.parent) as temp:
        path=Path(temp)
        volumes=path/'input.gpg'
        allbytes=hashlib.sha256()
        with volumes.open('xb') as o:
            for i,item in enumerate(info['parts'],1):
                fn='payload.gpg.%03d'%i
                if fn!=item['name']:sys.exit('Invalid part order')
                blob=(base/fn).read_bytes()
                if len(blob)!=item['bytes'] or hashlib.sha256(blob).hexdigest()!=item['sha256']:
                    sys.exit('Incorrect volume '+fn+'. Run git lfs pull if this is a pointer.')
                o.write(blob);allbytes.update(blob)
        if allbytes.hexdigest()!=info['encrypted_sha256']:sys.exit('Encrypted archive does not match.')
        (path/'pgp').mkdir()
        cmd=[gpg,'--no-options','--homedir','pgp','--batch','--no-tty','--pinentry-mode','loopback','--passphrase-fd','0','--no-symkey-cache','--output','restored.zip','--decrypt','input.gpg']
        subprocess.run(cmd,cwd=temp,input=(keys[key_id]+'\n').encode('ascii'),check=True)
        zpath=path/'restored.zip'
        with zpath.open('rb') as f:
            if digest(f)!=info['plain_sha256']:sys.exit('Incorrect ZIP hash')
        with zipfile.ZipFile(zpath) as z:
            members=json.loads(z.read('_CHECKSUMS.json').decode('utf8'))
            if len(members)!=info['count'] or len(z.namelist())!=len(members)+1:sys.exit('Incorrect ZIP member list')
            for fn,entry in members.items():
                with z.open(fn) as member:
                    if digest(member)!=entry['sha256']:sys.exit('Incorrect ZIP member hash')
        if args.output.exists():sys.exit('Output already exists.')
        zpath.rename(args.output)
        print(repo,len(members),'files recovered and verified.')
if __name__=='__main__':main()
