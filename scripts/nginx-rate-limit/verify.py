"""Counter-backed isolated edge rate-limit checks. Docker + cryptography required."""
import argparse, concurrent.futures, datetime, hashlib, http.client, json, math, re, os, shutil, ssl, subprocess, tempfile, time, uuid
from pathlib import Path
ROOT=Path(__file__).resolve().parents[2]
DEPLOY=ROOT/'deploy/multi-instance'
BACKEND='''from http.server import BaseHTTPRequestHandler,ThreadingHTTPServer
import json,threading,hashlib
records=[];lock=threading.Lock()
class Server(ThreadingHTTPServer): request_queue_size=128
class Handler(BaseHTTPRequestHandler):
 def log_message(self,*args):pass
 def serve(self):
  if self.path=='/api/v1/test/counter':
   with lock: data=json.dumps(records).encode()
  else:
   body=self.rfile.read(int(self.headers.get('Content-Length','0')))
   record={'id':self.headers.get('X-Fixture-Id'),'method':self.command,'path':self.path,'body':hashlib.sha256(body).hexdigest(),'authorization':self.headers.get('Authorization'),'share':self.headers.get('X-Share-Token'),'xff':self.headers.get('X-Forwarded-For'),'real':self.headers.get('X-Real-IP')}
   with lock: records.append(record)
   data=json.dumps(record).encode()
  self.send_response(200);self.send_header('Content-Length',str(len(data)))
  self.send_header('Access-Control-Allow-Origin','http://localhost:3000')
  self.send_header('Access-Control-Allow-Methods','GET,POST,OPTIONS');self.end_headers()
  if self.command!='HEAD':self.wfile.write(data)
 do_GET=do_POST=do_PUT=do_PATCH=do_DELETE=do_OPTIONS=do_HEAD=serve
Server(('0.0.0.0',8080),Handler).serve_forever()
'''

