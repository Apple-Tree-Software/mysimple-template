package app.simpletemplate.shared.auth

import app.simpletemplate.shared.ApiClient
import app.simpletemplate.shared.ApiException
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.utils.io.errors.IOException
import kotlinx.coroutines.test.runTest
import software.appletree.signin.SignInError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AuthRepositoryTest {
    private val platform = FakePlatform()
    private val store = InMemorySessionStore()
    private val sessions = SessionHolder(store)
    private val signIn = testSignIn(platform)
    private val api = ApiClient("https://api.test", platform.engine, sessions, signIn)
    private val auth = AuthRepository(api, sessions, signIn, deviceLabel = "Test phone")
    private val browser = FakeBrowser(platform)

    @Test
    fun signInUsesPkceInTheBrowserAndOpensTheFirstOrganisation() = runTest {
        val result = auth.signIn(browser)

        val url = Url(browser.opened.single())
        assertEquals("api.test", url.host)
        assertEquals("/admin/oauth/authorize", url.encodedPath)
        assertEquals("S256", url.parameters["code_challenge_method"])
        assertEquals("simpletemplate-android", url.parameters["client_id"])
        assertEquals("eu.mysimple.simpletemplate:/oidc/callback", url.parameters["redirect_uri"])
        assertEquals("read write", url.parameters["scope"])
        assertEquals(2, result.workspaces.size)
        val session = sessions.current!!
        assertEquals(platform.orgA, session.organisationId)
        assertEquals("Acme Ltd", session.organisationName)
        assertEquals("access-1", session.accessToken)
        assertTrue(session.expiresAt > 0)
        assertEquals(session, store.loadAccount())
        // Later requests carry the token and name the open organisation (contract §2).
        assertEquals("Ada", api.me().user.name)
        assertEquals("GET api.test/api/v1/me Bearer access-1 ${platform.orgA}", platform.requests.last())
        // The code is traded without a bearer token.
        assertTrue(platform.requests.first().startsWith("POST api.test/api/v1/oauth/token - "))
    }

    @Test
    fun aCallbackForAnotherAttemptIsRefused() = runTest {
        browser.answer = { redirect, _ -> "$redirect?code=good-code&state=forged" }
        assertFailsWith<SignInError> { auth.signIn(browser) }
        assertNull(sessions.current)
    }

    @Test
    fun anErrorFromTheSignInPageIsReported() = runTest {
        browser.answer = { redirect, state -> "$redirect?error=access_denied&error_description=Denied&state=$state" }
        val error = assertFailsWith<SignInError> { auth.signIn(browser) }
        assertTrue("access_denied" in error.message!!)
    }

    @Test
    fun switchingWorkspacesKeepsTheAccount() = runTest {
        val local = auth.startLocal("Ada", "Ada's own", "Europe/London")
        val result = auth.signIn(browser)

        auth.open(result.workspaces[1])
        assertEquals(platform.orgB, sessions.current?.organisationId)
        auth.openLocal()
        assertEquals(local, sessions.current)
        assertEquals("access-1", auth.account?.accessToken) // still signed in
        auth.open(result.workspaces[0])
        assertEquals(platform.orgA, sessions.current?.organisationId)
    }

    @Test
    fun anAccountWithoutAnOrganisationKeepsTheLocalWorkspaceOpen() = runTest {
        val local = auth.startLocal("Ada", "", "Europe/London")
        platform.memberships.clear()
        val result = auth.signIn(browser)
        assertTrue(result.workspaces.isEmpty())
        assertEquals(local, sessions.current)
        assertNotNull(auth.account)
    }

    @Test
    fun theAppStartsWithoutAnAccountAndSendsNoToken() = runTest {
        val local = auth.startLocal(" Ada Lovelace ", "", "Europe/London")
        assertEquals(true, local.isLocal)
        assertEquals("Ada Lovelace", local.organisationName) // working on her own
        runCatching { api.me() }
        assertEquals("GET api.test/api/v1/me - -", platform.requests.last())
    }

    @Test
    fun aRefusedAccessTokenIsRefreshedAndTheRotatedTokensAreKept() = runTest {
        auth.signIn(browser)
        platform.issued++ // the platform now expects a newer access token than the app has

        assertEquals("Ada", api.me().user.name)

        assertEquals("refresh-3", sessions.current?.refreshToken)
        assertEquals("refresh-3", store.loadAccount()?.refreshToken)
        assertTrue(platform.requests.count { it.startsWith("POST api.test/api/v1/oauth/token") } == 2)
    }

    @Test
    fun aRefusedRefreshEndsTheAccountAndReturnsToTheLocalWorkspace() = runTest {
        val local = auth.startLocal("Ada", "", "Europe/London")
        auth.signIn(browser)
        platform.issued++
        platform.refreshStatus = HttpStatusCode.BadRequest

        assertFailsWith<ApiException> { api.me() }

        assertEquals(local, sessions.current)
        assertNull(store.loadAccount())
    }

    @Test
    fun beingOfflineKeepsTheSession() = runTest {
        auth.signIn(browser)
        val session = sessions.current
        platform.offline = true
        assertFailsWith<IOException> { api.me() }
        assertEquals(session, sessions.current)
    }

    @Test
    fun signOutForgetsTheAccountAndReturnsToTheLocalWorkspace() = runTest {
        val local = auth.startLocal("Ada", "", "Europe/London")
        auth.signIn(browser)
        auth.signOut()
        assertEquals(local, sessions.current)
        assertNull(store.loadAccount())
        assertEquals(1, platform.revoked, "the server is told the device signed out")
        // Signing out of the local workspace itself does nothing
        auth.signOut()
        assertEquals(local, sessions.current)
    }

    @Test
    fun theSessionSurvivesARestart() = runTest {
        auth.signIn(browser)
        assertEquals(sessions.current, SessionHolder(store).current)
    }

    @Test
    fun aWorkspaceAcceptedOnTheWebAppearsAfterARefresh() = runTest {
        auth.signIn(browser)
        val joined = kotlin.uuid.Uuid.generateV7()
        platform.memberships += joined to "Third plc"

        val workspaces = auth.refreshWorkspaces()

        assertEquals(3, workspaces.size)
        assertEquals(3, auth.account?.workspaces?.size)
        assertEquals(platform.orgA, sessions.current?.organisationId, "the open workspace stays open")
    }

    @Test
    fun aWipedWorkspaceLeavesTheSwitcherAndTheNextOneOpens() = runTest {
        auth.signIn(browser)

        auth.workspaceRemoved(platform.orgA)

        assertEquals(platform.orgB, sessions.current?.organisationId)
        assertEquals(listOf(platform.orgB), auth.account?.workspaces?.map { it.organisationId })
    }

    @Test
    fun aWipedWorkspaceReturnsToTheLocalWorkspaceWhenThereIsOne() = runTest {
        val local = auth.startLocal("Ada", "", "Europe/London")
        auth.signIn(browser)
        auth.workspaceRemoved(platform.orgA)
        assertEquals(local, sessions.current)
        assertNotNull(auth.account, "still signed in")
    }

    @Test
    fun signingInAsAnotherAccountRemovesThePreviousAccountsWorkspacesAfterAWarning() = runTest {
        val data = app.simpletemplate.shared.data.testStore()
        val accounts = app.simpletemplate.shared.sync.PhoneAccounts(data)
        val auth = AuthRepository(api, sessions, signIn, phoneAccounts = { accounts })
        val local = auth.startLocal("Ada", "Ada's own", "Europe/London")
        // Bo's organisation workspace on this phone, with a change not sent yet
        val bosOrg = kotlin.uuid.Uuid.generateV7().toString()
        accounts.setOwner(DataOwner(kotlin.uuid.Uuid.generateV7().toString(), "Bo", "bo@example.com"))
        data.db.syncQueries.saveCursor(bosOrg, "c1", 1)
        data.db.syncQueries.enqueue(kotlin.uuid.Uuid.generateV7().toString(), "item", kotlin.uuid.Uuid.generateV7().toString(), "CREATE", "{}", 0, 1, bosOrg)
        data.db.syncQueries.enqueue(kotlin.uuid.Uuid.generateV7().toString(), "item", kotlin.uuid.Uuid.generateV7().toString(), "CREATE", "{}", 0, 1, local.organisationId.toString())

        // After the sign-in page: nothing signed in until Ada decides
        val refused = assertFailsWith<UnsentChangesException> { auth.signIn(browser) }
        assertEquals("Bo's changes on this phone have not been sent. Sign in as Bo again and sync first, or discard them.", refused.message)
        assertEquals(local, sessions.current)
        assertEquals(1L, data.db.syncQueries.pendingCountFor(bosOrg).executeAsOne())

        auth.signIn(browser, discardUnsent = true)

        assertEquals(1, browser.opened.size, "deciding does not open the sign-in page again")
        assertEquals(platform.orgA, sessions.current?.organisationId)
        assertEquals(0L, data.db.syncQueries.pendingCountFor(bosOrg).executeAsOne())
        assertNull(data.db.syncQueries.cursor(bosOrg).executeAsOneOrNull())
        // The local workspace stays, with its own changes
        assertEquals(1L, data.db.syncQueries.pendingCountFor(local.organisationId.toString()).executeAsOne())
        assertEquals(platform.userId.toString(), accounts.owner()?.userId)
        assertEquals("ada@example.com", accounts.owner()?.email)
    }

    @Test
    fun withNothingUnsentAnotherAccountTakesThePhoneWithoutAsking() = runTest {
        val data = app.simpletemplate.shared.data.testStore()
        val accounts = app.simpletemplate.shared.sync.PhoneAccounts(data)
        val auth = AuthRepository(api, sessions, signIn, phoneAccounts = { accounts })
        auth.signIn(browser)
        // Ada's workspace on the phone, everything sent
        data.db.syncQueries.saveCursor(platform.orgA.toString(), "c1", 1)
        auth.signOut()
        // Ada again: nothing leaves
        auth.signIn(browser)
        assertEquals("c1", data.db.syncQueries.cursor(platform.orgA.toString()).executeAsOneOrNull()?.cursor_token)

        auth.signOut()
        platform.userId = kotlin.uuid.Uuid.generateV7()
        auth.signIn(browser)

        // Another account (even in the same organisation): Ada's data left the phone
        assertNull(data.db.syncQueries.cursor(platform.orgA.toString()).executeAsOneOrNull())
        assertEquals(platform.userId.toString(), accounts.owner()?.userId)
    }
}
