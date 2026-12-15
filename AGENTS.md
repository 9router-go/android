# 9router-go-android — Agent Operating Manual

## 1. What this repository is

The Android companion app for **9router-go**. It runs the gateway as a real
arm64 child process on the device and shows the gateway's own dashboard in a
WebView. It is a **supervisor**, not a second implementation of anything.

This repository is published as **`9router-go/android`**. The path
`helmiau/9router-go-android` redirects to it — same repository id
(`1479303197`), not a second repo — so a clone, push or `gh` call through the
old name still works. `origin` and the branches here already use the new path.

It is **not** the gateway. The Go source lives in
[`luqman-v1/9router-go`](https://github.com/luqman-v1/9router-go), and this repo
consumes its releases. That has one consequence worth stating plainly:

> **`luqman-v1/9router-go` is the only release source.** A second repository,
> `9router-go/openwrt`, publishes under the same tags but ships OpenWrt `.ipk`
> packages only and *downloads* its binaries from `luqman-v1/9router-go` (see
> its `docs/RELEASE-ASSETS.md` and `version.json`). No release there carries
> `9router-go-android-arm64`. Pointing `fetch-gateway.sh` or the release
> workflow's `resolve` at it fails with a missing-asset error that reads like a
> version problem and is not.
>
> **But the app's own APK feed is this repository.** `InAppUpdater.REPO` reads
> `9router-go/android`, *not* the gateway: the updater's job is finding a newer
> companion APK. Leaving it pointing at the gateway buys a feed of desktop
> binaries, and an update check then reports "no Android asset" forever.

> **The gateway is the source of truth for every wire contract.** An endpoint
> path, a request field, a status code or a response shape is not decided here.
> When the app and the gateway disagree, the gateway is right — read its handler
> before changing a client call.

## 2. Stack

| Piece | Value | Note |
| --- | --- | --- |
| Language | Kotlin 1.9.24 | no Java sources |
| Build | Gradle 8.7, AGP 8.5.2, JDK 17 | wrapper is committed |
| compileSdk / minSdk | 34 / 29 | API 29 is the floor |
| targetSdk | **28** | deliberate, see §4.1 |
| namespace | `go.ninerouter.app` | |
| UI | AppCompat + Material, Fragments | no Compose |
| Async | Kotlin coroutines + `lifecycleScope` | |
| HTTP | OkHttp 4.12 | |
| Tests | JUnit 4.13.2 + Robolectric 4.13 | 79 suites, 529 tests, JVM only |
| Default port | `20130` | operator-configurable |

## 3. Commands

```bash
# Resolve the newest gateway release and download its Android binary.
# Writes gateway-version.txt, which BuildConfig.GATEWAY_VERSION reports.
bash scripts/fetch-gateway.sh
GATEWAY_VERSION=v1.9.18-exp.3 bash scripts/fetch-gateway.sh   # pin one build

# Build the tunnel binary the APK bundles as libcloudflared.so.
bash scripts/build-cloudflared.sh
CLOUDFLARED_SRC=/path/to/cloudflared bash scripts/build-cloudflared.sh

./gradlew :app:testDebugUnitTest      # the gate: 79 suites, 529 tests

# The counts drift with every PR that adds or removes a test. Read the real ones
# from the last run's own report rather than from the line above:
python3 -c "import glob,xml.etree.ElementTree as ET;import sys
fs=glob.glob('app/build/test-results/testDebugUnitTest/*.xml')
t=sum(int(ET.parse(p).getroot().get('tests')) for p in fs)
print('suites=%d tests=%d'%(len(fs),t))"
./gradlew :app:assembleDebug          # APK at app/build/outputs/apk/debug/
./gradlew :app:compileDebugKotlin     # fastest syntax/type check
bash scripts/check-strings.sh         # no orphan string, and no layout referencing a removed one
bash scripts/verify-device.sh         # device: install, listen, five assertions (needs adb + a device)
```

`local.properties` with `sdk.dir=` is required and gitignored. CI does not need
it — the workflow points at the runner's SDK.

### 3.1 Committing and landing changes

**MUST** land work through a pull request. This repository is shared: more than
one person and one agent commit to `main`, so a direct push is a change nobody
reviewed and CI never ran on. Commit locally, push a branch, open the PR.

**MUST NOT** push `main` (or any branch) without the operator naming the branch
and authorising the push in that turn. "Update the repo" is not that
authorisation.

- Branch, commit, push the branch: `git push -u origin <branch>`
- Open the PR: `gh pr create --fill` (or `--title`/`--body`)
- If the push is refused as non-fast-forward, **do not force**: fetch, read the
  foreign commit, then rebase onto it and re-run the gate before pushing the
  branch again. A foreign commit on `main` is the case a PR exists to expose.

**MUST** follow the organisation's commit and PR title convention, which is
Conventional Commits: `type(scope): subject`, lowercase, imperative, no trailing
period. `feat`, `fix`, `docs`, `chore`, `perf`, `refactor`, `test`, `style`, `ci`
are all in use upstream. The scope is the area touched (`api`, `agents`, `tunnel`,
`ci`, `updater`, `db`, `web`), and it is omitted when the change is repo-wide.
Closed issues are named the way the other repositories name them: a trailing
`(Closes #N)` for an issue, a trailing `(#N)` for another PR.

### 3.2 Determinism in CI

A `pull_request` build pins the gateway version from the `gatewayVersion=`
fallback in `gradle.properties`; a push to `main` resolves the newest release.
Resolving on a PR answers a release question on a change under test: a new
gateway tag upstream turns every open PR red with nothing in that PR to blame,
and the red is indistinguishable from a real break. The pin is what keeps a red
build attributable to the diff.

Two rules follow, and both are load-bearing:

- **MUST** keep `gatewayVersion=` in `gradle.properties` at a tag that exists.
  A PR with a blank or missing fallback fails the resolve step outright, because
  there is nothing honest to pin — the build would rather refuse than resolve.
- **MUST** bump that fallback when you want a PR tested against a newer
  gateway. The daily release schedule is what follows upstream; the pin is what
  a PR is tested against, and the `::notice` the step emits when the two differ
  is the drift signal, not a warning to suppress.

Local builds without `scripts/fetch-gateway.sh` already fall back to the same
value, so an IDE sync, a `testDebugUnitTest` run and a PR all report the same
version.

## 4. Golden rules

### 4.1 Executable binaries

Since API 29 an app targeting 29+ cannot `exec()` from its data directory: the app
home is write-xor-execute, so a process started from `filesDir` dies with
`EACCES` (`error=13`). Measured on this app at `targetSdk 34` against the
identical binary at `targetSdk 28`, which runs — `avc: granted { execute }` in
logcat. **This app targets 28**, so the staged path works, and it is the only
sequence that lets a downloaded gateway run without a new APK.

- **MUST** ship the bundled executable as `jniLibs/arm64-v8a/lib<name>.so`: the
  installer populates `nativeLibraryDir` from it, and it is the copy the
  fallback returns to when a staged one cannot run.
- **MUST** keep `GatewayBinary.resolve()` falling back to `bundled` on an EACCES
  exec, deleting the staged file and its version sidecar. That fallback is the
  only thing that keeps one bad stage from bricking the app, and
  `InvariantsTest` pins it — its first case documents that the older assertion
  ("resolve() must never return a staged copy") was true for `targetSdk 29`+ and
  false for this app.
- **MUST NOT** stage a binary under `filesDir`, the data dir, or external storage
  and expect it to run on a build targeting 29+: there it fails with `EACCES`,
  and the failure is silent, because `execFallback` catches it and degrades to
  "no in-place updates" rather than crashing.
- **MUST NOT** raise `targetSdk` to 29+ without re-verifying the start path on a
  device. 28 is load-bearing, not vestigial: it keeps the process in the
  `untrusted_app_27` SELinux domain, which is what permits the `filesDir/bin`
  exec `GatewayBinaryStage` performs. Raising it degrades in-place updates to
  nothing with no crash to notice, so the decision is device-verified — not a
  cleanup.

### 4.2 The gateway version

- **MUST NOT** hardcode a gateway version in code. `scripts/fetch-gateway.sh`
  resolves the newest release and writes `gateway-version.txt`; `build.gradle`
  prefers that file and falls back to `gradle.properties`.
- **MUST** use `/releases?per_page=1`, not `/releases/latest`. The gateway
  publishes experimental tags as prereleases and `latest` skips them — it
  answered `v1.9.17` while `v1.9.18-exp.6` was the newest tag.
- **MUST NOT** commit `jniLibs/` or `gateway-version.txt`; both are build output.

### 4.3 The tunnel binary

- Cloudflare's `cloudflared-linux-arm64` is linked against glibc and **does not
  run under Bionic**. It is named in the gateway only so a download attempt
  resolves a URL.
- **MUST** build it static: `CGO_ENABLED=0 GOOS=linux GOARCH=arm64`. That is the
  same recipe as the gateway binary, for the same reason — a static Go binary has
  no libc to resolve.
- The gateway finds cloudflared by `exec.LookPath`, then `DATA_DIR/bin`. Neither
  works here on its own: the APK ships it as `jniLibs/arm64-v8a/libcloudflared.so`,
  which the installer extracts to `nativeLibraryDir`, and `DATA_DIR` may be an
  operator-chosen folder on external storage, which is mounted `noexec`.
- So `GatewayLaunch.stageCloudflared` copies it to **`filesDir/bin`** and
  `GatewayLaunch.env` prepends that directory to **`PATH`**. That is the hook —
  there is no `NATIVE_LIB_DIR` anywhere in this repository, and an earlier version
  of this file said otherwise; an agent acting on it would look for a variable
  that does not exist and might "restore" it into the wrong place. Read
  `GatewayLaunch.kt` for the rest of the environment the tunnel needs:
  `TMPDIR` (Go falls back to `/data/local/tmp`, which an app cannot create in),
  `TUNNEL_DNS_RESOLVER_ADDRS` (cloudflared has no `/etc/resolv.conf`, so it dials
  `[::1]:53` and every lookup refuses) and `SSL_CERT_DIR` (Go looks for a Linux CA
  bundle Android does not have). All three fail *before* cloudflared ever
  connects, and each one reads as a broken tunnel rather than its real cause.
- **MUST NOT** stage it under external storage or `DATA_DIR/bin`: `noexec` there
  means the binary is found and then refused at `exec`.

### 4.4 Fragment lifecycle

- **MUST** launch anything that touches a view or `requireContext()` on
  `viewLifecycleOwner.lifecycleScope`, and **MUST** return early when
  `view == null`. `lifecycleScope` outlives the view; a tab switch during a
  request otherwise reaches a detached fragment and closes the app.
- **MUST NOT** block the main thread in `onDestroy`. `stopGateway` waits for the
  child to drain; run it on a thread, or Android kills the service for ANR on
  top of whatever the drain was protecting.

### 4.5 Service concurrency

- **MUST** route every lifecycle command through `submitCommand`/`planCommand`, and **MUST NOT** run one on the main thread: `stopGateway` waits for the child to drain, and Android kills the service for an ANR on top of whatever the drain was protecting. This is §4.4's rule seen from the service.
- **MUST** add a precedence-table case to `ServiceCommandTest` for a new command kind. `planCommand`'s order *is* the behaviour, and that table is where it is pinned.
- **MUST** keep a `CompletableFuture.get` budget above the operation's own socket timeouts, so a slow child answers instead of the wait expiring first and reading as a failure (`ExecFallbackTest`; see §4.1).

### 4.6 Credentials

- **MUST** redact before a log leaves the app. The gateway logs request URLs and
  some providers carry a live key in the query string. `LogRedactor` is wired
  into both export paths; a new export path needs it too.
- **MUST** keep `allowBackup="false"`. The data directory holds provider
  credentials.
- **MUST NOT** log a token, password or API key, at any level.

### 4.7 Origins and assets

- **MUST NOT** load anything from a third-party origin — no font CDN, no script
  tag, no analytics. The dashboard is served by the gateway on loopback.
- **MUST** keep the WebView's cleartext allowance scoped to loopback. A wider
  `network_security_config` is a downgrade.

### 4.8 Scope

- **MUST NOT** build a second implementation of a dashboard feature. The
  dashboard already has it; the app links to it.
- The selling/rental surface (tenants, instances-for-sale) is **out of scope**.
  `InstanceRegistry` is not that — it is the gateway process record read by
  `GatewayService`, and it stays.

### 4.9 Releases and signing

- **MUST** sign every release with the shared keystore. A debug keystore is
  generated per machine, so two builds cannot upgrade each other on a device —
  the updater asks for an uninstall it cannot do.
- **MUST NOT** commit `signing-config.properties`, `*.jks` or `*.keystore`; they
  are gitignored because the private half of the signing identity cannot be
  recovered once it leaks. CI decodes the keystore from
  `RELEASE_KEYSTORE_B64`.
- **MUST** publish the APK as `9router-go.apk` on both channels, alongside
  `SHA256SUMS.txt`. The updater keys its digest by the exact asset name and
  refuses a download with no checksum.
- **MUST NOT** match the APK by a name token such as `android` in
  `parseReleases` — the asset name carries no arch token. Match the `.apk`
  suffix.
- Release follows upstream **automatically**: the workflow runs on a daily
  `schedule` and its `resolve` step picks the newest tag per channel with no
  input. A manual run on one channel releases only that one. Nothing needs to be
  edited to follow a new gateway tag.

## 5. File risk

| File | Role | Risk | Check before commit |
| --- | --- | --- | --- |
| `SettingsFragment.kt` (1691 L) | all native settings | `lateinit` fields + `findViewById`; a removed view leaves an uninitialised field that only fails at runtime | `grep -c lateinit` vs `findViewById` |
| `DashboardApi.kt` (1325 L) | dashboard REST client | endpoint drift from the gateway | read the gateway handler |
| `ReachabilitySection.kt` (1231 L) | tunnel + address UI | owns cloudflared/tailscale start-stop | device test with a real token |
| `HomeFragment.kt` (1094 L) | status, API keys, config card | five async loads; all must guard `view == null` | `grep -c "lifecycleScope.launch"` returns 0 |
| `LogsFragment.kt` | log tabs | reads through `GatewayLaunch.dataDir`, not a fixed path | device test with a custom data dir |
| `GatewayService.kt` | foreground service, owns the child | restart/stop races (§4.5) | `ServiceCommandTest` pins `planCommand`'s precedence; device: restart keeps a live PID |
| `GatewayBinary.kt` | resolves the executable: the staged copy when present, the bundled copy otherwise | keep `resolve()` falling back to `bundled` on an EACCES exec, deleting the stage | `InvariantsTest`; see §4.1 |
| `app/build.gradle` | SDK levels, jniLibs packaging | `targetSdk` and `useLegacyPackaging` are load-bearing | see §4.1 |
| `scripts/fetch-gateway.sh` | version resolution | must resolve, not pin | run it, read `gateway-version.txt` |
| `GatewayService.kt`'s `execFallback` | the retry-with-bundled decision | the one `RETHROW` case is the bundled binary failing; retrying that reruns the same bytes and reads as a hang. The effects around it (delete, sidecar clear, command rewrite) are device-only | `ExecFallbackTest`; see §4.1 |
| `scripts/check-strings.sh` | string corpus | removes a string a layout reads → aapt fails; removing a layout reference → orphan returns silently | run it before every `values/` edit |
| `gradle.properties` | the `gatewayVersion=` fallback | it is what a pull request pins and what a local build without `fetch-gateway.sh` reports; a tag that does not exist makes every PR refuse to build (§3.2) | keep it at a real tag; bump it deliberately |
| `app/src/main/java/go/ninerouter/InAppUpdater.kt` | the app's own update feed | `REPO` is this repo, `parseReleases` must still find the APK, `sha256For` is keyed by the exact asset name | 30 tests in `UpdateLogicTest`; see §4.9 |
| `app/build.gradle` | release signing | `signingConfig` falls back to the debug key when `signing-config.properties` is absent — a per-machine key, so two builds cannot upgrade each other | a release build must report `CN=9router` |
| `.github/workflows/release.yml` | resolve, sign, publish, prune | a release is a public artifact; `signing-config.properties` and the keystore must never be committed | `git check-ignore -v signing-config.properties` and `*.jks` |

## 6. Landmines

| Symptom | Cause |
| --- | --- |
| `could not get idle state` from `uiautomator dump` | `HomeFragment`'s status poller never lets the window idle. Use `dumpsys activity top` and sum bounds through ancestors. |
| A tap lands on the wrong control | `dumpsys` bounds are **parent-relative**. Sum them; a `ScrollView` offset still breaks this for scrolled content. |
| `UninitializedPropertyAccessException` at `onCreateView` | a `lateinit` field whose `findViewById` was deleted with the view. Compiles clean. |
| `Fragment ... not attached to a context` | `lifecycleScope` used for a view-touching load. See §4.4. |
| "No log yet" for a gateway that is writing | the log path was hardcoded to `filesDir/data`. Read `GatewayLaunch.dataDir`. |
| `&` in `strings.xml` breaks the build | it must be written as `&amp;`. A plain-text replace through a script can drop the entity. |
| An edit script reports "not found" on a line you can see | the file is CRLF and the pattern is LF. Detect the ending, or match line-by-line. |
| `cloudflared` starts then exits immediately | a glibc build. Rebuild static (§4.3). |
| The APK names a gateway version it does not carry | `gateway-version.txt` is stale. Re-run `fetch-gateway.sh`. |
| Two release APKs cannot install over each other | they were signed with **different debug keystores** — `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Both channels must come from the shared keystore (§4.9). |
| An in-app update says "release reports no android-arm64 asset" | `parseReleases` filters on a name token that no longer exists. The APK is `9router-go.apk`; match the `.apk` suffix (§4.9). |
| A release says it has a checksum, the device refuses to install | `SHA256SUMS.txt` was not published alongside the APK. The updater refuses a download with no checksum. |
| `gh release view` answers 404 for a tag that exists | the job never checked the repository out; `gh` reads `.git` from the working directory and answers 404 with none there. Use the API directly. |
| `gh release upload --clobber` did not remove a renamed asset | it overwrites a name, it does not delete the old one. The publish job prunes by whitelist for this reason. |

## 7. Testing

- JUnit 4 + Robolectric. No instrumentation tests, no emulator in CI.
- **MUST** keep tests deterministic and offline. No real network, no real
  gateway, no clock dependence — a date-boundary test that passes today and
  fails on the 1st is a bug in the test.
- A layout test asserts what the screen must contain; a behaviour test asserts
  what the operator sees. Neither replaces a device check for anything that
  spawns a process, writes a file, or touches the WebView.
- **A device-only decision belongs in a pure function.** When behaviour turns
  on something a JVM cannot produce — `exec()` permission, a SELinux domain, a
  real child process — extract the *decision* (which branch, which input) and
  test that, leaving the effects with the device-only caller. `execFallback` is
  the pattern: `GatewayService.startProcess` owns the delete, the sidecar clear,
  the command rewrite and the retry, all of which need a device; the function
  answers only "retry with the bundled binary, or rethrow". That split is what
  lets `ExecFallbackTest` assert the `RETHROW` case — the one that, untested,
  would rerun the same bytes and read as a hang.
- **A changed assertion is a question, not an answer.** If a test is edited to
  match new behaviour, say which contract changed and why.

## 8. Definition of done

1. `./gradlew :app:testDebugUnitTest` passes.
2. `./gradlew :app:assembleDebug` produces an APK, and `unzip -l` shows every
   expected `lib/arm64-v8a/*.so`.
3. Anything that starts a process, writes a file, or renders a WebView was
   checked **on a device**. The target is a Redmi 4 (`santoni`), Android 10,
   API 29, non-root. `bash scripts/verify-device.sh` runs the whole exercise
   — install, listener, child process, foreground service, crash buffer — and
   exits 1 on any failure, so a green run is the evidence rather than a
   remembered sequence of `adb` commands.
4. CI is green (`Build and test` on `main`).

## 9. Known debt

| Item | Why it is still there |
| --- | --- |
| `targetSdk 28` | load-bearing, see §4.1: it is what permits the `filesDir/bin` exec `GatewayBinaryStage` performs. Raising it degrades in-place updates to nothing with no crash to notice. |
| `verify-device.sh` stops with `am force-stop` | SIGKILL, which cuts a SQLite write mid-transaction. The graceful stop cannot be reached from a shell: `GatewayService` is `exported="false"`, so no `am` intent arrives, and the drain needs the in-app button or the notification action. The script says so where it does it and offers `--keep` | export a stop action, or have the script drive the UI |
| Release obligations live only in the workflow | signing, checksum, publish and asset prune are shell in `.github/workflows/release.yml`, nothing in Gradle. `./gradlew assembleRelease` alone produces none of them, so a local release build can silently omit a step the workflow performs. |
| Channel switch on a device needs `-d` | `versionCode` is one sequence across channels, so `exp → stable` is a genuine downgrade the installer refuses by default. Android's behaviour, not a bug — but it means the two channels are not freely switchable. |
| `openwrt` tags overlap the gateway's | `9router-go/openwrt` publishes under the same tags as `luqman-v1/9router-go` without carrying the Android binary. Only `luqman-v1` is a valid release source (§1). |
