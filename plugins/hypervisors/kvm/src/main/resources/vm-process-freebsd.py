# FreeBSD
# Copyright 2026 ABLECLOUD. Apache-2.0.
import os,json,hashlib,runpy,stat,gzip,base64
c=json.loads(gzip.decompress(base64.b64decode('__CONFIG_BASE64__')))
r=dict(requestId=c['requestId'],readBundle=None,actionBundle=None,readRuntime=False,actionRuntime=False,code='TOOLS_REQUIRED')
n='process_list_freebsd.py'
p='/usr/local/libexec/ablestack/process/'+n
try:
 s=os.lstat(p)
 if stat.S_ISREG(s.st_mode) and not s.st_uid and not s.st_mode&0o022 and s.st_size<=4194304:
  d=hashlib.sha256(open(p,'rb').read()).hexdigest()
  for b in c['bundles']:
   if b['profile']=='freebsd-read' and b['sha256']=={n:d}:
    m=runpy.run_path(p)
    if m['psutil'].Process().pid==os.getpid() and m['boot_id']().startswith('freebsd:'):
     r.update(readBundle=b['id'],readRuntime=True,code='READY')
    break
except (OSError,ValueError,ImportError,KeyError):
 pass
print(json.dumps(r))
