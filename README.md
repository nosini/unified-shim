# UnifiedShim

A standalone **cross-profile UnifiedPush bridge**. One APK, installed in two (or
more) Android profiles, behaves differently per profile:

- **Any non-owner profile** (private space *or* work profile) → acts as a standard
  **UnifiedPush distributor**. Compatible UnifiedPush apps select it from the
  distributor picker. Multiple UP apps can register concurrently.
- **Owner profile** → a UnifiedPush **connector** registered with the **ntfy
  app**. It never opens its own connection to ntfy — the ntfy app holds the only
  radio. When the ntfy app receives a push it wakes the owner shim, which forwards
  inward over a localhost socket.

The instances talk over **TCP loopback** (default `127.0.0.1:28472`) across the
device's shared network namespace. Each distributor automatically selects a
[distinct port](#port-auto-discovery).

> **Pair once after installation or upgrade.** Tap **Show pairing code** in
> the owner profile, then **Enter pairing code** in each trusted distributor
> profile. Keep this code secret. Anyone with it can impersonate either side.
> See [Pairing](#pairing).

> Abstract-namespace unix sockets were the first choice but are **SELinux-blocked
> cross-profile** (the MLS category pair encodes the userId, so `untrusted_app` in
> one profile can't `connectto` another's unix socket — verified by an `avc:
> denied { connectto } … tclass=unix_stream_socket` on-device). Loopback TCP isn't
> subject to that per-peer MAC, so it crosses the shared netns. The cost is losing
> `SO_PEERCRED`, replaced by the pairing handshake (see `transport/Auth.kt`).

The point: keep push working in the distributor profile **without any persistent
radio connection there**. The owner profile already runs the ntfy app (its radio +
foreground service); we add nothing persistent on either the owner radio path or
the distributor profile beyond the listener. The UP app is **not modified**.

---

## Roles

```
OWNER PROFILE (user 0)                              DISTRIBUTOR PROFILE (private space
──────────────────────────────────                  OR work profile; userN, unlocked)
[ntfy app]  ── wss ──► ntfy.sh  (the only radio)    ─────────────────────────────────
   │ UnifiedPush MESSAGE/NEW_ENDPOINT broadcast     DistributorService (FGS, always up)
   ▼                                                  LoopbackServer  (127.0.0.1:<port>)
OwnerPushReceiver (our connector, woken on demand)    DistributorController
   │ OwnerBridge: one-shot loopback connect           EndpointStore
   │             (one per distributor port,           AppMessenger ─► UP broadcasts
   │              routed strictly by token)
   └──── loopback TCP over shared netns (AES-GCM)   ──► the UP app (unmodified)
```

- **The distributor listens and stays foregrounded** — it can't be woken
  cross-profile, so its FGS keeps the listener bound.
- **Owner is event-driven** — no foreground service, no websocket. It is woken by
  the ntfy app's UnifiedPush broadcasts (and by the user opening the app), opens a
  short-lived socket connection, does its business, and closes. It reconciles the
  learned distributor ports **plus the default scan range**, one session per port
  in sequence. Sessions on the same port share a lock. A push to a different
  port can proceed during a sweep. Overlapping sweep requests share a follow-up
  pass. A [nudge listener](#port-auto-discovery) also runs while
  the owner app is open (and, optionally, always-on via
  [auto-provision](#auto-provision-optional)) so a distributor's announce lands
  immediately.
- **Role detection** (`role/RoleDetector.kt`): owner/system user has profile
  serial 0 → `OWNER`; **any** other profile (private space *or* work profile) →
  `PRIVATE` (distributor). Override via `Config.forcedRole` (there's a role-cycle
  button in the UI for unusual profile setups).
- **Components are role-gated at startup** (`App.onCreate` →
  `setComponentEnabledSetting`): the distributor stack (`RegisterReceiver`,
  `LinkActivity`, `DistributorService`) is disabled in the owner profile and the
  connector (`OwnerPushReceiver`) in every distributor profile. Role-specific components
  start disabled until the app detects the profile. Changing roles stops the
  previous role’s service.

---

## Flows

**Registration / provisioning**

Registration and removal require Android shared sender identity or a
connector-created PendingIntent (immutable on Android 12 and later). Older
connectors that supply only a package name or a token cannot register or
remove registrations. A token already registered to another package is rejected.

1. `RegisterReceiver` passes the registration to the shared controller before starting the listener service.
2. `DistributorController` stores a *pending* registration keyed by the connector
   `token`. It can't reach a sleeping owner, so the endpoint is provisioned the
   next time the owner runs — **or, with [auto-provision](#auto-provision-optional)
   enabled, the distributor nudges the owner immediately** and provisioning is
   automatic end to end.
3. When the owner runs (you open the owner app — the manual sync trigger, or it is
   nudged by a distributor), it
   connects to the private listener. The private side pushes its full
   `REGISTRATIONS` snapshot.
4. For each token without an endpoint, the owner calls `UnifiedPush.registerApp`
   against the **ntfy app**, using the *private token as the instance id*.
   A VAPID public key supplied by the app travels with the registration.
5. The ntfy app mints a real ntfy endpoint and delivers it to the owner via
   `onNewEndpoint` (a fresh wakeup). The owner connects and sends `ENDPOINT`.
6. The private side stores it and broadcasts `NEW_ENDPOINT` to the app, which
   registers that endpoint + its RFC 8291 Web Push keys with its own server.

**Push** — server POSTs to the endpoint:

1. The app's server POSTs the aes128gcm-encrypted body to the ntfy endpoint.
2. ntfy.sh → the **ntfy app** over its websocket → ntfy app broadcasts `MESSAGE`
   to our `OwnerPushReceiver`, which wakes the owner shim. The instance id is the
   private token.
3. `OwnerBridge` queues the raw bytes, then sends `PUSH` with the message ID
   and token when the distributor lists that token as active.
4. The distributor looks up the app, requests foreground importance for five
   seconds if the connector supports it, broadcasts `MESSAGE`, records the ID,
   then sends `PUSH_ACK`. This confirms dispatch, not processing by the app.
   Duplicates, oversized messages and messages for unknown tokens are
   acknowledged without a broadcast.

**Unregister** — private drops the reg and remembers the token in a `deprovision`
set; on the next owner connection the owner calls `UnifiedPush.unregisterApp` on
the ntfy app and confirms with `DEPROVISIONED`.

---

## Bridge protocol

TCP loopback `127.0.0.1:<port>` (default `Config.BRIDGE_PORT` = 28472; each
distributor profile auto-assigns its own port — see
[Port auto-discovery](#port-auto-discovery)).

Protocol v4 requires a shared 256-bit random secret. Each side sends a fresh
32-byte nonce. HKDF-SHA256 uses the client and server nonces as salt and binds
the protocol version, listener purpose, destination port and current APK signer
digest to separate server and client proofs and two directional traffic keys.
The server proves possession first. No pairing code travels over the socket.

Each frame carries a four-byte big-endian plaintext length, the AES-256-GCM
ciphertext of the type byte and body, and a 16-byte tag. The length is
authenticated and capped at 1 MiB. Each direction starts at sequence zero with
its own key. The 96-bit nonce is four zero bytes followed by the big-endian
64-bit sequence number. Invalid frames close the link before dispatch.
Control bodies are UTF-8 JSON. `PUSH` is binary.

All paired profiles share one trust boundary. The protocol provides no forward
secrecy if the code leaks. Apps with loopback access can still occupy ports or
interrupt connections. Traffic sizes and timing remain visible.

| Type | Dir | Body |
|------|-----|------|
| `HELLO` 0x01 / `HELLO_ACK` 0x02 | owner→priv / priv→owner | JSON version+role handshake |
| `REGISTRATIONS` 0x10 | priv→owner (on connect) | JSON `{profileId, complete, vapid:{token:key…}, active:[token…], deprovision:[token…]}` |
| `ENDPOINT` 0x11 | owner→priv | JSON `{token, endpoint}` |
| `DEPROVISIONED` 0x12 | owner→priv | JSON `{token}` |
| `REGISTRATION_FAILED` 0x13 | owner→priv | JSON `{token, reason}` |
| `PUSH` 0x20 | owner→priv | `[int64 msgId][int16 tokenLen][token][payload]` |
| `PUSH_ACK` 0x21 | priv→owner | JSON `{msgId}` |
| `NUDGE` 0x30 | priv→owner | JSON `{port}` — flows on the **owner's** [nudge listener](#port-auto-discovery) (not the distributor listener); the sender's own auto-assigned bridge port |

The owner is the client and connects per wakeup; the private side is the server
and pushes `REGISTRATIONS` immediately after the handshake so the exchange is
reconciliation-based rather than request/response (the owner can't be polled).

---

## Port auto-discovery

Port assignment is **fully automatic and zero-config** — no port fields anywhere in
the distributor UI. All profiles share the device's single loopback netns, so two
distributor profiles (private space **and** a work profile) can't both bind the
default `28472`; the kernel is the arbiter and the pieces below resolve it:

- **Kernel-arbitrated bind walking.** A distributor listener walks
  `Config.PORT_SCAN_RANGE` (`28472..28479`) and binds the first free port (bind
  inside the loop — no pre-probe, no TOCTOU); only after the whole range fails does
  it back off and retry. It tries its **persisted last-bound port first**, so
  assignments are **stable across reboots** — each profile reclaims its port and
  they don't swap when boot order changes. First-ever: the private space gets
  `28472`, the work profile finds it taken and lands on `28473`, and both persist.
- **Announce-on-bind.** On every successful bind the distributor announces its port
  to the owner's [nudge listener](#auto-provision-optional) (`NUDGE` frame, best-effort).
  That's what tells the owner this profile's current port. The nudge listener now
  runs whenever the **owner app is open** (no FGS required) — open the owner app,
  then the distributor binds and announces, and the owner learns the port and
  reconciles. The optional [auto-provision](#auto-provision-optional) FGS is only for
  keeping the listener up while the owner app is **closed**.
- **Scan fallback.** Announces can be missed (owner app closed, FGS off), so the
  owner's full reconcile also **scans the default range**: it sweeps its learned
  ports plus `PORT_SCAN_RANGE` (excluding its own listener port so it never dials
  itself). Dead ports fast-fail on connect (loopback refusal is immediate) and are
  skipped. A port whose handshake succeeds is learned; a learned port is forgotten
  after five unanswered sweeps. The default range is always scanned.
- **Profile identity.** Each installation stores a random profile ID. A full
  sync removes stale registrations only when their own profile answers without
  them. Reusing a locked profile’s port leaves its queue intact. Older snapshots
  without an ID cannot trigger pruning. After corrupt registration data is
  recovered, the profile reports an incomplete snapshot and automatic pruning
  stays disabled. Explicit unregisters still work. The ID is public and provides no
  authentication.
- **Routing + flush safety.** The owner routes strictly by token: it learns
  `token → port` from whichever port's `REGISTRATIONS` snapshot a token appears in.
  With auto-assigned ports a remembered port could in principle be re-occupied by a
  *different* distributor, so the flush **does not trust the port map** — it flushes
  a queued push only if the token is in **this session's snapshot** (`regs.active`),
  and flushes nothing at all if no snapshot arrived. A distributor acks-and-drops
  unknown tokens, so a mis-flush would falsely ack and permanently lose the push;
  snapshot membership is the only ground truth for what a distributor owns.

Persisted in `Config` (`bridgePort` = last-bound, `ownerBridgePorts` = learned set)
and, on the owner, the `token → port` map in `OwnerStore`. The owner's **listener
port** is fixed at `28471`, outside the distributor range, because distributors
always nudge that port.

---

## Auto-provision (optional)

The owner's **nudge listener** (`owner/NudgeListener`) accepts a distributor's
`NUDGE` announce and reconciles that port immediately — exactly the work `Sync now`
would do. It runs under a holder-based lifecycle with two possible holders:

- **While the owner app is open** (`"activity"` holder) — no persistent component.
  Open the owner app and a distributor's announce lands with no FGS; this is why
  first-time provisioning usually needs nothing more than opening both apps once.
- **Always-on** (`"fgs"` holder) — the optional foreground service
  `OwnerListenerService` (a `specialUse` FGS), **off by default**, keeps the listener
  up even while the owner app is **closed**, so registrations provision **start to
  finish with no manual sync anywhere**. This is the only persistent component in the
  owner profile; enabling it relaxes the "nothing persistent in the owner profile"
  property. That's the whole trade-off; the manual-open flow still works and remains
  the default.

Both holders share **one** `LoopbackServer` (refcounted, no double-bind): the server
starts on the first acquire and stops on the last release, in any overlap order.

How it works: the listener binds its own loopback port. When a distributor binds
(announce-on-bind) or a registration changes, the distributor opens a one-shot
connection to that port and sends a `NUDGE` with its bridge port. During a live
session, registration changes share one nudge when the link closes. A failed
service start sends no nudge. If the listener is unavailable, the next manual
sync can pick up the changes.

The owner **auto-learns distributor ports**: a nudged port (or one discovered by the
[scan fallback](#port-auto-discovery)) is added to the learned set once the owner
completes a handshake with the distributor on it — no owner-side port config. Learned
ports are dropped after 5 sweeps without an answer. The
read-modify-write is centralized in `Config` under a single lock.

Setup: tap **Auto-provision listener: OFF** to turn it **ON** (OWNER screen). The
listener port is fixed at `28471`. There is nothing to configure on the distributor
side.

The listener shares the device's single loopback netns with every distributor
listener, so its port must be **distinct from the distributor range**
(`28471` vs `28472..28479` already is) — a collision leaves whichever side binds
second stuck retrying.

Persisted in `Config` (`ownerListenerEnabled`). The FGS is
started from the owner toggle and, on boot, by `BootReceiver` when
`ownerListenerEnabled`. (`Config.ownerNudgePort`, the distributor's nudge target,
has no UI — it defaults to `28471` and is left for power users to override via
adb/backup.)

---

## Module / package layout

Single `:app` module; the **`transport/` package is the isolation seam** — both
controllers only touch a (stream-based) `BridgeLink`. If the loopback approach is
ever blocked too, swap `loopback/` and nothing else changes.

```
eu.nosini.unifiedshim
├── role/          RoleDetector, Role, ServiceLauncher
├── common/        Config, Logx, Notifications
├── transport/     ← rip-out seam (cross-profile loopback)
│   ├── protocol/  Frame, Protocol
│   ├── Auth       (pairing handshake and session keys)
│   ├── BridgeLink (stream-based, transport-agnostic)
│   └── loopback/  LoopbackServer (candidate-walking bind), LoopbackClient (owner one-shot)
├── distributor/   (distributor role) RegisterReceiver, LinkActivity, DistributorService,
│                   DistributorController, EndpointStore, AppMessenger, UnifiedPush, OwnerNudger
├── owner/         (owner role) OwnerPushReceiver (UP connector), OwnerBridge, OwnerStore, PushOutbox,
│                   NudgeListener (holder-based nudge listener),
│                   OwnerListenerService (optional always-on FGS holder)
├── boot/          BootReceiver (boot broadcasts skip Private Space; see setup below)
└── ui/            MainActivity (status + role config + distributor picker + manual sync)
```

---

## Build & install

GitHub Actions builds an APK on every push to `main` and signs it when the
signing secrets are configured. Publishing a `v*` tag requires signing. The
tag must match `versionName` and still point to the built commit at publication.
Only new releases and empty drafts are eligible. Hyphenated versions are
prereleases, and older maintenance versions keep the latest stable release in place.
The workflow needs two repository secrets:

- `SIGNING_KEYSTORE_BASE64` — the keystore, base64-encoded (`base64 -w0 release.jks`)
- `SIGNING_STORE_PASSWORD` — its password (PKCS12, so it's also the key password)

The key alias is `unifiedshim`. It also needs a repository variable,
`SIGNING_CERT_SHA256` — the SHA-256 of the signing certificate, printed by
`keytool -list -v` or `apksigner verify --print-certs`, which the workflow checks
against the built APK. Only `main` and `v*` tag builds are signed; other branches
and forks build unsigned.

The build job uploads `unified-shim-$version-unsigned.apk`. A separate job with
no checkout or Gradle cache signs the APK and uploads `unified-shim-$version.apk`
when signing is enabled. Non-tag builds include the short commit hash, for
example `unified-shim-0.6.0-abc1234.apk` and
`unified-shim-0.6.0-unsigned-abc1234.apk`.

To build locally (Gradle 8.14.2 / AGP 8.7.3 / Kotlin 2.1.0), point `sdk.dir` in
`local.properties` or `ANDROID_HOME` at an Android SDK and put the signing details
in a gitignored `keystore.properties` next to `settings.gradle.kts`:

```properties
storeFile=release.jks
storePassword=...
keyAlias=unifiedshim
```

Without `keystore.properties`, `assembleRelease` writes
`app/build/outputs/apk/release/app-release-unsigned.apk`, which can't be installed
as is — install the signed APK from CI, or add the file above. An incomplete
`keystore.properties` (missing password or alias, or a `storeFile` that doesn't
exist) fails the build with a clear error.

```bash
./gradlew :app:assembleRelease
adb install -r app/build/outputs/apk/release/app-release.apk                 # owner profile
adb install -r --user <PRIVATE_USER_ID> app/build/.../app-release.apk        # private space
```

Find the private space user id with `adb shell pm list users`.

Both profiles must run the **same** signed APK: the cross-profile auth handshake
includes the signing certificate digest, so a debug-signed and a release-signed copy
won't pair. Switching signing (e.g. from an earlier debug install) requires an
**uninstall first** in each profile (`adb uninstall [--user N] eu.nosini.unifiedshim`),
since Android won't update across different signers.

The bridge uses the current signing certificate. A signing key rotation requires
updating all profiles together, even if Android accepts the signing lineage.

### Upgrading from 0.5.x or 0.6.0

Update every profile together and [pair the profiles](#pairing). Existing
registrations stay in place. Provisioning and delivery across profiles pause
until pairing completes. Protocol v4 rejects earlier handshakes.

### Upgrading from 0.4.x (`com.tigerlake.unifiedshim`)

0.5.0 changed the application ID to `eu.nosini.unifiedshim`. Android treats it as
a different app, so it installs next to the old one rather than replacing it, and
nothing carries over: settings, registrations and the `INTERACT_ACROSS_USERS`
grant all start fresh. It is also signed with a new key, so it won't pair with a
0.4.x install in another profile. In every profile, uninstall the old ID
(`adb uninstall --user N com.tigerlake.unifiedshim`), install the new APK, redo the
grant below, then pick the shim as distributor again in each UnifiedPush app so it
re-registers and gets a new endpoint.

### Android 17+ (cross-profile loopback permission)

Android 17 (June 2026) gates cross-profile loopback behind
`android.permission.INTERACT_ACROSS_USERS`. The app declares it; it's
`development`-protection, so grant it over ADB (no root) in **every** profile the
app runs in, then restart:

```bash
adb shell pm grant --user 0  eu.nosini.unifiedshim android.permission.INTERACT_ACROSS_USERS
adb shell pm grant --user 10 eu.nosini.unifiedshim android.permission.INTERACT_ACROSS_USERS
adb shell am force-stop --user 10 eu.nosini.unifiedshim
```

(Use your profile user ids from `pm list users` in place of `10`.) On Android
16 and earlier this isn't needed — loopback crosses profiles freely. On Android
17+ the status screen shows the per-profile grant state (`INTERACT_ACROSS_USERS:
granted` / `MISSING — bridge blocked!` with the exact command), and the loopback
client logs a hint when a connect fails while the grant is missing — the gate
drops packets silently, so a bare connect timeout is otherwise indistinguishable
from a dead listener. Same mechanism the Inter Profile Sharing app uses for the
same OS change.

#### Managed work profiles (Shelter): `no_debugging_features`

The grant itself can fail with
`SecurityException: Shell does not have permission to access user N`. That is not
about the permission — shell is locked out of the profile entirely by the
`no_debugging_features` restriction (`DISALLOW_DEBUGGING_FEATURES`; verify under
"Device policy restrictions" in `adb shell dumpsys user`). Managed provisioning
sets it on work profiles by default and Shelter, as profile owner, never clears
it. Shelter's cross-profile toggles (intents/contacts/file shuttle) are unrelated
and don't help. Ways out:

- **Root** — a root shell bypasses the shell-user check:
  `adb shell su -c 'pm grant --user N eu.nosini.unifiedshim android.permission.INTERACT_ACROSS_USERS'`
- **Island** instead of Shelter — it permits debugging inside its profile, so the
  normal `pm grant --user N` works.
- **A custom/forked profile owner** that calls
  `DevicePolicyManager.clearUserRestriction(DISALLOW_DEBUGGING_FEATURES)`. The
  owner app of an existing profile can't be swapped (different signer), so this
  means re-provisioning the profile.

Without one of these, a restricted work profile cannot join the bridge on
Android 17+ (all other profiles are unaffected).

### Pairing

1. Open UnifiedShim in the owner profile and tap **Show pairing code**.
   The first tap generates a code. Later taps show the same code.
2. In each trusted distributor profile, tap **Enter pairing code**, type or
   paste the 48 case-sensitive characters, then tap **Save**. Spaces between
   groups are optional. Use **Copy** only with a trusted clipboard and keyboard.
   If a profile blocks clipboard sharing, enter the code manually.
3. Return to the owner profile and tap **Sync now**. Check **Last sync** for
   an answer from the port shown in the distributor profile.

Each profile stores the code in private app preferences. If a code leaks or a
profile leaves the group, tap **Show pairing code** then **Replace** in the
owner profile. Enter the new code in every remaining distributor profile.

### Setup

No port configuration is needed.

- Owner: install the **ntfy app**, point it at your ntfy server, then open
  UnifiedShim and tap **Use: io.heckel.ntfy** to select it as distributor. Ports are
  auto-discovered (see [Port auto-discovery](#port-auto-discovery)).
  After reinstalling ntfy or clearing its data, tap **Use: io.heckel.ntfy** again.
  This requests fresh endpoints for active registrations as each profile reconnects.
- Distributor profile (private space or work profile): open UnifiedShim to
  start the listener. It selects a port automatically. Pick **UnifiedShim** as
  the UnifiedPush distributor in each push app.
- Whenever a UP app creates a new registration (e.g. you add a mail account),
  **open the owner UnifiedShim once** so it provisions that registration's
  endpoint (the distributor can't wake a sleeping owner). With
  [auto-provision](#auto-provision-optional) on, even this step is automatic.

**After a reboot or profile lock**, unlock Private Space and open UnifiedShim
inside it. Android stops apps when Private Space locks and skips the boot
broadcast there. If a work profile resumes without the bridge notification,
open UnifiedShim in that profile too. With Auto-provision off, open UnifiedShim
in the main profile afterwards to flush queued pushes and provision pending
registrations.

Logs: `adb logcat -s ushim`.

---

## Constraints honored / caveats

- **The owner shim never connects to ntfy.sh.** It is a UnifiedPush connector to
  the ntfy app; the ntfy app owns the single radio + FGS in the owner profile.
- **No persistent component in the owner profile beyond the ntfy app** — unless the
  optional [auto-provision](#auto-provision-optional) listener is enabled. Our owner
  shim is otherwise woken on demand by UnifiedPush broadcasts.
- **TCP loopback, not unix sockets.** Filesystem-path sockets fail under
  per-profile storage isolation, and abstract-namespace sockets are SELinux-blocked
  cross-profile (MLS `connectto` denial). Loopback TCP crosses the shared netns;
  quarantined behind `transport/loopback/`.
- **Private FGS is mandatory and uses `specialUse`** (not `dataSync`, which is
  capped at 6h/day on API 35).
- **Binary-safe end to end.** Payloads are RFC 8291 (aes128gcm) encrypted; the
  `PUSH` frame and `EXTRA_BYTES_MESSAGE` keep them byte-exact, and connector 2.5.0
  reads them via `getByteArrayExtra`. The receiving app decrypts with its own key.
  The bridge drops payloads over 64 KiB to leave room in Android’s shared Binder buffer.
- **First provisioning of a new registration needs the owner app opened once** — the
  private side can't wake a sleeping owner. Subsequent pushes flow automatically.
  The optional [auto-provision](#auto-provision-optional) listener removes even this
  one manual step, at the cost of a persistent owner-profile FGS.
- **Queued delivery.** The main profile saves each push in SQLite before
  forwarding it and removes it on acknowledgement. A failed connection leaves
  the push queued for the next session. Each identified profile can queue 256
  pushes. Registrations without a known profile share a separate 256 slots.
  Overflow discards the oldest push in that queue. The main screen shows the
  queue size and cumulative drop count. Unregistering clears that token’s queue.
  The distributor remembers the last 1,024 delivered IDs in memory. A retry
  after a restart or after an ID expires can reach the app twice.
- **A REGISTER is persisted even if the distributor FGS can't start** from the
  background — `RegisterReceiver` writes the pending registration to the store
  directly, so it isn't lost to the background-FGS-start restriction; the owner's
  next reconcile provisions it.
