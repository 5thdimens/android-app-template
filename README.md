# Compose architecture prototype

This repository is an in-progress Android implementation of `jetpack_compose_architecture.md`. It currently contains the multi-module foundation, a Compose theme selector, and a **debug-only** location/outbox/sync prototype. It is not production-ready: authentication, production networking, telemetry, and other stages of the blueprint remain outstanding. Locations and the outbox are stored in a SQLCipher-encrypted Room database using a random key protected by Android Keystore; automatic backup is disabled. Existing plaintext databases are copied and verified before cleanup, with interrupted migrations resumed on the next launch. If the key or database is unavailable, the app reports a storage error instead of creating an empty replacement.

## Build

Install JDK 17 and an Android SDK with API 37, set `ANDROID_HOME`, then run:

```sh
./gradlew checkArchitecture test :app:assembleDebug
```

## Module boundaries

`:domain` depends only on `:core:foundation`; both are pure Kotlin. `:ui-kit` may depend on foundation but not domain or infrastructure. Features may depend on domain, UI kit, and foundation; they must not depend on other features, the app, or infrastructure. Infrastructure adapters implement domain ports and `:app` composes the modules. `checkArchitecture` checks the project dependency graph for forbidden edges and cycles and checks source imports against packages declared by other modules. Keep implementation packages distinct when adding a module; direct fully-qualified references without imports are not currently checked.

## Create a feature

Run `python3 scripts/create_feature.py profile` to generate `:feature:profile`, register it in Gradle, and create an immutable state, event, Hilt ViewModel, passive Compose screen, and a small state-transition test. Names must be lowercase Kotlin-safe identifiers. The generator refuses to overwrite existing features or module registrations. Replace the example content with domain use cases, then add the module dependency and destination in `:app`; features must not depend on other features or infrastructure modules. Run `./gradlew checkArchitecture :feature:profile:testDebugUnitTest :app:assembleDebug` after wiring it. For a handler adapter and Android test, run `python3 scripts/create_job_handler.py PURGE_CACHE`. Bind its action to a domain use case, register it with the appropriate worker, and persist its work before scheduling; generation does not register or schedule it automatically.

## Job handlers

`:core:jobs` provides an immutable type-to-handler registry with typed completion, retry and failure outcomes. The existing location sync worker dispatches `SYNC_LOCATIONS` through it; already-scheduled requests without a type continue to use the location handler. Unknown or malformed types fail without consuming the location outbox. The encrypted Room database now includes an internal durable-job table with conditional claims, attempt tokens, retry timing and terminal states. Session cleanup clears it, and database versions 1 through 3 migrate to version 4. An internal enqueue implementation validates definitions and supports idempotent IDs, KEEP, ordered APPEND and replacement of queued jobs; replacement of a running job is rejected until cooperative cancellation is available. This table and enqueue API are not yet exposed to general callers or connected to WorkManager: only the location outbox currently schedules and executes jobs. Recovery, monitoring and scheduler integration remain to be implemented before other job types can use it.

## Session cleanup work in progress

The session gate protects location mutations, job scheduling, and sync workers. At startup the coordinator checks the durable cleanup marker and resumes interrupted cleanup before opening the gate; unreadable markers or failed cleanup leave session data unavailable. The cleanup adapters stop tracking, invalidate delayed tracking starts, cancel sync work before and after admitted work drains, and clear session credentials and the disposable file cache without deleting database or diagnostic encryption keys. Recovery across process restart has been exercised in an isolated device fixture. Settings offers a confirmed local-data clear action, reports progress or failure, and can retry recovery. Data already sent to a server is not deleted. Legacy or future data outside Room's declared tables must be accounted for. The record-clearing adapter refuses to run if it detects an unmanaged table, leaving existing records intact. Do not treat these components as a complete session wipe.

## Authentication foundation

`AuthenticatedClient` coordinates a single refresh across clients in the app process, replays only GET/HEAD or POST requests whose server contract supports the supplied idempotency key, and attempts a replay at most once. Credentials are stored through the Keystore-backed vault. A persisted marker prevents reuse of a refresh token if a rotation is interrupted or its outcome is ambiguous; recovery requires a new sign-in. Session changes prevent an old refresh from overwriting new credentials, and completed responses are checked against the current session before delivery. Already in-flight requests cannot be recalled, and consumers must still guard session-scoped persistence.

The debug sync worker uses this coordinator with synthetic single-use refresh tokens and the loopback test service. Test credentials are kept in a separate vault entry; an unauthenticated, debug-only service endpoint can issue a new synthetic session after an interrupted refresh. These are test fixtures, not an authentication system. Production sync, sign-in, HTTPS, and a real server contract remain outstanding. Never use real credentials or real location data with the loopback service.

