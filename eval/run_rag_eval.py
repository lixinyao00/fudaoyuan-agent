#!/usr/bin/env python3
"""Run the live RAG evaluation against an isolated H2 and disposable Redis."""

import argparse
import os
from pathlib import Path
import shutil
import signal
import socket
import subprocess
import tempfile
import time

ROOT = Path(__file__).resolve().parent.parent
RAW = ROOT / "target/rag-live-evaluation.json"
EXISTING_REDIS = Path("/tmp/fudaoyuan-redis.eySFwX/redis-7.2.17/src/redis-server")
PROVIDER_VARS = {"AI_PROVIDER", "DEEPSEEK_MODEL", "DEEPSEEK_BASE_URL", "DEEPSEEK_API_KEY", "DASHSCOPE_API_KEY"}
HOST_VARS = {"PATH", "HOME", "JAVA_HOME", "TMPDIR", "USER", "LOGNAME", "LANG", "LC_ALL"}


def child_environment():
    env = {key: os.environ[key] for key in HOST_VARS if key in os.environ}
    dotenv = ROOT / ".env"
    if dotenv.is_file():
        for line in dotenv.read_text(encoding="utf-8").splitlines():
            key, separator, value = line.removeprefix("export ").partition("=")
            key = key.strip()
            if separator and key in PROVIDER_VARS:
                value = value.strip()
                if len(value) >= 2 and value[0] in "\"'" and value[-1] == value[0]:
                    value = value[1:-1]
                env[key] = value
    for key in PROVIDER_VARS:
        if key in os.environ:
            env[key] = os.environ[key]
        if not env.get(key):
            raise RuntimeError(f"Missing required provider setting {key}")
    if env["AI_PROVIDER"] != "deepseek" or env["DEEPSEEK_MODEL"] != "cn:deepseek-v4.1-flash":
        raise RuntimeError("Set AI_PROVIDER=deepseek and DEEPSEEK_MODEL=cn:deepseek-v4.1-flash")
    return env


def redis_binary(requested):
    if requested:
        executable = shutil.which(requested)
    elif EXISTING_REDIS.is_file():
        executable = str(EXISTING_REDIS)
    else:
        executable = shutil.which("redis-server")
    if not executable:
        raise RuntimeError("Supply a Redis 7.2.17 binary with --redis-server")
    return executable


def reserve_port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def ready(redis, port):
    deadline = time.monotonic() + 5
    while redis.poll() is None and time.monotonic() < deadline:
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.2) as conn:
                conn.sendall(b"*1\r\n$4\r\nPING\r\n")
                if conn.makefile("rb").readline() == b"+PONG\r\n" and redis.poll() is None:
                    return True
        except OSError:
            pass
        time.sleep(0.05)
    return False


def terminate_maven_group(maven):
    if maven.poll() is None:
        os.killpg(maven.pid, signal.SIGTERM)
        try:
            maven.wait(timeout=10)
        except subprocess.TimeoutExpired:
            os.killpg(maven.pid, signal.SIGKILL)
            maven.wait()


def run(executable):
    env = child_environment()
    RAW.unlink(missing_ok=True)
    with tempfile.TemporaryDirectory(prefix="fudaoyuan-eval-redis-") as sandbox:
        for attempt in range(3):
            port = reserve_port()
            redis = subprocess.Popen(
                [executable, "--bind", "127.0.0.1", "--port", str(port), "--save", "",
                 "--appendonly", "no", "--daemonize", "no", "--dir", sandbox],
                stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            )
            try:
                if not ready(redis, port):
                    continue
                env.update(RAG_REDIS_ENABLED="true", RAG_EVAL_REDIS_PORT=str(port))
                print(f"Live evaluation: disposable Redis on loopback port {port}", flush=True)
                maven = subprocess.Popen(
                    ["mvn", "-B", "-Dtest=RagLiveEvaluationTest", "-Drag.eval.live=true",
                     "-Dsurefire.useFile=false", "test"],
                    cwd=ROOT, env=env, start_new_session=True,
                    stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True, errors="replace",
                )
                try:
                    with maven.stdout:
                        for line in maven.stdout:
                            for key in ("DEEPSEEK_API_KEY", "DASHSCOPE_API_KEY", "DEEPSEEK_BASE_URL"):
                                line = line.replace(env[key], "[redacted]")
                            print(line, end="", flush=True)
                    if maven.wait() != 0 or not RAW.is_file():
                        raise RuntimeError("Live Maven evaluation failed")
                finally:
                    terminate_maven_group(maven)
                return
            finally:
                if redis.poll() is None:
                    redis.terminate()
                    try:
                        redis.wait(timeout=8)
                    except subprocess.TimeoutExpired:
                        redis.kill()
                        redis.wait()
                print(f"Live evaluation: Redis process {redis.pid} stopped", flush=True)
        raise RuntimeError("Disposable Redis could not start")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--redis-server", help="Path to the Redis 7.2.17 redis-server executable")
    args = parser.parse_args()

    def interrupt(_signum, _frame):
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, interrupt)
    try:
        run(redis_binary(args.redis_server))
        subprocess.run(["python3", str(ROOT / "eval/render_rag_eval.py")], cwd=ROOT, check=True)
    except (RuntimeError, KeyboardInterrupt, subprocess.CalledProcessError) as exc:
        parser.exit(1, f"Evaluation stopped: {exc}\n")


if __name__ == "__main__":
    main()
