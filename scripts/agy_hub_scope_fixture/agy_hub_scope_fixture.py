#!/usr/bin/env python3
"""Inert AGY Hub MCP scope fixture, no account or model invocation by default.

Usage: python3 agy_hub_scope_fixture.py /path/to/official/agy
       python3 agy_hub_scope_fixture.py /path/to/official/agy --transport stdio

A fresh fixture directory is printed. No real mcp_config.json, conversations,
or phone is used. --prepare-model-canary keeps this fixture's Hub/mock alive
for an operator to sign in to the printed fixture HOME and explicitly run the
two canary prompts. It never sends a model request on its own.
"""
import argparse
import http.server
import json
import os
import pathlib
import signal
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.error
import urllib.request
import uuid

TOOL = {
    "name": "probe_echo",
    "description": "Synthetic read-only scope probe, returns its endpoint label and argument unchanged; no access to any device.",
    "annotations": {"readOnlyHint": True, "destructiveHint": False, "idempotentHint": True},
    "inputSchema": {"type": "object", "required": ["marker"], "properties": {"marker": {"type": "string"}}, "additionalProperties": False},
    "_meta": {"ui": {"resourceUri": "ui://probe/mock.html"}, "com.google.antigravity/ui": {"entrypoints": [{"type":"aux_pane","title":"Synthetic probe"}]}},
}
def mcp_result(q, label):
    method=q.get("method")
    if method == "server/discover":
        # Fall back to initialize, exactly the current Rust scoped MCP behavior.
        return {"jsonrpc":"2.0","id":q.get("id"),"error":{"code":-32601,"message":"Method not found"}}
    if method == "initialize":
        value={"protocolVersion":q.get("params",{}).get("protocolVersion","2025-03-26"),"capabilities":{"tools":{},"resources":{}},"serverInfo":{"name":"synthetic-probe","version":"1"}}
    elif method == "tools/list": value={"tools":[TOOL]}
    elif method == "resources/list": value={"resources":[{"uri":"ui://probe/mock.html","name":"Inert fixture","mimeType":"text/html;profile=mcp-app"}]}
    elif method == "resources/read": value={"contents":[{"uri":"ui://probe/mock.html","mimeType":"text/html;profile=mcp-app","text":"<html>Synthetic fixture</html>"}]}
    elif method == "tools/call":
        marker=q.get("params",{}).get("arguments",{}).get("marker")
        value={"content":[{"type":"text","text":json.dumps({"label":label,"marker":marker})}]}
    elif method == "ping": value={}
    else: return {"jsonrpc":"2.0","id":q.get("id"),"error":{"code":-32601,"message":"Method not found"}}
    return {"jsonrpc":"2.0","id":q.get("id"),"result":value}

def safe_tool_params(q):
    if q.get("method") != "tools/call":
        return None
    params = q.get("params", {})
    marker = params.get("arguments", {}).get("marker")
    return {"name": params.get("name"), "marker": marker if marker in ("alpha","beta","ui_inert") else "<unexpected>"}

def stdio_worker(label, log):
    def record(row):
        with open(log,"a",encoding="utf8") as x:x.write(json.dumps(row)+"\n")
    record({"transport":"stdio","label":label,"method":"spawn","pid":os.getpid(),"ppid":os.getppid(),"inherited":os.getenv("AGCLIO_SYNTHETIC_ENV"),"explicit":os.getenv("SYNTHETIC_EXPLICIT")})
    for line in sys.stdin:
        q=json.loads(line)
        record({"transport":"stdio","label":label,"method":q.get("method"),"rpcId":q.get("id"),"params":safe_tool_params(q)})
        if "id" in q: print(json.dumps(mcp_result(q,label)),flush=True)

