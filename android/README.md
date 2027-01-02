# Android app

Native Android client: Jetpack Compose, Hilt, Room, Gradle Kotlin DSL with a version catalog. The
app skeleton (UL-510) holds the three environments, the light and dark themes, English and Russian,
the launcher icon and the "update the app" gate; the generated API client is UL-491. Sign-in and the
feature screens arrive with the later phase A tickets.

## Machine requirements

- **JDK 17 or newer**. Android Studio's bundled JBR works: on a Mac with Android Studio in
  `/Applications` and no `JAVA_HOME`, the Makefile uses it. Elsewhere set `JAVA_HOME`.
- **Android SDK** with the `android-37.1` platform and build tools 36.0.0
  (`sdkmanager "platforms;android-37.1" "build-tools;36.0.0"`, or Android Studio → SDK Manager). The
  Makefile looks in `$ANDROID_HOME`, else `~/Library/Android/sdk`, and writes the git-ignored
  `local.properties` for Gradle.
- Gradle itself is not needed: the wrapper (`./gradlew`) downloads the pinned 9.9.2 distribution and
  checks its SHA-256.
- GNU Make for the commands below (macOS and Linux ship it).

No Google Play account or signing key is needed: the release build is unsigned for now.

## Run

```sh
npm run android:run      # or: make -C android run
```

One command: it starts an emulator when no device is connected (the first AVD from Android Studio's
Device Manager, or `AVD=<name>`), installs the debug build and opens it. The debug build is the
**dev** environment: it talks to the api from `pnpm dev` on this machine, which the emulator
reaches at `http://10.0.2.2:3001`. For a phone on the same network pass the machine's address:
`./gradlew :app:runDebug -PdevApiUrl=http://192.168.1.10:3001`.

## Environments

| Build type | Environment | Server                     | Application id       |
| ---------- | ----------- | -------------------------- | -------------------- |
| `debug`    | dev         | `http://10.0.2.2:3001`     | `app.<slug>.dev`     |
| `staging`  | staging     | `https://staging.<domain>` | `app.<slug>.staging` |
| `release`  | prod        | `https://app.<domain>`     | `app.<slug>`         |

The hosts match the iOS app and `docs/server-setup.md`. The domain is never in the repository: pass
`APP_DOMAIN=example.com` to make (`make build-staging APP_DOMAIN=example.com`), `-PappDomain=…` to
Gradle, or put `appDomain=…` in `~/.gradle/gradle.properties`. A staging or release build made
without it still builds (CI has no domain), and the app opens on a configuration error instead of
calling a guessed host. The staging build is signed with the debug key so it installs next to the
store app; the release build is unsigned until the store build ticket (UL-521).

Plain http is allowed only in the debug build (`src/debug/res/xml/network_security_config.xml`).

## App Links

The sign-in letter links to `https://<web origin>/login/link#<token>` (UL-513), the password reset letter
to `/reset-password#<token>` (UL-813), the invitation to a private channel is
`/channel-invite/<slug>/<channel>/<invitation>` (UL-621). The activity has an `autoVerify` intent filter for exactly these
paths on the build's own host: `app.<domain>` for release,
`staging.<domain>` for staging (from `appDomain`). The debug build and a build without a domain name
`app-links.invalid`, so no link reaches them; type the code from the letter instead.

Android verifies the host with `https://<host>/.well-known/assetlinks.json`, which the web app
serves from `ANDROID_CERT_SHA256` (UL-494): it must list the certificate that signed the installed
build (Play App Signing for store installs, the upload or debug key for side-loaded ones). Check it on
a device:

```bash
adb shell pm verify-app-links --re-verify app.<slug>.staging
adb shell pm get-app-links --user cur app.<slug>.staging
```

A link opened while the user is signed in is not spent: the app says so instead of switching accounts.
A `next` path the link was requested with is kept for the signed-in screens as `AuthViewModel.destination`; the
invitation to a channel goes to `PendingChannelInvite`, as an opened one does.

The paths are the app's own: `assetlinks.json` names the app and its certificates, not paths, so a new
path needs a new app version and no change on the server. `APP_LINK_PATHS` in planktonic is for iOS only.
Versions without a path in their filter leave its links to the browser.

### Invitation to a private channel

- `PendingChannelInvite` keeps the opened link, `ChannelInviteViewModel` its dialog over the signed-in screens. In memory
  only: after the process ended the link is tapped again. One opened while signed out waits for whoever signs in next;
  from the moment of that sign-in, before any screen shows (`follow` in `AuthViewModel`), it is that person's, through an ended session too, and goes when somebody else signs in. The sign-in forms
  mention it only while it is nobody's. A damaged link, also one that is no valid URI, says "unavailable" without a request.
- The server tells the invited person nothing before they accept, not even the channel's name. An accepted invitation
  is deleted, so a second try gets the same 404 as a revoked one: after that, and after every answer that is not clear,
  the app asks for the channel itself. If the user is in, it opens; only a private channel counts, since anybody in the
  workspace may read a public one.
- The workspace is found in the stored list, or else in the server's, which then adds only that workspace and never leaves the open one (without a stored list the whole one is stored); it is switched only after
  the user is in the channel; the dialog says so before the press, with the name if the workspace is a stored one. The switch costs nothing written: a draft,
  chosen files and an open edit belong to their channel (`FeedViewModel`, `AttachmentUploads`) and wait there. The channel opens the way a tapped notification does. When the list of chats fails after
  the join, or the chats do not open the channel within 10 seconds (another invitation covers them, the switch does not take),
  the dialog says that the user is in, and trying again sends no second accept. A press counts only for the opening and the sign-in that the dialog showed.

### Password reset

- `AppLinks` keeps the open link, `PasswordResetViewModel` its screen, which `SessionRoot` shows in place of
  the others, signed in or not. A malformed token shows the same "doesn't work" screen as a refused one
  (410). A newer link replaces the open one, and a late answer about the old one is dropped; the same link
  tapped again keeps what was typed.
- The token and the passwords are in memory only: not in saved state, a log or a route. They survive a
  rotation. After the process dies the person opens the link from the letter again; the form says so. The
  link is cleared from the activity's intent once read. The system keeps its own copy with the task; the app
  ignores it when a saved activity is restored or the task is reopened from Recents.
- No `FLAG_SECURE` here: the passwords are always masked. Only a second factor that can be read sets it (`ui/SecureWindow.kt`,
  UL-717): the second step of the sign-in, and the key, codes and dialogs of the Security screen.
- Both requests use the public `Retrofit`: no token, and a sign-in that changes meanwhile does not stop them.
- The link does not say whose it is. After a success the app asks `GET /api/auth/me`. If the server has ended
  the session, its rejected refresh signs the app out, as at any other request; if it stands, it is another
  account's, and the screen names it. The app never signs out by itself here.
- A version that must be updated first hands the link to a browser by its package name
  (`ResetLinkInBrowser`): the default one, else the only one, else the only preinstalled one. If there is no
  such browser, or it did not open, the update screen lists the browsers and the person picks one: any app
  can declare itself a browser, so none gets the token unasked. Not the system chooser: where this app is
  verified for the link, it may be the only app offered there. A new password on its way is waited for, and the screen says so.

## Architecture