`PinnedHttpsClient` is an opt-in HTTPS transport for a fixed origin. It requires at least two distinct SHA-256 public-key pins and retains platform certificate and hostname validation. It disables redirects and automatic connection retries, and bounds response size. No production endpoint or pins are configured yet. Pinning can prevent connectivity after server key changes: before enabling it, arrange independently controlled backup keys, tested rotation and recovery, and authenticated configuration. Android's guidance generally discourages pinning without such an operational plan.

## Diagnostics

The diagnostics interface accepts predefined event types, reasons, and bounded attempt counts rather than free-form text. It keeps the latest 100 events in memory and sends them to Logcat only in debug builds. Current events cover configuration refresh, sync scheduling and storage failures, and dead-letter transitions; they do not include coordinates, record IDs, credentials, or exception messages. Breadcrumbs are lost when the process exits. A bounded background writer also stores typed events in three rotating encrypted segments (32 KiB plaintext per segment); its random key is held in the Keystore-backed vault. Writes waiting in memory may be lost on process termination, and a full queue drops events; `flush()` reports write failures and overflow. Missing keys or corrupt segments stop journal writes rather than replacing existing files. A debug-only Settings destination can inspect recent typed events, theme colors and job counts, schedule sync, add a synthetic location, and export the retained diagnostic journal through Android's document picker. Export files contain only event types, timestamps, reasons and attempt counts; treat their timing as potentially sensitive and share them only with trusted recipients. The destination and export implementation are absent from release builds. Crash handling and external providers are not yet implemented.

## Privacy and disposable files

The main activity prevents Android from capturing a recent-apps preview containing location data. On Android 13 and newer it disables recent-apps screenshots; on older versions it uses a secure window, which also disables screenshots and display on non-secure displays. Device and OS behavior should be verified before release.

`FileCachePort` stores disposable, non-sensitive blobs under the app's cache directory. It uses hashed keys and evicts least-recently-used entries at both a 16 MiB and 256-entry limit. Android may remove cached data at any time. This cache is not encrypted and must not hold secrets, location records, or other authoritative data.

## Operational controls

`OperationalConfigPort` exposes locally persisted tracking and sync switches. Both default to enabled. Disabling tracking stops an active session after draining accepted fixes; disabling sync leaves unsent records queued and takes effect between uploads. Re-enabling sync schedules the queue again. An upload already in flight can finish. Settings survive restarts and a failed refresh retains the last successful values.

The debug app polls the loopback test service every 30 seconds while its process is running. To exercise the switches, create `test-config.json` in the service's working directory, for example `{"trackingEnabled": false, "jobsEnabled": true}`. Both fields must be booleans. A missing file leaves cached settings unchanged; malformed or unavailable responses also retain the last successful settings. Update the file atomically to avoid partial reads. The release app binds a no-op source until a real provider is configured, so no production remote kill switch exists yet. Android can stop the process or delay work; these switches are not an instantaneous control when the app is not running.

## Exercise the debug sync slice

Run `python3 scripts/test_service.py` from a directory where a local SQLite test database may be created. On a USB-connected device, run `adb reverse tcp:8765 tcp:8765`, install the debug APK, and use **Add test location**. The receiver binds to loopback only, requires its synthetic bearer token for location uploads, and stores test requests in `test-service.sqlite3`. Its synthetic session endpoint deliberately has no authentication and the connection uses cleartext HTTP; use only on a trusted local development setup with fake data. Records are immutable: an identical request with the same idempotency key succeeds again, while a different payload with that key receives HTTP 409 and enters the dead-letter queue. A transient failure does not prevent other queued records from being attempted; each record has at most five attempts, including an attempt interrupted by process death. The app queues work until Android reports a network connection. Remove the port mapping with `adb reverse --remove tcp:8765` after testing. Actual location capture and user-started foreground-service tracking request foreground location permission. Tracking shows a system notification where notification permission is granted and can be stopped from the app or notification. Passive mode listens to updates requested by other clients; geofencing is not implemented. Android can restrict or stop background execution, and a force-stopped app cannot restart tracking itself.

The release variant does not use the loopback endpoint and does not currently sync. Replace the debug receiver with an authenticated HTTPS service and implement the remaining security and privacy controls before collecting real user data.

Run the receiver tests with `python3 -m unittest discover -s scripts -p "test_*.py"`.

The tracking session-gate device test uses a separate package. Build it with `./gradlew :app:assembleDebug :app:assembleDebugAndroidTest -PfixtureApplicationId=com.example.architecture.fixture`, install both generated APKs manually, grant the fixture approximate location permission, and run `com.example.architecture.TrackingSessionGateTest` against `com.example.architecture.fixture.test/androidx.test.runner.AndroidJUnitRunner`. The test skips itself when run against the normal app. Remove both fixture packages afterward and rebuild without the property to restore the normal APK output.

Run instrumentation tests on a disposable emulator or a test-only installation. The Gradle connected-test runner can uninstall the target app after its run, which removes its local data; use a manually installed test APK and `adb shell am instrument` when preserving an existing installation.
