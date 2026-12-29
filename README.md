# SXCU Android

An Android app for ShareX v21 custom uploaders. Import the `.sxcu` files you already use, assign them to images, text, files and URL shortening, and send from the app or Android's share sheet. There's no history, service account or built-in upload host.

Get `sxcu-android.apk` from **Releases** in this repository. Install it as an APK on Android 8.0 (API 26) or newer. Releases are signed with one key (certificate SHA-256 `14:92:C4:53:22:9D:4F:BB:1C:45:A9:A8:87:EF:9D:50:CB:D5:AA:64:EA:84:75:05:63:5E:E2:E5:E4:AB:93:CD`), so a newer release installs over an older one; CI's smoke artifacts are debug-signed, separate and are not upgrade-compatible with releases.

## Screenshots

The Android CI workflow captures these screens from a running emulator using a dummy uploader and shortener. Publishing a release refreshes the images in `docs/screenshots` from that release's CI run. The QR screenshot is SDR; it does not show HDR panel brightness.

| Profiles | Shared to SXCU | Result | QR code |
| --- | --- | --- | --- |
| ![Profiles screen](docs/screenshots/03-profiles.png) | ![Shared text, held after canceling the HTTP prompt](docs/screenshots/04-shared-input.png) | ![Result and its actions](docs/screenshots/06-result.png) | ![QR code for the result](docs/screenshots/05-qr.png) |

| Upload progress | Batch results | Appearance (OLED) |
| --- | --- | --- |
| <img src="docs/screenshots/07-progress.png" alt="Per-file upload progress" width="240"> | <img src="docs/screenshots/08-batch-results.png" alt="Batch upload results" width="240"> | <img src="docs/screenshots/09-appearance.png" alt="Appearance in OLED mode" width="240"> |

## Use it

1. Open **Manage SXCU** and choose **Import SXCU**. To update a saved profile, select **Replace file** on that profile and pick its replacement. This keeps the profile's identity and any destination assignments the new file still supports. **Rename** updates the saved profile name. **Export** saves the SXCU to an Android file location of your choice, including any credentials already in the profile.
2. Pick a profile per destination. Pick or share up to 40 files per batch. Up to four requests run at a time. A selection that is all images goes to the image destination; anything else goes to the file destination. **Split mixed uploads by type** (off by default) sends the images in a mixed selection to the image destination. With no image destination, images use the file one. Use **Text** for text and **URL** to shorten a link. Sharing to the app starts the upload or shortening at once, and the Upload screen shows where each item is going. The confirmation prompts below still hold a request until you allow it.
3. Turn on the after-upload actions you want. When Shorten URL is on, upload links are shortened at most once automatically. Copy can run with either share or QR, and share and QR are mutually exclusive. The result keeps the original URL if shortening fails. In a batch, shortening runs per result; automatic copy, share or QR applies once, to the first eligible result in input order. The other links stay available individually.
4. The Upload screen shows each item as it sends. Progress measures request-body bytes, so size can include multipart fields. If the provider does not supply the file size, the bar cannot show a percent. Each result can be copied, shared, shortened or shown as a QR code. The trash icon dismisses its card in the app only; it does not delete the uploaded file. QR brightness is scoped to that screen. Android 14+ can render its HDR gain map where the display allows it; Android 15+ also gets a headroom request. Actual brightness depends on the device and conditions.

File shares can contain multiple items; text and URL shares remain single-item. If Android closes the app before a share is sent, share the items again. SXCU profiles can contain API credentials, and they are stored unencrypted in the app's private storage. Only import files you trust. Profiles and preferences stay in app-private storage with backups disabled. Sending contacts the configured uploader; enabling shortening also sends the returned URL to the shortener. An unencrypted HTTP request needs confirmation, except to loopback and private IPv4 addresses (10.x, 172.16-31.x, 192.168.x). **Don't warn again** remembers that for the profile and host. Redirects are limited to the same origin. Importing a profile sends nothing. Sharing to the app sends to the selected destination without a further tap.

**Appearance** switches between System, Light and Dark. OLED black uses a pure black background when the app is dark.

## Compatibility

Target: [ShareX v21.0.0](https://github.com/ShareX/ShareX/tree/v21.0.0) and its [custom-uploader format](https://getsharex.com/docs/custom-uploader.html). Uses SXCU methods, parameters, headers, multipart form fields and streaming files, raw binary, URL-encoded forms, and JSON/XML bodies. URL and error templates support body text, final request URL, headers, JSONPath, XPath, regex captures, nested substitutions, base64, choice/input dialogs, and common timestamp/random name tokens.

This is not a full ShareX port. URL sharing services, thumbnail/deletion actions, and desktop-only name tokens (including local-file lookup) aren't included. Profiles that use an unknown template function or a desktop-only token are refused at import. If a returned URL repeats a key or token that was sent with the request, the app warns and skips the automatic actions. Regex/JSONPath/XPath use Java/Android libraries rather than ShareX's .NET libraries; unusual expressions may need adjustment. Re-export legacy ShareX files using v21 if they use the pre-v14 `$...$` syntax. For safety the app rejects XML document type declarations, transport-header overrides, redirects that would send the body again, and cross-origin redirects. It only treats a valid HTTP(S) URL as a success result.

## Build

Use JDK 17 and Android SDK Platform 37.1 / Build Tools 37.0.0. Run `./gradlew testSmokeUnitTest lintSmoke assembleSmoke`. `smoke` is the minified release build signed with the debug key, and is what the emulator test drives. CI builds pull requests and pushes to main, skipping docs-only changes. A push to main whose `versionName` has no tag yet is a release: once the emulator smoke test passes, the same run tags the commit and publishes the signed APK and SHA-256 checksum. To cut a release, bump `versionName` and `versionCode` and push; don't push a tag by hand. Release signing uses the repository's `SXCU_SIGNING_STORE` and `SXCU_SIGNING_PASSWORD` secrets. Don't replace them when cutting a normal update.

## Slop disclaimer

AI-generated slop made at the account owner's request. Read the code before trusting it with private files or API keys. CI covers the SXCU engine against a local fixture and an Android emulator smoke test. No tests have been run on the owner's handset, personal upload host, or every service that exports an SXCU.

[The Unlicense](UNLICENSE). Unofficial and not affiliated with the ShareX project.
