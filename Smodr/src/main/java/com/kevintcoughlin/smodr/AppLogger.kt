package com.kevintcoughlin.smodr

import android.util.Log

/**
 * Shared logging facade that mirrors to logcat and crash reporting. Web addresses in a
 * message are redacted first ([UrlRedaction]): a listener's key in an audio URL must not
 * reach logcat or Crashlytics.
 */
object AppLogger {
    data class Event(
        val name: String,
        val attributes: Map<String, String> = emptyMap(),
    )

    fun info(tag: String, rawMessage: String) {
        val message = UrlRedaction.redactUrlsIn(rawMessage)
        Log.i(tag, message)
        CrashReporter.log("I/$tag: $message")
    }

    fun info(tag: String, event: Event, message: String) {
        val payload = format(event, message)
        Log.i(tag, payload)
        CrashReporter.log("I/$tag: $payload")
    }

    fun warn(tag: String, rawMessage: String) {
        val message = UrlRedaction.redactUrlsIn(rawMessage)
        Log.w(tag, message)
        CrashReporter.log("W/$tag: $message")
    }

    fun warn(tag: String, event: Event, message: String) {
        val payload = format(event, message)
        Log.w(tag, payload)
        CrashReporter.log("W/$tag: $payload")
    }

    fun error(tag: String, rawMessage: String, throwable: Throwable? = null) {
        val message = UrlRedaction.redactUrlsIn(rawMessage)
        Log.e(tag, message, throwable)
        CrashReporter.log("E/$tag: $message")
        if (throwable != null) {
            CrashReporter.recordException(throwable)
        }
    }

    fun error(tag: String, event: Event, message: String, throwable: Throwable? = null) {
        val payload = format(event, message)
        Log.e(tag, payload, throwable)
        CrashReporter.log("E/$tag: $payload")
        if (throwable != null) {
            CrashReporter.recordException(throwable)
        }
    }

    internal fun format(event: Event, message: String): String {
        val safeMessage = UrlRedaction.redactUrlsIn(message)
        return if (event.attributes.isEmpty()) {
            "${event.name}: $safeMessage"
        } else {
            "${event.name}: $safeMessage | " + event.attributes.entries.joinToString(",") {
                val safeValue = UrlRedaction.redactUrlsIn(UrlRedaction.redactUrl(it.value))
                "${it.key}=$safeValue"
            }
        }
    }
}
