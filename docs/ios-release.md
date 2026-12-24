# iOS release to TestFlight (UL-509)

A tag `ios-vX.Y.Z` on a commit on `main` runs `.github/workflows/ios-release.yml`:

1. **verify**: the tag is `ios-vX.Y.Z` (the app sends the version as `X-App-Version`, which the api
   reads as `x.y.z`) and the commit is on `main`.
2. **testflight** (GitHub environment `testflight`, a macOS runner):
   - fails at once, naming them, when a secret or variable is missing;
   - writes the API key to the runner's temp directory and deletes it at the end;
   - `ios/scripts/archive.sh` generates the project, archives the **Release** configuration (prod
     bundle id `app.<slug>`, api `app.<APP_DOMAIN>`) with `MARKETING_VERSION = X.Y.Z` and build
     number `<run number> + 100`, then exports it with `ios/ExportOptions.plist`, which uploads it
     to App Store Connect. No fastlane. Between the two, `check-ats.sh` and `check-privacy.sh` check
     the archived app; a failed check stops the upload.

```bash
git tag ios-v0.2.0 <commit on main> && git push origin ios-v0.2.0
```

Only internal TestFlight testers get the build from this process. There is no staging app in
TestFlight.

No run has uploaded a build yet: the Apple account did not exist when this was written. Expect the
first tag to need a fix.

## Signing and keys

- One **App Store Connect API team key** does everything: signing and the upload. Signing is
  automatic. The distribution certificate is cloud-managed by Apple, so there is no `.p12`, profile
  or certificate repository to keep.
- Give the key the **Admin** role. Apple allows cloud-managed distribution signing to the Account
  Holder and Admins by default, and developers report that a key with a smaller role fails with
  "Cloud signing permission error". An Admin key can do far more than upload, so keep it only in the
  `testflight` environment.
- If an Admin key in GitHub is not acceptable, the other way is an App Manager key for the upload plus
  a hand-made distribution certificate (`.p12`) and App Store profile installed by the job. That
  changes `ios/scripts/archive.sh`, `ios/ExportOptions.plist` and the workflow; it is not written.

## First release (once, by the lead)

No key, certificate or password goes into the repository, a ticket or a chat.

1. **Apple Developer Program.** Join it (paid, yearly). Note the **Team ID** (developer.apple.com →
   Account → Membership details).
2. **App ID.** Certificates, Identifiers & Profiles → Identifiers → **+** → App IDs → App, explicit
   bundle id `app.<slug>` (the Release one, [ios/README.md](../ios/README.md)). Turn on
   **Associated Domains**. Without it, signing fails on that entitlement.
3. **App record.** App Store Connect → Apps → **+** → New App, iOS, with that bundle id, a name,
   the primary language and an SKU.
4. **A device.** Certificates, Identifiers & Profiles → Devices → **+**: register at least one
   iPhone or iPad by its UDID. Without one, the automatic-signing archive may fail with "Your team
   has no devices".
5. **Tag ruleset.** Do this before the key exists in GitHub, or anyone with push access could make
   the tag that opens the environment. `ios-release-tags` is already active in this repository:
   check that it is listed under Settings → Rules → Rulesets. Only if it is missing, an org admin
   creates it, with "Import a ruleset" → `.github/rulesets/ios-release-tags.json`, or:

   ```bash
   gh api repos/<owner>/<repo>/rulesets --method POST --input .github/rulesets/ios-release-tags.json
   ```

6. **Environment.** Settings → Environments → New environment `testflight`. Under "Deployment
   branches and tags" choose "Selected branches and tags" and add one rule of type **tag** with the
   pattern `ios-v*`. Add required reviewers if a person should approve each upload. Set this rule
   **before** adding the secrets.
7. **API key.** App Store Connect → Users and Access → Integrations → App Store Connect API → Team
   Keys → **+**, role Admin. Note the **Key ID** and the **Issuer ID** (above the list). Download the
   `.p8` file (possible once), put its whole text into the secret `ASC_PRIVATE_KEY`, then delete the
   file.
