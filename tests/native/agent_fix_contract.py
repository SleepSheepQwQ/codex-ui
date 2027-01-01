"""只构造并校验 0.180.0 协议帧，不监听、不连接后端、不请求模型。"""

import json
import socket
import subprocess
import sys
import tempfile
from pathlib import Path


VERSION = "codex-cli 0.180.0"
REQUESTS = {
    "goalGet": ("thread/goal/get", "ThreadGoalGetResponse"),
    "goalSet": ("thread/goal/set", "ThreadGoalSetResponse"),
    "goalPause": ("thread/goal/set", "ThreadGoalSetResponse"),
    "goalResume": ("thread/goal/set", "ThreadGoalSetResponse"),
    "goalClear": ("thread/goal/clear", "ThreadGoalClearResponse"),
    "compact": ("thread/compact/start", "ThreadCompactStartResponse"),
}
EVENTS = {
    "collabStarted": ("item/started", "collabAgentToolCall"),
    "collabCompleted": ("item/completed", "collabAgentToolCall"),
    "subAgentStarted": ("item/started", "subAgentActivity"),
    "subAgentCompleted": ("item/completed", "subAgentActivity"),
}
NOTIFICATIONS = {"goalUpdated": "thread/goal/updated", "goalCleared": "thread/goal/cleared"}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def validate_samples(samples, validate):
    """Schema 校验之外单独检查本组样例的关联，不能当成服务端约束证明。"""
    require(samples.get("version") == VERSION, "fixture version mismatch")
    thread_id, target_id = samples["threadId"], samples["targetThreadId"]
    require(isinstance(thread_id, str) and bool(thread_id), "missing source thread")
    require(isinstance(target_id, str) and bool(target_id) and target_id != thread_id,
            "missing distinct target thread")
    for key, (method, item_type) in EVENTS.items():
        frame = samples["events"][key]
        require(frame.get("method") == method, "event method mismatch")
        params, item = frame["params"], frame["params"]["item"]
        require(params.get("threadId") == thread_id, "event thread mismatch")
        require(item.get("type") == item_type, "event item type mismatch")
        if item_type == "collabAgentToolCall":
            require(item.get("senderThreadId") == thread_id, "collab sender mismatch")
            require(item.get("receiverThreadIds") == [target_id], "collab target mismatch")
            require(target_id in item.get("agentsStates", {}), "missing collab target state")
        else:
            require(item.get("agentThreadId") == target_id, "subagent target mismatch")
        validate("ServerNotification", frame)
    for key, (method, result_schema) in REQUESTS.items():
        request, response = samples["requests"][key], samples["responses"][key]
        require(request.get("method") == method, "request method mismatch")
        require(request["params"].get("threadId") == thread_id, "request thread mismatch")
        if method in ("thread/goal/set", "thread/goal/clear"):
            require(request["params"].get("origin") == "user", "missing explicit user origin")
        require(type(response.get("id")) is type(request["id"])
                and response["id"] == request["id"], "response id mismatch")
        require(set(response) == {"id", "result"}, "invalid response envelope")
        validate("ClientRequest", request)
        validate("JSONRPCResponse", response)
        validate(f"v2/{result_schema}", response["result"])
        goal = response["result"].get("goal")
        if goal is not None:
            require(goal.get("threadId") == thread_id, "response goal thread mismatch")
    for key, method in NOTIFICATIONS.items():
        frame = samples["notifications"][key]
        require(frame.get("method") == method, "notification method mismatch")
        require(frame["params"].get("threadId") == thread_id, "notification thread mismatch")
        if key == "goalUpdated":
            require(frame["params"]["goal"].get("threadId") == thread_id,
                    "notification goal thread mismatch")
        validate("ServerNotification", frame)
    for key, status in (("goalSet", "active"), ("goalPause", "paused"), ("goalResume", "active")):
        require(samples["requests"][key]["params"].get("status") == status,
                "goal request status mismatch")
        require(samples["responses"][key]["result"]["goal"].get("status") == status,
                "goal response status mismatch")
    for key in ("goalPause", "goalResume"):
        require("objective" not in samples["requests"][key]["params"],
                "status-only request must preserve objective")


def main():
    require(Path("/.dockerenv").exists()
            and {name for _, name in socket.if_nameindex()} == {"lo"},
            "requires isolated CI container with network disabled")
    version = subprocess.check_output(["codex", "--version"], text=True, timeout=15,
                                      stderr=subprocess.DEVNULL).strip()
    require(version == VERSION, "expected codex-cli 0.180.0")
    from jsonschema import Draft7Validator

    samples = json.loads(Path("/probe/fixtures.json").read_text())
    checked = set()
    with tempfile.TemporaryDirectory(prefix="agent-fix-schema-") as directory:
        subprocess.run(["codex", "app-server", "generate-json-schema", "--out", directory],
                       check=True, timeout=15, stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL)

        def validate(name, frame):
            schema = json.loads((Path(directory) / f"{name}.json").read_text())
            require(Draft7Validator(schema).is_valid(frame), f"schema mismatch: {name}")
            checked.add(name)

        validate_samples(samples, validate)
    # 仅固定白名单报告，不能打印 schema 错误详情、路径、环境、后端帧或日志。
    print(json.dumps({"version": version, "mode": "constructed-schema-only",
                      "backendRequestsSent": 0, "validatedSchemas": sorted(checked),
                      "requestMethods": sorted({item[0] for item in REQUESTS.values()}),
                      "eventTypes": sorted({item[1] for item in EVENTS.values()}),
                      "fixtureRelationshipChecks": "separate-from-schema"}, indent=2))


if __name__ == "__main__":
    try:
        main()
    except Exception:
        # 失败也不导出运行环境路径、异常载荷或 CLI 日志。
        print(json.dumps({"version": VERSION, "mode": "constructed-schema-only",
                          "status": "failed", "backendRequestsSent": 0}))
        sys.exit(1)
