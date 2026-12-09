#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""采集数据完整性审计。

用法（在 newPhone 目录下）：
    python scripts/audit-data-completeness.py [--output D:/douyin_output] [--recent N]

检查项：
  1. video / address_video 的 video_path / image_path / json_path 是否真实存在且非空；
  2. json_string 必要字段（uid、likes、comments、author）是否齐全；
  3. comment 表是否存在空文本、缺失 user_douyin；
  4. 按 douyin_id 统计作品数、缺录屏、缺截图、缺评论明细的数量。
输出：控制台汇总 + JSON 报告 scripts/audit-report.json
"""
import argparse
import json
import os
import subprocess
import sys
from collections import Counter, defaultdict

MYSQL_CMD = [
    "docker", "exec", "mysql8", "mysql", "-uroot", "-pDanteng2020!@#",
    "--default-character-set=utf8mb4", "phone", "-N", "-B", "-e",
]


def query(sql):
    out = subprocess.run(MYSQL_CMD + [sql], capture_output=True)
    if out.returncode != 0:
        sys.stderr.write(out.stderr.decode("utf-8", "replace"))
        raise SystemExit("查询失败: " + sql)
    text = out.stdout.decode("utf-8", "replace")
    return [line.split("\t") for line in text.splitlines() if line.strip()]


def to_local(web_path, root):
    if not web_path or web_path in ("NULL", "/profile/", "/profile"):
        return None
    rel = web_path[len("/profile/"):] if web_path.startswith("/profile/") else web_path
    return os.path.join(root, rel.replace("/", os.sep))


def check_file(path, min_bytes=1024):
    if not path:
        return "missing_path"
    if not os.path.isfile(path):
        return "missing_file"
    if os.path.getsize(path) < min_bytes:
        return "empty_file"
    return "ok"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--output", default=os.environ.get("DOUYIN_OUTPUT", "D:/douyin_output"))
    ap.add_argument("--recent", type=int, default=0, help="只审计最近 N 条 video 记录")
    args = ap.parse_args()
    root = args.output

    report = {"root": root, "video": {}, "address_video": {}, "comment": {}, "by_account": {}}

    # ---- video ----
    limit = f" order by id desc limit {args.recent}" if args.recent else ""
    rows = query("select id,ifnull(douyin_id,''),ifnull(uid,''),ifnull(video_path,'NULL'),"
                 "ifnull(image_path,'NULL'),ifnull(json_path,'NULL'),"
                 "if(content is null or content='' or content='[]',0,1) from video" + limit)
    stats = Counter()
    per_account = defaultdict(Counter)
    problems = []
    for vid, dyid, uid, vpath, ipath, jpath, has_content in rows:
        stats["total"] += 1
        vstate = check_file(to_local(vpath, root), 100 * 1024)
        istate = check_file(to_local(ipath, root), 1024)
        jstate = check_file(to_local(jpath, root), 16)
        stats["video_" + vstate] += 1
        stats["image_" + istate] += 1
        stats["json_" + jstate] += 1
        stats["content_" + ("ok" if has_content == "1" else "empty")] += 1
        acc = per_account[dyid]
        acc["videos"] += 1
        if vstate != "ok":
            acc[vstate] += 1
            problems.append({"table": "video", "id": vid, "douyin_id": dyid, "uid": uid, "issue": "video_" + vstate})
        if istate != "ok":
            acc["image_" + istate] += 1
        if jstate != "ok":
            acc["json_" + jstate] += 1
    report["video"] = dict(stats)

    # ---- address_video ----
    rows = query("select uid,address,ifnull(douyin_id,''),ifnull(video_path,'NULL'),"
                 "ifnull(image_path,'NULL'),ifnull(json_path,'NULL'),"
                 "if(content is null or content='' or content='[]',0,1) from address_video")
    stats = Counter()
    for uid, address, dyid, vpath, ipath, jpath, has_content in rows:
        stats["total"] += 1
        vstate = check_file(to_local(vpath, root), 100 * 1024)
        stats["video_" + vstate] += 1
        stats["image_" + check_file(to_local(ipath, root), 1024)] += 1
        stats["json_" + check_file(to_local(jpath, root), 16)] += 1
        stats["content_" + ("ok" if has_content == "1" else "empty")] += 1
        if vstate != "ok":
            problems.append({"table": "address_video", "douyin_id": dyid, "uid": uid,
                             "address": address, "issue": "video_" + vstate})
    report["address_video"] = dict(stats)

    # ---- comment ----
    rows = query("select count(*),sum(comment_text is null or comment_text=''),"
                 "sum(user_douyin is null or user_douyin=''),sum(uid is null or uid='') from comment")
    total, no_text, no_user, no_uid = rows[0]
    report["comment"] = {"total": int(total), "empty_text": int(no_text or 0),
                         "missing_user_douyin": int(no_user or 0), "missing_uid": int(no_uid or 0)}

    # ---- json_string 必要字段 ----
    rows = query("select ifnull(douyin_id,''),json_string from video")
    missing = Counter()
    for dyid, js in rows:
        if not js or js == "NULL":
            missing["no_json_string"] += 1
            continue
        for key in ("uid", "likes", "comments", "author"):
            if f'"{key}"' not in js:
                missing["missing_" + key] += 1
    report["json_fields"] = dict(missing)

    report["by_account"] = {k: dict(v) for k, v in per_account.items()}
    report["problems"] = problems[:500]

    out_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "audit-report.json")
    with open(out_path, "w", encoding="utf-8") as fh:
        json.dump(report, fh, ensure_ascii=False, indent=2)

    def show(title, stats):
        print(f"\n== {title} ==")
        for k in sorted(stats):
            print(f"  {k:24s} {stats[k]}")

    show("video", report["video"])
    show("address_video", report["address_video"])
    show("comment", report["comment"])
    show("json_fields", report["json_fields"])
    print(f"\n问题明细 {len(problems)} 条（最多展示 10 条）：")
    for p in problems[:10]:
        print("  ", p)
    print("\n完整报告:", out_path)


if __name__ == "__main__":
    main()
