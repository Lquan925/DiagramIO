"""Static checks + isolated runtime checks. Runtime needs Docker; never uses real tokens.
Run: python scripts/nginx-log-security/verify.py --output <directory-outside-repo>
"""
import argparse, http.client, socket, traceback, json, re, shutil, subprocess, tempfile, time, uuid
from pathlib import Path
ROOT = Path(__file__).resolve().parents[2]
DEPLOY = ROOT / "deploy/multi-instance"

def static_checks():
    config = (DEPLOY / "nginx.conf").read_text(encoding="utf-8")
    proxy = (DEPLOY / "proxy-common.conf").read_text(encoding="utf-8")
    compose = (DEPLOY / "compose.yml").read_text(encoding="utf-8")
    assert "map $uri $safe_uri" in config
    fmt = re.search(r"log_format upstream (.*?);", config).group(1)
    assert "$safe_uri" in fmt and "$uri" not in fmt
    for forbidden in ("$request'", "$request ", "$request_uri", "$args", "$http_", "$cookie_"):
        assert forbidden not in fmt
    assert "error_log /dev/stderr warn;" in config
    assert re.search(r'location ~ "\^/api/v1/\(\?i:shares\).*?error_log /dev/null;',config,re.S)
    assert "include /etc/nginx/proxy-common.conf" not in config
    assert config.count("proxy_pass http://$cqrs_upstream;") == 2
    assert "proxy_pass http://diagram_backends;" in proxy
    assert "$safe_uri" not in proxy and "rewrite " not in proxy
    assert "client_max_body_size 8m;" in config and "gzip off;" in config
    # The only intended proxy-reference change is the method-selected upstream.
    proxy = proxy.replace("http://diagram_backends;", "http://$cqrs_upstream;")
    # Compare forwarding, timeouts and retry policy to the unchanged reference.
    assert config.count("\n".join("            "+line for line in proxy.splitlines())) == 2
    regex = re.compile(r"^/api/v1/shares(?:/|;|$)",re.I)
    for path in ["/api/v1/shares/TOKEN", "/api/v1/shares/TOKEN/extra", "/API/V1/SHARES/TOKEN/", "/api/v1/shares;bad/TOKEN", "/api/v1/shares"]:
        assert regex.search(path)
    assert not regex.search("/api/v1/diagrams/123")
    return {"result":"PASS", "checks":"configuration invariants, regex examples, unchanged proxy directives; NOT nginx -t"}

def runtime_result(prelocation_leak):
    # A visible token is a failed security requirement, never an acceptable scoped pass.
    return "FAIL_PRELOCATION_LEAK" if prelocation_leak else "PASS_SCOPED"


