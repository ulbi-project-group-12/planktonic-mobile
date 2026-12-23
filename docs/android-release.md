# Android release to Google Play (UL-521)

A tag `android-vX.Y.Z` on a commit on `main` runs `.github/workflows/android-release.yml`:

1. **verify**: the tag is `android-vX.Y.Z` (the app sends `versionName` as `X-App-Version`, which the
   api reads as `x.y.z`) and the commit is on `main`.
2. **play-internal** (GitHub environment `play`):
   - builds `:app:bundleRelease` with `versionName = X.Y.Z` and `versionCode = <run number> + 100`, so
     every upload is higher than the one before;
   - signs it with the **upload key**;
   - uploads it to the **internal testing** track with `android/scripts/play-upload.mjs`.

   The script uses the Play Developer API through a service account and has no dependencies. It
   inserts an edit, uploads the bundle, sets the track's release and commits.

```bash
git tag android-v0.2.0 && git push origin android-v0.2.0
```

Re-running a failed run reuses its run number. If the bundle was already uploaded, push a new
tag (`android-v0.2.1`) instead.

After the first release, never roll back to a build from before UL-615: it would send a queued message
without its files.

## Keys

- **Play App Signing** is on: Google holds the app signing key, and CI holds only the upload key.
  The app signing key's SHA-256 (Play Console → Test and release → App integrity) is the one
  `assetlinks.json` needs (UL-494), with the upload key's next to it for builds installed outside
  Play.
- **Upload key**: a keystore made once by the lead:
  `keytool -genkeypair -v -keystore upload.jks -alias upload -keyalg RSA -keysize 4096 -validity 10000`
  (a PKCS12 keystore: the key password is the store password, so both secrets hold the same value)
  It is stored base64-encoded in a secret. The workflow decodes it into the runner's temp
  directory and deletes it at the end. Passwords reach Gradle only through the environment
  (`app/build.gradle.kts`, `signingConfigs.upload`). Without the keystore, a release build stays
  unsigned, as in CI's check job.

## Secrets and variables

**Before adding any secret**, set the `play` environment's deployment policy to "Selected branches
and tags" with the tag pattern `android-v*`, and apply the `android-release-tags` ruleset
(`scripts/apply-repo-rules.sh`): only an org admin may create those tags. Those two are the gate; the
workflow's own checks come from the tagged commit and can be edited on a branch.

Put these in the `play` environment. Add required reviewers there if a person should approve each
upload.

| Name                                 | Kind      | Value                                                              |
| ------------------------------------ | --------- | ------------------------------------------------------------------ |
| `ANDROID_UPLOAD_KEYSTORE_BASE64`     | secret    | `base64 -i upload.jks`                                             |
| `ANDROID_UPLOAD_STORE_PASSWORD`      | secret    | keystore password                                                  |
| `ANDROID_UPLOAD_KEY_ALIAS`           | secret    | `upload`                                                           |
| `ANDROID_UPLOAD_KEY_PASSWORD`        | secret    | key password                                                       |
| `PLAY_JSON_KEY`                      | secret    | the service account's JSON key                                     |
| `PLAY_PACKAGE_NAME`                  | variable  | `app.<slug>`, hyphens as underscores (the release `applicationId`) |
| `PLAY_RELEASE_STATUS`                | variable  | `draft` while the app is still a draft in Play Console, then unset |
| `APP_DOMAIN`                         | variable  | required: the product domain (release builds call `app.<domain>`)  |
| `GOOGLE_WEB_CLIENT_ID`, `FIREBASE_*` | variables | build values of UL-529 and UL-520; unset turns the feature off     |

A run with any of the first seven missing fails with the list of missing names; it never skips.

## First release (once)

1. **Create the app.** In Play Console, create it with package `app.<slug>` and accept Play App Signing.
2. **Service account.** In Google Cloud, enable the **Google Play Android Developer API**. Create a
   service account and a JSON key for it. Then in Play Console → Users and permissions, invite its
   email with the release permissions for this app.
3. **First upload by hand.** The API does not see an app until it has one bundle. Upload the first
   bundle by hand to internal testing, built locally with the same upload key:

   ```bash
   cd android/ && ANDROID_UPLOAD_KEYSTORE_FILE=/absolute/path/upload.jks ANDROID_UPLOAD_STORE_PASSWORD=… ANDROID_UPLOAD_KEY_ALIAS=upload ANDROID_UPLOAD_KEY_PASSWORD=… ANDROID_VERSION_CODE=1 APP_DOMAIN=… ./gradlew :app:bundleRelease
   ```

   The bundle is `android/app/build/outputs/bundle/release/app-release.aab`. CI uploads
   from version code 101 (run number + 100), so the first tag never collides with it.

4. **Testers.** Add the testers' list to the internal track.
5. **Draft apps.** While the app is a draft in Play Console, uploads need `PLAY_RELEASE_STATUS=draft`,
   and a draft release reaches testers only after "Roll out" is pressed in Play Console. Once the
   app has left the draft state, unset the variable: releases then go out to testers by themselves.

## Rotating the upload key

If the upload key is lost or leaked:

1. Generate a new keystore (as above) and export its certificate:
   `keytool -export -rfc -keystore upload-new.jks -alias upload -file upload_certificate.pem`
2. Play Console → App integrity → Upload key certificate → **Request upload key reset**, and attach
   the PEM. Google confirms within a few days.
3. Replace `ANDROID_UPLOAD_KEYSTORE_BASE64` and the passwords in the `play` environment.
4. Update `assetlinks.json` (UL-494) if it lists the upload key's fingerprint.

The app signing key never changes, so installed apps keep updating.