- **Offline-first** ([guide](https://developer.android.com/topic/architecture/data-layer/offline-first)):
  Room (`data/local`) is the screens' source of truth. Repositories write the network's answers into
  Room; UI and view models never call the network. Room exports each schema version to
  `app/schemas` (committed): changing an entity means a new version and a migration.
- **Screens** observe a `Flow` turned into a `StateFlow` with `stateIn(…, WhileSubscribed(5_000))`
  and read it with `collectAsStateWithLifecycle()`.
- **Hilt** wires it together (`di/AppModule.kt`). Every request carries `X-Client: android` and
  `X-App-Version` (the `versionName`, kept `x.y.z`).
- **Minimum version** (UL-493): the app stores `GET /api/config/mobile` and any 426
  `app.update_required` answer in Room, and the root gate shows the update screen while the app is
  older than the stored minimum. Offline, the last known minimum still applies.
- **Session** (UL-511): the token pair is encrypted with an AES-GCM key kept in the Android
  Keystore (`auth/TokenStore.kt`; EncryptedSharedPreferences is deprecated, so no library), the
  profile (`GET /api/auth/me`) is cached in Room. Every request carries the access token; on a 401
  OkHttp's `Authenticator` refreshes once, and parallel 401s wait for that single refresh
  (`TokenRefresher`, a mutex) instead of sending the rotated refresh token again, which the server
  treats as reuse and answers by ending the session. Calls that waited for a failed refresh fail with
  it. The refresh call has its own client (`auth/SessionClients.kt`): no authenticator, 20 seconds at
  most, and its own OkHttp dispatcher, since the waiting calls may hold every place of the shared one. Sign-out revokes the session (`POST /api/auth/logout`), then clears it locally,
  even offline or when no answer comes within 10 seconds. While it runs the button waits, also on a recreated
  screen (`AuthRepository.signingOut`, UL-1017). If Room fails in the erase, the person is on the sign-in screen
  all the same and `AccountCleanup` repeats it at once and at every start. A notice ("Email confirmed") belongs
  to the sign-in it was asked in and never shows in another; so do a form and its result. If Room fails when a
  session is stored (`SessionNotStoredException`), nobody is signed in and the form says "unavailable". What the
  server took for that session is spent: a password can be sent again, a two-factor ticket leads back to the
  password, a letter's link or code needs a new letter, and GitHub, Google, Apple and a passkey start again.
- **One sign-in per piece of work** (UL-783, `auth/SignInCalls.kt`): Hilt provides every API that needs a
  session only as a `SessionApi`, which can be called nowhere but inside `SignIns.bound { }`. The block
  belongs to the sign-in of the moment it starts, so put it around the whole action or job. Its requests go
  out only under that sign-in (`BearerTokenInterceptor` refuses one that names none), and once another
  sign-in begins or this one ends, neither an answer nor a failure comes back: the block ends with
  `SignInChangedException`, which `boundOr` turns into a quiet result. A token refresh keeps the sign-in.
  Whatever an answer changes on the device goes through `write { }`, which excludes the purge at an account
  change and is not cut by a cancellation. Take a repository's own lock inside `write`, never around it;
  keep requests and other `write`s out of it: a `write` or `SignIns.change` inside another one fails at once in
  a debug build, and in a release runs under the lock that is held already (`Mutex.alone`). Public routes use the plain `Retrofit`, without a token.
- **Adaptive layout** (UL-536): `ui/main/MainScaffold.kt` is a `NavigationSuiteScaffold` — a bottom
  bar on a phone, a rail from 600dp — chosen from the window size, never the device type, with
  "New message" in the primary action slot. Chats are list-detail with Navigation 3
  (`ListDetailSceneStrategy`): side by side when the window has room for two panes, and then the
  conversation has no back arrow. The open conversation is saved state and survives rotation,
  folding and resizing. The manifest never locks orientation or size (`ManifestTest`).
  `AdaptiveNavigationTest` checks compact, medium and expanded under Robolectric and takes
  Roborazzi screenshots (`make screenshots` records them into `app/screenshots`).
- **Workspaces** (UL-515): the list is cached in Room and replaced by the server's on refresh; the
  current workspace's slug is kept in preferences and restored at launch, falling back to the first
  one when the user no longer belongs to it (403/404). The switcher sits in the chats top bar. An
  invitation link (`/invite/<token>`, from an App Link once UL-494 lands, or pasted) waits in memory
  through sign-in and is accepted right after; the token is a secret and is never persisted or
  logged.
- **Project tasks** (UL-635, UL-637, UL-1048): the Tasks tab picks a project in a row under its top bar — the in-memory
  `ProjectRepository` is filled from the same project-list answer as the chats, so projects without
  channels are there too — and shows that project's tasks by number: key, title, status, assignee and
  due date. The choice is kept per workspace for the sign-in, in memory. `openTask` is the one way to a
  task: it switches to Tasks and puts `TaskKey(projectKey, taskKey)` on that tab's own Navigation 3 back
  stack, which a workspace switch resets to its root. The card shows the head, the plain
  selectable description and the source message, whose "Open in channel" opens the channel (there is no
  route by message id); in a channel the reader cannot read it is a line of text without the link, with or without ids.
  New task takes a title (80 UTF-16 units) and description (1000); the
  POST goes once per press through the single-shot client. Text typed meanwhile is never thrown away.
  - A lost answer makes no second task (UL-1063). The request carries a `clientRequestId`, kept by the same `CreateAttempt` as
    for a group (UL-1061, below) until it is known what became of everything sent under it: also when the text or the project
    changed, the sheet was closed, the workspace switched or the activity ended. `TaskAttempts` has one for each sign-in, workspace
    and form, which is a project's list or a message, as on the web; the sign-out clears them. A sheet opened again without a kept
    text starts with what was sent last.
  - A 201 opens the task, also the one that the first try made. A 409 `task.client_request_id_reused` says that a task was made of
    something else: the sheet offers "Open WEB-7", or says that it is unavailable, and only another press, not within 500 ms, makes a
    separate one with a new key. "Open" asks for the task itself when it is not here, and only a 403 or 404 makes it unavailable.
    An answer that nobody saw counts as a lost one: the sheet or the workspace was left, or the shell never came to the task.
    Until it did, the text is kept with its doubt, also for the next process.
  - The key ends with the process. The text comes back with "may have been created before the app closed": a press then can make a
    second task, and the reader is sent to the list. Nothing looks for a task with the same text any more.
  - What the sheet has to say is above its button, which does not move, and scrolls where there is little room (`ui/Notices.kt`,
    shared with "New message").
  The card changes its fields one at a time. `tasks/TaskFieldSave.kt` is the rule of one save, without requests, the same as the web's
  `use-task-field-mutation.ts`: a version conflict caused by other fields is sent again (three times at most), one in
  this field shows the other's value with the reader's own beside it. `tasks/TaskEditing.kt` keeps the values that run or
  failed for one sign-in and workspace, whichever store shows it, in memory only. Such a value is never written into the
  server's copy: `WorkspaceTasks.item` and `rows` lay it over for display, so the card and the row cannot differ. A field
  has one save at a time, also after the task was taken away or the workspace switched, until the old request answered.
  A save asked before a 403/404 only frees its field when it answers: whatever it brings is no evidence of the task, the
  list and the card are read again. Before a request is written to its connection it is asked once more whether it may
  leave: not after a refusal, and the repeat after a conflict not after a workspace switch either.
  After a lost answer the card says that the change may have been saved until a read tells. `TaskSightings` keeps the
  newest version any answer brought: an older list or card never replaces it.
  The title and the description are typed in place, as plain text like on the web, and trimmed and limited as the contracts do
  it (`TaskDraft`); an empty text clears the description. The base is what the reader saw when the editor opened, so a change
  made meanwhile shows as a conflict and never touches what is typed. A draft lives beside the kept values: it outlives the
  card and a workspace switch. After a 403/404 what was typed waits unseen, the screen says so, and it is back with the
  task; a sign-out drops it. An editor in which nothing was typed closes with its card.
  `ui/tasks/TaskTexts.kt` writes the typed texts, saves that are out included, into the saved state for a process that ends:
  they come back as drafts over the same base, nothing is sent by itself, and a read that shows the text closes its editor. What
  the former process sent and saw is not known any more (`TaskBase.isRestored`): a version conflict over such a base always asks,
  also when only another field changed, unless the server has the typed text. They share the 20,000 characters below with the new tasks. Of each its base and its beginning are saved (all of a text that the server
  would take); beyond 8,000 characters of these the texts changed longest ago are in memory only. The card says so.
  `ui/tasks/NewTaskDrafts.kt` keeps the unsent text of each workspace and project (ten at most; one more
  drops the text changed longest ago) until it is sent, dismissed or signed out, also for a process that ends:
  in the saved state, for the same sign-in, within the room of `SavedTexts` and 20,000 characters for all texts of tasks together (`TaskTextRoom`). The beginnings (200 of the title, 1,000 of
  the description) are always saved and counted first; the rest goes to the texts changed last. Of a text over 10,000
  characters, or without room, only the beginning is saved, and the sheet says so before and after. A doubt is
  kept with the text, and the next process takes it back neither for an edit nor for a later refusal. A sheet
  restored without its list waits for it when Create is pressed; nothing is sent without a press.
  The project list's failure is its own: it is stored when that list was read, whatever becomes of the chats
  read with it, and only the newest request says whether it failed.
  `tasks/TaskRepository.kt` belongs to one sign-in and workspace and keeps tasks in memory only: they are
  not stored for offline use. What is loaded stays on screen, also when a refresh fails; a 403 or 404
  takes the project or task off the screen until a read asked later succeeds, also a task that an older list
  answer still has.
  - A refusal counts whoever hears it (UL-1095). A 404 or 403 of the workspace (its lists, people, presence, saved messages, the
    choice of it) closes all its projects and its chats (UL-1100, below), and neither the tab nor the sheet of a message names them any more; a project's channel list, a new channel, a save, a new task and the pickers close that
    project, and so does a project list that lacks it or says that the reader is not in it (`canCreateChannel`), and `project:removed` of any workspace. Requests about
    other people count only with `workspace.not_found`. A 403 with a code of the account (`auth.`, `platform.`, `impersonation.`),
    a 403 or 404 without a code (of a proxy or a deploy, since the api gives each a code: `isRefusal` in `tasks/TaskAccess.kt`, the one rule for workspaces, projects and channels),
    a refusal of the message a task is made from, no connection, a 5xx and a time limit close nothing. All of them end in
    `TaskRepository.workspaceRefused` and `projectRefused`; a new request about a workspace goes through `hearingWorkspace`.
  - `tasks/TaskAccess.kt` keeps it for the sign-in, also for a workspace that is not on screen, by the moments of asking and
    hearing. A refusal of a project asked for before the reader was last let in closes nothing, and what is open is read once. Any other,
    and each one of the workspace (UL-1100), closes, and each one heard makes what is out by then worthless. Only a list, a card or a project list asked for after the
    last refusal was heard opens. `WorkspaceTasks.block` says whether and why a project is closed.
  - What is refused is read again by itself a few times at most (`WorkspaceTaskStore.begin`): then only the reader, an event, a
    reconnect or the next project list asks. A return renews them, unless one of these reads was itself refused in between. A new task is not sent for a closed project, also after a wait for a token or from
    another workspace; a press there reads the list first and sends only if that let the reader in. Typed texts stay.
  This is the deliberate exception
  to Room as the source of truth: the API hands out one unpaged project list whose membership and versions
  only the server knows, there is no offline task write to reconcile, and a stale copied list must never
  stand in for access the server has since taken away. Reads of one list or card never overlap (one out,
  one waiting). `task:updated`, `project:added`, `project:removed` and a reconnect start the matching
  reads without the realtime handler awaiting them; a project missing from a later project list loses its
  tasks at once, and a lost channel takes the source block off its cards until they are read again, whether or not
  Room could delete the channel. A deadline turns overdue on the minute (`TasksViewModel.now`, one clock for the list
  and the card, still while no screen shows it), as on the web and in iOS. Task
  links from outside the app are UL-994; assignee, priority and due date at creation are UL-995.
- **My work** (UL-661): the first of the two sections of the Tasks tab, beside "Projects"; which one is open is in the saved state of the signed-in
  shell. It has the reader's open tasks of all projects of the workspace, grouped by project in the server's order, and the messages that mention
  them, 50 at a time with "Show older mentions". Each half has its own failure and "Try again". A task opens its card, a mention its channel at the message, a reply
  its thread. A task opened from elsewhere switches to "Projects", so back leads to its project. Review requests are not there (UL-1003).
  - The tasks are one more read of `WorkspaceTaskStore` (`TaskRead.MineRead`), under the same lock and rules as the lists. The mentions are in
    `chats/MentionRepository.kt`, in memory. Both are read when the section appears, on a pull and after a connect; while it is on screen also after what may have
    changed them (task and project events, a save, an edited message of a row). No event tells of a new mention.
  - A row shows only if its answer was asked for after the last loss of its workspace, project and channel was heard. A lost row is thrown away, one read follows,
    and only a later answer brings it back. A list of projects that lacks one counts against every answer that was on its way then (`TaskRepository.lostAt`), also when the project was
    not known here. So does a refusal that was asked for before the last good answer: it closes nothing, as nobody knows which the server gave last, but the project's tasks and mentions go here until a later answer. A mention does not name its project: that of its channel counts, as the lists named it, and for a channel that no list has had any lost project does.
  - `/tasks/mine` has only tasks of projects the reader is in, so an answer asked after a refusal opens those projects and the workspace again. Reads that nobody asked for are at most four in a row, then the screen offers "Try again".
    A project that is back has the mentions read again too (`TaskRepository.returnsOf`). `workspace.not_found` closes the workspace at once, whichever request about its tasks hears it.
  - A refresh that failed stands in the place of the half's title, which has the room for it from the start, so no row moves under a finger. It is then the half's heading for TalkBack (UL-1110).
  - Mentions in a channel that is closed here do not show. If there are no others the screen says so, and not that nobody mentioned the reader.
- **Notification centre** (UL-671): a bell on the list of chats leads to the reader's notifications from all their workspaces, newest first, 30 at a time with "Show older".
  It takes the place of the list (`NotificationsKey` under the open conversation), so back from a message leads to it, and on a tablet the conversation stays beside it.
  `notifications/NotificationRows.kt` alone reads the wire: one text and one target for each type, and "New notification" for a type or a payload it does not know, so no row fails its page.
  A review request is one of those, since the pinned API document has no `pullRequest` yet (UL-1003), and a standup reminder leads nowhere, as the app has no standup screen.
  - `notifications/NotificationCenter.kt` keeps it in memory, by the rules of "My work": a row names its channel, task or project only if its page was asked for after the last loss of the workspace,
    project and channel was heard. A lost row stays in its place, says that the reader can no longer see it and leads nowhere; one read follows, or once the place is open again if it is closed here. Only a later answer names it again.
    One task or message that is gone (404) takes all rows that name it, whoever heard it: `TaskPlaques.lostAt` and `missingAt`. A message that is found deleted takes its mentions, and not the rows of its thread.
    A refusal counts whoever heard it: a channel's goes through `MessageRepository.noteRefused` and is kept by `TaskPlaques.refusedAt`, also when nothing of the channel is on the device ("Open original" of a forwarded message). "My work" asks the same.
  - It is read when it appears, on a pull, after such a loss or return and after a connect: all pages that are here, swapped in at once. The cursor is an id in the order of time, so new rows move no older page.
    What its rows do after a connect is "Lists after a connect" (UL-1122), below. Nothing is repeated by itself after a failure, except once when the server is found to answer again, and what waited for a 429. A press of the reader that waited for an older page is read when that page is dropped.
  - A tap asks the server for that one message (`Forwards.find`) or task (`TaskRepository.find`) first, one at a time. Then a message goes the way of a tapped push (`PendingPushOpen`, now with a place in the conversation or a thread), a task by
    `TasksViewModel.openTask`; both put its workspace on screen first. It yields to any newer wish of the reader (`ChannelOpenings`), and after "Couldn't open" it neither switches the workspace nor opens. A workspace that is there already is chosen again (`workspace/EnterWorkspace.kt`), so an older wish does not take it back. A switch that the screen has not shown is taken back also when a newer wish cancels the one that made it, and the shell asks once more whether a task is still wanted when it takes it (`TasksViewModel.takeOpenedTask`). A refusal with a code, or "not found", turns the row; any other failure offers "Try again". Replies open their thread, not one reply in it.
  - Whoever is at the top of the list goes on seeing the newest row. Further down nothing moves, and "New notifications" leads to the top, also for rows that came while the reader was in a conversation. What failed stands over the end of the list, so it is seen from everywhere and moves no row.
  - **Unread** (UL-1005): the bell has the number of unread notifications of all workspaces, "99+" above 99, as on the web. It is the server's own number (`unread-count`), and nothing is added or subtracted here: after `notification:new`, `notification:read`, an answer to a reading, a connect and the opening of the list it is asked for again.
    One request at a time, and what comes within 300 ms is one. What came during a request brings one more after it, and a connect ends the one that is out. A failure keeps the last number and is repeated after 10 seconds, then with a growing pause up to 5 minutes; a 429 of any request here holds it back. Without a connection (no network, in the background) events, repeats and the end of a pause ask nothing, and the next connect does; what the reader does still asks. It counts the rows that the reader can no longer see too, as the list shows them.
  - `notification:new` has the whole row, which takes its place among the ones that are here, without a request. It names a place no more than the newest page that is here may (an event can be older than a loss). What comes during a read is put in again after it.
  - A tap marks the row as read at once and opens it as before, whatever becomes of the opening. The check mark, or "Mark read" in TalkBack's actions, marks it without opening, and so does a tap on a row that leads nowhere, which also ends the opening of another row. Looking, scrolling and a system notification mark nothing. If the server does not take it the row is unread again, and "Couldn't mark" offers "Try again"; nothing repeats it by itself.
    A row that was read one by one stays read, whatever an older answer says.
  - "Read all" waits for the server, whose moment decides: what comes meanwhile stays unread. Rows of before that moment show as read, and the list is read once more, since one that was committed late may still be unread. The same moment told again changes nothing.
  - Reading here takes no system notification away: those are of messages, one for a conversation, and go by a tap, with their channel or with the sign-in (`push/MessageNotifications.kt`).
- **Tasks from messages** (UL-643): "Create task" in a message's menu (and as a TalkBack action) opens the New task sheet
  with the message's first line as the title and all of it as the description (`tasks/TaskSourceText.kt`, the web's
  `source-text.ts`), the channel's project picked if the reader can create tasks there. The sheet's text belongs to that
  message, and is kept, lost and warned of as in the other one. While the request is out nothing in it changes. It does
  not leave when the message was deleted, its channel archived or lost, or the project lost; that is asked again after a wait
  for a new token. A repeat after a lost answer may leave for a message that is gone, since the task can exist, but not with a hidden text. The texts quote the message, so they are hidden while the reader is out of the channel or
  that is not known yet (a sheet closed then keeps them). From the menu or restored, it opens once Room has said, or
  after half a second with a progress mark instead of the texts; any other press of the reader before that, or another tab or screen,
  ends it. A text put away before the channel's project was looked up has it looked up by the next sheet. The reader stays
  in the feed: "Task WEB-12 created" offers "Open" in that workspace only.
  Under the message are the tasks made from it. `tasks/TaskPlaques.kt` lies over every row as `ReactionLedger` does,
  wherever the row is: in Room, in a window or on screen. A history page has all tasks of its messages; `task:created`,
  `task:updated` and the answers about tasks add to the page asked for last, the newest version wins, and each request
  counts from the moment it went out. An answer that contradicts a page asked for later has the channel read once more.
  After a project, a task or a channel is lost nothing of it shows until a history page asked for later has it: no other
  answer brings back what only an event told of. Events of every workspace are taken, since the stored rows of all of them
  count as current while the connection is up; task keys are unique per workspace only.
  Room is written by one rule: after anything was told, all rows that may have a task are compared with what the ledger
  says, and those that differ are written. What a former process stored shows only once this one was told of it, by a page
  with the row or a list with the project: that process may have ended after a loss and before Room took it.
- **Channels and direct messages** (UL-516): `chats/ConversationRepository.kt` caches each
  workspace's conversations in Room — the channels of every project (`GET …/projects`, then
  `GET …/projects/:key/channels`, archived ones marked), then direct messages and groups — and the
  chats tab shows them under sticky section headers. The list refreshes when the workspace changes,
  when the app returns to the foreground and on a pull; realtime events (UL-518) will refresh it
  too, never polling.
