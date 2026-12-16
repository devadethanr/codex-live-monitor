"""Real emulator service CPU/PSS and HTTPS long-poll delivery benchmark.
Requires an isolated ADB emulator, benchmark APK, and generated TLS certificate.
Never run against a real phone or real Codex logs.
"""
import json, os, re, ssl, subprocess, sys, tempfile, threading, time, xml.etree.ElementTree as ET
from pathlib import Path
from http.server import ThreadingHTTPServer
ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT))
from host.monitor import Watcher,make_handler
PACKAGE="io.github.codexlivemonitor.benchmark"
PORT=18769
TOKEN="benchmark-synthetic-only-0123456789"
def adb(*args, check=True):
    result=subprocess.run(["adb",*args],text=True,capture_output=True,check=check)
    return result.stdout.strip()
def emit(path,payload,row_type="event_msg"):
    with path.open("a",encoding="utf-8") as f:
        f.write(json.dumps({"type":row_type,"payload":payload})+"\n")
def prefs():
    data=adb("shell","run-as",PACKAGE,"cat","shared_prefs/monitor.xml",check=False)
    try:
        root=ET.fromstring(data)
        return {item.get("name"):item.text or item.get("value","") for item in root}
    except ET.ParseError: return {}
def await_update(msg=None, timeout=12):
    begin=time.monotonic()
    while time.monotonic()-begin<timeout:
        p=prefs()
        if p.get("connection")=="Connected":
            rows=json.loads(p.get("sessions","[]"))
            if len(rows)==10 and (msg is None or any(r.get("message")==msg for r in rows)):
                return time.monotonic()-begin
        time.sleep(.2)
    raise RuntimeError(f"Did not observe synthetic update: {msg}")
def await_history(text, timeout=15):
    begin=time.monotonic()
    while time.monotonic()-begin<timeout:
        p=prefs()
        history=json.loads(p.get("history","[]"))
        if any(e.get("text")==text for e in history):
            return history
        time.sleep(.2)
    raise RuntimeError("Did not observe synthetic history event")
def mem_pss():
    out=adb("shell","dumpsys","meminfo",PACKAGE)
    match=re.search(r"TOTAL PSS:\s*([\d,]+)",out)
    if not match: match=re.search(r"^\s*TOTAL\s+([\d,]+)",out,re.M)
    if not match: raise RuntimeError("Could not parse dumpsys meminfo")
    return int(match.group(1).replace(",",""))/1024
def cpu_ticks():
    pid=adb("shell","pidof",PACKAGE).split()[0]
    out=adb("shell","cat",f"/proc/{pid}/stat",check=False)
    try:
        a=out.rsplit(")",1)[1].split()
        return int(a[11])+int(a[12])
    except (ValueError,IndexError): return None
def dump_cpu():
    out=adb("shell","dumpsys","cpuinfo")
    match=re.search(r"(\d+(?:\.\d+)?)%\s+\d+:"+re.escape(PACKAGE),out)
    return float(match.group(1)) if match else None
