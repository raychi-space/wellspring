#!/usr/bin/env python3
"""
Idempotent migration script: append legacy POST tags stored in draft_tags/public_tags
to the end of draft_body/public_body as inline `#tag` tokens when not already present.

Safety guarantees:
- Defaults to --dry-run (no database writes).
- Actual writes require --apply AND either:
    * --create-backup <path> (runs pg_dump and verifies non-empty backup first), OR
    * --backup-file <path>   (verifies an existing non-empty backup file created beforehand).
- Uses only Python standard library + psql / pg_dump CLI (no external pip dependencies).
- Always appends inline tags on a new paragraph (`\n\n`) so trailing headings or fenced
  code blocks are never corrupted.
- Passes SQL over stdin to psql (avoids ARG_MAX limits on large datasets).
"""

from __future__ import annotations

import argparse
import json
import os
import re
import subprocess
import sys
from pathlib import Path
from typing import List, Tuple

HASHTAG_RE = re.compile(
    r"(?:^|[\s，。！？；：（）【】《》“”‘’、])#([^\s#,!?;:()\[\]{}<>\"'，。！？；：（）【】《》“”‘’、]+)"
)
VALID_INLINE_TAG_RE = re.compile(
    r"^[^\s#,!?;:()\[\]{}<>\"'，。！？；：（）【】《》“”‘’、]+$"
)
FENCED_CODE_RE = re.compile(r"(?ms)^(`{3,}|~{3,})[^\n]*\n.*?^\1[ \t]*$")
INLINE_CODE_RE = re.compile(r"`[^`\n]+`")
MD_LINK_RE = re.compile(r"\[([^\]]*)\]\([^)]*\)")
HEADING_LINE_RE = re.compile(r"(?m)^[ \t]{0,3}#{1,6}[ \t]+.*$")


def strip_non_tag_markdown(body: str) -> str:
    """Remove fenced code blocks, inline code, headings, and link URLs before scanning."""
    cleaned = FENCED_CODE_RE.sub("", body)
    cleaned = INLINE_CODE_RE.sub("", cleaned)
    cleaned = HEADING_LINE_RE.sub("", cleaned)
    cleaned = MD_LINK_RE.sub(r"\1", cleaned)
    return cleaned


def extract_existing_tags(body: str) -> set[str]:
    found: set[str] = set()
    if not body:
        return found
    scannable = strip_non_tag_markdown(body)
    for match in HASHTAG_RE.finditer(scannable):
        token = match.group(1).rstrip(".")
        if token:
            found.add(token)
    return found


def is_inline_compatible_tag(tag: str) -> bool:
    cleaned = tag.rstrip(".")
    return bool(cleaned) and cleaned == tag and bool(VALID_INLINE_TAG_RE.match(tag))


def append_missing_tags(body: str, tags: List[str]) -> Tuple[str, List[str], List[str]]:
    """
    Returns (new_body, added_tags, skipped_incompatible_tags).
    Deduplicates tags while preserving order and appends on a new paragraph.
    """
    if not tags:
        return body, [], []
    existing = extract_existing_tags(body)
    added: List[str] = []
    skipped: List[str] = []
    seen: set[str] = set()
    for raw in tags:
        if not raw:
            continue
        t = raw.strip()
        if not t or t in seen:
            continue
        seen.add(t)
        if t in existing:
            continue
        if not is_inline_compatible_tag(t):
            skipped.append(t)
            continue
        added.append(t)
    if not added:
        return body, [], skipped
    suffix = " ".join(f"#{t}" for t in added)
    trimmed = body.rstrip()
    if not trimmed:
        return suffix, added, skipped
    return f"{trimmed}\n\n{suffix}", added, skipped


def run_psql(dsn: str, sql: str, tuples_only: bool = True) -> str:
    cmd = ["psql", dsn, "-v", "ON_ERROR_STOP=1", "-X", "-q"]
    if tuples_only:
        cmd.extend(["-t", "-A"])
    result = subprocess.run(cmd, input=sql, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"psql failed ({result.returncode}): {result.stderr.strip()}")
    return result.stdout


def create_backup(dsn: str, backup_path: Path) -> None:
    backup_path.parent.mkdir(parents=True, exist_ok=True)
    cmd = [
        "pg_dump",
        "--clean",
        "--if-exists",
        "--no-owner",
        "--no-privileges",
        "-f",
        str(backup_path),
        dsn,
    ]
    result = subprocess.run(cmd, capture_output=True, text=True)
    if result.returncode != 0:
        raise RuntimeError(f"pg_dump failed ({result.returncode}): {result.stderr.strip()}")
    verify_backup(backup_path)


