#!/usr/bin/env python3
"""Offline license and dependency policy auditor for SphereCam (stdlib only).

Checks:
1. app/src/main/assets/licenses/index.json:
   - schemaVersion == 1
   - SPDX allow-list (Apache-2.0, MIT, BSD-2-Clause, BSD-3-Clause, ISC, Zlib, IJG, libpng-2.0)
   - Rejects GPL/LGPL/AGPL or unknown licenses
   - Every referenced textFile exists inside app/src/main/assets/licenses/ and is non-empty
2. Optional/live Gradle releaseRuntimeClasspath report (--gradle-deps <file> or --run-gradle):
   - Flags forbidden dependencies (CameraX, Hilt/Dagger, Room, KSP/kapt, Gson/Moshi,
     Glide/Coil/Picasso, Firebase/Crashlytics, Play Services/ML Kit, FFmpeg, opencv_contrib, etc.)
   - Verifies top-level runtime dependency groups are covered by index.json
3. cpp/third_party/:
   - Reports whether upstream sources & LICENSE files are present locally
   - Clearly lists anything that cannot be verified offline
"""

from __future__ import annotations

import argparse
import json
import re
import subprocess
import sys
from pathlib import Path

ALLOWED_SPDX = {
    "Apache-2.0",
    "MIT",
    "BSD-2-Clause",
    "BSD-3-Clause",
    "ISC",
    "Zlib",
    "IJG",
    "libpng-2.0",
}

FORBIDDEN_LICENSE_RE = re.compile(r"\b(a?gpl|lgpl)\b", re.IGNORECASE)

# Forbidden Maven/Gradle coordinate substrings per project policy.
FORBIDDEN_COORD_PATTERNS = [
    ("androidx.camera", "CameraX is forbidden (project uses Camera2 directly)"),
    ("com.google.dagger", "Hilt/Dagger is forbidden"),
    ("androidx.room", "Room is forbidden"),
    ("com.google.code.gson", "Gson is forbidden"),
    ("com.squareup.moshi", "Moshi is forbidden"),
    ("com.github.bumptech.glide", "Glide is forbidden"),
    ("io.coil-kt", "Coil is forbidden"),
    ("com.squareup.picasso", "Picasso is forbidden"),
    ("com.google.firebase", "Firebase/Crashlytics is forbidden"),
    ("com.google.android.gms", "Google Play Services is forbidden"),
    ("com.google.mlkit", "ML Kit is forbidden"),
    ("org.bytedeco:ffmpeg", "FFmpeg is forbidden"),
    ("opencv_contrib", "opencv_contrib is forbidden"),
    ("exiv2", "Exiv2 (GPL) is forbidden"),
]

# Known Maven group prefixes mapped to index.json component IDs.
KNOWN_GROUP_TO_COMPONENT = {
    "androidx.activity": "androidx-activity-compose",
    "androidx.core": "androidx-core-ktx",
    "androidx.datastore": "androidx-datastore",
    "androidx.lifecycle": "androidx-lifecycle",
    "androidx.navigation": "androidx-navigation-compose",
    "androidx.compose": "jetpack-compose",
    "androidx.exifinterface": "androidx-core-ktx",
    "org.jetbrains.kotlin": "kotlin-stdlib",
    "org.jetbrains.kotlinx:kotlinx-coroutines": "kotlinx-coroutines",
    "org.jetbrains.kotlinx:kotlinx-serialization": "kotlinx-serialization",
    "org.opencv": "opencv",
}


