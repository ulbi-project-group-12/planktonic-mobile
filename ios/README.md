# iOS app

Native iOS client: SwiftUI, Swift 6 with strict concurrency, an XcodeGen project, iOS 18 and newer
(iPhone XS/XR and later). The app skeleton (UL-498) has the three environments, light and dark
themes, English and Russian, the brand icon and mark, and the "update the app" screen; screens
behind sign-in arrive with the later phase A tickets.

## Layout

| Path                 | What                                                                                                                                                                                                        |
| -------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `App/`               | the app target: SwiftUI screens, `Assets.xcassets`, `Localizable.xcstrings`, `Info.plist` (Staging, Release) and `Info-Dev.plist` (Debug: plus the ATS exception for the local api, `scripts/check-ats.sh`) |
| `Packages/AppCore`   | logic without a screen: environments, app version, the update gate, request headers                                                                                                                         |
| `Packages/APIClient` | the generated API client (below)                                                                                                                                                                            |
| `Config/*.xcconfig`  | build settings per environment                                                                                                                                                                              |
| `project.yml`        | the XcodeGen definition                                                                                                                                                                                     |

Logic goes into `AppCore`, where `make test` runs it on the Mac without a simulator.

## Machine requirements

- macOS with **Xcode 26 or newer** installed at `/Applications/Xcode.app` (another location: pass
  `DEVELOPER_DIR=/path/to/Xcode.app/Contents/Developer`). The Command Line Tools alone are not
  enough, and `xcode-select` may keep pointing at them: the Makefile picks the full Xcode for you.
- An iOS Simulator runtime (Xcode → Settings → Components). The build targets a generic simulator,
  so no particular device has to exist.
- **XcodeGen** 2.48 or newer: `brew install xcodegen`.
- GNU Make, which macOS ships.

No Apple developer account, certificate or provisioning profile is needed: simulator builds are
ad-hoc signed.

## Build

From the repository root:

```sh
npm run ios:build
```

or `make -C ios build`. One command from a clean checkout to the app on a simulator:

```sh
npm run ios:run
```

It builds, boots the simulator that is already running (or the newest iPhone), installs and
launches the app. Pick one with `make -C ios run IOS_SIMULATOR="iPhone 17"`.

The build writes `Config/Product.xcconfig` (the product name and slug from
`packages/config/product.ts`), generates the Xcode project and builds the Debug app for the
simulator. `make -C ios project` only generates the project; `make -C ios clean` removes
it and the derived data.

## Environments

One Xcode configuration per environment; the settings are in `Config/`.

| Configuration | Environment | Api                        | Bundle id            |
| ------------- | ----------- | -------------------------- | -------------------- |
| Debug         | dev         | `http://localhost:3001`    | `app.<slug>.dev`     |
| Staging       | staging     | `https://staging.<domain>` | `app.<slug>.staging` |
| Release       | prod        | `https://app.<domain>`     | `app.<slug>`         |

Dev talks to the api from `pnpm dev` on the same Mac, which the simulator reaches at localhost. To
use another address, pass it at launch: `SIMCTL_CHILD_API_BASE_URL=http://192.168.1.5:3001 make run`
(dev builds only).

The product domain is not in the repository (docs/server-setup.md), so staging and prod need it at
build time: `make run CONFIGURATION=Staging APP_DOMAIN=<domain>`, or a git-ignored
`Config/Local.xcconfig` with the line `APP_DOMAIN = <domain>`. A staging or prod build without it
starts on a "This build is not configured" screen.

## Minimum app version

Every request carries `X-Client: ios` and `X-App-Version` (`AppHeadersMiddleware`). At launch and on
each return to the foreground the app reads `GET /api/config/mobile`; below `ios.minVersion` it shows
only the update screen, with a button to the App Store page when the api has one. A `426` from any
request does the same. Offline, the app stays usable: the api still refuses an old version.

## Navigation

The app runs on iPhone and iPad (UL-535). `MainShell` picks the layout by `horizontalSizeClass`,
not by device. A compact width (iPhone, or a narrow Split View window on iPad) gets a `TabView`
with Chats, Tasks, Search and Profile. Search is `Tab(role: .search)`, and on iOS 26 the tab bar
shrinks while a list scrolls down. A regular width gets a three-column `NavigationSplitView`: the
sidebar, the section's list, then the channel.

Both layouts draw one `AppNavigation` (in AppCore), so rotating or resizing keeps the open section,
channel and thread. A large iPhone in landscape keeps its tabs: three columns need a regular height too.
⌘N starts a new message and ⌘K jumps to a channel (while a composer has the focus, ⌘K is a link). Both are scene menu commands, so they show in
the iPad menu bar and when ⌘ is held. ⌘N replaces File › New Window. Bars and
sheets keep their system backgrounds, so Liquid Glass applies with no extra code.

### New message and group conversations

- **New message** (UL-624; ⌘N and the list's button) lists the workspace's people without the reader,
  with a search. One person ticked opens the direct message (`POST …/direct-messages`, which finds or
  creates it), two to 49 make a new group (`POST …/group-conversations`). `NewConversation` (AppCore)
  owns the sheet.
- **A group is created once, also after a lost answer** (UL-1060; the api and the web: UL-1038). The POST carries
  a `clientRequestId`. `CreateAttempt` (AppCore) keeps it, one for each sign-in and workspace, longer than the
  sheet, until it is known what was made: a repeat with the same key and people opens the group of the first
  try. The key stays when the people change, the sheet is closed or another workspace is shown. It is in memory
  only: a sign-out drops it, and a restart of the app forgets it, so a "Create" after that can make a second group.
- What frees the key: a 201 the reader was shown; `409 channel.client_request_id_reused`; and a refusal (4xx but
  for 408, or a request that never left the device) while no earlier try is in doubt. A time-out, 408, 5xx, an
  unreadable answer, a cancelled request, 30 seconds without an answer and a 201 whose sheet was gone keep it. A
  426 keeps it too, unlike on the web: it reaches the store without its status, and the app is blocked then anyway.
- That 409 means that a group of the people chosen earlier exists, and this one was not made. The sheet says so and
  offers "Open conversation", or says that the reader has left it (`channelId: null`). Only another press, with a
  new key, makes a separate group; one within 500 ms of the answer is taken for a double tap. Nothing is ever
  sent without a press. If the sheet was gone, the next one says it.
- "Open conversation" opens a listed group at once. One that no list names, or that is closed here, is asked for
  itself (`GET …/channels/:id`) and opens with the people of the answer. Only its refusal, or a `channel:removed`
  heard meanwhile, says that the reader is out; a list that lacks the group does not. After any other failure
  the button stays.
- After a lost answer the sheet says that the group may exist, with other words once other people are ticked. An
  api from before UL-1038 ignores the key and makes a second group; the app cannot tell, so the words promise
  no more than "should" and "may".
- While the POST is out the sheet cannot be closed: nothing else would tell the reader what came of it (the web
  has a toast). Once the group is made the sheet closes and makes nothing more, then the list is read and the
  group opens, unless the reader went elsewhere. A workspace switch takes the sheet away, not the request.
- Two windows share the attempt: while one creates a group the other's button waits. Afterwards a sheet with
  the same people ticked says that the group was just created in another window, and offers to open it.
- **About channel** of a group (the button in its feed; `GroupAbout`) shows the other participants and
  "Leave group", asked for confirmation. The question names the unsent messages and the draft (text,
  files, an open edit) that go with the group, as they are when it opens (UL-939). If anything it did not name is unsent
  by the time "Leave" is pressed, nothing is sent and the screen says what would be deleted; Retry asks again
  if there is any. A 404 `channel.not_found` means the reader is out already;
  after a lost answer or any other 404 the group itself is asked for (`GET …/channels/:id`), and the POST
  is not repeated. Only `channel.not_found` or `channel:removed` counts as out: a list that lacks the group
  is no reason to delete what was written there. An answer counts only for the
  membership it was asked about (`ChannelDirectory.Membership`: removals, listings, what was written, sent, retried,
  edited or attached here, and `ChannelSightings`: any success
  under `/channels/:id/` or of the group's details, a list of groups that has it, a found or saved message, a live event,
  noted as it arrives, whenever it was asked for). Once that has changed, the group is asked for again after any
  answer, a 204 too, unless the group itself said that the reader is in: that ends the leave with nothing deleted. The
  deletion compares it once more: the reader can be back since, and no event says so. Without a clear answer then nothing is
  deleted and the screen says "Couldn't leave"; only a 204 followed by nothing but `channel:removed` needs none (the cases are in a
  table at `ChannelLeave.leave`, the same as on Android). What leaves the device is what `channel:removed`
  removes (the draft and the unsent messages too), plus the row. A direct message has no such screen.
  A `channel:removed` heard before the end has taken what was there. Without a 204 the leave only found that loss: what was
  written after it stays in the channel, and the screen closes (UL-988), also after a workspace switch (UL-1084). A 204
  takes that too.
  A leave without a clear answer is finished later, see "Lost channels".
- Both belong to the sign-in they were opened under: after a sign-out, a session end or another sign-in
  a late answer changes nothing. A new conversation opens nothing once its sheet is closed or another
  workspace is chosen. A leave goes to the group's own workspace and counts whatever is shown by then.

### Creating a channel

- **New channel** (UL-618; Android: UL-619) is the "+" beside the name of a project in the channel list, shown where
  the server says `canCreateChannel`. The sheet has a name (1 to 80), a description (up to 1000), counted as the server
  counts, and "Private channel". `NewChannel` (AppCore) is one stay of the sheet in a window; `ChannelCreation` is
  the new channel of one project, with its text, and outlives the sheet for the sign-in, in memory only. Every window
  that opens the sheet of a project shows the same one.
- The route (`POST …/projects/:key/channels`) takes **no idempotency key**, so `CreateAttempt` does not fit. A press
  sends one request and the app never repeats it. While it is out the sheet is locked, at most 30 seconds, also when
  it is opened again after a workspace switch.
- A 201 lists the channel and opens it at once; the lists are read behind it. If the reader wanted something else
  since the press (another channel, tab, sheet, link or workspace; `AppNavigation.place`), it is not opened: a
  banner says "Channel … created" and offers it, once no sheet covers the window and while a list has the channel. With
  another workspace on screen nothing is said, now or later: the lists have the channel on the way back. If the
  project's workspace is on screen, but the shell of the press has gone (a password-reset link takes its
  place) and no other window shows the sheet, the answer counts as lost, and the next sheet names the channel.
  `RootView` owns the navigation of its shell and says when the shell goes; `onDisappear` would not do, since a sheet
  that covers the whole screen (an iPhone in landscape) causes it too. A `channel:removed`, a list that lacks the channel again or a lost
  project heard after the press is newer than the 201: then it is neither listed nor opened.
- **After a lost answer** (a time-out, 408, 5xx, an unreadable answer) nobody can know what was made. The sheet says that
  the channel may exist, the lists are read once, and an open channel of this project with a name that was sent, which
  the project did not have, under any name, before the first press for it, is named with "Open it". It is never opened by itself. This stays true
  through later failures and typing. For it the project's channels must be read before a press, and the button waits.
- A name is one in the whole workspace, whatever the case, archived channels and ones the reader cannot see included. So a
  409 is said at the name, and only after a lost answer the lists are read too. The issues of a 400 go to their field.
- A 403 takes the "+" away and a 404 the whole project, until lists asked for later say otherwise. If they
  still allow it, the sheet says that the channel could not be created. The chats, the
  search and the names go by it (`ChannelDirectory.chatProjects`), and it closes the project's tasks too ("Access refused
  elsewhere").
- The wait of a 429 holds for every project and for a sheet opened later. Of two waits the later end counts.
- "Cancel" drops the text, unless it may have made a channel (the reader closes the sheet to look at the list then) or
  another window still shows the sheet of the project, which has the same text. A
  sheet that is swiped away or goes with its workspace leaves its text to the next one, and so does "Open it" if the
  text on the sheet is not the one that was sent for that channel. A sign-out drops everything.
- No event tells of a new channel: other devices see it with their next list.

### Members and invitations of a channel

- **About channel** of a project's channel (UL-620; the same button, `ChannelAbout`) shows its members. A public
  channel has nothing more: nobody leaves one, and the server's "not found" to such a leave would be taken for
  "you are out". In a private one its admins invite, see and revoke pending invitations and remove members, and
  everyone can leave. What is offered follows the server's `canInvite` and `canRemove`, never a role: a workspace
  owner who is a plain member of the channel has no such right.
- It is read when it opens, after each change made in it, after `channel:changed`, `channel:updated` and a reconnect. The
  server tells nobody that somebody else joined or was removed; the next read shows it. An answer asked for before
  a change or a refusal is dropped. A 403 takes the controls and the invitations off at once, a 403 or 404
  of the channel everything; only an answer asked for later brings them back. After "not found" the lists are
  read once, and "Lost channels" decides what leaves the device.
