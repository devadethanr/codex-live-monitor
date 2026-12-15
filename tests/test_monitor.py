import json
import tempfile
import time
import unittest
import threading
import urllib.request
import urllib.error
from pathlib import Path
from http.server import ThreadingHTTPServer
from host.monitor import Watcher, make_handler, token_at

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
