import json
import tempfile
import time
import unittest
import threading
import urllib.request
import urllib.error
from pathlib import Path
from http.server import ThreadingHTTPServer
from host.monitor import Watcher, make_handler, token_at, default_codex_home, open_read

class MonitorTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.home = Path(self.tmp.name)
        self.path = self.home / "sessions/2026/12/16/rollout-demo.jsonl"
        self.path.parent.mkdir(parents=True)
        self.w = Watcher(self.home)
        self.append("session_meta", {"id":"demo","cwd":"/private/demo"})
    def tearDown(self):
        self.tmp.cleanup()
    def append(self, typ, payload):
        with self.path.open("a") as f:
            f.write(json.dumps({"type":typ,"payload":payload})+"\n")
    def row(self):
        self.w.scan()
        return self.w.snapshot["sessions"][0]
    def test_lifecycle(self):
        self.append("event_msg", {"type":"task_started"})
        self.append("event_msg", {"type":"agent_message","message":"Tests running","phase":"commentary"})
        self.assertEqual(self.row()["status"], "working")
        self.assertEqual(self.row()["message"], "Tests running")
        self.append("event_msg", {"type":"task_complete","last_agent_message":"Done"})
        self.assertEqual(self.row()["status"], "completed")
        self.assertEqual(self.row()["message"], "Done")
    def test_only_assistant_text(self):
        self.append("response_item", {"type":"message","role":"user","content":[{"type":"input_text","text":"SECRET"}]})
        self.append("response_item", {"type":"reasoning","summary":["SECRET"]})
        self.append("event_msg", {"type":"exec_command_end","output":"SECRET"})
        self.assertNotIn("SECRET", json.dumps(self.row()))
        self.assertNotIn("/private", json.dumps(self.row()))
    def test_partial_line(self):
        with self.path.open("a") as f:
            f.write('{"type":"event_msg","payload":{"type":"task_started"')
        self.assertEqual(self.row()["status"], "unknown")
        with self.path.open("a") as f:
            f.write("}}\n")
        self.assertEqual(self.row()["status"], "working")
    def test_index_and_hide(self):
        (self.home/"session_index.jsonl").write_text('{"id":"demo","thread_name":"Test session"}\n')
        self.assertEqual(self.row()["title"], "Test session")
        self.w.preview = False
        self.assertEqual(self.row()["title"], "Codex session")
    def test_multi_and_stale(self):
        self.append("event_msg", {"type":"task_started"})
        other = self.path.with_name("rollout-other.jsonl")
        other.write_text('{"type":"session_meta","payload":{"id":"other"}}\n{"type":"event_msg","payload":{"type":"task_started"}}\n')
        self.w.scan()
        self.assertEqual(len(self.w.snapshot["sessions"]), 2)
        self.w.stale = -1
        self.w.scan()
        self.assertTrue(all(r["status"]=="stale" for r in self.w.snapshot["sessions"]))
    def test_windows_default_home(self):
        profile = str(self.home/"example-windows-user")
        self.assertEqual(default_codex_home({"USERPROFILE":profile},"nt"),Path(profile)/".codex")
        self.assertEqual(default_codex_home({"USERPROFILE":profile,"CODEX_HOME":str(self.home)},"nt"),self.home)
    def test_windows_rollout_while_appending(self):
        with open_read(self.path) as reader:
            self.append("event_msg", {"type":"task_started"})
            self.assertIn(b"task_started", reader.read())
        self.assertEqual(self.row()["fallback"] if "fallback" in self.row() else self.row()["title"], "demo")
    def test_native_desktop_rollout_fixture(self):
        desktop=self.path.with_name("rollout-desktop.jsonl")
        desktop.write_text(json.dumps({"type":"session_meta","payload":{"id":"desktop-thread","cwd":r"C:\Users\Fixture\project","source":"desktop"}})+"\n"+
                           json.dumps({"type":"event_msg","payload":{"type":"task_started"}})+"\n"+
                           json.dumps({"type":"response_item","payload":{"type":"message","role":"assistant","phase":"commentary",
                               "content":[{"type":"output_text","text":"Desktop fixture working"}]}})+"\n",encoding="utf-8")
        (self.home/"session_index.jsonl").write_text('{"id":"desktop-thread","thread_name":"Desktop session"}\n',encoding="utf-8")
        self.w.scan()
        row=next(r for r in self.w.snapshot["sessions"] if r["id"]=="desktop-thread")
        self.assertEqual((row["title"],row["status"],row["message"]),("Desktop session","working","Desktop fixture working"))
    def test_read_share_delete_and_replace(self):
        old=self.path.with_suffix(".old")
        with open_read(self.path) as f:
            self.path.rename(old)
            self.path.write_text('{"type":"session_meta","payload":{"id":"replaced"}}\n')
            self.assertIn(b"demo",f.read())
        self.w.scan()
        self.assertEqual(self.w.snapshot["sessions"][0]["id"],"replaced")
    def test_delta_remove_and_expired_revision(self):
        self.w.scan()
        rev=self.w.snapshot["revision"]
        self.path.unlink()
        self.w.last_discovery=0
        self.w.scan()
        self.assertEqual(self.w.response(rev,True)["remove"],["demo"])
        for i in range(20):
            self.w.publish([{"id":"other","status":"working","message":str(i)}],"")
        self.assertIn("sessions",self.w.response(rev,True))
    def test_delta_and_heartbeat(self):
        self.append("event_msg",{"type":"task_started"})
        self.w.scan()
        revision=self.w.snapshot["revision"]
        self.w.scan()
        self.assertEqual(self.w.snapshot["revision"],revision)
        self.assertTrue(self.w.response(revision,True)["unchanged"])
        self.assertNotIn("sessions",self.w.response(revision,True))
        self.append("event_msg",{"type":"agent_message","message":"A public progress update"})
        self.w.scan()
        delta=self.w.response(revision,True)
        self.assertTrue(delta["delta"])
        self.assertEqual(delta["upsert"][0]["message"],"A public progress update")
        self.assertEqual(self.w.response("different-epoch:0",True)["sessions"][0]["message"],"A public progress update")
    def test_no_update_for_private_tools(self):
        self.append("event_msg",{"type":"task_started"})
        self.w.scan(); rev=self.w.snapshot["revision"]
        self.append("event_msg",{"type":"exec_command_end","output":"not for display"})
        self.w.scan()
        self.assertEqual(self.w.snapshot["revision"],rev)
    def test_long_poll_wakes_on_change(self):
        self.w.scan()
        old=self.w.snapshot["revision"]
        token=token_at(self.home/"token")
        server=ThreadingHTTPServer(("127.0.0.1",0),make_handler(self.w,token))
        threading.Thread(target=server.serve_forever,daemon=True).start()
        result=[]
        def poll():
            req=urllib.request.Request(f"http://127.0.0.1:{server.server_port}/v1/sessions?since={old}&wait=5&delta=1",
                                       headers={"Authorization":"Bearer "+token})
            with urllib.request.urlopen(req,timeout=6) as r: result.append(json.load(r))
        t=threading.Thread(target=poll); t.start()
        try:
            time.sleep(.15)
            self.append("event_msg",{"type":"task_started"})
            self.w.scan()
            t.join(2)
            self.assertFalse(t.is_alive())
            self.assertTrue(result[0]["delta"])
            self.assertEqual(result[0]["upsert"][0]["status"],"working")
        finally:
            server.shutdown();server.server_close();t.join(6)
    def test_api_get_only(self):
        self.w.scan()
        token = token_at(self.home/"token")
        server = ThreadingHTTPServer(("127.0.0.1",0),make_handler(self.w,token))
        t = threading.Thread(target=server.serve_forever,daemon=True); t.start()
        url = f"http://127.0.0.1:{server.server_port}/v1/sessions"
        try:
            with self.assertRaises(urllib.error.HTTPError) as e:
                urllib.request.urlopen(url)
            self.assertEqual(e.exception.code,401)
            req=urllib.request.Request(url,headers={"Authorization":"Bearer "+token})
            with urllib.request.urlopen(req) as r:
                self.assertEqual(json.load(r)["sessions"][0]["id"],"demo")
            with self.assertRaises(urllib.error.HTTPError) as e:
                urllib.request.urlopen(urllib.request.Request(url,data=b"x",headers={"Authorization":"Bearer "+token}))
            self.assertEqual(e.exception.code,501)
        finally:
            server.shutdown(); server.server_close(); t.join()
if __name__ == "__main__":
    unittest.main()
