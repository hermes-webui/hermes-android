# Hermes-Android Architecture

## Goals

- Host Hermes WebUI or the official Hermes Webapp as the primary UX surface.
- Treat the official Hermes Dashboard link as a WebUI-owned secondary surface.
- Add native Android affordances around security, integration, and reliability.
- Preserve clean boundaries so native enhancements can scale incrementally.

## Layered design

- `core/`: security policy primitives (`UrlPolicy`, `UrlOrigins`, and the context-specific `WebTrustPolicy`)
- `data/`: local encrypted settings, persistence, and Hermes API client
- `domain/`: intent parsing and validation rules
- `notification/`: scoped WebUI notification bridge plus Android notification presentation/tap routing
- `background/`: foreground services plus activity-facing lifecycle/service coordination
- `server/`: startup preflight and multi-server validation/switch orchestration
- `update/`: app-update checking, alerting, Play flow launch, and GitHub APK download handling
- `webview/`: shared WebView configuration helpers
- `ui/`: ViewModel state and Compose screens
- `MainActivity`: Android platform boundary (WebView host, intents, activity contract, Custom Tabs dashboard handoff)

## Coordinator map

`ui/onboarding/WelcomeScreen` is the first-run welcome guide: a five-page Compose
pager (what the app is, the WebUI vs official Webapp choice, copy-the-setup-prompt,
reaching Hermes away from home with Tailscale and alternatives, and a short
checklist). `WelcomeGate` decides, without Android types, who sees it: only a brand-new
user (no server configured, not seen before) who opened the app normally. A deep link
or share launch, such as the `hermes://app/settings` recovery link, is never
interrupted, and an existing configured user is recorded as having seen it. The seen
flag lives in `SettingsRepository` (`hasSeenWelcomeGuide`/`markWelcomeGuideSeen`), and
Settings reopens the guide through `WelcomeGuideEntry`. External pages come from the
fixed `WelcomeLinks` list and open in the browser only; the guide makes no network
request and adds no JavaScript bridge or permission.

`ServerSetupHelp` presents guided Hermes-chat setup prompts on first run and in
an expandable Servers help panel. The two static `res/raw/setup_*_prompt.txt`
payloads are copied to Android's clipboard with explicit success/failure feedback;
they never run code or interpolate server URLs/credentials. README copy blocks
must match the packaged prompts. Host installation and phone-side reachability
remain external steps, not behavior proven by clipboard/UI tests.

Production Play publication also commits the reviewed English description text
from `store/google-play/en-US/` through the Publisher API, preserving title/video.
A fresh-edit readback verifies the descriptions and the production track's exact
version code, completed status and English release notes. F-Droid's `fastlane`
text remains separate; API verification is not proof of public storefront
propagation. Retries use the publishing workflow's verifier while retaining the
reviewed release commit's listing text.

Recent cleanup keeps `MainActivity` as the Android boundary while moving clustered responsibilities into small helpers:

