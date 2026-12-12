# Changelog

## 1.4.0

- Tags: when the project declared a type for a tag key and a value does not fit it, the server leaves that tag out and applies the others. The SDK now logs the left-out keys (never the values) at warning level; `setTags` still completes with the device's tag set and does not fail.

## 1.3.0

- Dependencies: `androidx.core:core-ktx` 1.18.0 (was 1.15.0), `androidx.recyclerview` 1.4.0, `androidx.swiperefreshlayout` 1.2.0; `firebase-messaging` stays on 25.1.3 (26 needs minSdk 24). Apps now need `compileSdk` 36 and Android Gradle Plugin 8.9.1 or newer (what `core` 1.18 requires).
- The SDK is built with Android Gradle Plugin 9.5, Gradle 9.9 and Kotlin 2.5, and published at Kotlin language/API level 2.2 with `kotlin-stdlib` 2.2.0: apps need Kotlin 2.1 or newer (was 2.0).

## 1.2.1

- Inbox: `InboxView` / `InboxStore` state changes are delivered on the main thread; before, they arrived on the worker thread and the inbox screen could stay on its spinner.
- Registration sends `app_version`, `os_version` and `device_model`, so the dashboard shows them.

## 1.2.0

- Launch URL: a tap on the notification body (not an action button) opens the push's `pushee_url` with `Intent.ACTION_VIEW` (http/https in the browser or the app's App Links, any other scheme as a deep link), for notifications the SDK built and for the background tap through FCM's own notification. Unsafe URLs (`javascript:`, `data:`, `file:`, `content:`, `intent:`, empty, relative, unparsable, http(s) without a host or with credentials) are refused and logged, never opened. `clicked` is reported as before.
- New option `PusheeOptions.openLaunchUrl` (Java: `PusheeOptions.Builder.openLaunchUrl(boolean)`), default true; false keeps opening the launcher activity.
- New fields on `PusheeNotification`: `launchUrl: String?` (the received `pushee_url`) and `silent: Boolean`. `pushee_url` is no longer stripped from `PusheeNotification.data`.
- Silent pushes (data only, `pushee_silent: "true"`): never shown (also not when `foregroundNotificationFilter` allows it); the received listeners get them with `silent = true`, also when the app is in the background. `received` is reported as for other pushes.
- Foreground notifications apply `pushee_large_icon` (a drawable name of the app or an https URL; failure means no large icon), `setGroup()` with `pushee_group`, and post a summary notification (`pushee_group_summary`, inbox style, id stable per group) once the group has more than one active notification.
- New in `pushee-core`: `LaunchUrl` (`safe`, `toOpen`), `PusheeLargeIcon`, `AndroidDisplay`, `Payload.isSilent` and the `Payload.KEY_*` constants.

## 1.1.0

- First public release on Maven Central (`io.pushee:pushee-android`, `io.pushee:pushee-core`).
- Removed: base URL option (`PusheeOptions.baseUrl`, `PusheeOptions.Builder.baseUrl`, `PusheeOptions.DEFAULT_BASE_URL`, `EngineConfig.baseUrl`, the `baseUrl` argument of `ApiClient`); the SDK always talks to https://pushee.io.
- Message Center (inbox): `Pushee.inbox.list(limit, cursor, unreadOnly)`, `unreadCount()`, `markRead(id)`, `markUnread(id)`, `markAllRead()`, `delete(id)` (a 404 counts as deleted), and an observable unread count (`addUnreadCountListener`, `currentUnreadCount`) refreshed on foreground, when a Pushee push arrives and after mutations. Inbox calls follow the device retry rules (at most 3 attempts, `Retry-After` up to 30 s, one re-registration after a 401) and wait up to 15 s for the first registration.
- `PusheeInboxView`: a drop-in, theme-aware inbox screen (RecyclerView) with pull-to-refresh, paging, mark all read, swipe to delete, TalkBack actions, and empty, loading and error states; `PusheeInboxStore` holds its state for custom UIs. The library now depends on `androidx.recyclerview` and `androidx.swiperefreshlayout`.
- New error code `not_registered`.
- Fixed: `Pushee.init` called from an activity that is already in the foreground (a cross-platform bridge that starts the SDK late, such as the Capacitor plugin) now counts that activity as started and resumed, so the first in-app message session starts at once and messages can be shown on it.

## 1.0.0 (not published)

- In-app messages (`Pushee.inAppMessages`): sessions, fetching with `ETag` / `304` and an offline cache, `session_start` / `event` / `trigger` / `session_time` conditions, frequency (`once`, `every_session`, `interval`, `max_times`) combined with the server's state, priority selection, one message at a time, `addTrigger` / `addTriggers` / `removeTrigger` / `clearTriggers` / `triggerEvent`, `pause` / `resume`, a click listener, `impression` / `click` / `dismiss` events through the persisted queue, and the five layouts drawn with plain Views (light and dark colors, https images, banners that let touches through). Button actions: dismiss, open URL, deep link, request push permission, set tag, track event.

- First release: registration with the FCM token, Keystore-encrypted device secret, identity (login/logout, identity verification with a hash provider), tags, custom events with batching and attribution, delivery events (`received`, `clicked` with the button id), foreground notifications with image, buttons and channel, notification listeners, privacy consent mode, in-app push opt-out, a persisted offline queue with the contract's retry rules, a sample app and Maven Central publishing configuration.
