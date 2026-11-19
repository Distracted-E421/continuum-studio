# Continuum Studio Agent Memory

## Project Context

AI Orchestration Platform for multi-agent control, monitoring, and verification.

**See `ecosystem.md` for:** dev preferences, language philosophy, Synapsix tooling.

**License:** SSPL-1.0

## Architecture

```
ui-iced/     # Desktop UI (Rust + iced 0.14, COSMIC styling)
android/     # Mobile app (Kotlin + Jetpack Compose)
core/        # Orchestration hub (Elixir/OTP)
crates/      # Shared Rust libraries
```

## Status

**Branch:** `iced-migration` (clean, 139 tests pass)

### Desktop UI (`ui-iced/`)

| Feature | Module |
|---------|--------|
| CLI Agents | presets, batch launch, dialog inbox |
| Orchestrator | decision engine, mode control, triage queue |
| Diagrams | Mermaid/D2 via `widgets/diagram.rs` |
| Offline mode | operation queue via `offline.rs` |
| Activity Feed | real-time events, filters |
| Task Queue | HTTP/WebSocket to Synapsix |

### Android (`android/`)

- **XR middleware overlay** for Samsung S23 Ultra + RayNeo 3 glasses (evolving beyond Dex/mirror)
- `ZonedGlassesLayout`: left=dialog content, center=see-through, right=options; entrance animations (v1.9.0+)
- `DialogControlPanel`: phone becomes input device in XR mode (numbered options, fixed keyboard, voice typing)
- **Agent Camera**: Capture images from phone camera and send directly to agents (Settings → Agent Camera)
  - `camera/AgentCameraClient.kt`: HTTP client for Synapsix/Cognix visual context API
  - `ui/camera/AgentCameraScreen.kt`: CameraX preview + capture + send flow
  - Connection indicators for both Synapsix and Cognix backends
- Widget Bay dashboard, Dialog Client (WS :8080)
- Multi-endpoint config with auto-fallback
- **OTA updates** via GitHub releases (`gh release create`); app checks releases for APK download
- Android Auto integration planned (`docs/ANDROID_AUTO_INTEGRATION_PLAN.md`)

### Core (`core/`)

- Elixir/OTP orchestration hub
- Agent Bridge (multi-provider AI)
- Version Registry, Workspace Tracker

## Synapsix Integration

| Component | Purpose |
|-----------|---------|
| `dialog_client.rs` | D-Bus to synapsix-dialog-daemon |
| `cli_agents_client.rs` | HTTP/WS to Synapsix API |
| `decision_engine.rs` | Auto-handling by orchestrator mode |
| `orchestrator_panel.rs` | Mode control, triage UI |

**D-Bus:** `sh.synapsix.Dialog` + `sh.synapsix.TerminalMonitor`

**Orchestrator Modes:** UserActive, UserDelegate, Spectator, Autonomous

## Build & Test

```bash
# Desktop
cd ui-iced && cargo build --release

# Android  
cd android && ./gradlew assembleDebug

# Core
cd core && mix deps.get && mix compile
```

## Integration Points

- **Synapsix Dialog:** WebSocket port 8080
- **Terminal Monitor:** Cursor terminal insights
- **Phosphor:** Screen capture via D-Bus
- **NeSy:** Verification bridge (Z3/SMT)

## Related Projects

- `~/synapsix` - Dialog daemon, terminal monitor, harnesses
- `~/phosphor` - Screen capture service

## Learned Workspace Facts

- Primary Continuum Studio Android deploy target is Samsung Galaxy S24 (Sep 2026; replaced S23 Ultra with broken display)

## Android dialog + audio pipeline (2026-11-17)

Hard-won knowledge from a full overhaul of the dialog page and speech pipeline.

### Build

- JDK is not on PATH: `export JAVA_HOME=/nix/store/1slz0vmmgsd7p6i4c0jaywkpw56wl2yg-openjdk-21.0.12+8` and put `$JAVA_HOME/bin` first. SDK is at `~/Android/Sdk` (`local.properties`).
- `./gradlew --offline` works for `compileDebugKotlin`, `testDebugUnitTest`, `assembleDebug`. JUnit is not in the offline cache; the first test run needs network.
- Unit tests are plain JUnit in `app/src/test`. 80 of them, all pure (no Robolectric).
- Always target `:app:` explicitly (`./gradlew --offline :app:assembleDebug`). A bare task name also configures `:tablet`, whose `androidx.room:2.7.2` is NOT in the offline cache, so the build dies on dependency resolution before compiling anything.