- `HermesNotificationBridgeCoordinator`: receives document-start WebUI notification bridge messages, tracks Android notification permission replies, and rejects untrusted origins.
- `HermesClipboardBridgeCoordinator` + `HermesWebView` (Issue #180): image paste. A document-start shim wraps `navigator.clipboard.read()` and, only after the page's own call rejects with `NotAllowedError`/`SecurityError` and the page has transient user activation, asks the host over a scoped `WebMessageListener` (main frame of the configured Hermes route only, no `addJavascriptInterface`) for the clipboard's bounded raster images and text. `HermesWebView` advertises image MIME types to the IME on the configured route so Gboard can commit images; `MainActivity` reads the content URI (8 MB cap, off the main thread) and re-checks trust before dispatching a synthetic `paste` event carrying a `File` on the focused element. SVG and other types are never accepted.
- `HermesNotificationPresenter`: renders Android-backed WebUI notifications and parses trusted notification-tap intents back into WebView navigation.
- `HermesNotificationSlot` owns one untagged tray ID shared by the presenter
  and reconnect foreground service. It selects a pending approval first, then
  the latest browser message, active monitoring status, or the quiet open-app
  shortcut. The shortcut is eligible only while the configured activity is
  visible and **Notifications > While open or working** is enabled; stopping
  the activity removes only that fallback. Notification controls also link to
  Android's app notification settings without duplicating OS permission state.
  Foreground promotion, updates, detach/teardown, dismiss and reply results
  use the reply-action lock. Teardown detaches rather than removing the shared
  notification, then restores the unread message or visible-app fallback.
  Per-message delete/tap tokens fence stale dismissals, and server changes
  clear unread content. On process restart the slot reconciles Android's retained
  message only for the configured server, strips dead inline actions and keeps
  unread text; expired actions report unavailable without replacing newer alerts.
  Terminal stream results replace older unread messages and survive teardown.
  Passive stream status does not repeatedly repost an unread message.
  Alerts received during approval remain read-only rather than restoring Reply
  without fresh idle-session evidence. A reply-eligible browser alert uses a compact Settings
  cogwheel with a speech label; other states keep the Settings text.
  Android owns final action rendering. This adds no idle service, persistent
  chat history, process-survival guarantee, or new Webapp reply protocol.
  Update/download and opt-in debug-log notifications remain separate.
- `HermesNotificationReplyReceiver` accepts explicit, non-exported Android
  RemoteInput broadcasts. The notification facade supplies only an idle WebUI
  session ID/profile, gated positively by WebUI markers and negatively by the
  official Webapp marker. The presenter matches that ID to a trusted notification
  route before issuing an opaque single-use action. Bounded in-memory actions
  expire after 30 minutes and are revoked across server selection changes and
  activity finish/process death. The receiver rechecks encrypted selected-server
  settings before sending; requests use URL-scoped WebView cookies, preserve
  encoded mount prefixes and session IDs, never follow redirects or auto-resend,
  and have an eight-second transport deadline. Only a matching session/stream
  admission is reported as accepted (not as a completed agent response).
  Gateway/server failures and request timeouts leave delivery unconfirmed,
  because the upstream turn might already have started. Every replacement
  notification, including one without Reply, revokes its previous action;
  replacement and result posting share the same lock to fence delayed results. Native
  SSE/approval behavior and the official Webapp gateway protocol are unchanged;
  direct reply depends on the WebUI browser alert, not a new gateway adapter.
- `HermesAppUpdateCoordinator`: owns automatic/manual app-update checks, channel-specific update notifications, Play update launch, and GitHub APK download intents.
- About and Updates are adjacent at the bottom of native Settings. A current
  GitHub result carries release metadata without offering an APK; the public
  latest-GitHub-notes link is shared by all build types and separate from the
  channel-specific update provider. F-Droid and debug still have no updater.
- `HermesServerProfileCoordinator`: owns startup preflight plus add/edit/delete/switch validation and confirmation flows for Hermes server profiles.
- `HermesForegroundServiceCoordinator`: owns reconnect/debug foreground-service lifecycle sync so `onResume`, `onStop`, and settings toggles do not each duplicate service promotion/teardown rules.
- `HermesWebViewConfigurator`: centralizes shared main/popup WebView hardening and settings setup.
- `MainActivity` handles HTTP Basic challenges from the configured server with a native username/password prompt. The challenge host must exactly match the configured server host; unrelated hosts are canceled. The app does not remember prompt credentials (see Reverse-proxy authentication).
- `HermesWebViewDownloadListener`: hands allowlisted WebView downloads to Android DownloadManager with session cookies and the WebView user agent. AndroidX WebKit's RFC-compatible filename parser honors `filename*` over `filename` and preserves server-provided extensions even with generic MIME types. Explicit image downloads also retain filenames from inline preview headers; filenames cannot introduce nested destination paths. On Android 10+ downloads land in the shared `Download` folder so they appear in Files > Downloads; Android 8/9 keep the app-specific `Download` folder because shared storage would need `WRITE_EXTERNAL_STORAGE`. Emulator regression tests exercise the production listener and downloaded bytes for both chat and Files endpoints.

Selected-server persistence reconciles a missing or dangling active profile ID
against the normalized configured URL. A valid active profile takes precedence
over stale `server_url` state. Adding a row for the configured URL makes it
Current when nothing else is active. Current-profile edits update settings:
cosmetic URL changes and renames do not reload, same-origin mount changes load
the edited URL without clearing session data, and origin/port changes perform
the full session-clearing switch. URL credentials are case-sensitive when
matching profiles or deciding whether an edit needs a reload. Manual URL saves
also refresh the Settings profile markers.

WebUI `/api/media`, `/api/file/raw` and `/api/escape/file/raw` previews
(including under configured or redirected mount prefixes) may open in the main WebView to
retain WebView authentication, but are not saved as the last workspace route
or restored from old stored state. Normal Back uses WebView history; without
history, Back and Current-server reconnect use the last eligible route or the
configured server. Back from the workspace skips older preview entries to avoid
a recovery loop. Official Webapp Back cannot cross an intervening document
even if the workspace URL on each side is identical. For an unknown mount,
recovery conservatively identifies these exact endpoint suffixes with a nonempty
`path` query parameter; another same-origin application using that shape may
also have its route skipped. This restriction does not change navigation or origin trust.

Server profiles persist a manual `serverType` override and a separate
`detectedServerType`. Missing/unknown overrides mean Automatic. Additive migrations
14/15 leave legacy JSON intact and preserve explicit manual choices. Main-frame
page-finish and Settings-open probes read only the configured route's runtime
markers (`__HERMES_UI_SURFACE__ === 'webapp'` or
`__HERMES_WEBUI_BUNDLE_VERSION__`); unknown/login pages never guess a type or
erase a previously detected badge. Bounded retries cover delayed initialization.
Exact-origin script guards plus document-generation/configured-server checks
fence asynchronous results after navigation or a server switch. Detection records
the current server as a profile if none exists, without reloading or switching.
URL edits clear detected metadata; manual overrides take display precedence.
Blue Agent/gold WebUI badges never affect permissions, trust, or launcher choice.
Name/type edits with an unchanged URL do not probe or reload the server.

`LauncherIconManager` selects between stable `WebUiLauncher` and `AgentLauncher`
activity aliases. PackageManager component state is the sole persistence source:
API 33+ changes the aliases atomically; earlier Android enables the replacement
before disabling the previous entry. Both target the permanently enabled
`MainActivity`, which retains share and recovery/session deep-link filters.
The WebUI alias is enabled by default, both preserve the channel-specific app
label, and the launcher choice is independent of server profiles. Launcher
cache/pinned-shortcut refresh timing is outside the app's control.

Voice capture, wake detection, STT, TTS, and re-arm behavior remain WebUI-owned.
`VoiceCaptureLifecycleGate` denies new requests while not resumed; pending
trusted RECORD_AUDIO results can be granted while started before resume.
Android dispatches the proposed `hermes-app-foreground` host signal, suppressing
pause notification while its permission prompt is pending. Current WebUI does
not consume it, so existing capture/playback shutdown, cancellation of listening
restarts, and explicit re-arm remain upstream work tracked by
[PR #120](https://github.com/hermes-webui/hermes-android/pull/120).
Gesture-free playback applies only to the configured WebUI route. Permitted
non-WebUI main-frame navigation tightens the setting before commit; commit and
finish callbacks re-check the actual document URL. Externalized or blocked
links and subframes do not change the loaded WebUI's permission. Popups retain
the gesture requirement, and Android adds no microphone service or native TTS.

Background session monitoring derives the session ID from the final
`/session/{id}` path segments of a trusted WebUI URL, including deployments
under a mount prefix. URL segments are split before decoding so IDs round-trip
through deep links without losing encoded slashes, plus signs, or literal
percent escapes. Root, Settings, and incomplete session routes do not trigger
session monitoring; the legacy dashboard `/{id}` shape is not a WebUI session
route, and dashboard pages remain browser-owned Custom Tab surfaces.

The foreground-service coordinator compares the complete requested monitor
state so reconnect-to-session transitions, session changes, cookies, and
lock-screen privacy updates refresh an already-running service. Stream
generations prevent canceled blocking reads from stopping or publishing over a
replacement monitor. Approval generations reject retained actions for another
session/request and prevent delayed HTTP replies from replacing newer
notification state. Emulator instrumentation exercises actual service startup,
authenticated loopback SSE, Android notification PendingIntents, and peer-observed
socket closure on resume; it does not substitute for upstream WebUI or OEM
compatibility checks.

The viewport polyfill writes root CSS variables, baseline rules, and retained
repair constraints only when their values change. Its DOM observer still
responds to WebUI updates (including changed styles on repaired panels),
resize, and keyboard changes without its own writes causing continuous scans
while the page is idle. Changes during the scan throttle window are deferred,
not dropped.

## Runtime flow

The official Hermes Agent Webapp (v0.22.6+) is an alternative primary server,
not the secondary Dashboard. It uses the same configured-origin trust,
encrypted server profiles, WebView cookie store, picker/download listeners,
microphone gate, viewport repair, and notification facade. Its public
`/api/status` is compatible with readiness probing; the root fallback also
recognizes the explicit `window.__HERMES_UI_SURFACE__="webapp"` bootstrap
instead of accepting a generic "Hermes" title. OAuth/proxy return completion
accepts that marker with the renderer root, not a sign-in page. The root need
not have hydrated yet: Webapp boot can finish asynchronously after page load.

Android Back probes the current trusted document at execution time and opens
native Settings directly for the official workspace. The callback is fenced
against URL/server changes. Closing Settings leaves the same WebView mounted,
including its sessionStorage and running workspace. Other frontends keep
history-first Back behavior. WebUI's Enter interception, sidebar cloning,
Clarify focus handling, workspace-button recovery, and selector-specific
viewport CSS do not control the official renderer. Generic viewport-height
repair and pinch zoom remain common; upstream owns official responsive and
keyboard layout. No Electron bridge is synthesized.

This is browser hosting, not protocol parity: official gateway WebSockets,
profile/session hash routes and JavaScript notification-click callbacks are
not the WebUI `/session/{id}`, SSE or approval contract. The native background
and deep-link features below still describe WebUI only. Blob/data-URL
downloads and delivery of notification clicks to retained page callbacks
remain tracked in `ROADMAP.md`. Authenticated live Webapp acceptance is
pending; loopback WebView fixtures cover the Android boundary only.

1. App starts and loads encrypted WebUI settings (`SettingsRepository`). The bundled dashboard origin default is blank so WebUI owns dashboard auto-detect and persistence.
2. WebView boots with hardened configuration, default HTTP cache behavior, DOM storage, and service-worker cache settings for WebUI-managed assets.
3. The Compose root fills the full window background, then applies `WindowInsets.safeDrawing` around the WebView shell and native snackbar so Android 15 edge-to-edge enforcement does not put content under status or navigation bars.
4. Android WebView compatibility shims stay scoped to Hermes WebUI. Android keeps native long-click enabled without a consuming listener so message text remains selectable while Hermes WebUI's own touch timer drives its action menus. Native WebView zoom gestures are enabled without deprecated on-screen controls, and a trusted-origin document-start shim overrides restrictive viewport directives so pinch-to-zoom remains available. A document-start hybrid viewport polyfill fixes the Android WebView bug where CSS viewport units (`vh`, `dvh`, `svh`, `lvh`) evaluate to `0px` instead of actual dimensions before WebUI boot code measures the page: the polyfill injects CSS custom properties (`--vh`, `--dvh`) with stable layout-viewport values plus separate visual-viewport height/top values for keyboard-constrained prompts, applies baseline CSS for root/layout containers, and uses generic collapse detection to find and repair elements that appear collapsed due to the viewport-unit bug. A zero-height clipping page shell (every ancestor up to `body` also zero height, no in-flow sibling at any level, at least one in-flow child) is restored in one pass to the full measured viewport height instead of the panel cap. Generic repair changes only height constraints, preserving the element's original overflow contract so it neither creates a new clipping container nor loses an existing inline overflow declaration; visible repairs retain their measured constraints until hidden because repaired geometry cannot prove the underlying viewport-unit rule recovered. Approval and Clarify surfaces are excluded from generic repair and instead shift above the visual-viewport bottom before fitting the measured space below the titlebar/visual-viewport top, dropping below WebUI's preferred 180px floor when necessary and scrolling internally. Runtime application remains as a fallback for already-loaded content. Android also injects a document-start microphone fallback so WebUI voice input uses its MediaRecorder path instead of Web Speech API. Clarify keyboard compatibility keys its one-shot suppression to WebUI's current Clarify ID/signature (with a DOM fallback), so replacing a visible card starts a new focus contract: only that request's first automatic `#clarifyInput` focus is suppressed, while direct Android touches, hardware Tab navigation, the **Other** action, and later validation/error refocus remain available. Unrelated editable dialogs are never inspected or mutated. Attached-WebView instrumentation executes these focus, real-touch, geometry, and overflow contracts in required PR and release gates. The WebUI-only Enter, sidebar entry, Clarify and route-recovery shims additionally require a positive WebUI marker (`__HERMES_WEBUI_BUNDLE_VERSION__`, or the legacy `.layout` + `main.main` DOM), so neither the official Webapp nor a Hermes Agent Dashboard configured as the server URL receives them. Dashboard links from WebUI open in Custom Tabs; the Dashboard renders in the app WebView only when it is itself the configured server URL, where it receives the shared viewport, zoom, microphone, and notification shims only.
5. On the Hermes WebUI route, Android does not write `/api/dashboard/config` or overwrite WebUI's Official Hermes Dashboard setting. WebUI owns dashboard auto-detect, persistence, rendering, and behavior for the dashboard link in its rail/sidebar.
6. Official Hermes Dashboard links are treated as secondary browser surfaces. When Android has an explicitly configured local dashboard origin, it handles matching WebView new-window requests and dashboard-origin navigations by launching a Chrome Custom Tab with title/share UI minimized, instead of replacing the primary Hermes WebUI WebView. OAuth/OIDC callbacks are handled before this dashboard matching so a configured dashboard origin cannot steal `/auth/callback` from the primary Hermes WebView.
7. Hermes WebUI OAuth/OIDC sign-in stays inside Android once a trusted authorization code flow starts. Android parses the authorization request `redirect_uri`, keeps popup or top-level HTTP/HTTPS provider redirects in-app only when the declared callback returns to the configured Hermes WebUI origin, and loads the verified callback endpoint back into the primary WebView when it returns with a `code` or `error`. Scheme compatibility is asymmetric: an HTTP origin may upgrade to HTTPS for public-IP/proxy deployments, but an HTTPS origin and declared callback can never downgrade to HTTP. A separate bounded return state keeps the callback and all same-origin redirects in the primary WebView until a finished page proves it is Hermes WebUI through its bundle or shell DOM marker, covering popup callbacks, `onPageStarted` callback ordering, 302 chains, JavaScript redirects, and same-origin interstitials without allowing a dashboard Custom Tab match to steal the return. Callback URLs are never persisted as startup state. During the provider flow window, Android temporarily enables third-party cookies and restores the stricter default once the provider flow ends or times out.
8. Dashboard-origin pages are not saved as the app startup URL. For Hermes WebUI routes, Android persists both full page loads and client-side history updates (WebView visited-history callbacks). On the configured WebUI origin, Android also installs a narrow workspace-button recovery shim: when the workspace toggle is tapped from a blank root route and the panel still remains hidden, Android redirects to the last known trusted in-app session route so WebUI can rehydrate workspace state. If a dashboard URL is ever the last observed WebView URL, the next launch falls back to the configured Hermes WebUI URL.
9. `UrlPolicy` enforces supported web schemes (`http`/`https`) + domain allowlist for every navigation.
10. WebView microphone permission requests are accepted only for audio capture on trusted Hermes pages. Android prefers explicit allowlisted HTTP/HTTPS origins, normalizes edge-case origin formatting, and allows null/opaque-origin requests only when the active main-frame URL is the configured Hermes WebUI route. Android runtime microphone permission is requested on demand before granting the WebView request.
11. WebUI browser notifications are backed by Android notifications. `HermesNotificationBridgeCoordinator` injects and services the scoped `Notification`/`ServiceWorkerRegistration.showNotification` compatibility facade for the configured Hermes WebUI origin, requests `POST_NOTIFICATIONS` on Android 13+, and `HermesNotificationPresenter` publishes through the native notification channel while accepting tap routes only when they target an allowlisted Hermes WebUI URL.
12. `MainViewModel` drives loading/error/offline/share UI state. After the first successful page render, reloads and navigations keep the existing WebView content visible so cached pages do not flicker behind a full-screen native loading veil.
13. Share intents are parsed in `domain`, staged in `SharedFileHandoff` via the ViewModel, and auto-delivered only when the main WebView's top-level page is the configured Hermes WebUI route. Any other page (proxy sign-in, OAuth provider, or other origin) gets the normal system picker and the staged files stay available for Hermes. `FileChooserParams` carries no requester origin, so a cross-origin iframe embedded in a configured WebUI page cannot be distinguished at this boundary.
14. Settings updates rewrite encrypted preferences and reload trusted hosts. Before Android saves or switches to a Hermes WebUI URL, it preflights `{serverUrl}/api/status` and rejects unreachable targets, obvious scheme mismatches (for example `https://` pointed at an HTTP-only server), setup-mode responses, and non-Hermes pages so the app does not persist a server that cannot boot the WebView successfully. If `/api/status` returns `401` or `403`, Android probes the root page and accepts the server only when the root response fingerprints as Hermes. On startup for an already configured server, Android also allows reachable `401`/`403` status responses to continue into the WebView so the page's normal sign-in/session recovery can run instead of trapping the user in settings. Saved server rows run this health check before switching: reachable or auth-challenged servers ask for confirmation, while setup/offline/non-Hermes results leave the current server active and offer browser recovery. The Android setup sheet only asks for the Hermes WebUI URL; the dashboard origin is visible and editable in WebUI Settings > System. When the optional VPN guard is enabled, startup/save/switch loads for Tailscale-addressed servers require an active Android VPN transport (detected from available network capabilities). Startup checks the VPN guard before the server readiness preflight so an intentionally disconnected Tailscale server launches the VPN app instead of failing validation first. The app first sends Tailscale's exported `com.tailscale.ipn.CONNECT_VPN` broadcast as a best-effort auto-connect hint, then tries launching Tailscale, then the default/custom VPN launch package selected from the searchable installed-app picker, then Android VPN settings before proceeding. While blocked, Hermes keeps a short-timeout `/api/status` check running every second across the Tailscale app handoff and automatically resumes the pending load only when both VPN transport and the server are ready. Android package visibility declares Tailscale plus launcher apps so the picker can discover installed VPN clients on Android 11+.
15. When Tailscale recovery begins, Hermes first sends Tailscale's connect broadcast and keeps its own activity visible. It probes every second, dismisses the native Settings recovery surface, and loads the pending trusted route as soon as both VPN and server are ready. Only if no VPN transport is available after ten seconds does it open Tailscale (or the configured VPN app/settings) as a fallback; recovery remains automatic. If that fallback app is foregrounded when recovery completes, Android shows a notification that returns to the ready Hermes activity because modern Android blocks unreliable background activity launches. Pull-to-refresh, Retry, reconnect signals, and taps on the current server use the same VPN-aware loader; a current-server tap does not clear its WebView session.
16. On WebView load failure, `MainViewModel` probes `{serverUrl}/api/status` to distinguish "server is down" from a transient content/navigation error. HTTP `401` or `403` still proves the configured server is reachable for reconnect purposes, because WebView authentication may be handled by cookies or the page sign-in flow. This refines the `isOffline` state and the copy shown to the user in `WebShell`.
17. After a quick app switch, Android treats the first resumed load error more leniently when the WebView had already rendered trusted content: `MainViewModel` briefly keeps the existing page visible, starts the bounded reconnect probe, and delays showing the native full-screen error state for a short grace window. When the native SSE transport toggle is enabled, Android first attempts the lightweight Hermes WebUI reconnect stream at `/api/sessions/events`; if that handshake fails, it falls back to the user-configurable fixed polling interval from native settings (1-10 s). While the app is backgrounded and the background activity toggle is enabled, `HermesReconnectService` can also subscribe to the current session's authenticated `/api/session/stream` feed when it can derive a trusted session route plus WebView cookies, and uses `activity_summary`, `approval_required`, `server_turn_started`, completion, and failure events to refresh the ongoing notification text. When an `approval_required` event includes an `approval_id`, Android adds tray actions for the preferred allow scope plus deny, validates the current queue head via `/api/approval/pending`, and only then submits `/api/approval/respond`; stale, mismatched, duplicate, or no-longer-offered choices fail closed. Lock-screen privacy stays user-controlled: Android publishes the live body with a generic public version by default, and only exposes full text on the lock screen when the user explicitly enables that preview toggle. Android still probes `/api/sessions/gateway/stream?probe=1` to detect whether the fuller gateway/session SSE contract is enabled, but reconnect no longer depends on that richer feed being present. All SSE capability and reconnect-liveness probes attach the WebView session cookie for the configured origin (explicit parameter, with a guarded `CookieManager` fallback) so password/OIDC-protected servers are probed with the same credentials as `/api/session/stream`, and HTTP 401/403 probe responses classify as authentication-required/capability-unverified (`SseCapability.AUTH_REQUIRED`, transport preserved) instead of `NONE` disabling the SSE transport. If Hermes reconnects quickly, the app reloads in place with less visible flash; if recovery fails, the normal error UI appears as soon as that grace window expires. If the activity backgrounds while that bounded reconnect is already running, `HermesForegroundServiceCoordinator` promotes it into `HermesReconnectService` so the retry loop is not canceled immediately on `onStop`; the same coordinator also manages debug-log foreground-service sync and keeps those service lifecycle rules out of `MainActivity`.
18. Native settings include an opt-in troubleshooting debug logging mode. Android also maintains a small app-private diagnostic breadcrumb file for startup validation, server health checks, server switching decisions, and main-frame WebView failures. Breadcrumbs store safe metadata only: timestamps, app version, sanitized origin/path, status categories, HTTP status codes, and decisions; they never store cookies, auth headers, query strings, response bodies, or full token-bearing URLs. When debug logging is enabled, `HermesDebugLoggingService` starts as a foreground service with a persistent notification and one-tap Stop action, captures logcat output into app-private files under `files/debug-logs/`, and includes recent diagnostic breadcrumbs in the exported log header.
19. Native app update alerts share the existing `Hermes updates` notification channel. The feature has separate settings for update alerts and automatic checks: automatic checks run on each app open while enabled and can be disabled without removing the manual Settings check. Build-time fields select the provider: Google Play release builds query Play Core in-app update availability and notification taps launch the Play immediate update flow, GitHub APK builds query the latest GitHub Release, parse the `*-github.apk` asset plus release notes, and trigger direct APK download through Android `DownloadManager`. The F-Droid `release` build exposes no in-app update provider because F-Droid's client handles updates. On GitHub update downloads, Hermes preflights unknown-sources install permission at download start so users can grant it while the APK downloads. Settings now exposes a stateful primary action (`Check` -> `Download` -> `Install`) and keeps install-ready state after download completion instead of auto-launching the installer while foregrounded; background completion still posts an install-ready notification that returns to Hermes for install handoff (with unknown-sources permission handoff when required). After installer handoff, Android removes the staged GitHub APK on the next app launch to keep app-private downloads clean. Debug builds expose no update provider.
20. Enabling background foreground-service features from native settings (background activity notifications or debug logging) requests Android `POST_NOTIFICATIONS` on Android 13+ when needed so users can see the required persistent status notifications.
21. `hermes://session/{id}` deep links are handled in `MainActivity.onNewIntent`, navigating the WebView to `{serverUrl}/session/{id}` — the Hermes WebUI session route (built by `DeepLinkRoutes.sessionUrl`).
22. An "Application Settings" entry point is injected into the Hermes WebUI sidebar immediately after the WebUI Settings item via a document-start WebView shim, with Help used only as a fallback anchor if Settings cannot be found. This shim clones the target menu item structure, strips routing attributes, injects a custom phone-outline SVG icon, and binds the click handler to the `hermes://app/settings` deep link, which triggers `MainViewModel.openSettings()` to display the native full-page settings screen overlay (`SettingsScreen`). Android exports the same `hermes://app/settings` deep link as a recovery route so native settings can be opened from ADB or an external link if WebUI is stuck on a bad route. The same route backs the dynamic launcher **Settings** shortcut (`launcher/AppShortcuts.kt`, republished against the enabled launcher alias after icon switches) and the shared notification's Settings action (a compact cogwheel when Reply is available). The quiet visible-app fallback requires **Notifications > While open or working**. Android Back does not open Settings (Issue #194): it walks WebView history (same-document entries only for the official Webapp), then requires a second press within two seconds to exit.

## Reverse-proxy authentication

WebView HTTP Basic challenges are distinct from redirect-based proxy sign-in.
The main and popup WebViews show a native prompt with a masked password only
when the challenge host exactly matches the configured server host. The app
passes prompt credentials to WebView only after user confirmation; it does not
save or automatically supply previously remembered sign-ins. WebView
supplies no challenged scheme or port, so host-and-realm matching cannot safely
scope app-managed saved credentials. Previously remembered encrypted data
remains unused until the user explicitly chooses **Settings → Connection →
Forget saved sign-ins**. WebView may reuse a manually entered sign-in in memory
for the same origin, including after clearing WebView data. Credentials embedded
in a saved server URL remain part of that URL and may be sent automatically;
the user must edit the URL to remove them. A server created without a name
uses the full URL as its name, so that name may also need editing. Forgetting
the legacy sign-ins does not alter server URLs or names or clear WebView's
in-memory authentication cache.
The app rejects outdated URL userinfo when restoring a saved route on startup,
reconnecting, opening a notification or repairing the WebUI workspace, and
skips incompatible Back entries on the server host, including other ports. A
URL without userinfo or with matching case-sensitive, percent-decoded username
and password bytes remains usable. Changing the configured URL removes an
incompatible remembered route; late page callbacks are checked against the
current URL before saving. Main-frame requests whose exposed URL carries
outdated credentials for a selected or previously selected server in the current
activity are blocked, including POST requests and popup OAuth handoffs. Both
WebViews intercept stale credentialed main-frame requests before network
delivery. The request interceptor reads an immutable selection snapshot because it runs off the UI
thread; Current-profile edits update that snapshot before persisting the new
URL. Late page, history and error callbacks from a superseded server are
discarded when their URLs expose outdated credentials. WebView does not expose
a navigation ID, so callbacks with unchanged or absent URL credentials can
still affect the current page or error state after a server change; this
pre-existing limitation is tracked in [#184](https://github.com/hermes-webui/hermes-android/issues/184).
The app retains the mounted WebView rather than resetting it to distinguish
those callbacks; navigation can still discard page state. Legacy incompatible routes may remain encrypted
until replaced. When history contains incompatible credentials for the previous
server host, it is cleared before the new page loads and again when that page
commits. Local-network permission recovery does not automatically reload a
previous HTTP origin after the user selects HTTPS, except for the exact URL
of an explicitly allowed navigation in the active, unexpired OAuth flow.
Permission completions and any queued VPN retry retain that navigation's
generation and recheck it before probing or loading; selection changes end
the old main-frame OAuth flow. A late page-start callback or Back history
entry does not authorize that exception. Eligible recovery of a confirmed
local-network permission error requests access without relying on the startup
hostname heuristic. Only eligible GET failures are replayed; failed form
submissions request permission without replay and require a manual retry.
Unhandled permission errors stay visible and do not start or resume automatic
retries; manual Retry and Open in browser start again at the configured server
rather than the failed form target. Queued reloads and resumed retries are
fenced when navigation is requested, including while a VPN-gated load waits,
as well as across errors and page starts.
Older sign-in pages reached with Back can also require a manual retry (#184).
A server selection
change also revokes the old page's recovery handler, reinstalls document-start
scripts, and fences pending permission and VPN work.
Challenges from other hosts are canceled. This does not broaden the proxy
redirect grant or the app's notification, microphone, download, or navigation trust.

`HermesApiClient` does not follow native preflight redirects. A 301, 302, 303,
307, or 308 with a valid HTTP(S) `Location` is classified by origin. A
same-origin destination (for example `/login`) reports `AUTH_REQUIRED`: the
server is reachable and ordinary sign-in happens on the already-trusted origin,
so no proxy consent is requested. A same-host HTTP-to-HTTPS upgrade reports
`REDIRECTED` with a suggested HTTPS server URL; Settings save and profile
add/edit offer **Use HTTPS**,
which re-validates that URL before saving. Only a cross-origin destination
reports `REDIRECTED` with a sign-in origin: the server is reachable but its
Hermes identity is unverified. Missing or
unsafe destinations, userinfo, and HTTPS-to-HTTP downgrades do not qualify.
Startup, save, add/edit, and profile-switch validation offer explicit consent
for cross-origin redirects only, showing only the server and login origins before continuing to the configured
server URL. Readiness and reachability probes reuse cookies for their exact
request URL without forwarding them to a redirect destination. Redirect
diagnostics omit response bodies and token-bearing Location paths/queries.

`ProxyAuthNavigation` grants main-frame navigation to only those two exact
origins for a fixed five-minute monotonic window. It does not extend the host
allowlist, notification bridge, download policy, or microphone permission
trust. Login pages receive only the viewport compatibility repair and show the
existing in-flow host indicator. They never receive staged share-sheet files. Main-frame redirects from a configured
WebUI page can request fresh consent when an established proxy session expires,
but only when the hop that issued the redirect is exactly the configured server
origin (scheme, host and port). `MainActivity` records that hop from its own
main-frame loads, allowed main-frame navigations, committed page starts, and
back navigation; other ports, subdomains, and the dashboard host are admitted by
the host-only allowlist but cannot speak for the server, so their redirects are
externalized instead. The consent captures a main-frame navigation generation
and rechecks the configured server and redirecting hop before approval; a later
navigation, even to the same URL, invalidates the decision. An intercepted
initial redirect can leave `WebView.url` null without a new navigation, so the
approval does not depend on that value. Form POSTs are not visible to `shouldOverrideUrlLoading`,
so a POST to another allowlisted port is attributed to the last recorded hop;
ordinary external links and subframes cannot create this permission.
Configured-origin interstitials remain in the main WebView, bypassing dashboard
handoff, until a finished configured WebUI page has explicit Hermes markers.
Provider/interstitial URLs are not persisted during this pending return, even
after navigation permission expires. Existing validated OAuth/OIDC handling
remains separate; arbitrary additional proxy-login origins are not authorized.

A sign-in gateway approved through that consent (for example TinyAuth) can start
its own OAuth/OIDC code flow whose `redirect_uri` returns to the gateway rather
than to Hermes. `parseTrustedOAuthStart` accepts such a flow only while the
consent window is active, the main frame's current hop (`lastMainFrameHopUrl`, also
used for popups and subframes it spawns) is exactly the approved login origin, and the `redirect_uri` is that same exact origin with no
userinfo (`ProxyAuthNavigation.allowsGatewayOAuthCallback`). The provider then
stays in the main WebView, so the gateway's state cookie is present at its
callback; externalizing it broke the gateway sign-in. Consent-allowed navigations
skip `handleMainWebViewNavigation`, so `shouldOverrideUrlLoading` still runs the
verified-callback check on them and ends the in-app OAuth flow; otherwise later
non-allowlisted links would load in-app until the flow timeout. A recognized
authorization start on an approved origin establishes an in-app flow before
the consent shortcut. Its response may set the callback's state cookie, so the
start stays in WebView rather than launching it in Chrome's separate cookie store.
The same browser-launch guard keeps a popup start on a consent-allowed origin
in the main WebView, where its response can establish that cookie.

### Sign in with Chrome (Auth Tab)

**Settings → Connection → Sign in with Chrome** (off by default) sends a trusted
OAuth start (Hermes or approved-gateway callback, as above) to a Chrome Auth Tab
instead of the WebView, so browser passkeys can be used. `launchBrowserSignIn`
proceeds only when the setting is on, no in-app OAuth flow is already active, the
callback is `https` on the default port without userinfo, a default Custom Tabs
browser exists, and that browser reports `isAuthTabSupported`; the intent is
pinned to that package because an unsupported browser would otherwise open a
plain Custom Tab that can never return the result. The manifest `<queries>`
declares the browsable https and Custom Tabs service intents so Android 11+
package visibility can find the browser. Chrome returns the callback only after
verifying Digital Asset Links on the callback host; on `RESULT_OK` the app
reloads the result in the WebView only if the configured server and consent
window are unchanged and `OAuthPopupFlow.isVerifiedCallbackUrl` accepts it.
Verification failure or timeout offers **Continue in app**, which runs the same
authorization in the WebView; cancel does nothing. Browser cookies are not
WebView cookies, so the callback must establish the WebView session itself. The
Settings action copies an `assetlinks.json` built from the installed package name
and runtime signing-certificate SHA-256 fingerprints, so each channel (Play
App Signing, GitHub, F-Droid, debug) gets its own entry.
When the setting is enabled and a recognized authorization falls back, the
diagnostic breadcrumb records a fixed reason code without URLs or OAuth parameters.
An unrecognized authorization request cannot produce this breadcrumb.

## Build and release flow

- Local signed release builds load upload-key credentials from an untracked repo-root `keystore.properties` file.
- CI signed release builds load the same values from `ANDROID_KEYSTORE_*` environment variables, with the keystore file decoded from the `ANDROID_KEYSTORE_BASE64` GitHub Actions secret.
- The signed release workflow uses Node 24-compatible GitHub Actions majors to avoid deprecated Node 20 runner execution.
- Build types: `play` (Google Play, `com.hermeswebui.android`, `UPDATE_CHANNEL = "play"`), `github` (`.github` suffix, `UPDATE_CHANNEL = "github"`), `release` (F-Droid, `.fdroid` suffix, `UPDATE_CHANNEL = "none"`), and `debug` (`.debug` suffix, `UPDATE_CHANNEL = "none"`). `play` uses `initWith(release)` with `matchingFallbacks = ["release"]`, so it keeps the same R8 and signing setup.
- Google Play Core is a `playImplementation` dependency only. `update/PlayUpdateClient.kt` is the shared interface; `src/play/java` supplies the Play Core implementation and `src/foss/java` (added to `release`, `github`, and `debug`) supplies a no-op one. `:app:verifyFossDependencies` fails the build if `releaseRuntimeClasspath` or `githubRuntimeClasspath` resolves any `com.google.android.play`, `com.google.android.gms`, or `com.google.firebase` module. APK dependency-info blocks are disabled (`includeInApk = false`), as F-Droid requires; the Play AAB keeps them.
- F-Droid runs `assembleRelease` from a clean source checkout at each `v<version>` tag, without signing credentials, and signs the unsigned APK itself. The draft fdroiddata recipe in `fdroid/com.hermeswebui.android.fdroid.yml` reads the version name from `app/build.gradle.kts` and the version code from the README release metadata, so releases need no extra commits. Store text lives in `fastlane/metadata/android/en-US/`. The Foojay toolchain resolver plugin was removed from `settings.gradle.kts` because F-Droid's scanner rejects it; the daemon JVM is still provisioned by `gradle/gradle-daemon-jvm.properties`.
- `:app:assemblePlay`, `:app:bundlePlay`, `:app:assembleGithub`, `:app:stageGithubReleaseApk`, and `:app:stageReleaseArtifacts` fail fast when signing credentials are missing or the keystore file path is invalid, preventing unsigned distribution artifacts from being staged as release-ready output. `:app:assembleRelease` signs when credentials exist and otherwise produces the unsigned APK F-Droid expects.
- `:app:stageGithubReleaseApk` builds the signed `github` build type and copies it into the ignored root `build/release/` output folder as `hermes-webui-v<version>-github.apk` so generated binaries do not live beside source files.
- The release workflow (`.github/workflows/1-orchestration-release.yml`) builds both signed artifacts in one run: the `github` APK and the official Play AAB (`bundlePlay`), after `verifyFossDependencies` passes. The GitHub build type uses `applicationIdSuffix = ".github"` and `versionNameSuffix = "-github"`, so it installs beside the Play build as `com.hermeswebui.android.github` and reports a channel-specific version such as `1.1.0-github`.
- Release-channel update checks are selected by generated `BuildConfig` fields. `play` uses the Play Core provider, `github` uses the GitHub Releases API plus release page URL, and `release` (F-Droid) and `debug` use `none`, so F-Droid's own client delivers updates and local development builds do not prompt for production updates.
- Release builds package native debug symbol tables (`debugSymbolLevel = "SYMBOL_TABLE"`) so Google Play can symbolicate native crashes and ANRs from bundled native libraries without uploading fuller source-level native debug data.
- Manual and tag-triggered orchestration runs build the reviewed `appVersionName` already checked into Git; the workflow never edits or pushes source. Gradle derives `versionCode` directly from semantic version (`major*10000 + minor*100 + patch`). Manual production runs are restricted to `main`, reject already-published versions, and tag-triggered runs require the tag to match `versionName` exactly.
- After artifacts are uploaded, `.github/workflows/1-orchestration-release.yml` publishes both targets in the same run: GitHub (`hermes-webui-v<version>-github.apk`) and Play production (`hermes-webui-v<version>.aab`) with the configured Play service account.
- The beta workflow `.github/workflows/play-store-beta-manual.yml` remains available for manual/open-testing runs and is no longer part of default orchestration.
- The build job generates release metadata once from `.github/release.yml` categories and bundles it with both artifacts. GitHub notes preserve clickable PR links; Play's brief `whatsnew-en-US` keeps compact PR/issue URLs, caps output below the Play limit, and appends the in-app bug-report reminder. Retry publishers validate version, tag, commit, build-run SHA, exact artifact name, and bundled metadata before publishing.
- CI's `tools/check_markdown.py` rejects rendering breaks, missing in-repository targets, and links whose resolved files escape the repository, including through symlinks. `tools/detect_docs_only.py` owns the docs-only Gradle-gate short-circuit and returns `false` for empty, unreadable, invalid, renamed, or mixed diffs.
- Release workflows use concurrency groups so duplicate runs for the same ref or target version do not publish over each other.
- The build and publish workflows validate that exactly one matching APK or AAB exists before upload or publication.
- The publish workflows also support manual dispatch with the build run ID and artifact metadata so a failed GitHub or Play publish can be retried without rebuilding both release artifacts.
- CI runs release-tool tests, JVM unit tests, Android Lint, and a debug build for every pull request and direct `main` push. Android source/build changes run the complete instrumentation suite on API 35 and 36 in those gates; release builds run the unfiltered API 36 suite again and verify APK/AAB signatures before artifacts are uploaded.

## QA and regression layers

- **Contract guards (JVM/Python):** `WebViewSecurityContractTest` pins source-level rules (no SSL bypass, no dashboard-config writes, no long-click interception, manifest permissions). `tools/tests` pins workflow, release, and hostname-leak contracts. Both run in always-reporting required jobs.
- **Emulator fixtures:** `HermesWebUiCompatibilityTest` and `ProxyAuthRedirectInstrumentationTest` helpers drive shim behavior, prompt-card hit-testing against a vendored upstream markup snapshot, and proxy/OIDC flows on loopback servers. They run unfiltered in `android-ui-smoke` on API 35 and 36.
- **Live QA harness:** `tools/qa` drives a real, manually signed-in Hermes server over adb and WebView DevTools. The URL is local-only and reports redact it. It detects upstream markup drift that the vendored snapshot cannot.
- **Always-reporting emulator job:** `android-ui-smoke` uses the same pattern as the Gradle gates. The job is never skipped; its steps short-circuit when `changes` reports no Android input changed, and an empty detector output runs the suite. `ci-gate` aggregates it. It is intentionally not a required check yet (ruleset work is Issue #105, an admin task).
- **Release variant:** CI proves the unsigned F-Droid `release` build compiles and is Play-free (`debug-build`), and the release workflow verifies signatures. An instrumented release smoke is intentionally absent because it would need signing changes or secrets.

## Security model

- Trust boundary is the configured Hermes WebUI and dashboard URL host set.
- `WebTrustPolicy` centralizes normalized WebUI/dashboard route checks plus the distinct notification-source, notification-target, and WebView-permission rules so those contexts cannot drift independently inside `MainActivity`.
- In-app navigation remains inside trust boundary only.
- Everything else is blocked or externalized.
- The official dashboard is browser-rendered through Custom Tabs so Chrome handles dashboard compatibility, cookies, transport behavior, and same-origin navigation. OAuth/OIDC callback URLs for the configured Hermes WebUI origin bypass Custom Tabs and return directly to the primary WebView.
- Microphone access requires Android `RECORD_AUDIO` plus `MODIFY_AUDIO_SETTINGS` and a trusted WebView context (allowlisted origin, with a null/opaque-origin fallback only while the active main frame is the configured Hermes WebUI route). Android grants only `RESOURCE_AUDIO_CAPTURE`; camera/video capture remains denied. Android also seeds WebUI's `mic_force_mediarecorder` localStorage flag at document start for the configured WebUI origin only, avoiding Web Speech API false-denied errors in Android WebView.
- Local network access on Android 16/17 is requested only when the configured Hermes server URL points at an obvious LAN host such as a private IP, `localhost`, or a `.local` name. The app declares `ACCESS_LOCAL_NETWORK`, makes a best-effort pre-load request for those LAN URLs, and still retries after a real `ERR_LOCAL_NETWORK_PERMISSION_MISSING` WebView failure so OEM builds that expose no grant toggle do not hard-block startup before the first network attempt.
- Hermes WebUI drives its own conversation long-press menus from a touch timer (e.g. `static/sessions.js`, ~400ms). Android keeps native long-click enabled without a consuming listener so text-selection handles remain available, and it does not synthesize `contextmenu` or interfere with touch events. Because Android WebView can evaluate CSS viewport units (`vh`, `dvh`, etc.) as `0px`, menus capped with `max-height: calc(100vh - 16px)` collapse to ~2px and approval panels using `min(60dvh, 420px)` lose their actionable body. The hybrid viewport polyfill fixes this by injecting CSS custom properties (`--vh`, `--dvh`) with measured pixel values, applying baseline CSS for root/layout containers, and using generic collapse detection to find and repair ANY element that appears collapsed due to the viewport-unit bug—without needing explicit selectors. This eliminates the previous whack-a-mole approach of adding new CSS selectors each time a viewport-unit-based component was discovered broken. The shim keeps only horizontal overflow locked; vertical page scrolling remains available for expandable WebUI panels.
- Browser notification access requires Android app notification permission and a trusted WebView context. The bridge uses AndroidX WebMessageListener rather than a secret-bearing JavaScript interface, rejects subframes and non-WebUI origins, limits payload handling to notification title/body/tag/target URL, and validates notification tap URLs against the same allowlist before loading them.
- Client certificates support PKCS#12 (`.pfx`/`.p12`) files selected through Android's document picker. Requests are limited to allowlisted hosts; malformed, password-mismatched, keyless, or otherwise unreadable stores fail closed and cancel the WebView request.
- WebAuthn support is enabled for main and popup app-hosted WebViews (`WEB_AUTHENTICATION_SUPPORT_FOR_APP`) when the underlying WebView feature is available. Every variant uses the same AndroidX Credential Manager dependency and omits the optional Google Play Services adapter, keeping the passkey integration uniform and Play-free. Omitting that adapter may limit compatibility on older devices. Passkey availability depends on Android/WebView support and an installed credential provider, and also requires the identity provider's sign-in domain to serve a valid `/.well-known/assetlinks.json` association for the exact installed package and signing certificate. Hermes-Android supports arbitrary configured domains and cannot publish that association for server owners; enabling WebAuthn alone does not prove a specific provider/device flow works. Some providers, including Pocket ID, may reject an Android-app WebAuthn origin even with that association; browser-based OAuth is not implemented.
- Android cleartext traffic is permitted so configured HTTP deployments can load. App-level URL policy still limits trusted in-app navigation and downloads to the configured host allowlist.
- The app's Network Security Configuration trusts both Android system CAs and user-installed CAs. This lets WebView connect to servers signed by a CA the device owner installed, while normal certificate-chain, validity, and hostname checks remain enabled. This is app-wide rather than limited to one server profile: the Android Network Security Configuration is static, and stock WebView does not expose a safe runtime per-profile trust-anchor switch. It does not change trust settings for Android or other apps.
- WebView uses browser-managed HTTP and service-worker cache semantics. Android does not maintain a separate stale copy of Hermes WebUI HTML or authenticated API responses.
- Sensitive app-side config is encrypted with Android Keystore-backed keys.

## Extensibility points

- Add more deep-link hosts/paths in the `hermes://` scheme (see `AndroidManifest.xml` + `handleDeepLink` in `MainActivity`).
- FCM push notification handlers can map server-originated events to allowlisted Hermes URLs/session IDs.
- Add biometric gate before `WebShell` composable rendering.
- Add advanced native settings in `ui/settings` + `data/SettingsRepository`.
- **Multi-server profile support** (Issue #20, in progress): Native "Application Settings" entry point is injected into the WebUI sidebar after the WebUI Settings item and opens the native settings screen. Android also exports `hermes://app/settings` as a recovery route for stuck WebView states. Current implementation includes encrypted profile storage, profile CRUD, and active profile switching from native settings. Remaining hardening should continue to validate server switches against `UrlPolicy`, clear prior session/cookie state safely, and expand regression coverage for switching flows. This keeps multi-server support entirely native (app-owned) and does not modify WebUI UI/behavior.
- Prefer WebUI-owned navigation/settings for dashboard links; do not write WebUI dashboard config from Android. Open explicitly configured dashboard origins through Custom Tabs rather than an app-owned dashboard WebView unless there is a tested reason to revisit the WebView path.
- Extend `HermesApiClient` with authenticated calls (e.g. `/api/sessions`) once an API key storage strategy is decided.