- **Archived channels** (UL-834): they are stored (`ConversationEntity.archived`, schema 9) and not
  listed. An open one, from a notification or archived while open, is named with "Archived" under the
  name and stays readable, with its unread state and read marks. The composer keeps the typed text and
  the attached files, takes nothing more and says why; edit and delete are not offered (an own message that never went out can
  still be discarded, on the device only, but not sent again until a restore; a picker's answer that is
  here before the stored mark waits for it), and
  `FeedViewModel` refuses them too, without counting a refused tap as writing (UL-938). A message that
  was waiting to be sent stays "not sent". An upload the api refused (403, 404) offers Retry, so that
  the file can go after a restore. A list read that shows the channel restored undoes all of it.
  `channel:removed` deletes the row, and the name with it.
  - What "New message" or "New channel" made before the last refusal of the workspace is neither listed nor opened by its answer, also when the workspace is
    open again or the shell was about to take it (UL-1110, `ConversationRepository.mayBring`): only a list asked for after the refusal names it, and the answer
    opens it only if that list has come already. Otherwise the answer counts as lost: the sheet stays with who was ticked or what was typed, the next press for a
    group finds the one that was made, and "New channel" names the channel once a list does.
- **New channel** (UL-619): each project has a section in the chats, also without channels, from the in-memory
  `ProjectRepository`; with its list known, a channel of a project that is not in it is not shown. A project with
  `canCreateChannel` has "+" in its header. The sheet (`ui/chats/NewChannelViewModel.kt`) sends one POST per press
  through the single-shot client, always with `type`, and not before the stored list was read. After a 201 the channel is
  listed from the answer and opened. If the user asked for something else since the press (a notification, another sheet, tab
  or conversation), it is not opened: a notice names it, with "Open", once no sheet covers it. In another workspace it is only listed.
  A removal noticed after the POST was sent, by an event or by a list that lacks the channel again, is newer than the 201
  (`ConversationRepository.asking`), also until the shell takes it: then it is neither listed, opened nor told. The route has no idempotency key: without a clear answer
  the sheet says that the channel may exist, reads the list once and names a channel of that name that the project did not
  have before, with "Open it"; nothing is opened by itself. A name is unique in the workspace, so another press cannot
  make a second channel of it. A 403 or 404 takes the right or the project off the chats until a list asked later says otherwise
  (`ProjectRepository.observeForChannels`), and the project's tasks as well. A 429 is waited out. The text is kept like that of a new task (`NewChannelDrafts.kt`):
  through rotation, a workspace switch and the process's end, until it is sent, dismissed or signed out. With it is saved
  one list of the channels from before the first lost answer, of at most 6 000 characters for all drafts; a longer one is not
  saved, and the next process says that a channel may exist without naming one. No event announces a new channel: others see it
  at their next list read.
