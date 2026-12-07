package io.pushee.core

/** Why a Pushee call failed. The wire names match the Expo and Capacitor SDKs' `code` strings. */
public enum class PusheeErrorCode(public val wireName: String) {
    NOT_INITIALIZED("not_initialized"),
    INVALID_TAGS("invalid_tags"),
    INVALID_EVENT("invalid_event"),
    INVALID_ARGUMENT("invalid_argument"),
    UNAUTHENTICATED("unauthenticated"),
    SUBSCRIBER_LIMIT_REACHED("subscriber_limit_reached"),
    REQUEST_FAILED("request_failed"),
    STORAGE_FAILED("storage_failed"),

    /** The app requires privacy consent (`consentRequired`) and it has not been given. */
    CONSENT_REQUIRED("consent_required"),

    /** An inbox call could not wait for the device's first registration (no push token, no network). */
    NOT_REGISTERED("not_registered"),

    /** A feature the platform does not have (Live Activities outside iOS). */
    UNSUPPORTED_PLATFORM("unsupported_platform"),
}

/**
 * An SDK error. Messages are composed by the SDK and never contain the device secret, the push
 * token, the app key, an identity hash or a server response body.
 */
public class PusheeException(
    public val code: PusheeErrorCode,
    message: String,
    /** HTTP status when the error came from the server. */
    public val status: Int? = null,
    /** Field names of a 422 `errors` object (never the submitted values). */
    public val fields: List<String> = emptyList(),
) : Exception(message)
