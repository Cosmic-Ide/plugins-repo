package org.cosmicide.plugins.python

import java.io.File

/**
 * Self-contained Python 3 DAP (Debug Adapter Protocol) server script wrapping Python's standard
 * library `bdb` module. Used automatically by `PythonPlugin` when `debugpy` is not installed.
 */
internal object PythonDapBridge {

    fun ensureScript(dir: File): File {
        dir.mkdirs()
        val scriptFile = File(dir, "cosmic_python_bdb_dap.py")
        val existing = if (scriptFile.isFile) runCatching { scriptFile.readText() }.getOrNull() else null
        if (existing != SCRIPT_SOURCE) {
            scriptFile.writeText(SCRIPT_SOURCE)
            scriptFile.setExecutable(true)
        } else if (!scriptFile.canExecute()) {
            scriptFile.setExecutable(true)
        }
        return scriptFile
    }

    private const val SCRIPT_SOURCE = """#!/usr/bin/env python3
import bdb
import json
import os
import sys
import threading
import traceback

class CosmicPythonDapServer(bdb.Bdb):
    def __init__(self):
        super().__init__()
        self.seq = 1
        self.write_lock = threading.Lock()
        self.cmd_event = threading.Event()
        self.next_action = "continue"
        self.paused_frame = None
        self.program_path = None
        self.program_args = []
        self.cwd = os.getcwd()
        self.stop_on_entry = False
        self.started_entry = False
        self.bp_conditions = {}
        self.bp_log_messages = {}
        self.var_refs = {}
        self.next_var_ref = 100
        self.orig_stdout = sys.stdout
        self.orig_stderr = sys.stderr

    def send_msg(self, payload):
        with self.write_lock:
            payload["seq"] = self.seq
            self.seq += 1
            raw = json.dumps(payload).encode("utf-8")
            header = f"Content-Length: {len(raw)}\r\n\r\n".encode("ascii")
            self.orig_stdout.buffer.write(header + raw)
            self.orig_stdout.buffer.flush()

    def send_response(self, req, success=True, body=None, message=None):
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
        self.send_msg(resp)

    def send_event(self, event_name, body=None):
        ev = {"type": "event", "event": event_name}
        if body is not None:
            ev["body"] = body
        self.send_msg(ev)

    def send_output(self, text, category="stdout"):
        self.send_event("output", {"category": category, "output": text})

    def user_line(self, frame):
        fname = self.canonic(frame.f_code.co_filename)
        line = frame.f_lineno
        if fname.endswith("cosmic_python_bdb_dap.py"):
            self.set_continue()
            return
        key = (fname, line)
        log_msg = self.bp_log_messages.get(key)
        if log_msg:
            try:
                formatted = log_msg.format(**frame.f_locals)
            except Exception:
                formatted = log_msg
            self.send_output(formatted + "\n", "console")
            self.set_continue()
            return
        cond = self.bp_conditions.get(key)
        if cond:
            try:
                if not bool(eval(cond, frame.f_globals, frame.f_locals)):
                    self.set_continue()
                    return
            except Exception:
                pass
        reason = "entry" if (self.stop_on_entry and not self.started_entry) else (
            "breakpoint" if self.get_break(fname, line) else "step"
        )
        self.started_entry = True
        self._pause_at(frame, reason)

    def _pause_at(self, frame, reason):
        self.paused_frame = frame
        self.var_refs.clear()
        self.cmd_event.clear()
        self.send_event("stopped", {
            "reason": reason,
            "threadId": 1,
            "allThreadsStopped": True
        })
        self.cmd_event.wait()
        action = self.next_action
        self.paused_frame = None
        if action == "continue":
            self.set_continue()
        elif action == "next":
            self.set_next(frame)
        elif action == "stepIn":
            self.set_step()
        elif action == "stepOut":
            self.set_return(frame)
        elif action == "terminate":
            self.set_quit()

    def build_stack_frames(self):
        frames = []
        cur = self.paused_frame
        idx = 1
        while cur is not None:
            fname = os.path.abspath(cur.f_code.co_filename)
            if not fname.endswith("cosmic_python_bdb_dap.py") and not fname.endswith("bdb.py"):
                frames.append({
                    "id": idx,
                    "name": cur.f_code.co_name,
                    "source": {"name": os.path.basename(fname), "path": fname},
                    "line": cur.f_lineno,
                    "column": 1
                })
                self.var_refs[idx] = cur
                idx += 1
            cur = cur.f_back
        return frames

    def get_scopes(self, frame_id):
        frame = self.var_refs.get(frame_id) or self.paused_frame
        if frame is None:
            return []
        locals_ref = self.next_var_ref
        self.next_var_ref += 1
        globals_ref = self.next_var_ref
        self.next_var_ref += 1
        self.var_refs[locals_ref] = ("dict", frame.f_locals)
        filtered_globals = {
            k: v for k, v in frame.f_globals.items()
            if not k.startswith("__") and not hasattr(v, "__call__")
        }
        self.var_refs[globals_ref] = ("dict", filtered_globals)
        return [
            {"name": "Locals", "variablesReference": locals_ref, "expensive": False},
            {"name": "Globals", "variablesReference": globals_ref, "expensive": True}
        ]

    def get_variables(self, var_ref):
        target = self.var_refs.get(var_ref)
        if not target:
            return []
        kind, obj = target
        items = []
        if kind == "dict":
            iterable = list(obj.items())
        elif isinstance(obj, (list, tuple, set)):
            iterable = [(f"[{i}]", v) for i, v in enumerate(obj)]
        else:
            iterable = [
                (k, getattr(obj, k))
                for k in dir(obj)
                if not k.startswith("__") and not callable(getattr(obj, k, None))
            ]
        for k, v in iterable[:100]:
            if str(k).startswith("__"):
                continue
            child_ref = 0
            if isinstance(v, (dict, list, tuple, set)) and len(v) > 0:
                child_ref = self.next_var_ref
                self.next_var_ref += 1
                self.var_refs[child_ref] = ("dict" if isinstance(v, dict) else "obj", v)
            elif hasattr(v, "__dict__"):
                child_ref = self.next_var_ref
                self.next_var_ref += 1
                self.var_refs[child_ref] = ("dict", vars(v))
            items.append({
                "name": str(k),
                "value": repr(v)[:200],
                "type": type(v).__name__,
                "variablesReference": child_ref,
                "evaluateName": str(k)
            })
        return items

    def evaluate_expr(self, expression, frame_id):
        frame = self.var_refs.get(frame_id) or self.paused_frame
        if frame is None:
            return {"result": "<not paused>", "type": "str", "variablesReference": 0}
        try:
            val = eval(expression, frame.f_globals, frame.f_locals)
            return {"result": repr(val), "type": type(val).__name__, "variablesReference": 0}
        except SyntaxError:
            try:
                exec(expression, frame.f_globals, frame.f_locals)
                return {"result": "OK", "type": "NoneType", "variablesReference": 0}
            except Exception as e:
                return {"result": f"{type(e).__name__}: {e}", "type": "error", "variablesReference": 0}
        except Exception as e:
            return {"result": f"{type(e).__name__}: {e}", "type": "error", "variablesReference": 0}

class StreamForwarder:
    def __init__(self, bridge, category):
        self.bridge = bridge
        self.category = category
    def write(self, s):
        if s:
            self.bridge.send_output(s, self.category)
    def flush(self):
        pass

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
    bridge = CosmicPythonDapServer()
    stdin_buf = sys.stdin.buffer

    def target_runner():
        sys.stdout = StreamForwarder(bridge, "stdout")
        sys.stderr = StreamForwarder(bridge, "stderr")
        try:
            if not bridge.program_path or not os.path.exists(bridge.program_path):
                bridge.send_output(f"Program not found: {bridge.program_path}\n", "stderr")
            else:
                os.chdir(bridge.cwd)
                sys.argv = [bridge.program_path] + bridge.program_args
                sys.path.insert(0, os.path.dirname(os.path.abspath(bridge.program_path)))
                with open(bridge.program_path, "rb") as f:
                    code = compile(f.read(), bridge.program_path, "exec")
                if not bridge.stop_on_entry and not bridge.breaks:
                    exec(code, {"__name__": "__main__", "__file__": bridge.program_path})
                else:
                    bridge.run(code, {"__name__": "__main__", "__file__": bridge.program_path})
        except bdb.BdbQuit:
            pass
        except Exception:
            bridge.send_output(traceback.format_exc(), "stderr")
        finally:
            sys.stdout = bridge.orig_stdout
            sys.stderr = bridge.orig_stderr
            bridge.send_event("exited", {"exitCode": 0})
            bridge.send_event("terminated", {})

    while True:
        req = read_dap_frame(stdin_buf)
        if req is None:
            break
        cmd = req.get("command", "")
        args = req.get("arguments") or {}
        if cmd == "initialize":
            bridge.send_response(req, body={
                "supportsConfigurationDoneRequest": True,
                "supportsConditionalBreakpoints": True,
                "supportsLogPoints": True,
                "supportsEvaluateForHovers": True,
                "supportsTerminateRequest": True
            })
            bridge.send_event("initialized", {})
        elif cmd in ("launch", "attach"):
            bridge.program_path = args.get("program", "")
            bridge.program_args = args.get("args") or []
            bridge.cwd = args.get("cwd") or os.getcwd()
            bridge.stop_on_entry = bool(args.get("stopOnEntry", False))
            bridge.send_response(req, body={})
        elif cmd == "setBreakpoints":
            source = args.get("source") or {}
            path = bridge.canonic(source.get("path", ""))
            bridge.clear_all_file_breaks(path)
            bps = args.get("breakpoints") or []
            verified_bps = []
            for bp in bps:
                line = int(bp.get("line", 1))
                cond = bp.get("condition")
                log_msg = bp.get("logMessage")
                bridge.set_break(path, line, cond=cond)
                if cond:
                    bridge.bp_conditions[(path, line)] = cond
                if log_msg:
                    bridge.bp_log_messages[(path, line)] = log_msg
                verified_bps.append({"verified": True, "line": line})
            bridge.send_response(req, body={"breakpoints": verified_bps})
        elif cmd == "setExceptionBreakpoints":
            bridge.send_response(req, body={})
        elif cmd == "configurationDone":
            bridge.send_response(req, body={})
            t = threading.Thread(target=target_runner, daemon=True)
            t.start()
        elif cmd == "threads":
            bridge.send_response(req, body={"threads": [{"id": 1, "name": "MainThread"}]})
        elif cmd == "stackTrace":
            frames = bridge.build_stack_frames()
            bridge.send_response(req, body={"stackFrames": frames, "totalFrames": len(frames)})
        elif cmd == "scopes":
            frame_id = int(args.get("frameId", 1))
            bridge.send_response(req, body={"scopes": bridge.get_scopes(frame_id)})
        elif cmd == "variables":
            var_ref = int(args.get("variablesReference", 0))
            bridge.send_response(req, body={"variables": bridge.get_variables(var_ref)})
        elif cmd == "evaluate":
            expr = args.get("expression", "")
            frame_id = int(args.get("frameId", 1))
            bridge.send_response(req, body=bridge.evaluate_expr(expr, frame_id))
        elif cmd == "continue":
            bridge.next_action = "continue"
            bridge.send_response(req, body={"allThreadsContinued": True})
            bridge.cmd_event.set()
        elif cmd == "next":
            bridge.next_action = "next"
            bridge.send_response(req, body={})
            bridge.cmd_event.set()
        elif cmd == "stepIn":
            bridge.next_action = "stepIn"
            bridge.send_response(req, body={})
            bridge.cmd_event.set()
        elif cmd == "stepOut":
            bridge.next_action = "stepOut"
            bridge.send_response(req, body={})
            bridge.cmd_event.set()
        elif cmd in ("disconnect", "terminate"):
            bridge.next_action = "terminate"
            bridge.cmd_event.set()
            bridge.send_response(req, body={})
            break
        else:
            bridge.send_response(req, body={})

if __name__ == "__main__":
    main()
"""
}