**`aapt2` cannot execute on this NixOS box (found 2026-11-18).** Google ships it as a
generically-linked ELF whose interpreter is `/lib64/ld-linux-x86-64.so.2`; here that path is a
symlink to `stub-ld` (musl placeholder), so every `process*Resources` task fails with
`AAPT2 Daemon startup failed` / "NixOS cannot run dynamically linked executables". Debug builds
appeared to work only because the resource step was still cached - the first `assembleRelease`
is what surfaced it. Fix is to point its interpreter at the real glibc:

```bash
A=/home/e421/.gradle/caches/9.9.1/transforms/*/transformed/aapt2-*/aapt2
chmod +w $A
/nix/store/3vs2fr2mazafcdwyza15bfhpmccx1k7z-patchelf-0.15.2/bin/patchelf \
  --set-interpreter /nix/store/r3hvhzl5fxhrgn0rfy5g7rda17702pj4-glibc-2.44-57/lib64/ld-linux-x86-64.so.2 $A
aapt2 version   # expect "Android Asset Packaging Tool (aapt) 2.20-"
```

This lives in the Gradle cache, so **a clean cache (or a new AGP version) breaks it again**.
Likewise `$ANDROID_HOME/build-tools/*/aapt` and `apksigner` have `#!/bin/bash` shebangs that do
not resolve here - invoke them as `bash <path>`; `aapt` itself is also a foreign binary, so read
version info from `app/build/outputs/apk/<variant>/output-metadata.json` or the merged manifest
under `app/build/intermediates/merged_manifests/` instead.

### Release / OTA

- Releases are **debug-signed** (no signing config in `build.gradle.kts`), so installs are interchangeable but cannot be published to Play. Keep using the **debug** APK as the release asset: every existing release carries the `CN=Android Debug` certificate (`cbdd6479...`), and switching to a release key would force an uninstall and lose settings.
- In-app OTA reads **GitHub** (`OtaUpdateManager`). The Forgejo API 404s for this repo (private, so unauthenticated `/api/v1/repos/datapunk/continuum-studio` is "target couldn't be found"; `git.continuumlogic.dev` returns 525), so the Gitea branch never fires — GitHub is the only working path and the repo is public.
- Asset must be named `continuum-<versionName>.apk`; versionCode must equal `major*10000+minor*100+patch` or every check reports an update.
- Verify a release really contains the change by unzipping and grepping the dex (`unzip -p x.apk 'classes*.dex' | strings | grep -c <Symbol>`). A build log saying success is not proof; one release shipped a round behind. Also confirm the version from `output-metadata.json`, not from a build log.
- `assembleRelease` produces `app-release-unsigned.apk` only (no `signingConfig` on the release build type), which makes it the wrong artifact to publish. Build `assembleDebug` for the asset.

### Audio pipeline invariants

- `AudioHub` owns **one** `DialogAudioPlayer`; `FallbackTts` owns **one** `TextToSpeech`. `DialogTTSHelper` is constructed by three surfaces (ViewModel, notification service, AutoReplyService) — never give it per-instance engines. A prior commit claimed one TTS engine while three existed.
- Three OkHttp clients exist on purpose: WebSocket (`readTimeout(0)`, correct for a quiet socket), requests (15/20/20), uploads (20/120/120). Do not make HTTP calls on the WebSocket client — that inherited an infinite timeout and answers could hang forever.
- `DialogAudioPlayer.playScript` is **producer/consumer with `PREFETCH_AHEAD = 2`**, so synthesis overlaps playback. A sequential generate→play→wait loop (the original design) put a full generation stall at every segment boundary; measured 1.6s generate vs 3.7s play made that audible as choppiness. **This must never go back to zero lookahead.**
- **"Not playing" is not "finished".** `awaitSegmentFinish` requires the position to reach the clip duration or the session to report ENDED, with `START_GRACE_MS`/`LOAD_GRACE_MS` windows and `MAX_SEGMENT_PLAY_MS` as a ceiling. A player reports not-playing while starting, while buffering, and while a media session loads the next item — treating any of those as completion truncated segments mid-word and started the next over the top. This was reported by the user as "jumps over itself, cutting each section off" and is the single most user-visible bug found.
- Synthesis is cancelled via an `invokeOnCompletion` hook on the Job; without it, stop/skip left OkHttp calls running, burning quota and caching unheard audio.
- Clips contain **no** leading/trailing silence (verified with silencedetect), so the inter-segment `delay()` is the *entire* pause heard. Pauses are 120-320ms; the original 240-500ms read as 12.6% silence and sounded choppy.
- Sentences are **chunked to ~180 chars** (`CHUNK_TARGET_CHARS`), not one segment per sentence: per-sentence segments meant one HTTP request each (12 for a typical dialog). List items join with ". " so grouping does not create a run-on. Long single sentences split at word boundaries (`CHUNK_MAX_CHARS` 320).

