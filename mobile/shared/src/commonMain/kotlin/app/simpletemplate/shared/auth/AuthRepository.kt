package app.simpletemplate.shared.auth

import app.simpletemplate.shared.ApiClient
import app.simpletemplate.shared.ApiException
import app.simpletemplate.shared.MeResponse
import app.simpletemplate.shared.sync.PhoneAccounts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import software.appletree.signin.SignInError
import software.appletree.signin.Tokens
import kotlin.uuid.Uuid

/**
 * The local workspace (no account), sign-in to the platform (the stack's token scheme through
 * [PlatformSignIn]), the organisation workspaces of the account, and sign-out (platform contract
 * §2, §3.2). Signing out keeps local data (it is scoped by organisation) and returns to the local
 * workspace if there is one. Signing in as another account removes the previous account's
 * organisation workspaces from the phone ([PhoneAccounts]); the local workspace stays.
 */
class AuthRepository(
    private val api: ApiClient,
    private val sessions: SessionHolder,
    private val signIn: PlatformSignIn,
    /** What the server lists this phone as among the person's signed-in devices. */
    private val deviceLabel: String = "Phone",
    /** The organisation data on this phone and whose it is (none in tests that do not need it). */
    private val phoneAccounts: (() -> PhoneAccounts)? = null,
) {
    val session: StateFlow<Session?> = sessions.session

    /** The signed-in account, whichever workspace is open (null: none). */
    val account: Session? get() = sessions.account

    /** The local workspace, if one was set up on this phone. */
    val local: Session? get() = sessions.local

    /** A sign-in that stopped for a decision about another account's unsent changes ([UnsentChangesException]). */
    private var held: Tokens? = null

    /** Starts using the app without an account: the user and their organisation, on this phone. */
    fun startLocal(name: String, organisation: String, timezone: String): Session =
        localSession(name, organisation, timezone).also { sessions.setLocal(it) }

    /**
     * Signs in: the platform's sign-in page in the system browser (the person types nothing in the
     * app), the code exchanged for tokens, the memberships read. Opens the first organisation
     * workspace; with no membership the local workspace stays open and [SignInResult.workspaces] is
     * empty (the caller offers to make an organisation of the local workspace: WorkspaceAttach).
     *
     * Signing in as another account than the one the phone's organisation data belongs to
     * removes that data (the local workspace stays). If some of it was not sent, nothing is
     * signed in and [UnsentChangesException] says whose it is, unless [discardUnsent]; the tokens
     * are kept for the next call, so deciding does not open the browser again ([forgetSignIn]).
     * [prompt] `login` makes the sign-in page ask again even if the browser is signed in (another
     * person signing in on this phone).
     */
    suspend fun signIn(browser: OidcBrowser, discardUnsent: Boolean = false, prompt: String? = null): SignInResult {
        if (prompt != null) held = null
        val reused = held != null
        val tokens = held ?: authorize(browser, prompt)
        held = tokens
        val me = try {
            api.me(tokens.access)
        } catch (e: ApiException) {
            held = null
            if (reused && e.status == 401) return signIn(browser, discardUnsent, prompt) // the kept sign-in ran out
            throw e
        }
        val workspaces = me.workspaces()
        handOver(me.user.id.toString(), me.user.name, me.user.email, workspaces, discardUnsent)
        held = null
        val base = Session(
            userId = me.user.id,
            email = me.user.email,
            name = me.user.name,
            organisationId = workspaces.firstOrNull()?.organisationId ?: me.user.id,
            organisationName = workspaces.firstOrNull()?.name ?: me.user.name,
            organisationTimezone = workspaces.firstOrNull()?.timezone ?: (local?.organisationTimezone ?: "UTC"),
            accessToken = tokens.access,
            refreshToken = tokens.refresh,
            expiresAt = tokens.expiresAt,
            workspaces = workspaces,
        )
        if (workspaces.isEmpty()) {
            sessions.saveAccountOnly(base)
        } else {
            sessions.set(base.openIn(workspaces.first()))
        }
        api.sessionChanged()
        return SignInResult(base, workspaces)
    }

    /** The person cancelled after [UnsentChangesException]: the sign-in it held is dropped. */
    fun forgetSignIn() {
        held = null
    }

    /** The organisation data on this phone passes to the account signing in (see [accountChange]). */
    private suspend fun handOver(userId: String, name: String, email: String, workspaces: List<Workspace>, discardUnsent: Boolean) {
        val accounts = withContext(Dispatchers.IO) { phoneAccounts?.invoke() } ?: return
        val change = accountChange(
            accounts.owner(), userId, workspaces.map { it.organisationId.toString() }.toSet(),
            accounts.workspaces(sessions.local?.organisationId),
        )
        when (change) {
            AccountChange.Same -> Unit
            is AccountChange.HandOver -> accounts.purge(change.purge)
            is AccountChange.Unsent -> if (discardUnsent) accounts.purge(change.purge) else throw UnsentChangesException(change.previous, change.changes)
        }
        accounts.setOwner(DataOwner(userId, name, email))
    }

    /**
     * A fresh sign-in for an approval (contract §2: within five minutes; the server answers
     * `403 reauthentication_required`): the sign-in page asks again (`prompt=login`) and the new
     * tokens count as a sign-in made just now.
     */
    suspend fun reauthenticate(browser: OidcBrowser) {
        sessions.account ?: error("Not signed in")
        val client = signIn.client(SessionTokens(sessions))
        val pending = client.begin(prompt = "login")
        client.complete(pending, browser.authorize(pending.url), deviceLabel)
        api.sessionChanged()
    }

    private suspend fun authorize(browser: OidcBrowser, prompt: String?): Tokens {
        val store = HeldTokens()
        val client = signIn.client(store)
        val pending = client.begin(prompt)
        client.complete(pending, browser.authorize(pending.url), deviceLabel)
        return store.tokens ?: throw SignInError("The server sent no sign-in tokens.")
    }

    /** Opens one of the account's organisations. */
    fun open(workspace: Workspace) {
        val account = sessions.account ?: return
        sessions.set(account.openIn(workspace))
    }

    /** Opens the local workspace; the account stays signed in. */
    fun openLocal() {
        sessions.local?.let { sessions.set(it) }
    }

    /**
     * Refreshes the account's workspaces from `GET /api/v1/me` (an invitation accepted on the web).
     * A workspace that is no longer listed stays open until its sync receives the platform's
     * wipe for it (contract §5), which then removes it ([workspaceRemoved]).
     */
    suspend fun refreshWorkspaces(): List<Workspace> {
        val me = api.me()
        val account = sessions.account ?: return emptyList()
        val workspaces = me.workspaces()
        val updated = account.copy(workspaces = workspaces, name = me.user.name, email = me.user.email)
        val current = sessions.current
        if (current != null && !current.isLocal) {
            val open = workspaces.firstOrNull { it.organisationId == current.organisationId }
            if (open != null) sessions.set(updated.openIn(open)) else sessions.saveAccountOnly(updated)
        } else {
            sessions.saveAccountOnly(updated)
        }
        return workspaces
    }

    /**
     * The platform took the organisation away from this device (a wipe: the membership ended).
     * Its data is gone already; the workspace leaves the switcher, and if it was open the local
     * workspace opens instead (or the account's next organisation, or the welcome screen).
     */
    fun workspaceRemoved(orgId: Uuid) {
        val account = sessions.account ?: return
        val remaining = account.workspaces.filterNot { it.organisationId == orgId }
        val updated = account.copy(workspaces = remaining)
        val current = sessions.current
        if (current == null || current.isLocal || current.organisationId != orgId) {
            sessions.saveAccountOnly(updated)
            if (current != null && !current.isLocal) sessions.set(current.copy(workspaces = remaining))
            return
        }
        val local = sessions.local
        when {
            local != null -> { sessions.saveAccountOnly(updated); sessions.set(local) }
            remaining.isNotEmpty() -> sessions.set(updated.openIn(remaining.first()))
            else -> { sessions.saveAccountOnly(updated); sessions.clear() }
        }
    }

    /**
     * Ends the account on this device; its data stays on the phone (and stays this account's:
     * another account signing in removes it). Back to the local workspace. The server is told
     * (the device signed out) when it can be reached; offline, the account still ends here.
     */
    suspend fun signOut() {
        if (sessions.account == null) return
        runCatching { signIn.client(SessionTokens(sessions)).signOut() }
        if (sessions.account != null) sessions.endAccount()
        api.sessionChanged()
    }
}

data class SignInResult(val account: Session, val workspaces: List<Workspace>)

internal fun MeResponse.workspaces(): List<Workspace> = memberships.map {
    Workspace(it.organisation.id, it.organisation.displayName, it.organisation.timezone, it.kind, it.roles)
}
