#!/usr/bin/env python3
"""按行自适应解码后端日志。

后端同时把 System.out(GBK，Windows 控制台编码) 和 logback(UTF-8) 写进同一个文件，
直接用编辑器/终端打开必然一半乱码。本脚本逐行尝试 UTF-8 / GBK，取第一个成功的解码结果。

用法:
    python scripts/tail-log.py [日志路径] [-n 行数] [-g 关键字]
默认读取 logs/backend-8099-*.log 中最新的一份。
"""
import argparse
import glob
import sys
import os


def decode_line(raw: bytes) -> str:
    for enc in ("utf-8", "gbk", "gb18030"):
        try:
            return raw.decode(enc)
        except UnicodeDecodeError:
            continue
    return raw.decode("utf-8", "replace")


def latest_log(pattern: str) -> str:
    files = glob.glob(pattern)
    if not files:
        sys.exit(f"没有匹配的日志文件: {pattern}")
    return max(files, key=os.path.getmtime)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("path", nargs="?", default="logs/backend-8099-*.log")
    parser.add_argument("-n", "--lines", type=int, default=60)
    parser.add_argument("-g", "--grep", default="")
    parser.add_argument("-f", "--follow", action="store_true")
    args = parser.parse_args()

    path = args.path
    if not os.path.isfile(path):
        path = latest_log(path)

    with open(path, "rb") as handle:
        data = handle.read()

    lines = [decode_line(l) for l in data.split(b"\n")]
    if args.grep:
        lines = [l for l in lines if args.grep in l]
    for line in lines[-args.lines:]:
        print(line.rstrip())

    if args.follow:
        handle.seek(0, os.SEEK_END)
        buffer = b""
        while True:
            chunk = handle.read(4096)
            if not chunk:
                continue
            buffer += chunk
            while b"\n" in buffer:
                raw, buffer = buffer.split(b"\n", 1)
                text = decode_line(raw)
                if not args.grep or args.grep in text:
                    print(text.rstrip(), flush=True)


if __name__ == "__main__":
    main()
