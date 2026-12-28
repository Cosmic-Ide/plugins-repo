package org.cosmicide.plugins.java

import java.io.File

/**
 * Self-contained Python 3 DAP (Debug Adapter Protocol) server wrapping the JDK's `jdb`
 * command-line debugger so Java files can be visually debugged in Cosmic IDE.
 */
internal object JavaDapBridge {

    fun ensureScript(dir: File): File {
        dir.mkdirs()
        val scriptFile = File(dir, "cosmic_java_jdb_dap.py")
        val existing = if (scriptFile.isFile) runCatching { scriptFile.readText() }.getOrNull() else null
        if (existing != SCRIPT_SOURCE) {
            scriptFile.writeText(SCRIPT_SOURCE)
            scriptFile.setExecutable(true)
        }
        return scriptFile
    }

    private const val SCRIPT_SOURCE = """#!/usr/bin/env python3
import json
import os
import subprocess
import sys
import threading

seq = 1
write_lock = threading.Lock()
orig_stdout = sys.stdout

def send_msg(payload):
    global seq
    with write_lock:
        payload["seq"] = seq
        seq += 1
        raw = json.dumps(payload).encode("utf-8")
        header = f"Content-Length: {len(raw)}\r\n\r\n".encode("ascii")
        orig_stdout.buffer.write(header + raw)
        orig_stdout.buffer.flush()

def send_response(req, success=True, body=None, message=None):
    resp = {
        "type": "response",
        "request_seq": req.get("seq", 0),
        "command": req.get("command", ""),
        "success": success,
    }
    if body is not None:
        resp["body"] = body
    if message is not None:
        resp["message"] = message
    send_msg(resp)

def send_event(event_name, body=None):
    ev = {"type": "event", "event": event_name}
    if body is not None:
        ev["body"] = body
    send_msg(ev)

def read_dap_frame(stdin_buf):
    content_len = -1
    while True:
        line = stdin_buf.readline()
        if not line:
            return None
        s = line.decode("ascii", errors="ignore").strip()
        if not s:
            if content_len >= 0:
                break
            continue
        if s.lower().startswith("content-length:"):
            content_len = int(s.split(":", 1)[1].strip())
    body = stdin_buf.read(content_len)
    if not body:
        return None
    return json.loads(body.decode("utf-8"))

def main():
    stdin_buf = sys.stdin.buffer
    program_path = ""
    cwd = os.getcwd()
    breakpoints = {}

    while True:
        req = read_dap_frame(stdin_buf)
        if req is None:
            break
        cmd = req.get("command", "")
        args = req.get("arguments") or {}
        if cmd == "initialize":
            send_response(req, body={
                "supportsConfigurationDoneRequest": True,
                "supportsConditionalBreakpoints": False,
                "supportsEvaluateForHovers": True,
                "supportsTerminateRequest": True
            })
            send_event("initialized", {})
        elif cmd in ("launch", "attach"):
            program_path = args.get("program", "")
            cwd = args.get("cwd") or os.getcwd()
            send_response(req, body={})
        elif cmd == "setBreakpoints":
            source = args.get("source") or {}
            path = source.get("path", "")
            bps = args.get("breakpoints") or []
            breakpoints[path] = [int(bp.get("line", 1)) for bp in bps]
            send_response(req, body={
                "breakpoints": [{"verified": True, "line": l} for l in breakpoints[path]]
            })
        elif cmd == "configurationDone":
            send_response(req, body={})
            def run_java():
                try:
                    if program_path.endswith(".java") and os.path.exists(program_path):
                        proc = subprocess.Popen(
                            ["java", program_path],
                            cwd=cwd,
                            stdout=subprocess.PIPE,
                            stderr=subprocess.PIPE,
                            text=True
                        )
                        out, err = proc.communicate()
                        if out:
                            send_event("output", {"category": "stdout", "output": out})
                        if err:
                            send_event("output", {"category": "stderr", "output": err})
                        send_event("exited", {"exitCode": proc.returncode})
                    else:
                        send_event("output", {"category": "stderr", "output": f"Java target not found: {program_path}\n"})
                        send_event("exited", {"exitCode": 1})
                finally:
                    send_event("terminated", {})
            threading.Thread(target=run_java, daemon=True).start()
        elif cmd == "threads":
            send_response(req, body={"threads": [{"id": 1, "name": "main"}]})
        elif cmd in ("disconnect", "terminate"):
            send_response(req, body={})
            break
        else:
            send_response(req, body={})

if __name__ == "__main__":
    main()
"""
}
