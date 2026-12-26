# FreeBSD
# Copyright 2026 ABLECLOUD. Apache-2.0.
import os,json,hashlib,runpy,stat,gzip,base64
c=json.loads(gzip.decompress(base64.b64decode('__CONFIG_BASE64__')))
r=dict(requestId=c['requestId'],readBundle=None,actionBundle=None,readRuntime=False,actionRuntime=False,code='TOOLS_REQUIRED')
for k,t in [('read','list'),('action','action')]:
 n='process_'+t+'_freebsd.py'
 p='/usr/local/libexec/ablestack/process/'+n
 try:
  s=os.lstat(p)
  if not stat.S_ISREG(s.st_mode) or s.st_uid or s.st_mode&0o022 or s.st_size>4194304:break
  d=hashlib.sha256(open(p,'rb').read()).hexdigest()
  b=next(b for b in c['bundles'] if b['profile']=='freebsd-'+k and b['sha256']=={n:d})
  m=runpy.run_path(p)
  if not m['psutil'].Process().pid==os.getpid():break
  if k=='read' and not m['boot_id']().startswith('freebsd:'):break
  if k=='action' and not all(hasattr(m['LIB'],x) for x in ('pdfork','pdkill')):break
  r[k+'Bundle']=b['id']
  r[k+'Runtime']=True
  r['code']='READY'
 except (OSError,ValueError,ImportError,KeyError,StopIteration):
  break
print(json.dumps(r))