- One change at a time, each sent once. When its answer is lost, the lists say whether it was made; if they cannot
  be read, the screen says that it may have been, until a later read knows, also when the right to see the invitations went
  meanwhile. An invitation that turns out to be
  accepted instead of revoked is said, for as long as that person is in the channel. The next change and a refusal
  of the channel end every such notice; a good read ends only what it answers.
- **An invitation is a link** (`https://<host>/channel-invite/<workspace>/<channel>/<invitation>`), and the server
  tells nobody about it: the inviter shares or copies it, also later from the pending list. Inviting the same
  person again gives the same invitation. On a dev build the link has the api's address.
- **Leaving** is the group's (`ChannelLeave`): the same questions, the same rules for what is deleted. When the last admin
  leaves, the server hands the role to the member who joined first, whose screen follows `channel:changed`.
- **Accepting** (`ChannelInvitation`). The link opens a sheet, which names no channel: the api has no preview. The
  workspace changes only once the reader is in the channel, so a dead link leaves them where they are, and one to
  a workspace that is not theirs sends no request. The server deletes an invitation when it is accepted, so after a
  404 or a lost answer the channel itself is asked for: a private one that is readable means in, and it opens; a
  public one says nothing, since the whole project reads it. The sheet
  can be closed at any time; then a late answer opens nothing, and the list gets the channel.
- **A switch deletes what is unsent** in the open workspace: attached files and open edits of its channels, not
  drafts (UL-611), queued messages or what is written in threads. For a link of another workspace the sheet names that workspace, and
  what would be lost (`ChannelInvitation.losing`). A workspace that is not in the list gets no name;
  the press looks for it in a new list and takes only that one from it, since a list without the open workspace would
  make the app leave it. If the first list never loaded, the whole new one is kept, however the invitation ends.
  All of it is read again at the press and before the switch. More to lose than was named stops the press, and the
  sheet says so: at first nothing is accepted yet; what was written during the request finds the invitation accepted
  already, and then only the switch and the opening wait for another press. A failed accept loses nothing. Neither does a removal known before the switch: at a later press, and after a
  `channel:removed`, the server is asked whether the reader is still in.
- A press belongs to the sheet it was made in: once that is closed it opens nothing, also when the same link is
  opened again. A damaged link opens the sheet too, which says that the invitation is unavailable.
- A link opened while signed out waits, in memory, for whoever signs in next. From the sign-in on, whatever screen follows it, or when it was
  opened signed in, it belongs to that sign-in: after a sign-out or the end of the session nobody sees it, and the link has
  to be opened again. The server lets only the invited account accept.

## Notification settings

The profile's "Notifications" row opens the quiet-time settings (UL-674): first "Do not disturb", then
"Working hours". `QuietTimeStore` (AppCore) belongs to one sign-in, is made with the profile's account id and
is retired at sign-out, a session end or another sign-in; a late answer of the old account changes nothing.

- The two sections are read when the screen opens, when the profile or the screen returns to the foreground, and
  on pull-to-refresh, and neither waits for the other: each shows its answer as soon as it has one. A failed read
  keeps what was already shown and offers Retry; a 403 or 404 hides only that section until a later read succeeds.
- Within a section the newest read wins. A write drops the answers of the reads already out, and a read asked for
  until the write has settled is made after it. A second DnD choice or a second save sends nothing while the first
  is out; a DnD write and a save can overlap.
- Nothing is optimistic. A DnD choice locks its controls until the server's answer; after a failed or lost write
  one authoritative read decides. After a lost answer that read also decides what is said: the wanted state (off by
  the server's word, not by this clock, or an end close to the expected one; "until morning" is the nearest nine) counts as done, and what cannot be told is "may have been changed". The end is
  shown in the profile time zone and expires on the injected clock, without polling. Working hours use the web's form (weekdays 09:00–18:00 behind a switch that is off), send
  sorted days and send an explicit JSON `null` when switched off. Malformed times make only that section a
  retryable load failure; an unparseable DnD end reads as off.
- `WorkHoursFormState` is the working-hours form as a state machine, separate from the stored value: null only
  turns the switch off, another device's read replaces only a clean form (under edits the screen says that the
  hours were changed elsewhere), and a save answer cannot overwrite newer typing. A lost answer whose read
  finds the sent hours stored counts as saved. The save ends only with a read asked for after it; if that one
  fails too, the screen says that the hours may have been saved, until a later read knows. A request that never
  left the device is only offline.
- Unsaved hours last as long as a settings screen is open, as on the web. Each screen reports itself with
  `screenOpened`/`screenClosed` and its window's end with `windowClosed`; when the last one closes (another tab
  counts, the background does not) edits go, except the form a save is sending. The end of such a save is silent
  on the next visit, unless a read shows that the stored hours differ: then the failure is shown once.
- VoiceOver gets its news from the store (`newsCount`, `takeNews()`): the first window to ask takes it, so two
  windows say it once, and nothing is said after the last screen closed or the sign-in ended. The outcome of a DnD change
  made on an earlier visit settles without news.
- These settings are only stored and shown here. Delivery does not wait for them until UL-724, and the app adds
  no client-side notification mute (D9/D10). The texts are the web's, which already say that Telegram and push
  wait, so that both read alike.

## Notification centre

The bell over the list of chats (UL-670) opens a sheet with the reader's notifications from all their workspaces, the newest
first, older ones with "Show older notifications". It belongs to the sign-in, not to a workspace, and is kept in memory only: no text of it is
written to disk or to a log.

- **Rows** (`NotificationRows.swift`, the only place that reads the wire): one text and one target for each type, and "New
  notification" for a type or a payload the app does not know, so no row fails its page. A row whose parts contradict each other leads
  nowhere. A standup reminder leads nowhere, as the app has no standup screen; a review request names its pull request
  and has no link yet (UL-1002).
- **What may be shown** (`NotificationCenterStore.swift`): a row names its channel, task or project only if its page was asked for
  after the last loss of that, or of its workspace, project or channel, was heard. Every refused request is heard, whoever asked and also when their
  screen or workspace is gone: `RefusedPlacesMiddleware` (`RefusedPlaces.swift`) sits in the client of the sign-in and reads what is lost
  from the path and the error code. It cannot see a channel, message or task that only the body names, or no part of the request: **whoever makes such a request
  has to name it** with `RefusedPlaces.$unnamed.withValue`, as a forward (its target), a task from a message and the two requests of an upload do.
  When the code may mean either of two places, both are hidden until the next list. Otherwise a screen that handles a 403 or 404 has nothing to add for it. `access.forbidden` and the rights to
  read or write tasks or to make a channel count for the whole project; a right to one other action, or a part such as an invitation or a file, is no loss.
  Lists that lack a place count as a loss of it.
  A lost row stays in its place without its text; one read follows, and only a later answer names it again. An event is no answer:
  it only has the list read. A 403 or 404 without an error code, or one about the account, is no refusal. A pull request
  may be seen through any project, so a lost workspace, project or channel hides review requests until the next answer. What is still closed on
  screen in the present workspace stays hidden here too.