def verify_backup(backup_path: Path) -> None:
    if not backup_path.exists() or not backup_path.is_file():
        raise RuntimeError(f"Backup file does not exist: {backup_path}")
    size = backup_path.stat().st_size
    if size <= 0:
        raise RuntimeError(f"Backup file is empty: {backup_path}")
    print(f"[backup-verified] {backup_path} ({size} bytes)")


def sql_quote(value: str) -> str:
    return "'" + value.replace("'", "''") + "'"


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Migrate legacy POST tags into inline #tags in bodyMarkdown."
    )
    parser.add_argument(
        "--dsn",
        default=os.environ.get("DATABASE_URL", ""),
        help="PostgreSQL connection URI (or set DATABASE_URL).",
    )
    parser.add_argument(
        "--apply", action="store_true", help="Apply changes to database (default is dry-run)."
    )
    parser.add_argument(
        "--backup-file",
        type=Path,
        help="Existing non-empty SQL backup file path (required for --apply unless --create-backup is set).",
    )
    parser.add_argument(
        "--create-backup",
        type=Path,
        help="Run pg_dump to this path and verify non-empty before applying.",
    )
    args = parser.parse_args()

    if not args.dsn:
        print("Error: --dsn or DATABASE_URL is required.", file=sys.stderr)
        return 2

    if args.apply:
        if args.create_backup:
            create_backup(args.dsn, args.create_backup)
        elif args.backup_file:
            verify_backup(args.backup_file)
        else:
            print(
                "Error: --apply requires --create-backup <path> or --backup-file <path> to ensure a verified backup exists.",
                file=sys.stderr,
            )
            return 2

    query = """
    SELECT COALESCE(json_agg(row_to_json(t)), '[]'::json)::text
    FROM (
      SELECT id, status, content_type,
             COALESCE(draft_body, '') AS draft_body,
             COALESCE(draft_tags, '[]') AS draft_tags,
             COALESCE(public_body, '') AS public_body,
             COALESCE(public_tags, '[]') AS public_tags
      FROM articles
      WHERE content_type IN ('POST', 'THOUGHT')
        AND status <> 'TRASHED'
      ORDER BY created_at ASC, id ASC
    ) t;
    """
    raw = run_psql(args.dsn, query).strip() or "[]"
    rows = json.loads(raw)

    updates = []
    for row in rows:
        draft_tags = json.loads(row["draft_tags"]) if row["draft_tags"] else []
        public_tags = json.loads(row["public_tags"]) if row["public_tags"] else []

        new_draft_body, added_draft, skipped_draft = append_missing_tags(
            row["draft_body"], draft_tags
        )
        new_public_body, added_public, skipped_public = (
            append_missing_tags(row["public_body"], public_tags)
            if row["status"] == "PUBLISHED"
            else (row["public_body"], [], [])
        )

        if skipped_draft or skipped_public:
            print(
                f"  [warn-skipped] {row['id']}: incompatible legacy tags "
                f"draft={skipped_draft} public={skipped_public}",
                file=sys.stderr,
            )

        if added_draft or added_public:
            updates.append(
                {
                    "id": row["id"],
                    "status": row["status"],
                    "added_draft": added_draft,
                    "added_public": added_public,
                    "new_draft_body": new_draft_body,
                    "new_public_body": new_public_body,
                }
            )

    print(f"Scanned {len(rows)} posts; {len(updates)} require inline #tag migration.")
    for item in updates:
        print(
            f"  - {item['id']} ({item['status']}): "
            f"draft+={item['added_draft']} public+={item['added_public']}"
        )

    if not args.apply:
        print(
            "[dry-run] No rows modified. Re-run with --apply and --create-backup/--backup-file to commit."
        )
        return 0

    if not updates:
        print("Nothing to update.")
        return 0

    statements = ["BEGIN;"]
    for item in updates:
        if item["status"] == "PUBLISHED":
            statements.append(
                "UPDATE articles SET "
                f"draft_body = {sql_quote(item['new_draft_body'])}, "
                f"public_body = {sql_quote(item['new_public_body'])}, "
                "version = version + 1 "
                f"WHERE id = {sql_quote(item['id'])};"
            )
        else:
            statements.append(
                "UPDATE articles SET "
                f"draft_body = {sql_quote(item['new_draft_body'])}, "
                "version = version + 1 "
                f"WHERE id = {sql_quote(item['id'])};"
            )
    statements.append("COMMIT;")
    run_psql(args.dsn, "\n".join(statements), tuples_only=False)
    print(f"[applied] Migrated {len(updates)} posts successfully.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
