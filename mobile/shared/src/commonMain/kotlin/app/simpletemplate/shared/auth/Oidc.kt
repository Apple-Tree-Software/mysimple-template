package app.simpletemplate.shared.auth

/**
 * Opens [url] in the system browser (Custom Tabs on Android) and returns the redirect URI it lands
 * on. The sign-in itself is the stack's kit (`software.appletree.signin`, [PlatformSignIn]).
 */
interface OidcBrowser {
    suspend fun authorize(url: String): String
}
