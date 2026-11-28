import os, pathlib, tempfile, subprocess, socket, json, time, signal, sys
base=pathlib.Path(os.environ['BALLOON_QA_DIR'])
pg=pathlib.Path(os.environ['BALLOON_POSTGRES_BIN'])
root=pathlib.Path(tempfile.mkdtemp(prefix='balloon-runtime-',dir=base))
def port():
 s=socket.socket(); s.bind(('127.0.0.1',0)); p=s.getsockname()[1];s.close();return p
p=port(); http=port(); env={'PATH':'/usr/bin:/bin','HOME':str(root),'TMPDIR':str(root),'LANG':'en_US.UTF-8'}
def run(args):return subprocess.run([str(x) for x in args],env=env,cwd=root,check=True,capture_output=True,text=True)
java=None
try:
 run([pg/'initdb','-D',root/'data','-U','balloon_test','-A','trust','--encoding=UTF8','--locale=C'])
 run([pg/'pg_ctl','-D',root/'data','-l',root/'postgres.log','-o',f'-h 127.0.0.1 -p {p} -k {root}','start','-w'])
 for name in ['balloon_registry','balloon_data']:run([pg/'createdb','-h','127.0.0.1','-p',p,'-U','balloon_test',name])
 args={ 'spring.profiles.active':'test', 'server.address':'127.0.0.1','server.port':http,'server.ssl.enabled':'false',
 'spring.datasource.hikari.driverClassName':'org.postgresql.Driver','spring.datasource.hikari.jdbcUrl':f'jdbc:postgresql://127.0.0.1:{p}/balloon_registry',
 'spring.datasource.hikari.username':'balloon_test','spring.datasource.hikari.password':'balloon_test',
 'fineract.tenant.host':'127.0.0.1','fineract.tenant.port':p,'fineract.tenant.username':'balloon_test','fineract.tenant.password':'balloon_test','fineract.tenant.name':'balloon_data',
 'fineract.tenant.identifier':'balloon_test','fineract.tenant.timezone':'America/El_Salvador','fineract.tenant.description':'Isolated synthetic balloon verification',
 'fineract.tenant.master-password':'balloon_test','fineract.mode.batch-worker-enabled':'true','fineract.mode.batch-manager-enabled':'true',
 'fineract.job.loan-cob-enabled':'true','fineract.job.journal-entry-aggregation.enabled':'false','fineract.remote-job-message-handler.spring-events.enabled':'false',
 'fineract.content.filesystem.rootFolder':str(root/'files'),'spring.quartz.auto-startup':'false','spring.jmx.enabled':'false','management.tracing.enabled':'false','spring.main.banner-mode':'off'}
 log=open(base/'runtime.log','w')
 java=subprocess.Popen([os.environ['BALLOON_JAVA'],'-Xmx2g','-cp',(base/'runtime-classpath.txt').read_text(),'org.apache.fineract.ServerApplication']+['--'+k+'='+str(v) for k,v in args.items()],env=env,cwd=root,stdout=log,stderr=subprocess.STDOUT)
 (base/'runtime-state.json').write_text(json.dumps({'root':str(root),'port':http,'pgport':p,'pid':java.pid}))
 print(f'Isolated runtime launching on loopback port {http}; PostgreSQL {p}',flush=True)
 while java.poll() is None and not (base/'runtime-stop').exists():time.sleep(1)
 print('Runtime exited or cleanup requested',flush=True)
finally:
 if java and java.poll() is None:
  java.terminate()
  try:java.wait(timeout=30)
  except subprocess.TimeoutExpired:java.kill();java.wait()
 try:run([pg/'pg_ctl','-D',root/'data','stop','-m','fast','-w'])
 except Exception:pass
 print('Private PostgreSQL stopped; synthetic artifacts at '+str(root),flush=True)