### EasyVoice API (measured against the live service)

- **It does not honour SSML.** `<break time="3s"/>` returns 3.0s of the word being spoken; `<speak>` wrappers make clips *longer*. `z0` empty input is HTTP 400. Pauses must be silence between segments.
- Text-level levers that work: punctuation (a full stop ≈ +0.3s), blank lines (≈ +1.15s), and `speed`. Ellipses and em-dashes do nothing.
- Voices verified working: `af_heart`, `af_bella`, `af_nicole`, `am_fenrir`, `am_michael`, `bf_emma`, `bm_fable`.
- Audio is cached on disk keyed by `v<CACHE_SCHEMA_VERSION>|voice|speed|spokenText`. **Bump `CACHE_SCHEMA_VERSION` whenever the dictionary or compiler changes**, or the fix is inaudible for anything already generated.

### Judging pronunciation without a device

- `tools/check-pronunciation.sh` synthesizes a phrase, transcribes it with `whisper-cli`, and compares against the plain spelling. Needs `WHISPER_CLI` (nix: `whisper-cpp`) and `~/.cache/whisper/ggml-base.en.bin`.
- Whisper is a language model and **cannot spell invented names**: "Synapsix" always transcribes as "Synapse 6" whatever the audio says. Use the controls ("refrigerator", "obsidian" transcribe exactly) to know the tool is working, and judge project names by *relative* signals: does the respelled clip differ and get longer?
- Entries verified this way: `continuum`→"con-tin-yoo-um", `nixos`→"nicks-oh-ess", `phosphor`→"foss for", `forgejo`→"forge joe" (plain "Forgejo" gave "ForZia"/"Furtier").

### Daemon contracts (checked against a live daemon on :8080)

- `/api/answer` returns **HTTP 200 with `success:false`** for logical failures, so HTTP status says nothing about retryability. Stale-dialog messages: "No active dialog", "Dialog not found or not active", "Dialog not found or already responded" — all mean "gone", not "failed" (`String.isStaleDialogError()`).
- History uses `answered_at` (not `completed_at`); the app read the wrong name and silently showed no timestamps. `options` is never sent.
- WebSocket frames are a flat object tagged `type`: `initial`, `NewDialog`, `DialogCompleted`, `QueueUpdate`, `HoldModeChanged`. There is **no HTTP POST that creates dialogs** — creation goes over D-Bus, so you cannot trigger one with curl.
- `DialogContractTest` pins these using payloads captured verbatim from the daemon.

### State rules that must not regress

- `DialogStateMerge.onFetched` clears draft input only when the dialog *identity* changes. Otherwise a comment typed for one dialog gets submitted against the next.
- `readDialogIds` in `DialogViewModel` survives a null `activeDialog`, so a reconnect does not restart a read from the top.
- Answering stops playback immediately rather than waiting for server confirmation.

### Dialog audio ordering (owner decision)

- Prompt first, then options, even though a real dialog is ~21s and options start ~17s in. Do not reorder. The escape hatch is the "Options" button in the audio strip (`skipToOptions`), which restarts at the first OPTION segment without synthesizing the skipped ones.

### Audio focus: OVERLAP is the owner's decision (2026-11-18)

**Owner requirement: dialog audio must not break playback in another app** (Vivaldi named
explicitly). The chosen behaviour is **OVERLAP** - request *no* audio focus at all, so the other
app is never told the dialog started and cannot be left paused, ducked or broken. `DUCK` and
`PAUSE` exist in `FocusPolicy` but are opt-in with their cost stated in the UI; overlapped is the
fail-safe default and what an unreadable preference parses to.

Three real bugs were behind "audio breaks other apps", all now fixed and pinned by
`FocusPolicyTest` (9 tests) + `AudioPrefsKeysTest`:

