import argparse
import json
import os
from pathlib import Path
import queue
import subprocess
import tempfile
import threading
import zipfile

VERSION = "2026-07-28"
META = {"io.modelcontextprotocol/protocolVersion": VERSION,
        "io.modelcontextprotocol/clientCapabilities": {}}


class Client:
    def __init__(self, java, jar, root):
        self.proc = subprocess.Popen([java, "-jar", str(jar)], stdin=subprocess.PIPE,
                                     stdout=subprocess.PIPE, encoding="utf-8",
                                     env={**os.environ, "LIFETWIN_DESKTOP_ROOT": str(root)})
        self.id = 0
        self.lines = queue.Queue()
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in self.proc.stdout:
            self.lines.put(line)
        self.lines.put(None)

    def request(self, method, params=None):
        self.id += 1
        data = {"jsonrpc": "2.0", "id": self.id, "method": method,
                "params": {"_meta": META, **(params or {})}}
        self.proc.stdin.write(json.dumps(data) + "\n")
        self.proc.stdin.flush()
        line = self.lines.get(timeout=100)
        assert line, "MCP process exited before its response"
        reply = json.loads(line)
        assert reply["id"] == self.id, reply
        return reply

    def tool(self, name, args, expect_error=False):
        reply = self.request("tools/call", {"name": name, "arguments": args})
        failed = "error" in reply or reply.get("result", {}).get("isError", False)
        assert bool(failed) == expect_error, reply
        return reply.get("result", {}).get("content", [])

    def close(self):
        self.proc.stdin.close()
        try:
            self.proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.proc.terminate()
            self.proc.wait(timeout=10)
            raise AssertionError("Server did not terminate after transport EOF")


def check_office_reader(client, root):
    from xml.sax.saxutils import escape
    text = "1234567890" * 1199 + "012345678" + "\U0001f600" + "tail"
    with zipfile.ZipFile(root/"long.docx", "w", zipfile.ZIP_DEFLATED) as doc:
        doc.writestr("[Content_Types].xml", '<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Override PartName="/word/document.xml" ContentType="application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml"/></Types>')
        doc.writestr("_rels/.rels", '<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="r1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="word/document.xml"/></Relationships>')
        doc.writestr("word/document.xml", '<w:document xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main"><w:body><w:p><w:r><w:t>' + escape(text) + '</w:t></w:r></w:p></w:body></w:document>')
    args = {"name":"long","format":"docx","section":1}
    preview = json.loads(client.tool("readOfficeDocument", args)[0]["text"])
    assert preview["truncated"] and preview["text"] == text[:11999], preview["sectionName"]
    rest = json.loads(client.tool("readOfficeDocument", {**args,"offset":preview["nextOffset"]})[0]["text"])
    assert not rest["truncated"] and preview["text"] + rest["text"] == text + "\n"
    for changes in [{"offset":12000},{"offset":999999},{"section":2}, {"name":"../long"}, {"format":"txt"}]:
        client.tool("readOfficeDocument", {**args, **changes}, True)
    (root/"broken.docx").write_bytes(b"broken package")
    client.tool("readOfficeDocument", {**args,"name":"broken"}, True)


def run(java, jar, root, office):
    client = Client(java, jar, root)
    try:
        # First request is a tool call. No discover, initialization or prior session.
        client.tool("writeNote", {"name": "meeting", "text": "review evidence"})
        discover = client.request("server/discover")["result"]
        assert VERSION in discover["supportedVersions"]
        names = {t["name"] for t in client.request("tools/list")["result"]["tools"]}
        assert {"writeNote","readNote","calendarDraft","createOfficeDocument","listDocuments"} <= names
        client.tool("writeNote", {"name": "meeting", "text": "overwrite"}, True)
        for name in ["../escape", "C:/escape", "note:stream", "CON"]:
            client.tool("writeNote", {"name": name, "text": "test"}, True)
        client.tool("writeWordSection", {"name":"first","heading":"作业标题","text":"第一段\n第二段"})
        original = (root/"first.docx").read_bytes()
        client.tool("writeWordSection", {"source":"first","name":"revised","heading":"补充","text":"核对后的结论"})
        args = {"format":"docx","section":1,"name":"revised"}
        text = json.loads(client.tool("readOfficeDocument",args)[0]["text"])["text"]
        assert all(s in text for s in ("作业标题","第一段","第二段","补充","核对后的结论"))
        assert (root/"first.docx").read_bytes() == original
        client.tool("writeWordSection", {"source":"first","name":"revised","heading":"重写","text":"不可覆盖"}, True)
        check_office_reader(client, root)
        if office:
            client.tool("officeWindows", {})
            client.tool("manageOfficeWindow", {"processId":os.getpid(),"action":"minimize"}, True)
        client.tool("calendarDraft", {"name":"meeting","title":"Review","start":"2026-12-01T10:00:00+08:00",
                                      "end":"2026-12-01T10:30:00+08:00"})
        assert "DTSTART:20261201T020000Z" in (root/"meeting.ics").read_text()
        bad = client.request("tools/list", {"_meta":{**META,"io.modelcontextprotocol/protocolVersion":"1900-01-01"}})
        assert "error" in bad, bad
        if office:
            for ext, part in [("docx","word/document.xml"),("xlsx","xl/worksheets/sheet1.xml"),("pptx","ppt/slides/slide1.xml")]:
                client.tool("createOfficeDocument", {"name":"native","format":ext,"text":"=1+1" if ext=="xlsx" else "LifeTwin acceptance"})
                with zipfile.ZipFile(root/("native."+ext)) as doc:
                    assert part in doc.namelist()
                args = {"name":"native","format":ext,"section":1}
                preview = json.loads(client.tool("readOfficeDocument",args)[0]["text"])
                assert ("A1\t=1+1" if ext=="xlsx" else "LifeTwin acceptance") in preview["text"], preview
                assert preview["sectionCount"] >= 1 and not preview["truncated"]
                client.tool("readOfficeDocument",{**args,"section":preview["sectionCount"]+1},True)
    finally:
        client.close()
    fresh = Client(java,jar,root)
    try:
        content = fresh.tool("readNote", {"name":"meeting"})
        assert "review evidence" in json.dumps(content)
        assert (root/"meeting.txt").read_text() == "review evidence"
        audit = (root/".desktop-audit.tsv").read_text()
        assert "writeNote\tcompleted" in audit and "writeNote\tfailed" in audit
        assert "review evidence" not in audit
    finally:
        fresh.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--office", action="store_true")
    parser.add_argument("--java", default="java")
    args = parser.parse_args()
    jar = Path(__file__).resolve().parents[1]/"target"/"desktop-mcp-0.1.0-SNAPSHOT.jar"
    with tempfile.TemporaryDirectory(prefix="lifetwin-mcp-test-") as folder:
        run(args.java, jar, Path(folder), args.office)
    print("Modern MCP process integration passed; native Office:", args.office)
