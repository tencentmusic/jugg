#!/usr/bin/env python3
"""Static quality and anti-bloat gate for Jugg maintainer docs under docs/ai/."""

import glob
import os
import re
import sys

REPO_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
DOCS_AI_DIR = os.path.join(REPO_ROOT, "docs", "ai")

# Token budgets (o200k_base). Fallback char limit = token_budget * 5.0 when tiktoken is unavailable.
SPECIFIC_TOKEN_BUDGETS = {
    "00_overview.md": 800,
    "99_index.md": 1800,
    "98_code_map.md": 2800,
    "97_maintenance_manual.md": 1800,
}
DEFAULT_TOPIC_TOKEN_BUDGET = 3400
MAX_LINE_CHARS = 520

CHINESE_RE = re.compile(r"[\u4e00-\u9fff]")
H2_RE = re.compile(r"^##\s+(.+?)\s*$")
MD_REF_RE = re.compile(r"\b((?:0[0-9]|10|9[789])_[a-z0-9_]+\.md)\b")

UNINDEXED_ALLOWED = {"00_overview.md", "99_index.md", "98_code_map.md"}


def get_token_counter():
    try:
        import tiktoken

        enc = tiktoken.get_encoding("o200k_base")
        return lambda s: len(enc.encode(s)), "o200k_base"
    except Exception:
        return lambda s: int(len(s) / 4.2), "approx(chars/4.2)"


def main() -> int:
    count_tokens, mode = get_token_counter()
    md_paths = sorted(glob.glob(os.path.join(DOCS_AI_DIR, "*.md")))
    if not md_paths:
        print(f"ERROR: no docs/ai/*.md files found in {DOCS_AI_DIR}")
        return 1

    errors = []
    warnings = []
    all_names = {os.path.basename(p) for p in md_paths}
    total_tokens = 0
    total_lines = 0

    for path in md_paths:
        name = os.path.basename(path)
        with open(path, "r", encoding="utf-8") as f:
            text = f.read()
        lines = text.splitlines()
        tokens = count_tokens(text)
        total_tokens += tokens
        total_lines += len(lines)

        budget = SPECIFIC_TOKEN_BUDGETS.get(name, DEFAULT_TOPIC_TOKEN_BUDGET)
        if tokens > budget:
            errors.append(f"{name}: token count {tokens} exceeds budget {budget} ({mode})")

        seen_h2 = {}
        in_code_block = False
        for lineno, line in enumerate(lines, 1):
            if line.strip().startswith("```"):
                in_code_block = not in_code_block
                continue
            if CHINESE_RE.search(line):
                errors.append(f"{name}:{lineno}: contains Chinese characters (docs/ai/ must be English-only)")
            if not in_code_block and len(line) > MAX_LINE_CHARS:
                errors.append(f"{name}:{lineno}: line length {len(line)} exceeds max {MAX_LINE_CHARS} chars")
            if not in_code_block:
                m = H2_RE.match(line)
                if m:
                    heading = m.group(1).strip().lower()
                    # Also catch duplicate section numbers like two `## 8.` headings
                    num_m = re.match(r"^(\d+)\.", heading)
                    key = f"num:{num_m.group(1)}" if num_m else heading
                    if key in seen_h2:
                        errors.append(
                            f"{name}:{lineno}: duplicate H2 section '{m.group(1)}' (previous at line {seen_h2[key]})"
                        )
                    else:
                        seen_h2[key] = lineno

    # Check 99_index.md completeness and broken references
    index_path = os.path.join(DOCS_AI_DIR, "99_index.md")
    if os.path.exists(index_path):
        index_text = open(index_path, "r", encoding="utf-8").read()
        indexed = set(MD_REF_RE.findall(index_text))
        for name in sorted(all_names - UNINDEXED_ALLOWED):
            if name not in indexed:
                errors.append(f"99_index.md: missing route entry for {name}")
        for ref in sorted(indexed):
            if ref not in all_names:
                errors.append(f"99_index.md: references missing file docs/ai/{ref}")

    print(
        f"Checked {len(md_paths)} docs/ai/*.md files | total={total_tokens:,} tokens ({mode}), {total_lines:,} lines"
    )
    for w in warnings:
        print(f"WARN:  {w}")
    for e in errors:
        print(f"ERROR: {e}")

    if errors:
        print(f"FAILED with {len(errors)} error(s).")
        return 1
    print("OK: all docs/ai/ checks passed.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