- **Projects** (UL-631): the header of a project in the chats opens its overview, and "New project" is in the menu of the workspaces for those whom `canCreateProject` allows. The three screens
  (`ui/projects/ProjectScreens.kt`) stand in the chats tab, each for its workspace; another workspace closes them. The overview leads to the project's tasks; members, stand-ups and decisions get their links with their screens.
  Rights are the server's: `canEditProject`, `canReadTasks`, `canCreateProject`, read again after `project:changed`, `workspace:changed`, `project:added` and a connect. A failed read of `canCreateProject` is repeated after two seconds, doubled up to a minute, while its workspace is open; not without a connection. Texts and the key follow the web (`ProjectTexts.kt`).
  - `projects/ProjectPages.kt` reads and saves one project. A 404 by whatever request, `project:removed`, a list without the project or a refused workspace hides it at once, until a read asked later succeeds; a 403 or 404
    without a code decides nothing. It has its own `TaskAccess`, since a workspace admin sees projects whose tasks are closed to them (`ProjectWord` is what the tasks tell it). A 403 of a save takes the right only.
    After a connect the page goes by "Lists after a connect", with 10 s instead of two (`PAGE_LIMIT_MS`, as the web's pages); what is typed stays in view, and saving waits.
  - A save sends only what was changed, with the stored texts the person has seen (`expected`, at most 10). A 409 `project.version_conflict` saved nothing: both texts are shown, and "Save mine" agrees to the one that was shown, no newer one.
    A text whose answer was lost is added to `expected`, so it is nobody else's. Typed text stays through Back, rotation, a live event and the process's end (`ProjectDrafts.kt`: the five forms changed last) until it is saved or discarded.
  - `projects/NewProjects.kt` creates. The route has no idempotency key, but a key is one in the workspace: after a lost answer the project of that key is asked for, and named if it has the name that was sent and was not in
    the list before. Another key is not sent before that is known. The offer goes when the project or its workspace is refused; an answer asked before a refusal says nothing, in all of `projects/`. A request that the server takes up only after that check can still make a project: nothing tells that one, but the list shows it.
- **Members of a workspace** (UL-627): "Members" in the menu of the workspaces opens the list, in the chats tab like the screens of projects (`ui/workspace/WorkspaceMembersScreen.kt`). The dots are those of `PresenceRepository`;
  where presence is not known there are none. People whose account is blocked are not asked for.
  - `workspace/WorkspaceMemberRights.kt` copies the rights of the api's `access.service.ts`: the owner changes roles between admin and member, removes anybody else and hands the workspace over to them, an admin removes members. A role that the app does not know gives nothing.
    What the menu of a person offers is a list of `MemberAction`.
  - `workspace/WorkspaceMembersRepository.kt` shows nothing before the server said it. Rows and the reader's role come from one read, asked for after the last connect, refusal and answer to a change. A change goes out once; a 403, a 409,
    a person who is gone and a lost answer are followed by exactly one read, and a 403 takes the controls at once. A removal repeated after a lost answer that finds nobody is done.
  - **Handing the workspace over** (UL-1019) is one more change of that class (`transfer`), with a dialog that stays until the server said yes. It may ask "Confirm it's you", and goes out once more after that. Closing the dialog, leaving the
    screen, another workspace, a refusal and a sign-out end it: nothing more is sent, and what the server has already is told in the list. Only the 200 changes the two roles on screen, and one read follows. After a lost answer that read
    tells whether it was done, and a repeat is safe: the server answers a former owner the same and does nothing.
  - `workspace:changed` takes the controls until the role is read, but not for the reader's own transfer, whose event comes about when its answer does: while the request is out the event waits for the answer and its read; the first one within ten
    seconds after the answer only brings a read.
  - A refused workspace goes the way of all (`hearingWorkspace`); after a connect the rows go by "Lists after a connect".
- **One way to open a conversation** (UL-619): a tapped notification, an accepted invitation, "New message" and "New channel"
  hand it to the shell through `chats/ChannelOpenings.kt`. Each wish has a number from the moment the user asked, and the
  newest wins, whichever is ready first; a conversation or channel just created also gives way to a newer wish that has led nowhere yet.
  Another tab, conversation or sheet is a wish too, but not where the shell goes by itself. `MainScaffold.onPlace` tells
  which, and what is open now: a notice is left out only while its channel is on screen. A row of the list, a saved message (UL-606), a mention (UL-661, a reply with
  its thread: `OpenRequest.threadRootId`) or the channel of a task opens at once, without the hand-over, and counts as a wish that was reached (`onOpen`): nothing asked
  for before opens over it. The
  shell asks again when it takes one (sign-in, workspace, order, not lost since), and whoever asked is told once whether it opened.
- **New message and group conversations** (UL-625): the sheet lists the workspace's people without the
  user, with a search. One person ticked opens the direct message (`POST …/direct-messages`), two to 49
  make a new group (`POST …/group-conversations`). While that request is out the sheet cannot be closed
  (it ends within 30 seconds at the latest). It goes through a client that never resends by itself (`singleShotClient`).
  - A lost answer makes no second group (UL-1061): the request carries a `clientRequestId`. `CreateAttempt` (`data/CreateAttempt.kt`,
    for any api with such a key) keeps it while it is not known what became of everything sent under it: also when other people
    are ticked, the sheet is closed, the workspace is switched or the activity ends. `GroupAttempts` has one for each sign-in and
    workspace, and the sign-out clears them. In memory only: after the process ended a repeat can make a second group.
  - A 201 opens the group, also the one that the first try made. A 409 `channel.client_request_id_reused` says that a group
    with the earlier choice exists: the sheet offers "Open conversation", or says that the user has left it, and only another press makes
    a separate one, with a new key. A press within 500 ms of that is taken for a double tap. A refusal (4xx but for 408, or a request that
    never left) frees the key only when nothing earlier is in doubt. A sheet that is taken away while its request is out counts as a lost answer.
    So does a 201 until the shell shows the group: a newer wish or a removal can keep it from the screen, and the next press then finds it.
  - An api from before the key ignores it, and the app cannot tell: the words say "should" and "may".
  - "Open conversation" opens a listed group at once, and asks for any other or closed one itself (`GET …/channels/:id`): only its 403 or
    404, or a `channel:removed` heard meanwhile, says that the user is out, unless a read asked for after that removal has had the group.
    A list that lacks the group is no removal.

  "About channel" of a group
  (`ui/chats/ChannelInfoScreen.kt`) shows the other participants and "Leave group"
  (`POST …/channels/:id/leave`, asked for confirmation). A `channel.not_found` means the user is out already; after another 404, a 408, a 5xx or a
  timeout the app asks for the group itself (`GET …/channels/:id`), where again only `channel.not_found` confirms, and the POST is
  not repeated. A list that lacks the group never deletes its unsent messages. An answer counts only for the
  membership it was asked about (`RealtimeSync.Membership`: removals, listings, what `ChannelAccess` counts, live events of the group, and every tap that changes what a leave deletes (typed, sent, attached, removed, edited)): once
  that has changed, the group is asked for again, since the user can be back (UL-938; the cases are in a table at
  `GroupMembership.leave`). The last comparison, the deletion and closing the chat are one step, with the locks of Send and of the lists taken before the comparison
  (`MessageRepository.leaveChannel`). A tap counts at once, also the one that opens the camera or a file picker. When the server says "out" to a question asked after
  the tap, the message goes with the chat, as does what is typed, sent or attached after the comparison. `ChannelAccess` counts
  every successful answer of a channel's own routes in the session's HTTP client (`NoteChannelAccess`; not the answer to
  the leave itself) and every answered list that has it, also when that list is never stored. Messages, history and the
  list row are deleted in one transaction: when it
  fails they all stay, and so does the chat with its draft; only the attached files are gone, whose uploads end first.
  They are deleted later then, see "Removals that Room could not finish" below.
  Known limit: a return of which the device got no sign before the comparison does not stop a confirmed leave. This is accepted:
  the user pressed Leave and the server said that they are out.
  One rule holds everywhere: any sign of the user in the group (a read, a list that has it, a tap) needs a clear answer to a later
  question, and without one the leave fails. Only the leave's own `channel:removed` after a 204 changes nothing,
  and after a 204 live events need one such answer and count no more once it says "out", so a busy group does not fail a normal leave. "In the group" ends the leave at once. The app asks at most twice,
  and once more when the sign came while the deletion waited for its locks; one that comes after that fails the leave, for another try. A leave without a clear answer is finished later, see "Removals that Room could not finish" below.
  After a failed leave "About channel" stays open without the list row, for another try, until a removal has emptied the device. What leaves the device is what
  `channel:removed` removes, through the same code (`chats/GroupConversations.kt`). Leave goes to the
  workspace the group was read in, and a confirmed leave removes the group whatever is shown by then.
  A workspace switch closes "About channel" and a request for a new conversation; after a sign-out a
  late answer changes nothing.
- **Unsent messages and the leave** (UL-939): the question names what a leave deletes, before the usual text. Unsent
  messages are the rows of the channel that are not `SENT` (queued, failed, being sent), as `MessageRepository` lets the
  signed-in user read them (`GroupMembership.observeUnsent`). The draft is the text in the composer or in a thread
  of the channel, an open edit or a chosen file; a stored one counts too, also of a thread not opened since the start. It is followed only while "About channel" is shown, and a failed read is tried again after a growing
  pause. Until the first answer the usual text shows. The draft is known (see Drafts) while
  another screen or tab is shown. The shell notes in its saved state only that an edit was open (`ui/feed/ComposerDrafts.kt`):
  after the process ended the edit counts until the feed's model has restored it. All of it follows changes while the dialog is open. When Room
  or the drafts cannot be read, or are not read yet, the question says that unsent messages and drafts will be deleted. The leave itself reads none of this.
  Groups and private channels can be left; a public channel is everybody's in the project.
- **People of a project channel** (UL-621): "About channel" of a channel shows its people and, for whom the server says
  `canInvite`, the pending invitations with their links, "Invite someone" and "Remove" (`canRemove`). These rights are
  the channel's own admins', not the workspace's, and are never worked out from a role. Nothing of it is stored on the device.
  `ChannelMembersViewModel` makes one change at a time, stops a read that is out when a change starts, and reads again after it: a missing
  answer is settled by that read, or the text says that it may have happened, also when the right to see
  the invitations went with the answer. What it says of a change ends when the screen is left, not with a rotation or in the background. A 403 or 404 takes everything off the screen until
  a later read works; `channel.not_found` also reads the list of chats, which takes the channel from the device (UL-902). A new role comes with `channel:changed`,
  so a stored list with the channel reads the people again, at most every 5 seconds and after a `Retry-After`.
  The invited person gets no notification (UL-1009): the admin sends the link. Leaving a private channel is the leave of a group with its own texts;
  when the last admin leaves, the server hands the role on.
- **Removals that Room could not finish** (UL-902): a lost channel (`channel:removed`, or a confirmed leave) is noted in
  its own preferences file (`chats/PendingRemovals.kt`) before its messages are deleted, and the note goes once they are.
  Whatever is left is deleted at the next start, connect or stored list (`realtime/LostChannels.kt`), but only after the
  server has said again that the channel is lost, and under the locks and the comparison of a leave; without a clear
  answer
  the messages stay and the note waits. The request to leave is never repeated. Only the server drops a note without
  deleting: a successful read (GET) of the channel or a list with it that was asked for after the note. Writing there,
  the server's answer to a write and live events do not, since the chat may still be open and an event late; one that
  comes while the server is asked makes the app ask again the next time. A note belongs to its sign-in and goes with it.
  A leave is noted before its request (UL-941) and the note stays unless the leave worked or the server says "in the
  group", so one whose answer was lost, or whose process ended, is asked about in the same way. While the leave is out
  its note is held: no read or list drops it, since the server may not have come to the leave yet.
- **Channels lost without the event** (UL-889): the user can be removed while the phone is offline or the app closed, and
  `channel:removed` never comes. `LostChannels` asks the server about every channel that has something on the device
  (messages, a loaded feed, the user's drafts, attached files) and is in no stored list, or whose feed the server refuses, which on a
  connect also finds those of a workspace that is not open. These are only reasons to ask: the answer to a read of the
  channel itself (its messages, `limit=1`) decides, and only a 404 `channel.not_found` or a 403 with a `channel.` code
  is a loss. Nothing is asked because of a list that failed or that an earlier process stored, nor before the first list
  of the open workspace; an archived channel is listed. What goes is what `channel:removed` removes, through the
  deletion of a leave (`RealtimeSync.removeMembership`): one transaction, noted before it, repeated when Room refuses.
  The files go once Room has committed (those of a leave go first, UL-938). An open chat stays open and empty with its
  draft, as after the event. An answer that something overtook (`RealtimeSync.Membership`: a list with the channel,
  stored or not, a direct message opened again, an accepted invitation, an upload link, a push of a message, a live
  event, a tap, a message, a file; and an event that a list changed around the channel, also when the list read for it
  fails, or that the user came into a project, for which no list is read) deletes nothing and is asked for again. A
  leave does not count the pushes and these events: some are still on their way when it has worked. Every leave that
  began or ended, every removal noted, done or taken back makes the answer too old as well, whatever became of it: a
  count per channel (`PendingRemovals.changes`), read before the app looks at what is on the device and compared under
  the lock of the notes, in one step with the last comparison and the deletion's own note. A leave that begins after
  that keeps its own note: a deletion that is done takes only its own away. Messages kept for another account are not
  touched (UL-876); those that Room could not put aside yet are put aside in the deletion itself, for `channel:removed`
  and a leave too, or nothing is deleted. What is added to the open chat while the channel is being deleted, or after,
  was no part of the question: a message sent in that moment goes back to the composer, a later one stays as not sent,
  and a file or a photo stays with "You cannot upload files here". That holds as well when Room refuses the deletion:
  the note names the unsent messages and files that it was to take (`PendingRemovals.Note.only`), and the repeated
  deletion takes no others. That note is on the disk before Room is touched; when it cannot be written nothing is
  deleted, and the channel is asked about again. The note of an event or a leave names none, takes what is there then
  (UL-902, UL-941) and waits for no disk. It can outlive its removal when the disk misses the end of it, so only a
  `channel.not_found` repeats it; after a 403 it stays and nothing goes (`RealtimeSync.noteFor`). A leave over a note with names keeps them, on the disk too, until the server
  confirms it with a 204: then everything goes. Without a 204, a leave of a channel that is known as lost by the time
  of the deletion is a loss: by such a note no more than was named goes, and after a removal that is done, also one that
  `channel:removed` brought during the leave, nothing newer. The server may refuse a removed channel once more, to "Try
  again" or to a request that was on its way: the channel is then asked about, so that it can open, and nothing newer
  than the removal goes by the answer (UL-1083). The chat stays open with the rest. What stayed is
  asked about again once a list has the channel, it is opened as a direct message, a read of it that was sent after the
  removal succeeds (`ChannelAccess.isRemoved`; no write, tap, push or live event ends that), a leave or a removal of it
  is noted, or after the next start or sign-in. Only a leave, which closes the chat, takes such a file along.
  - One question at a time, for these and the noted channels alike: after each stored list, on each connect, when a feed
    is refused, and for the noted ones at the start. An answer that is not clear (no connection, a 5xx, a refusal that
    does not name the channel) ends the round; the next one begins with the channels not asked about for longest. That
    channel waits 10 s, doubled up to 10 minutes, and a connect ends the wait. One that can be read waits 10 minutes, on
    a connect too, unless a list has had it since or a new leave or removal is noted. The end of a wait asks by itself
    while connected. After a 429 none of these questions is asked before the server's time, however long (without one:
    10 s, doubled up to 10 minutes). After a round that deleted something the list is read once.
  - So 100 such channels cost, in an hour on one connection: 100 questions when they are lost, 600 when they can be
    read, about 300 without a clear answer. A reconnect adds two at most when the answers are not clear.
    100 loaded feeds that a proxy refuses give more, as every feed's own refusal is an occasion.
- **A channel that is closed to the reader** (UL-1055): after a 403 or 404 about the channel itself, or `channel:removed`, nothing of it
  shows at once: messages, the pinned bar, chips, tasks, names, who is typing, the open thread, viewer and dialogs, its rows in
  "Saved", its name in the chat list. In their place are "This channel is not available to you." and "Try again"
  (`ui/feed/ClosedChannel.kt`). The button goes once the loss is certain: the channel was removed and a list read since lacks it.
  - `ReactionLedger` alone decides: a refusal counts from the moment it is heard (UL-1077), whatever was read since it was asked for, and
    only a read of the messages that is asked for after the newest refusal opens. Of two answers nobody knows which one the server gave
    last, and hiding too much costs one read. `ClosedChannels` tells the screens. No list opens a channel that was refused by itself, but one that names it is a reason to ask at once. Name and content come back together.
    Rows of "Saved" that are read while the channel is closed are kept, and show when it opens.
  - 429, 5xx, 408 and no network close nothing, nor do the codes `message.*`, `pin.*`, `auth.*`, `impersonation.*`, `platform.*`, `workspace.*` and
    `project.*` (`isChannelRefusal`). Any other one closes, whoever asked: a page, the read mark, pins, saved messages, names, rights, members, a
    thread, a press. A message, an edit, an upload, an invitation and a forward close only with `channel.not_found`, since their other refusals may be about the
    right to do it; of a forward its source is read first, to know which channel it was. All of them tell `MessageRepository.noteRefused`, or
    `ClosedChannels.refuse` where that is out of reach, also when their screen, sheet or workspace has moved on; only another sign-in stops
    it. One of a channel of which nothing is here closes nothing, unless a list, or the answer to a request that made or found the conversation, lands that names it and was asked for before the refusal: then it
    closes as of when the refusal was heard. A page asked for later ends that too. The look for the channel, and what is noted when it is not here, are one write of the sign-in, as the storing of a list is, so neither falls between the steps of the other. A refusal that is heard while a group is being left may be the leave's own doing: it is told if the user turns out to be still in. Nobody asks about
    a channel while a leave of it is out; one that was refused meanwhile is asked about when the leave ends, however it ends.
  - **A refused workspace closes its chats too** (UL-1100): what `TaskRepository.closeWorkspace` hears (UL-1095, the only place for it) closes the chat list,
    "New message", "New channel", "Saved" and every channel of the workspace, with "Workspace not found" in place of the list. `ReactionLedger` keeps the refused workspaces
    beside the channels and `ClosedChannels.workspaces` tells them, for the next process too. A whole list of the workspace that is asked for after the last refusal was
    heard opens it and the channels it names, and those send what waited. An older list opens nothing, and what it brings is closed as well. Such channels are not asked about one by one,
    not at a connect either, and nothing of them is deleted. A channel that no list has had is of the workspace it was opened in; one that nobody can place closes as one refused by itself, once for
    each closing of the workspace, and `LostChannels` asks about it. Its "not found" deletes nothing while any workspace is refused. An answer to what "New message" or "Saved" asked before the
    last refusal changes nothing there (`ClosedChannels.isOutdated`), and one read follows once the workspace is open. An open "New message"
    drops its people at the refusal and names nobody until a read succeeds; one that fails is tried again with the next list or "Try again". The `@` list is dropped too, and the authors' names are read once on the return; a read of them that failed, also at the start, is tried once more with each later list of the workspace (UL-1110). The last attempt of a worker gives up nothing of a refused workspace: it ends,
    the text or reply waits without one, and the opening sends it or asks for a worker again. While Room cannot say which channels there are, `MessageRepository.isHeld` looks before each send. The open workspace's list is read again as after any failed read (2 s to a minute), those of the others from 10 s to 10 minutes. When the list lets the
    reader in and another request refuses them each time, each next list after three such times in a connection waits, from a minute to 10. A refused workspace that the server's list of all
    workspaces lacks (`ClosedChannels.goneWorkspaces`) is not asked about before that has it again, the open one included: that list is read at a start or sign-in, after "Try again" where the workspaces could not be loaded, for a push of a workspace that is not known here, and after an accepted invitation; not at a connect.
  - Pins, saved messages, names, rights, members, invitations, participants and threads are not asked for while the channel is closed, and are read once when it
    opens. One that is refused with the whole channel although a page is let in right after is asked for three times, each of which closes the
    channel for that one read; then no more (`ClosedChannels.mayAsk`), or a part that is refused for good would close it with every connect. A visit, "Try
    again", and a page that was refused and is let in again give all tries anew, an event about the part or the channel one, beside a try that is out or not counted yet; an older answer gives none, also when it comes after the channel has opened again. A visit is of the feed, or of "About channel" for who is in it. A connect,
    a return to the app and a repeated catch-up give none. A thread that is given up says that it could not be loaded, with "Try again".
  - What waits to be sent stays in the queue while the channel is closed (`MessageRepository.drain`): a late refusal closes a good channel
    for one read, and that must not turn a message into "not sent". The later ones wait with it, also when the channel is open again by the time that is heard. They go out at once when a read opens the channel
    (UL-1079, `RealtimeSync.sendAtOpenings`): one pass of `MessageRepository.sendAtOpening` beside the worker, whose pause may be up to
    640 s by then. It is no attempt of the worker, gives nothing up and changes nothing that WorkManager has scheduled: what it could not send
    goes with the worker's next attempt, or is "not sent" after its last one. A channel has one pass at a time, whoever began it: the lock is held for the
    whole pass with its requests, and is taken before the account's write lock and the one of the messages. Openings during a pass are one
    more pass, so an opening costs at most one request without success. Nothing goes at an opening while the server's limit (429) runs, while a
    removal or a leave of the channel is noted, or when the reader comes back after a loss: that is the worker's. A pass ends with its sign-in.
    Replies that an ended process left on their way go at the opening too, by `ThreadComposers`; one sent while the channel is closed says "not sent".
  - A refusal deletes nothing. What waits to be sent, drafts, files and an open edit are hidden, and the words say that they are kept.
    The place in the list and a history window stay in memory, so a reader comes back to the same message. A thread is read again.
  - A loss deletes what is unsent (UL-889). What the user wrote there is told all
    the same (`LostTexts`): messages and replies that the server had not confirmed, drafts, and edits on which Save was pressed, whichever process
    they are from. It stands with "Copy my text" in the closed channel and thread, and over the chat list for whoever is elsewhere, without
    the channel's name: "was not sent" when it never left or was clearly refused, "may not have been sent" when a request left without a clear
    answer. A draft counts as "not sent". Files are named,
    not copied. The one rule: told is what went with its channel and was not heard of from the server, in whichever order the loss, the server's copy
    and the answer come. An edit that was only typed is not told. Of an edit it is told what was saved, not what was typed after it, and only that very text in a newer version than
    the one it was saved over closes it. A clear refusal that comes after the loss turns "may not have been sent" into "was not sent". A leave with a 204 takes along what was written before it; what is sent while
    its request is out is told. Its own
    `channel:removed` may come before that answer, so what goes meanwhile waits for it, and is told when the answer is another one. A leave
    that ends with the user in the group is over: a later loss is told. What was told stays told when the user leaves afterwards.
  - The lost texts are on the disk too (UL-1103, table `lost_texts`), so a restart does not take them, and a loss that the worker or the start learns of
    with no screen open is told at the next look. An entry goes in with the deletion of what it was, in one transaction, and has its key: a process
    that ends at any point neither loses nor doubles it. The row has the text, the ids of the channel and the thread, when it was lost and whether it may
    have been sent. But for what the user typed it has no name of a channel, a person or a file. An edit in the channel's own field is in no table: it is stored when its feed tells it.
    A text whose Send still waits for the removal is told as it was pressed, whatever the disk has of it. An open edit keeps in its saved copy what Save
    was pressed on last (`MessageEdit.pressed`), so after a restart too that is told and not what was typed after it.
    - An entry goes when its text is copied (the notice then only says so), closed, or sent again in the same place, or when the server turns out to have
      it; from the disk at once, and a refused write is repeated as those of the drafts are (`ui/feed/Drafts.kt`). A copy that the device refused keeps it.
      When the channel comes back the list stays, and nothing of it is sent by itself.
    - Limits for each person: the newest 50 texts with 200 000 characters in all, for 30 days after the loss, as unsent messages wait (checked at a start, a
      sign-in and a sign-out). The oldest go first. One text above 200 000 characters is told in this process only, as such a draft is kept.
    - A sign-out erases them with the unsent messages, by the same note when Room fails. A session that the server ended keeps them for the same person, and
      nobody else sees or erases them.
    - A process that ends while a leave has no answer tells what the leave took: the next one cannot know whether the answer was a 204.
  - The channel's notification goes when it closes, and a push that comes to the app in front is not shown while it is closed. With a refused workspace
    go also the notifications of a channel that no list has had and that nobody can place (`ClosedChannelNotifications`), at each refusal, also a repeated one, and at the start of a process
    that has one: in the background FCM shows a push itself, and tells no more than the channel. The app's own ones carry the workspace's id, so those of another one stay. `PushService` asks for the
    workspace of each push by its row and by its server id: `ClosedChannels` keeps the ids of the refused ones, since the row goes when the server's list lacks the workspace. The file has the last 50; an id
    ends with the return, with the server's list that has the workspace again, and with the sign-out. A push of a workspace that is unknown both ways is shown: it may have been joined just now.
  - Refused channels are kept on the device (`closed_channels`), so the next process does not show their rows from Room before the server has
    said yes. So is a removed one that is refused afterwards (a page asked for in between may still bring rows), or in which something unsent
    stays or is written. The sign-out clears them after the rows.
  - Only `LostChannels` asks again: at once, then after 10 s, doubled up to 10 minutes, one question at a time for all channels. A refusal that is
    heard while a question is out neither cancels nor repeats it: when that lets the user in, one more is asked, at once, and after a pause when pages
    are refused again and again. The refusal of a part never makes a pause longer. When another read opens the channel while the question is
    out, and that ends without a clear answer, its pause holds back no later refusal of a part or a press, and once it is over none at all. A deletion that Room
    refuses is repeated in the same rhythm, and so are the look for what is on the device, when Room fails, and a write of `closed_channels` that failed.
    A removed channel is not asked about, but one that is refused at "Try again" after that is. A list
    that keeps naming a refused channel does not shorten that a second time. "Try again" goes out at once, also in the time of a 429, one at
    a time for each channel, from the feed as from everywhere; a 429 that it hears holds the loop, also in the middle of a round, and of several
    such times the last one to end counts. When a channel opens that no list has, one list is read for all of them.
- **Unread** (UL-779, UL-789): every conversation row keeps the server's `lastReadSeq`, `unreadCount`
  and `mentionCount`. The count leaves out the reader's own messages, so it is never a distance
  between two `seq` values. `chats/UnreadState.kt` keeps the live positions of each channel in memory and
  decides what a list answer, a mark's answer and an event mean together; Room holds only the result.
  Where the order cannot be known, a message the device heard of is never left out; the count may be too
  high, or miss messages whose events were lost, until the list is read again to settle it: after two
  seconds, once for a burst, and less and less often while doubts or failed reads keep coming.
  An edit or a deletion is such a doubt too, for its mention count (UL-925), and so is an event that Room
  could not take. A change counts only once Room has it; a failed list read is owed by its workspace until
  a read that started later succeeds. Without a connection (no network, in the background) none of this asks
  the server: it waits, and the read of the next connect covers it. A read on another device that comes
  before its channel's row waits for the row, not for the profile; the reader's own messages in that channel
  wait for it, and no other channel does.
- **Reading** (UL-789): the read pointer moves only through an unbroken stretch
  (`chats/ChannelReadTracker.kt`). A message counts after one whole second with at least half of its row
  on screen, in the foreground, with nothing over the feed (a dialog or a sheet takes the window's focus);
  the reader's own and deleted messages never block, also those on pages that a jump only read on its way (UL-926).
  Less than one line of text never counts. What was seen past a gap is remembered for the
  visit and sent when the stretch reaches it, so a jump marks nothing it skipped. Marks go out at most
  twice a second. After a failed one nothing is sent for 2 seconds, doubled by each failure up to 30, then the
  furthest position read goes out; the return to the app or a reconnect sends it at once (UL-838). Each
  carries its channel and sign-in, and its answer is stored only for that sign-in.
- **Unread above** (UL-789): when unread messages were skipped above the screen a bar shows how many,
  with "Go to first unread" and "Mark all read". The second one never passes the newest position proven
  to exist at the press: a message this visit has seen or heard of, or the pointer plus count of the server's
  own last answer (not the count on screen, which may be too high for a moment). It may stop short of the end;
  TalkBack then says so, and the next press goes on from the end looked up meanwhile. A failed press is said
  on the bar, also on one that went and came back, until the next press or until the messages it was about are
  read (UL-926); a Room failure ends the press like any other. The bar takes at most half of the list and always
  leaves a line of text; larger text scrolls inside it, and a list too low for a line of each has no bar until it grows. Its actions leave the focus in the composer while the
  reader writes there. The list shows the exact unread number (iOS does not cap
  it) and a `@count` mention pill, both hidden at zero and spoken by TalkBack with English/Russian plurals.
- **Unread window** (UL-780): every entry of a channel starts a fresh visit (rotation does not),
  centred on the first unread message under a "New" divider frozen where the channel opened (none when
  everything is read, or while the page starts at that message and what is before it is unknown). When there is
  no such message, only the reader's own ones up to the end, the divider waits for the first unread one from
  somebody else (UL-926). When the first unread
  message is not in the stored run, a window around its `seq` is kept in memory only
  (`chats/HistoryWindow.kt`): Room holds nothing but the newest gapless run. The window joins Room only
  when their contiguous union is known to reach the live end, and its rows stay on screen until Room's
  rows contain the join, so a join is one atomic switch. Whenever the live end is not on screen the
  pill is there; its count is the unread-at-entry and live tail below the reader, never a page of
  history, and at zero it is "Back to latest". `FeedViewModel.jumpTo(seq)` is the one entry point for
  jumps; pins, saved messages, search and notifications are to use it. A jump that failed is tried again by
  "Retry" and by the return to the screen until the reader comes to the message, starts another jump, goes
  back to the latest, writes a message or leaves the channel (UL-904, `endFailedJump`); a row that the feed
  loaded and the reader has not seen does not end it. After a reconnect the rows
  of the open channel are read again once, in place, for the edits, deletions and settled files that were
  missed (UL-831): those of a detached window and, independently, Room's run. The page at the reader's place goes first,
  then the next ones below and above it, one at a time and at most 10 pages of 100 rows for each of the
  two. In a stored run longer than about 1000 rows, those further than about 500 from the reader are left
  for the moment the reader comes to them, see "Checked rows".
  A page asked for before the reconnect whose answer comes after it is read again too. A failure is tried
  again after a growing pause until the connection drops or the channel leaves the screen; a re-read that
  was still owed then, or a reconnect meanwhile, is made up for when the feed is shown again (rotation
  included). Files that settled in a window beyond the limit are asked for by themselves, up to 4 pages.
- **Checked rows** (UL-833): a stored message may have been edited or deleted while the phone was not
  listening: the app closed or in the background, or a drop that the re-read above does not make up for.
  `chats/VerifiedRows.kt` keeps, in memory only, which rows of each channel were read from the server since
  the live connection came up; `RealtimeClient` tells `RealtimeSync` of every state before a screen sees it,
  and any drop empties the ledger for all channels. A page counts only if it was asked for and answered on
  the same connection, and only once Room and the window have taken it; live events keep checked rows current.
  When rows on screen are not checked and the reader has stopped for 300 ms, the page around them is read
  once, in place: one request at a time, after the reconnect's own re-read (one that keeps failing for other
  rows is not waited for), nothing for places passed in a fling. An event that could not be stored makes its
  channel unchecked again, answers under way included, and the rows on screen are read at once; while that
  goes on, less and less often. A failure shows nothing and is tried again after a growing pause while the rows are on screen.
  Without a connection nothing is asked and the stored rows stay, so old text is readable until then. A
  message missing from an answer stays: only `deletedAt` deletes.
- **Channel feed** (UL-517): `chats/MessageRepository.kt` keeps each channel's messages in Room,
  keyed by `(authorId, clientMsgId)` like the server's idempotency. Opening a channel reads the
  newest page; scrolling up reads the page before (`beforeSeq`); a newest page that does not reach
  the stored ones replaces them, so the feed never has a gap. Sending is optimistic: the message
  goes to Room as PENDING with a fresh UUIDv7 `clientMsgId`, and a WorkManager chain per channel
  (`SendMessagesWorker`: network required, exponential backoff, `APPEND_OR_REPLACE` so a message
  written while a pass is finishing is never left without a worker) sends the queue in order. Only
  the server's answer marks a message sent. A refusal marks it "not sent", and tapping it sends it
  again with the same `clientMsgId`, so the server returns the stored message instead of a
  duplicate. Bodies render like the web's `<Markdown softBreaks>` (`ui/markdown`, parsed with
  JetBrains markdown): GFM, newlines as breaks, raw HTML dropped, links only for
  http/https/mailto, images never loaded but kept as links, nesting cut at 20 levels.
