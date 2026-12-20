# SphereCam — Google Play Console Declarations (Draft)

> **Draft for owner review.** Verify every checkbox item against the actual Play Console UI and your final signed release AAB before submitting.

## 1. Target API Level
- **Target API:** `targetSdk = 36`, `compileSdk = 36`, `minSdk = 26` (Android 8.0+).
- **Policy alignment:** Meets Google Play's requirement of `targetSdk >= 36` for new apps and updates (in effect since 2026-08-31).
- [ ] **Owner verify:** Confirm Play Console App Bundle explorer displays `Target SDK: 36` and `Min SDK: 26`.

## 2. Foreground Service (FGS) Declaration
Declared in `stitcher/src/main/AndroidManifest.xml` on `app.spherecam.stitcher.StitchService` (`android:exported="false"`, `android:process=":stitcher"`):
```xml
android:foregroundServiceType="dataSync|mediaProcessing"
```

### Justification Text (Copy/Adapt into Console)
- **`mediaProcessing`:** SphereCam runs user-initiated, compute-intensive 360° panorama stitching (feature detection, alignment, exposure fusion, tiled multiband blending, and JPEG/GPano encoding) using native C++17 and OpenCV in an isolated `:stitcher` process. Stitching is triggered exclusively when the user finishes a capture or taps *Stitch now* / *Re-stitch*. A visible ongoing notification reports stage progress and lets the user cancel at any time. The service stops automatically when the queue empties and handles Android's 6-hour FGS timeout via `onTimeout(startId)` and `onTimeout(startId, fgsType)` by checkpointing/requeuing active work, updating `session.json`, releasing the WakeLock, posting a paused notification, and calling `stopSelf()`.
- **`dataSync`:** Supports durable local queue/session synchronization across the app-private storage boundary while stitching runs and exports the finalized panorama to the user's device MediaStore/Photos library upon completion. *(Owner note: verify during Play Console review whether `mediaProcessing` alone satisfies Android 15+/16 policy on your target track; if Console questions `dataSync`, evaluate removing `dataSync` in a follow-up build only after testing API 26–36 compatibility.)*

### Demo Video Script (~60–90 seconds, record on a real Android 15/16 phone)
1. **0:00–0:10:** Open SphereCam Home screen, note zero network/airplane mode optional.
2. **0:10–0:30:** Start a guided capture (or open an existing `RAW` sphere from Gallery), tap **Stitch now**, select **Balanced** preset, tap **Start stitch**.
3. **0:30–0:50:** Pull down the notification shade showing the visible SphereCam stitching progress notification and stage percentage. Lock screen briefly, unlock, return to the app via the notification.
4. **0:50–1:05:** Show **Stitch Queue** screen updating in real time; optionally tap **Cancel** on a queued job or show thermal/charging gate state (**Waiting for charger**).
5. **1:05–1:20:** Open the completed 360° panorama in the built-in viewer and pan around to prove the user-visible media output.

- [ ] **Owner verify:** Record and upload the demo video (unlisted YouTube or direct link accepted by Console).
- [ ] **Owner verify:** Complete both `mediaProcessing` and `dataSync` FGS declaration forms accurately.

## 3. Data Safety Section
- **Does your app collect or share any required user data types?** **No.**
- **Data encrypted in transit:** Not applicable (no `INTERNET` permission; zero network traffic).
- **Can users request data deletion?** All data stays strictly on the user's device; users delete sessions inside **Gallery** or uninstall the app.
- **Optional location note:** When the user explicitly enables *Add location to photos* and grants permission, coordinates are written only into the user's local JPEG EXIF metadata and never leave the device.
- [ ] **Owner verify:** Confirm Data safety preview reads *"No data collected"* and *"No data shared with third parties"*.

## 4. Permissions Rationale
| Permission | Required? | Purpose |
|---|---|---|
| `android.permission.CAMERA` | Core | Live preview and burst capture of frames for 360° Photo Spheres. |
| `android.permission.POST_NOTIFICATIONS` | Optional runtime (API 33+) | Ongoing progress, paused, and completion notifications for background stitching. |
| `android.permission.ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION` | Optional runtime (off by default) | Only used when user enables *Add location to photos* in Settings; written solely to local JPEG EXIF. Capture never requires location. |
| `android.permission.FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MEDIA_PROCESSING`, `FOREGROUND_SERVICE_DATA_SYNC`, `WAKE_LOCK` | Normal (install-time) | Runs user-initiated background stitching reliably without dropping work when the screen locks. |