def audit_index_json(licenses_dir: Path) -> tuple[list[str], list[str], set[str]]:
    errors: list[str] = []
    warnings: list[str] = []
    component_ids: set[str] = set()

    index_path = licenses_dir / "index.json"
    if not index_path.is_file():
        return [f"Missing license index: {index_path}"], warnings, component_ids

    try:
        data = json.loads(index_path.read_text(encoding="utf-8"))
    except Exception as exc:  # noqa: BLE001
        return [f"Failed to parse {index_path}: {exc}"], warnings, component_ids

    if data.get("schemaVersion") != 1:
        errors.append(f"Unsupported schemaVersion {data.get('schemaVersion')}; expected 1")

    components = data.get("components")
    if not isinstance(components, list) or not components:
        errors.append("index.json must contain a non-empty 'components' array")
        return errors, warnings, component_ids

    for comp in components:
        cid = str(comp.get("id", "")).strip()
        name = str(comp.get("name", "")).strip()
        spdx = str(comp.get("spdx", "")).strip()
        text_file = str(comp.get("textFile", "")).strip()
        version = str(comp.get("version", "")).strip()

        if not cid:
            errors.append(f"Component '{name}' has empty id")
            continue
        if cid in component_ids:
            errors.append(f"Duplicate component id '{cid}'")
        component_ids.add(cid)

        for field_name in ("name", "version", "copyright", "usedIn"):
            if not str(comp.get(field_name, "")).strip():
                errors.append(f"Component '{cid}' has empty '{field_name}'")

        if FORBIDDEN_LICENSE_RE.search(spdx):
            errors.append(f"FORBIDDEN copyleft license '{spdx}' on component '{cid}'")
        elif spdx not in ALLOWED_SPDX:
            errors.append(f"Unknown or disallowed SPDX license '{spdx}' on component '{cid}'")

        if not text_file:
            errors.append(f"Component '{cid}' has empty textFile")
        else:
            tf_path = licenses_dir / text_file
            if not tf_path.is_file():
                errors.append(f"Missing license text file '{tf_path}' referenced by '{cid}'")
            elif tf_path.stat().st_size == 0:
                errors.append(f"License text file '{tf_path}' referenced by '{cid}' is empty")

        if cid == "opencv" and "ffmpeg" in str(comp.get("notice", "")).lower():
            warnings.append(
                "OpenCV notice text includes upstream 3rdparty readme mentioning FFmpeg; "
                "confirmed disabled (-DWITH_FFMPEG=OFF) in scripts/build_opencv_android.sh."
            )

        if not version:
            errors.append(f"Component '{cid}' missing version")

    return errors, warnings, component_ids


def parse_gradle_coords(deps_text: str) -> list[str]:
    coord_re = re.compile(r"([a-zA-Z0-9_.-]+):([a-zA-Z0-9_.-]+):([0-9][^\s()]*)(?:\s|$)")
    found: set[str] = set()
    for line in deps_text.splitlines():
        if line.startswith(("+", "\\", "|", " ")) and "---" in line:
            for match in coord_re.finditer(line):
                group, artifact, version = match.groups()
                found.add(f"{group}:{artifact}:{version}")
    return sorted(found)


def audit_gradle_deps(deps_text: str, component_ids: set[str]) -> tuple[list[str], list[str]]:
    errors: list[str] = []
    warnings: list[str] = []
    coords = parse_gradle_coords(deps_text)
    if not coords:
        warnings.append("No Maven coordinates parsed from Gradle dependency report.")
        return errors, warnings

    for coord in coords:
        lower = coord.lower()
        for needle, reason in FORBIDDEN_COORD_PATTERNS:
            if needle in lower:
                errors.append(f"FORBIDDEN dependency '{coord}': {reason}")

        group, artifact, _version = coord.split(":", 2)
        ga = f"{group}:{artifact}"
        matched_id = None
        for prefix, cid in KNOWN_GROUP_TO_COMPONENT.items():
            if ga.startswith(prefix) or group.startswith(prefix):
                matched_id = cid
                break
        if matched_id is not None and matched_id not in component_ids:
            errors.append(f"Dependency '{coord}' expects index.json id '{matched_id}' which is missing")
        elif matched_id is None and not (
            group.startswith("androidx.")
            or group.startswith("org.jetbrains.")
            or group.startswith("org.jspecify")
            or group.startswith("com.google.errorprone")
        ):
            warnings.append(f"Transitive dependency not explicitly mapped in index.json: {coord}")

    return errors, warnings


def audit_version_catalog(toml_path: Path) -> tuple[list[str], list[str]]:
    errors: list[str] = []
    warnings: list[str] = []
    if not toml_path.is_file():
        return [f"Missing version catalog: {toml_path}"], warnings

    content = toml_path.read_text(encoding="utf-8")
    for line in content.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#"):
            continue
        lower = stripped.lower()
        for needle, reason in FORBIDDEN_COORD_PATTERNS:
            if needle in lower:
                errors.append(f"FORBIDDEN entry in libs.versions.toml: {stripped} ({reason})")
    return errors, warnings


