"""Isolated Gatekeeper runtime verifier; requires Docker and Python cryptography.
Never starts the application stack or reads a real private env file.
"""
import argparse, datetime, hashlib, http.client, json, os, shutil, ssl, subprocess, tempfile, time, uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
DEPLOY = ROOT / 'deploy/multi-instance'

BACKEND = '''from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
class Handler(BaseHTTPRequestHandler):
 def log_message(self,*args): pass
 def serve(self):
  n=int(self.headers.get('Content-Length','0')); self.rfile.read(n)
  status=404 if self.path.endswith('/missing') else 200
  data=json.dumps({'path':self.path,'method':self.command,'bytes':n,'proto':self.headers.get('X-Forwarded-Proto')}).encode()
  self.send_response(status)
  self.send_header('Content-Length',str(len(data)))
  self.send_header('X-Content-Type-Options','invalid-upstream')
  self.send_header('X-Frame-Options','SAMEORIGIN')
  self.send_header('Strict-Transport-Security','max-age=1')
  self.send_header('Access-Control-Allow-Origin','http://localhost:3000')
  self.end_headers()
  if self.command!='HEAD': self.wfile.write(data)
 do_GET=do_POST=do_PUT=do_PATCH=do_DELETE=do_OPTIONS=do_HEAD=serve
ThreadingHTTPServer(('0.0.0.0',8080),Handler).serve_forever()
'''