No `INTERNET`, `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `READ_MEDIA_IMAGES`, `ACCESS_BACKGROUND_LOCATION`, or `RECORD_AUDIO` permissions are requested.

- [ ] **Owner verify:** Confirm Play Console App bundle permissions list matches the table above.

## 5. Privacy Policy
- Template ready at `docs/PRIVACY_POLICY.md`.
- [ ] **Owner verify:** Replace bracketed placeholders, host on public HTTPS URL, and paste into **App content → Privacy policy**.

## 6. Content Rating Notes (IARC Questionnaire)
- App type: **Utility / Productivity / Photography** (Camera tool).
- No user-to-user messaging, no social feed, no UGC sharing platform, no ads, no in-app purchases *(update if monetization/IAP is added later)*, no violence/gambling/mature content.
- Optional local location tagging (not shared with other users or servers).
- [ ] **Owner verify:** Complete IARC questionnaire in Play Console; confirm expected rating (Everyone / PEGI 3).

## 7. 16 KB Page-Size Compatibility
- Release ABI: `arm64-v8a` only.
- Built with NDK `28.2.13676358`, `-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON`, `android.packaging.jniLibs.useLegacyPackaging = false`.
- Verification script: `scripts/verify_16kb.sh` (checks `zipalign -P 16` and ELF `PT_LOAD` `align >= 2**14` for `libspherecam_stitcher.so`, `libc++_shared.so`, and any `libopencv_*.so`).
- [ ] **Owner verify:** Run `scripts/verify_16kb.sh` on the final signed universal APK and confirm Play Console App Bundle Explorer reports **Supports 16 KB page sizes**.

## 8. Store Listing Drafts *(draft for owner review)*

### English (`en-US`)
- **Title** (29 / 30 chars): `SphereCam — 360° Photo Sphere`
- **Short description** (76 / 80 chars): `Guided offline 360° camera, background stitching, and spherical JPEG viewer.`
- **Full description:**
  > Capture seamless 360° Photo Spheres completely offline on your Android device.
  >
  > **Guided Capture**
  > Follow the motion-tracked target dots and hold steady — the shutter fires automatically with locked color balance for consistent lighting across horizon, sky, and ground.
  >
  > **Crash-Resilient Background Stitching**
  > Stitching runs locally in an isolated background service with progress notifications, thermal/battery safeguards, and multiple presets from fast sharing (Standard) up to 8K (High) and Studio. Keep using your phone while your sphere stitches into a 2:1 equirectangular JPEG with Google GPano XMP metadata.
  >
  > **Built-In Offline 360° Viewer**
  > Explore finished spheres immediately with OpenGL ES 3.0 rendering, touch drag and pinch zoom, optional gyroscope look-around, Normal / Little Planet / Fisheye projections, detailed stitch reports, and one-tap export to Photos.
  >
  > **Private by Design**
  > SphereCam requests no internet permission, requires no account, and contains no ads or analytics. Location tagging is strictly optional and writes coordinates only into your own local photo files.

### Bangla (`bn-BD`) — *draft for owner review (native speaker proofread recommended)*
- **Title** (29 / 30 chars): `SphereCam — ৩৬০° ফটো স্ফিয়ার`
- **Short description** (67 / 80 chars): `অফলাইন ৩৬০° ফটো স্ফিয়ার ক্যাপচার, ব্যাকগ্রাউন্ড স্টিচিং ও ভিউয়ার।`
- **Full description:**
  > আপনার অ্যান্ড্রয়েড ফোনে সম্পূর্ণ অফলাইনে নিখুঁত ৩৬০° ফটো স্ফিয়ার তৈরি করুন।
  >
  > **গাইডেড ক্যাপচার**
  > স্ক্রিনের লক্ষ্যবিন্দুগুলো অনুসরণ করুন এবং ফোন স্থির রাখুন — সঠিক কোণে পৌঁছালে শাটার নিজে থেকেই ছবি তুলবে। দিগন্ত, আকাশ ও মাটির রঙ সামঞ্জস্যপূর্ণ রাখতে হোয়াইট ব্যালেন্স লক করা থাকে।
  >
  > **ব্যাকগ্রাউন্ড স্টিচিং**
  > ক্যাপচার শেষ হলে আলাদা একটি নিরাপদ ব্যাকগ্রাউন্ড সার্ভিসে স্টিচিং চলে। নোটিফিকেশনে অগ্রগতি দেখা যায় এবং ফোন গরম হলে বা চার্জ কম থাকলে স্বয়ংক্রিয়ভাবে বিরতি নিয়ে পরে আবার শুরু হয়। চূড়ান্ত ২:১ ইকুইরেক্টাঙ্গুলার JPEG ফাইলে Google GPano XMP মেটাডেটা যুক্ত থাকে।
  >
  > **অফলাইন ৩৬০° ভিউয়ার**
  > অ্যাপের ভেতরেই OpenGL ES 3.0 ভিউয়ারে প্যানোরামা ঘুরিয়ে দেখুন। নরমাল, লিটল প্ল্যানেট ও ফিশআই প্রজেকশন, জাইরোস্কোপ লুক-অ্যারাউন্ড এবং এক ট্যাপেই গ্যালারিতে সেভ বা শেয়ার করার সুবিধা রয়েছে।
  >
  > **গোপনীয়তা সুরক্ষিত**
  > SphereCam-এর কোনো ইন্টারনেট পারমিশন নেই, অ্যাকাউন্ট লাগে না এবং কোনো বিজ্ঞাপন বা ট্র্যাকার নেই। ছবির লোকেশন ট্যাগিং সম্পূর্ণ ঐচ্ছিক এবং চালু করলে কেবল আপনার নিজের স্থানীয় ফটো ফাইলেই সংরক্ষিত হয়।

- [ ] **Owner verify:** Review English copy, have a native Bangla speaker proofread `bn-BD` copy, and verify character counts inside Play Console.
- [ ] **Owner verify:** Upload required store assets (512×512 icon, 1024×500 feature graphic, phone screenshots capturing onboarding/guided capture/queue/viewer).
