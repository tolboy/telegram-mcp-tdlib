"""Exercise the generated Dictator preset against a built server without Telegram credentials."""
import argparse
import json
import os
from pathlib import Path
import queue
import subprocess
import tempfile
import threading

EXPECTED = {"_manifest", "get_me", "inbox_snapshot", "conversation_bundle", "changes_since"}


def check(command, cwd):
    # No inherited login, project .env, network endpoint or interactive auth.
    env = {k: v for k, v in os.environ.items()
           if not k.upper().startswith(("TDLIB_", "TELEGRAM_", "MCP_", "SPRING_", "SERVER_", "AUTH_", "ANTI_SPAM_"))}
    # Keep a live installation's overrides and sessions out of the check.
    env.update(TELEGRAM_MCP_DATA_DIR=str(Path(cwd) / "data"), TDLIB_DATA_DIR=str(Path(cwd) / "tdlib"))
    config = subprocess.check_output(
        command + ["config", "--client", "dictator"], cwd=cwd, env=env, timeout=30,
    )
    entry = json.loads(config)["mcpServers"]["telegram_inbox"]
    env.update(entry["env"])
    env.update(TDLIB_API_ID="0", TDLIB_API_HASH_FILE="", TDLIB_API_HASH="")
    lines = queue.Queue()
    with subprocess.Popen(command + entry["args"], env=env, cwd=cwd, stdin=subprocess.PIPE,
                          stdout=subprocess.PIPE, encoding="utf-8") as process:
        def receive():
            for line in process.stdout:
                lines.put(line)
            lines.put(None)

        def rpc(method, params=None, request_id=None):
            payload = {"jsonrpc": "2.0", "method": method}
            if params is not None:
                payload["params"] = params
            if request_id is not None:
                payload["id"] = request_id
            process.stdin.write(json.dumps(payload) + "\n")
            process.stdin.flush()
            while request_id is not None:
                line = lines.get(timeout=30)
                if line is None:
                    raise RuntimeError("server closed stdout")
                response = json.loads(line)
                if response.get("id") == request_id:
                    return response

        threading.Thread(target=receive, daemon=True).start()
        try:
            init = rpc("initialize", {
                "protocolVersion": "2024-11-05", "capabilities": {},
                "clientInfo": {"name": "agent-harness", "version": "1.0"},
            }, 1)
            if init["result"]["protocolVersion"] != "2024-11-05":
                raise RuntimeError("unexpected protocol version")
            rpc("notifications/initialized")
            tools = rpc("tools/list", {}, 2)["result"]["tools"]
            if {tool["name"] for tool in tools} != EXPECTED or len(tools) != len(EXPECTED):
                raise RuntimeError("unexpected inbox tool surface")
            result = rpc("tools/call", {"name": "_manifest", "arguments": {}}, 3)["result"]
            manifest = json.loads(result["content"][0]["text"])
            if {tool["name"] for tool in manifest["tools"]} != EXPECTED:
                raise RuntimeError("manifest differs from tools/list")
            if "structuredContent" in result and result["structuredContent"]["data"] != manifest:
                raise RuntimeError("text and structured manifest differ")
            # Without a login every send fails, so only an unknown-tool protocol
            # error proves that the preset does not register the write tool.
            denied = rpc("tools/call", {"name": "send_message", "arguments": {
                "chat_id": 42, "text": "must not be sent"}}, 4)
            if "send_message" not in json.dumps(denied.get("error", "")):
                raise RuntimeError(f"send_message is registered: {denied}")
            process.stdin.close()
            if process.wait(timeout=15) != 0:
                raise RuntimeError("unclean server exit")
        finally:
            if process.poll() is None:
                process.kill()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    target = parser.add_mutually_exclusive_group(required=True)
    target.add_argument("--jar", type=Path)
    target.add_argument("--executable", type=Path)
    args = parser.parse_args()
    launch = ["java", "-jar", str(args.jar.resolve())] if args.jar else [str(args.executable.resolve())]
    with tempfile.TemporaryDirectory() as directory:
        check(launch, directory)
    print("Dictator STDIO passed (2024-11-05, five tools, manifest, write denial, clean exit)")