- **A session the server ended** (UL-876; a long absence, ended from another device, a new password):
  `auth/AccountCleanup.kt` tells every `SignOutHook` at once, and again at each start while signed out, for a
  process that died in between. Messages, names, the profile and the shown notifications go. Only the person's
  own unsent messages stay: one transaction moves them from `messages` to `kept_messages`, as not sent, with
  their `clientMsgId`, files and author. No feed, queue, removed channel or sign-out of somebody else reads
  that table, so another person neither sees nor deletes them. Once the profile says that the author is signed
  in again they go back to the feeds with Retry and Delete; nothing sends them by itself. If Room fails there,
  that is tried again in the same sign-in, five times in all and a minute apart, then at the next start or
  sign-in. Those still waiting in `kept_messages` 30 days after the app heard of the end are deleted at the
  next start or sign-in: nothing runs for that while the app is closed. One that is back in a feed has no such
  limit. Whether they stay is not decided by who ended the session but by a note: "Sign out" first notes the
  sign-in it ends and its user outside of Room (`TokenStore.signedOut`), then tries to erase what that person
  had not sent, and only then sends the request, whose 401 looks like an end by the server. If Room fails
  there, the request goes out all the same, and the note has the messages erased later. What a note covers is
  not stored, sent, kept or given back, and is erased again at the end of the session and at the next start. A
  note does not cover what is written later: every unsent message knows its sign-in (`signInId`; given back,
  it belongs to the new one), and a sign-in names the notes it came after. A start that finds the session
  still stored for a noted sign-in finishes the sign-out, and drops the note only once both the erase and the
  removal of the token pair have worked. The note can fail to reach the disk: it is tried again before the
  request, and if that fails too the sign-out goes on. If the process then ends before the session is removed
  from the disk, the next start is signed in again, but without the messages, unless Room failed as well. If
  the preferences could not be written, an older session comes back over rows that the next user wrote: a
  start puts them aside for their author. Two checks do not rely on any of this. Every feed gets its rows
  through `readable` in `MessageRepository`, which leaves out an unsent message unless its author is the
  signed-in user (`TokenStore.user`: named by the token, or by a profile that came in this session; while
  unknown, nobody sees one). And a message goes out only through `mayLeave`: it is still in Room and waiting
  to be sent, it is of this sign-in and user, and no note covers it, which is read under the lock that writes
  a note. It is asked when the request is made and again right before each attempt is written to its
  connection (`LeavingInterceptor`), so after the wait for a connection or for a new token too. If the check
  itself fails, so does that attempt, and the message stays in the queue; at the worker's last attempt it
  becomes "not sent", and the person presses Retry. A request that was handed to the network by then cannot be
  taken back: the server may store that message although "Sign out" was pressed or it was deleted. An answer
  that comes after the end of its session changes nothing here. A sign-out that is over only after somebody
  else signed in deletes nothing. A message has the author of the sign-in in which Send was pressed, also when
  the session ends meanwhile. If the server has a kept message after all (its answer was lost), the pages
  after the place it was written at (`writtenAfterSeq`) show it, and it shows as sent in its place: the older
  pages up to it are loaded if it is at most 500 messages above the feed, else its unsent row goes at once and
  the message is not visible until the person scrolls up to its place. No other unsent message goes without
  its sent copy, unless its author, a removed channel or the 30 days ask for it. One first sent before the
  history of its chat was loaded has no such place and is not searched for: it can stay "not sent" until its
  page is loaded or Retry is pressed, which stores it only once. Its files live on the server for 7 days
  without a message; after that Retry is refused and the message can only be deleted. An open edit,
  files still in the composer and unsent read marks end with the session; drafts are kept as the unsent messages are (see Drafts). No stored data leaves the device in
  a backup or a transfer to a new phone (`allowBackup="false"` and `res/xml/data_extraction_rules.xml`).
- **Attachments** (UL-617): attachment metadata travels on the message row and is serialized in
  Room, never with a signed link. Raster images reserve their known box before bytes arrive; a live
  `file:ready` settles a pending image even when its event beat the message row. Ready images ask
  `POST /files/sign` in one short batch, keep the links in memory only, and open in a pager with
  zoom. Other files download through the api into cache storage under a sanitised name and open
  through the cache-only FileProvider or the share sheet. Coil and the download client use bare
  OkHttp instances for storage, so the session token never reaches that host. Sign-out clears the
  links, downloaded files and image caches, and so does a session that ends on its own (a rejected
  refresh), at once, as everything else of the account ("A session the server ended").
  Old downloads go when the app starts and after each download (`files/AttachmentCleanup.kt`): files
  not opened for 7 days, then the longest unused ones above 200 MB in total, and after a day what an
  ended sign-in or an unfinished download left. A file downloaded or opened in the last 24 hours always
  stays, since another app may still be reading it, and so does one being downloaded. The viewer zooms
  around the touched point and keeps the image to its edges (`ui/feed/ImageZoom.kt`).
  Sending (UL-615): the composer attaches up to 10 photos, videos and files through the system photo
  picker, the camera app and the system file picker, so the app asks for no permission. Each is copied
  to `cacheDir/uploads`, checked (25 MB, type; HEIC becomes JPEG) and uploaded the web's way
  (`files/AttachmentUploads.kt`): `upload-url`, a PUT to the storage, `complete`. After a lost answer of
  `complete` Retry asks only that again, and it waits as long as a rate limit says. The list is kept in
  memory by channel: it outlives a rotation and another chat, and ends with the sign-in, the channel or
  the process. Send waits for every file, then the message goes through the send queue with
  `attachmentIds` from its Room row. When the server no longer takes the files
  (`message.attachment_invalid`), the row can only be deleted. An unsent row asks for no signed link.