8. **Secrets and variables** of the `testflight` environment (never repository secrets):

   | Name              | Kind     | Value                                              |
   | ----------------- | -------- | -------------------------------------------------- |
   | `ASC_KEY_ID`      | secret   | the key's Key ID                                   |
   | `ASC_ISSUER_ID`   | secret   | the Issuer ID                                      |
   | `ASC_PRIVATE_KEY` | secret   | the `.p8` text, with its `BEGIN` and `END` lines   |
   | `APPLE_TEAM_ID`   | variable | the 10-character Team ID                           |
   | `APP_DOMAIN`      | variable | the bare product domain (builds call `app.<domain>`) |

9. **Universal Links.** Set `APPLE_TEAM_ID` for the prod web container too, so that
   `/.well-known/apple-app-site-association` names the app.
10. **First tag.** Push it (above) and watch the run.
11. **Testers.** App Store Connect → the app → TestFlight → **Internal Testing** → **+**, make a
    group (with automatic distribution) and add testers. They must be App Store Connect users of
    the team, up to 100. No review is needed. Each tester accepts the invitation and installs the
    build with the TestFlight app. External testers need Beta App Review and are not set up.

## After a run

- The upload is not the end: App Store Connect processes the build for some minutes before testers
  see it, and reports problems with it by email to the team.
- A TestFlight build works for **90 days**. After that, push a new tag.
- After the first two runs, look at Certificates, Identifiers & Profiles → Certificates. A clean
  runner has no development certificate, so automatic signing may make a new one on every run. If the
  list grows, revoke the extra ones and replace the signing in `ios/scripts/archive.sh` with a
  hand-made certificate (above) before the account's limit is reached.

## When a run fails

- **Before the upload:** fix the cause and re-run the failed job, or push a new tag if the fix is a
  commit.
- **After the upload:** a re-run keeps its run number, and App Store Connect refuses a build number
  it already has. Push a new tag (`ios-v0.2.1`).
- A macOS runner that is "not acquired" is GitHub's side: re-run.
- If the workflow file is ever renamed, run numbers start at 1 again: raise the offset in it.

## Undo

- **A bad build:** App Store Connect → the app → TestFlight → the build → **Expire Build**, so that
  testers can no longer install it. Then push a new tag with the fix.
- **A wrong tag:** only an org admin can delete it. Deleting the tag does not stop the run it
  started: cancel the run in Actions too. If the build was already uploaded, expire it as above.

## Replacing a key or a certificate

- **API key** (lost, leaked, or its owner left): revoke it in App Store Connect → Users and Access →
  Integrations, make a new one, and replace `ASC_KEY_ID` and `ASC_PRIVATE_KEY`.
- **Distribution certificate** (cloud-managed): the Account Holder or an Admin revokes it in
  Certificates, Identifiers & Profiles; the next run gets a new one. Builds already in TestFlight
  stay.

## Export compliance

`ITSAppUsesNonExemptEncryption` is `false` in both Info plists: the app uses only the system's
HTTPS/TLS and hashing. Revisit it before adding any other encryption (for example end-to-end
encryption in calls).

## Privacy manifest

`ios/App/PrivacyInfo.xcprivacy` is bundled in the app: no tracking, one "required reason" API
(`UserDefaults`, reason `CA92.1`), and the data the app sends to the server. The Swift packages the
app uses bring no manifest of their own and use no such API.

**The lead confirms this list** against the answers in App Store Connect → the app → App Privacy,
which must say the same. All of it is linked to the user, used for app functionality only, never for
tracking:

| Data type (manifest name) | What the app sends                                 |
| ------------------------- | -------------------------------------------------- |
| `Name`                    | registration and profile                           |
| `EmailAddress`            | registration, sign-in, password reset, email links |
| `UserID`                  | the account's session and ids in requests          |
| `EmailsOrTextMessages`    | chat messages                                      |
| `PhotosorVideos`          | photos and videos attached to messages             |
| `AudioData`               | audio files attached to messages (MP3)             |
| `OtherUserContent`        | attached documents and archives, workspace names   |

Left out, also to confirm: search queries (the server keeps no search history), and whatever the
server logs by itself (IP address, `User-Agent`). The app sends no push token, device id,
analytics or crash reports. Add them here and in the manifest when it does.
