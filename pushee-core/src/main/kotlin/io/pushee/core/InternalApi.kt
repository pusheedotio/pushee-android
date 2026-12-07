package io.pushee.core

/**
 * Marks API that exists for the SDK's own modules (the Android library, the Capacitor bridge,
 * future in-app and inbox modules). It may change without notice; apps should not use it.
 */
@RequiresOptIn(message = "Pushee internal API: for the SDK's own modules only.", level = RequiresOptIn.Level.ERROR)
@Retention(AnnotationRetention.BINARY)
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION, AnnotationTarget.CONSTRUCTOR, AnnotationTarget.PROPERTY)
public annotation class InternalPusheeApi