- **The two engines disagreed.** Local `MediaPlayer` asked `GAIN_TRANSIENT_MAY_DUCK` for
  `FocusPolicy.DUCK`/`PAUSE`; `DialogMediaService`'s ExoPlayer was hardcoded
  `handleAudioFocus = false`, so the car path played at full volume over music while the phone
  path ducked. Both now derive from `FocusPolicy` (`DialogMediaService.setHandleAudioFocus`,
  reachable via `MediaSessionBridge.applyFocusPolicy`).
- **`hasFocus` was never reset on loss**, so after any loss every later segment skipped
  `requestFocus()` and played unfocused - a silent mid-dialog degradation with no log line.
- **Every loss called `pause()`**, the same call as the user's own pause, so one nav prompt ended
  the read permanently. Loss is now a *hold* (`heldByFocusLoss`, resumed on GAIN); a user pause is
  never auto-undone.

Under OVERLAP `FocusResponder` returns `IGNORE` for every change - acting on an event we never
participated in would be the bug.

**Do not reintroduce blanket appop writes.** `clearFocusOverrides` used to write `default` to six
packages including Vivaldi, clobbering whatever Sound Assistant had set. Prior modes are now
recorded in SharedPreferences (`multisound_prior_modes`) before the first change and restored
exactly; an `UNSET` op is `cmd appops reset`, not set to default. `applyCarProfile` defaults to
`DIALOG_COMPETITORS` (Spotify, Audible) rather than every media app, and the UI labels Vivaldi as
deliberately untouched.

**Do not block the main thread in the diagnostics path** (2026-11-18). `probePlayback` did
`MediaPlayer.prepare()` + `CountDownLatch.await(6s)` on whichever thread called it, and the caller
was `rememberCoroutineScope().launch` - i.e. Main. The screen froze for up to six seconds and felt
laggy afterwards. It is `suspend` and moves itself to `Dispatchers.IO`, so a caller cannot get it
wrong; the report file write went there too. Anything that touches disk, a `MediaPlayer`, or
blocks must not run on a Compose scope's default dispatcher.

**A share sheet is not delivery.** 1.19.50 described its report as a way to send diagnostics; there
was no upload and no endpoint, and `shareReport` returned `Unit`, so a chooser with no suitable
target failed completely silently. Reports are now shown in-app, written to a file, and the status
line states which happened. There is a direct **Copy to clipboard** button because selecting text
one-handed in a car is unreasonable.

Do **not** route free text through Synapsix `/api/action` with `action: "shell"` - it is the only
daemon endpoint that could carry a payload and it executes arbitrary host commands. Automatic
report upload needs a real endpoint, designed deliberately.

### Probe bridge and incident recording (2026-11-18)

**Diagnostics must not require the owner to be watching.** Six releases were spent fixing
car audio from descriptions. `IncidentRecorder` now writes an AudioReport + findings on
every dialog read, so the state at the moment of failure is already on disk. Best-effort,
own daemon thread, all failures swallowed (deliberate): a recorder that can delay speech
is worse than none. Bounded at 40 files, oldest first; `prune` only touches `.txt` so a
future export format is never silently deleted.

**`android.util.Log` and `org.json` are stubs in JVM unit tests.** Both throw `RuntimeException:
not mocked`. This is why `ProbeServer` takes an injected log sink and `ProbeJson` is
hand-written - without that, the auth/parsing paths of a *network-exposed* component would
be untestable off-device. Do not reintroduce either dependency into those classes.

**A loopback-only listener cannot be reached from outside the phone.** The probe bridge
shipped with `127.0.0.1` binding and then needed `adb forward` to use, which needs wireless
debugging - unusable in the exact situation it was built for (owner on mobile data, no
wireless ADB, Shizuku down). The owner pasted a probe token before this was realised; tokens
are per-session and in-memory so nothing was exposed, but do not repeat a design where the
delivery path is unreachable by the only person who needs it.

**`MediaSessionManager.getActiveSessions` needs no Shizuku** - only the
`NotificationListenerService` permission the app already holds for `NowPlayingService`. This
is the practical replacement for `dumpsys media_session` when Shizuku is unavailable, and it
answers the decisive car question: if another app is PLAYING while our dialog is silent, our
audio path is broken; if nothing is playing, the phone is not routing media anywhere and the
fault is downstream. Requires the user to enable the Continuum notification listener in
system settings.

**Head unit is not addressable from the phone.** It is a separate computer behind the USB
link; Android Auto is a projection protocol. No phone API reads or sets the car's source or
volume. `android/docs/HEAD_UNIT_VISIBILITY.md` records the four layers and what is reachable.
Do not promise more than that to the owner.

