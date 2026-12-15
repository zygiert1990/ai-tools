#!/usr/bin/env python3

import argparse
import os
import shlex
import subprocess
import sys
from pathlib import Path


def quote_for_command_string(arg: str) -> str:
    """Quote a single argument for embedding inside a single-string build-tool command (e.g. sbt)."""
    if arg and all(ch.isalnum() or ch in "._-/:=+@%," for ch in arg):
        return arg
    escaped = arg.replace("\\", "\\\\").replace('"', '\\"')
    return f'"{escaped}"'


def build_command(runner: str, jmh_args: list[str]) -> list[str]:
    tokens = shlex.split(runner)
    if not tokens:
        raise SystemExit("Error: empty JMH runner command")

    has_placeholder = any("{args}" in tok for tok in tokens)
    if not has_placeholder:
        return [*tokens, *jmh_args]

    result: list[str] = []
    joined_args = " ".join(quote_for_command_string(a) for a in jmh_args)
    for tok in tokens:
        if tok == "{args}":
            result.extend(jmh_args)
        elif "{args}" in tok:
            result.append(tok.replace("{args}", joined_args))
        else:
            result.append(tok)
    return result


def main() -> None:
    parser = argparse.ArgumentParser(description="Execute a JMH runner without shell re-parsing.")
    parser.add_argument("--runner", required=True)
    parser.add_argument("--cwd", required=True, type=Path)
    parser.add_argument("--log", required=True, type=Path)
    parser.add_argument("--command-out", required=True, type=Path)
    parser.add_argument("jmh_args", nargs=argparse.REMAINDER)
    args = parser.parse_args()

    jmh_args = args.jmh_args
    if jmh_args and jmh_args[0] == "--":
        jmh_args = jmh_args[1:]

    cmd = build_command(args.runner, jmh_args)
    args.command_out.write_text(" ".join(shlex.quote(c) for c in cmd) + "\n")

    with args.log.open("wb") as log_file:
        proc = subprocess.Popen(
            cmd,
            cwd=str(args.cwd),
            stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT,
            env=os.environ.copy(),
        )
        assert proc.stdout is not None
        while True:
            chunk = proc.stdout.read(4096)
            if not chunk:
                break
            sys.stdout.buffer.write(chunk)
            sys.stdout.buffer.flush()
            log_file.write(chunk)
        rc = proc.wait()

    raise SystemExit(rc)


if __name__ == "__main__":
    main()
