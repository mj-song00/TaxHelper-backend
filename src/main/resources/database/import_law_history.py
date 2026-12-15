#!/usr/bin/env python3
"""법령 시행 판본을 가져와 조문별로 중복 없이 저장합니다."""

import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from datetime import date
from urllib.parse import parse_qs, urlencode, urlsplit


API = "https://www.law.go.kr/DRF/"
ARTICLE_FIELDS = ("조문여부", "조문번호", "조문가지번호", "조문제목", "조문내용")
CHILD_FIELDS = {
    "항": ("항번호", "항내용"),
    "호": ("호번호", "호가지번호", "호내용"),
    "목": ("목번호", "목내용"),
}
CHILDREN = {"조문": "항", "항": "호", "호": "목", "목": None}
CONTENT_FIELD = {"조문": "조문내용", "항": "항내용", "호": "호내용", "목": "목내용"}


def records(value):
    if value is None or value == "":
        return []
    if isinstance(value, dict):
        return [value]
    if isinstance(value, list) and all(isinstance(item, dict) for item in value):
        return value
    raise ValueError("객체 또는 객체 배열이 필요한 필드입니다")


def day(value):
    value = str(value)
    if not re.fullmatch(r"[0-9]{8}", value):
        raise ValueError("시행일 또는 공포일이 YYYYMMDD 형식이 아닙니다")
    return date.fromisoformat(f"{value[:4]}-{value[4:6]}-{value[6:]}")


def serialized(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":"))


def digest(value):
    return hashlib.sha256(serialized(value).encode()).hexdigest()


def text_lines(value):
    if isinstance(value, str):
        return [value]
    if isinstance(value, list):
        return [line for item in value for line in text_lines(item)]
    raise ValueError("조문 내용이 문자열 또는 문자열 배열이 아닙니다")


def content_tree(node, kind="조문"):
    fields = ARTICLE_FIELDS if kind == "조문" else CHILD_FIELDS[kind]
    body = {key: node[key] for key in fields if node.get(key) is not None}
    lines = text_lines(body.get(CONTENT_FIELD[kind], []))
    # 응답의 문자열·배열 표현 차이를 동일한 본문으로 해석합니다.
    if lines:
        body[CONTENT_FIELD[kind]] = "\n".join(lines)
    child = CHILDREN[kind]
    if child:
        nested = [content_tree(item, child) for item in records(node.get(child))]
        if nested:
            body[child] = [item[0] for item in nested]
            lines.extend(item[1] for item in nested if item[1])
    return body, "\n".join(lines)


def source_metadata(node, kind="조문"):
    fields = ARTICLE_FIELDS if kind == "조문" else CHILD_FIELDS[kind]
    child = CHILDREN[kind]
    metadata = {key: value for key, value in node.items() if key not in fields and key != child}
    if child:
        nested = [source_metadata(item, child) for item in records(node.get(child))]
        if any(nested):
            metadata[child] = nested
    return metadata


def api(oc, route, **params):
    url = API + route + "?" + urlencode(dict(OC=oc, type="JSON", **params))
    for attempt in range(3):
        reply = subprocess.run(
            ["/usr/bin/curl", "-fsS", "--connect-timeout", "7", "--max-time", "25", "--config", "-"],
            input="url = " + json.dumps(url) + "\n", text=True, capture_output=True,
        )
        if reply.returncode == 0:
            return json.loads(reply.stdout)
        if reply.returncode not in (5, 6, 7, 18, 22, 28, 52, 56):
            break
    raise RuntimeError(f"법제처 {route} 요청 실패 (curl {reply.returncode})")


def versions(oc, law_id, since, until):
    found = {}
    baseline = None
    page = 1
    while True:
        result = api(oc, "lawSearch.do", target="eflaw", LID=law_id, nw="1,3",
                     display=100, page=page, sort="efdes").get("LawSearch")
        if not isinstance(result, dict) or "totalCnt" not in result:
            raise ValueError("법령 목록 응답을 검증할 수 없습니다")
        rows = records(result.get("law"))
        for row in rows:
            if str(row.get("법령ID", "")).zfill(6) != law_id:
                raise ValueError("법령 목록에 요청한 법령 ID 이외의 결과가 있습니다")
            effective = day(row["시행일자"])
            if effective > until:
                continue
            if effective < since:
                if baseline is None:
                    baseline = effective
                if effective < baseline:
                    return sorted(found.values(), key=lambda item: item["시행일자"])
            found[(row["법령일련번호"], row["시행일자"])] = row
        if not rows or 100 * page >= int(result["totalCnt"]):
            return sorted(found.values(), key=lambda item: item["시행일자"])
        page += 1


