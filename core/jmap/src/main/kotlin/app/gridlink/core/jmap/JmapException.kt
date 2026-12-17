package app.gridlink.core.jmap

/**
 * Any failure talking to a JMAP server (transport, HTTP, parsing, or a JMAP-level
 * error). [httpCode] carries the HTTP status when the failure was an HTTP response
 * (null for transport/parse errors) — autodiscovery uses it to tell "reached the
 * server but the credentials were rejected" (401/403) from "no server here".
 */
open class JmapException(
    message: String,
    cause: Throwable? = null,
    val httpCode: Int? = null,
    /** The JMAP method-level error type (e.g. "anchorNotFound"), when the failure was one. */
    val errorType: String? = null,
) : Exception(message, cause)

/**
 * The session names no `eventSourceUrl`, so this server has no EventSource to hold open. A fact
 * about the server and not a dropped connection: asking again in five seconds gets the same answer.
 */
class EventSourceNotAdvertisedException : JmapException("Server does not advertise an eventSourceUrl")
