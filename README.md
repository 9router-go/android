# 9router-go on Android (native)

The gateway runs natively on Android as a real arm64 process, not as a
server-side proxy with a mobile client. The dashboard is the same Svelte
bundle the desktop binary serves, so every feature lands on both without a
second implementation.

This app is a **supervisor**, not a reimplementation: it starts the gateway,
shows its dashboard, and reports its state. The gateway itself lives in
[`luqman-v1/9router-go`](https://github.com/luqman-v1/9router-go) and is the
source of truth for every endpoint this app calls.

There is also a
[`9router-go/openwrt`](https://github.com/9router-go/openwrt) repository, and it
publishes releases under the same tags. It is **not** the source of the Android
binary: it packages OpenWrt `.ipk` files and its `Makefile` *downloads* the
release binaries from `luqman-v1/9router-go` — its own `docs/RELEASE-ASSETS.md`
and `version.json` point back there. None of its releases carries
`9router-go-android-arm64`. Every pipeline in this repository — `resolve`,
`scripts/fetch-gateway.sh`, the in-app updater — reads `luqman-v1/9router-go`,
and pointing any of them at the OpenWrt repository fails with a missing asset
rather than a wrong version.

Contributors and agents: read [`AGENTS.md`](AGENTS.md) before changing
anything. It carries the rules that fail silently — where an executable may
live, how the gateway version is resolved, and what must never reach a log.

Verified on a Redmi 4 (`santoni`), Android 10 (API 29), **non-root**, 2026-11-02.

| Check | Result |
| --- | --- |
| `GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build` | Success, 40 MB stripped |
| Binary executes on device | `9router-go version 1.9.15-exp.16 (android/arm64)` |
| Listens on `127.0.0.1:20130` | `HTTP/1.1 200 OK` |
| Listens on `0.0.0.0:20131` | Success (usable as a LAN gateway) |
| Port 80 | **Fails** — `bind: permission denied`; use a port above 1024 |
| Memory | VmRSS 24.7 MB |
| SELinux `Enforcing` | Not a blocker |
| `/data/local/tmp` | Writable by `adb shell` (uid `shell`), no `noexec` |
| `android/arm` (32-bit) | **Fails** — needs cgo. arm64 only. |

Runtime proof of the packaged APK on the same device, 2026-11-02:

| Step | Result |
| --- | --- |
| Install + launch | `go.ninerouter.app` running; child `lib9router.so` PID 21709, PPID = app, **RSS 24.2 MB** |
| `GET /health` | `HTTP/1.1 200 OK` `{"status":"ok"}` |
| `GET /api/version` | `{"os":"android","arch":"arm64","goVersion":"go1.27.3",...}` — egress to GitHub works, so DNS resolves from the app |
| Screen off, 25 s | gateway still alive, listener still answers (foreground service beats Doze) |
| `POST /api/version/shutdown` with derived CLI token | `HTTP/1.1 200 OK` `{"message":"Shutting down...","success":true}`, then `Connection refused` — graceful drain, listener released |
| Reopen app after stop | gateway back up as a new PID with `/health` answering |
| WebView dashboard | login page renders, and after entering the default password the full dashboard loads — sidebar, `v1.9.15-exp.16`, API Keys, Providers, Usage |

Three WebView bugs were visible only by looking at the screen, and none of them
would have been caught by an endpoint test:

1. **`ERR_CLEARTEXT_NOT_PERMITTED`** — `network_security_config.xml` existed but
   was never referenced from the manifest, so it did nothing. The attribute
   `android:networkSecurityConfig` is what makes it apply.
2. **`ERR_CONNECTION_REFUSED`** — the WebView navigated before the child process
   was listening. Measured on the device: the port is refused for about 3 s and
   answers from ~4 s. The activity now polls `/health` before navigating, with a
   20 s budget, instead of loading the URL immediately.
3. **A dead dashboard after an endpoint stop** — the dashboard fragment skipped
   `GatewayService.start()` when a static `isRunning` flag was still true, so
   reopening the app showed an error page with no way back. The service is now
   always asked and checks its own child process.

The WebView content itself was a placeholder until `bun run build` produced the
real `web/dist`; the binary embeds it at compile time, so a dashboard fix means
rebuilding both the Go binary and the APK.

## Layout

```
settings.gradle, build.gradle        Gradle root
gradlew, gradle/wrapper/             Gradle 8.7 wrapper (LF; see .gitattributes)
local.properties                     sdk.dir (generated, gitignored)
.gitattributes                       LF/binary line-ending rules
fonts-OFL.txt                        Plus Jakarta Sans licence (OFL requires it ships)
app/
  build.gradle                       minSdk 29, targetSdk 28 (deliberate), Kotlin
  proguard-rules.pro
  src/main/AndroidManifest.xml       permissions, service, host activity
  src/main/java/go/ninerouter/       53 Kotlin files, grouped:
    host & navigation
      AppHostActivity.kt             one host: bottom nav (App + Dashboard), drawer
      PermissionFlow.kt              the notification ask and its API-level branches
      CopyRow.kt / CopyUrlActivity.kt  copy-to-clipboard row and its own activity
    gateway process
      GatewayService.kt              foreground service, owns the child process
      GatewayBinary.kt               staged binary in filesDir/bin, else bundled
      GatewayBinaryStage.kt          the in-place gateway update: stage, version, clear
      GatewayLaunch.kt / GatewayConfig.kt / GatewayDefaults.kt  launch env & config
      GatewayProbe.kt / GatewayStop.kt / GatewayNotification.kt  readiness, stop, notification
      InstanceRegistry.kt            the live child, so a restart cannot race a waiter
      BootReceiver.kt                BOOT_COMPLETED → gateway start (opt-in)
    native screens
      HomeFragment.kt               address + run/restart/stop controls
      SettingsFragment.kt           native config + the two update paths
      LogsFragment.kt               gateway log, two tabs (system + proxy)
      AboutFragment.kt              version and credits
      DashboardFragment.kt          the dashboard WebView + its browser bar
      TelemetrySection.kt / ReachabilitySection.kt  device telemetry, LAN/tailnet rows
    dashboard API
      ApiClient.kt                  OkHttp + CLI token, error shaping
      DashboardApi.kt               typed methods per route (usage, health, resilience)
      DashboardAuthClient.kt / DashboardPasswordStore.kt  sign-in, stored password
      DashboardSettings.kt / DashboardSettingsSection.kt / DashboardSettingsStore.kt / DashboardDisplayPrefs.kt
      WebCookieJar.kt               the WebView's cookies, for the shared session
    update
      InAppUpdater.kt               APK install and gateway-binary staging
      UpdateConfig.kt               the stable/experimental channel filter
    tunnels
      TunnelModel.kt / TunnelApiClient.kt / TunnelBackup.kt
    data & logs
      DataDirStore.kt / DataDirMigrator.kt / DataDirBackup.kt
      CliToken.kt                  token derivation parity with the Go side
      LogReader.kt / LogFilter.kt / LogRedactor.kt / LogExport.kt
      AppLog.kt                     file-backed app log
    misc
      ThemeController.kt            light/dark, applied before first frame
      DisclosureSettingStore.kt     the display-pref load/save seam over the settings store
      ChangelogDialog.kt / DonateDialog.kt / ExitDialog.kt / RemoveLocationDialog.kt
      DnsProxy.kt / DnsServers.kt   loopback resolver for the child's lookups
      TelegramClient.kt             release notifications
  src/main/assets/                   marked.min.js (the changelog is fetched, not shipped)
  src/main/res/                      layout, strings, theme, drawable, vector icon
    font/                            Plus Jakarta Sans (OFL), JetBrains Mono
  src/main/jniLibs/arm64-v8a/        lib9router.so, libcloudflared.so (build output, gitignored)
  src/test/java/go/ninerouter/       34 Robolectric + JVM test suites
scripts/
  fetch-gateway.sh                   downloads + SHA-256 verifies the pinned release
  build-cloudflared.sh               builds the bundled tunnel daemon
  check-strings.sh                   no orphan string, and no layout referencing a removed one
  verify-device.sh                   the device check: install, listen, five assertions
```

## One host, two tabs
The launcher activity is the app's host: one activity holding the bottom bar's
two tabs — **App** is the native half (Home, Settings, Logs, About, reached with
the drawer) and **Dashboard** is the gateway's own Svelte bundle in a WebView.
Every screen used to be its own activity, which meant a tab switch was an
activity switch: the WebView reloaded the gateway on every switch away and back.
One host keeps both tabs attached, and the dashboard tab is created lazily so a
cold start does not boot the gateway for an operator who asked for Home.

## Native screens

The dashboard is served *by* the gateway, so it cannot configure the gateway's
own bind address — changing the port from a page that is being served on that
port takes the page away with it. That is what the native screens are for.

**Settings** (`SettingsFragment`) holds the values the Go side reads as
environment variables: `DATA_DIR`, `HOST`, `PORT`, plus the tunnel selection and
two startup switches. Each field carries its environment variable name as helper
text so a misconfiguration can be traced without reading source. Validation is
live — a port outside 1024..65535 is rejected before the press, because an app
cannot bind a privileged port and the resulting `bind: permission denied` reads
like a crash.
## Startup: two switches, two triggers
The gateway is what every native screen and the dashboard serve, so the host
starts it when the app opens (`GatewayConfig.startOnAppOpen`, default on) rather
than leaving a cold open showing a System section full of dashes until the
operator finds Run. The boot trigger is separate and defaults off: a foreground
service appearing after a reboot the operator never asked for is the worse
surprise, and Android only delivers `BOOT_COMPLETED` to an app that has been
opened at least once, so an on-by-default boot switch would read as broken on
the first boot after install.

Two details the platform forced:

- The receiver must be `exported="true"` despite having no reason to talk to
  other apps. On Android 12+ the system's own `BOOT_COMPLETED` is dropped for an
  unexported receiver, so the gateway silently never starts and the switch reads
  as broken. `BootReceiver` answers that one action and ignores the rest
  (`LOCKED_BOOT_COMPLETED` arrives before the user is unlocked, where starting a
  foreground service is refused).
- A receiver registered with `registerReceiver()` only exists while the process
  does, so the boot path has to be manifest-declared — which is also why the
  setting is read from SharedPreferences at broadcast time rather than cached.

## The notification is the "connected" indicator

"Gateway connected" on this device is the foreground service's row in the
notification panel: it is the only visible proof the gateway is up, and the
service cannot run without it — Android kills a foreground service that stops
posting. Android 13+ holds every notification until `POST_NOTIFICATIONS` is
granted at runtime, and an OEM build (this one is XOS) defaults an app that has
never been asked to `NONE`, so the manifest declaration alone measured four
notifications posted and four blocked. The host therefore asks on open
(`AppHostActivity.onCreate`), which is what makes both the running indicator and
the boot start usable. `NotificationPermissionTest` pins the ask, the
already-granted case, the pre-API-33 case, and the channel's own importance.

**Run / Restart / Stop** act on the service. Restart is the only way to apply a
changed host, port or data directory, and the settings screen says so. The
status is read from the child process rather than from the intent that was sent,
so a gateway that failed to start shows Stopped rather than Running.

## Tunnels

Both daemons are Go binaries shipped as native libraries and launched as child
processes, exactly like the gateway — `nativeLibraryDir` is the only writable
path an app may `exec()` from.

- **Cloudflare** (`libcloudflared.so`): a quick tunnel, which needs no account
  and no token. It prints a `*.trycloudflare.com` URL on start, which the
  gateway's `internal/tunnel` package scrapes from the child's output with a
  bounded wait, because cloudflared has no structured way to report it. Built by `scripts/build-cloudflared.sh` as a **static**
  `CGO_ENABLED=0 GOOS=linux GOARCH=arm64` binary. Cloudflare's own
  `cloudflared-linux-arm64` asset is linked against glibc and does not run under
  Bionic, so the official download is not an option here.
- **Tailscale** is **not bundled**, and this is a limit rather than an
  oversight. The gateway probes for a `tailscale` binary on `PATH`
  (`GET /api/tunnel/tailscale-check`); on Android nothing puts one there, so it
  answers `installed: false` and the app reports the tailnet as unavailable. A
  `libtailscaled.so` was never shipped, and `tailscaled --tun=userspace-networking`
  would not help anyway: `/dev/net/tun` is absent on a non-root device. The
  tailnet URL an operator sees comes from the Tailscale app itself, not from
  this one.

The tunnel starts *after* the gateway, never before: a cloudflared pointed at a
port nothing is listening on reports a healthy tunnel serving a 502, which reads
as a provider outage rather than a local one. It stops with the gateway, for the
same reason in reverse — a published URL pointing at a closed port is worse than
no URL.

## Updates and channels

The in-app updater is **not** the gateway's updater, and the difference is not a
detail. `internal/updater` on the Go side self-replaces the binary it is running
from: correct for a desktop install, impossible for an APK, whose file is owned by
the system and whose replacement has to be signed by the same key and committed
through the package installer. So the Android path is separate and shares only the
*source* — the GitHub Releases feed for this repository.

What it does:

1. Reads the feed — **this** repository's releases at `9router-go/android`, not
   the gateway's — and keeps the newest release carrying a `9router-go.apk`
   asset that passes the channel filter. The match is on the `.apk` suffix: the
   asset name carries no arch token, and the gateway binaries on the same feed
   have no extension.
2. Fetches that release's `SHA256SUMS.txt` — lazily, only once a real update is
   on offer, because it is a separate request per release.
3. Verifies the downloaded APK's digest **before** creating the install session.
   A release with no checksum is refused rather than installed unverified,
   matching the Go updater's rule for the same reason.
4. Hands the file to `PackageInstaller`, which shows its own confirmation. The
   install is never silent: a new APK restarts the gateway and drops every
   in-flight stream.

**Channels** are a filter over the release feed, not a second manifest. The Go
side already encodes the distinction in its version string — `1.9.15-exp.16` is
experimental, `1.9.14` is stable — so a channel switch changes which releases are
considered rather than which file is read. `stable` rejects any version
containing `-exp`; `experimental` accepts both. An unrecognised channel value
falls back to the conservative answer, because a typo in the stored value must not
start offering experimental builds to someone who asked for stable.

The version compared against is the version this install is actually running,
not a constant: `BuildConfig.GATEWAY_VERSION` is the gateway this APK shipped,
and `GatewayBinaryStage.stagedVersion()` supersedes it whenever a gateway binary
has been downloaded since. Without the override a second binary-only release
would compare against the bundled version again and keep offering a binary the
operator already installed.

## Gateway updates without a new APK

The one thing an APK can replace about itself without installing a new APK is
the **gateway binary**. Every release of the gateway publishes
`9router-go-android-arm64` (verified in the `luqman-v1/9router-go` feed — present
on every tag, including `v1.9.18-exp.6`), and that asset is what
`scripts/fetch-gateway.sh` already downloads for a build. The in-app path does
the same at runtime:

1. `check()` splits the feed two ways: releases carrying an APK, and releases
   carrying only a gateway binary. A binary-only release that is newer than the
   *staged* binary (or the bundled one, when nothing is staged) answers
   `UpdateCheck.BinaryOnly`.
2. The operator confirms, and `downloadAndStageBinary()` verifies the asset's
   digest against the release's `SHA256SUMS.txt` **before** anything is stored.
   A release that publishes no digest is refused rather than staged unverified.
3. `GatewayBinaryStage.stage()` copies the verified bytes to
   `filesDir/bin/lib9router.so` through a temp-and-rename, `chmod`s it `0700`,
   and writes the release tag to `version.txt` beside it. The sidecar is what
   makes the update observable: the version the next `check()` compares against
   is read from the file, not from a string baked into the APK.
4. `GatewayBinary.resolve()` returns the staged copy when there is one and the
   bundled one otherwise. The gateway restarts so the staged binary runs now,
   not at the operator's next launch.

The reverse path matters as much as the forward one. A staged copy is *not*
guaranteed to run: an app may only `exec()` a file under its own home directory
while it sits in a permissive SELinux domain, which this app keeps deliberately
(`targetSdk 28`, see `app/build.gradle`). On a device that refuses anyway,
`GatewayService.startProcess()` catches the `EACCES`, deletes the staged copy
*and* its version sidecar, and falls back to the binary the installer extracted.
Without that cleanup the next check would read the failed binary's version and
report "up to date" over a gateway running something else — the failure mode
audited here rather than assumed away.

An interrupted download never partially replaces a working binary, because the
copy is a rename over the target: it is either the old binary in full or the new
one in full.

## Tests

34 unit test suites (248 tests, `app/src/test/`) cover the logic that is invisible at runtime:
the channel filter, the numeric version compare, the release-feed parser against
both JSON shapes GitHub returns, the checksum lookup both install paths share,
the staged-binary lifecycle (version record, zero-length file refused, second
stage replacing the first, temp files removed), and the parsing of every
dashboard route this app reads natively. Two easy-to-break rules were
missed by the feature as first shipped: no temp file may survive a stage, and a
blank version sidecar must read as no version at all rather than as a name.
A third came from the route work: `atCapacity` was first asserted against a gate
running 3 of 4 slots, which is queued but not at the ceiling.

## Dashboard reads this app owns

The dashboard in the WebView is the gateway's own Svelte bundle, so every
feature lands there without work here. Three groups are *also* read natively,
because the native screens show them where an operator already is — the Usage
panel, the model-health switches and the resilience status:

| Gateway route | What it answers |
| --- | --- |
| `GET /api/usage/providers` | providers with usage to report, one entry each |
| `GET /api/usage/api-keys?period=` | every client key's spend over one window |
| `GET /api/usage/{connectionId}` | a provider's live quotas (`session (5h)`, `weekly`, model locks) |
| `GET /api/models/health` | the health loop's switches, its audit log, and how close each model is to being disabled |
| `GET /api/resilience` | which provider a breaker is holding back, and which account is queuing |
| `PUT /api/models/health` | saves the switches; the gateway merges the patch |
| `POST /api/resilience/reset` | closes every breaker and clears every gate |

Each is typed in `DashboardApi` against the shape the upstream handler actually
writes, and the tests pin those shapes rather than a convenient invented one —
a field named differently here than there parses as `0` and the screen renders
an empty panel over a gateway that answered.

The version compared against is `BuildConfig.GATEWAY_VERSION`, which the build
reads from `gateway-version.txt` — the tag `scripts/fetch-gateway.sh` actually
downloaded, so the APK names the version it carries.

## Build

This repository does not build the gateway. It embeds a released one: the
gateway publishes `9router-go-android-arm64` on every tag, and the APK ships
that file as `lib9router.so` in the native library directory — the only place
Android lets an app `exec()` from since API 29.

```bash
bash scripts/fetch-gateway.sh   # downloads the pinned release into jniLibs
./gradlew assembleDebug         # or assembleRelease
```

The version is **resolved, not pinned**: the script asks `luqman-v1/9router-go`
for its newest release (including prereleases — `/releases/latest` skips them and
answered `v1.9.17` while `v1.9.18-exp.6` was the newest tag), downloads that
tag's `9router-go-android-arm64`, verifies its `SHA256SUMS.txt`, and writes the
tag to `gateway-version.txt`. `gradle.properties` keeps a fallback for a build
that runs without the script. `GATEWAY_VERSION=v<tag>` pins one build.

**A pull request is the one case that does not resolve.** It pins the
`gradle.properties` fallback instead, because resolving there answers a release
question on a change under test: a new gateway tag upstream turns every open PR
red with nothing in that PR to blame, and the red is indistinguishable from a
real break. The step still reads the newest upstream tag and emits a
`::notice` when the two differ, so the drift is visible rather than silent.
A push to `main` keeps resolving — that is what validates the newest tag, and it
is what the daily release schedule runs on.

Requirements: JDK 17, Android SDK (platform 34 + build-tools 34.0.0), and
`ANDROID_HOME` pointing at the SDK. `sdk.dir` in `local.properties` overrides it, and that file is gitignored
because the path is per-machine.

`compileSdk` is 34 because `androidx.core:core-ktx:1.12` refuses to compile
against anything older; `minSdk` stays 29, which is the floor the gateway itself
needs. `targetSdk` is **28, deliberately below the floor and not a typo** — the
reason is load-bearing and is documented at length in `app/build.gradle`'s
`defaultConfig`. Short version: Android 10 makes the app's data directory
write-xor-execute for any app targeting 29 or later, so `exec()` of the gateway
binary the in-place update stages under `filesDir/bin` fails with `EACCES`.
Targeting 28 keeps the process in the `untrusted_app_27` SELinux domain, which
still permits it. Raising `targetSdk` without also removing the in-place
gateway update silently breaks that path.

The `FOREGROUND_SERVICE_DATA_SYNC` permission in the manifest is declared for the
API 34 case and costs nothing on the API 29 device this was developed against.

`./gradlew lintDebug` reports **0 errors and 236 warnings**, measured. A lint
error is a build failure here — `lint { abortOnError true }` in
app/build.gradle, and the CI workflow runs the same `:app:lintDebug` task on
every pull request. `RestrictedApi` is disabled by id in that block: the
account menu forces popup icons through appcompat's own MenuPopupHelper by
reflection, which is the only route, and it degrades to an iconless-but-working
menu if reflection ever fails. The remaining warnings are reported, not
silenced — `InlinedApi` and `ObsoleteSdkInt` are correct for this app's
minSdk, and the rest are the debt the report itself lists.

## Install and verify

```bash
bash scripts/verify-device.sh
```

One script does the whole device check: install (`-r`, so data and the stored
dashboard password survive), start the host, wait for the listener, and report
five checks — the gateway's `/health`, the child process, the foreground
service, and a crash buffer that does not name this app. It exits 1 on any
failure, so it can gate a release. `--apk`, `--port`, `--serial` (`ANDROID_SERIAL`
also works), `--no-install`, `--keep` skip steps that need no repeat.

```bash
adb shell run-as go.ninerouter.app cat files/data/gateway.log | head   # gateway log
adb shell dumpsys activity services go.ninerouter.app            # foreground service
```

What the script does **not** prove is provenance. The APK's
`lib/arm64-v8a/lib9router.so` is the gateway this app actually runs, and
`fetch-gateway.sh` verified its SHA-256 against the release's
`SHA256SUMS.txt` before it was ever packaged — the script checks the process is
serving, not that the binary is the one that was published.

The gateway's own `/health` on `127.0.0.1:<PORT>` answers from the device's
shell, which needs the port, not DNS — DNS is broken in an `adb shell` (see Known
limits).

## How it works

The gateway is a stock arm64 build of the same Go binary that runs on the
server. It is shipped as `jniLibs/arm64-v8a/lib9router.so`, which the installer
extracts into `nativeLibraryDir`, and `GatewayService` launches it from there as
a child process with stdin closed. That last detail matters: the Go entry point
checks whether stdin is a terminal and shows an interactive menu when it is, so
a child whose stdin is a pipe reads EOF on that menu and boots the server
instead. Closing stdin is what makes the Android launch behave like the
service-unit launch.

**Why `jniLibs` and not `assets/` — the finding that shaped this.** The first
attempt shipped the binary in `assets/`, extracted it to `filesDir`, and
`chmod`ed it `0750`. It failed with:

```
java.io.IOException: Cannot run program "/data/user/0/go.ninerouter.app/files/9router-go"
  (in directory ".../files/data"): error=13, Permission denied
```

The file was present, 40894758 bytes, mode `0750`, and the very same bytes ran
fine when started from `/data/local/tmp` and from a `run-as` shell. The cause is
W^X: Android 10 refuses `exec()` of a file in the app's home directory, and
`Os.chmod` cannot grant it. `nativeLibraryDir` is the one path an app may
execute, which is why the binary is a `.so` in `jniLibs`.

**Second trap, same destination.** Moving to `jniLibs` was not enough on its
own: modern AGP defaults `extractNativeLibs` to `false`, mapping the library
straight out of the APK and leaving `nativeLibraryDir` an empty directory. The
app then failed with `gateway library missing from
nativeLibraryDir=/data/app/.../lib/arm64`. `packagingOptions {
jniLibs.useLegacyPackaging = true }` forces the extraction — the library is
*executed*, not `dlopen()`ed, so it has to exist as a real file.

The service is a foreground service with type `dataSync`, which is what keeps
the gateway alive when the screen turns off. Without it Android's Doze kills
the process within minutes.

Three environment variables carry the configuration:

- `DATA_DIR` → `filesDir/data`, so the SQLite database and the JWT secret stay
  in app-private storage;
- `HOST=127.0.0.1` and `PORT=20130` → the listener is loopback-only, which is
  what the network security config permits;
- `LOG_FILE` → `filesDir/data/gateway.log`, readable with `adb shell run-as`.

**Stop goes through `POST /api/version/shutdown` with the derived CLI token**,
not a signal. Android's `java.lang.Process` exposes no `pid()` for a child, so
`Os.kill` cannot be aimed at it, and `destroy()` sends SIGKILL, which cuts a
SQLite write mid-transaction. The token is
`sha256(machineId + "9r-cli-auth" + cliSecret).hex[:16]`, derived in Kotlin from
the two files the gateway itself writes under `DATA_DIR`;
`internal/auth/clitoken_android_parity_test.go` pins the Go side of that
derivation so the two cannot drift.

## Line endings, and the fonts they took down

`.gitattributes` pins every text file to LF and every binary file to binary.
Two things forced it, both found here rather than assumed:

- **`core.autocrlf=true` is the default on Git for Windows**, and it is what this
  workstation ships. It converts LF to CRLF *on checkout*, so `./gradlew` ran as
  `#!/bin/sh\r` and every line reported `$'\r': command not found` — a build that
  could not start, on a repository whose blobs were already correct and whose CI,
  checking out on Linux, was unaffected. Declaring the ending in the repository
  overrides the machine's setting, which is why it is needed even so.
- **Four of the five fonts were not fonts.** `plus_jakarta_sans_{regular,medium,
  semibold,bold}.ttf` were GitHub "Page not found" HTML pages, committed by a
  fetch that failed silently and were then checked out with `.ttf` in a binary
  rule's absence. They were referenced by 64 `android:fontFamily` attributes
  across 14 layouts, so `aapt` refused the build rather than falling back.

The four are now real static TTFs instanced from Plus Jakarta Sans's variable
font (OFL, Tokotype), subset to latin plus the punctuation this app's strings
actually use — 26 KB each where the originals were 226 KB of HTML. Each was
verified as static (no `fvar`), with the correct `OS/2.usWeightClass`, the right
name records, and monotonically wider `A` bounds from 400 to 700 so the four are
demonstrably distinct weights rather than four copies of one.

`fonts-OFL.txt` carries the SIL Open Font License the two of them require. It
lives at the repository root, not under `res/font/`: a non-resource file inside a
resource directory is an `aapt` error, not a warning, and the license has to ship
with the binary.

## Known limits

- **arm64 only.** 32-bit ARM needs cgo, which breaks the portable-binary
  guarantee. `abiFilters` in `app/build.gradle` is not set, so the APK is
  universal by manifest and will simply fail to extract on an ARMv7 device.
- **No APK self-update.** The APK cannot replace itself — its file is owned by the
  system, and a replacement has to be signed with the same key and committed
  through the package installer. What the updater *can* do is fetch a newer
  gateway binary: every release publishes `9router-go-android-arm64` (verified in
  the `luqman-v1/9router-go` feed, present on every tag including
  `v1.9.18-exp.6`), the binary is replaced under the app's own storage on the next
  start, and a *new app* ships as a new APK.
- **No systemd/cron autostart.** The `service install` subcommands have no
  Android equivalent. What exists is the app's own two startup switches
  (Settings ▸ Startup): the host starts the gateway when the app opens, and an
  opt-in `BOOT_COMPLETED` receiver starts it after a device reboot. The boot
  switch needs the app to have been opened at least once — Android only
  delivers `BOOT_COMPLETED` to an app that has run — and some OEM builds
  (this device is a Transsion/XOS) hold the broadcast back entirely until the
  operator allows the app in their own auto-start manager, which is a platform
  restriction the app cannot bypass.
- **DNS is broken in an `adb shell`.** `/etc/resolv.conf` is absent there and
  lookups go to `[::1]:53` and fail. Upstream provider calls must therefore be
  tested from inside the app, not from `adb shell`. This is a shell-context
  limit, not an Android one.
- **Ports below 1024 are refused.** A non-root process cannot bind them.

## Why not gomobile

`gomobile bind` would put the gateway in-process and remove the child-process
layer, but it requires turning `cmd/9router-go/main.go` from a urfave/cli app
into a callable library, and the fx graph would need a clean stop path. The
child-process approach needs none of that: the same binary still builds for
Linux, macOS and Windows, and the APK is a supervisor rather than a rewrite.
