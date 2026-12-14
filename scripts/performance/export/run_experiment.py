"""Isolated Experiment 2. Creates only synthetic data under a random Compose project.
Requires Docker, a built image diagramio-multi:<tag>, and locustio/locust:2.32.10.
"""
import argparse,concurrent.futures as cf,hashlib,http.client,json,os,random,re,secrets,socket,subprocess as sp,tempfile,threading,time,uuid,urllib.request
from pathlib import Path
ROOT=Path(__file__).resolve().parents[3]
def execute(output,tag,profile=False):
 output=output.resolve();output.mkdir(parents=True,exist_ok=True)
 if output==ROOT or ROOT in output.parents:raise ValueError('Evidence must be outside the repository')
 project='trang-export-exp-'+uuid.uuid4().hex[:8]
 result={'project':project,'image_tag':tag,'result':'FAIL','faults':{}}
 stop=threading.Event();samples=[];stats=[];threads=[];statsproc=None;started=False
 def port():
  with socket.socket() as s:s.bind(('127.0.0.1',0));return s.getsockname()[1]
 def run(args,timeout=180,check=True):return sp.run(args,capture_output=True,text=True,timeout=timeout,check=check,env=cleanenv)
 cleanenv=os.environ.copy()
 variables=set(re.findall(r'\$\{([A-Z_0-9]+)',(ROOT/'deploy/multi-instance/compose.yml').read_text(encoding='utf-8')))
 for key in variables:cleanenv.pop(key,None)
 with tempfile.TemporaryDirectory(prefix='trang-export-private-') as temp:
  temp=Path(temp);secret=temp/'queue.txt';secret.write_text(secrets.token_hex(32))
  values={'POSTGRES_PASSWORD':secrets.token_hex(20),'POSTGRES_REPLICATION_PASSWORD':secrets.token_hex(20),'JWT_SECRET':secrets.token_hex(32),
    'MONITORING_SECRET_TOKEN':secrets.token_hex(32),'REDIS_QUEUE_PASSWORD_FILE':secret.as_posix(),'MINIO_ROOT_USER':'asyncbench','MINIO_ROOT_PASSWORD':secrets.token_hex(20),
    'LB_BIND_IP':'127.0.0.1','LB_PORT':str(port()),'MINIO_BIND_IP':'127.0.0.1','MINIO_PORT':str(port()),'MINIO_CONSOLE_PORT':str(port()),'MINIO_PUBLIC_HOST':'127.0.0.1',
    'APP_IMAGE_TAG':tag,'RATE_LIMIT_THROTTLING_USER_MAX':'10000','RATE_LIMIT_THROTTLING_HEAVY_MAX':'10000','EXPORT_ASYNC_CONCURRENCY':'2','EXPORT_ASYNC_MAX_ATTEMPTS':'3'}
  envfile=temp/'experiment.env';envfile.write_text('\n'.join(k+'='+v for k,v in values.items()))
  base=['docker','compose','--env-file',str(envfile),'-p',project,'-f',str(ROOT/'deploy/multi-instance/compose.yml')]
  if profile:
   overlay=temp/'profile.json';overlay.write_text(json.dumps({'services':{name:{'environment':{'JAVA_TOOL_OPTIONS':'-Xmx512m -XX:StartFlightRecording=settings=profile,filename=/tmp/export.jfr,dumponexit=true,maxsize=64m'}} for name in ['backend-command','backend-query','export-worker']}}))
   base+=['-f',str(overlay)]
  def compose(*a,timeout=180):return run(base+list(a),timeout).stdout
  def sql(query):return compose('exec','-T','postgres-primary','psql','-U','diagram','-d','diagram_multi','-tAc',query).strip()
  def api(path,method='GET',payload=None,token=None):
   conn=http.client.HTTPConnection('127.0.0.1',int(values['LB_PORT']),timeout=30)
   headers={'Content-Type':'application/json'}
   if token:headers['Authorization']='Bearer '+token
   try:
    conn.request(method,path,None if payload is None else json.dumps(payload),headers);r=conn.getresponse();data=r.read();return r.status,json.loads(data) if data else {}
   finally:conn.close()
  try:
   config=json.loads(compose('config','--format','json'));assert 'redis-queue' in config['services'] and 'redis-cache' in config['services']
   services=['postgres-primary','postgres-replica','redis-queue','redis-cache','minio','backend-command','backend-query','export-worker','nginx']
   started=True
   up=run(base+['up','-d','--wait','--wait-timeout','240',*services],timeout=300,check=False)
   (output/'startup.log').write_text(up.stdout+up.stderr,encoding='utf-8')
   if up.returncode:raise RuntimeError('Isolated Compose startup failed; see startup.log')
   email='export-'+uuid.uuid4().hex[:10]+'@example.test';password='Passw0rd!123'
   assert api('/api/v1/auth/register','POST',{'username':'exportbench','email':email,'password':password})[0]==201
   code,login=api('/api/v1/auth/login','POST',{'email':email,'password':password});assert code==200;token=login['accessToken']
   code,diagram=api('/api/v1/diagrams','POST',{'title':'Experiment 2','diagramType':'UML'},token);assert code==201;diagramid=diagram['id']
   rng=random.Random(20261214);data={'nodes':[{'id':'n1','label':''.join(rng.choices('abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789',k=1_900_000))}],'edges':[]}
   code,_=api('/api/v1/diagrams/'+diagramid,'PUT',{'title':'Experiment 2','diagramType':'UML','version':diagram['version'],'data':data},token);assert code==200
   time.sleep(2)
   result['diagram_bytes']=len(json.dumps(data,separators=(',',':')).encode());result['worker_concurrency']=2
   containers={s:compose('ps','-q',s).strip() for s in services}
   statsproc=sp.Popen(['docker','stats','--format','{{json .}}',*[containers[s] for s in ['backend-command','backend-query','export-worker','postgres-primary','postgres-replica','nginx','minio','redis-queue']]],stdout=sp.PIPE,stderr=sp.DEVNULL,text=True,env=cleanenv)
   def collect_stats():
    for line in statsproc.stdout:
     try:stats.append({'time':time.time(),**json.JSONDecoder().raw_decode(line[line.index('{'):])[0]})
     except ValueError:pass
   def collect_db():
    while not stop.is_set():
     try:
      x=json.loads(sql("SELECT json_build_object('PENDING',count(*) FILTER(WHERE status='PENDING'),'PROCESSING',count(*) FILTER(WHERE status='PROCESSING'),'COMPLETED',count(*) FILTER(WHERE status='COMPLETED'),'FAILED',count(*) FILTER(WHERE status='FAILED')) FROM export_jobs"));samples.append({'time':time.time(),**x})
     except Exception:pass
     stop.wait(.3)
   for work in [collect_stats,collect_db]:
    t=threading.Thread(target=work,daemon=True);t.start();threads.append(t)
   locustenv=temp/'locust.env';locustenv.write_text('EXPORT_BENCH_TOKEN='+token+'\nEXPORT_BENCH_DIAGRAM='+diagramid+'\nEXPORT_BENCH_TRACE=/tmp/results/request-samples.jsonl\n')
   load=run(['docker','run','--name',project+'-locust','--network',project+'_private','--env-file',str(locustenv),
     '-v',str(ROOT/'scripts/performance/export/locustfile.py')+':/mnt/locustfile.py:ro',
     'locustio/locust:2.32.10','-f','/mnt/locustfile.py','--headless','--users','104','--spawn-rate','104','--run-time','90s','--host','http://nginx','--csv','/tmp/results/locust','--csv-full-history','--only-summary'],timeout=130,check=False)
   run(['docker','cp',project+'-locust:/tmp/results/.',str(output)])
   run(['docker','rm',project+'-locust'])
   (output/'gateway.log').write_text(compose('logs','--timestamps','--no-color','nginx'),encoding='utf-8')
   (output/'locust.log').write_text(load.stdout+load.stderr,encoding='utf-8');result['locust_exit_code']=load.returncode
   deadline=time.monotonic()+120
   while time.monotonic()<deadline and int(sql("SELECT count(*) FROM export_jobs WHERE status IN ('PENDING','PROCESSING')"))>0:time.sleep(1)
   stop.set();statsproc.terminate();statsproc.wait(timeout=10)
   for t in threads:t.join(timeout=3)
   (output/'queue-samples.json').write_text(json.dumps(samples,indent=2));(output/'docker-stats.json').write_text(json.dumps(stats,indent=2))
   result['resource_samples']=len(stats)
   if not stats:raise AssertionError('No CPU/RAM samples collected')
   jobs=json.loads(sql("SELECT coalesce(json_agg(json_build_object('jobId',job_id,'status',status,'attempts',attempt_count,'createdAt',job_json->'createdAt','startedAt',job_json->'startedAt','finishedAt',job_json->'finishedAt','artifact',job_json->'artifact')),'[]') FROM export_jobs"))
   (output/'jobs.json').write_text(json.dumps(jobs,indent=2));result['snapshot_count']=int(sql('SELECT count(*) FROM export_snapshots'));result['snapshot_table_bytes']=int(sql("SELECT pg_total_relation_size('export_snapshots')"));result['jobs']=len(jobs);result['completed']=sum(j['status']=='COMPLETED' for j in jobs);result['failed']=sum(j['status']=='FAILED' for j in jobs)
   result['max_processing_sample']=max((s['PROCESSING'] for s in samples),default=0);result['max_pending_sample']=max((s['PENDING'] for s in samples),default=0)
   if jobs:
    code,job=api('/api/v1/exports/'+jobs[0]['jobId'],token=token);assert code==200 and job['status']=='COMPLETED'
    with urllib.request.urlopen(job['downloadUrl'],timeout=20) as f:download=f.read();result['download_verified_bytes']=len(download);result['download_sha256']=hashlib.sha256(download).hexdigest()
    decoded=json.loads(download)
    assert decoded['data']==data and decoded['diagramId']==diagramid
    result['download_content_verified']=True
   # Functional fault check is separate from the measured spike.
   compose('stop','redis-queue');code,job=api('/api/v1/diagrams/'+diagramid+'/exports','POST',{'format':'json'},token)
   assert code==202;result['faults']['redis_down_accepts_202']=True
   compose('start','redis-queue');deadline=time.monotonic()+60
   while time.monotonic()<deadline:
    if api('/api/v1/exports/'+job['jobId'],token=token)[1].get('status')=='COMPLETED':break
    time.sleep(.5)
   else:raise AssertionError('Outbox did not recover after Redis restart')
   result['faults']['outbox_recovered_after_redis_restart']=True
   if profile:
    compose('stop','backend-command','backend-query','export-worker',timeout=120)
    for name in ['backend-command','backend-query','export-worker']:
     run(['docker','cp',containers[name]+':/tmp/export.jfr',str(output/(name+'.jfr'))])
   result['result']='PASS' if len(jobs)==100 and result['completed']==100 and result['failed']==0 and result['max_processing_sample']<=2 and load.returncode==0 else 'FAIL'
  except Exception as e:result['reason']=type(e).__name__+': '+str(e)
  finally:
   stop.set()
   run(['docker','rm','-f',project+'-locust'],check=False)
   if statsproc and statsproc.poll() is None:statsproc.terminate()
   if started:
    logs=run(base+['logs','--no-color','--tail','150','backend-command','backend-query','export-worker'],check=False)
    (output/'application-tail.log').write_text(logs.stdout+logs.stderr,encoding='utf-8')
    assert re.fullmatch('trang-export-exp-[0-9a-f]{8}',project)
    down=run(base+['down','--volumes','--remove-orphans'],timeout=150,check=False);result['cleanup_ok']=down.returncode==0
 (output/'experiment.json').write_text(json.dumps(result,indent=2));return result
if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--output',type=Path,required=True);p.add_argument('--image-tag',required=True);p.add_argument('--profile',action='store_true');a=p.parse_args();res=execute(a.output,a.image_tag,a.profile);print(json.dumps(res,indent=2));raise SystemExit(0 if res['result']=='PASS' else 1)