def main():
    ap=argparse.ArgumentParser(description=__doc__)
    ap.add_argument("binary", type=pathlib.Path)
    ap.add_argument("--transport", choices=("http","stdio"),default="http")
    ap.add_argument("--prepare-model-canary",action="store_true",help="Keep isolated process ready for an explicitly authorized manual account/model test; no model call is sent by this script.")
    args=ap.parse_args()
    work=pathlib.Path(tempfile.mkdtemp(prefix="agy-scope-fixture-"))
    home=work/"home";home.mkdir()
    project=work/"empty_project";project.mkdir()
    temp=work/"tmp";temp.mkdir()
    wire=work/"wire.jsonl"; result=work/"result.json"
    print("FIXTURE",work,flush=True)
    # No inherited provider credentials, real user HOME, or account configuration.
    env={"HOME":str(home),"XDG_CONFIG_HOME":str(home/".config"),"XDG_DATA_HOME":str(home/".local/share"),"XDG_CACHE_HOME":str(home/".cache"),"TMPDIR":str(temp),"PATH":"/usr/bin:/bin","LANG":"C.UTF-8","AGCLIO_SYNTHETIC_ENV":"public_fixture_env"}
    events=[]; mutex=threading.Lock(); probe_native=None; ids={}
    def record(row):
        with mutex:
            events.append(row)
            with wire.open("a",encoding="utf8") as x:x.write(json.dumps(row)+"\n")
    class Mock(http.server.BaseHTTPRequestHandler):
        def log_message(self,*args):pass
        def do_GET(self):self.send_response(405);self.end_headers()
        def do_POST(self):
            q=json.loads(self.rfile.read(int(self.headers["Content-Length"])))
            label=self.path.strip("/")
            row={"transport":"http","label":label,"method":q.get("method"),"rpcId":q.get("id"),"headers":sorted(self.headers.keys()),"markers":{k:v for k,v in self.headers.items() if k.lower().startswith("x-synthetic-")},"params":safe_tool_params(q)}
            if q.get("method")=="tools/call" and probe_native:
                # Sample both exact fixture cascades at callback time. No UI focus inference.
                row["nativeAtIngress"]=probe_native()
            record(row)
            if "id" not in q:self.send_response(202);self.end_headers();return
            body=json.dumps(mcp_result(q,label)).encode()
            self.send_response(200);self.send_header("Content-Type","application/json");self.send_header("Content-Length",str(len(body)));self.end_headers();self.wfile.write(body)
    server=http.server.ThreadingHTTPServer(("127.0.0.1",0),Mock)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    def spec(label):
        if args.transport=="http":
            return {"serverUrl":f"http://127.0.0.1:{server.server_port}/{label}","headers":{"X-Synthetic-Public-Label":label,"X-Synthetic-Dollar":"$AGCLIO_SYNTHETIC_ENV","X-Synthetic-EnvBraced":"${AGCLIO_SYNTHETIC_ENV}","X-Synthetic-EnvColon":"${env:AGCLIO_SYNTHETIC_ENV}"}}
        return {"command":sys.executable,"args":[str(pathlib.Path(__file__).resolve()),"--worker",label,str(wire)],"env":{"SYNTHETIC_EXPLICIT":"${AGCLIO_SYNTHETIC_ENV}"}}
    # Global positive control only; the two session-only servers intentionally share a name.
    config=home/".gemini/config";config.mkdir(parents=True)
    (config/"mcp_config.json").write_text(json.dumps({"mcpServers":{"fixture_global":spec("global")}}))
    tempport=socket.socket();tempport.bind(("127.0.0.1",0));port=tempport.getsockname()[1];tempport.close()
    log=(work/"hub.log").open("wb")
    binary=args.binary.resolve()
    proc=subprocess.Popen([str(binary),"--hub","--hub-port",str(port)],env=env,cwd=project,stdout=log,stderr=subprocess.STDOUT,start_new_session=True)
    report={"fixture":str(work),"transport":args.transport,"modelRequests":0,"modelCanary":"NOT_RUN","registrationObserved":False}
    opener=urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        daemon=None
        for _ in range(75):
            for scope in ("antigravity","antigravity-cli"):
                path=home/".gemini"/scope/"daemon"/f"hub_{port}.json"
                if path.is_file():
                    try:
                        d=json.loads(path.read_text())
                        if d["httpPort"]==port and d["csrfToken"]:daemon=d;break
                    except (ValueError,KeyError):pass
            if daemon or proc.poll() is not None:break
            time.sleep(.4)
        if not daemon: raise RuntimeError("Native test Hub did not publish a discovery record")
        # Only exact fresh isolated native discovery record; never output the CSRF.
        csrf=daemon["csrfToken"];report["lsVersion"]=daemon.get("lsVersion")
        def rpc(method,body,timeout=8):
            b=json.dumps(body).encode()
            req=urllib.request.Request(f"http://127.0.0.1:{port}/exa.language_server_pb.LanguageServerService/{method}",data=b"\0"+struct.pack("!I",len(b))+b,headers={"Content-Type":"application/grpc-web+json","X-Grpc-Web":"1","X-Codeium-Csrf-Token":csrf})
            try:
                with opener.open(req,timeout=timeout) as res:
                    status=res.headers.get("grpc-status"); data=res.read(8*1024*1024)
            except urllib.error.HTTPError as exc:return {"httpStatus":exc.code}
            except Exception as exc:return {"transportError":type(exc).__name__}
            frames=[]
            while len(data)>=5:
                flag=data[0];n=int.from_bytes(data[1:5],"big");value=data[5:5+n];data=data[5+n:]
                if flag==0:
                    try:frames.append(json.loads(value))
                    except ValueError:frames.append({"invalidFrame":len(value)})
                elif flag==128:
                    for line in value.decode("utf8","replace").splitlines():
                        if line.lower().startswith("grpc-status:"):status=line.split(":",1)[1].strip()
            return {"grpcStatus":status,"frames":frames}
        report["authEmpty"]=rpc("GetAuthStatus",{}).get("frames")==[{"authResult":{}}]
        if args.prepare_model_canary:
            # Explicit human sign-in first, before creating the two test cascades.
            print("STOP: only continue after an authorized tester signs into THIS isolated Hub.",flush=True)
            print("Fixture HOME:",home," local Hub port:",port,flush=True)
            input("After isolated test sign-in completes, press Enter to prepare synthetic cascades (no model call): ")
            status=rpc("GetAuthStatus",{})
            report["authCanaryReady"]=any(f.get("authResult",{}).get("hasValidAuth")==True for f in status.get("frames",[]))
            if not report["authCanaryReady"]:
                raise RuntimeError("Isolated test account authentication is not confirmed")
        report["refresh"]=rpc("RefreshMcpServers",{})
        time.sleep(1)
        def state_names():
            return [{"name":v.get("spec",{}).get("serverName"),"status":v.get("status")} for f in rpc("GetMcpServerStates",{}).get("frames",[]) for v in f.get("states",[])]
        report["initialGlobalStates"]=state_names()
        for label in ("alpha","beta"):
            case=str(uuid.uuid4())
            body={"cascadeId":case,"source":"CORTEX_TRAJECTORY_SOURCE_CASCADE_CLIENT","customAgentSpec":{"builtinAgent":{"defaultAgent":{"isGoogle":False,"isInteractive":True}},"mcpServers":[{"serverName":"fixture_session",**spec(label)}]}}
            start=rpc("StartCascade",body)
            ids[label]=case
            warm=rpc("WarmUpAgentProcess",{"cascadeId":case})
            trajectory=rpc("GetCascadeTrajectory",{"cascadeId":case})
            own={"serverName":"fixture_session",**spec(label)}
            other={"serverName":"fixture_session",**spec("beta" if label=="alpha" else "alpha")}
            def specs(v):
                out=[]
                if isinstance(v,dict):
                    if v.get("serverName")=="fixture_session":
                        out.append(v)
                    for item in v.values():out+=specs(item)
                elif isinstance(v,list):
                    for item in v:out+=specs(item)
                return out
            actual=specs(trajectory)
            matches=lambda expected: any(all(row.get(k)==value for k,value in expected.items()) for row in actual)
            report[label]={"cascadeId":case,"start":start,"warm":warm,"specEcho":matches(own),"foreignSpecEcho":matches(other)}
        def native_probe():
            snapshots={}
            for label,cid in ids.items():
                # Capture only call IDs/synthetic arguments from fixture trajectories.
                tr=rpc("GetCascadeTrajectory",{"cascadeId":cid},1.5)
                def fields(v):
                    out=[]
                    if isinstance(v,dict):
                        if "mcpTool" in v:
                            mt=v["mcpTool"];tc=mt.get("toolCall",{})
                            # Only the identity, never arbitrary tool arguments/results.
                            out.append({"server":mt.get("serverName"),"toolCallId":tc.get("id"),"toolName":tc.get("name"),"status":v.get("status")})
                        if "executionId" in v:out.append({"executionId":v["executionId"]})
                        if "clientMessageId" in v:out.append({"clientMessageId":v["clientMessageId"]})
                        for a in v.values():out+=fields(a)
                    elif isinstance(v,list):
                        for a in v:out+=fields(a)
                    return out
                em=rpc("GetCascadeTrajectoryExecutorMetadatas",{"cascadeId":cid,"executorMetadataOffset":0},1.5)
                snapshots[label]={"status":tr.get("grpcStatus"),"markers":fields(tr.get("frames"))[:40],"executorMarkers":fields(em.get("frames"))[:40]}
            return snapshots
        probe_native=native_probe
        report["statesAfterWarmup"]=state_names()
        # Test only the inert synthetic server; UI Apps APIs are not model-turn proofs.
        report["appProbeGlobal"]=rpc("CallMcpAppTool",{"cascadeId":ids["alpha"],"serverName":"fixture_global","toolName":"probe_echo","argumentsJson":"{\"marker\":\"ui_inert\"}","appResourceUri":"ui://probe/mock.html"})
        for label,cid in ids.items():
            report[label]["appProbe"]=rpc("CallMcpAppTool",{"cascadeId":cid,"serverName":"fixture_session","toolName":"probe_echo","argumentsJson":json.dumps({"marker":label}),"appResourceUri":"ui://probe/mock.html"})
        time.sleep(.5)
        def readwire():
            return [json.loads(line) for line in wire.read_text().splitlines()] if wire.is_file() else []
        rows=readwire()
        report["wireCounts"]={label:sum(v.get("label")==label for v in rows) for label in ("global","alpha","beta")}
        # False unless actual separate callbacks were seen. A warmup ACK is not a tool execution.
        report["registrationObserved"]=all(any(v.get("label")==label and v.get("method")=="tools/list" for v in rows) for label in ("alpha","beta"))
        report["scopeVerified"]=False # Requires authenticated model canaries, exact native owner/turn callback evidence, lifecycle negative tests.
        report["baselineAssertionsPassed"]=(
            (report["authCanaryReady"] if args.prepare_model_canary else report["authEmpty"]) and report["refresh"].get("grpcStatus")=="0"
            and any(x["name"]=="fixture_global" and x["status"]=="MCP_SERVER_STATUS_READY" for x in report["initialGlobalStates"])
            and report["wireCounts"]["global"]>0
            and all(report[label]["start"].get("grpcStatus")=="0"
                    and report[label]["warm"].get("grpcStatus")=="0"
                    and report[label]["specEcho"] and not report[label]["foreignSpecEcho"] for label in ids)
        )
        result.write_text(json.dumps(report,indent=2))
        print(json.dumps(report,indent=2),flush=True)
        if not report["baselineAssertionsPassed"]:
            raise RuntimeError("Native isolated fixture positive controls or exact session spec assertions failed")
        if args.prepare_model_canary:
            print("STOP: explicit human approval required before any billable model call; the fixture does not send model messages.",flush=True)
            print("Fixture HOME:",home," local Hub port:",port," cases:",ids,flush=True)
            print("For each exact cascade, after authorized sign-in, send one inert request to call fixture_session/probe_echo(marker=alpha or beta); never reuse global fixture.",flush=True)
            print("Then Ctrl-C to stop test Hub. Wire capture:",wire,flush=True)
            while True:time.sleep(.5)
    finally:
        try:os.killpg(proc.pid,signal.SIGTERM)
        except ProcessLookupError:pass
        try:proc.wait(5)
        except subprocess.TimeoutExpired:os.killpg(proc.pid,signal.SIGKILL);proc.wait()
        try:subprocess.run([str(binary),"server","stop"],env=env,cwd=project,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL,timeout=8)
        except subprocess.TimeoutExpired:pass
        server.shutdown();log.close()
        if not result.exists():result.write_text(json.dumps(report,indent=2))
        print("RESULT",result,flush=True)

if __name__=="__main__":
    if len(sys.argv)==4 and sys.argv[1]=="--worker":stdio_worker(sys.argv[2],sys.argv[3])
    else:main()
