"""Isolated Compose Redis Streams verifier; Python stdlib + Docker CLI."""
import argparse,json,os,shutil,subprocess,tempfile,time,uuid
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
def verify(out):
 out.mkdir(parents=True,exist_ok=True)
 result={'result':'NOT_RUN','cases':[],'limits':'graceful restart/recreate only; not crash/power-loss durability'}
 docker=shutil.which('docker')
 if not docker:result['reason']='Docker CLI missing';return result
 def run(args,check=True,timeout=120):
  return subprocess.run([docker,*args],capture_output=True,text=True,check=check,timeout=timeout)
 def passed(name,detail):result['cases'].append({'case':name,'result':'PASS','detail':detail})
 started=False;consumer=None
 with tempfile.TemporaryDirectory(prefix='diagramio-queue-') as temp:
  secretfile=Path(temp)/'secret.txt';secretfile.write_text('a'*64)
  envfile=Path(temp)/'synthetic.env';envfile.write_text('REDIS_QUEUE_PASSWORD_FILE='+secretfile.as_posix()+'\n'+'MINIO_ROOT_USER=synthetic-test\nMINIO_ROOT_PASSWORD=synthetic-minio-password\nPOSTGRES_REPLICATION_PASSWORD=synthetic-replication-only\nPOSTGRES_PASSWORD=synthetic-only\nJWT_SECRET=synthetic-only-not-a-real-secret\nMONITORING_SECRET_TOKEN=synthetic-only\n')
  project='diagramio-queue-test-'+uuid.uuid4().hex[:10]
  base=['compose','--env-file',str(envfile),'-p',project,'-f',str(ROOT/'deploy/multi-instance/compose.yml')]
  try:
   info=run(['info','--format','{{.ServerVersion}}'],False,20)
   if info.returncode:result['reason']='Docker Engine unavailable';return result
   result['docker']=info.stdout.strip();result['project']=project
   model=json.loads(run(base+['config','--format','json']).stdout)
   spec=model['services']['redis-queue']
   assert not spec.get('ports') and set(spec['networks'])=={'private'}
   assert model['networks']['private']['internal'] is True
   assert spec['image']=='redis:7.4.2-alpine'
   assert not model['services']['nginx'].get('environment')
   passed('compose-policy','pinned image, private/internal only, no ports or nginx credentials')
   started=True;run(base+['up','-d','--no-deps','redis-queue'],timeout=180)
   def cid():return run(base+['ps','-q','redis-queue']).stdout.strip()
   def healthy():
    deadline=time.monotonic()+65
    while time.monotonic()<deadline:
     data=json.loads(run(['inspect',cid()]).stdout)[0]
     if data['State'].get('Health',{}).get('Status')=='healthy':return data
     time.sleep(.5)
    raise AssertionError('Redis did not become healthy within 65s')
   data=healthy();assert not data['HostConfig'].get('PortBindings')
   assert set(data['NetworkSettings']['Networks'])=={project+'_private'}
   volume=next(m['Name'] for m in data['Mounts'] if m['Destination']=='/data')
   result['image_id']=data['Image'];result['volume']=volume
   passed('runtime-health-isolation','healthy; no host bindings; only private network; persistent named volume')
   def cli(*args):
    raw=run(['exec',cid(),'sh','-c','REDISCLI_AUTH=$(cat /run/secrets/redis_queue_password); export REDISCLI_AUTH; exec redis-cli --json "$@"','fixture',*map(str,args)],timeout=15).stdout.strip()
    value=json.loads(raw)
    return value
   unauth=run(['exec',cid(),'redis-cli','PING']).stdout
   assert 'NOAUTH' in unauth
   passed('authentication','unauthenticated PING rejected; authenticated health and commands succeed')
   assert cli('PING')=='PONG'
   settings=cli('CONFIG','GET','appendonly','appendfsync','maxmemory-policy','maxmemory')
   if isinstance(settings,list):settings=dict(zip(settings[::2],settings[1::2]))
   assert settings['appendonly']=='yes' and settings['appendfsync']=='everysec' and settings['maxmemory-policy']=='noeviction'
   passed('persistence-config',settings)
   stream='diagramio:queue:exports:v1';group='export-workers-v1'
   assert cli('XGROUP','CREATE',stream,group,'0','MKSTREAM')=='OK'
   duplicate=run(['exec',cid(),'sh','-c','REDISCLI_AUTH=$(cat /run/secrets/redis_queue_password); export REDISCLI_AUTH; exec redis-cli "$@"','fixture','XGROUP','CREATE',stream,group,'0','MKSTREAM']).stdout.strip()
   assert duplicate.startswith('BUSYGROUP'),duplicate
   passed('idempotent-group-create','first OK; repeat only BUSYGROUP tolerated')
   payload={'schemaVersion':'1','jobId':str(uuid.uuid4()),'diagramId':str(uuid.uuid4()),'snapshotRef':'synthetic-snapshot-1'}
   fields=[item for pair in payload.items() for item in pair]
   def pending():return cli('XPENDING',stream,group)[0]
   def entry_fields(entry):
    v=entry[1];return v if isinstance(v,dict) else dict(zip(v[::2],v[1::2]))
   mid=cli('XADD',stream,'*',*fields)
   read=cli('XREADGROUP','GROUP',group,'probe-'+uuid.uuid4().hex,'COUNT','1','STREAMS',stream,'>')
   # Redis --json returns a stream-keyed object for XREADGROUP.
   entries=read[stream] if isinstance(read,dict) else read[0][1]
   assert entries[0][0]==mid and entry_fields(entries[0])==payload
   assert pending()==1
   assert cli('XACK',stream,group,mid)==1 and pending()==0
   passed('roundtrip-pending-ack','all message fields equal; PEL 1 before ACK, 0 after ACK')
   abandoned=cli('XADD',stream,'*',*fields)
   consumer=project+'-consumer';name='probe-'+uuid.uuid4().hex
   # Real disposable process reads then sleeps without ACK; remove it to model consumer death.
   run(['run','-d','--name',consumer,'--label','diagramio.queue-test='+project,'--network',project+'_private','-v',str(secretfile)+':/run/secrets/redis_queue_password:ro',spec['image'],'sh','-c',
        'REDISCLI_AUTH=$(cat /run/secrets/redis_queue_password); export REDISCLI_AUTH; redis-cli -h redis-queue XREADGROUP GROUP "$1" "$2" COUNT 1 STREAMS "$3" ">"; exec sleep 300','fixture',group,name,stream])
   deadline=time.monotonic()+20
   while pending()!=1:
    assert time.monotonic()<deadline,'consumer delivery timeout';time.sleep(.2)
   run(['rm','-f',consumer]);consumer=None
   time.sleep(.25)
   claimed=cli('XAUTOCLAIM',stream,group,'reclaimer-'+uuid.uuid4().hex,'200','0-0','COUNT','10')
   assert claimed[1][0][0]==abandoned and pending()==1
   assert cli('XACK',stream,group,abandoned)==1 and pending()==0
   passed('consumer-death-reclaim','consumer container killed without ACK; XAUTOCLAIM transfers entry, then ACK')
   pelid=cli('XADD',stream,'*',*fields)
   cli('XREADGROUP','GROUP',group,'before-restart-'+uuid.uuid4().hex,'COUNT','1','STREAMS',stream,'>')
   freshid=cli('XADD',stream,'*',*fields)
   assert pending()==1
   for mode in ('restart','recreate'):
    old=cid()
    if mode=='restart':run(base+['restart','redis-queue'])
    else:run(base+['up','-d','--no-deps','--force-recreate','redis-queue'])
    data=healthy()
    assert next(m['Name'] for m in data['Mounts'] if m['Destination']=='/data')==volume
    if mode=='recreate':assert cid()!=old
    assert pending()==1
    ids=[entry[0] for entry in cli('XRANGE',stream,'-','+')]
    assert pelid in ids and freshid in ids
    passed('redis-'+mode+'-volume-durability','unread entry + pending entry/group survive graceful '+mode+' on same volume')
   newread=cli('XREADGROUP','GROUP',group,'after-recreate-'+uuid.uuid4().hex,'COUNT','1','STREAMS',stream,'>')
   entries=newread[stream] if isinstance(newread,dict) else newread[0][1]
   assert entries[0][0]==freshid
   time.sleep(.25)
   claimed=cli('XAUTOCLAIM',stream,group,'final-'+uuid.uuid4().hex,'200','0-0','COUNT','10')
   assert {e[0] for e in claimed[1]}=={pelid,freshid}
   assert cli('XACK',stream,group,pelid,freshid)==2 and pending()==0
   passed('post-redis-recovery','read previously unread message; reclaim both pending entries; ACK to PEL 0')
   result['result']='PASS'
  except Exception as exc:
   result['result']='FAIL';result['reason']=str(exc)
  finally:
   if consumer:
    consumerlog=run(['logs',consumer],False)
    (out/'consumer.log').write_text(consumerlog.stdout+consumerlog.stderr,encoding='utf-8')
    run(['rm','-f',consumer],False)
   if started:
    log=run(base+['logs','--no-color','redis-queue'],False)
    (out/'redis.log').write_text(log.stdout+log.stderr,encoding='utf-8')
    # Only random project resources; never use down -v on the user's deployment.
    run(base+['down','--timeout','15'],False)
    volumes=run(['volume','ls','-q','--filter','label=com.docker.compose.project='+project]).stdout.splitlines()
    for vol in volumes:
     labels=json.loads(run(['volume','inspect',vol]).stdout)[0].get('Labels',{})
     assert labels.get('com.docker.compose.project')==project
     run(['volume','rm',vol])
 return result

if __name__=='__main__':
 p=argparse.ArgumentParser();p.add_argument('--output',required=True);args=p.parse_args()
 out=Path(args.output).resolve()
 if out==ROOT or ROOT in out.parents:raise SystemExit('Evidence must be outside repo')
 r=verify(out);(out/'results.json').write_text(json.dumps(r,ensure_ascii=False,indent=2),encoding='utf-8');print(json.dumps(r,ensure_ascii=False,indent=2))
 raise SystemExit({'PASS':0,'FAIL':1,'NOT_RUN':2}[r['result']])