- **When it is read:** when it appears, on a pull, after such a loss or return and after a connect: all pages that are here, swapped in at once,
  one request after the other. So a loss in a list of 40 pages takes 40 requests in a row, once; what else is lost meanwhile joins the next pass.
  The cursor is an id in the order of time, so new rows move no older page. After a connect (`ChannelDirectory.noteConnected`, not the end of the
  catch-up) the rows wait two seconds for the new answer (the web's UL-1113), counted from the first connect since the last good read, and go at once when a read fails or nobody looks. Without a connection
  they stay until a read fails, be it of the newest or of older rows. After a 429 only the
  reader's own presses ask until the pause has ended.
- **Nothing moves under a finger:** new rows show at once at the top of the list; further down they wait for "New notifications"
  (`NotificationHold`). What failed stands over the end of the list.
- **A tap** (`NotificationOpening.swift`) asks the server for that one message or task first. A refusal is said and told to whoever shows
  something of the place; nothing else opens instead. Then, with nothing awaited in between, the workspace changes
  (`WorkspaceStore.enter`, `ChannelDirectory.enter`) and the place opens: a message in its channel, a reply's whole thread, a task.
  If the switch would delete files or an edit that are not sent, the reader is asked first. Any newer wish of theirs wins,
  also a tap on a row that leads nowhere, and a workspace chosen in any window (`WorkspaceStore.choices`); an older choice that still waits yields to the tap. A workspace that is being created or joined
  counts from the moment it was asked for: if something newer was chosen since, it is in the list but not opened. A place that was lost and is back
  before the answer came does not open. A conversation that
  no list has named yet is announced with `ChannelDirectory.expect`, so its feed is not taken for one of a project channel.
- **The number on the bell** (UL-1004, `NotificationCount.swift`): the unread notifications of all workspaces, "99+" above 99, from the sign-in on
  (`ChannelDirectory.followNotifications`). It is only ever the server's own number (`unread-count`); nothing is added or subtracted here. It is asked for
  again after an event, the answer to a marking, a connect, and when the reader opens or pulls the list: 300 ms to gather, one request at a time, one more if something
  came during it. A connect really ends the request that is out. A failure keeps the number and is repeated after 10 seconds, then less and less, up to
  5 minutes; what the reader does cuts that short. Without a connection, in the background too, only what the reader does asks. A 429 to any request
  of the centre holds back the number and the list; a press still goes out. It counts what the reader has lost too, as the server and the site do.
  The badge of the app's icon is another number and stays so: the unread messages (`AppBadgeUpdater`).
- **Events** are heard at once (`RealtimeStore.arrived`), not after the catch-up. `notification:new` has the whole row, which takes its place without a request;
  one that came during a read is put in again after it, and one older than the pages here waits for its page. It names a place no more than the newest page here may, and not one that a
  list has lacked since: it can have been written before a loss. It ends no doubt after a connect. An event that cannot be read has the number and the list read.
- **Marking:** a tap marks the row at once, whatever becomes of the opening, and also one that leads nowhere; a swipe, or "Mark read" among VoiceOver's actions, marks it without
  opening. If the server does not take it, the row is unread again and "Try again" stands over the end of the list; nothing repeats it by itself. It goes
  once the row was read in another way, whatever came first. A failed "Read all" is only about what was there at the press: a later notification neither keeps it nor brings it
  back. Pressed without a list, nothing tells what was there, so the failure goes when the list comes. VoiceOver says a failure once, also one that shows only when the list is back; one more beside a shown one is not said. A swipe, "Mark read" and "Read all" end no lookup of an earlier tap: they do not say where the reader wants to go.
  A row that was read one by one stays read whatever an older list or event says. Looking marks nothing.
- **"Read all"** waits for the server, whose moment (`upTo`) decides: what comes meanwhile stays unread. Its answer and its event say the same moment, and the second
  of them changes nothing. Rows up to it, also of an answer on its way, show as read, and the list is read once more: one that was committed late may still be unread.
- **A file that the server refuses** with `file.download_forbidden` may be of a lost channel, or its link has run out: the channel is asked once
  (`MessageFeed.noteDownloadRefused`), and only a refusal of that counts as a loss.

## Tasks

- **The Tasks tab** (UL-634): a project picked in the title (`toolbarTitleMenu`, projects without
  channels too) and its tasks by number: key, title, status, assignee, due date. The choice is kept per
  workspace for the sign-in, in memory. iPhone pushes the card, iPad shows it in the third column.
- **My work** (UL-660, the web's UL-310 and UL-311): the first of the two parts of the section, beside "Projects", and
  the one a sign-in starts on; the choice is kept in `AppNavigation.tasksSegment`, in memory. Open tasks of the reader
  grouped by project, then the messages that mention them, newest first, with "Show older mentions". `MyWorkStore`
  (`MyWork.swift`) is owned by `TaskStore`, so it ends with the sign-in and the workspace, and hears from it of lost
  channels, projects and tasks, of task events and reconnects. A 403 or 404 of either read, of the
  channel lists, or of another read of the workspace (Saved, search, presence, its people) is one of the workspace: both
  halves go until a read asked later succeeds. Each load of the lists says which projects the reader is in
  (`canCreateChannel`: an admin of the workspace sees the others too) and which channels there are: rows of others go, unless they were asked for after the lists came, and are
  read again. A mention of a channel that is closed is not shown. A lost project takes the mentions that are not known
  to be of another one (they do not name their project). A read holds its half for 30 seconds, with all its pages; a refusal
  that comes later still counts. A half that failed has its own "Try again"; a refresh that failed says so in the place of
  the title of its half, so no row moves. Mentions are
  not live, as on the web: they are read on each appearance, pull and reconnect, and when the reader is in a project again
  (the event, lists or a read of the project that say so), with as many pages as were loaded. Only
  a deleted message leaves at once, and an edited one that is on screen has them read again. A reply opens
  its thread (not scrolled to the reply), a channel message its channel around it. Review requests: UL-1002.
- **A late refusal of a project** (UL-1111): one that was asked for before an answer that let the reader in. In "Projects"
  it closes nothing and what is open is read again (below). In "My work" the tasks of the project, and the mentions that
  may be of it, go as soon as any refusal of it is heard, however old, and whether or not something of it is open
  (`TaskStore.doubt`): of two answers nobody knows which one the server gave last. So does a refusal to a request of an earlier
  visit to the workspace, and a channel list that is not found in a load of the lists that is not used; not one to another
  sign-in. One read of each half follows, after the project's own reads (`MyWorkStore.holdCut`), and only an answer asked
  after the refusal brings the rows back. Each half owes that read (`tasksDue`, `mentionsDue`) until one asked later has
  ended: an older answer may lack the project without a sign of it. When lists or a read of the project let the reader in
  again, both halves owe one more, after the project's other reads (`projectBack`). If that read fails the half says
  so, the rows stay away, and the next one is that of a reconnect, an event or the reader.
- **One way to a task:** `AppNavigation.open(task:)`. Plaques, mentions and links are to call it. A link from
  outside the app does not open a task yet (UL-992).
- **`TaskStore`** (AppCore) belongs to one sign-in and workspace and keeps everything in memory: tasks are
  not stored for offline use, though what was loaded stays on screen. Reads of one list or card never overlap (one out, one waiting). A failed refresh
  keeps the last rows. A 403 or 404 takes the project (or the task) off the screen until a read succeeds.
  A list of projects without the project takes its tasks off and asks again; a lost channel takes the
  source message off its cards until they are read again. A list answer never puts an older version over a
  newer row. A list asked before a task's own 404 does not bring its row back: the other rows are taken and the
  list is read once more (UL-1047).
- **Access refused elsewhere** (UL-1092) closes "Projects" by the signals of "My work", also when its own reads do not go
  through. The workspace, refused to any call that says so: lists, cards, pickers and the tasks under messages go, and the
  section says "Workspace not found". One project: lists that lack it, that show a workspace admin outside it
  (`canCreateChannel`) or whose channel list is a 404, and a refusal of its pickers, a save, a new task or a new channel,
  since who may read tasks may do all of these. `workspace.not_found` to any of these is of the whole workspace and closes it
  at once (`TaskStore.isOfWorkspace`); a read that hears it of a workspace already refused is not asked again by itself. One that hears it twice while the other
  reads let the reader in is not started by itself either, until lists, a reconnect, an event or the reader ask
  (`refusedReads`): what it would bring says "try again" meanwhile. The refusal of a message a task is made from takes nothing, nor does a 403 of the account (`auth.`, `platform.`,
  `impersonation.`; for the whole workspace too, `ChannelDirectory.isRefusal`), being offline, a timeout or a 5xx.
  Everything has the moment its question was **asked**: after a refusal only an answer to a later question shows
  anything, and a refusal older than what is on screen only has it read again. An event is no answer: the task it brings
  shows under a message from before the refusal once a page asked later has the message. A message that comes live after
  such a page shows its task without another one. What was taken is read once by itself, so
  a stray refusal costs one read; then an event, a reconnect, later lists or the reader ask. A picker refused again
  after that closes the project again and is not asked by itself any more, so nothing goes round. "My work" is asked after
  the project's own reads. Typed text is kept as below. "Create task" in a lost project reads its list first and sends only
  if that very read succeeds. The refusals belong to the sign-in (`UnsavedTasks`), not to a visit: whatever waits for a token
  asks them before it leaves, however often the reader switches, and each visit starts with them. Only an answer asked after
  a refusal was heard takes it back.
- **Events** are hints: `task:updated` and `task:created` read the loaded list and the open card again, `project:removed`
  and `project:added` the project and the list of projects, a reconnect every list opened so far and the
  cards on screen. The realtime handler starts these
  reads and never waits for them. `task:created` comes only for a task made from a message; another new
  task sends no event, so another device's list shows it at its next read.
- **The card** shows title, key, status (the column's name in the colour of its category; an
  unknown one is neutral), assignee, priority, due date, author, created, description as plain text and
  the source message. "Open in channel" jumps to the message only when the app already holds it: no
  route finds a message by id. In a channel the reader cannot read it is a line of text without the button,
  with or without ids in the answer (`TaskSource.place`).
- **Editing the card** (UL-636): title and description in place, status, assignee and priority from a menu,
  the due date in a sheet, to the minute in the device's zone. Each field is its own save, one at a time:
  `PATCH` with the version and that field only (`TaskFieldSave.swift` is the rule, `TaskEditing.swift` the
  requests). The value is on the card and in the list at once, laid over the server's copy and never written
  into it, so a rollback only drops it. A 409 where only other fields changed is sent again at the newer
  version, three times at most; one that already has my value is a success; the reader's own earlier value, stored
  or perhaps stored, is not a conflict either, unless an answer showed another value after it (`TaskSightings`
  keeps what the answers told of a task). Any other 409 shows the other person's value and keeps mine with Retry,
  which saves it over. Another failure keeps the value too; Retry then sends the same version again, so a change
  made meanwhile still shows as a conflict. A late 409 is judged by the newest version known, and that one is
  shown, so a choice that a newer read shows replaced is a conflict, not "saved". There is no Retry where it
  cannot help (400, 403). A 404 takes the task or the project off the screen until a later read brings it. After an
  answer the card is read again, and a read that shows a kept value settles it.
- **A save asks again as it goes out** (`Departure`, UL-1047), also after a token refresh. Nothing leaves once
  the task was refused. The repeat after a 409 does not leave after a workspace switch either: it ends as a
  failure with Retry. A first save does leave then, since the person pressed it.
- **What is not saved stays in memory** until it is saved, dismissed or found on the server: a refused value and
  a title or description still being typed outlive the closed card (its row says "Not saved") and the
  background, and are the same in both windows. When the task is refused, picked values go; typed text is kept
  unseen, the screen says so, and it is back in its editor once the task can be read. It outlives a visit to
  another workspace too (`UnsavedTasks`, one per workspace and sign-in, kept by `ChannelDirectory`): a save
  that was out ends there with its answer, and the next visit shows the outcome once the task is read; a 409
  of other fields is not answered there, it is a failure with Retry. Being left without any workspace keeps it
  too. Signing out and the end of the app drop everything: nothing is written to disk and there is no offline
  queue.
- **New task** takes a title (80) and a description (1000), all the route takes. **A task is created once, also
  after a lost answer** (UL-1062; the api and the web: UL-1022), by the rules of a group (UL-1060, above): the POST
  carries a `clientRequestId`, and `CreateAttempt` keeps it until it is known what was made, whatever text or
  project the form holds by then. There is one for each project's list and one for each message, as on the web, in
  `UnsavedTasks`: for the sign-in, in memory only. A press sends one request, and waits for a list only in a
  project that was lost (UL-1092).
- After a lost answer the sheet says that the task may exist, and the next press finds it. The 409
  `task.client_request_id_reused` means that an earlier version exists and this one was not made: the sheet offers
  "Open WEB-7", or says that the task cannot be opened (`taskKey: null`). Only a press after that makes a separate
  task. "Open" shows a task that is here at once and asks for any other one itself; only its refusal says that it is
  not available.
- The form can be typed in while the POST is out. What was typed since is not in the task: the sheet stays with it
  and names the task. A task whose project was lost meanwhile is not shown, and the sheet says that it may exist.
  That is so too when only another form's request was refused with 404, unless a list asked for after that request
  had let the reader in (UL-1118): the key is kept, and the next press finds the task.
- The next form of the same list or message starts with one text (`TaskCreation.draft`): the text of a form that
  went before the reader could learn what became of it, or, after "Open", the text on the sheet, since it is in no
  task. It is told by the key it was sent under, so a form whose text was settled long ago cannot put it over a later
  one. It goes when the reader is told that a task was made of it. Of two such forms the last one that closed counts.
  Closed by the reader after a clear answer, a text is gone. A refusal that came with the form gone brings the text
  back, without its reason.
- The words of a message stay hidden with a closed channel also when they come back after the message was edited.
- An event, a list or a task that looks the same ends no doubt: none of them says which request made a task.
- **Task from message** (UL-642): "Create task" in the menu of a stored message of an active channel (not in a
  thread). It is the same `NewTask` and goes the same way, with three differences. The project can be picked
  among those the reader is a member of, the channel's own first; a refusal goes when another one is picked. The
  title is the first line with words, without Markdown marks, and the description the raw text
  (`TaskSourceText.swift`, the web's rules). The reader stays with the messages: the plaque is there at once and
  a banner offers to open the task while the project still has it. The project and the texts are locked while it
  is sent. A message that is deleted or lost meanwhile, or whose channel is archived, sends nothing, also not
  again after a token refresh, and what was typed stays. A press after a lost answer goes out all the same: the
  server looks for the task before it looks at the message, so it finds the first one or refuses the lost message.
  In a channel archived meanwhile it can still make the task that was asked for before.
- **Plaques under messages** (UL-642, `TaskPlaques.swift`): key, title and status of the tasks made from a message,
  by number; a tap opens the card. They are kept apart from the messages, since only a history page tells all of
  them: an edit or a sent message without `tasks` tells nothing. `TaskLedger` (one per workspace and sign-in) keeps the
  newest version known of each task, from events, lists, cards, saves and creations. Every page and task request takes its
  next moment when it goes out: of two answers the one **asked** later counts, and an event counts from when it is
  heard. A page's plaque has no version, so when an answer asked before the page comes after it with something
  else, the page's stays and the row is read once more. A lost project or task hides its plaques until something
  asked later has it again, a refused channel all of them until a page, also those of a message that
  comes by event before it; the rows are read again by the feed's
  own verification, with its growing pause. None show on a deleted message or in a thread.

## Forwarding

- **Forward** (UL-607) is in the menu of a stored message, also in an archived channel: reading is enough to
  forward from. Not on unsent rows, deleted messages or thread replies. The sheet (`ForwardMessage` in
  AppCore, one per window through `AppNavigation.forwarding`) offers what the web offers: the open channels of
  the reader's member projects, direct messages with an active peer, groups, never the source. A public
  channel is offered only to a public source of the same project; when the source is not public the sheet
  says why public channels are missing. The list follows the lists while the sheet is open, and a chosen
  target that leaves it is not sent. Channels are grouped by the project's key, shown when names repeat. The server decides about each request.
- The note goes as typed, 4000 UTF-16 units at most. One `clientMsgId` for each target and note, kept while
  the sheet lives: going back to a pair sends its key again, so a retry after a lost answer (30 seconds at
  most) gets the stored copy. "The same note" is the note as the server keeps it, without outer white space
  (JavaScript's `trim()`, so spaces alone are no note), and in any Unicode normal form. A changed note is
  another pair with its own key, which is stricter than the web: the server would answer a repeated key with
  the old note.
- The warning "may have been forwarded" stands whenever the chosen pair got no answer. With A in doubt, picking
  B hides it and B is a forward of its own: it neither takes A's copy back nor says anything about it. Back on A
  with the same note the warning returns; it goes by the pair, so it also hides while the note is another one.
  Only an answer that the server gives after its look for a stored copy ends the doubt (`message.not_found`, the two
  send refusals, a reused key); a 401, a limit or a validation error does not. When the chosen channel is gone,
  archived or takes no such message by then, or the source or the message is gone, the warning says that it cannot
  be sent again instead of offering another try. The keys go with the sheet: a new sheet makes new ones.
- A refusal keeps the sheet and the note. After "channel not found" the source is read again (within the same
  30 seconds) to learn which channel is gone; nothing of the source shows while that is unknown, until a read or
  a send refusal proves it is readable. A copy proves nothing: for a key it knows the server returns the stored
  copy without looking at the source. That read brings the message as it is now, deleted or edited; a refusal
  closes the source as any other does (UL-1076). A target refused this way is offered again once
  lists asked for later name it. The sheet follows the newest copy its feed has had (`MessageFeed.hold`), also when
  the feed shows another part of the history. After a sign-out, another account or
  workspace a late answer changes nothing.
- The copy is not inserted by hand: the target gets it by `message:new` or its next read. The sheet then
  offers "Open", which jumps to it.
- **A forwarded message** shows the note and under it a card: "Forwarded", the original's date, its text and
  "Open original" (`messagesList?aroundMessageId=`); of two taps the last one counts. A reader who cannot see the original is told the message
  is not available. The card names no channel, as on the web.

## Realtime

Live updates (UL-506) come over Socket.IO. The client is our own, in AppCore, rather than a third-party package: `SocketProtocol.swift` and `RealtimeSocket.swift`.

**Protocol**

- Engine.IO v4 and Socket.IO v5 over `URLSessionWebSocketTask`.
- WebSocket transport only, the default namespace, and text packets only.
- The api sends events. The app sends CONNECT, pong, acks and one event of its own, `typing`, without an ack (`RealtimeSocket.emit`).

**Connection**

- The handshake carries `{"token": <access token>}`.
- On `auth.unauthorized` the client refreshes the token once (through an authenticated request) and retries at once.
- On `auth.email_not_verified` it stops trying.
- The server pings and the client answers. If nothing arrives for `pingInterval + pingTimeout`, the socket is treated as dead and opened again.
- Retries back off exponentially with ±50 % jitter (0.5 s doubling to 30 s).
- The time comes from `SocketClock`, for the event store too, and what the store asks of the session goes through `RealtimeAccount`: protocols, not stored async closures with a default value, which aborted debug builds of Swift 6.3 (UL-769, UL-797).

**Lifecycle**

- The socket opens when the main screen appears.
- It closes in the background, where iOS would freeze it anyway.
- It reconnects when the app returns or the network changes (`NWPathMonitor`).
- Sign-out drops it.

**Catch-up**

- Socket.IO delivers at most once and keeps nothing for an absent client. So after every CONNECT, `RealtimeStore` reloads the lists and asks each open feed for what came after its last message (`afterSeq`).
- Then the newest page is fetched again, so edits and deletions made meanwhile show too. The merge keeps the higher `version`, so it never undoes a live edit.
- The open Saved list fetches the page span already on screen again. It applies live edits, deletions and channel-access losses to the whole span before replacing the rows, so events between two page answers are not undone.
- The other loaded rows, an open place in the history above all, are read again once per connection (UL-831), page by page beside the live events. They change in place, so the list does not move, and a message missing from the answer stays: only `deletedAt` deletes. A failure is tried again after a growing pause, up to a minute. A new disconnect, leaving the channel, another window or a sign-out ends it.
- When the feed is too far behind, the newest page replaces it.
- A live message that does not join the feed triggers the same catch-up.

**Who is online** (UL-597, `WorkspacePresence`)

- A green dot marks people known to be online: in the list of direct messages, in the title of one, among the participants of a group and the members of a channel. VoiceOver says "Online". A group's own row has none, as on the web.
- Without a dot a person is offline, or it is not known; the app never says "offline". Nothing is known while the socket is down, until the snapshot has come, and after the server refused the workspace.
- The snapshot (`GET /workspaces/:slug/presence`) is read once the catch-up after a CONNECT is through, since events wait for that one, and when another workspace opens. `presence:changed` is applied over it. An event during the read asks for one more; what comes during that one is applied over its answer, so a busy workspace is not read without end.
- A failed read (503, 429, no answer) leaves it unknown until the next CONNECT. If the catch-up failed too, there is one more read when its retry is through, once for a connection, also when the retry was through before the read failed. A 403 or 404 of one list counts whatever the others answer, so a load of the lists waits for all of them; after a failure of another kind it ends 5 seconds later (`RestOfLists`) and has failed as a whole. The requests without an answer then go on to their own end, for a 403 or 404 only, of 4 loads at most; a further load cancels its own. After a 403 or 404, of this read or of the lists, it is read again once the server has answered a list that was asked for later.
- The dots go as soon as the socket breaks (`RealtimeSocket.Hooks.lost`), or before it is closed when the network changes. Everything else, the banner too, learns of it after the pause before the next attempt, so that a short drop does not flash it for longer.
- No event tells of somebody who left the workspace, so what was known of them is forgotten once a list calls them inactive, whatever the other lists answer, also from a snapshot asked for before that list. What was asked for or heard later than the list stays (`SavedOrder`).
- The app's own presence needs nothing: the socket closes in the background, and the server waits 10 s before it says "offline", as for a closed tab.

**Who is typing** (UL-986, `ChannelTyping`, one for each feed)

- The line above a channel's field shows who types there: two names, then how many more. A `typing` event shows a person for 5 seconds, a further one goes on from there without moving the name, and their `message:new` ends it at once. A thread has no line of its own; what somebody types in one shows in the channel, as on the web.
- Both events are heard as they come (`RealtimeSocket.Hooks.arrived`), beside the queue that waits for the catch-up. Nothing else belongs there: the read loop waits for it.
- Names come from what the feed knows (`MessageFeed.names`), nothing is asked for them. Somebody unknown is left out, also of the number. The reader is never shown.
- The line is empty as soon as the socket breaks, when the channel closes, goes from the lists or is left, and what was there does not come back. Nothing is heard for a channel that no screen has open; a thread or a rotation over the feed does not count as leaving. An archived channel shows nobody.
- The line keeps the height of one line of its font, also when it is empty. VoiceOver says who joined it, after what it is saying, and names a person at most once in 10 seconds, whichever window asks; not while a sheet or a thread covers the feed.
- The phone tells of its own user at most every 3 seconds, and only while they add text: `ChannelDirectory.take` is for the field's own input. Text that the app sets (a restored draft, a picked mention, the formatting bar) goes through `setComposerText` and is not typing, nor is an edit of a message. The channel's field and those of its threads share one interval in all windows. It counts from the moment the packet was written, and a sent message ends it.
- Nothing goes out of a closed or archived channel, or to a direct message whose other person has left. A packet is for the connection that was up at the key press. It is never kept. Right before it is written the app asks again: the same connection, the channel open and not closed in between, no message sent since, and the field neither empty nor showing an edit. A failed one leaves the next letter free to try.

The banner above a feed shows the state: connecting, updating, reconnecting, or no connection (retrying).

## Sign-in with GitHub

The api's native PKCE flow (UL-495) runs in `ASWebAuthenticationSession` (UL-502). The steps:

1. `SessionStore.startGitHubSignIn` makes the verifier and its S256 challenge and calls `native/start`.
2. The sheet opens GitHub and waits for the `redirectUri` the api returned. That must be the app's own scheme (`GITHUB_OAUTH_NATIVE_REDIRECT_URI=<scheme>:/oauth/github`, with the second OAuth app). An `https` redirect would need a `webcredentials:` associated domain, which the app and the AASA do not have yet, so the screen reports GitHub sign-in as unavailable.
3. `completeGitHubSignIn` checks the `state`, then sends the code and the verifier to `native/complete`.

The app never sees the OAuth app's secret. Closing the sheet shows "GitHub sign-in was cancelled." and the api's refusals reuse the web's wording.

## Channel feed

`MessageFeed` (AppCore) owns one channel's messages.

- **History.** It opens on the newest page and loads older pages with `beforeSeq` as you scroll up.
- **Sending.** It sends optimistically. A message shows at once as "sending" and becomes "sent" only once the server's `201` arrives with its `seq`.
  - A failed message stays in the outbox with Retry and Delete.
  - Retry sends the same `clientMsgId` (a UUIDv7 made once per message), so the server never stores the message twice.
- **Unsent messages** (UL-809). `Outbox` (AppCore) holds those of one sign-in in all its workspaces; a feed shows its channel's part. Each is a small JSON file in Application Support (`OutboxFiles`), encrypted until the first unlock and left out of backups.
  - The file is written before the request goes out and deleted once the server's copy has come, so the app may end at any point. The next start sends what is left as soon as the profile names the user: every channel at once, each one request at a time in the order written, so a slow channel holds up only itself (UL-822).
  - The composer is cleared only after the write. If it fails, the text stays and the user can send it anyway, without the copy.
  - A channel sends one message after another. A refusal fails that message only; any other error fails those behind it too, so nothing overtakes.
  - Retries (UL-822), as on Android: after a network or server error the channel's messages show failed and the app sends them again by itself, at most 8 attempts, pausing 10 s doubled each time (about 20 minutes), or longer if the server asks (`retryAfterMs`, `retryAfterSeconds`, else `Retry-After`); then Retry is the user's. A 429 of up to 10 s, or that names no time, is waited out still "sending". A server wait longer than 24 h is not retried by the app, only by Retry. While a channel pauses nothing of it goes out: a message written meanwhile waits behind, shown failed with Retry and Delete if the server's time has more than 10 s to go (UL-824). Once no message is left for the app to send again, its backoff ends; the server's time does not.
  - The server's wait (UL-823) is kept apart from the app's own backoff. Retry drops the backoff and waits only for what is left of the server's time (at most 24 h), still "sending". The limit is per user, so a 429 also holds the other channels, for at most 60 s (10 s when it names no time): up to 10 s they wait "sending", longer they show failed with Retry and Delete and go by themselves when it is over. It holds even if its message was confirmed or removed before the 429 came. The channel that got the answer waits the whole time (at most 24 h), whatever becomes of its messages: a new one written after the first was deleted or given up waits too (UL-824). A 503 or another retryable error with `Retry-After` holds its own channel the same way, not the others; a refusal holds nothing.
  - The pause, the server's time and the count are stored (`retryAt`, `serverUntil` and `attempts` on the records; the shared limit and the server's time of each channel in `limit.wait`, with the time of writing, so a phone clock set back cannot make them longer (the records have it too); a time that is over leaves the file), also for a message waited out "sending" or retried by the user, so a restart goes on with them. The count belongs to the channel's current run of retries: a success or a Retry clears it on every record of the channel. Refused and given-up messages stay manual. A late error of a request whose message is gone touches nothing else.
  - Another workspace changes nothing. A sign-out by the person and `channel:removed` delete. A damaged file is skipped and goes when the session ends; one the system does not open now, or of a newer app, is skipped and stays.
  - Apart from the files (UL-822): every record carries the key of its sign-in, which the Keychain keeps with the token pair, so a record left by an earlier sign-in, of the same account too, is never sent by itself. A message removed by Delete or `channel:removed` is first marked as never to send (`revoked.marks`), so a record the device could not delete stays unsent. A mark goes only once its record is deleted or proven absent. Marks that cannot be read send nothing restored: those messages show failed for the user.
  - The server ended the session (UL-875; a long absence, ended from another device, a new password): the person's own unsent messages stay where they are, and everything else of the account goes, also at the next start if the app ended in between. Nobody signed in sees them and nothing sends them.
    - Once the profile of the next sign-in has come, the author of each record is compared before anything is shown. The same person finds them as not sent, with Retry and Delete. Another person's use of the app, sign-out included, does not touch them.
    - They are deleted 30 days after the app heard of the end (`endedAt`), at the next start, sign-in or end of a session: nothing runs for that while the app is closed. The phone's clock counts: one set 30 days ahead deletes them at once. Messages of a channel the person has lost meanwhile go once the server confirms the loss (see "Lost channels"); while no list is there to ask by, the server is asked after the same 30 days, counted from the first end (`keptSince`).
    - One rule for deleting a record (`OutboxStorage.settle`): it takes evidence about that record. Its id is marked; or it names a sign-in that its person signed out of; or it says that its sign-in ended 30 days ago. A record, marks or a Keychain that cannot be read are no evidence: the record stays, and the next start, sign-in or end of a session looks again.
    - "Sign out" marks and deletes the person's messages by their ids before its request, so neither a 401 meanwhile nor the end of the app turns it into a session the server ended. For records that cannot be read then, it names the person's sign-ins (`signedOut` in `revoked.marks`), each only once the Keychain no longer holds it. No time is compared: a message of a later sign-in, or of one that went on because the app ended during the sign-out, is never covered, whatever the clock or a failed read says. If the note cannot be written, such a record may come back to the same person; a later message is never lost for it.
    - A request that is out when the session ends is not cancelled: if its answer says that the message is stored, it leaves the unsent ones. If the answer was lost, `Outbox.findStored` reads the messages from the position the message was written at (`afterSeq`) up to a day after the end of that session, 20 pages of 100 per channel with each profile answer, and a match leaves too.
    - An open edit, files still in the composer and unsent read marks end with the session: they live in memory only.
    - A build of before UL-875 deletes these messages at its next sign-in.
  - When the mark and the delete both fail (UL-823): `channel:removed` and a leave store the record as failed with no automatic retry, and the message stays noted as owed its deletion (UL-945, "Lost channels"), so a restart does not send it and the deletion is tried again; Delete tells the user, keeps the message in sight and stops its automatic retry, also on the device. If that third write fails too, the record keeps what it had and the app may send it after a restart; for a lost channel only if the notes could not be written either, and once the access is back. Nothing on the device can prevent that when no write works.
  - Retry and Delete act only on a message of the feed's own channel.
  - Going back to an older TestFlight build (UL-824): it reads the records but does not know `serverUntil` or `limit.wait`, so a message waiting for the server's time may go out at once. Nothing is lost or doubled: the server answers 429 again and stores a `clientMsgId` once. A new record version would hide the unsent messages from the older build, so there is none for that. A message with files (UL-614) is the exception, see "Sending files". If the older build then meets a 429 it rewrites `limit.wait` without the times of the channels, and one of before UL-823 takes the whole pause of a record for the server's, so its Retry may wait longer: both pass by themselves.
- **Lost channels** (UL-945). The app may miss that the reader is out of a channel: the answer to a leave is lost, the app ends during it, or `channel:removed` never comes. `LostChannels` then asks the server about the channel itself (the first page of its messages, `limit=1`), and only that answer deletes: `channel.not_found` (or a 403 with a `channel.` code) removes what `channel:removed` removes. A failed, partial or stale list deletes nothing, nor does a 403 or 404 that does not name the channel. An archived channel is listed, so it is not asked about.
  - Asked about: the noted channels; those the lists no longer have, if something of them is here; those with unsent messages that the lists do not have, so also what was lost while the app was closed; and, while no list has loaded, those with a message kept for 30 days. One of another workspace answers that it can be read, and stays.
  - The note (`LeaveNotes`, `leaves.notes` beside the records) is written before the POST of a leave. It names the sign-in, the account, the channel and the messages unsent then: after a restart those show as not sent instead of going out; one written later goes out as ever. It goes with the sign-in; another sign-in, of the same person too, drops it unread.
  - A note ends with the confirmed loss, or with a read that has the channel (this question, a leave's own, or a list) asked for after the note was made. A leave that ends without the group gone is noted anew, so older reads do not count, and while a leave is out, in any window, nothing ends its note or asks about it. Before the profile has loaded the unsent messages are not known, so a leave is not sent: "Couldn't leave", with Retry. A refused POST is no read: the note waits for the next one.
  - "Not found" counts only for the `ChannelDirectory.Membership` and the note it was asked about. After a return, a new message or another leave meanwhile nothing goes, and the app asks again. Every answer that lets the reader in counts as a return (`ChannelSightings`), also when the lists after it fail: among them the POST that opens a direct message, an upload link and an accepted workspace invitation. So do `direct-messages:changed`, `channel:changed`, `channel:updated` and `project:added`, but only here: a leave does not count them, since they may be about the leave itself. One that comes with the loss costs a pause, and then the channel goes.
  - A removal that is done is no news (UL-1084). What is written after it (the composer is open again after a workspace switch, until the lists have come) is newer than the loss, so "not found", to this question or to a leave, takes none of it: no message, reply, draft or file. The channel only closes, is asked about again after 10 minutes at the earliest, and can open again. Once a list or a read asked for after the removal has had the channel, or it was opened as a conversation, the next loss takes what is there (`ChannelDirectory.hasOnlyNewer`). `channel:removed` and a 204 always do. The next start and the next sign-in know nothing of the removal and ask anew.
  - When: after every load of the lists, on every connect, and with every answer of the profile. One question at a time. An unclear answer waits 10 s, doubled up to 10 minutes, then the app asks by itself while connected; after a 429 no channel is asked about before the server's time, however long; then the app asks by itself. A connect or the channel's disappearance from the lists ends the app's own wait. A channel that can be read is asked about again after 10 minutes at the earliest, unless a newer leave has noted it meanwhile: the older answer says nothing about that one, which is asked about as after an unclear answer.
  - Once the loss is confirmed, by an answer or by `channel:removed`, the messages of the channel, noted ones whose records cannot be read included, move to `owed` in the same file before the first is deleted. Each stays there until it is marked or deleted. No later "readable" changes that, nor does the end of the app or of the sign-in: `OutboxStorage.settle` treats them like marked ones, whoever is signed in. What is written after a return is not among them. The deletion is tried again at every start, connect and list.
  - A read that has the channel frees only what the device has stored as not sent. A noted message that could not be stored so, or whose record could not be read, stays noted for the next start.
  - Notes that cannot be read are not taken for none: every restored message shows as not sent, and Retry sends it. They are read again with the next list or connect. If that fails too, they are given up once nothing they may name could go out by itself: every record could be read, and each is stored as not sent. If the outbox could read them when it loaded the messages, but could neither delete nor mark a record they say must go, they stay. A sign-out or a session end removes them as well. A deletion owed only there is lost with them: such a message shows as not sent, and only its author sends it.
  - A note that cannot be written holds until the app ends, and is written again with the next list or connect.
  - If the server comes to a leave only after a read has said "in the group", the note is gone: `channel:removed` or the next list without the group finishes it.
- **Lost texts** (UL-1105; Android: UL-1103). What goes with a lost channel (messages and replies not sent, drafts, files in the composer, an edit whose Save had no success) is told: over the list of channels, and in the closed channel itself. The reader copies the texts or closes the notice. It names no channel.
  - `LostTexts` (AppCore) has them, in one file for each person beside the records (`OutboxFiles`, `<hash>.lost`): ids, the text and when it was lost, no name of anything. `Outbox.forget` writes that file before it deletes the first record, under the same keys. From then on a start takes a record or a draft with such a key for forgotten, so an end of the app at any point leaves each text either waiting or told, once. While the device refuses the file, the texts are told from memory, and the records and drafts stay, not to be sent, until it is written. On a full disk a record that would still go out by itself, and cannot be stored as failed, is deleted: that text is told until the app ends. What counts is the record the device last took (`resting`), not what this run knows. So nothing that is told is sent by itself, also after a return.
  - "Was not sent" only when every request with the text was clearly refused or there was none; else "may not have been sent". A late answer corrects it, also after the session's end (for that person only, and a "no" only for what was told by then and not sent again since). After a restart "was not sent" needs `<id>.unsent`, an empty file beside the record: it is deleted before a Retry goes out, which works on a full disk too. The server's copy, the same text sent there again, a copy and "Close" take it out, also from the device.
  - A leave takes what was written before its press: until its answer that is stored but hidden, as the leave's own `channel:removed` may come first. A 204 deletes it; any other end of the access tells it. A text told before is no part of it. If the app ends before the answer, it is told.
  - They go after 30 days and with the person's own sign-out. An ended session keeps them for the same person; nobody else sees them. At most 50, and 200,000 characters in all, the oldest go first; one longer text is told until the app ends.
  - Known limits: an edit that was only typed is not told. If the device refuses the removal of a closed text and the app ends, it is told again. If the device refuses the file of the lost texts, and the person is back and types in the same field before it takes it, the older draft is told only until the app ends: a field has one draft file; the same when the new text is sent. A draft alone is no reason to ask about a channel: after a restart without the access it stays on the device, and is told once the channel is known as lost. An edit told while the device refuses that file goes with the app too, as an open edit is in no file. If the server's yes comes after the session's end, and the device refuses to forget the text just then, a restart tells it once more as one that "may not have been sent". If the device lets a Retry neither write nor delete anything, and its answer is lost, a loss after a restart may still say "was not sent". The same if a told text's record could not be deleted, the next sign-in cannot read the texts and sends it again, and the app ends before it can.
- **Edit and delete** (UL-507). A long press on one's own stored message offers Edit and Delete; a moderator gets Delete on other people's. VoiceOver has the same menu as actions of the row. `MessageChanges` (AppCore) owns both.
  - A change is laid over the row and never written into `messages`, which holds only the server's copies. A refusal therefore leaves nothing to take back, and the version rule of the merge holds. The answer also goes to the pins and the Saved list, so it shows without a socket.
  - The editor sits in the composer beside the channel's draft, which it never touches. It stays open until the server has the text. Mentions open as names (`decodeMentions`); a token that would not encode back exactly stays a token.
  - A save carries the version the editor opened on. On a 409 the current copy is read and shown, and only "Save my text over it" moves the version, to the copy that was on screen at the press; if a newer one has come, that is shown first. If that copy already has the user's text, an earlier answer was lost and the edit counts as saved. While the result of a save is unknown (no network, a server error), the old text typed back is sent too.
  - A deletion made elsewhere closes the editor and says so. An archived or unlisted channel keeps the text and disables Save.
  - Delete asks first. A failure brings the row back and offers "Try again"; nothing is queued for later. On a 404 the message is read again. A live event that has the change counts as its answer when that got lost, also when the thread is closed meanwhile.
  - Who moderates comes from `canManageChannel` of the channel, or in a direct message or group from the workspace role (OWNER, ADMIN). It is read when the channel opens and after each list load while it is on screen. The server decides: a 403 hides the item and reads the right again.
- **Drafts** (UL-611). `DraftStore` (AppCore) holds what is typed and not sent, by channel and by thread; the `Outbox` of the sign-in has it, so another workspace keeps it, and two windows on one channel show one draft. Each is a small file in Application Support (`DraftFiles`), protected like the unsent messages. Open edits and attached files are not stored.
  - Memory is what shows; the file follows. While somebody types it is written at most once a second, and at once when the reader leaves the channel or the app goes to the background. A text that the device refuses to take is tried again by itself, after 2 seconds, then with a pause that doubles up to a minute, and with every other write; nothing is shown about it. If the stored drafts can be read only later, text typed meanwhile wins.
  - A sent text never comes back. Every draft has an id until it is sent or emptied; the record of the message names it, and an older text the device may still have (`StoredMessage.drafts`), then the draft is erased, and the next start erases a draft that a message names. The first change after a start begins a new draft, so a message that could be read only later never takes edited text with it. A file that cannot be deleted is written over with nothing, or its id goes into `over.marks`. While those marks cannot be read no stored draft shows. The same holds for the draft of a reply (UL-1045).
  - The end of a session follows the unsent messages: a sign-out by the person marks and erases theirs, a session the server ended keeps them 30 days for the same person (`DraftStorage.settle`), and another person neither sees nor deletes them. The file's name begins with hashes of its author and channel, so a sign-out and a lost channel also take files that cannot be read. A damaged file and one of a later version count as such: they show nothing, and stay until then or until a new text takes their place.
  - A channel lost by the server's word, `channel:removed` or a confirmed leave takes its drafts and those of its threads, and tells the person (see "Lost texts"). If `channel:removed` comes before the profile, there is no outbox yet: the directory notes the channel, and its drafts and unsent messages go as soon as the outbox is there. One that is only missing from the lists keeps them, and a draft alone is no reason to ask about it.
  - Leaving: the question also says when a stored draft of that channel could not be read. A leave confirmed without that word is not sent, and the next question has it, so a broken file delays a leave by one press at most.
  - Known limits, each after two failures of the device at once: a sent text can be in the field again if its draft can be neither deleted, written over nor marked, or if the app ended between the message and its draft and the message cannot be read at the start (it does not go out by itself, but sent again it is a second message); a draft that can be neither read nor deleted at a sign-out or a removal can be back for the same person.
- **Formatting** (UL-611). A bar on the keyboard has Bold, List, Link and Code for the text the field shows, a draft or an open edit; a hardware keyboard has ⌘B, ⌘⇧8, ⌘K and ⌘E in the Formatting menu. `applyMarkdownFormat` (AppCore) is the web's function with its tests, in UTF-16 units: a second press on Bold or on Code within a line removes the markers (not on List, Link or a code block), code gets a longer delimiter when it needs one. Without a known caret it works at the end of the text. VoiceOver hears whether markers were added or removed.
- **Lifetime.** The loaded messages live in memory per channel, for as long as the workspace stays open.
  - A channel missing from a list answer keeps its draft and its unsent messages, but nothing can be sent there until a list names it again (UL-806). The server's word that the channel is lost (UL-945), `channel:removed` and a sign-out drop the draft; the first two tell its text (UL-1105).
  - Its loaded messages stay as well. After the return they are fetched again, since edits and deletions may have been missed.
- **The live end** (UL-806). A feed on screen asks for what follows its last row when its rows do not account for what is known: more is unread than the loaded messages of other people explain, a later position is proven, or the rows have a hole.
  - Unread messages above the loaded rows look the same as lost ones, so the server is asked once. A live message raises the count and adds a row, which asks nothing; a lost one only raises the count.
  - It waits a second first, so a live message can arrive by itself. One answer settles one state until the server counts again. A request that fails or finds nothing known to be missing doubles the pause, up to a minute; messages posted just now are no find.
  - A page requested before a reconnect is never taken for the live end.
  - An answer settles nothing when the server counted again while it was on its way: the new count asks its own question.
  - When what followed the newest page could not be read, a feed whose reader is at the end goes on by itself (UL-1052): after a second, then with the same doubling pause, and at a reconnect. Until it is there, `catchUp` says so to `RealtimeStore`, which goes on showing "updating"; for one connection it asks the server only once. After a 429 to one of its pages every feed waits for the server's whole time, stuck or not, with the repeats of the socket and the looks for a pending image as well; a press of the reader goes out all the same. A reader who is up in the history is left there until they are back at the last row. A window of the history does not go on: it is a place the reader chose. One that an earlier visit left is not: a visit that was for a message and cannot reach it goes on to the end from there, and the message is still offered (UL-1119). The row below its last message asks for no page then (`newerRowAppeared`), or the reader would count as one in the history. That ends once somebody has scrolled up in those rows: back at the last one they get the next page. Known limit (UL-1133): they are still taken to the newest page when the feed's own repeats have failed too, or when a short scroll left the loading row on the screen.
  - Far behind, a load the feed makes by itself puts the newest page in the place of the rows only when nobody is up in them, on any screen, also one under a thread. Else the rows stay, short of their end: the pill counts what follows, and the feed goes on when the reader comes to the last row. With one window at the end and one up, it goes there page by page. Readers up on two sides of a gap: one in sight keeps the row before one that is covered.
- **A closed channel** (UL-1053). After a 403 or 404 about the channel, whoever asked, its screen shows no messages, reactions, tasks, names, title, presence or thread, and no composer, only "This channel is not available to you." (`MessageFeed.isClosed`, `ChannelDirectory.isClosed`). It shows again once a read asked for after the last refusal succeeds, whichever read was refused, also when what it was for has gone by then.
  - Every request about one channel tells its feed of such a refusal, and when it was asked for (`MessageFeed.noteRefused`, from outside `ChannelDirectory.noteRefused`): pages, read marks, the pins and the saved marks with their presses, the members, the right to moderate, messages, edits and deletions, reactions, threads, files, "About channel", a leave that did not end, forwards, invitations, the image viewer (UL-1076). New ones must too, also when their sheet, thread or feed has gone by the time of the answer: only the sign-in counts. What comes from outside the feed while a leave is out waits for its end, with leaves in two windows for the last one: if that fails it tells, unless the server said since that the reader is in the channel; one that succeeds drops it (`ChannelDirectory.holdRefusals`). Until then "About channel" of any window says that it could not load, not that the channel is closed. The feed's own requests close it at once also then. Then the feed's own read decides. A feed that is over by then (`channel:removed`, another workspace) passes it to the channel's feed of the same sign-in. Without a feed the channel's name is hidden and it is no target of a forward, and the lists are read once more, after their growing pause; the next one that names it ends that. A feed made before then starts closed until its first page.
  - A limit of tries is for asking only, never for telling. A server that refuses one part for good while the pages succeed closes the channel for one read with each try, three times at most (`RefusedTries`: the pins, the saved marks, the members, the right to moderate, a thread; a file counts for itself). After that the part is not asked for, not by a reconnect, a resume or the repeats of a catch-up either. New tries come with a visit, "Try again", an event about the part or the channel (`channel:changed`), and a page that was refused and let in later. An event about a reply, or a press on a pin or a saved mark, gives one new try, so a busy thread does not close the channel three times with each reply. A read that was still waited for when the tries ran out is given up with them. The pages go on being read at each connect, so a real loss is still noticed.
  - A refusal counts from when it is heard, whatever the order of asking (UL-1076): a page asked for later may have been answered before the access was lost. So all that landed before it goes, and an answer to a request made before it opens nothing, but leads to one more read. A late refusal from before a return therefore hides the channel for that one read; the rows, the reader's place and the open thread come back with it.
  - The rows, unsent messages, drafts and the reader's place, also under a thread, stay in memory and come back with the channel. The replies of a thread are read again from its first page. Only the confirmed loss, `channel:removed` or a leave deletes what is kept; the screen then has a new feed, closed until a list names the channel.
  - What stands over the rows goes with them and does not open again by itself: the pins, the reaction picker, the question before a deletion, a file in Quick Look or the share sheet, the image viewer. Each hangs on a `ChannelBound`. A download keeps the one it began with (`with`), so a file that comes after the refusal is not opened, also when the channel is back by then. New ones should do the same. The alert of a failed jump is bound too: after the return the banner offers the place. The alert of a failed download goes as well, in a thread too. The alerts of a pin, a reaction, an edit or a deletion wait until the channel is open; that of a saved mark whose press came before the refusal does not come.
  - "About channel" stays open without its people, "Forward message" without the message, "Task from message" without the message's words; what the reader has typed there stays.
  - The camera and the file pickers show nothing of the channel and stay open. The composer under them is only out of sight, so what is picked is kept with the draft, and a file refused meanwhile, or refused late by a request from before the return, is uploaded once the channel is back. After a removal they go with the composer.
  - Its name follows the lists (`ChannelDirectory.hidesName`): until one asked for after the refusal names the channel, the row in the sidebar says "Unavailable channel", and the channel is left out of "Go to channel", the saved messages, the search results and the filter. A list that was on its way when the refusal came does not count, and one more is read. Such a list brings all of that back, wherever the reader is; the feed still waits for a read of its own. The same holds while the channel has no feed: a message or a reply sent before a workspace switch or a restart, or a search for one, tells the directory of its refusal (`Outbox.onRefused`), and a feed made before the name is back starts closed. Every further refusal hides it again, also one of a request that is older than the list; then the lists are read once more. When everything loaded in "Saved" is hidden, it says so and goes on offering older ones. When no screen shows the feed, it asks once for each such list, after the server's pause if there is one. A copy of a message forwarded elsewhere, a task made from one, and notifications already shown are not the channel's.
  - A 429, a 5xx, no connection and an ended session close nothing. Neither do `message.not_found`, a 403 with a `message.` or `pin.` code, one about the account (`auth.`, `platform.`, `impersonation.`) (`MessageFeed.closesChannel`). Uploads, invitations and a leave have codes of their own for the right to that action, so there only `channel.not_found` counts.
  - The first refusal is checked by a read at once, so a passing one costs one request. After a second refused page or read mark within a minute, and after each failed check, the pause doubles up to a minute. A refused part does not make it longer. The first read that opens the channel ends the pause, whichever it is; only the next refused page still finds it grown. A channel that was never loaded waits for "Try again", a list that names it, a reconnect or the next visit. "Try again" on the closed screen or in its thread moves the reader nowhere.
- **A refused workspace** (UL-1099). A 403 or 404 for the workspace itself, to whatever request, closes all of it at once, direct messages too (`ChannelDirectory.workspaceRefused`, the one entry; "Projects" and "My work" hear the same word, UL-1092). The channel list, an open channel, its thread, "Go to channel", the search, "Saved" and "New message" say "Workspace not found", and the badge is empty.
  - `WorkspaceAccess` keeps one answer for each workspace of the sign-in, also through a switch to another one and back; the tasks go by the same one (`UnsavedTasks.workspace`). For the tasks any answer asked for after the last refusal was heard opens it. The chats show what the lists said, so only the lists do that here, all of them. Lists asked for earlier are kept, show nothing and are read once more. Every refusal closes the chats, also one to a question older than the lists on screen, as for one channel (UL-1076): one read of the lists decides then. The tasks keep their own rule for such a one (UL-1092). A page of one channel that is let in later opens the messages of that channel, still without its name.
  - `projects`, `conversations` and `filterChannels` are empty meanwhile: whoever shows something goes by them, never by `listedProjects` and the like, which are what the next lists are compared with.
  - Refused lists are asked for again by themselves, at growing pauses up to a minute. When something else is refused while the lists are let in, the two take turns at the usual growing pauses, once a minute in the end, unless the reader, a reconnect or a change of the projects asks.
  - An answer asked for before the last refusal was heard changes nothing: no names, no failure, no selection (`ChannelDirectory.maySpeak`, for a store without a directory `RefusalWatch`). Whoever drops one asks once more after the return. The search and "Saved" ask for nothing while the workspace is refused.
  - What was found, the saved messages and the people go and are read again after the return; the query, the filters and the ticks stay.
  - Nothing unsent is deleted. A message or a reply waits "sending" (`Outbox.isHeld`), also when it was waiting for a new token (`Departure`), and leaves when the workspace is open. That goes by the workspace of the channel, whichever is on screen; it is kept with the record (`StoredMessage.workspace`), so it is known after a restart. One that the server has already refused stays with "Retry". What was held leaves also in a channel that no list names.
  - "Not found" for a channel of a refused workspace is no proof that the channel is lost: `LostChannels` asks the workspace itself before and after the channel, and deletes only if both answers let the reader in. Known to be refused, neither is asked about. A question that hears of the refusal itself still ends with its one request for the channel, and decides nothing. A record from before UL-1099 has no workspace. The first lists that name its channel, or a newer record beside it, tell, and that is written down. Until then it is deleted for no "not found" while any workspace is refused, and while the one on screen is, it waits as well and the channel is asked about; if it can be read, it is of another workspace and its messages leave.
  - Only an answer with a `code` is a refusal: our api always sends one (UL-452). `APIError` reads a 403 or 404 without it, which is from a proxy or a deploy, as a 502, for every request alike: nothing closes, a read mark is sent again, and a forward keeps its key.
- **Jumps** (UL-763, UL-891, UL-892) to a pin, a saved or found message or the first unread one put a window of the history in the place of the rows.
  - A row shown before and after keeps its newer version, so an edit or a deletion that came while the page was on its way stays. Changes of rows not shown are kept for their page, 500 at most; when more come, the rows of a page on its way are read again once it is in.
  - Only the reader's newer action takes a jump over: another jump, "Back to latest", a message written after it (once the answer to the send or its live event says that it is stored), leaving the channel. The old target and its failure go with it. The feed's own loads (a reconnect, a missed message, a message stored late) wait for it. The window then makes up for them, or, if the jump fails, the look past the end does. A failed jump says so and offers "Try again"; a jump without an answer fails after 15 seconds. A target posted meanwhile that cannot be fetched is a failure too.
  - A reconnect repeats the jump that was to open the channel when it left the feed without a page, or with a page that lacks its target. The banner shows "updating" and the repeats go on, with the pauses of the catch-up (doubling to about 30 seconds), until one succeeds. With a page shown they stop once the reader has scrolled up from its newest row, paged on, gone elsewhere or left the channel; "Try again" stays. Rows kept from an earlier visit are caught up instead, and the target is left to "Try again".
  - The feed keeps the target (`MessageFeed.destination`) until it is reached, given up with "OK", or taken over. A failed jump also counts as reached once the reader pages to its message or sees it on screen. A scroll the reader chose, to the first unread message or back to the newest one, takes it over too. A rotation or another change of the layout is a new visit (`endVisit(leaving: false)`): a jump under way starts again in it, and one that has failed is offered in the banner over the newest page.
  - A jump past the channel's end opens the end.
- **Reading** (UL-769). A message is read after a second on screen in the active app, and the mark moves only along an unbroken stretch from the first unread one (`ChannelReadTracker`).
  - A jump moves neither the mark nor the counter. What was seen past a gap counts once the stretch reaches it.
  - After a failed mark nothing is sent for 2 seconds, doubled by each failure up to 30, then the furthest position read goes out; the return to the app or a reconnect sends it at once (UL-838).
  - While skipped messages lie above the screen, a bar shows how many, with "Go to first unread" and "Mark all read" (`MessageFeed.unreadBar`). Messages read here whose mark is not confirmed yet are left out of the number.
  - One press of "Mark all read" covers only what existed at the press, in at most two marks (UL-927). The first goes to the newest position known then. If something is still unread, the rows after the pointer are read, up to 1,000 of them, to find the last message that the server had counted by the press: own messages without events can push it further. The second mark goes there. Another press takes over from an older one.
  - What a press leaves keeps the bar until it is read or the reader leaves the channel. When only the press's own request told of a message, the bar stands without a number until the next list has counted it.
  - After a 403 or 404 to a mark or to such a request the bar is gone until the server answers a later request, and the lists are read again.
  - A sheet over the feed pauses reading: every sheet that can open over a channel carries `.coversFeed(navigation)`. A pushed thread does not: ⌘N must work over it, and the feed knows of it by itself.
  - `unreadCount` is the server's count without the reader's own messages, never a distance in `seq`. `UnreadLedger` adds live messages to it, each at most once. When it cannot tell whether the server already counted one, the count stays high and one list reload settles it.
  - The ledger keeps at most 500 live records of a channel, since nobody may ever open it. Over that the older ones go, the count is in doubt, and the next list settles it.
  - Two windows on one channel (UL-942): opening it in the second one does not move the first, which stays where its reader is and counts new messages. The channel is left once no window shows it; the screen a rotation replaced does not hold it.
- **Attachments** (UL-616). Raster images (`png`, `jpeg`, `gif`, `webp`; SVG never inline) show in a box reserved from the size the server sends, so the bytes arriving do not move the feed. `file:ready` settles a pending image in place, with the size in the event remembered by file id because it can arrive before its message.
  - Links come from one batched `POST /files/sign` for the rows on screen (100 ids a request), live in memory only and are signed again two minutes before they expire; `unavailable` is retried as on the web. The generated client's URLSession has no cache, cookies or credential store, so those answers are never persisted or reused.
  - A presigned storage URL is fetched through a separate ephemeral URLSession without the app's `Authorization` header, cache, cookies or credentials. Images are downsampled through ImageIO and kept only in memory; downloads go under the attachment cache with a sanitised file name and a checked byte count. Sign-out, a session end and another sign-in retire the store and wipe that cache, and a new store wipes anything a crash left before use. A wipe that fails is logged and tried again on the next sign-in, sign-out or signed-out start.
  - Decoded images stay in memory up to a limit each for the feed and the viewer; the least recently shown go first. An image on screen (`imageAppeared` until `imageDisappeared`; in the viewer the current page and its neighbours) never goes, even over the limit or on a memory warning: nothing would ask for it again. One evicted off screen loads again when it comes back. The store counts them by window, and a window whose scene ends releases all of its own.
  - The open viewer belongs to the sign-in, so a rotation keeps it, and carries its channel: with two windows only those showing that channel show it. Two windows on one channel open and close it together, and an image opened in another channel replaces it. It closes when the last window leaves its channel, when its message is deleted live, or when a check after each reconnect finds it deleted or its channel closed to the reader (a message missing from the answer does not count); its images go once the cover is off screen.
  - A ready image opens full screen with paging, pinch and double-tap zoom and VoiceOver zoom actions. "Download original" asks for `as=attachment`; other files download from their card and open in Quick Look when it can preview them, otherwise in the share sheet.
- **Sending files** (UL-614). The composer attaches up to 10 files: photos and videos (`PhotosPicker`, which needs no permission), a photo from the camera (`NSCameraUsageDescription`, in Russian in `App/InfoPlist.xcstrings`) and files (`fileImporter`). `AttachmentUploads` (AppCore) owns the list of one channel.
  - Each file is copied to `tmp/uploads` under a random name and measured there; the copy stops right after 25 MB. The type goes by the extension. The library is asked for compatible formats; a HEIC that still comes is drawn as JPEG (above 50 megapixels at a reduced size), and a MOV is put into an MP4 without encoding it again. What the server would refuse fails before any request, without Retry.
  - Then the web's way: `upload-url`, a PUT to the storage, `complete`. The PUT goes through an ephemeral URLSession of its own, with the signed `Content-Type` and nothing of the session; redirects are not followed. Once the storage has the bytes, Retry asks only `complete` again; a new upload starts when the server has no use for that file. A link that ran out (403) is replaced once by itself. After a 429 Retry waits as long as the server says. Three files upload at once, so that no link runs out waiting.
  - There is no background URLSession: the link lives 300 seconds, and `complete` could not be asked while the app is suspended. An upload cut off in the background fails with Retry.
  - The list lives in memory only: it outlives another channel and a layout switch, and uploads go on meanwhile. It ends with `channel:removed`, another workspace, the sign-in and the app; the copies go with it, and every start deletes what an ended run left.
  - Send waits while a file is uploading or has failed, and the line above the files names the failed ones. A message may have files only. The files leave the composer once the message is in the outbox.
  - A stored message with files has record version 2, so an app of before UL-614 leaves it alone instead of sending the text without them. It is sent once the newer app is back; a sign-out in the older one deletes it. The older app cannot keep such a message in order with later ones or drop it with a removed channel, so after the first release never roll back to a build before this one.
  - An unsent row only names its files: the server signs a link only for a file in a message. On `message.attachment_invalid` (a file is deleted when no message has taken it for a week) the row says so and can only be deleted.
- **Markdown.** `MessageMarkdown` renders a message with the web's chat rules (`apps/web/src/shared/ui/markdown`):
  - GitHub-flavoured Markdown.
  - A newline is a line break.
  - Links are kept only for `http`, `https` and `mailto`.
  - Images are shown as links and never loaded.

## Threads

`ThreadStore` (AppCore) owns one open thread: the root and its replies, oldest first (UL-599). `ThreadView` draws it, pushed over the feed on iPhone and in a column beside it on iPad. A message without replies opens its thread with "Reply in thread" in its menu.

- **The line under a message** shows up to three repliers, the number of replies and the time of the last one. `FeedMessage.thread` holds it. A history page, a thread read and `thread:reply:new` bring it; an edit event or the answer to a write does not have it, and keeps the one held. The greater `replyCount` wins, whatever the version of the message. A deleted message keeps its line and its thread.
  - It stands outside what `FeedRow` measures, so seeing it never counts the message above it as read. A reader at the very end of the feed stays there when a line comes under a row (`FeedRowLines`).
  - Pins and the Saved list have their own copies of messages and show no line.
- **A reply is no channel message.** It has no `seq`, so it is not in the rows, the unread count or the read mark.
- **Lifetime.** `AppNavigation.thread` says what the window shows, `ChannelDirectory.showThread` starts and ends the store in the channel's feed. Windows on the same thread share one. It ends when no window shows it, with `channel:removed`, another workspace or a sign-out, and late answers change nothing then. Nothing is kept on the device. What the reader writes there has its own owner, see "Writing".
- **Reading.** Pages of 50 behind "Load more replies". One request is out at a time, and `nextRead` alone picks it, so a burst of events or reconnects costs the read under way and one after it.
  - A live reply is added only when the end is loaded and it is the next number (`threadSeq` has no holes). One further on is read from the first missing number.
  - After a reconnect the replies here are read again in pages of 100, then what followed them: at most 5 pages if the reader had the whole thread, the rest waits for "Load more replies". A failure, also of one of those pages, repeats after a second, doubled up to a minute. A page the reader asked for waits for the reader.
  - One rule for every copy (`FeedMessage.replacing`): the higher version wins, a deletion is final. Changes of replies not shown that come during a read are kept for its page, 200 at most; when more come, the page is not used and is read again.
- **Refusals.** A 403 or 404 empties the thread until a read of it succeeds. `message.not_found` is about the message only; any other one closes the channel (above), also when it is older than a reconnect or than a successful read. An old answer about the message only hides the thread and is asked for again. Unsent messages stay. A thread whose tries are used up stays "not available" in the open channel with a "Try again" of its own (`ThreadStore.gaveUp`), until that is pressed, it is opened again, an event about one of its replies (new, edited, deleted; one try each) or another reason for new tries.
- **Writing** (UL-988). `ThreadComposer` has the draft, the unsent replies and the edits of one thread. The `Outbox` of the sign-in keeps it, so closing the thread, another channel, a reload, a refusal or another workspace loses nothing; the channel's next feed takes it over, also in the middle of a send. It ends with the sign-in and the channel's removal. The draft (`DraftStore`) and the unsent replies are on the device; edits and deletions without a clear answer are in memory only.
  - A reply shows at once under its `clientMsgId` and keeps it for every try, so the server stores it once. Its row goes when the server's copy is known, whichever comes first: the answer, the live event or a read. Replies go out one after another. After a refusal the next one goes on; after any other failure those behind it fail too, or they would overtake it. Only the user retries, and a Retry or a new reply takes along every reply that a failure of the sending stopped, in their order, so none is overtaken, as in the channel; a refused one goes only by itself. After a 409 only Delete is left. An archived channel takes neither a Retry nor a deletion, also from a question opened before (`ChannelDirectory.retry`, `delete`), and replies still waiting for their turn when the archive is known are not sent; a failed row can still be dropped.
  - **Unsent replies on the device** (UL-1045) are records of the `Outbox` like the channel's messages (`StoredMessage`, with `rootId`), written before the draft goes and before the request, so the text is always in one of the two. Every rule about erasing holds for them: sign-out, removal, a confirmed leave, a deletion, another person, the 30 days after an ended session. They are never among `Outbox.entries`, whose messages go into the channel; a `ThreadComposer` holds them from the start of the app, also of a thread nobody opens. When the device cannot take one, it asks "Send anyway" as in the channel; when it cannot delete one, the row stays and goes only by its own Retry, also after a restart (`refused` in its record, written once more with every load of the lists if the device refused that too).
  - After a restart a reply stored as "sending" goes out by itself once, under its own key. It waits until a list asked for in this run names the channel, not as archived (a conversation just opened is added to the lists by the app and waits for the next read of them), and until the channel is not closed by a refusal; replies of another workspace wait until that one is opened (`Outbox.noteLists`, `ThreadComposer.noteListed`). A press of Send or Retry does not wait. A failed one, one of an ended sign-in and one that a note of a leave names wait for Retry. One that the server had stored after all can say "not sent" until its page is read; a Retry makes no second copy.
  - The send limit is the user's: a 429 to a reply holds the channel's messages and the other threads too, and theirs holds the replies. Up to 10 seconds are waited out with the reply "sending", which is then sent once more; anything longer, or a second 429 in a row, shows it as failed. A 429 that names no time counts as 10 seconds.
  - The record of a reply has version 3, so an app of before UL-1045 leaves it alone instead of sending the text into the channel. A sign-out there makes the newer app delete it. The feed and the lists do not show that a closed thread has unsent replies (UL-1065).
  - The reader's own reply past the loaded pages stands under "Load more replies" (`ThreadStore.ahead`) while the thread is read up to it. The counter has it at once (`MessageFeed.showOwn`).
  - Edits and deletions are the channel's `MessageChanges` with another `ChangeTarget`; the field is the channel's `Composer` without files, on `ComposerDraft`.
  - A write refused with the channel closes the channel as a refused read does. Any other refusal, such as `message.not_found` for a new reply, empties the thread and asks for a read, which decides. Not after a 403 with a `message.` code (no right to write, reading goes on), nor after `message.not_found` for an edit or a deletion, which is about the reply.
  - Unsent replies, drafts and edits count when the reader leaves a group and when the app asks whether a channel is lost (`Outbox.threadWork`, `Outbox.noteWriting`), also while another workspace is open, and go with a lost channel. The question before a leave covers the drafts, files, edits and unsent messages it was opened with; a new one asks again, more text in a covered one does not (`ChannelLeave.Unsent`). In another workspace replies already sent still go out, unless a list no longer names the channel; one that fails there waits as failed.
- **Reading pauses** under a pushed thread, not beside the column. The way back leaves the feed as it was (`returnToVisit`) and makes up for what the lists brought meanwhile. Another tab, another channel or the list leaves the channel, with or without a thread over it (`AppNavigation.keepsOpen`, `leftUnderThread`): an owed read mark gets its extra try, and coming back begins a new visit.
- **Following** (`ThreadFollow`). At the end the thread follows new replies; elsewhere a button counts them, without the reader's own among the loaded ones (whose a reply not loaded yet is, is not known). A page the reader asked for never moves them.

## Reactions

`ChannelReactions` (AppCore) holds the reactions of one channel's messages (UL-601); `ReactionChips` draws them under a message, outside what `FeedRow` measures. The menu of a message has "Add reaction" with the web's 16 emoji (`Reaction.offered`); any other emoji that the server sends is shown and can be tapped too.

- **Kept apart from the messages.** Only a history read brings reactions, and a message without the field has none. Events about a message and answers to a write do not have it, so what is held stays. A reaction does not change the message's `version`.
- **A tap** shows at once and lies over the confirmed chips until its answer, so a refused one leaves nothing to take back. The taps of a channel go out one at a time, in order. They go on when the reader leaves the channel, and what is not sent yet is dropped with the feed.
- **`reaction:changed`** has every count but not whose they are: the reader's own marks stay, except for the emoji that the event says the reader changed. The chip whose request is out keeps its state.
- **Order.** An answer to a request sent before a change was heard takes that change over its own counts, on every way in that brings a page (the web's rule of UL-903). When a change comes while a tap is out, or the tap's answer is lost, the order is not known: the message is read again after its last tap, as the rows after a reconnect are.
- **Own marks.** A tap goes by the mark on the chip, so a message shows chips only when its marks are known: from a read, an answer to a tap, or because it came live. An event alone shows none for a message that waits for a read, as after a refusal or when more than 500 messages changed while a page was on its way.
- **Nobody can react** in an archived channel or in a direct message whose other person has left: the chips stay but are no buttons, and `message.react_forbidden` drops the taps that wait. A deleted message shows none.
- **Refusals.** Any other 403, or a 404 of the channel, to a tap or a page hides the reactions of the whole channel until a later read succeeds.
- **Replies in a thread take none**: the server answers 404. The thread, pins, Saved and search show none.

## Pinned messages

`ChannelPins` (AppCore) holds the pins of one channel (UL-248, UL-1050): the panel's list, its count and the marks of the rows. Each `MessageFeed` has one.

- **The order of asking decides** between reads, events and presses. An event changes a loaded list at once and is laid over the answer of a read that was out when it came; then the list is read again. One read counts at a time and at most one waits behind it, so a burst of events is no burst of requests. A read replaced before it left is not sent.
- **Refusals.** A 403 or 404 of the pins, of a press (unless it is about the message or the right to pin) or of the channel hides all pins at once, until a read asked for after it was heard succeeds. That holds for a replaced read and an older press too. It closes the channel as any refusal does. No list is asked for while the channel is closed, whatever wants one: a visit, a connect, an event or the panel. Once it is let in, the pins are asked for again, until their tries are used up (see "A closed channel"). A refusal of the account hides the pins only, and the feed reads its rows again.
- **429.** No list is asked for before the server's whole time, in any channel of the sign-in; one read follows the pause, once the feed is on screen, also when the limited read had been replaced. The pages of the feed have a pause of their own, and neither holds the other. A press still goes out at once and is never repeated by itself. Other failures are not repeated by themselves either.
- **The newest known copy** of a message is shown, whichever way it came: the feed, an event, a thread or an answer. A deleted message never comes back.
- **A lost answer** to a press is settled by a list asked for after it: as wished, nothing is said; not so, "Couldn't pin the message."; no such list, the reader is told to check. An event does not settle it, since it can be somebody else's. If the message was pressed again before that list was asked for, a list that does not show the first wish leaves it unclear. Once a later press on the message has succeeded, the older one is no news. A press joins one that is still out only if that is the newest on the message, asks for the same and nothing was heard since; otherwise it is a request of its own.
- **Notices** belong to the window of the press and are told once, when its feed or panel is visible.
- **Bounds.** At most 1000 copies, 500 deletions and 500 events are kept. When some are forgotten while a list is out, its answer may be older than what was known: it is not shown, and the list is asked for again.
- **The end.** A removal, a sign-out or another workspace empties the pins at once. The screen of a removed channel does not close itself: it gets a new feed, which fails to load.

## Saved messages

- "Add to saved" and "Remove from saved" are personal: no socket event tells of them. `ChannelSavedMessages` reads the ids of a channel at a visit, after a reconnect and after every press; `SavedMessagesList` is the "Saved" screen. `ChannelDirectory` keeps one store per channel and one list, for all windows.
- **The order of asking decides** (UL-1057, `SavedOrder`), never the order of the answers.
  - What is not known is a state of its own (`mark(of:)` is nil). The row then has no bookmark, VoiceOver says nothing of it, and the menu offers both "Add to saved" and "Remove from saved".
  - After a 403 or 404 of the channel, to the ids, a press or anything of its feed, its marks and its rows in "Saved" are hidden. That counts from when the refusal is heard: what was asked for later but landed before it goes too, since the server may have answered that before the access was lost. Only a read asked for from then on brings them back. If something asked for later had landed, one more read is asked for at once. A refusal of the marks closes the feed too, whose own read decides. A `message.not_found` hides nothing.
  - A saved message missing from the whole "Saved" list was removed on another device, or its channel is closed. The ids of the channel are read to tell which.
- **Presses.** The wish shows at once. One request is out for a message; the last wish goes after it, and a press that a later one has overtaken ends without a word. If the answer is lost, the state is unknown until a read asked for after the loss tells. If that read fails, the reader is told to check. When ids asked for after a press say otherwise and come before its answer, the state is unknown too, and the ids are read once more. A request that never left the device fails at once.
- **After a 429** no ids and no list are asked for by themselves for the server's whole time, in any channel; then each is read once. The next page of a list that is being read by itself waits too. A press, opening "Saved", "Try again" and "Show older" go out at once.

## Message search

`MessageSearch` (AppCore) owns the Search tab for one workspace; `ChannelDirectory` keeps it across
tab and layout switches and retires it with the workspace or the session.

- A request goes out only when the field is submitted, as on the web. The query is trimmed and capped
  at the server's 200 UTF-16 code units.
- Filters (project, channel, author, from/to dates) are a draft in the sheet until Done. Archived
  channels stay out of the sidebar but are offered in the channel filter and remain searchable.
  An open one shows its name with "Archived" under it, and its composer is closed with the draft
  kept (UL-774); both follow the channel lists.
- Results page through the server's opaque cursor, deduplicating hits already shown. Fragments are
  concatenated as plain text for highlighting, never parsed as Markdown or HTML.
- Choosing a hit uses the same `AppNavigation.open(channel:message:seq:)` jump as saved messages.

## Universal Links

The sign-in letter links to `https://<host>/login/link#<token>` (UL-501). The token travels in the
fragment, so it never reaches a server log. The Staging and Release configurations sign the app
with `App/App.entitlements`, which sets `applinks:$(APP_LINK_HOST)`: `staging.<APP_DOMAIN>` for
Staging and `app.<APP_DOMAIN>` for Release. Debug has no entitlement, because the local api serves
no association file.

- The host serves `/.well-known/apple-app-site-association` (UL-494). That file lists
  `<TEAM_ID>.<bundle id>`, so the store app needs the lead's Apple Team ID on the server. Staging
  also needs `MOBILE_LINKS_DEV_APPS=true` so the file lists `.staging` and `.dev`.
- Signing for a device needs a provisioning profile with the Associated Domains capability.
- The app takes only `https`, the configured host, the default port, the exact path
  `/login/link` and a 43-character token (`EmailLink.token`). It ignores anything else. It also
  ignores the link while someone is signed in, so a letter never replaces the current session.
- To try it on the Simulator: `xcrun simctl openurl booted "https://staging.<domain>/login/link#<token>"`.
  Apple's CDN caches the association file, so a fresh change can take a while to reach devices.
  Developer mode (`applinks:<host>?mode=developer`) skips the CDN, but it is not set here.

### Password reset

The reset letter links to `https://<host>/reset-password#<token>` (UL-812). It opens the app once the
host lists the path (`APP_LINK_PATHS` in planktonic). Versions without this screen hand the link to the
browser (`MobileApp`, the last branch of `onOpenURL`), and so does one that must be updated first,
also when that turns out only after the link was opened: `RootView` hands it over from the update screen.

- `SessionStore.open` makes one `PasswordReset` per link; `RootView` shows its screen in place of the
  others. A malformed token shows the same "doesn't work" screen as a refused one (410). A newer link
  replaces the open one; the same link tapped again keeps what was typed.
- The token is only in that object, in memory: never in a log or `SceneStorage`. It leaves the app in the
  request that spends it, or in the link handed to the browser. It is forgotten once spent, refused,
  dismissed or handed over. The passwords live in the form view.
- The link works signed in too, and the token does not say whose it is. After a success the app asks
  `GET /api/auth/me`. If the session has ended, the rejected refresh signs the app out as any forced
  sign-out does; the unsent messages wait for the same person (UL-875). If it still stands, it is
  another account's and stays.
- Nobody is signed in by a reset: the next sign-in asks for the new password and for the second factor.
  Not for an account whose address was never confirmed: the server removes its 2FA and passkeys with the
  reset, since someone else may have set them up.
- A sign-in that waits for its 2FA code continues when the reset is cancelled; a finished reset ends it,
  also when the first factor was still being checked.
- A confirmation link pasted in the profile outlives the reset screen, in memory only
  (`SessionStore.confirmationLink`).

### Recovery without the second factor

"No access to the app or recovery codes?" on the code step asks for the recovery letter (UL-722).
Unless its link cancels the request, the server switches two-factor authentication off at the time it
names and ends every session of the account.

- `SessionStore` makes one `TwoFactorRecovery` per 2FA ticket, and the two go together: a late answer
  about an older sign-in cannot touch a newer one. The ticket stays in memory only.
- The request does not spend the ticket, so the code entry still works afterwards. A 401 means that the
  ticket is over: the sign-in starts again. The route is public (`AuthMiddleware.publicOperations`), so
  that 401 never refreshes or ends a session.
- After a 429 nothing is sent until the server's time is over, however long. Up to a minute counts down; a longer wait
  (the daily limit lasts hours) only says "Try again later".
- The request ends after 20 seconds in all. Without a clear answer (a time-out, a lost connection, a 5xx
  other than 503) the text says that the letter may be on its way, since the server sends it first. That
  warning, and the one of a 503, stays for the ticket until a letter is known to be sent.
- The way back to the code works while a request is out. Its late answer never disturbs the code entry; a
  letter that went out, or may have, shows when the recovery is opened again.
- The cancel link opens in the browser: the api does not list its path for the app.

### Two-factor authentication in the profile

Profile › Security (UL-716) shows whether two-factor authentication is on, turns it on and off and makes new
recovery codes. "Confirm it's you" (UL-589) is a part of its own, `Reauthentication`.

- `SessionStore` makes one `TwoFactorSettings` per sign-in and retires it when "Sign out" is pressed, when the
  server ends the session and for another account: everything in it goes, and a late answer changes nothing.
- `Reauthentication.confirmed { … }` runs an action; on 403 `auth.reauth_required` it asks for the password (or for
  a mailed code, on an account without one) and repeats the action **once**, only under the same sign-in and while
  the person is still there (`wanted`). A second refusal is a failure. An owner makes one with the client of its
  sign-in, shows it with `.reauthenticationSheet(…)`, and calls `cancel` and `retire`. The server's waits and a
  letter that is still good (10 minutes) outlive the sheet.
- Every change is sent once. After a lost answer to the first code or to "Disable" the status is read; without one the
  app says that it is not clear. After a lost answer to "New recovery codes" no read can tell, so the screen says
  that the old ones may be dead, and only the person asks again.
- The key, the QR code and the recovery codes are in memory only. They go with the sheet and the sign-in. Codes that
  were not saved stay until they are closed if the screen goes by itself (another layout or section). Every sheet is
  covered while the app is not in front, and the secrets also while the screen is recorded or mirrored; a screenshot
  cannot be stopped. Only "Copy" writes to the pasteboard, for two minutes and for this device.
- Several windows of an iPad show the same setup; it goes with the last of them (`TwoFactorVisit`).

## Theme and language

The theme follows the system unless the user picks Light or Dark in Settings. The brand colour is the
`AccentColor` asset, with a lighter shade in dark mode; the mark (`BrandMark`) has a light and a dark
variant, like the web's.

Strings live in `App/Localizable.xcstrings`: English is the source, Russian the translation. Add a
string in code as English (`Text("Settings")`), then its Russian in the catalog; Xcode adds new keys
to the catalog when it builds. The language is the device's; iOS lets the user pick another one for
this app in the Settings app, which Settings → Change language opens. To try Russian on the simulator:
`xcrun simctl launch booted app.<slug>.dev -AppleLanguages "(ru)"`. The Cyrillic guard
(`pnpm check:cyrillic`) allows Russian in `*.xcstrings` only.

## Where the project is generated

Outside CI the `.xcodeproj` is generated outside the checkout, in
`~/Library/Developer/mobile-xcode/<key>/ios/App.xcodeproj`, with derived data in
`~/Library/Developer/Xcode/DerivedData/mobile-<key>` (`<key>` is a hash of the checkout path, so
worktrees do not collide). The reason: `xcodebuild` can hang for good on a project inside iCloud
Drive while it syncs. The generated directory mirrors this one through symlinks, so editing a file
in Xcode edits the file in the repository. Open that project in Xcode, or run `xed` on it. Never
commit a generated project: `*.xcodeproj` is git-ignored here.

In CI (`CI` set) the project is generated in place.

## Product name

The app never spells the product name. The display name and the bundle id (`app.<slug>`, Debug
`app.<slug>.dev`) come from `packages/config/product.ts`, the single source the `name-guard` check
enforces.

## API client

`Packages/APIClient` is a local Swift package with the client generated by
[swift-openapi-generator](https://github.com/apple/swift-openapi-generator) from the API's OpenAPI
document: `openapi/openapi.json`, a pinned copy of planktonic's document (root README, "API
document"). `Sources/APIClient/Generated` is
generated code: never edit it by hand.

```sh
npm run gen:mobile                      # regenerate the Swift and Kotlin clients from openapi/openapi.json
npm run check:mobile -- --platform ios  # regenerate and fail if the committed client changed
make -C ios test                        # AppCore tests, then the client tests (decode packages/contracts/fixtures)
```

`scripts/gen-mobile.mjs` normalizes the document first (the rules are in that file). After
generating it gives every `oneOf` the case `unknown`, which keeps a JSON object no known variant
reads: a variant the API adds later must not fail the whole response in an installed app (UL-798).
The known variants are tried first, as before. A variant told apart by a boolean (a task's `thread`)
refuses the other value, so `readable: true` without the ids is `unknown`, never "no access" (UL-826).

**Null in a request** (UL-879). Swift's encoder leaves out an Optional that is nil, and for the API null and
absent differ: null clears a task's assignee, an absent field leaves it. So the script gives every field
of a request body that may be null the type `Nullable` (`Sources/APIClient/Nullable.swift`, written by
hand), by one rule for all operations. An optional one is `Nullable<T>? = nil`: leave it out to change
nothing, pass `.null` to clear it (never `.none`, which is "absent"), `.value(x)` to set it. A required
one is `Nullable<T>` without a default and is always sent, so forgetting it does not compile.
`Nullable(optional)` makes either from an Optional. Answers keep plain Optionals.

The generator
version is pinned in `tools/Package.swift`; its first build takes a few minutes. The sync-api workflow
regenerates it whenever the API changes; the `ios` CI job runs the check and fails on a stale client.

## CI

The `ios` workflow (`.github/workflows/ios.yml`) runs the client check, `make -C ios test`, and the
Debug and Release builds on a macOS runner, on every pull request and push to `main` that touches
`ios/`, the API document, `packages/` or the generator.
