"""Synthetic host CPU/RSS/latency benchmark; never reads real Codex data."""
import argparse, json, os, subprocess, sys, tempfile, threading, time, urllib.request
from pathlib import Path

def process_stats(pid):
    if os.name == "nt":
        # CPU seconds and working set, using PowerShell (benchmark only).
        script = f"$p=Get-Process -Id {pid}; [Console]::WriteLine(('{{0}} {{1}}' -f $p.CPU,$p.WorkingSet64))"
        out = subprocess.check_output(["powershell","-NoProfile","-Command",script], text=True)
        cpu, rss = out.strip().split()
        return float(cpu), int(rss)/2**20
    if sys.platform.startswith("linux"):
        stat = Path(f"/proc/{pid}/stat").read_text().rsplit(")",1)[1].split()
        cpu = (int(stat[11])+int(stat[12]))/os.sysconf("SC_CLK_TCK")
        rss = int(stat[21])*os.sysconf("SC_PAGE_SIZE")/2**20
        return cpu, rss
    out = subprocess.check_output(["ps","-p",str(pid),"-o","time=,rss="],text=True).split()
    fields = out[0].split(":")
    cpu = sum(float(x)*60**i for i,x in enumerate(reversed(fields)))
    return cpu, float(out[1])/1024

def emit(path, payload, row_type="event_msg"):
    with path.open("a",encoding="utf-8") as f:
        f.write(json.dumps({"type":row_type,"payload":payload})+"\n")

def run(args):
    with tempfile.TemporaryDirectory() as temp:
        base=Path(temp); home=base/"fake-codex"; root=home/"sessions/2026/12/16";root.mkdir(parents=True)
        active=[]
        for i in range(args.sessions):
            p=root/f"rollout-fixture-{i}.jsonl"
            emit(p,{"id":f"fixture-{i}","cwd":r"C:\\Users\\Fixture\\Projects\\demo"}, "session_meta")
            emit(p,{"type":"task_started" if i<args.active else "task_complete"})
            emit(p,{"type":"agent_message","message":"Synthetic progress"})
            if i<args.active: active.append(p)
            elif i>=args.recent:
                os.utime(p,(time.time()-172800,)*2)
        tokenfile=base/"token"; tokenfile.write_text("agent-watch-synthetic-benchmark-token-0000")
        cmd=[sys.executable,args.monitor,"--codex-home",str(home),"--token-file",str(tokenfile),"--port",str(args.port)]
        proc=subprocess.Popen(cmd,stdout=subprocess.DEVNULL,stderr=subprocess.PIPE)
        url=f"http://127.0.0.1:{args.port}/v1/sessions"
        headers={"Authorization":"Bearer "+tokenfile.read_text()}
        lock=threading.Lock(); counters={"requests":0,"bytes":0}; seen={}; done=threading.Event()
        def fetch(rev=None, wait=0, timeout=5):
            path=url if rev is None else url+f"?since={rev}&wait={wait}&delta=1"
            with urllib.request.urlopen(urllib.request.Request(path,headers=headers),timeout=timeout) as r:
                data=r.read(); payload=json.loads(data)
            with lock:
                counters["requests"]+=1;counters["bytes"]+=len(data)
            return payload
        try:
            for _ in range(100):
                try: payload=fetch();break
                except Exception:
                    if proc.poll() is not None: raise RuntimeError(proc.stderr.read().decode())
                    time.sleep(.1)
            else: raise RuntimeError("monitor failed to start")
            assert len(payload["sessions"]) == args.recent
            def client():
                revision=None
                cache={}
                while not done.is_set():
                    try:
                        payload=fetch(revision,10,13) if args.long_poll and revision is not None else fetch()
                        revision=payload.get("revision")
                        if "sessions" in payload:
                            cache={r["id"]:r for r in payload["sessions"]}
                        elif payload.get("delta"):
                            for key in payload.get("remove",[]): cache.pop(key,None)
                            for row in payload.get("upsert",[]): cache[row["id"]]=row
                        if args.long_poll and revision is None: raise RuntimeError("no revision in server response")
                        with lock:
                            for row in cache.values():
                                msg=row.get("message","")
                                if msg.startswith("benchmark-") and msg not in seen: seen[msg]=time.monotonic()
                        if not args.long_poll: done.wait(2)
                    except Exception as exc:
                        if not done.is_set(): print(f"client: {exc}",file=sys.stderr);done.wait(1)
            threads=[threading.Thread(target=client,daemon=True) for _ in range(args.clients)]
            for t in threads:t.start()
            time.sleep(1.2)
            results=[]
            for phase in ("idle","active"):
                with lock: before=dict(counters)
                cpu0,rss0=process_stats(proc.pid); start=time.monotonic(); samples=[rss0]; sent={}; i=0
                while time.monotonic()-start<args.seconds:
                    if phase=="active" and active:
                        msg=f"benchmark-{i}"
                        sent[msg]=time.monotonic()
                        emit(active[i%len(active)],{"type":"agent_message","message":msg,"phase":"commentary"})
                        i+=1
                    time.sleep(1)
                    samples.append(process_stats(proc.pid)[1])
                cpu1,rss1=process_stats(proc.pid); elapsed=time.monotonic()-start
                with lock:
                    after=dict(counters)
                    lags=[seen[k]-v for k,v in sent.items() if k in seen]
                results.append({"phase":phase,"seconds":round(elapsed,1),"cpu_percent_one_core":round((cpu1-cpu0)/elapsed*100,3),
                    "rss_peak_mib":round(max(samples),2),"response_count":after["requests"]-before["requests"],
                    "response_bytes":after["bytes"]-before["bytes"],"messages_seen":len(lags),
                    "messages_sent":len(sent),"latency_median_s":round(sorted(lags)[len(lags)//2],3) if lags else None})
            print(json.dumps({"sessions_on_disk":args.sessions,"recent_sessions":args.recent,"active_sessions":args.active,"clients":args.clients,
                "mode":"long_poll" if args.long_poll else "poll","results":results},indent=2))
        finally:
            done.set();proc.terminate();proc.wait(timeout=10)
if __name__=="__main__":
    p=argparse.ArgumentParser()
    p.add_argument("--monitor",default=str(Path(__file__).resolve().parents[1]/"host/monitor.py"))
    p.add_argument("--sessions",type=int,default=1000)
    p.add_argument("--recent",type=int,default=100)
    p.add_argument("--active",type=int,default=20)
    p.add_argument("--clients",type=int,default=1)
    p.add_argument("--seconds",type=float,default=15)
    p.add_argument("--port",type=int,default=18765)
    p.add_argument("--long-poll",action="store_true")
    run(p.parse_args())