def trial(path,active,seconds=30):
    tick=cpu_ticks()
    hz=adb("shell","getconf","CLK_TCK",check=False)
    start=time.monotonic(); pss=[mem_pss()]; delays=[]
    i=0
    while time.monotonic()-start<seconds:
        if active:
            msg=f"emulator-progress-{i}"
            started=time.monotonic();emit(path,{"type":"agent_message","phase":"commentary","message":msg})
            await_update(msg);delays.append(time.monotonic()-started);i+=1
        time.sleep(2)
        pss.append(mem_pss())
    elapsed=time.monotonic()-start
    endtick=cpu_ticks()
    cpu=None if tick is None or endtick is None or not hz.isdigit() else (endtick-tick)/int(hz)/elapsed*100
    return {"phase":"active" if active else "idle","duration_s":round(elapsed,2),"peak_app_pss_mib":round(max(pss),2),
            "app_cpu_one_core_percent":None if cpu is None else round(cpu,3),
            "cpuinfo_sample_percent":dump_cpu() if cpu is None else None,
            "message_latency_median_s":round(sorted(delays)[len(delays)//2],3) if delays else None,
            "updates_verified":len(delays)}
def main():
    # Do not touch any attached physical device.
    serial=adb("get-serialno")
    if not serial.startswith("emulator-"): raise RuntimeError("Run only on a disposable emulator")
    adb("root",check=False);adb("wait-for-device")
    normal="io.github.codexlivemonitor"
    normal_apk=ROOT/"android/app/build/outputs/apk/debug/app-debug.apk"
    adb("install","-r",str(normal_apk))
    adb("shell","am","start","-W","-n",f"{normal}/io.github.codexlivemonitor.MainActivity")
    time.sleep(1)
    if not adb("shell","pidof",normal):
        raise RuntimeError("Normal APK failed to launch")
    adb("shell","am","force-stop",normal)
    apk=ROOT/"android/app/build/outputs/apk/benchmark/app-benchmark.apk"
    adb("install","-r",str(apk))
    adb("shell","pm","grant",PACKAGE,"android.permission.POST_NOTIFICATIONS")
    adb("reverse",f"tcp:{PORT}",f"tcp:{PORT}")
    with tempfile.TemporaryDirectory() as tmp:
        home=Path(tmp); root=home/"sessions/2026/12/16";root.mkdir(parents=True)
        paths=[]
        for i in range(10):
            p=root/f"rollout-fixture-{i}.jsonl";paths.append(p)
            emit(p,{"id":f"fixture-{i}","cwd":"/synthetic/project"}, "session_meta")
            emit(p,{"type":"task_started"})
        watcher=Watcher(home);watcher.scan()
        threading.Thread(target=watcher.run,daemon=True).start()
        server=ThreadingHTTPServer(("127.0.0.1",PORT),make_handler(watcher,TOKEN))
        tls=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(ROOT/"benchmarks/.generated/server.pem",ROOT/"benchmarks/.generated/server.key")
        server.socket=tls.wrap_socket(server.socket,server_side=True)
        threading.Thread(target=server.serve_forever,daemon=True).start()
        try:
            adb("shell","am","start","-W","-n",f"{PACKAGE}/io.github.codexlivemonitor.BenchmarkActivity",
                "--es","endpoint",f"https://127.0.0.1:{PORT}","--es","token",TOKEN)
            await_update(timeout=25)
            await_history("Turn started",timeout=25)
            selected=prefs().get("selected","fixture-0")
            selected_path=paths[int(selected.rsplit("-",1)[-1])]
            emit(selected_path,{"type":"exec_command_begin","command":["PRIVATE-SYNTHETIC"]})
            await_history("Running command")
            emit(selected_path,{"type":"exec_command_end","output":"PRIVATE-SYNTHETIC"})
            history=await_history("Command finished")
            assert "PRIVATE-SYNTHETIC" not in json.dumps(history)
            adb("shell","input","keyevent","KEYCODE_HOME")
            time.sleep(3)
            idle=trial(selected_path,False)
            busy=trial(selected_path,True)
            notice=adb("shell","dumpsys","notification","--noredact")
            if PACKAGE not in notice: raise RuntimeError("No monitor notification")
            result={"android_sdk":adb("shell","getprop","ro.build.version.sdk"),
                    "emulator":serial,"sessions":10,"app_foreground_ui":False,
                    "normal_apk_install_and_launch":True,"notification_observed":True,"history_and_activity_verified":True,"results":[idle,busy],
                    "notes":"AOSP emulator app process PSS; not OPPO hardware or launcher PSS. Promotion decision is OEM dependent."}
            (ROOT/"benchmarks/android-result.json").write_text(json.dumps(result,indent=2))
            print(json.dumps(result,indent=2))
        finally:
            adb("shell","am","force-stop",PACKAGE,check=False)
            adb("reverse","--remove",f"tcp:{PORT}",check=False)
            server.shutdown();server.server_close()
if __name__=="__main__":main()