def verify(output):
    output.mkdir(parents=True,exist_ok=True)
    result={'runtime':'NOT_RUN','cases':[],'batches':[],'fixture':'synthetic backend; two workers; production rate/burst/maps unchanged'}
    docker=shutil.which('docker')
    if not docker:result['reason']='Docker CLI missing';return result
    def run(*args,check=True,timeout=120):
        return subprocess.run([docker,*args],capture_output=True,text=True,check=check,timeout=timeout)
    def passed(name,detail):result['cases'].append({'case':name,'result':'PASS','detail':detail})
    created=[];networks=[]
    try:
        info=run('info','--format','{{.ServerVersion}}',check=False,timeout=20)
        if info.returncode:result['reason']='Docker unavailable';return result
        result['docker']=info.stdout.strip()
        source=(DEPLOY/'nginx.conf').read_text(encoding='utf-8')
        assert 'rate=5r/s;' in source and 'burst=10 nodelay;' in source
        assert 'set_real_ip_from' not in source and '$http_x_forwarded_for' not in source
        assert 'limit_req_status 429;' in source
        passed('production-policy','5r/s, burst10 nodelay; direct-peer key; 429; no real_ip override')
        with tempfile.TemporaryDirectory(prefix='diagramio-rate-limit-') as temp:
            temp=Path(temp)
            # Force two workers solely to exercise shared-zone behavior in this fixture.
            (temp/'nginx.conf').write_text(source.replace('worker_processes auto;','worker_processes 2;',1),encoding='utf-8')
            (temp/'backend.py').write_text(BACKEND,encoding='utf-8')
            from cryptography import x509
            from cryptography.hazmat.primitives import hashes,serialization
            from cryptography.hazmat.primitives.asymmetric import rsa
            from cryptography.x509.oid import NameOID
            key=rsa.generate_private_key(public_exponent=65537,key_size=2048)
            name=x509.Name([x509.NameAttribute(NameOID.COMMON_NAME,'localhost')])
            now=datetime.datetime.now(datetime.timezone.utc)
            cert=(x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
                  .serial_number(x509.random_serial_number()).not_valid_before(now-datetime.timedelta(minutes=1))
                  .not_valid_after(now+datetime.timedelta(days=1))
                  .add_extension(x509.SubjectAlternativeName([x509.DNSName('localhost')]),False).sign(key,hashes.SHA256()))
            (temp/'cert.pem').write_bytes(cert.public_bytes(serialization.Encoding.PEM))
            (temp/'key.pem').write_bytes(key.private_bytes(serialization.Encoding.PEM,serialization.PrivateFormat.PKCS8,serialization.NoEncryption()))
            tag='diagramio-rate-limit-'+uuid.uuid4().hex[:10];backend=tag+'-backend';gateway=tag+'-nginx'
            private=tag+'-private';edge=tag+'-edge'
            for net in [private,edge]:
                run('network','create',*(['--internal'] if net==private else []),net);networks.append(net)
            run('run','-d','--name',backend,'--network',private,'--network-alias','backend-command','--network-alias','backend-query',
                '-v',str(temp/'backend.py')+':/fixture/backend.py:ro','python:3.12-alpine','python','/fixture/backend.py');created.append(backend)
            mounts=['-v',str(temp/'nginx.conf')+':/etc/nginx/nginx.conf:ro','-v',str(DEPLOY/'nginx-tls.conf')+':/etc/nginx/gatekeeper-tls/listener.conf:ro',
                    '-v',str(temp/'cert.pem')+':/etc/nginx/tls/fullchain.pem:ro','-v',str(temp/'key.pem')+':/etc/nginx/tls/privkey.pem:ro']
            tested=run('run','--rm','--network',private,*mounts,'nginx:1.28-alpine','nginx','-t')
            (output/'nginx-test.txt').write_text(tested.stdout+tested.stderr,encoding='utf-8');passed('nginx-t','fixture changes only worker_processes auto -> 2')
            run('create','--name',gateway,'--network',edge,'-p','127.0.0.1::80','-p','127.0.0.1::443',*mounts,'nginx:1.28-alpine');created.append(gateway)
            run('network','connect',private,gateway);run('start',gateway)
            port=int(run('port',gateway,'80/tcp').stdout.strip().split(':')[-1]);tlsport=int(run('port',gateway,'443/tcp').stdout.strip().split(':')[-1])
            ctx=ssl.create_default_context(cafile=str(temp/'cert.pem'))
            def request(path,method='POST',body=b'{}',headers=None,tls=False):
                identity=uuid.uuid4().hex
                hs={'X-Fixture-Id':identity,**(headers or {})}
                c=http.client.HTTPSConnection('localhost',tlsport,context=ctx,timeout=15) if tls else http.client.HTTPConnection('127.0.0.1',port,timeout=15)
                try:
                    c.request(method,path,body,hs);r=c.getresponse();data=r.read();rh=r.getheaders()
                    for name,value in [('x-content-type-options','nosniff'),('x-frame-options','DENY')]:
                        assert [v for k,v in rh if k.lower()==name]==[value],(name,rh)
                    assert [v for k,v in rh if k.lower()=='strict-transport-security']==(['max-age=31536000'] if tls else [])
                    return {'id':identity,'status':r.status,'data':data,'headers':dict(rh)}
                finally:c.close()
            def counter():return json.loads(request('/api/v1/test/counter',method='GET',body=None)['data'])
            for _ in range(100):
                try:
                    if request('/api/v1/health',method='GET')['status']==200:break
                except OSError:pass
                time.sleep(.25)
            else:raise AssertionError('Fixture not ready')
            workers=run('exec',gateway,'sh','-c',"ps | grep '[n]ginx: worker process'").stdout
            assert len(workers.strip().splitlines())==2,workers
            (output/'workers.txt').write_text(workers,encoding='utf-8');passed('two-workers','two real workers share auth_per_ip zone')
            def batch(name,path,n,**kwargs):
                before=counter();start=time.monotonic()
                with concurrent.futures.ThreadPoolExecutor(max_workers=16) as pool:
                    rows=list(pool.map(lambda i:request(path,**kwargs),range(n)))
                elapsed=time.monotonic()-start;after=counter()
                accepted={r['id'] for r in rows if r['status']==200};rejected={r['id'] for r in rows if r['status']==429}
                assert len(accepted)+len(rejected)==n,[(r['status']) for r in rows]
                new=after[len(before):];upstream_ids={r['id'] for r in new}
                assert upstream_ids==accepted,(name,len(new),len(accepted))
                assert not rejected & upstream_ids
                row={'name':name,'sent':n,'accepted':len(accepted),'rejected':len(rejected),'backend_delta':len(new),'seconds':round(elapsed,4),'rejected_ids_absent_upstream':True}
                result['batches'].append(row)
                return rows,row
            # Preserve original request on an accepted call; never use real credentials.
            payload='{"username":"synthetic","password":"synthetic-only"}'.encode()
            marker='SYNTHETIC_'+uuid.uuid4().hex
            response=request('/api/v1/auth/login?fixture=echo',body=payload,headers={'Authorization':'Bearer '+marker,'X-Share-Token':marker,'X-Forwarded-For':'198.51.100.8','X-Real-IP':'203.0.113.8'})
            assert response['status']==200;echo=json.loads(response['data'])
            assert echo['path']=='/api/v1/auth/login?fixture=echo' and echo['method']=='POST'
            assert echo['body']==hashlib.sha256(payload).hexdigest() and echo['authorization']=='Bearer '+marker and echo['share']==marker
            assert echo['xff']!='198.51.100.8' and echo['real']!='203.0.113.8'
            passed('accepted-request-integrity','method/path/query/body hash/auth/share preserved; IP headers overwritten')
            time.sleep(.3)
            assert request('/api/v1/auth/register')['status']==200
            passed('below-rate','requests spaced 300ms succeed at 5r/s')
            time.sleep(2.6)
            rows,b=batch('immediate-burst','/api/v1/auth/login',8)
            assert b['accepted']==8,(b,'8 fits initial + burst10 budget')
            passed('burst-nodelay',b)
            rows,b=batch('flood-http','/api/v1/auth/login',96)
            assert b['rejected']>0 and b['accepted']<=11+math.ceil(5*b['seconds']),b
            passed('flood-429-no-upstream',b)
            # Drain as little as possible: TLS and spoofing follow a saturated HTTP key.
            rows,b=batch('flood-https','/api/v1/auth/login',48,tls=True)
            assert b['rejected']>0,b
            passed('https-429-headers-hsts',b)
            before=counter();spoof=[]
            start=time.monotonic()
            with concurrent.futures.ThreadPoolExecutor(max_workers=16) as pool:
                spoof=list(pool.map(lambda i:request('/api/v1/auth/login',headers={'X-Forwarded-For':'198.51.100.'+str(i+1),'X-Real-IP':'203.0.113.'+str(i+1)}),range(48)))
            elapsed=time.monotonic()-start;after=counter();accepted={r['id'] for r in spoof if r['status']==200};rejected={r['id'] for r in spoof if r['status']==429}
            assert rejected and len(accepted)+len(rejected)==48
            assert {r['id'] for r in after[len(before):]}==accepted
            assert len(accepted)<=11+math.ceil(5*elapsed)
            passed('spoofed-ip-cannot-bypass',{'sent':48,'accepted':len(accepted),'rejected':len(rejected),'backend_delta':len(after)-len(before)})
            # All exempt paths must pass while the auth budget is depleted.
            for path in ['/api/v1/health','/api/v1/diagrams/public','/api/v1/authentication']:
                rows,b=batch('unrelated '+path,path,24)
                assert b['accepted']==24,b
            passed('unrelated-routes-unlimited','24 requests each to health/diagrams/authentication pass')
            rows,b=batch('preflight-under-load','/api/v1/auth/login',24,method='OPTIONS',headers={'Origin':'http://localhost:3000','Access-Control-Request-Method':'POST'})
            assert b['accepted']==24
            assert all(r['headers'].get('Access-Control-Allow-Origin')=='http://localhost:3000' for r in rows)
            passed('options-bypasses-and-cors-preserved',b)
            time.sleep(2.6)
            # First POST after a full drain proves recovery; OPTIONS do not spend fresh budget.
            rows,b=batch('options-fresh-budget','/api/v1/auth/login',24,method='OPTIONS')
            assert b['accepted']==24
            rows,b=batch('recovered-burst','/api/v1/auth/login',11)
            assert b['accepted']==11,b
            passed('recovery-and-options-do-not-consume',b)
            # Each family is independently flooded after draining so all must reject.
            for path in ['/api/v1/auth','/api/v1/auth/','/api/v1/AUTH/login','/api/v1/%61uth/login','/api//v1/auth/login','/api/v1/auth;fixture/login','/api/v1/x/../auth/login']:
                time.sleep(2.6)
                rows,b=batch('boundary '+path,path,48)
                assert b['rejected']>0 and b['accepted']<=11+math.ceil(5*b['seconds']),b
                passed('scoped '+path,b)
            response=request('/API/V1/auth/login')
            assert response['status']==404
            passed('uppercase-prefix-blocked','404 at Gatekeeper; not forwarded')
            allrecords=counter()
            (output/'backend-records.json').write_text(json.dumps(allrecords,indent=2),encoding='utf-8')
            logs=run('logs',gateway)
            assert marker not in logs.stdout and marker not in logs.stderr
            access=logs.stdout.splitlines()
            rejects=[line for line in access if 'status=429 ' in line]
            assert rejects and all('upstream=-' in line and 'limit=REJECTED' in line for line in rejects)
            passed('gateway-log-corroboration',{'429_lines':len(rejects),'all_no_upstream':True,'all_limit_rejected':True,'synthetic_credentials_absent':True})
            result['runtime']='PASS'
    except Exception as exc:
        result['runtime']='FAIL';result['reason']=str(exc)
    finally:
        for name in reversed(created):
            diagnostic=run('logs',name,check=False)
            (output/(name+'-diagnostic.log')).write_text(diagnostic.stdout+diagnostic.stderr,encoding='utf-8')
            run('rm','-f',name,check=False)
        for net in reversed(networks):run('network','rm',net,check=False)
    return result

if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('--output',required=True);args=parser.parse_args()
    output=Path(args.output).resolve()
    if output==ROOT or ROOT in output.parents:raise SystemExit('Output must be outside repository')
    result=verify(output)
    (output/'results.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps(result,ensure_ascii=False,indent=2))
    raise SystemExit(0 if result['runtime']=='PASS' else 2)