- **Realtime** (UL-518): `realtime/RealtimeClient.kt` is a small Socket.IO 4 client over OkHttp's
  WebSocket (`/socket.io/?EIO=4&transport=websocket`, handshake `auth.token` = the access token).
  It is up while the app is in the foreground, has a network and a session
  (`RealtimeService`, `ProcessLifecycleOwner` + `ConnectivityManager`). Socket.IO delivers at most
  once and keeps nothing for an absent client, so every connect, the first included, catches up
  through REST before the state says connected (`catchUp` of packages/contracts/src/feed-sync.ts:
  after the end of the gapless run, or the newest page when more than a page was missed). A seq
  above a hole marks the channel as behind, and `RealtimeSync` reads what it lacks beside the events. Live `message:*` events go into Room, an older copy never replaces a
  newer one, and `channel:removed` wipes the channel. A lost connection retries with exponential
  backoff and jitter, and a refused token is refreshed through the REST refresher. The state
  (connecting, catching up, reconnecting, offline) shows above the chat list and the feed.
- **Lists after a connect** (UL-1122, `realtime/UnconfirmedRows.kt`, the one rule, that of the web's `unconfirmed-data.ts`): what was missed without a connection is unknown, a lost access too, and the read that would tell may fail.
  So the rows of before stay two seconds at most, for a healthy connection to swap the new ones in unseen; they go at once when that read fails or the list is not on screen; connects one after another share the time of the first. The time runs from
  the connect itself (`SYNCING`, in `RealtimeSync.onState`), whatever the catch-up waits for, so a slow server may show the loading state for a moment. Until the app knows which workspace is open the time already runs, for any that showed before; `opened` then gives that one what is left of it. Only a whole read
  that was asked for after the last connect brings rows back: no event, no older page, no late answer. Without a connection they stay until a read fails. What the server refuses goes by its own, stricter rules. In place of the rows comes the list's
  own failure with "Try again", told to TalkBack once. Nothing is marked as read.
  - Saved and pinned messages, mentions and the notification centre are read at the connect, beside the catch-up: none of these reads needs what it brings, and a loss or a return that it tells is heard by its moment. Each keeps an `UnconfirmedRows` under its own lock. Off screen pins are `null`, as before their first read.
  - My tasks and each project's tasks (`WorkspaceTaskStore.connected`) are read at the connect too. A card that is open keeps its task, and what is typed in it is not in the list. The choices of an open
    form (columns, people) are not a list. A read from before the connect is replaced, and not waited for. After a 429 a read that is wanted again waits for the server's time, and a press does not. While the projects are hidden the chosen one is kept and not read twice.
  - The chats and the projects are read in numbered requests and stay stored: `UnconfirmedLists` only says whether a workspace's list shows (`ListTrust`). An open conversation keeps its name and its place from the hidden rows, and "New channel" its project. The chats of another
    workspace do not show after a connect before they were read. Without a connection a failed read hides neither, since the stored chats are for that (UL-516). Their reads belong to the catch-up and end with the connection, so what is still hidden then has failed, with "Try again"; the other lists' reads outlive it and end by themselves. A pull also asks while a list is awaited.
  - "Forward" offers no targets while either of them is hidden, and keeps the note and the choice. The people of a channel and of a group are read at a connect also when its lists fail; who is being invited or removed and a new invitation's link stay. After a 429 a connect asks for the members once the server's time is over, also when it came while that read was out.
  - The list of workspaces has no part in it, as on the web: a connect does not read it, and a workspace that is refused closes by itself (UL-1095, UL-1100).
- **Who is online** (UL-598): a green dot marks people known to be online: in the list of direct messages, in the title of
  one, among the people of a group and the members of a channel. TalkBack says "Online". A group's own row has none, as on
  the web. Without a dot a person is offline, or it is not known; the app never says "offline". `chats/PresenceRepository.kt`
  keeps it in memory only. The snapshot (`GET …/presence`) is read once the catch-up of a connect is over, and when
  another workspace opens; `presence:changed` is applied over it. An event during the read asks for one more, and what
  comes during that one is applied over its answer, so a busy workspace is not read without end. Nothing is known while
  the connection is not up (so also in the background) and after a failed read. That is repeated by the next connect,
  and once on the same connection if the catch-up had missed the list of that workspace too, or else feeds, and they have been read since. After
  a 403 or 404, of any of the lists or of this read, it is read again once lists that were asked for later are answered;
  the chat lists are heard to their end also when another list has already failed the load. Somebody whom a list calls
  inactive is forgotten, whatever becomes of the other lists, since no event tells of them any more, unless one came after that list was asked for. The dots read the
  state themselves (`ui/chats/OnlinePeople.kt`), so somebody who comes or goes recomposes no list and no feed. The app's own
  presence needs nothing: the socket closes in the background, and the server waits 10 seconds before it says "offline",
  as for a closed tab.
- **Who is typing** (UL-987): a line over the field of a channel names who types there now, two by name and then how many
  more; a thread has none, as on the web. `chats/TypingRepository.kt` keeps them in memory only: `typing` shows a person for
  5 seconds, their `message:new` ends it at once. A break of the connection, another workspace, a sign-out, and a channel that is
  closed, removed, left, archived or missing from the lists empty the line, and nothing of it comes back without a new event.
  Nothing is heard for a channel that no screen has; a screen that goes is waited for a second, since a rotation, or a
  thread over the feed, brings the next one. The names are those the feed knows, without a request: somebody unknown is left
  out, also of the count. The line is always one line high, so the feed does not move, and it reads its state itself, so nothing
  else recomposes. TalkBack hears only who joined, each person at most once in 10 seconds over all windows. The app's own
  `typing` goes out when the user's own input makes a draft longer, at most once in 3 seconds for a channel with its threads
  and windows, and a sent message or reply begins anew. A restored draft, a picked mention, the formatting bar and an edit
  tell nothing. `Realtime.emit` writes to the connection that is up, now or never: nothing is queued for a reconnect.
- **A feed that is behind** (UL-893): a read of the newest messages that fails is repeated while the
  connection is up, after 2 seconds and then with a doubled pause of at most a minute, one read at a
  time per channel and four in all; one that is refused (403, 404) waits until it is open again (UL-1055).
  Until then the feed says "Could not load new messages." with Retry. When more than a page was missed, a
  reader who had scrolled up keeps the old rows as a history window, and the way down closes the gap; they
  go back to Room only once they are read again, since a text may have been deleted meanwhile. An event lost
  on a live connection is noticed only by a later sign of it: the next message, the unread count or a reconnect.
- **Edit and delete** (UL-519): a long press on one's own sent message opens a menu (TalkBack gets
  the same as custom actions). Edit opens the text beside the composer's draft; delete asks first. Both apply
  at once and go back if the server refuses (403, 404, 409, offline); an edit sends the version it
  was made on, so one made elsewhere meanwhile is a conflict and the newer text is read. A message
  that never went out is only removed from the device. Edited messages carry an "edited" mark.
- **Reactions** (UL-602): chips under a message (`ui/feed/ReactionsUi.kt`); a tap puts one or takes it back, and
  "Add reaction" (long press, TalkBack action, or beside the chips) offers the web's 16 emoji. A reaction does not
  change a message's `version`, so no copy of a row tells whether its chips are newer. `chats/ReactionLedger.kt`
  therefore keeps, in memory, the last word on each message with the moment it was heard, and lies over every row that
  is shown or stored; every history request notes when it was asked for and does not bring older chips back, also when
  two pages come in the other order (for that the last 1,000 messages read are remembered). Taps
  without an answer lie over that: a refused one leaves nothing to undo. `ReactionRepository` sends them one at a time
  per channel in the order tapped, only in the sign-in they were made in, and reads a message again when an answer
  leaves open what is stored (a lost answer, a change during a tap). A 403 or 404 of the channel hides its chips until
  a later read has the message; Room is cleared of them, again with the next write if it failed. `reactionsJson` is null while the reader's own marks are not known (then no chips
  show, or a tap could do the opposite of what its chip says) and `[]` for none. In an archived channel, or a direct message whose person left, chips are only labels.
  Room 10 has columns for reactions, the thread line, a forwarded message's source and tasks; all but the forwarded
  one come only with reads, so every other copy keeps the stored ones (`withExtrasOf`). Its migration deletes
  the server's copies, which are read again, and keeps every unsent and kept message.
- **Pinned messages** (UL-604): "Pin" and "Unpin" in a message's menu (and as TalkBack actions) for whoever reads an
  active channel, a mark on pinned rows, and "Pinned (n)" in the title bar with their list (`ui/feed/PinsSheet.kt`); a tap
  closes the list and leads the feed to the message (`FeedViewModel.jumpTo`). `chats/PinRepository.kt` keeps the pins of the
  channel on screen, in memory only, by the rules of iOS (`ChannelPins.swift`). Nothing is optimistic.
  - `pin:added`, `pin:removed` and `message:deleted` (for which the server sends no `pin:removed`) change a loaded list at
    once, and then it is read again; an edit only replaces the copy. One read is out at a time and one more follows at most.
    What was heard since a read was asked for is laid over its answer.
  - It is read when a feed of the channel comes on screen, once the catch-up of a connect is over, when the list is opened,
    and after each write. A read that failed is not repeated by itself, but once more when the catch-up of that connect had missed something
    and has it now (as for who is online). After a 429, also of a pin or unpin, no list is
    asked for before the server's time; a press still goes out.
  - The moments are those of `ReactionLedger`: a 403 or 404 of the pins closes the channel (UL-1055), and no pin shows until a read asked for later succeeds. A removal or a leave empties the list.
  - After a lost answer to a write the next read decides whether it was done, not an event, which may be somebody else's;
    if that read fails too, the reader is told to check.
- **Saved messages** (UL-606): "Add to saved" and "Remove from saved" in a message's menu (and as TalkBack actions) under the
  conditions of a pin, a mark on saved rows, and "Saved" on the profile tab with the list of the workspace
  (`ui/saved/SavedScreen.kt`). `chats/SavedRepository.kt` keeps both in memory only. The server sends no event for a save.
  - Whether a message is saved is what the latest word says: the read of a channel's saves, the list, or an ended write. A
    whole list also tells what was removed elsewhere; one with more pages says nothing of what it lacks. A
    read counts from when it was asked for, a write from its answer, by the moments of `ReactionLedger`. Without a word it is
    not known: no mark, and the menu offers both.
  - A message has one request out at a time. The last wish shows at once in the feed and goes out after it; the list keeps a
    row until the server has removed it. After a lost answer the channel's saves are read, on screen or not. A save that was
    done, or may have been, asks an open list again, once its message has no request left.
  - The saves of a channel are read when its feed comes on screen, after a write and once the catch-up of a connect is over;
    the list when it is opened, and then all its pages again. After a 429 only what the reader presses goes out, for the
    server's time or a pause that grows.
  - A 403 or 404 closes the channel (UL-1055): nothing of it shows, also in the list, until a read asked for later has it. A removal, a
    leave and a sign-out drop everything, with the writes that wait. A request that is on its way already may still reach
    the server; the next read shows that. A workspace switch drops no press, but a failure of one
    is told only in the feed of its channel or in the list of its workspace; elsewhere the next read shows the truth.
  - An answer lands in `SignedIn.write`, before the repository's own lock and never inside it, so nothing of one account
    reaches the next, also when it comes while the sign-out runs.
  - A row opens its conversation at the message: `OpenRequest(channelId, seq)`, which the shell keeps in its saved state until
    the feed takes it (`ui/feed/OpenRequests.kt`), once. Any other screen can do the same.
- **Message search** (UL-679, `search/`, `ui/search/`, the "Search" tab): the messages of the channels the reader may read,
  with filters (project and its channel, archived ones too, author, two days), highlighted fragments and "Show more". A tap
  opens the channel at the message (`OpenRequest(channelId, seq)`). `SearchRepository` keeps the query, the filters and the
  hits in memory, for the workspace on screen.
  - A search goes out on the keyboard's Search and 800 ms after the last letter. A request is one object: another query,
    other filters, another workspace, a refusal, a connect or a sign-out drop it, and nothing of it shows.
  - The server allows 10 searches in 5 seconds and 30 a minute. After a 429 the screen says the wait and nothing is sent
    until it ends; nothing is repeated by itself. A search over its time (`search.timeout`) has its own text.
  - A day is sent as the half-open interval of the device's zone: `from` at its start, `to` at the start of the next one,
    as an instant in UTC with seconds (`network/QueryTimes`, for every time in a query or a path).
    A fragment is plain text, never Markdown or HTML.
  - Hits of a channel that is lost go, and so does a filter that names it. Only `workspace.not_found` closes the workspace;
    its filters wait for it. After a connect the hits stay 2 seconds at most (`UnconfirmedRows`).
  - A reread takes as many pages as were loaded or asked for, in pages of up to 50, and shows them all at once.
    The place in the results is kept while the tab is away.
  - The members of "Author" are those of `WorkspaceMembersRepository`.
  - Replies in threads are not asked for yet: the API client has no `replies` (UL-916 of the server). A hit already has a
    nullable `seq` and a `threadRootId`, and the open action takes both.
