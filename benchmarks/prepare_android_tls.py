"""Generate ephemeral benchmark-only TLS certs. No real user data or keys."""
import subprocess
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
OUT=ROOT/"benchmarks/.generated"
RAW=ROOT/"android/app/src/benchmark/res/raw"
OUT.mkdir(parents=True,exist_ok=True); RAW.mkdir(parents=True,exist_ok=True)
def run(*args):
    subprocess.run(["openssl",*args],check=True,stdout=subprocess.DEVNULL,stderr=subprocess.DEVNULL)
run("req","-x509","-newkey","rsa:2048","-nodes","-keyout",str(OUT/"ca.key"),
    "-out",str(RAW/"benchmark_ca.pem"),"-days","1","-subj","/CN=AgentWatch benchmark ephemeral CA",
    "-addext","basicConstraints=critical,CA:TRUE")
run("req","-newkey","rsa:2048","-nodes","-keyout",str(OUT/"server.key"),
    "-out",str(OUT/"server.csr"),"-subj","/CN=127.0.0.1")
ext=OUT/"server.ext"
ext.write_text("subjectAltName=IP:127.0.0.1\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\n")
run("x509","-req","-in",str(OUT/"server.csr"),"-CA",str(RAW/"benchmark_ca.pem"),
    "-CAkey",str(OUT/"ca.key"),"-CAserial",str(OUT/"ca.srl"),"-CAcreateserial","-out",str(OUT/"server.pem"),
    "-days","1","-extfile",str(ext))
print("Generated ephemeral TLS certificate for the emulator-only APK.")