**Probe server is off unless started, loopback by default, token for everything but `ping`,
and the `dumpsys` command set is an enum** (`ProbeCommand`) - never a caller-supplied string,
because a network-reachable run-a-command endpoint is RCE on the owner's phone (the same
reason `/api/action`'s `shell` action was refused). A test asserts every command is read-only
and starts with `dumpsys`.

**`UI_MODE_TYPE_CAR` is unreliable** (reported NORMAL while projecting to a Subaru) and
inferring projection from audio state was worse - the media session only exists during a read,
so a layout decision taken before one always said "not projecting". `CarProjection` asks the
car framework's connection type and falls back to UiMode, and the result must not be cached
in `remember`.

### Credential exposure and a vacuous test (2026-11-18)

**The Cloudflare Access client secret was in cloud backup.** It lives in DataStore
(`settings` and `app_settings`), `allowBackup` is true, and the rules previously excluded
only diagnostics - so the credential and the endpoint list were replicated to the user's
Google backup and persisted there after uninstall. Both DataStores are now excluded from
cloud backup *and* device transfer in both rule files (only one applies per Android
version). `offline_queue` and `dialog_history` are deliberately NOT excluded: user work
where a migration loss is real data loss.

**Mutation-test guard tests, or they lie.** The first `BackupRulesCoverCredentialsTest`
asserted `contains()` over the whole rules file, so the *documentation comment* mentioning
`datastore/settings.preferences_pb` satisfied it - deleting the actual `<exclude>` still
passed. Rewritten to parse only `<exclude>` lines, then re-mutated to confirm it fails.
This is the second "protection that reads as protection" bug found the same day (the other
was the inert checksum), so treat any guard as unverified until a mutation kills it. Note
Gradle needs `--rerun-tasks` for a mutation to be observed at all.

Guards verified this way on 2026-11-18 (mutate, observe the named test fail, restore):

| Guard | Mutation | Tests that killed it |
| --- | --- | --- |
| `FocusResponder` OVERLAP | return `HOLD_FOR_FOCUS` instead of `IGNORE` | `overlap ignores every focus change` |
| `SegmentEnd.isFinished` | remove the `heldByFocus` early return | `held by another app is never an ending`, `a hold defers even a reached end` |
| `ProbeAuthorizer` | fail open when no token is configured | `a data route is refused when no token is configured` (unit **and** socket test) |
| backup rules | delete a real `<exclude>` | `every credential DataStore is excluded from cloud backup` |

Still plaintext at rest; Keystore-backed storage is a deliberate follow-up. Audited and
clean: the secret never reaches a log line, probe response, or incident record - only
outbound Cloudflare headers.

### Update integrity was inert, and two audit findings (2026-11-18)

**`UpdateDownloader` never verified anything.** It computed a SHA-256 only `if
info.sha256 != null`, and *every* call site passed `null` - so an app holding
`REQUEST_INSTALL_PACKAGES` installed whatever it downloaded, unverified. The check existing
in the code is what made it dangerous: it read as protection while doing nothing. Now:

- `GithubAsset.digest` carries GitHub's `sha256:<hex>`; `OtaUpdateManager.parseDigest`
  (on the companion, so it is testable without a `Context`) strips the prefix and requires
  exactly 64 hex characters. A malformed value means "no checksum", not "compare against
  nonsense" - the latter fails every download and looks identical to a corrupt asset.
- `UpdateDownloader` **requires** a checksum and refuses to install without one.
- The Gitea path still has none available, so it fails closed. Verified end to end: the
  published `v1.19.60` asset's digest matches the local `sha256sum` exactly.

**`MediaBootReceiver` was an exported no-op.** `exported="true"`, no permission, filtered
on `BOOT_COMPLETED`, and doing nothing since 1.19.49 - so any app could send it that
intent. Harmless that day, but latent liability with zero benefit; deleted rather than
left. When auditing, check `exported="true"` components for what they would do if
invoked by a stranger, not just what they do on the happy path.

**A dozen unresolved references in one file means the file's structure is broken.** My
edit left an unterminated `/**`, swallowing the rest of `OtaUpdateManager`; the compiler
reported unrelated "unresolved reference" errors far down the file and I chased those
first. Check comment and brace balance before believing the symbol errors.