- **Forwarding a message** (UL-608, `chats/Forward.kt`, `ui/feed/ForwardViewModel.kt`): "Forward" in the menu of a message
  the server has (and as a TalkBack action), also in an archived channel, but not in a thread and not while an own edit or
  deletion is on its way. The sheet offers what the web offers (`ForwardTargets.kt`). A target and a note, compared as the
  server keeps it, have one `clientMsgId` as long as the sheet lives, so a press after a lost answer makes no second copy;
  the keys in doubt, the note and the target are saved for the next process (`ForwardDrafts`), nothing of the message is.
  No key in doubt is dropped: with 40 of them a new pair is refused, and those can still go out again.
  Only an answer that the server gives after it looked for the copy ends a doubt (`ForwardAnswer.endsDoubt`). The request
  goes through the `@SingleShot` client: a repeat by OkHttp itself could make "offline" a lie, and that client does not
  note the access of the channel in the path, which a refusal of the target would close. `channel.not_found` does not say
  which channel: the source is read once by the message's id, within the same 30 seconds, and nothing of the message shows
  until that read, or a later one, has it. A refused source is closed as by any read, and "Try again" is then the question
  of UL-1055; after it the message is read before it shows. A refused target is closed too, and left out until a list asked for later has
  it (`ConversationRepository.listAnswers`). Another workspace puts the sheet away with its request, note and keys.
  A copy shows a card with its original (`MessageEntity.forwarded()`), without the name of the channel, as on the web.
  "Open original" asks the server where the message is; the last tap counts, and what cannot be read opens nothing and says
  so. It and "Open" of "Message forwarded" are openings with a `seq` (`ChannelOpening`).
- **Opening a channel that cannot be read** (UL-606): Room may fail at any read on the way, and the server's page is shown
  without it; what the feed observes in Room is asked for again after a pause, and the server's page or the last rows stay meanwhile, never over an account change. Room may know a message's number and still fail to hand over its row, so a jump goes by the row, and what is not on screen then comes from the server. A state that a screen collects only while it shows (`WhileSubscribed`) keeps its last value: what is of an account goes through `onlyFor` (`auth/OfSignIn.kt`), or the next account's first frame has it. When a message is to be opened and the server
  refuses the channel, it is closed (UL-1055), and "Try again" opens the message. After such a jump the newest page is read too if its own read had failed.
- **Threads** (UL-600; writing in them is UL-989, below). The line under a message (`ThreadLine`) has the last three repliers,
  the number of replies and the time of the last one; a tap opens the thread, over the feed on a phone and in a side
  column with room for two panes (`ThreadKey`). "Reply in thread" in the menu of a message
  without replies opens an empty one.
  A deleted message keeps its line and its thread. A reply is no channel message: it has no `seq`, so it is not in the
  feed, the unread count or the read mark, and seeing only the line does not read the message above it.
  - The count never goes back. The greater `replyCount` wins in every writer of a row, whatever the message's version
    (`withNewestThread`, `mergeThread`), and `chats/ThreadSummaries.kt` lies over the rows with what was heard live.
  - `chats/OpenThread.kt` is one open thread, in memory only: the replies from the first on, 50 a page behind "Load more
    replies". One request is out at a time and `nextRead` alone picks it, so a burst of events or reconnects costs the
    read under way and one after it. A live reply is added only when the end is loaded and it is the next number; one further
    on is read from the hole. Changes during a read are kept for its page, 200 at most, else the page is read again. After a
    reconnect everything here is read again in pages of 100, then at most 5 pages of what followed; a failure repeats after
    a second, doubled up to a minute, and not before the server's `retryAfterMs`. A page the reader asked for waits for the reader.
  - A 403 or 404 empties the thread until a read of it succeeds. `message.not_found` also hides the line of that message until a later
    history read; one that is older than a reconnect, an access or a reply heard since is asked for again, three times at most. Any
    other one closes the channel (UL-1055), and the thread is read again when that opens.
  - `ThreadViewModel` holds it while a screen shows it, also over a rotation, and starts it anew after a change of the workspace. At the
    end the thread follows new replies; elsewhere a button counts them (`ThreadFollow`).
- **Writing in a thread** (UL-989, `ui/feed/ThreadComposer.kt`). Each thread has one `ThreadComposer` per sign-in with the
  draft, the replies the server has not confirmed, and the edits and deletions on their way. `ThreadComposers` holds them, not
  the screen, so they outlive the open thread, another conversation and another workspace. They go with a sign-out, a
  confirmed leave and a removal.
  - A reply shows at once and has one key (`clientMsgId`) for every try, so the server stores it once; its row goes when any
    copy with that key comes: the answer, a live event or a read. One request is out at a time, in the order written. The
    app repeats none by itself, but for a short 429 (below). No answer, a 401, 408 or 5xx stops the queue, and the next Retry or Send takes
    along what it stopped, in its place. A refusal (400, 403, 404, 409, 413, 422) concerns that reply only: it goes again on
    its own press, and after a 409 or in a deleted thread it can only be deleted. Before each request the app looks whether the channel is still
    listed, not archived and not closed. Deleting a row whose try had no clear answer reads the thread again.
  - An own reply past the pages loaded shows below "Load more replies" (`ThreadState.ahead`) while the thread is read up to it,
    whichever of the three brought it.
  - A 403 or 404 of a write that is not about the reply itself hides the thread until a read asked for after it succeeds.
  - Edits are those of the feed (`ui/feed/MessageEditor.kt`). After a lost answer, a 409 or "not found" the server's copy decides,
    also one that an event brought while the thread was closed.
  - A leave counts what is written in threads (`chats/ThreadWork.kt`): each thing has a name, a deletion that names what it takes
    names these too, and the question of the leave shows again when something new was written after it opened.
  - After the end of the process drafts come back (see Drafts), and so do open edits (`ThreadTextsViewModel`, in the room of `SavedTexts`), without what
    a removal took after they were saved (`ThreadRemovals`, on the disk). Unsent replies come back
    as they were (see Drafts). The text of a deleted reply that was sent as a new one is a reply like any other; only while the disk
    refuses it does it stay saved as that edit, with the key of the new reply.
  - A 429 up to 10 s, or without a time, is waited out once with the reply "sending"; a longer or a second one stops the queue. Until
    its end no thread sends anything, also when a message met it (`chats/SendLimit.kt`). A message has its worker's pause.
- **A moderator's delete** (UL-613, `ui/feed/ModerationRight.kt`): a moderator gets Delete, never Edit, on
  other people's sent messages, with a question that names the author, and the row says "Message deleted by admin" at once.
  Who moderates comes from `canManageChannel` of the channel, or in a direct message or group from the
  workspace role (OWNER, ADMIN). It is read when the channel opens and after each stored list of its workspace
  while it is on screen, one request at a time, and kept in memory for the visit; a failed read keeps what is
  known and is not repeated by itself. The server decides: a 403 brings the row back, hides the item and reads
  the right again. Only the server's copy is deleted: an unsent copy that waits on this device for its author
  (UL-876) stays.
- **An edit keeps its text** (UL-872, `ui/feed/MessageEditing.kt`): the edit stays open until the server
  has the text, beside the composer's draft, one at a time. A failure says why and Save tries again; a
  conflict shows the newer text and saves over that version only; the text of a deleted message can be
  sent as a new one. After a lost answer the same text again is no conflict; another one
  waits for a press. The edit lives in the channel's view model and, for a process that ends, in the saved
  state, for the same sign-in only (the stored token pair carries its id).
- **The formatting bar** (UL-612, `ui/feed/FormattingBar.kt`): Bold, List, Link and Code under the field of a channel, a thread
  and an open edit, while that field has the focus. `ui/markdown/MarkdownFormat.kt` is a port of the web's `markdown-format.ts` with
  its test table, so both write the same Markdown. A second press takes Bold and inline Code away again; a list, a link and
  a fence stay. The keyboard's word is ended first, and a press takes no focus. A hardware keyboard has the web's keys: Ctrl+B,
  Ctrl+Shift+8, Ctrl+K, Ctrl+E.