def verify(output):
    output.mkdir(parents=True, exist_ok=True)
    result={'cases': [], 'runtime': 'NOT_RUN', 'fixture': 'synthetic Python backends, not Spring Boot/PostgreSQL'}
    docker=shutil.which('docker')
    if not docker:
        result['reason']='Docker CLI missing'; return result
    def run(*args, check=True, timeout=120):
        return subprocess.run([docker,*args],capture_output=True,text=True,check=check,timeout=timeout)
    def passed(name, detail): result['cases'].append({'case':name,'result':'PASS','detail':detail})
    try:
        info=run('info','--format','{{.ServerVersion}}',check=False,timeout=20)
        if info.returncode:
            result['reason']='Docker daemon unavailable'; return result
        result['docker']=info.stdout.strip()
        # No real env file is read; explicit synthetic interpolation inputs are supplied.
        with tempfile.TemporaryDirectory(prefix='diagramio-gatekeeper-') as tmp:
            tmp=Path(tmp)
            (tmp/'backend.py').write_text(BACKEND,encoding='utf-8')
            from cryptography import x509
            from cryptography.hazmat.primitives import hashes, serialization
            from cryptography.hazmat.primitives.asymmetric import rsa
            from cryptography.x509.oid import NameOID
            key=rsa.generate_private_key(public_exponent=65537,key_size=2048)
            name=x509.Name([x509.NameAttribute(NameOID.COMMON_NAME,'localhost')])
            now=datetime.datetime.now(datetime.timezone.utc)
            cert=(x509.CertificateBuilder().subject_name(name).issuer_name(name).public_key(key.public_key())
                  .serial_number(x509.random_serial_number()).not_valid_before(now-datetime.timedelta(minutes=1))
                  .not_valid_after(now+datetime.timedelta(days=1))
                  .add_extension(x509.SubjectAlternativeName([x509.DNSName('localhost')]),critical=False)
                  .sign(key,hashes.SHA256()))
            (tmp/'cert.pem').write_bytes(cert.public_bytes(serialization.Encoding.PEM))
            (tmp/'key.pem').write_bytes(key.private_bytes(serialization.Encoding.PEM,serialization.PrivateFormat.PKCS8,serialization.NoEncryption()))
            (tmp/'queue-secret.txt').write_text('a'*64,encoding='utf-8')
            env=os.environ.copy(); env['POSTGRES_REPLICATION_PASSWORD']='synthetic-replication-password'
            env['REDIS_QUEUE_PASSWORD_FILE']=str(tmp/'queue-secret.txt')
            env.update(MINIO_ROOT_USER='synthetic-test',MINIO_ROOT_PASSWORD='synthetic-minio-password',POSTGRES_PASSWORD='synthetic-only',JWT_SECRET='synthetic-test-secret-not-a-real-token',MONITORING_SECRET_TOKEN='synthetic-monitoring',TLS_CERT_FILE=str(tmp/'cert.pem'),TLS_KEY_FILE=str(tmp/'key.pem'))
            for tls in (False,True):
                args=[docker,'compose','--env-file',os.devnull,'-f',str(DEPLOY/'compose.yml')]
                if tls: args+=['-f',str(DEPLOY/'compose.tls.yml')]
                args+=['config','--format','json']
                completed=subprocess.run(args,env=env,capture_output=True,text=True,check=True)
                model=json.loads(completed.stdout)
                assert model['networks']['private']['internal'] is True
                for service in ('backend-command','backend-query','postgres-primary','postgres-replica','redis-queue'):
                    assert not model['services'][service].get('ports'),service
                    assert set(model['services'][service]['networks'])=={'private'}
                nginx=model['services']['nginx']
                assert set(nginx['networks'])=={'edge','private'}
                assert not nginx.get('environment'), 'Nginx must not receive application secrets'
                passed('compose-tls' if tls else 'compose-http','effective config valid; private/internal; no backend/DB ports; no nginx env')
            config=(DEPLOY/'nginx.conf').read_text(encoding='utf-8')
            assert 'client_max_body_size 8m;' in config
            for line in config.splitlines():
                if line.strip().startswith('proxy_next_upstream '): assert 'non_idempotent' not in line
            passed('body-and-replay-config','8 MiB raw cap retained; no non_idempotent replay opt-in')
            tag='diagramio-gatekeeper-'+uuid.uuid4().hex[:10]
            net=tag+'-net'; backend=tag+'-backend'; gateway=tag+'-nginx'
            created=[]; network_created=False
            try:
                run('network','create','--internal',net); network_created=True
                run('run','-d','--name',backend,'--network',net,'--network-alias','backend-command','--network-alias','backend-query',
                    '-v',str(tmp/'backend.py')+':/fixture/backend.py:ro','python:3.12-alpine','python','/fixture/backend.py')
                created.append(backend)
                # A separate edge network permits loopback-published test ports.
                edge=tag+'-edge';run('network','create',edge)
                mounts=['-v',str(DEPLOY/'nginx.conf')+':/etc/nginx/nginx.conf:ro',
                        '-v',str(DEPLOY/'nginx-tls.conf')+':/etc/nginx/gatekeeper-tls/listener.conf:ro',
                        '-v',str(tmp/'cert.pem')+':/etc/nginx/tls/fullchain.pem:ro',
                        '-v',str(tmp/'key.pem')+':/etc/nginx/tls/privkey.pem:ro']
                tested=run('run','--rm','--network',net,*mounts,'nginx:1.28-alpine','nginx','-t')
                (output/'nginx-test.txt').write_text(tested.stdout+tested.stderr,encoding='utf-8')
                passed('nginx-t','production config plus optional TLS listener accepted')
                run('create','--name',gateway,'--network',edge,'-p','127.0.0.1::80','-p','127.0.0.1::443',*mounts,'nginx:1.28-alpine')
                created.append(gateway);run('network','connect',net,gateway);run('start',gateway)
                port=int(run('port',gateway,'80/tcp').stdout.strip().split(':')[-1])
                tlsport=int(run('port',gateway,'443/tcp').stdout.strip().split(':')[-1])
                context=ssl.create_default_context(cafile=str(tmp/'cert.pem'))
                def request(path,method='GET',body=None,headers=None,tls=False):
                    c=http.client.HTTPSConnection('localhost',tlsport,context=context,timeout=15) if tls else http.client.HTTPConnection('127.0.0.1',port,timeout=15)
                    try:
                        c.request(method,path,body,headers or {})
                        r=c.getresponse(); data=r.read(); return r.status,r.getheaders(),data
                    finally: c.close()
                for _ in range(100):
                    try:
                        if request('/api/v1/health')[0]==200:break
                    except OSError:pass
                    time.sleep(.25)
                else: raise AssertionError('Fixture did not become ready')
                def check(name,path,expected,**kwargs):
                    status,headers,data=request(path,**kwargs)
                    assert status in (expected if isinstance(expected,tuple) else (expected,)),(name,status,expected)
                    for key,value in [('x-content-type-options','nosniff'),('x-frame-options','DENY')]:
                        assert [v for k,v in headers if k.lower()==key]==[value],(name,key,headers)
                    hsts=[v for k,v in headers if k.lower()=='strict-transport-security']
                    assert hsts==(['max-age=31536000'] if kwargs.get('tls') else []),(name,hsts)
                    passed(name,{'status':status,'headers':'single nosniff/DENY; correct HSTS'})
                    return data
                for path,expected in [('/api/v1/health',200),('/api/v1/',200),('/api/v1',404),('/api/v10/health',404),('/',404),('/swagger-ui/index.html',404),('/actuator',404),('/actuator/health',404),('/ACTUATOR/prometheus',404),('/API/V1/shares/test',404),('/api/v1/../outside',404),('/api/v1/%2e%2e/actuator',404),('/api//v1/health',200),('/api/v1/%68ealth',200),('/api/v1/missing',404),('/api/v1/shares/test',200),('/api/v1/SHARES/test',200)]:
                    check('HTTP '+path,path,expected)
                for method in ['POST','PUT','PATCH','DELETE','OPTIONS','HEAD']:
                    data=check(method,'/api/v1/probe',200,method=method,body='{}' if method!='HEAD' else None)
                    if data: assert json.loads(data)['method']==method
                data=check('spoof-forwarded-proto','/api/v1/probe',200,headers={'X-Forwarded-Proto':'https'})
                assert json.loads(data)['proto']=='http'
                check('body-envelope-over-2MiB','/api/v1/probe',200,method='POST',body=b'a'*(2*1024*1024+512))
                check('body-over-8MiB','/api/v1/probe',413,method='POST',headers={'Content-Length':str(8*1024*1024+1)})
                for path,status in [('/api/v1/health',200),('/outside',404),('/api/v1/missing',404)]:
                    check('HTTPS '+path,path,status,tls=True)
                check('HTTPS body-over-8MiB','/api/v1/probe',413,method='POST',headers={'Content-Length':str(8*1024*1024+1)},tls=True)
                # Monitoring bypasses Gateway only on private network.
                direct=run('exec',backend,'python','-c',"import urllib.request; print(urllib.request.urlopen('http://backend-command:8080/actuator/prometheus').status)")
                assert direct.stdout.strip()=='200'
                passed('private-monitoring-path','synthetic internal actuator reachable; Gateway blocks actuator; real Prometheus not tested')
                run('stop',backend)
                check('upstream-unavailable','/api/v1/probe',(502,504))
                check('HTTPS upstream-unavailable','/api/v1/probe',(502,504),tls=True)
                logs=run('logs',gateway)
                (output/'gateway-access.log').write_text(logs.stdout,encoding='utf-8')
                (output/'gateway-error.log').write_text(logs.stderr,encoding='utf-8')
                result['runtime']='PASS'
            finally:
                for name in reversed(created):
                    diagnostic=run('logs',name,check=False)
                    (output/(name+'-diagnostic.log')).write_text(diagnostic.stdout+diagnostic.stderr,encoding='utf-8')
                    run('rm','-f',name,check=False)
                if network_created:run('network','rm',net,check=False)
                if 'edge' in locals():run('network','rm',edge,check=False)
    except Exception as exc:
        result['runtime']='FAIL';result['reason']=str(exc)
    return result

if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('--output',required=True);args=parser.parse_args()
    output=Path(args.output).resolve()
    if output==ROOT or ROOT in output.parents:raise SystemExit('Output must be outside repository')
    result=verify(output)
    (output/'results.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps(result,ensure_ascii=False,indent=2))
    raise SystemExit(0 if result['runtime']=='PASS' else 2)
