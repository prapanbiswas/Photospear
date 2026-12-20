# Licence compliance manifest (planning-stage)

Policy: only permissive licences (Apache-2.0, MIT, BSD-2/3, ISC, Zlib, IJG, libpng-2.0). No GPL/LGPL/AGPL, no non-free OpenCV modules (no SURF, no opencv_contrib).
Status legend: **verified** = confirmed from the project's own documentation/pages during the research for this pack; **to verify** = must be checked against the real artefact by the prompt named in the last column (the final manifest is produced in prompt 26).

## Used
| Component | Version pin | Licence | Where used | Status / checked in |
|---|---|---|---|---|
| OpenCV | 4.14.0 (Maven AAR + Prefab; 5.0.0 avoided) | Apache-2.0 (since 4.5) + bundled third-party notices | native stitching engine | Licence verified; bundled notices **to verify** from the AAR/source (15, 26) |
| libjpeg-turbo | 3.2.0 | IJG + BSD-3-Clause + Zlib (per its LICENSE.md) | streaming JPEG encode / region decode | Licence families verified; copy files byte-for-byte (15, 26) |
| nlohmann/json | v3.12.0 | MIT | C++ JSON | verified; copy LICENSE (15) |
| doctest | v2.4.12 | MIT | C++ tests only (not shipped) | verified (15) |
| Kotlin stdlib, kotlinx-coroutines 1.10.2, kotlinx-serialization 1.9.0 | as pinned | Apache-2.0 | app, core | verified (5) |
| AndroidX (core-ktx, activity-compose, lifecycle, navigation-compose, datastore, exifinterface) | pinned "known-good" set | Apache-2.0 | app | verified (5) |
| Jetpack Compose / Material 3 (BOM 2025.10.00) | pinned | Apache-2.0 | UI | verified (5) |
| Material Symbols path data (optional icons) | n/a | Apache-2.0 | vector drawables | **to verify** per icon used (2) |

## Considered and NOT used
| Component | Reason |
|---|---|
| PanoramaGL | Not needed; a custom GLES 3.0 viewer gives exact gyro/projection control and removes a dependency. |
| Photo Sphere Viewer / three.js / Pannellum in a WebView | Not needed; same reason, plus offline simplicity. |
| WorkManager | Not used; own persistent queue gives exact control of foreground-service rules. |
| CameraX | Not used; Camera2 gives sensor timestamps, intrinsics and exposure control. |
| Hugin, Enblend/Enfuse, Exiv2, FFmpeg GPL builds, SURF, opencv_contrib non-free | Forbidden by policy (GPL/LGPL or patents/non-free). |

## Obligations to satisfy in the app
1. Settings → Open Source Licenses lists every shipped component with copyright, SPDX id and the **full upstream licence text** (downloaded by script, never retyped) — built in prompt 5, extended in 15 and finalised in 26.
2. Ship OpenCV's bundled third-party notices and libjpeg-turbo's three licences.
3. `license_audit.py` (prompt 26) must exit 0 before any release; unknown or copyleft licences fail the build.

## Not verified here
The exact list of third-party notices inside the OpenCV 4.14.0 AAR, and the licences of any icon/font assets you add yourself. Prompts 15 and 26 make the AI read the real artefacts and mark anything unverifiable as "unverified".
