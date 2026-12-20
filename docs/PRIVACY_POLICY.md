# Privacy Policy — SphereCam

> **Template for app owner review.** Replace bracketed placeholders (`[OWNER / COMPANY NAME]`, `[CONTACT EMAIL]`, `[EFFECTIVE DATE]`, `[PRIVACY POLICY URL]`) and host this document on a public HTTPS URL before submitting to Google Play.

**Effective date:** [EFFECTIVE DATE]
**Developer:** [OWNER / COMPANY NAME]
**Contact:** [CONTACT EMAIL]

## 1. Summary

SphereCam is an offline 360° Photo Sphere camera and viewer. **We do not collect, transmit, store on our servers, or share any personal data.** The app does not request the Android `INTERNET` permission and contains no analytics, advertising, or third-party tracking SDKs.

## 2. Information Processed Locally on Your Device

All processing happens exclusively on your device:

- **Photos & Captured Frames (`CAMERA` permission):** Used solely to show a live camera preview and capture frames for stitching into 2:1 equirectangular JPEG panoramas stored inside app-private storage (and exported to your device's Photos/MediaStore only when you choose to save or export).
- **Motion Sensors (Accelerometer / Gyroscope):** Used on-device to guide capture alignment and power optional motion look-around in the 360° viewer. Sensor data is not saved remotely.
- **Optional Location Data (`ACCESS_FINE_LOCATION` / `ACCESS_COARSE_LOCATION`):** Strictly optional and **off by default**. Capture works fully without location permission. If you explicitly turn on *Add location to photos* in Settings and grant permission, approximate/fine GPS coordinates are written **only** into the EXIF metadata of your own local panorama JPEG files.
- **Notifications (`POST_NOTIFICATIONS` permission):** Used only to display local progress, paused, and completion notifications for background stitching jobs.
- **Diagnostics Bundle (User-Initiated Only):** If you tap **Settings → Share diagnostics**, SphereCam generates a local ZIP containing stitcher logs, recent stitch reports, sanitized session metadata, and basic device details (model, Android version, ABI, RAM, page size, app version, thermal status, free space). GPS coordinates, media URIs, and full file paths are stripped before export. You preview the contents and choose if and where to share the ZIP using Android's system share sheet.

## 3. Data Sharing & Third Parties

- SphereCam sends **no** data to `[OWNER / COMPANY NAME]` or any third party.
- SphereCam has **no** cloud accounts, **no** crash reporting SDKs, **no** ads, and **no** network access.
- Android system backup is disabled (`android:allowBackup="false"`) so app-private sessions are not automatically uploaded by the OS backup service.

## 4. Data Retention & Deletion

- You can delete individual or multiple spheres at any time from the **Gallery** screen (with an option to also delete exported copies from your device gallery).
- You can reclaim space by deleting raw capture frames of completed spheres in **Settings → Storage**.
- Uninstalling SphereCam removes all app-private session data, logs, and preferences from your device. Photos previously exported to your public Photos gallery remain until you delete them in your gallery app.

## 5. Children's Privacy

SphereCam does not collect personal information from anyone, including children under 13.

## 6. Changes to This Policy

If a future version changes how data is handled (for example, adding optional online features), this policy and the Google Play Data safety declaration will be updated before release.

## 7. Contact

If you have questions about this privacy policy, contact `[OWNER / COMPANY NAME]` at `[CONTACT EMAIL]`.
