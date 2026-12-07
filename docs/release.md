# Releasing Tune2AI Studio

## Builds

| Build | Command | Who it is for |
|---|---|---|
| Standard debug APK | `./gradlew :app:assembleStandardDebug` | testers; installs from a browser, no SMS or notification access |
| Full debug APK | `./gradlew :app:assembleFullDebug` | sideload with `adb`; adds SMS, call history, notifications |
| Release bundle (Play) | `./gradlew :app:bundleStandardRelease` | Google Play; shrunk with R8, signed with the upload key |
| Release APK | `./gradlew :app:assembleStandardRelease` | direct download from your own site |

CI builds the standard release (unsigned) on every push, to keep the shrunk build working. Run it on a phone before
each release: R8 problems show only at run time (a missing native method, a page call that finds nothing).

## Signing

The upload key is never in the repo. Create it once and keep two copies offline:

```sh
keytool -genkeypair -v -keystore tune2ai-upload.jks -alias tune2ai -keyalg RSA -keysize 4096 -validity 10000
```

Set these in the environment (CI secrets) before building a release:
`TUNE2AI_KEYSTORE` (path), `TUNE2AI_KEYSTORE_PASSWORD`, `TUNE2AI_KEY_ALIAS`, `TUNE2AI_KEY_PASSWORD`.
Without them the release is built unsigned. Turn on Play App Signing so Google holds the app signing key and a lost
upload key can be reset.

Version: pass `-PversionCode=<n> -PversionName=<x.y.z>`; `versionCode` must go up with every upload.

## Before every release

1. `./gradlew test :app:testStandardDebugUnitTest` passes (CI).
2. Install the shrunk release on a phone and check: a model loads and answers; a folder indexes; Local intelligence
   search works; an SMS refresh finishes (Full build); the Continue button appears on a long answer.
3. Upload `mapping.txt` (CI artifact `tune2ai-studio-standard-release-mapping`) to Play Console so crash stacks are readable.
4. Roll out in stages: 10%, then 50%, then 100%, watching Android vitals.

## Google Play

- **Permissions.** The Play build must not declare `READ_CALL_LOG` (no permitted use) or `MANAGE_EXTERNAL_STORAGE`
  (restricted; use the folder picker). `READ_SMS` is allowed only under "SMS-based money management": declare it in
  Play Console with a demo video, and make spending the headline of the listing. Call history stays in the Full build.
- **New personal accounts** must run a closed test with 12 testers, opted in for 14 continuous days, before
  applying for production access.
- **Data safety form and a privacy policy URL** are required. Say that documents, messages and chats stay on the phone,
  and that a remote model (opt-in) receives only the chat text.
- **Generative AI.** Provide a way to report an offensive answer inside the app.
- **Licences.** Show model and library licences (llama.cpp, Tesseract, Llama/Gemma/Qwen terms) in About.
