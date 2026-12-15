# Incoming audio calls on Android

This branch is an experiment against the [Companion protocol lab](https://github.com/n-IA-hane/core/tree/lab/companion-calls/companion_lab). It requires a compatible test server and an authorized source of incoming calls. The app keeps the normal Android application ID, registration, login and notification settings for each build variant.

## Try it on a phone

1. Add the test server through normal Companion onboarding. Use a phone with Android 8 or later, a microphone and Android Telecom. On Android 17 and later, allow local network access for a local server. If access is blocked, follow the app’s network permission warning and return to Home Assistant.
2. In Companion settings, select that trusted server and open **Persistent connection**. Choose **Always** to keep listening while the screen is off. Other connection policies also restrict when calls can arrive.
3. Turn on **Incoming calls**. Grant notification and microphone permissions. Calls are off by default for each server.
4. Trigger an incoming audio call on the test server. Use the Android controls to answer or decline. During a call you can mute, switch between available audio devices and hang up. A system mute takes precedence over the app control.
5. Turn off **Incoming calls** to stop listening for calls from that server. Removing trust clears the setting. The existing Local Push notification channel continues to follow its original settings.

Android may restrict foreground services or notifications. A matched registration, network access and a working persistent connection are required. The experiment covers one incoming call at a time. It does not implement video, outbound dialing, hold or call waiting.

## Connection and media lifetime

- The Local Push worker observes the server's existing authenticated WebSocket. Enabling calls adds a version 1 `companion_lab/subscribe` subscription with the current mobile registration and the `notify` and `calls.audio` capabilities. Messages on this subscription are plain notifications or call events. Ordinary notifications continue to use their existing pipeline.
- The client checks the acknowledgement, initial `hello`, binding, invitation ID and timestamp format. Only an authenticated `get` response with a live caller and positive `remaining_ms` can start ringing. The phone caps this at 90 seconds and deducts the round trip using a monotonic timer. A difference between the server and phone clocks cannot suppress a valid invitation or extend its ring time. A second invitation while occupied receives `busy`. A terminal event also suppresses a late duplicate start.
- Only a manual answer and a successful `answer` reply can start negotiation. The existing WebRTC module requests current ICE servers from `web_rtc/ice_servers` on the same connection. It can attempt a direct connection if ICE server lookup is unavailable. Neither microphone transmission nor playback is enabled until `ready` confirms the call is active.
- Opt-out, lost trust, a terminal event or socket loss closes the call locally. A reconnect creates a new subscription. If Home Assistant is still starting and returns `unknown_command`, the client waits once for `integration/wait` on that connection, for up to 30 seconds. Only an explicit `integration_loaded: true` permits one more subscription attempt. A rejected registration is never retried this way. The server may replay an unanswered invitation to the same authenticated registration. If Android is still closing the previous call, the client waits for that slot to be released, then checks the exact binding and invitation with a fresh `get`. The original monotonic deadline remains an upper limit. Answering requires a new manual action. Old notification buttons cannot control the new presentation.
- The app never derives an endpoint from an invitation. It reuses Home Assistant authentication, network selection and connection security. Per-call commands, SDP and ICE candidates stay on the original authenticated socket. The client does not persist call descriptions or temporary relay credentials.

## Optional Firebase wake for a private full build

This experiment is off by default. To test it, configure your own Firebase Android client for the full debug package and use an isolated Home Assistant installation with a matching call delivery adapter. Keep the Firebase client configuration private and all sending credentials on the server. Use a dedicated test profile with only the test server registered. Build with `-PcompanionCallWake=true`. That option substitutes reserved `.invalid` addresses for the public push and rate-limit gateways and disables HTTP body logging. Normal cloud notification delivery through those gateways is unavailable in this test build.

Enable **Always** and **Incoming calls** on the trusted server. The first accepted subscription associates the binding with the current user and Mobile App registration using fingerprints. Turning off incoming calls, removing trust or deleting the server clears this association. A different user or webhook needs a fresh authenticated subscription.

A high-priority FCM data message with the six v1 fields in the [wake fixture](../common/src/test/resources/companion_lab/vectors.json) can advance a pending Local Push reconnect. Each value must be a string. The message expires at its wire deadline and cannot supply a caller, an endpoint or an answer. One short WorkManager request checks the saved registration, login, permissions and consent. The normal Local Push worker still owns the socket and the authenticated invitation. If Android has reclaimed the app process, the request can schedule that same worker again. Android can delay or downgrade push delivery. Force-stopped apps require a manual launch.

## Reproducible checks

Follow the repository's [Android setup](../README.md) for SDK requirements and mock Google Services files. The [shared v1 fixture](../common/src/test/resources/companion_lab/vectors.json) includes the four local delivery traces.

```sh
./gradlew :common:testDebugUnitTest --tests '*NativeCall*' --tests '*WebSocketCoreImplTest*' --tests '*IntegrationRepositoryImplTest*'
./gradlew :app:testMinimalDebugUnitTest --tests '*NativeCall*' --tests '*WebsocketManagerTest*'
./gradlew -Pabis=x86_64 :app:assembleMinimalDebug
./gradlew -PcompanionCallWake=true :app:testFullDebugUnitTest --tests '*NativeCall*'
./gradlew -PcompanionCallWake=true -Pabis=x86_64 :app:assembleFullDebug
```

JVM tests exercise the real protocol adapter and call lifecycle with simulated platform and media boundaries. Verify incoming calls on a device separately, including the lock screen, permission denial, competing answers, cancel during setup, connection loss, audio in both directions and teardown after either party hangs up.
