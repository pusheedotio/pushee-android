# Pushee Android SDK (Kotlin)

[![CI](https://github.com/pusheedotio/pushee-android/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/pusheedotio/pushee-android/actions/workflows/ci.yml)

Push notifications for native Android apps through [Pushee](https://pushee.io), the EU-hosted OneSignal alternative. Firebase Cloud Messaging delivers the pushes; the SDK registers the device, shows the notification (image, up to three buttons, your channel), reports `received` / `clicked`, keeps tags, identity and custom events in a queue that survives restarts, offers a Message Center (inbox) with a drop-in view, and follows every rule of the Pushee device API contract.

- `io.pushee:pushee-android`: the Android library (minSdk 23, compileSdk 35, Kotlin, Java-callable).
- `io.pushee:pushee-core`: the platform-independent part (HTTP client, retries, queue, validation, payload parsing). Plain JVM, no dependencies; pulled in by `pushee-android`.

## Install

```kotlin
// app/build.gradle.kts
dependencies {
    implementation("io.pushee:pushee-android:1.2.0")
}
```

The artifacts are on Maven Central (`mavenCentral()` in the app's repositories). To try a local change, build it from this repository with `./gradlew publishToMavenLocal` and add `mavenLocal()` to the app's repositories.

Firebase: add the Firebase project's `google-services.json` to the app module and apply the `com.google.gms.google-services` Gradle plugin, as for any FCM app. Upload the Firebase service account JSON in the Pushee dashboard (project, Android app). Do not add another `FirebaseMessagingService`: FCM delivers to one service only (see [Your own FCM handling](#your-own-fcm-handling)).

## Start

```kotlin
class App : Application() {
    override fun onCreate() {
        super.onCreate()
        Pushee.init(this, PusheeOptions(appKey = "pk_your_public_app_key"))
    }
}
```

Call `init` in `Application.onCreate()`: the SDK then sees the tap that launched the app, and FCM token callbacks find it running. The app key is public by design; never put a REST key (`sk_...`) in an app. `appIdentifier` defaults to the application id, which must match the Android app in the Pushee project (otherwise registration answers 404 and the SDK logs it).

Java:

```java
Pushee.init(this, new PusheeOptions.Builder("pk_your_public_app_key").build());
```

## Permission

Android 13+ needs the `POST_NOTIFICATIONS` runtime permission. The SDK registers without it (with `notifications_enabled: false`, so the device has an identity and tags) and registers again when the answer changes. Ask at a good moment:

```kotlin
val permitted = Pushee.requestPermission(activity).await()
```

The SDK re-checks the permission (including the user turning notifications off in system settings) every time the app comes to the foreground.

## Users, tags and events

Calls that talk to the server return a `PusheeTask`: `await()` it in a coroutine, add `onComplete { result -> }` (main thread), or ignore it. Ignored calls still run: they wait in a queue while the device is offline or not yet registered, are retried with backoff, and survive the app being killed.

```kotlin
Pushee.login("user-42")                                   // after your own login
Pushee.login("user-42", identityHash = hashFromYourBackend) // with identity verification
Pushee.logout(removeTags = listOf("plan"))                // after logout; the device stays registered
Pushee.setTags(mapOf("plan" to "pro", "level" to 7, "beta" to true))
Pushee.removeTags(listOf("beta"))
Pushee.trackEvent("purchase", mapOf("sku" to "A-1"), 9.99)
```

- Tags: keys `[A-Za-z0-9_.:-]{1,64}` (not `pushee_...`), values strings (256 characters), numbers or booleans; `null` removes a tag. Invalid tags fail at once with `invalid_tags`, without a request.
- Custom events: validated at once (an invalid event fails with `invalid_event` and is never queued), sent in batches of up to 50, dropped after 24 hours in the queue. An event tracked within 24 hours after the user opened a Pushee notification carries that notification's id (outcomes).
- Identity verification: when the project requires it, pass `identityHashProvider` in the options. The SDK calls it (on its background thread; it may block on a network call to your backend) when registration answers `identity.verified: false` and once after the server rejected a stored hash (secret rotated). Compute the hash on your server only.

## Receiving pushes

```kotlin
Pushee.addNotificationOpenedListener { event ->
    event.notification.data["deep_link"]?.let { open(it) }   // event.actionId: the tapped button, or null
}
Pushee.addNotificationReceivedListener { notification -> /* foreground push */ }
```

Listeners run on the main thread. Opens that happened before the first listener was added (the tap that launched the app) are delivered to it, up to 20.

- **Foreground:** the SDK builds the notification itself (title, body, image, up to three buttons from `pushee_actions`) and reports `received`. `PusheeOptions(foregroundNotificationFilter = { false })` keeps it from showing.
- **Background:** FCM shows the push itself, without buttons (platform behaviour). The tap opens the launcher activity with the push's `data` as intent extras; the SDK reports `clicked` for activities created after `init` and, for `ComponentActivity` subclasses, for `onNewIntent` too. Other activities with `launchMode="singleTop"` call `Pushee.handleIntent(intent)` in `onNewIntent`.
- **Taps on notifications the SDK built** go through a small invisible activity that reports the tap and opens the launcher activity with the push's `data` as extras (`PusheeNotificationOpenActivity.EXTRA_ACTION_ID` holds the button id).
- **Launch URL:** a push sent with a launch URL carries it as `notification.launchUrl` (and in `data["pushee_url"]`). A tap on the notification body (not a button) opens it with `Intent.ACTION_VIEW`: http/https in the browser or your App Links, any other scheme as a deep link. `javascript:`, `data:`, `file:`, `content:`, `intent:` and unparsable URLs are never opened. `PusheeOptions(openLaunchUrl = false)` (Java: `.openLaunchUrl(false)`) keeps opening the app instead, so you can route `launchUrl` yourself. The tap is reported either way.
- **Silent pushes** (data only) show nothing; the received listener gets them with `notification.silent == true`, also while the app is in the background.
- **Large icon and groups** (foreground, where the SDK builds the notification): `pushee_large_icon` (a drawable name of your app or an https URL), `pushee_group` (`setGroup`) and a summary notification with `pushee_group_summary` once a group has more than one notification.

### Channels and icon

The SDK creates the channel `pushee_default` (name from the string resource `pushee_default_channel_name`; define it in the app to localise it) and declares it, and a monochrome bell, as FCM's defaults. Override them in the app manifest:

```xml
<meta-data android:name="com.google.firebase.messaging.default_notification_icon"
    android:resource="@drawable/ic_notification" tools:replace="android:resource" />
```

A push sent with `android_channel_id` uses that channel when the app created it (`NotificationManager.createNotificationChannel`), else the default.

## In-app messages

Modals, banners, full-screen takeovers and cards that you create in the dashboard (**In-app messages**) and that the SDK shows inside the running app. They need no notification permission and no FCM. Nothing to set up: they work once `Pushee.init` ran.

```kotlin
val iam = Pushee.inAppMessages

// Local trigger state (memory only, cleared when the process ends): `trigger` conditions match against it.
iam.addTrigger("level", 7)                    // String, Int, Long, Double or Boolean
iam.addTriggers(mapOf("vip" to true, "plan" to "pro"))
iam.removeTrigger("plan")
iam.clearTriggers()

// App events for `event` conditions. Local only, nothing is sent.
iam.triggerEvent("checkout_done")

// Nothing is shown while paused (for example during onboarding or a video).
iam.pause()
iam.resume()

// Called on the main thread for a button tap, before the SDK performs the action.
val subscription = iam.onClick { click ->
    Log.d("app", "${click.messageId} ${click.buttonId} ${click.action}")
}
```

How it works ([in-app messages](https://pushee.io/docs/in-app-messages) has the full model):

- **Session**: starts when the app comes to the foreground for the first time in the process (the first started activity), and again when it comes back after at least 30 minutes in the background. At session start the SDK fetches the list (at most once a minute, `If-None-Match` with the cached `ETag`, the device's language) and evaluates the messages. On the very first launch the device is not registered yet when the first activity starts; the SDK fetches as soon as registration succeeds.
- **Offline**: the list is cached in the SDK's encrypted storage (body, `ETag`, subscriber id) and survives restarts; network errors, 5xx and 429 use the cached list. A 401 registers again once and retries, like every device request.
- **Evaluation** at session start, every `triggerEvent`, every trigger change, `resume()` and when a `session_time` threshold is reached. Conditions: `session_start`, `event`, `trigger` (`eq`, `neq`, `gt`, `lt`, `exists`; `addTrigger("level", 7)` equals `"7"`) and `session_time`. Frequency (`once`, `every_session`, `interval`, `max_times`) uses the larger of the local and the server's shown count and the later last-shown time. One message at a time, the highest `priority` first (ties: the smallest id). The schedule window is re-checked on the device.
- **Layouts**: `modal`, `card` (over a dimmed overlay; a tap outside or the back button closes), `fullscreen`, `banner_top`, `banner_bottom` (a panel window on the activity: touches outside the banner reach your app; swipe to close; `dismiss_after_seconds`). The SDK draws them with plain Views (no Compose, no image library) on the resumed activity, in the message's light or dark colors following the activity's night mode. Images must be `https`; one that cannot be loaded is left out. On a configuration change (rotation, dark mode) the message is shown again on the recreated activity; when its activity is finished otherwise, it is closed and reported as dismissed.
- **Buttons**: `dismiss`; `open_url` and `deep_link` (`Intent.ACTION_VIEW`; a URL of your app's own scheme or an App Link comes back through your intent filters); `request_push_permission` (like `Pushee.requestPermission(activity)`); `set_tag` (through the tags call); `track_event` (a local `triggerEvent`). Every action closes the message.
- **Events**: `impression` when shown, `click` with the button id, `dismiss` for the close button, a tap outside, the back button, a swipe and `dismiss_after_seconds`. They go through the persisted queue with the usual retries (and one re-registration on 401); an event that still cannot be sent after 6 hours is dropped (it only leaves a counter short).
- **Privacy consent**: with `consentRequired` and no consent nothing is fetched, shown, stored or reported. Once consent is given the current session fetches and evaluates.
- A message with a layout, trigger, frequency or action type this SDK version does not know is skipped; the rest of the list stays usable.

## Message Center (inbox)

A notification sent with `"inbox": true` (or "Also save to the in-app inbox" in the composer) also lands in the recipient's inbox, rendered for that recipient. A device whose external id is **verified** shares one inbox with the user's other verified devices (read or deleted on the phone is read or deleted on the tablet); any other device reads its own.

```kotlin
val page = Pushee.inbox.list(limit = 20).await()            // newest first
val older = Pushee.inbox.list(cursor = page.nextCursor).await() // next page while nextCursor != null
Pushee.inbox.list(unreadOnly = true)
val unread = Pushee.inbox.unreadCount().await()
Pushee.inbox.markRead(message.id)                           // completes with the message
Pushee.inbox.markUnread(message.id)
Pushee.inbox.markAllRead()
Pushee.inbox.delete(message.id)                             // an id that is already gone counts as deleted
```

`PusheeInboxMessage` has `id`, `notificationId`, `title`, `body`, `imageUrl` (https only), `data`, `deepLink` (`data.deep_link`), `read`, `readAt`, `createdAt` (ISO 8601) and `createdAtMillis`. Opening a message from the inbox does not report a push `opened` event; track a custom event if you want to count it.

**Unread badge.** `addUnreadCountListener` is called on the main thread with the current count and on every change. While a listener is attached the SDK refreshes the count when the app comes to the foreground, when a Pushee push arrives in the foreground and after a message is marked or deleted (no polling). `Pushee.inbox.currentUnreadCount` is the last known value.

```kotlin
val subscription = Pushee.inbox.addUnreadCountListener { count -> badge.text = count.toString() }
// subscription.remove() when the screen goes away
// As a Flow: callbackFlow { val s = Pushee.inbox.addUnreadCountListener { trySend(it) }; awaitClose { s.remove() } }
```

**Drop-in screen.** `PusheeInboxView` is a plain Android `View` (RecyclerView, no Compose needed; works in Compose through `AndroidView`): unread dot, title, body and relative time, pull-to-refresh, more pages while scrolling, "Mark all read", and empty, loading and error states. Tapping a message marks it read and calls your listener; swiping a message away deletes it; long-press (and the TalkBack actions menu) offers mark read / unread and delete. Colours come from the theme, so it follows light and dark mode. Images are not shown (the SDK has no image loader).

```kotlin
val inboxView = PusheeInboxView(context)
inboxView.setOnMessageClickListener { message -> message.deepLink?.let { openDeepLink(it) } }
setContentView(inboxView)
// Compose: AndroidView(factory = { PusheeInboxView(it).apply { setOnMessageClickListener { m -> ... } } })
```

Texts are the string resources `pushee_inbox_*` (see `pushee/src/main/res/values/pushee_strings.xml`); define the same names in your app to translate them. For your own UI, `PusheeInboxStore(Pushee.inbox)` holds the screen state without any views: `refresh()`, `loadMore()`, optimistic `markRead` / `markUnread` / `markAllRead` / `delete` that roll back when the server refuses, and `subscribe { state -> }`.

**Errors and retries.** Inbox calls are interactive, so they never join the offline queue: network errors, 5xx and 429 are retried up to 3 attempts in total with backoff (honouring `Retry-After` up to 30 seconds), then the task fails with `request_failed` and the screen offers a retry. A 401 registers the device again once and repeats the call. A call made right after launch waits up to 15 seconds for the first registration, then fails with `not_registered`. An unknown or someone else's message id fails with status 404 (except for `delete`); arguments the server would reject (`limit` outside 1 to 50, an empty id) fail at once with `invalid_argument`. With `consentRequired`, inbox calls fail with `consent_required` until consent is given.

## Privacy consent and opt-out

```kotlin
Pushee.init(this, PusheeOptions(appKey = "pk_...", consentRequired = true))
// later, after your consent dialog:
Pushee.setConsentGiven(true)
```

With `consentRequired`, the SDK sends nothing, and stores nothing it would send, until consent is given (persisted). `login` and tags made before that wait in memory; delivery and custom events are dropped. Revoking consent stops all requests; it deletes nothing on the server (erasure: `DELETE /api/v1/subscribers/{id}` from your backend).

`Pushee.setPushEnabled(false)` is an in-app opt-out: the device stays registered with `notifications_enabled: false`, the permission is untouched.

## Backups

The device secret lives in the SharedPreferences file `pushee_secure`, encrypted with an AndroidKeyStore key that is never backed up. Exclude the file from Auto Backup anyway, so a restore on another phone does not bring it along:

```xml
<application
    android:dataExtractionRules="@xml/pushee_data_extraction_rules"
    android:fullBackupContent="@xml/pushee_backup_rules" ...>
```

Apps with their own rules copy the `<exclude domain="sharedpref" path="pushee_secure.xml" />` lines into them.

## Your own FCM handling

FCM delivers to one `FirebaseMessagingService`. To handle other pushes too, extend `PusheeMessagingService`, override `onOtherMessage(message)` (and call `super` in overrides of `onMessageReceived` / `onNewToken`), register the subclass and remove the SDK's:

```xml
<service android:name="io.pushee.android.PusheeMessagingService" tools:node="remove" />
<service android:name=".MyMessagingService" android:exported="false">
    <intent-filter><action android:name="com.google.firebase.MESSAGING_EVENT" /></intent-filter>
</service>
```

## What the SDK does for you

- Device secret: 32 random bytes (base64url), created once and written (and read back) before the first registration; never regenerated for a known token, never logged. A Keystore that cannot be read skips registration for that launch instead of creating a new secret.
- Registration on every launch and on every new FCM token, with the current timezone, language, country and `notifications_enabled`.
- Retries: network errors, timeouts and 5xx with exponential backoff and jitter (1 s, 2 s, 4 s ... capped at 5 minutes); 429 waits for `Retry-After`; waiting calls are retried when the app comes to the foreground or the network is back.
- 401 on tags, identity or events: registers again and retries once. 401 on registration (the server knows the token with another secret): deletes the FCM token and registers with a new one, once per launch.
- 402 `subscriber_limit_reached`: logged once (developer message), no registration for an hour (persisted across launches).
- 404 and 422: never retried; the error carries the field names (never the values).
- Never logs the device secret, the push token, the app key or an identity hash. Log level: `PusheeOptions(logLevel = PusheeLogLevel.DEBUG)`.

## Not available on Android

Live Activities are an iOS feature; the Android SDK has no Live Activity API (the Capacitor and Expo SDKs answer `unsupported_platform` on Android).

## Development

```bash
./gradlew :pushee-core:test          # pure JVM: runs with only a JDK (17+)
./gradlew test assemble lint         # everything, needs the Android SDK (ANDROID_HOME or local.properties)
```

Without an Android SDK the build includes only `:pushee-core`. The wire-format tests replay `pushee-core/src/test/resources/contract-examples.json`, the example blocks of the Pushee device API contract, and `ContractRulesTest` replays `contract-rules.json` (retry rules, tag and event validation, payload parsing, launch URLs); both are copies of the fixtures every Pushee SDK replays.

Publishing (Maven Central, manual): `./gradlew publishAllPublicationsToStagingRepository` writes a signed Maven layout to `build/staging-deploy` when `ORG_GRADLE_PROJECT_signingInMemoryKey` and `ORG_GRADLE_PROJECT_signingInMemoryKeyPassword` are set; zip it and upload it in the Central Portal.

The sample app (`sample/`) puts every call behind a button: `./gradlew :sample:installDebug -PpusheeAppKey=pk_... -PpusheeSampleApplicationId=com.your.app` with your `google-services.json` in `sample/`.

### Not verified on a device

Unit tests cover the wire format and the client rules; these parts need a phone and a Firebase project and have not been run on one yet: the FCM token flow and `deleteToken` recovery, foreground rendering (image, buttons, channel, large icon, group summary), opening the launch URL, the background tap through FCM's own notification, the permission activity, the Keystore store across reinstall and backup restore, the network callback, the in-app message views (the five layouts, light and dark colors, images, banner touch pass-through and swipe, re-showing after rotation), and `PusheeInboxView` on screen (layout, swipe, TalkBack actions, dark mode; its state logic is unit-tested in `PusheeInboxStore`).