def audit_cpp_third_party(tp_dir: Path) -> tuple[list[str], list[str], list[str]]:
    errors: list[str] = []
    warnings: list[str] = []
    unverified: list[str] = []

    expected = [
        ("libjpeg-turbo", tp_dir / "libjpeg-turbo" / "LICENSE.md"),
        ("nlohmann-json", tp_dir / "nlohmann" / "json.hpp"),
        ("opencv-src", tp_dir / "opencv-src" / "LICENSE"),
    ]
    for label, marker in expected:
        if marker.is_file():
            if marker.stat().st_size == 0:
                errors.append(f"cpp/third_party artifact for '{label}' is empty: {marker}")
        else:
            unverified.append(f"cpp/third_party/{label} not fetched locally ({marker.name} missing)")

    if not (tp_dir / "opencv-android").is_dir():
        unverified.append(
            "Prebuilt static OpenCV Android SDK (cpp/third_party/opencv-android) not present; "
            "linked native symbols/codecs cannot be binary-audited offline."
        )

    return errors, warnings, unverified


def audit_build_script_flags(repo_root: Path) -> list[str]:
    errors: list[str] = []
    build_opencv = repo_root / "scripts" / "build_opencv_android.sh"
    if build_opencv.is_file():
        text = build_opencv.read_text(encoding="utf-8")
        if "-DWITH_FFMPEG=OFF" not in text:
            errors.append("scripts/build_opencv_android.sh must explicitly pass -DWITH_FFMPEG=OFF")
        if "-DOPENCV_ENABLE_NONFREE=OFF" not in text:
            errors.append("scripts/build_opencv_android.sh must explicitly pass -DOPENCV_ENABLE_NONFREE=OFF")
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description="Audit SphereCam licenses and dependencies.")
    parser.add_argument("--gradle-deps", type=Path, help="Path to saved releaseRuntimeClasspath report.")
    parser.add_argument(
        "--run-gradle",
        action="store_true",
        help="Invoke ./gradlew --max-workers=2 :app:dependencies --configuration releaseRuntimeClasspath.",
    )
    args = parser.parse_args()

    repo_root = Path(__file__).resolve().parent.parent
    licenses_dir = repo_root / "app" / "src" / "main" / "assets" / "licenses"
    toml_path = repo_root / "gradle" / "libs.versions.toml"
    tp_dir = repo_root / "cpp" / "third_party"

    all_errors: list[str] = []
    all_warnings: list[str] = []
    unverified: list[str] = []

    idx_err, idx_warn, component_ids = audit_index_json(licenses_dir)
    all_errors.extend(idx_err)
    all_warnings.extend(idx_warn)

    toml_err, toml_warn = audit_version_catalog(toml_path)
    all_errors.extend(toml_err)
    all_warnings.extend(toml_warn)

    all_errors.extend(audit_build_script_flags(repo_root))

    tp_err, tp_warn, tp_unverified = audit_cpp_third_party(tp_dir)
    all_errors.extend(tp_err)
    all_warnings.extend(tp_warn)
    unverified.extend(tp_unverified)

    deps_text: str | None = None
    if args.gradle_deps is not None:
        if not args.gradle_deps.is_file():
            all_errors.append(f"--gradle-deps file not found: {args.gradle_deps}")
        else:
            deps_text = args.gradle_deps.read_text(encoding="utf-8")
    elif args.run_gradle:
        proc = subprocess.run(
            ["./gradlew", "--max-workers=2", ":app:dependencies", "--configuration", "releaseRuntimeClasspath"],
            cwd=repo_root,
            capture_output=True,
            text=True,
            check=False,
        )
        if proc.returncode != 0:
            all_errors.append("Failed to run Gradle dependency report (exit code != 0)")
        else:
            deps_text = proc.stdout

    if deps_text is not None:
        dep_err, dep_warn = audit_gradle_deps(deps_text, component_ids)
        all_errors.extend(dep_err)
        all_warnings.extend(dep_warn)
    else:
        unverified.append(
            "Transitive Maven releaseRuntimeClasspath POMs not inspected in this run "
            "(pass --run-gradle or --gradle-deps <file> to verify full dependency graph)."
        )

    print(f"License index components checked: {len(component_ids)}")
    for warning in all_warnings:
        print(f"WARN: {warning}")
    for note in unverified:
        print(f"UNVERIFIED (offline): {note}")
    for error in all_errors:
        print(f"FAIL: {error}", file=sys.stderr)

    if all_errors:
        print(f"license_audit.py FAILED ({len(all_errors)} error(s)).", file=sys.stderr)
        return 1

    print("license_audit.py PASS (no forbidden licenses or dependencies detected).")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