**Diagnostics must be excluded from cloud backup.** `allowBackup` is true and the rules
were the untouched templates, so incident records (device names, audio routing, dialog
titles) were being uploaded to Google's cloud backup by a background process. Both
`data_extraction_rules.xml` and `backup_rules.xml` now exclude `incidents/` and `reports/`;
`OfflineViewModel`'s queue file is deliberately NOT excluded because it is user work.
Verify with a byte search for the resource name in the APK, not a text grep - binary XML
keeps strings in a pool and the first attempt gave a false negative.

**The media session must not outlive a read (found 2026-11-18 in a Subaru).** Reported symptom
was "no audio in the car from *any* app". Continuum Studio was observed highlighted in the Android
Auto app bar with no dialog present. Cause: `DialogMediaService` started from `BOOT_COMPLETED` and
called `startForeground` in `onCreate`, and `DialogTTSHelper` connected the session in its
`init` - so the app was a registered AA media source for the whole uptime, holding the head
unit's channel while playing nothing, and usually with dialog reading switched off. A head unit
routed to a silent source is indistinguishable from "the car has no audio".

Rules, encoded in tested `SessionLifetime` (7 tests) - none of this is observable without a car:

- nothing starts at boot; the boot receiver is kept as the documented owner of the intent and
  does nothing
- connecting is **not** done in the helper's `init`; it happens in `ensureSessionForRead`, when a
  dialog is about to be spoken
- `playScript` is called from the connect callback, so the first segment does not leak out of the
  phone speaker while the handshake is in flight
- `releaseSessionIfIdle` disconnects and stops the service when the read finishes
- `SessionLifetime` tracks **"we asked for it"**, not "it connected". A handshake that never
  resolves must still be releasable, or the service keeps running and holds the channel.

**Do not put a focus probe in a diagnostics screen without abandoning it.** The shipped
1.19.45 `AudioDiagnosticsScreen` called `requestAudioFocus(...)` and `abandonAudioFocus` **zero
times** (verified with `git show 37e3741:...`), so opening the screen - the natural thing to do
when car audio misbehaves - made Continuum hold focus for the rest of the process, silencing
other apps. It now uses a real `AudioFocusRequest`, abandons it immediately, and reports whether
the media session is connected or released.

**A focus hold is NOT a finished segment** (this was a bug the focus change itself introduced,
found by self-review the same session). While held, `playingNow` is false and the position is
frozen - exactly the shape of the pre-existing "unknown duration and it stopped, so it ended"
rule. The first phone call mid-dialog would have ended the read. Three consequences, all now
encoded in pure `SegmentEnd` (12 tests) + `MAX_HOLD_MS`:

- `SegmentEnd.isFinished` returns **false** whenever `heldByFocus`, *including* when the position
  has reached the duration, because the position is stale during a hold and advancing the script
  then drops audio. On resume the position is re-read and the normal check fires. An explicit
  `STATE_ENDED` still wins, being the player's own assertion rather than an inference.
- The per-segment deadline is **suspended** while held (otherwise a call longer than
  `MAX_SEGMENT_PLAY_MS` logs "moving on" and starts the next segment over a merely-paused clip),
  and the hold gets its own `MAX_HOLD_MS` (5 min) so an unrecoverable loss cannot hang the read
  silently.
- Do not put "has this finished" back inline in the polling loop. It has now been wrong three
  times (during start-up, during buffering, during a hold) and the previous two were only
  findable by ear in a car.

**Three engines, three attribute sites** - keep them all `USAGE_MEDIA` +
`CONTENT_TYPE_SPEECH`: `DialogAudioPlayer.playFileLocally`, `DialogMediaService.audioAttributes()`,
and `FallbackTts` (which had *none*, so the on-device voice used the TextToSpeech default of
`USAGE_ASSISTANT` - the channel AA closes when STT ends, i.e. inaudible exactly when the fallback
is needed).

`AudioDiagnosticsScreen`'s `requestAudioFocus(null, stream, gain)` probe returned FAILED on modern
Android (null listener), reporting "not grantable" on healthy devices. Use a real
`AudioFocusRequest` and abandon it, as it now does.

**Not verified on a device.** No wireless ADB to the S24 was available; everything above is
verified by compile + unit test + dex inspection (`strings` on `classes*.dex` for
`audio_focus_policy`, `DIALOG_COMPETITORS`, `multisound_prior_modes`, `HOLD_FOR_FOCUS`). Whether
Samsung's framework MultiSound setting is *also* required for true simultaneous mixing is
unverified - OVERLAP plus `multi_audio_focus_enabled` is the intended combination.
