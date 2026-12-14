"""100 simultaneous export creators + 4 readers. Synthetic env token only, never printed."""
import os,time,json,gevent
from gevent.event import Event
from locust import HttpUser,task,between,events
release=Event()
trace_rows=[]
# Keep request callbacks non-blocking: never open a Windows bind mount per response.
os.makedirs('/tmp/results',exist_ok=True)
@events.request.add_listener
def trace(request_type,name,response_time,response_length,response=None,exception=None,start_time=None,**kwargs):
    path=os.environ.get('EXPORT_BENCH_TRACE')
    if path:
        row={'start':start_time or time.time()-response_time/1000,'name':name,'latency_ms':response_time,
             'status':getattr(response,'status_code',0),'error':exception is not None}
        trace_rows.append(row)
@events.test_stop.add_listener
def flush_trace(**kwargs):
    path=os.environ.get('EXPORT_BENCH_TRACE')
    if path:
        with open(path,'w',encoding='utf-8') as f:
            for row in trace_rows:f.write(json.dumps(row)+'\n')
@events.spawning_complete.add_listener
def ready(**kwargs):
    gevent.spawn_later(10,release.set)  # Ten seconds of read-only baseline before the spike.
class ExportSpike(HttpUser):
    fixed_count=100
    wait_time=between(.5,.5)
    def on_start(self):
        self.client.headers['Authorization']='Bearer '+os.environ['EXPORT_BENCH_TOKEN']
        self.job=None;self.sent=False;self.done=False;release.wait()
    @task
    def export_once(self):
        if not self.sent:
            self.sent=True
            with self.client.post('/api/v1/diagrams/'+os.environ['EXPORT_BENCH_DIAGRAM']+'/exports',json={'format':'json'},name='POST export spike',catch_response=True) as r:
                if r.status_code==202:self.job=r.json()['jobId']
                else:r.failure('expected 202');self.done=True
        elif self.job and not self.done:
            with self.client.get('/api/v1/exports/'+self.job,name='GET export status',catch_response=True) as r:
                if r.status_code==200 and r.json()['status'] in ('COMPLETED','FAILED'):
                    self.done=True
                    if r.json()['status']=='FAILED':r.failure('job failed')
class Reader(HttpUser):
    fixed_count=4
    wait_time=between(.2,.2)
    def on_start(self):self.client.headers['Authorization']='Bearer '+os.environ['EXPORT_BENCH_TOKEN']
    @task
    def read(self):self.client.get('/api/v1/diagrams?size=10',name='GET listing during export')
