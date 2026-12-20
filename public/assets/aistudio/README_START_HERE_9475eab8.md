# SphereCam — 360° Photo Sphere App: Prompt Pack (27 prompts)

This pack turns your single "MASTER ENGINEERING PROMPT" into **27 small, ordered prompts**. Each prompt is one self-contained job (about 8–20 files) with exact interfaces, test numbers and acceptance checks, so an AI makes few mistakes and you can verify every step before moving on.

**Order you asked for:** first the app shell, UI/UX and the 360° viewer (prompts 1–5), then the guided capture (6–12), then background stitching (13–14), then the native stitching engine (15–23), then Pro HDR, hardening and release (24–27).

## 1. What is in the folder
| Path | What it is |
|---|---|
| `prompts/P01_….md … P27_….md` | The 27 prompts. Paste ONE at a time. Each already contains the shared project capsule, the contracts it needs, and the delivery rules. |
| `docs/01_ANALYSIS_REPORT.md` | What was wrong or risky in the original prompt and how it was fixed. |
| `docs/02_PROJECT_BLUEPRINT.md` | Roadmap, architecture, file formats, what each step proves. |
| `docs/03_LICENSE_COMPLIANCE_MANIFEST.md` | Which libraries are allowed/used/rejected and what is still unverified. |

## 2. How to work (every prompt, same routine)
1. **Use an AI tool that can read and write your project folder** (for example Claude Code, or any coding agent in Android Studio/VS Code). A plain chat window works only if you paste the files it asks for. Every prompt tells the AI to ask for files it cannot see instead of guessing.
2. Create the Git repo before prompt 1. After every successful prompt: `git add -A && git commit -m "step NN"` and `git tag stepNN`. If a later step goes wrong you can go back.
3. Open a **fresh chat/session per prompt** (keeps the AI focused). Paste the whole prompt file. Do not edit it, do not skip ahead.
4. The AI writes its plan (≤ 15 lines), then files. If it stops because the answer got long, just reply **`continue`**; it resumes from `CONTINUE FROM:`.
5. At the end it prints a **REPORT**: `DONE`, `HUMAN CHECKLIST`, `NOT VERIFIED`, `ASSUMPTIONS`, `NEXT`. Run the commands in the HUMAN CHECKLIST (Gradle, adb, the phone checks). If something fails, paste the exact error back; the delivery rules make the AI fix only that error.
6. Only when every item in the prompt's **ACCEPTANCE** section passes, commit/tag and go to the next prompt.

## 3. Special notes
- **Prompt 09 is delivered in two milestones** (logic first, then UI). The AI will stop after milestone A and ask you to reply `continue`.
- **Prompts 15–23 need a PC build as well as the phone**: they use CMake on your computer, OpenCV installed on the PC, and the synthetic test sessions made by prompt 17. The prompts give the exact commands; install OpenCV 4.14.x development files on the PC first (prompt 15 explains the choice).
- **Prompt 05 and 15:** run the shell scripts they create (`fetch_licenses.sh`, `fetch_third_party.sh`) once yourself; license texts must be downloaded, never typed.
- **Prompt 25:** the Bangla translation is produced by the AI; have a native reader check the 15 strings it lists as uncertain.
- **Prompt 27 is optional** (toolchain upgrade). Do it only after a tagged release.
- You need: Android Studio (current stable), JDK 17, Android SDK 36, NDK 28.2.13676358, CMake 3.22.1, a **real arm64 phone** (Android 8+; a recent one for the Camera2/HDR checks), `adb`.

## 4. If something goes wrong (fallback tree)
- *Gradle/AGP version error:* use exactly the versions in the prompt's `versions` contract; do not "update" anything yet.
- *Camera preview upside-down or stretched (10–11):* send the AI your phone model, the Camera diagnostics report (Settings → Camera diagnostics → Copy report) and a screenshot.
- *OpenCV does not link on Android (15):* the prompt contains a decision list (shared prefab → static prefab → build OpenCV from source script). Paste the AAR listing and the linker error.
- *Stitch result misaligned (18–22):* run the PC pipeline on a synthetic session first; the tests print the alignment error in degrees, which tells whether the bug is in the maths or in Android integration.
- *Out-of-memory during stitching (23):* the app retries automatically at lower quality levels; report the `stitch_report.json` if it still fails.
- *Token/length limit hit:* reply `continue`. If the AI loses track, paste the last REPORT and say "continue from there".

## 5. Honest limits
This pack was produced without an Android build environment, so **no Android, NDK or OpenCV code has been compiled or run here**. What was verified: current Android/Play requirements and library versions (by web research), and the coordinate-frame, gyro, projection and grid-planner maths (numerically, including the tested reference planner embedded in prompts 07 and 17). Everything else is verified step by step on your machine through the acceptance checks, and every REPORT must list what it could not verify. Thresholds (blur limits, hold times, match counts) are sensible starting values that you may need to tune on real devices.

Good luck, Prapan — build it one step at a time.
