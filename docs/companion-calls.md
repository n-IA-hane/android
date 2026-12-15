# Incoming audio calls on Android

## Try a local call without a PBX or Firebase

Ring an Android phone from Home Assistant, answer with Android Telecom and
hear your own voice through headphones. The demo doorbell uses WebRTC on your
local network. You need a test Home Assistant account and a phone or emulator
with Android 8 or later, a microphone and Telecom support.

### Set up the test server

Follow [Try a call without a PBX](https://github.com/n-IA-hane/core/tree/lab/companion-calls/companion_lab#try-a-call-without-a-pbx)
in [Companion Lab](https://github.com/n-IA-hane/core/tree/lab/companion-calls/companion_lab).
Use a disposable Home Assistant instance with **Mobile App** enabled. Install
both custom integrations, `companion_lab` and `companion_lab_demo`, and restart
the test instance. The built-in Mobile App integration stays unchanged.

### Build and install the minimal app

Start with a clean checkout of the `lab/companion-calls` branch of
`n-IA-hane/android`. Earlier Companion Phone releases use a different call
interface. Use a separate test profile and keep debug logs private.

Use JDK 25, Android SDK 37.2, NDK 29.0.14206865 and CMake 4.1.2. The first
build downloads dependencies. The repository's mock Google Services file
satisfies the build plugin without a Firebase project.

Run these commands from the repository root with one x86_64 emulator
connected through ADB.

```sh
cp -n .github/mock-google-services.json app/google-services.json
./gradlew -Pabis=x86_64 :app:assembleMinimalDebug
adb install app/build/outputs/apk/minimal/debug/app-minimal-debug.apk
```

For an ARM64 phone, replace `-Pabis=x86_64` with `-Pabis=arm64-v8a`.
The minimal debug package is `io.homeassistant.companion.android.minimal.debug`.

### Ring the phone

1. Add the test server in Companion. On Android 17 or later, grant local
   network access for a local server. A successful login alone does not mean
   the background connection can run.
2. In **Settings > Companion app**, select the test server. On a server you
   trust, check that **Security > Remotely control app & device** is enabled.
   This setting also allows remote commands from that server.
3. Open **Persistent connection**, choose **Always**, then enable
   **Incoming calls**. Grant notification and microphone permissions.
   The minimal app defaults to **Always**. The full app defaults to **Never**,
   which hides the call switch until you select a connection policy.
4. As a Home Assistant administrator, open **Developer tools > Actions**.
   Run `companion_lab_demo.notice` for the newly registered device. Look for
   **Companion Lab is connected** in Android notifications.
5. Put on headphones. Run `companion_lab_demo.ring` for the same device.
   Answer within 30 seconds and speak. To test two phones, select both
   registered devices. The first to connect hears the echo and the other
   stops ringing. Declining on one phone leaves the other ringing.
6. Hang up on Android or run `companion_lab_demo.cancel`. Turn off
   **Incoming calls** to withdraw the subscription for this server.

## What happens on each server

Incoming calls are off by default for each server. Removing trust clears
that server's choice. Each enabled server uses its existing authenticated
Local Push WebSocket. This client requires both `notify` and `calls.audio`
in version 1 of `companion_lab/subscribe`. Ordinary Local Push notifications
keep using their existing route. Leave calls off on servers without the lab
integration. There is no fallback to the earlier Companion Phone call
protocol. We have not tested an older server and a lab server on the same
phone.

If Home Assistant is starting and returns `unknown_command`, the client waits
once for `integration/wait` on the same connection, for up to 30 seconds.
It retries only after `integration_loaded` is true and the registration still
matches. A denial or timeout ends that attempt.

The phone validates the invitation and asks Home Assistant for the caller
and remaining time with `get`. It deducts the round trip from a monotonic
timer capped at 90 seconds. A replay during ringing requires the same binding,
a fresh check and a new manual answer within the original deadline. Old
notification buttons cannot control a replacement call.

After a manual answer, the app requests the current ICE servers from
`web_rtc/ice_servers` for the native WebRTC module. If lookup fails, it can
try a direct connection. Microphone transmission and playback stay disabled
until `ready` confirms that the provider accepted this phone. System mute
takes precedence over the app control. Losing the socket ends an active
call. The app handles one incoming audio call at a time, without video,
hold or outbound dialing.

## Optional Firebase wake with a private project

Use a separate test profile with **only the lab server** registered. Call
consent is per server, but the full app updates the messaging token on all
registered servers. The `companionCallWake` build flag is off by default.
Enabling it replaces the public push and rate-limit gateways with reserved
`.invalid` addresses for the entire build and disables HTTP body logging.
Ordinary cloud notifications through those gateways will be unavailable.

Register `io.homeassistant.companion.android.debug` in your own Firebase
project. Supply its client `google-services.json` privately to the full debug
variant. The Google Services plugin accepts `app/src/full/debug/google-services.json`.
Keep it out of Git and keep sending credentials on the server. Use an x86_64
emulator with Google Play services for these commands.

```sh
./gradlew -PcompanionCallWake=true -Pabis=x86_64 :app:assembleFullDebug
adb install app/build/outputs/apk/full/debug/app-full-debug.apk
```

Choose **Always** and enable **Incoming calls** as above. The authenticated
`hello` associates the binding with the current user and Mobile App registration
using fingerprints. A new user or webhook needs a fresh subscription.

The demo server alone cannot send FCM. A trusted adapter must
[enrol the live binding](https://github.com/n-IA-hane/core/blob/lab/companion-calls/companion_lab/protocol/README.md)
and a private sender must deliver a high-priority, data-only message with
zero time to live. Send the six fields in the [wake fixture](../common/src/test/resources/companion_lab/vectors.json)
as strings. Only send while the invitation is still ringing and the socket
is disconnected.

The phone checks the push expiry against its clock, then rechecks the
registration, login, permissions and consent. The wake can bring forward
a pending reconnect. Home Assistant sends the live invitation and any
cancellation over the authenticated connection. Push data cannot supply
a caller or answer a call.

## What we measured

In the [Android lab trial](https://github.com/n-IA-hane/core/blob/lab/companion-calls/companion_lab/ANDROID17-FCM.md),
four FCM messages reached an Android 17 Google Play emulator, including one in
forced deep Doze. Telecom reported ringing while the display stayed off.
We woke and unlocked the emulator to answer. The app process stayed alive.
The trial did not cover answering while locked, recovery after process
termination or physical handsets.

The measured APK came from `4b94920bb`. The two later changes added a test
assertion in `44ef15ab2` and simplified the unique registration lookup in
`47318242d`. We checked those changes separately with JVM tests.

## JVM checks

Use the minimal setup for the first two commands and the private full setup
for the third. These tests simulate the platform and media boundaries.

```sh
./gradlew :common:testDebugUnitTest --tests '*NativeCall*' \
  --tests '*WebSocketCoreImplTest*' --tests '*IntegrationRepositoryImplTest*'
./gradlew :app:testMinimalDebugUnitTest \
  --tests '*NativeCall*' --tests '*WebsocketManagerTest*'
./gradlew -PcompanionCallWake=true :app:testFullDebugUnitTest \
  --tests '*NativeCall*' --tests '*WebsocketManagerTest*'
```
