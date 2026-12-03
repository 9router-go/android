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
| Tests | JUnit 4.13.2 + Robolectric 4.13 | 30 suites, JVM only |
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

./gradlew :app:testDebugUnitTest      # the gate: 30 suites
./gradlew :app:assembleDebug          # APK at app/build/outputs/apk/debug/
./gradlew :app:compileDebugKotlin     # fastest syntax/type check
```

`local.properties` with `sdk.dir=` is required and gitignored. CI does not need
it — the workflow points at the runner's SDK.

## 4. Golden rules

### 4.1 Executable binaries

Android will not `exec()` a file from the app's data directory. Since API 29 the
app home is write-xor-execute, and a process started from there dies with
`EACCES` (`error=13`). The **only** directory an app may execute from is
`applicationInfo.nativeLibraryDir`, populated by the installer from
`jniLibs/<abi>/`.

- **MUST** ship every executable as `jniLibs/arm64-v8a/lib<name>.so`.
- **MUST NOT** stage a binary under `filesDir`, the data dir, or external
  storage and expect it to run. `GatewayBinaryUpdater` did exactly that and was
  removed; do not reintroduce it.
- **MUST NOT** raise `targetSdk` to 29+ without re-verifying the start path on a
  device. It was 28 because in-place gateway updates needed to exec from the
  data dir; that updater is gone, so the value is now vestigial rather than
  load-bearing — but raising it is a device-verified decision, not a cleanup.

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
- `NATIVE_LIB_DIR` is how the gateway learns where to look. `GatewayLaunch.env`
  sets it; do not drop it.

### 4.4 Fragment lifecycle

- **MUST** launch anything that touches a view or `requireContext()` on
  `viewLifecycleOwner.lifecycleScope`, and **MUST** return early when
  `view == null`. `lifecycleScope` outlives the view; a tab switch during a
  request otherwise reaches a detached fragment and closes the app.
- **MUST NOT** block the main thread in `onDestroy`. `stopGateway` waits for the
  child to drain; run it on a thread, or Android kills the service for ANR on
  top of whatever the drain was protecting.

### 4.5 Credentials

- **MUST** redact before a log leaves the app. The gateway logs request URLs and
  some providers carry a live key in the query string. `LogRedactor` is wired
  into both export paths; a new export path needs it too.
- **MUST** keep `allowBackup="false"`. The data directory holds provider
  credentials.
- **MUST NOT** log a token, password or API key, at any level.

### 4.6 Origins and assets

- **MUST NOT** load anything from a third-party origin — no font CDN, no script
  tag, no analytics. The dashboard is served by the gateway on loopback.
- **MUST** keep the WebView's cleartext allowance scoped to loopback. A wider
  `network_security_config` is a downgrade.

### 4.7 Scope

- **MUST NOT** build a second implementation of a dashboard feature. The
  dashboard already has it; the app links to it.
- The selling/rental surface (tenants, instances-for-sale) is **out of scope**.
  `InstanceRegistry` is not that — it is the gateway process record read by
  `GatewayService`, and it stays.

### 4.8 Releases and signing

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
| `GatewayService.kt` | foreground service, owns the child | restart/stop races | device: restart keeps a live PID |
| `GatewayBinary.kt` | resolves the executable | must return the installer copy only | never reintroduce a staged path |
| `app/build.gradle` | SDK levels, jniLibs packaging | `targetSdk` and `useLegacyPackaging` are load-bearing | see §4.1 |
| `scripts/fetch-gateway.sh` | version resolution | must resolve, not pin | run it, read `gateway-version.txt` |
| `app/src/main/java/go/ninerouter/InAppUpdater.kt` | the app's own update feed | `REPO` is this repo, `parseReleases` must still find the APK, `sha256For` is keyed by the exact asset name | 30 tests in `UpdateLogicTest`; see §4.8 |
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
| Two release APKs cannot install over each other | they were signed with **different debug keystores** — `INSTALL_FAILED_UPDATE_INCOMPATIBLE`. Both channels must come from the shared keystore (§4.8). |
| An in-app update says "release reports no android-arm64 asset" | `parseReleases` filters on a name token that no longer exists. The APK is `9router-go.apk`; match the `.apk` suffix (§4.8). |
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
- **A changed assertion is a question, not an answer.** If a test is edited to
  match new behaviour, say which contract changed and why.

## 8. Definition of done

1. `./gradlew :app:testDebugUnitTest` passes.
2. `./gradlew :app:assembleDebug` produces an APK, and `unzip -l` shows every
   expected `lib/arm64-v8a/*.so`.
3. Anything that starts a process, writes a file, or renders a WebView was
   checked **on a device**. The target is a Redmi 4 (`santoni`), Android 10,
   API 29, non-root.
4. The crash buffer is empty after the exercise:
   `adb shell logcat -d -b crash | grep go.ninerouter.app`.
5. CI is green (`Build and test` on `main`).

## 9. Known debt

| Item | Why it is still there |
| --- | --- |
| `TunnelRunner`, `TunnelRegistry`, `TunnelTokenConfig` | unreferenced since tunnels moved to the gateway API. Dead, not removed. |
| `assets/webui/index.html` | the Tenants page, unreferenced by any code. Dead, and it is the out-of-scope selling surface. |
| tenant strings in `values/strings.xml` | orphaned; no layout or code reads them. |
| `targetSdk 28` | see §4.1 — vestigial but not free to change. |
| Release obligations live only in the workflow | signing, checksum, publish and asset prune are shell in `.github/workflows/release.yml`, nothing in Gradle. `./gradlew assembleRelease` alone produces none of them, so a local release build can silently omit a step the workflow performs. |
| Channel switch on a device needs `-d` | `versionCode` is one sequence across channels, so `exp → stable` is a genuine downgrade the installer refuses by default. Android's behaviour, not a bug — but it means the two channels are not freely switchable. |
| `openwrt` tags overlap the gateway's | `9router-go/openwrt` publishes under the same tags as `luqman-v1/9router-go` without carrying the Android binary. Only `luqman-v1` is a valid release source (§1). |
