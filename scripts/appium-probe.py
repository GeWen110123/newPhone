#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""Appium 会话小工具：抓取页面层级 / 点击 / 截图，用于人工排查抖音页面结构。

用法：
    python scripts/appium-probe.py source out.xml
    python scripts/appium-probe.py tap 360 800
    python scripts/appium-probe.py shot out.png
    python scripts/appium-probe.py find 喜欢        # 打印包含关键字的节点属性
"""
import base64
import json
import sys
import urllib.request

APPIUM = "http://127.0.0.1:4725/wd/hub"
DEVICE = "emulator-5554"
SESSION_FILE = "C:/temp/appium-probe-session.txt"

CAPS = {
    "capabilities": {
        "alwaysMatch": {
            "platformName": "Android",
            "automationName": "UiAutomator2",
            "deviceName": DEVICE,
            "udid": DEVICE,
            "appPackage": "com.ss.android.ugc.aweme",
            "appActivity": ".main.MainActivity",
            "noReset": True,
            "autoLaunch": False,
            "dontStopAppOnReset": True,
            "newCommandTimeout": 600,
            "adbPort": 5037,
            "suppressKillServer": True,
        }
    }
}


def call(method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    req = urllib.request.Request(APPIUM + path, data=data, method=method,
                                 headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=180) as resp:
        return json.loads(resp.read().decode())


def session():
    try:
        with open(SESSION_FILE) as fh:
            sid = fh.read().strip()
        call("GET", f"/session/{sid}/source")
        return sid
    except Exception:
        pass
    sid = call("POST", "/session", CAPS)["value"]["sessionId"]
    with open(SESSION_FILE, "w") as fh:
        fh.write(sid)
    return sid


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return
    sid = session()
    action = sys.argv[1]
    if action == "source":
        src = call("GET", f"/session/{sid}/source")["value"]
        out = sys.argv[2] if len(sys.argv) > 2 else "page.xml"
        with open(out, "w", encoding="utf-8") as fh:
            fh.write(src)
        print("saved", out, len(src))
    elif action == "tap":
        x, y = int(sys.argv[2]), int(sys.argv[3])
        call("POST", f"/session/{sid}/actions", {"actions": [{
            "type": "pointer", "id": "finger", "parameters": {"pointerType": "touch"},
            "actions": [
                {"type": "pointerMove", "duration": 0, "x": x, "y": y, "origin": "viewport"},
                {"type": "pointerDown", "button": 0},
                {"type": "pointerUp", "button": 0},
            ]}]})
        print("tapped", x, y)
    elif action == "shot":
        data = call("GET", f"/session/{sid}/screenshot")["value"]
        out = sys.argv[2] if len(sys.argv) > 2 else "shot.png"
        with open(out, "wb") as fh:
            fh.write(base64.b64decode(data))
        print("saved", out)
    elif action == "find":
        src = call("GET", f"/session/{sid}/source")["value"]
        import re
        keyword = sys.argv[2]
        for node in re.findall(r"<[^>]*>", src):
            if keyword in node:
                print(node[:600])
    elif action == "quit":
        call("DELETE", f"/session/{sid}")
        print("quit")


if __name__ == "__main__":
    main()
