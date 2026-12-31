package app.simpletemplate.shared

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Where the platform's address is kept on the phone (the platform supplies it). */
interface ServerAddressStore {
    fun load(): SavedServerAddress?
    fun save(address: SavedServerAddress)
}

/** [issuer] is kept from versions before 0.3.0 (a Zitadel address) and no longer used. */
data class SavedServerAddress(val baseUrl: String, val issuer: String? = null)

/**
 * The platform's address: the API's base URL, where the app also signs in (the stack's token
 * scheme, [app.simpletemplate.shared.auth.PlatformSignIn]).
 *
 * Release builds use the build's address. In builds where it is [editable] (debug builds: a
 * development server whose LAN address changes), the auditor can change it in the app.
 */
class ServerAddress(
    private val store: ServerAddressStore?,
    defaultBaseUrl: String,
    val editable: Boolean,
) {
    private val saved = if (editable) store?.load() else null
    private val _baseUrl = MutableStateFlow(saved?.baseUrl ?: defaultBaseUrl)
    val baseUrl: StateFlow<String> = _baseUrl.asStateFlow()

    /** Uses [input] as the API's address from the next call. */
    fun change(input: String): String {
        check(editable) { "The server address is fixed in this build" }
        val url = normaliseServerAddress(input) ?: throw IllegalArgumentException("Not a server address: $input")
        if (url != _baseUrl.value) {
            _baseUrl.value = url
            store?.save(SavedServerAddress(url))
        }
        return url
    }
}

/**
 * `192.168.1.10:8081` → `http://192.168.1.10:8081`; keeps an explicit `http://` or `https://`,
 * drops a trailing slash. Null when it is not an address (no host, a space, another scheme).
 */
fun normaliseServerAddress(input: String): String? {
    val text = input.trim()
    if (text.isEmpty() || text.any { it.isWhitespace() }) return null
    val scheme = if ("://" in text) text.substringBefore("://").lowercase() else "http"
    if (scheme != "http" && scheme != "https") return null
    val rest = text.substringAfter("://").trimEnd('/')
    val host = rest.substringBefore('/').substringBefore(':')
    if (host.isEmpty()) return null
    return "$scheme://$rest"
}
