"""D1: run only in the disposable, network-disabled CI image."""

import json
import socket
import subprocess
import time
from pathlib import Path

from jsonschema import Draft7Validator
from websockets.sync.client import connect


URL = "ws://127.0.0.1:8787"
SCHEMAS = Path("schemas")


def validate_samples(samples, validate):
    # Never replay arbitrary fixture methods to the CLI.
    for name, method in (("initialize", "initialize"), ("initialized", "initialized"),
                         ("list", "thread/list")):
        if samples[name].get("method") != method:
            raise ValueError(f"unexpected method for {name}")
    validate("ClientRequest", samples["initialize"])
    validate("ClientNotification", samples["initialized"])
    validate("ClientRequest", samples["list"])
    validate("JSONRPCError", samples["error"])
    validate("ServerNotification", samples["delta"])
    # D4 is schema-only here. Only the three D1 methods above reach the CLI.
    for frame in samples["chat"].values():
        validate("ClientRequest", {"id": 3, **frame})
    for key in ("archived", "deleted"):
        validate("ServerNotification", samples[key])
    validate("v2/ThreadTurnsListResponse", samples["historyPage"])
    validate("ServerNotification", samples["completed"])
    validate("ServerRequest", samples["approval"])
    # D5 request/response pairs are constructed, never sent to the CLI.
    for key in ("fileStarted", "fileUpdated", "resolved"):
        validate("ServerNotification", samples[key])
    for key in ("fileApproval", "questions"):
        validate("ServerRequest", samples[key])
    for request, schema, replies in (
        ("approval", "CommandExecutionRequestApprovalResponse", ("commandAccepted", "commandDeclined")),
        ("fileApproval", "FileChangeRequestApprovalResponse", ("fileAccepted", "fileDeclined")),
        ("questions", "ToolRequestUserInputResponse", ("answered",)),
    ):
        for key in replies:
            validate_response(samples[key], samples[request], schema, validate)
    validate_response(samples["success"], samples["initialize"], "v1/InitializeResponse", validate)
    validate_response(samples["listed"], samples["list"], "v2/ThreadListResponse", validate)


def validate_response(frame, request, schema, validate):
    if (not isinstance(frame, dict) or "error" in frame or "method" in frame
            or "jsonrpc" in frame or type(frame.get("id")) not in (int, str)
            or type(frame["id"]) is not type(request["id"])
            or frame["id"] != request["id"] or "result" not in frame):
        raise ValueError(f"invalid {schema} envelope")
    validate("JSONRPCResponse", frame)
    validate(schema, frame["result"])
    return frame["result"]


def exchange(ws, request, schema, validate):
    ws.send(json.dumps(request))
    deadline = time.monotonic() + 10
    while time.monotonic() < deadline:
        text = ws.recv(timeout=max(0, deadline - time.monotonic()))
        if not isinstance(text, str):
            raise ValueError("expected a text frame")
        frame = json.loads(text)
        if isinstance(frame, dict) and "method" in frame and "id" not in frame:
            continue  # Startup notifications are not replies.
        return validate_response(frame, request, schema, validate)
    raise TimeoutError(schema)


def probe(samples, validate):
    with subprocess.Popen(["codex", "app-server", "--listen", URL],
                          stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                          stderr=subprocess.DEVNULL) as proc:
        try:
            deadline = time.monotonic() + 15
            while True:
                if proc.poll() is not None:
                    raise RuntimeError(f"app-server exited with {proc.returncode}")
                try:
                    ws = connect(URL, proxy=None, open_timeout=3, close_timeout=2)
                    break
                except ConnectionRefusedError:
                    if time.monotonic() >= deadline:
                        raise TimeoutError("app-server did not listen") from None
                    time.sleep(0.1)
            with ws:
                info = exchange(ws, samples["initialize"], "v1/InitializeResponse", validate)
                ws.send(json.dumps(samples["initialized"]))
                page = exchange(ws, samples["list"], "v2/ThreadListResponse", validate)
                if page["data"] != []:
                    raise ValueError("expected an empty isolated thread store")
                # Allowlist output; never export raw server frames, paths or logs.
                return [
                    samples["initialize"],
                    {"id": 1, "result": {k: info[k] if k in ("platformFamily", "platformOs")
                                         else "<redacted>" for k in
                                         ("userAgent", "codexHome", "platformFamily", "platformOs")}},
                    samples["initialized"], samples["list"], {"id": 2, "result": {"data": []}},
                ]
        finally:
            proc.terminate()
            try:
                proc.wait(timeout=5)
            except subprocess.TimeoutExpired:
                proc.kill()


def main():
    if not Path("/.dockerenv").exists() or {name for _, name in socket.if_nameindex()} != {"lo"}:
        raise RuntimeError("requires the isolated CI container with --network none")
    version = subprocess.check_output(["codex", "--version"], text=True).strip()
    if version != "codex-cli 0.178.0":
        raise RuntimeError("expected codex-cli 0.178.0")
    help_text = subprocess.check_output(["codex", "app-server", "--help"], text=True)
    if not all(option in help_text for option in ("--listen", "--ws-auth", "--ws-token-file")):
        raise RuntimeError("required WebSocket options missing")
    subprocess.run(["codex", "app-server", "generate-json-schema", "--out", "./schemas"],
                   check=True, timeout=60, stdout=subprocess.DEVNULL)
    checked = set()

    def validate(name, data):
        schema = json.loads((SCHEMAS / f"{name}.json").read_text())
        if not Draft7Validator(schema).is_valid(data):
            raise ValueError(f"frame does not match {name}")
        checked.add(name)

    samples = json.loads(Path("/probe/fixtures.json").read_text())
    validate_samples(samples, validate)
    captured = probe(samples, validate)
    print(json.dumps({"version": version, "help": help_text, "validatedSchemas": sorted(checked),
                      "constructed": samples, "observedRedacted": captured}, indent=2))


if __name__ == "__main__":
    main()
