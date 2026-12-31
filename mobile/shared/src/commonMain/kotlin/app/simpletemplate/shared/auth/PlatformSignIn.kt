package app.simpletemplate.shared.auth

import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import software.appletree.signin.SignInClient
import software.appletree.signin.TokenStore
import software.appletree.signin.Tokens

/**
 * Sign-in to the platform (Evolve, ADR 0121; docs/platform.md "Sign-in"): the stack's one token
 * scheme, OAuth 2.1 with PKCE in the system browser and rotating refresh tokens, done by the shared
 * kit `stack/shared/mobile-signin` (`software.appletree.signin.SignInClient`, copied by
 * `bin/check-shared`; never edit it here). [clientId] is this app's registered public client
 * (`<app>-android`, registered on the server with `python -m app.cli oauth-client`) and
 * [redirectUri] its own reverse-DNS scheme.
 */
data class SignInSettings(val clientId: String, val redirectUri: String)

/** The staff realm's paths of the token scheme (stack `docs/api-first.md` 1.3) and the scopes asked. */
object SignInPaths {
    const val AUTHORIZE = "/admin/oauth/authorize"
    const val TOKEN = "/api/v1/oauth/token"
    const val REVOKE = "/api/v1/oauth/revoke"
    const val SCOPE = "read write"
}

/** The account's tokens, kept in its session (encrypted with the rest of it). Cleared: the account ends. */
class SessionTokens(private val sessions: SessionHolder) : TokenStore {
    override fun load(): Tokens? = sessions.account?.let { Tokens(it.accessToken, it.refreshToken, it.expiresAt) }

    override fun save(tokens: Tokens?) {
        if (tokens == null) sessions.endAccount() else sessions.updateTokens(tokens.access, tokens.refresh, tokens.expiresAt)
    }
}

/** Tokens of a sign-in in progress, before there is an account to keep them in. */
class HeldTokens(var tokens: Tokens? = null) : TokenStore {
    override fun load(): Tokens? = tokens

    override fun save(tokens: Tokens?) {
        this.tokens = tokens
    }
}

/** Makes the kit's client for the platform at the address in use now, over [engine]. */
class PlatformSignIn(
    engine: HttpClientEngine,
    private val settings: SignInSettings,
    private val server: () -> String,
) {
    // The kit's requirement: a client that does not follow redirects and sees every status itself.
    private val http = HttpClient(engine) {
        followRedirects = false
        expectSuccess = false
    }

    fun client(store: TokenStore): SignInClient = SignInClient(
        http, store, server().trimEnd('/'), settings.clientId, settings.redirectUri,
        SignInPaths.AUTHORIZE, SignInPaths.TOKEN, SignInPaths.REVOKE, SignInPaths.SCOPE,
    )
}