def document(oc, row, law_id):
    mst = str(row["법령일련번호"])
    source = api(oc, "lawService.do", target="eflaw", MST=mst, efYd=row["시행일자"])
    law = source.get("법령")
    if not isinstance(law, dict):
        raise ValueError(f"MST {mst} 본문이 없습니다")
    info = law["기본정보"]
    if (str(info["법령ID"]).zfill(6) != law_id
            or day(info["시행일자"]) != day(row["시행일자"])
            or day(info["공포일자"]) != day(row["공포일자"])
            or int(info["공포번호"]) != int(row["공포번호"])):
        raise ValueError(f"MST {mst}의 목록과 본문 메타데이터가 다릅니다")
    articles = []
    for unit in records(law["조문"]["조문단위"]):
        body, text = content_tree(unit)
        number = body.get("조문번호", "")
        branch = body.get("조문가지번호")
        number = f"{number}의{branch}" if branch and str(branch) != "0" else number
        title = " ".join(part for part in (f"제{number}조", body.get("조문제목", "")) if part)
        articles.append(dict(hash=digest(body), body=body, title=title, text=text,
                             metadata=source_metadata(unit)))
    if not any(item["text"].strip() for item in articles):
        raise ValueError(f"MST {mst}에서 본문을 확인할 수 없습니다")
    result = dict(law_id=law_id, mst=mst, effective_on=day(row["시행일자"]).isoformat(),
                  name=info["법령명_한글"], status=row["현행연혁코드"],
                  publication_on=day(info["공포일자"]).isoformat(),
                  publication_number=str(info["공포번호"]), articles=articles)
    # 시간이 지나며 바뀌는 현행 표시를 판본의 본문 변경으로 취급하지 않습니다.
    result["document_hash"] = digest({k: v for k, v in result.items() if k != "status"})
    return result


def psql(args, sql):
    if args.docker_container:
        command = ["docker", "exec", "-i", args.docker_container, "sh", "-c",
                   'exec psql -U "$POSTGRES_USER" -d "$1" -XqAt -v ON_ERROR_STOP=1',
                   "law-history", args.database]
    else:
        command = ["psql", "-d", args.database, "-XqAt", "-v", "ON_ERROR_STOP=1"]
    return subprocess.run(command, input=sql, text=True, capture_output=True, check=True).stdout


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--env-file", type=Path, default=Path(".env"))
    parser.add_argument("--database", required=True)
    parser.add_argument("--docker-container")
    parser.add_argument("--since", type=date.fromisoformat, required=True)
    parser.add_argument("--until", type=date.fromisoformat, required=True)
    parser.add_argument("--law-id", action="append")
    parser.add_argument("--mst", action="append", help="지정한 MST의 모든 해당 시행일만 수집")
    args = parser.parse_args()
    if args.until < args.since:
        parser.error("종료일은 시작일보다 빠를 수 없습니다")
    oc = os.environ.get("LAW_API_OC")
    if not oc:
        for line in args.env_file.read_text().splitlines():
            if line.startswith("API_URL="):
                base_url = line.partition("=")[2].strip().strip('"').strip("'")
                oc = parse_qs(urlsplit(base_url).query).get("OC", [None])[0]
                break
    if not oc:
        parser.error("법령 API 인증 설정을 찾을 수 없습니다")
    law_ids = args.law_id or psql(
        args, "SELECT DISTINCT law_id FROM public.laws WHERE law_id ~ '^[0-9]{1,6}$' ORDER BY law_id;"
    ).splitlines()
    failures = 0
    for raw_law_id in dict.fromkeys(law_ids):
        law_id = raw_law_id.zfill(6)
        try:
            if not re.fullmatch(r"[0-9]{6}", law_id):
                raise ValueError("법령 ID 형식이 올바르지 않습니다")
            rows = versions(oc, law_id, args.since, args.until)
            if args.mst:
                rows = [row for row in rows if str(row["법령일련번호"]) in args.mst]
            if not rows:
                raise ValueError("조건을 충족하는 시행 판본이 없습니다")
            for row in rows:
                data = document(oc, row, law_id)
                payload = base64.b64encode(serialized(data).encode()).decode()
                psql(args, f"SELECT law_history.store_document(convert_from(decode('{payload}', 'base64'), 'UTF8')::jsonb);")
                print(f"{law_id} {data['mst']} {data['effective_on']} 조문 단위 {len(data['articles'])}", flush=True)
            if not args.mst:
                psql(args, f"INSERT INTO law_history.coverage (law_id, starts_on, ends_on) "
                     f"VALUES ('{law_id}', '{args.since}', '{args.until}') ON CONFLICT DO NOTHING;")
        except (ValueError, KeyError, RuntimeError, subprocess.CalledProcessError) as error:
            failures += 1
            message = error.stderr.strip() if isinstance(error, subprocess.CalledProcessError) else str(error)
            print(f"{law_id} 실패: {message}", file=sys.stderr, flush=True)
    return int(failures > 0)


if __name__ == "__main__":
    sys.exit(main())