- **Mentions** (UL-596, `chats/MentionInput.kt`, a port of the web's `mention-input.ts`): a body has `<@userId>` and
  `<!here>`; the composer shows `@Name` and remembers which names were picked from the list, and only those become
  tokens on send. A name typed by hand and a name in code stay text. An edit opens with names and gives the stored
  body back letter for letter: a token that could not come back stays a token. The length limit counts the body, as
  the server does. The `@` list (`ui/feed/MentionSuggestions.kt`) lies over the end of the feed and is no popup, so
  the keyboard stays and reading goes on; Back or a touch of the feed closes it. Whom it offers is read when an `@`
  is typed, at most once a minute (`ConversationRepository.mentionable`); while that is not known, or refused, there
  is no list. A loss of the channel (it leaves the list, `channel:removed`, or a 403/404 to any request of the
  channel, `ChannelAccess.observeLosses`) empties it until a new read succeeds. In the feed the names are those of now, and a mention of the reader and `@here` stand out more.
  Open edits and the texts of forms are in the saved state for a process that ends, for the same sign-in only, in one bounded room
  (`ui/feed/SavedTexts.kt`): the texts changed last are saved, the others stay in memory only.
- **Drafts** (UL-612): the text of each channel's field and of each thread's, with its picks, is a row of the Room table `drafts`
  (`data/local/DraftEntity.kt`), by person, channel and thread. `ui/feed/Drafts.kt` holds the fields for the whole process,
  `chats/DraftLedger.kt` knows what the disk lacks, and `MessageRepository` writes under its lock.
  - A change is written within a second, and at once when the last screen of its channel or thread closes or the app goes to the
    background. A refused write
    is repeated after 2 s, doubled up to a minute, also after a session that the server ended. A text of more than 200 000 characters stays in memory only.
  - The message goes into Room and its draft out of it in one transaction, so a process that ends at any point leaves one of the two.
    A refused message gives its text back, also when the chat is closed. 
  - A reply goes out with the id of its draft as `clientMsgId`, and its row stays, marked with `sentAt`, until the server has the reply or the
    user deletes it. A read that has the copy removes it, also one from before the disk was read. When the disk refused the mark, the text is back in the field and still has the key; once
    changed, it is another reply.
  - The row also has what became of the reply (`failure`, UL-1046), written at once. One that was on its way when the process ended
    goes by itself, once and with the same key, after a list that this process read names the channel, which is not archived and not
    closed; it does not matter whether its thread is opened. One behind a stopped reply is stopped too. A failed one waits for the user:
    a stopped one goes with any Retry or new reply, a refused one with its own Retry, and after a 409 or in a deleted thread there is only Delete.
  - `ThreadComposers` is the only sender. A worker (`SendRepliesWorker`) is asked for with each such row; it starts
    `ThreadComposers`, reads the list if there is none yet, and waits for the end, so a reply goes out with the app closed too and never twice at
    a time. It has a chain of its own per channel, so no message waits behind a reply's pause. After its last attempt the reply says "not sent", also
    one that the disk gave back only later, and so does every reply of a session that the server ended.
  - The order of the replies is that of `sentAt`, which only grows, whatever the clock does. What was sent before the disk was read comes after all that it had.
  - What is typed before the disk was read wins over the stored text; a field nobody touched erases nothing. After a restart the caret is at the end.
  - A sign-out erases the drafts with the unsent messages; when Room fails, before anything is read at the next start. A session that the
    server ended keeps them 30 days for the same person. Nobody else sees or erases them.
  - A leave or a removal deletes those of the channel and its threads in the transaction of its messages, with those
    that an earlier sign-in of the same person left and that were not read back yet. A channel that is archived, closed or only
    missing from a list keeps them. The fields of threads that are not open are emptied too. What a removal took is told, see `LostTexts` above.
  - Open edits and chosen files are not in the table.
- **Push notifications** (UL-520): FCM (`push/`), set up in `MobileApplication` from build
  properties instead of `google-services.json`, which is never committed:
  `firebaseApiKey`, `firebaseProjectId`, `firebaseSenderId` and one Android app id per package,
  `firebaseAppIdDev` / `firebaseAppIdStaging` / `firebaseAppId` (or `FIREBASE_API_KEY`,
  `FIREBASE_PROJECT_ID`, `FIREBASE_SENDER_ID`, `FIREBASE_APP_ID_DEV` / `_STAGING` / `FIREBASE_APP_ID`).
  Without them the build has no push and no notification card. With them, the token goes to
  `POST /api/me/push-devices` (UL-496) on every launch while signed in, after every sign-in and on
  every new token (and when the app comes to the front, at most hourly per sign-in); the server drops the device
  with the session, and sign-out also deletes the token (retried at the next launch when offline).
  A registration ends with its sign-in, so one without an answer never holds up the next one's. The sign-out
  waits for the deletion for 5 seconds at most, but the deletion keeps its lock to the end (UL-1017). A sign-in
  meanwhile first sends the token that is about to go, without the lock: a server that did not hear of the
  sign-out moves it to the new session, so the last person's pushes stop at once. Only after the deletion it
  registers the new token, never at the same time: the server keeps one token for a session, the last it got.
  Pushes are not shown while signed out.
  On Android 13+ a card above the conversations explains notifications before the system dialog.
  Notifications go to the "Messages" channel, one per conversation; a tap opens that conversation,
  switching workspace when needed.

  Launcher badge: Android has no general badge API. On Android 8+ a launcher that supports numeric
  badging may use the `Notification.number` of the app's active notifications, so a message
  notification received in the foreground carries its own conversation's stored unread count; since
  the app keeps one notification per conversation, a launcher that aggregates those counts can show
  their combined count. Android promises no sum and every launcher decides what, if anything,
  it shows. That is all the platform offers here: FCM posts notification pushes itself while the
  app is in the background, before app code runs, so those carry no custom number; many launchers
  show a dot or count notifications instead of the number; conversations without an active notification (or
  whose notification was dismissed) cannot contribute; and reading messages does not rewrite
  notifications that are already up. No badge-only notification is posted and no
  manufacturer-specific badge dependency is used.
- **GitHub sign-in** (UL-514): PKCE S256 over the api's native routes (UL-495). The app makes the
  verifier, `POST /api/auth/github/native/start` returns GitHub's address and the `state`, the page
  opens in a Custom Tab, and GitHub returns to `<scheme>:/oauth/github`
  (`auth/OAuthRedirectActivity.kt`). Only a redirect with the started `state` goes on to
  `native/complete`; the code is exchanged by the api, which holds the client secret. The verifier
  waits encrypted, so the flow survives the system stopping the app. Coming back without a redirect
  counts as cancelled. The scheme is `app.<slug>` with `.staging` / `.dev` like the application id;
  each server's `GITHUB_OAUTH_NATIVE_REDIRECT_URI` must be `<scheme>:/oauth/github`. The two routes
  come from the generated client (`GithubApi`).
- **Linked accounts** (UL-721, `auth/LinkedAccounts.kt`, on the profile tab): the same browser flow for the
  signed-in account over `native/link/start` and `native/link/complete` (UL-776), with the same redirect
  address and Custom Tab. The waiting flow has an encrypted entry of its own (`github_link_flow`), so a link's
  return is never a sign-in; it is written and cleared under the sign-in lock, so it goes with its
  account. `AuthViewModel` hands over every redirect that is no sign-in's: without a waiting link it is
  ignored, with another `state` the link ends unsent. Coming back without a redirect is a cancellation.
  Replacing and unlinking are asked about first, and the list is read again right before every change:
  another account than the one shown is asked about anew. The api takes no expected account, so a change
  in the moment between that read and the request is not noticed.
- **Devices** (UL-715, `auth/DeviceSessions.kt`, `ui/profile/DevicesScreen.kt`, on the profile tab): the account's
  sessions, ending one, ending all others. This device's is marked and ends through the sign-out only; a list that
  does not name it is not taken. Nothing is optimistic: a session leaves the list when the server said that it is
  over (also `auth.session_not_found`), and after every answer, or none, the list is read again. After a lost answer
  that read decides: gone is ended (of all others, none left), still there is a failure, and if it fails too the
  screen says that it is not clear. An ending goes through the `@SingleShot` client, as unlinking GitHub does: a
  repeat by OkHttp could end a session newer than the tap. The list is read when the screen opens, on the return to
  the app and on pull-to-refresh; it is in memory only and goes with the visit and with the sign-in.
- **Security** (UL-717, `auth/TwoFactorSettings.kt`, `auth/Reauthentication.kt`, `ui/profile/SecurityScreen.kt`, on the
  profile tab): two-factor authentication: its status, the setup (key, `otpauth://` link, QR, first code, recovery codes),
  turning it off and new codes. Every change goes once, through the `@SingleShot` client, one at a time. After a lost
  answer the status is read: off by then is off; on without the codes says so and leads to new ones. After a lost answer to
  "new codes" the app says that the old ones may be gone, since no read tells. The key and the codes are in memory only,
  in classes without a `toString`; the key goes with the setup, codes not yet saved also outlive a visit to another tab,
  and all of it goes with the sign-in. While they are on screen the window has `FLAG_SECURE`
  (`ui/SecureWindow.kt`), as have the dialogs and the sign-in's second step, where a code is typed. After the process ended
  the screen starts from the status.
- **"Confirm it's you"** (UL-717): `Reauthentication.confirmed` wraps a request that may be refused with
  `auth.reauth_required`, shows `ReauthDialog` (password, or a code by email) and repeats the request once; a second refusal
  is a failure. `wanted` says whether the user is still at that step: nothing is asked otherwise. A new user of it injects its own `Reauthentication`, shows the dialog on its screen and calls `cancel` when
  that is left and `reset` in its `SignOutHook`.
- **User-Agent** (UL-715): `app/<version> (Android <major>)` on every request to the api. The api stores the system of
  a new session from it, and every device list shows it; sessions from before stay "Unknown device" until the next
  sign-in. The phone's model is not sent, since nothing reads it.
- **Recovery without the second factor** (UL-723): "No access to the app or recovery codes?" on the code
  entry opens a screen inside the same step, says what will happen and sends
  `POST /api/auth/login/two-factor/recovery` with the sign-in's ticket, on the public client. The server
  emails a letter that can cancel it (its link opens in the browser) and answers when the second factor
  goes. The ticket stays good, so the code still signs in afterwards. One request for a sign-in: its state
  lives and goes with the ticket, and an answer about an older ticket is dropped. The way back to the code
  works while a request is out, and its late refusal never disturbs the code entry. After a 429 nothing is
  sent until the server's time is over, also after a way back or a rotation, and also when that is more than
  a day; a wait over a minute is told without a countdown. The answer may take 20 seconds in all: the server sends the letter first. Without
  one the text says that the letter may be on its way.
  A letter may be out after no answer and after a 503, which the server also sends after mailing one
  (UL-900): that warning stays with the ticket, beside later refusals and after the way back, until a
  letter is confirmed. The texts stand below the buttons of a screen that starts at the top, so no button
  moves when one appears and everything fits; when it would not fit (a short screen, large text), the screen
  scrolls up to show it. A finished password reset ends every unfinished
  sign-in (`SignIns.endUnfinished`), as the server does for its account: the app cannot tell whose the
  reset was. The ticket and the typed code are in memory only, not in saved state.
- **Passkeys** (UL-533): Credential Manager (`androidx.credentials`, plus its Play services module for
  Android 13 and older) over the api's WebAuthn routes (UL-530). The api's options go to the prompt
  as they are and the prompt's JSON answer goes back as it is (`auth/Passkeys.kt`). Signing in uses
  a discoverable passkey, so no email is typed; adding one (the Security screen) re-authenticates with the
  password and the two-factor code when the account has them. A closed prompt says nothing.
  Needs the server's `PASSKEY_EXTRA_ORIGINS` to list `android:apk-key-hash:<base64url sha256 of the
signing certificate>` for each signing key, and the site's `assetlinks.json` (UL-494) to grant
  `get_login_creds` to the same fingerprints.
- **Passkey list and removal** (UL-719, `auth/PasskeySettings.kt`, `ui/profile/PasskeysSection.kt`, under two-factor on
  the Security screen): the name, when each was added and last used, whether it is synced, in the device's date format.
  The removal takes its proof in its own request, so it has its own dialog, not "Confirm it's you": exactly the password
  and code the list's `reauthentication` names, `{}` when neither (a sign-in of the last ten minutes stands in). The
  request is sent once. A 404 `auth.passkey_not_found` is a removal; after a lost answer the list is read again and
  "removed" is never claimed. A 429 is waited out also over a closed dialog or screen, and holds adding too when the
  attempts are counted together. Both requests of adding are sent once, and the list is read again after each try.
  Leaving the screen drops a prompt on its way, not a passkey already on its way to the server, and not the request
  for the options, whose 429 is still waited out. The server cannot take
  the passkey out of the device's password manager, so the screen says to delete it there too. At 20 passkeys (the api's
  limit) adding is off. While the add card asks for a
  code the window is secure (no screenshots): a recovery code is typed in the open. Dates are read as text: one that cannot be read hides its line, not the list.
- **Google sign-in** (UL-529): Credential Manager's "Sign in with Google"
  (`GetSignInWithGoogleOption`, `com.google.android.libraries.identity.googleid`) with a single-use
  nonce from `POST /api/auth/google/nonce`; the ID token goes to `POST /api/auth/google` (UL-526).
  The sheet needs the **web** OAuth client id of the Google Cloud project, passed as
  `-PgoogleWebClientId=…` or `GOOGLE_WEB_CLIENT_ID` and never committed; a build without it has no
  Google button. The Android OAuth client (package name + SHA-1 of the signing key) only has to exist
  in the same project.
- **Apple sign-in** (UL-525): Apple has no Android SDK, so the app opens Apple's web authorization in
  a Custom Tab through the api's relay (`docs/apple-android.md`): `POST /api/auth/apple/android/start`
  with a PKCE challenge, Apple posts to the api, the api sends the browser to
  `<scheme>:/oauth/apple?code=…&state=…`, and `POST /api/auth/apple/android/complete` spends the code
  with the verifier. The server's `APPLE_SIGNIN_ANDROID_REDIRECT_URI` must be that address for the
  build (`app.<slug>:/oauth/apple` for release; an https App Link is not supported by the app yet).
  Without the server setup the button answers "not available". The relay's docs arrive with the
  api's UL-525 PR (`docs/apple-android.md`).
- **Profile and settings** (UL-713, `ui/profile`): the name, time zone and language, and the theme. Only
  the changed fields are sent. On Android 13+ the profile language is also the app's: a newer one from
  the server is applied here, and one picked for the app in the system settings is saved to the profile
  (`reconcileLanguage` in `auth/AuthRepository.kt`). Below 13 the app follows the device.
- **Theme**: light and dark after the system setting or the choice in the settings
  (`settings/ThemeStore.kt`), colors from the web tokens (`ui/theme/Theme.kt`). **Strings**: English in `res/values`, Russian in `res/values-ru` (the
  Russian strings live there and nowhere else in the code); the app's language follows the
  system or the per-app language setting.
- **Icon and mark**: vector drawables drawn from the brand kit (the web's `BrandMark` outline and
  colors): an adaptive launcher icon with a themed (monochrome) layer, and `brand_mark` with a
  light and a dark variant.
- **Notification settings** (UL-675): the profile's "Notifications" row opens "Do not disturb" and "Working hours"
  (`ui/profile/NotificationSettingsScreen`, one composable per section, so the next settings add a file and a line).
  `notifications/QuietTime` holds the signed-in account's values in memory, is emptied at sign-out, a session end or
  another account, and is the twin of iOS's `QuietTimeStore`.
  - The two sections are read and written apart. They are read when the screen opens, on the return to the app and on
    pull-to-refresh, and "Do not disturb" also for the profile row. Within a section the newest read wins and a write
    drops the reads asked before it. A 403 or 404 hides that section until a later read succeeds.
  - Nothing is optimistic. After a lost answer the section is read again: an end within two minutes of the one asked
    for counts for the half hour, the hour and a picked time, "morning" only the next 09:00 of the profile zone
    exactly, "off" only the server's null. If that cannot be told, the screen says that it may have been changed.
  - An ended period switches itself off by the clock, without a request. Times are picked and shown in the profile
    zone; an id the device does not know falls back to the device zone.
  - Unsaved working hours stay while the screen is open, through a rotation; they go when it is left, also by
    switching the tab, and with the process (they are only in memory). They never go while a save is out
    (`WorkHoursFormState`). Switched off, they are sent as a literal `"workHours": null`.
  - "Saved" and "Do not disturb is on/off" are snackbars, so they are seen on a small screen and no button moves.
    "Changed elsewhere" stands above Save, in room kept for it.
  - The settings are only stored and shown: pushes follow them once the server does (UL-724).

## Build

From the repository root:

```sh
npm run android:build
```

or `make -C android build`. The debug APK lands in `app/build/outputs/apk/debug/`.
`make -C android test` runs the unit tests (the API client and the app);
`make -C android check` is what CI runs: the tests, all three build types and Android lint.

Without make (Windows), from this directory: `gradlew.bat :app:assembleDebug`. Android Studio can
open this directory as a project directly.

Releases to Google Play (UL-521): a tag `android-vX.Y.Z` on `main` builds the App Bundle signed with
the upload key and puts it on the internal testing track; see `docs/android-release.md`.

## Product name

The app never spells the product name. The launcher label and the application id (`app.<slug>`,
debug `app.<slug>.dev`) are read from `packages/config/product.ts` by `app/build.gradle.kts`, the
single source the `name-guard` check enforces. The Kotlin package is the neutral `app.mobile`.

## API client

The `:api` module holds the client generated by
[openapi-generator](https://openapi-generator.tech) (Kotlin, Retrofit, kotlinx.serialization) from
the API's OpenAPI document: `openapi/openapi.json`, a pinned copy of planktonic's document (root
README, "API document"). Everything under
`api/src/main/kotlin/app/mobile/api` and `api/.openapi-generator` is generated: never edit it by hand.
Only `api/build.gradle.kts`, `api/.openapi-generator-ignore`, `api/src/main/kotlin/app/mobile/json` and
`api/src/test` are written by hand. The generated `ApiClient.kt` is excluded on purpose: it logs request bodies, tokens included.

```sh
npm run gen:mobile                          # regenerate the Swift and Kotlin clients from openapi/openapi.json
npm run check:mobile -- --platform android  # regenerate and fail if the committed client changed
make -C android test                        # unit tests: the client decodes packages/contracts/fixtures
```

**Null in a request** (UL-879). The app's JSON leaves out a field that is null, and for the API null and
absent differ: null clears a task's assignee, an absent field leaves it. So `scripts/gen-mobile.mjs` gives
every field of a request body that may be null the type `Nullable` (`app.mobile.json`), by one rule for
all operations. An optional one is `Nullable<T>? = null`: leave it out to change nothing, pass
`Nullable(null)` to clear it, `Nullable(value)` to set it. A required one is `Nullable<T>` without a
default and is always sent, so forgetting it does not compile. Answers keep plain nullable types.

The generator runs in Docker (an image pinned by digest in `scripts/gen-mobile.mjs`), so regenerating
needs Docker but no extra JDK setup. The sync-api workflow regenerates it whenever the API changes;
the `android` CI job runs the check and fails on a stale client.

## CI

The `android` workflow (`.github/workflows/android.yml`) runs the client check and
`make -C android check` on Ubuntu, on every pull request and push to `main` that touches `android/`,
the API document, `packages/` or the generator.
