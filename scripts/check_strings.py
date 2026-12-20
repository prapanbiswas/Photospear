#!/usr/bin/env python3
"""Validate string key parity, plurals quantity parity, and format specifier parity
between default values/strings.xml and localized values-bn/strings.xml files.
"""

import re
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

TARGETS = [
    (
        ROOT / "app/src/main/res/values/strings.xml",
        ROOT / "app/src/main/res/values-bn/strings.xml",
    ),
    (
        ROOT / "stitcher/src/main/res/values/strings.xml",
        ROOT / "stitcher/src/main/res/values-bn/strings.xml",
    ),
]

FORMAT_RE = re.compile(r"%%|%(?:(\d+)\$)?[-#+0,(]*\d*(?:\.\d+)?[bBhHsScCdoxXeEfgGaAtT]")


def extract_specifiers(text: str) -> list[str]:
    """Return sorted list of format specifiers excluding escaped literal '%%'."""
    specs = []
    for m in FORMAT_RE.finditer(text):
        token = m.group(0)
        if token == "%%":
            continue
        specs.append(token)
    return sorted(specs)


def parse_resources(path: Path) -> tuple[dict[str, str], dict[str, dict[str, str]]]:
    tree = ET.parse(path)
    root = tree.getroot()
    strings: dict[str, str] = {}
    plurals: dict[str, dict[str, str]] = {}
    for elem in root:
        if elem.tag == "string":
            if elem.attrib.get("translatable") == "false":
                continue
            name = elem.attrib["name"]
            strings[name] = "".join(elem.itertext())
        elif elem.tag == "plurals":
            name = elem.attrib["name"]
            items: dict[str, str] = {}
            for item in elem.findall("item"):
                items[item.attrib["quantity"]] = "".join(item.itertext())
            plurals[name] = items
    return strings, plurals


def check_pair(en_path: Path, bn_path: Path) -> list[str]:
    errors: list[str] = []
    if not en_path.exists():
        return [f"Missing default resource file: {en_path}"]
    if not bn_path.exists():
        return [f"Missing localized resource file: {bn_path}"]

    en_strings, en_plurals = parse_resources(en_path)
    bn_strings, bn_plurals = parse_resources(bn_path)

    missing_keys = sorted(set(en_strings) - set(bn_strings))
    extra_keys = sorted(set(bn_strings) - set(en_strings))
    for k in missing_keys:
        errors.append(f"[{bn_path.relative_to(ROOT)}] Missing string key: {k}")
    for k in extra_keys:
        errors.append(f"[{bn_path.relative_to(ROOT)}] Extra string key: {k}")

    for k in sorted(set(en_strings) & set(bn_strings)):
        en_specs = extract_specifiers(en_strings[k])
        bn_specs = extract_specifiers(bn_strings[k])
        if en_specs != bn_specs:
            errors.append(
                f"[{bn_path.relative_to(ROOT)}] Format mismatch for '{k}': en={en_specs} vs bn={bn_specs}"
            )

    missing_plurals = sorted(set(en_plurals) - set(bn_plurals))
    extra_plurals = sorted(set(bn_plurals) - set(en_plurals))
    for k in missing_plurals:
        errors.append(f"[{bn_path.relative_to(ROOT)}] Missing plurals key: {k}")
    for k in extra_plurals:
        errors.append(f"[{bn_path.relative_to(ROOT)}] Extra plurals key: {k}")

    for k in sorted(set(en_plurals) & set(bn_plurals)):
        en_items = en_plurals[k]
        bn_items = bn_plurals[k]
        if set(en_items) != set(bn_items):
            errors.append(
                f"[{bn_path.relative_to(ROOT)}] Plural quantity mismatch for '{k}': "
                f"en={sorted(en_items)} vs bn={sorted(bn_items)}"
            )
        for q in sorted(set(en_items) & set(bn_items)):
            en_specs = extract_specifiers(en_items[q])
            bn_specs = extract_specifiers(bn_items[q])
            if en_specs != bn_specs:
                errors.append(
                    f"[{bn_path.relative_to(ROOT)}] Plural format mismatch for '{k}[{q}]': "
                    f"en={en_specs} vs bn={bn_specs}"
                )

    return errors


def main() -> int:
    all_errors: list[str] = []
    for en_path, bn_path in TARGETS:
        all_errors.extend(check_pair(en_path, bn_path))

    if all_errors:
        for err in all_errors:
            print(f"ERROR: {err}", file=sys.stderr)
        print(f"check_strings.py FAILED ({len(all_errors)} error(s))", file=sys.stderr)
        return 1

    print("check_strings.py OK: all keys, plurals, and format specifiers match.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