def runtime(output):
    docker = shutil.which("docker")
    if not docker:
        return {"result":"NOT_RUN", "reason":"Docker executable not found; nginx -t/runtime not verified"}
    def run(*args, check=True, timeout=120):
        return subprocess.run([docker,*args],capture_output=True,text=True,check=check,timeout=timeout)
    try:
        info = run("info",check=False,timeout=20)
    except subprocess.TimeoutExpired:
        return {"result":"NOT_RUN","reason":"Docker daemon info timed out after 20 seconds"}
    if info.returncode: return {"result":"NOT_RUN","reason":"Docker daemon unavailable", "detail":info.stderr}
    tag = "diagramio-log-test-"+uuid.uuid4().hex[:10]
    network = tag+"-net"; backend=tag+"-backend"; nginx=tag+"-nginx"
    created=[];network_created=False
    image_match=re.search(r"image: (nginx:[^\s]+)",(DEPLOY/"compose.yml").read_text(encoding="utf-8"))
    image=image_match.group(1)
    with tempfile.TemporaryDirectory(prefix="diagramio-log-fixture-") as temp:
        temp=Path(temp)
        config=(DEPLOY/"nginx.conf").read_text(encoding="utf-8").replace("proxy_read_timeout 60s", "proxy_read_timeout 1s")
        # Only shorten fixture timeout; production routing and log directives are unchanged.
        proxy=(DEPLOY/"proxy-common.conf").read_text(encoding="utf-8").replace("proxy_read_timeout 60s", "proxy_read_timeout 1s")
        (temp/"nginx.conf").write_text(config);(temp/"proxy-common.conf").write_text(proxy)
        try:
            run("network","create",network);network_created=True
            run("run","-d","--name",backend,"--network",network,"--network-alias","backend-command","--network-alias","backend-query",
                "-v",str(Path(__file__).with_name("backend.py"))+":/fixture/backend.py:ro", "python:3.12-alpine","python","/fixture/backend.py")
            created.append(backend)
            mounts=["-v",str(temp/"nginx.conf")+":/etc/nginx/nginx.conf:ro","-v",str(temp/"proxy-common.conf")+":/etc/nginx/proxy-common.conf:ro"]
            tested=run("run","--rm","--network",network,*mounts,image,"nginx","-t")
            (output/"nginx-test.txt").write_text(tested.stdout+tested.stderr)
            version=run("run","--rm",image,"nginx","-v")
            run("run","-d","--name",nginx,"--network",network,"-p","127.0.0.1::80",*mounts,image)
            created.append(nginx)
            port=int(run("port",nginx,"80/tcp").stdout.strip().split(":")[-1])
            def request(path,method="GET",body=None,headers=None):
                c=http.client.HTTPConnection("127.0.0.1",port,timeout=8)
                try:
                    c.request(method,path,body,headers or {})
                    response=c.getresponse();return response.status,response.read().decode(errors="replace")
                finally:c.close()
            for attempt in range(40):
                try:
                    if request("/api/v1/health")[0]==200:break
                except OSError:pass
                time.sleep(.25)
            else:raise AssertionError("isolated fixture did not become ready")
            marker="SYNTHETIC_"+uuid.uuid4().hex
            headers={"Authorization":"Bearer "+marker,"X-Share-Token":marker,"Cookie":"session="+marker,"Referer":"https://invalid.example/"+marker}
            rows=[]
            for name,path,status in [
                ("ordinary", "/api/v1/diagrams/public?probe="+marker,200),
                ("share", "/api/v1/shares/"+marker,200),
                ("trailing", "/api/v1/shares/"+marker+"/",200),
                ("extra", "/api/v1/shares/"+marker+"/extra",200),
                ("encoded", "/api/v1/%73hares/"+marker,200),
                ("missing", "/api/v1/shares/"+marker+"?mode=missing&probe="+marker,404),
                ("timeout", "/api/v1/shares/"+marker+"?mode=timeout",504)]:
                actual,body=request(path,headers=headers);assert actual==status,(name,actual)
                if name=="share":assert json.loads(body)["path"]==path
                rows.append({"case":name,"status":actual})
            status,_=request("/api/v1/shares/"+marker,"POST",headers={"Content-Length":str(8*1024*1024+1)})
            assert status==413, ("body-header-rejected", status);rows.append({"case":"body-header-rejected","status":status})
            run("stop",backend)
            status,_=request("/api/v1/shares/"+marker);assert status in (502, 504), ("backend-unavailable", status)
            rows.append({"case":"backend-unavailable","status":status})
            time.sleep(.2)
            logs=run("logs",nginx)
            (output/"access.log").write_text(logs.stdout);(output/"error.log").write_text(logs.stderr)
            assert marker not in logs.stdout and marker not in logs.stderr
            assert "/api/v1/shares/[REDACTED]" in logs.stdout
            assert 'GET /api/v1/diagrams/public"' in logs.stdout
            for field in ("status=", "upstream=", "upstream_status=", "time="):assert field in logs.stdout
            # Verify non-share errors still reach stderr: suppression is location-scoped.
            request("/api/v1/diagrams/public")
            time.sleep(.2);control=run("logs",nginx)
            assert any(message in control.stderr for message in ("connect() failed", "no live upstreams", "upstream timed out")), control.stderr
            (output/"error-with-control.log").write_text(control.stderr)
            # Observe, do not hide or treat as protected, errors before location selection.
            with socket.create_connection(("127.0.0.1",port),timeout=5) as raw:
                raw.sendall(("GET /api/v1/shares/"+marker+" HTTP/1.1\r\nHost: localhost\r\nBad Header: invalid\r\n\r\n").encode())
                raw.recv(4096)
            time.sleep(.2)
            prelocation = run("logs",nginx)
            (output/"prelocation-error.log").write_text(prelocation.stderr)
            prelocation_leak = marker in prelocation.stderr
            return {"result":runtime_result(prelocation_leak), "prelocation_marker_in_error_log":prelocation_leak, "image":image,"version":version.stderr.strip(),"cases":rows,
                "limits":"post-location tested paths only; pre-location malformed requests and unrelated log sinks not proven safe"}
        finally:
            for name in reversed(created):run("rm","-f",name,check=False)
            if network_created:run("network","rm",network,check=False)

if __name__=="__main__":
    parser=argparse.ArgumentParser();parser.add_argument("--output",required=True);args=parser.parse_args()
    output=Path(args.output).resolve()
    if output==ROOT or ROOT in output.parents:raise SystemExit("Evidence output must be outside repository")
    output.mkdir(parents=True,exist_ok=True)
    result={"static":static_checks()}
    try:result["runtime"]=runtime(output)
    except Exception as error:
        (output/"failure-traceback.txt").write_text(traceback.format_exc())
        result["runtime"]={"result":"FAIL","reason":repr(error)}
    (output/"results.json").write_text(json.dumps(result,ensure_ascii=False,indent=2))
    print(json.dumps(result,ensure_ascii=False,indent=2))
    raise SystemExit(0 if result["runtime"]["result"]=="PASS_SCOPED" else 2)
