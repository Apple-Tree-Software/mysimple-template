/*
 * Sign-in for the stack's phone apps (stack/shared/mobile-signin): OAuth 2.1 authorisation code with PKCE in the system browser,
 * rotating refresh tokens, and the rules for the server address a person types. Copied into each app (bin/check-shared,
 * MOBILE_SIGNIN_APPS); never edit a module's copy. Common Kotlin: an iPhone app gives its own actuals.
 *
 * The app supplies: a TokenStore kept encrypted (Android Keystore / iOS Keychain), an HttpClient that does not follow redirects, and
 * the browser (it opens [PendingSignIn.url] and hands the redirect back to [SignInClient.complete]).
 */
package software.appletree.signin

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock

expect fun secureRandomBytes(count: Int): ByteArray

expect fun sha256(data: ByteArray): ByteArray

@OptIn(ExperimentalEncodingApi::class)
fun randomToken(bytes: Int = 32): String = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(secureRandomBytes(bytes))

@OptIn(ExperimentalEncodingApi::class)
fun codeChallenge(verifier: String): String =
    Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).encode(sha256(verifier.encodeToByteArray()))

class SignInError(message: String) : Exception(message)

/** The session has ended on the server: the person signs in again. */
class SignedOut : Exception("Your sign-in has ended. Sign in again.")

data class ServerAddress(val base: String, val secure: Boolean) {
    companion object {
        private val PRIVATE = Regex(
            """^(localhost|127(\.\d{1,3}){3}|10(\.\d{1,3}){3}|192\.168(\.\d{1,3}){2}|172\.(1[6-9]|2\d|3[01])(\.\d{1,3}){2}|.*\.local|.*\.lan|.*\.home\.arpa)$""",
        )

        /** What the person typed as an address: https, or plain http for a server on their own network only. */
        fun parse(typed: String): ServerAddress {
            var text = typed.trim().trimEnd('/')
            if (text.isEmpty()) throw SignInError("Enter your server's address.")
            if ("://" !in text) text = "https://$text"
            val url = runCatching { Url(text) }.getOrElse { throw SignInError("That is not an address.") }
            if (url.host.isBlank() || url.user != null || url.password != null || url.encodedQuery.isNotEmpty() || url.fragment.isNotEmpty()) {
                throw SignInError("Enter just the address, such as gym.example.com.")
            }
            return when (url.protocol.name) {
                "https" -> ServerAddress(text, true)
                "http" -> if (PRIVATE.matches(url.host)) ServerAddress(text, false)
                else throw SignInError("Use https. Plain http is only allowed for a server on your own network.")
                else -> throw SignInError("The address must start with https://")
            }
        }
    }
}

data class Tokens(val access: String, val refresh: String, val expiresAt: Long)

interface TokenStore {
    fun load(): Tokens?
    fun save(tokens: Tokens?)
}

class PendingSignIn(val url: String, val state: String, val verifier: String)

/** [authorizePath] and [tokenPath] are the server's; [clientId] and [redirectUri] are the app's registered public client. */
class SignInClient(
    private val http: HttpClient,
    private val store: TokenStore,
    val server: String,
    private val clientId: String,
    private val redirectUri: String,
    private val authorizePath: String,
    private val tokenPath: String,
    private val revokePath: String,
    private val scope: String,
) {
    private val refreshing = Mutex()

    val signedIn: Boolean get() = store.load() != null

    /**
     * The address to open in the browser. [prompt] is OpenID Connect's: `"login"` asks the person to sign in again even when the
     * browser is still signed in, for what the server lets only a sign-in made in the last five minutes do (api-first.md 1.3,
     * `fresh`: a 403 `reauthentication_required`); null (the default) sends none.
     */
    fun begin(prompt: String? = null): PendingSignIn {
        val verifier = randomToken(48)
        val state = randomToken(24)
        val query = (listOf(
            "response_type" to "code", "client_id" to clientId, "redirect_uri" to redirectUri, "code_challenge" to codeChallenge(verifier),
            "code_challenge_method" to "S256", "state" to state, "scope" to scope,
        ) + listOfNotNull(prompt?.let { "prompt" to it })).joinToString("&") { (k, v) -> "$k=${v.encodeURLParameter()}" }
        return PendingSignIn("$server$authorizePath?$query", state, verifier)
    }

    /** The redirect the browser came back with. Refused unless its state is the one this sign-in began with. */
    suspend fun complete(pending: PendingSignIn, redirect: String, deviceLabel: String) {
        if (!redirect.startsWith("$redirectUri?")) throw SignInError("That is not this app's sign-in address.")
        val params = io.ktor.http.parseQueryString(redirect.substringAfter('?').substringBefore('#'))
        if (params["state"] != pending.state) throw SignInError("That sign-in did not start here. Try again.")
        params["error"]?.let { throw SignInError("The server refused the sign-in ($it).") }
        val code = params["code"] ?: throw SignInError("The server sent no sign-in code.")
        token(
            mapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirectUri, "client_id" to clientId,
                "code_verifier" to pending.verifier, "device_label" to deviceLabel),
        )
    }

    private suspend fun token(form: Map<String, String>) {
        val response = http.post("$server$tokenPath") {
            contentType(ContentType.Application.FormUrlEncoded)
            setBody(form.entries.joinToString("&") { "${it.key}=${it.value.encodeURLParameter()}" })
        }
        val body = runCatching { Json.parseToJsonElement(response.bodyAsText()).jsonObject }.getOrNull()
        if (response.status.value != 200 || body == null) {
            if (form["grant_type"] == "refresh_token" && response.status.value == 400) {
                store.save(null)
                throw SignedOut()
            }
            throw SignInError(body?.get("detail")?.jsonPrimitive?.content ?: "Sign-in failed (${response.status.value}).")
        }
        val expires = body["expires_in"]?.jsonPrimitive?.content?.toLongOrNull() ?: 600
        store.save(Tokens(body.getValue("access_token").jsonPrimitive.content, body.getValue("refresh_token").jsonPrimitive.content,
            Clock.System.now().epochSeconds + expires))
    }

    /** A usable access token, refreshed (once, however many callers ask at once) when it is nearly over. */
    suspend fun accessToken(refused: String? = null): String = refreshing.withLock {
        val now = store.load() ?: throw SignedOut()
        if (now.access != refused && now.expiresAt - 30 > Clock.System.now().epochSeconds) return@withLock now.access
        token(mapOf("grant_type" to "refresh_token", "refresh_token" to now.refresh, "client_id" to clientId))
        store.load()?.access ?: throw SignedOut()
    }

    /** Signs this device out on the server (best effort) and forgets the tokens. */
    suspend fun signOut() {
        runCatching {
            val access = accessToken()
            http.post("$server$revokePath") { header("Authorization", "Bearer $access") }
        }
        store.save(null)
    }
}
