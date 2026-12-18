// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Save sync screen's steps (#27, #28, #29) on a fake of save-relay's calls, answered as
 * save-relay's JSON. Synthetic accounts, servers, and pages only (M14).
 */
class SaveSyncAccountTest {
    private val relay = FakeAccountRelay()
    private val account = SaveSyncAccount(relay)

    @Test
    fun notSignedInShowsNothingSignedIn() {
        val screen = account.current()
        assertNull(screen.signedIn)
        assertNull(screen.note)
    }

    @Test
    fun dropboxSignInGoesFromNotSignedInToSignedInWithTheAccount() {
        var openedPage: String? = null
        val screen = account.signIn(SyncService.DROPBOX) { openedPage = it }

        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), screen.signedIn)
        assertNull(screen.note)
        assertEquals(FakeAccountRelay.PAGE, openedPage)
        assertEquals(listOf("status", "start:dropbox", "finish", "status"), relay.calls)
    }

    @Test
    fun aCancelledSignInLeavesTheStateAsItWasAndSaysWhy() {
        relay.finishAnswer = FakeAccountRelay.error("cancelled")

        val screen = account.signIn(SyncService.DROPBOX) {}

        assertNull(screen.signedIn)
        assertEquals("The sign-in was cancelled. Nothing changed.", screen.note)
    }

    @Test
    fun aFailedSignInLeavesTheStateAsItWasAndSaysWhy() {
        relay.finishAnswer = FakeAccountRelay.error("server_unreachable")

        val screen = account.signIn(SyncService.DROPBOX) {}

        assertNull(screen.signedIn)
        assertEquals("The sign-in did not finish. Try again. Nothing changed.", screen.note)
    }

    @Test
    fun aRefusedStartKeepsThePreviousSignInAndSaysWhy() {
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        relay.startAnswer = FakeAccountRelay.error("start_failed")

        val screen = account.signIn(SyncService.DROPBOX) {}

        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), screen.signedIn)
        assertEquals("The sign-in did not finish. Try again. Nothing changed.", screen.note)
        assertFalse(relay.calls.contains("finish"))
    }

    @Test
    fun aBrowserRejectionSaysDropboxDidNotAcceptIt() {
        relay.finishAnswer = FakeAccountRelay.error("auth_failed")

        val screen = account.signIn(SyncService.DROPBOX) {}

        assertEquals("Dropbox did not accept the sign-in. Try again. Nothing changed.", screen.note)
    }

    @Test
    fun signOutReturnsToNotSignedInAndOnlyCallsSignOut() {
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        relay.calls.clear()

        val screen = account.signOut()

        assertNull(screen.signedIn)
        assertNull(screen.note)
        // No save call exists on the screen's interface, and none was made: saves stay as they are.
        assertEquals(listOf("signOut"), relay.calls)
    }

    @Test
    fun aFailedSignOutStaysSignedInAndSaysSo() {
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        relay.signOutAnswer = FakeAccountRelay.error("credential_failed")

        val screen = account.signOut()

        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), screen.signedIn)
        assertEquals("Couldn't sign out. Try again. Your saves are untouched.", screen.note)
    }

    // --- Issue #28: Google Drive ---

    @Test
    fun googleDriveSignInStartsGdriveAndShowsDisplayName() {
        var openedPage: String? = null
        val screen = account.signIn(SyncService.GOOGLE_DRIVE) { openedPage = it }

        assertEquals(
            SignedIn(SyncService.GOOGLE_DRIVE, FakeAccountRelay.GDRIVE_ACCOUNT),
            screen.signedIn
        )
        assertNull(screen.note)
        assertEquals(FakeAccountRelay.GDRIVE_PAGE, openedPage)
        assertEquals(listOf("status", "start:gdrive", "finish", "status"), relay.calls)
    }

    @Test
    fun googleDriveCancelledSignInPreservesExistingDropboxSignIn() {
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        relay.finishAnswer = FakeAccountRelay.error("cancelled")

        val screen = account.signIn(SyncService.GOOGLE_DRIVE) {}

        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), screen.signedIn)
        assertEquals("The sign-in was cancelled. Nothing changed.", screen.note)
    }

    @Test
    fun googleDriveFailedSignInPreservesExistingNextcloudSignIn() {
        relay.status = FakeAccountRelay.signedInStatus("nextcloud", FakeAccountRelay.NC_ACCOUNT)
        relay.finishAnswer = FakeAccountRelay.error("server_unreachable")

        val screen = account.signIn(SyncService.GOOGLE_DRIVE) {}

        assertEquals(SignedIn(SyncService.NEXTCLOUD, FakeAccountRelay.NC_ACCOUNT), screen.signedIn)
        assertEquals("The sign-in did not finish. Try again. Nothing changed.", screen.note)
    }

    @Test
    fun googleDriveSignOutReturnsToNotSignedInWithSavesUntouched() {
        relay.status = FakeAccountRelay.signedInStatus("gdrive", FakeAccountRelay.GDRIVE_ACCOUNT)
        relay.calls.clear()

        val screen = account.signOut()

        assertNull(screen.signedIn)
        assertNull(screen.note)
        assertEquals(listOf("signOut"), relay.calls)
    }

    @Test
    fun googleDriveReauthNeededLeadsToSignInAgain() {
        relay.status = FakeAccountRelay.signedInStatus("gdrive", FakeAccountRelay.GDRIVE_ACCOUNT)
        relay.finishAnswer = FakeAccountRelay.error("reauth_needed")

        val byCode = account.signIn(SyncService.GOOGLE_DRIVE) {}
        assertEquals(
            SignedIn(SyncService.GOOGLE_DRIVE, FakeAccountRelay.GDRIVE_ACCOUNT),
            byCode.signedIn
        )
        assertEquals("Sign in again to Google Drive. Nothing changed.", byCode.note)

        relay.finishAnswer = FakeAccountRelay.error("auth_failed", errorClass = "reauth_needed")
        val byClass = account.signIn(SyncService.GOOGLE_DRIVE) {}
        assertEquals("Sign in again to Google Drive. Nothing changed.", byClass.note)
    }

    @Test
    fun googleDriveMissingClientShowsNotAvailableInThisBuild() {
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        relay.startAnswer = FakeAccountRelay.error(
            "not_registered",
            message = "Google Drive is not registered yet: " +
                "the save-relay app has no app id or secret in this build"
        )

        val direct = account.signIn(SyncService.GOOGLE_DRIVE) {}
        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), direct.signedIn)
        assertEquals("Google Drive is not available in this build.", direct.note)
        assertFalse(relay.calls.contains("finish"))

        relay.calls.clear()
        relay.startAnswer = FakeAccountRelay.error(
            "usage",
            message = "Google Drive is not registered yet: " +
                "the save-relay app has no app id or secret in this build"
        )
        val fromUsage = account.signIn(SyncService.GOOGLE_DRIVE) {}
        assertEquals("Google Drive is not available in this build.", fromUsage.note)
        assertFalse(relay.calls.contains("finish"))
    }

    // --- Issue #29: Nextcloud ---

    @Test
    fun nextcloudSignInWithHttpsServerShowsNextcloudAndAccountName() {
        val screen = account.signInNextcloud(
            " https://cloud.example.test/nextcloud ",
            " ada ",
            "app-pass-1234"
        )

        assertEquals(SignedIn(SyncService.NEXTCLOUD, FakeAccountRelay.NC_ACCOUNT), screen.signedIn)
        assertNull(screen.note)
        assertEquals(listOf("status", "setupNextcloud", "status"), relay.calls)
        assertEquals("https://cloud.example.test/nextcloud", relay.lastNextcloudServer)
        assertEquals("ada", relay.lastNextcloudUser)
        assertEquals("app-pass-1234", relay.lastNextcloudPassword)
    }

    @Test
    fun nextcloudAllowsHttpsAndLocalhostOrLoopbackHttp() {
        val valid = listOf(
            "https://cloud.example.test",
            "https://cloud.example.test:8443/nextcloud",
            "HTTPS://Cloud.Example.Test",
            "http://localhost",
            "http://localhost:8080/nextcloud",
            "http://127.0.0.1",
            "http://127.0.0.1:8080/remote.php/dav"
        )
        for (url in valid) {
            assertNull(
                "Expected valid URL: $url",
                SaveSyncAccount.validateNextcloud(url, "ada", "app-pass")
            )
        }
        val localhostScreen = account.signInNextcloud("http://localhost:8080", "ada", "app-pass")
        assertEquals(
            SignedIn(SyncService.NEXTCLOUD, FakeAccountRelay.NC_ACCOUNT),
            localhostScreen.signedIn
        )
        assertNull(localhostScreen.note)

        val loopbackScreen = account.signInNextcloud("http://127.0.0.1:8080", "ada", "app-pass")
        assertEquals(
            SignedIn(SyncService.NEXTCLOUD, FakeAccountRelay.NC_ACCOUNT),
            loopbackScreen.signedIn
        )
        assertNull(loopbackScreen.note)
    }

    @Test
    fun nextcloudRejectsNonHttpsForOtherHostsAndInvalidUrls() {
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        val rejected = listOf(
            "http://cloud.example.test",
            "http://localhost.example.test",
            "http://127.0.0.2",
            "http://192.168.1.10",
            "http://localhost@evil.test",
            "ftp://cloud.example.test",
            "cloud.example.test",
            "https://",
            "not a url"
        )
        for (url in rejected) {
            relay.calls.clear()
            val screen = account.signInNextcloud(url, "ada", "app-pass")
            assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), screen.signedIn)
            assertNotNull("Expected rejection for: $url", screen.note)
            assertFalse("Must not call relay for $url", relay.calls.contains("setupNextcloud"))
        }
    }

    @Test
    fun nextcloudRejectsEmptyFieldsAndMultilinePassword() {
        assertEquals(
            SaveSyncAccount.Words.NEXTCLOUD_SERVER_EMPTY,
            SaveSyncAccount.validateNextcloud("   ", "ada", "app-pass")
        )
        assertEquals(
            SaveSyncAccount.Words.NEXTCLOUD_USER_EMPTY,
            SaveSyncAccount.validateNextcloud("https://cloud.example.test", "", "app-pass")
        )
        assertEquals(
            SaveSyncAccount.Words.NEXTCLOUD_PASSWORD_EMPTY,
            SaveSyncAccount.validateNextcloud("https://cloud.example.test", "ada", "   ")
        )
        assertEquals(
            SaveSyncAccount.Words.NEXTCLOUD_PASSWORD_MULTILINE,
            SaveSyncAccount.validateNextcloud("https://cloud.example.test", "ada", "line1\nline2")
        )
        val screen = account.signInNextcloud("https://cloud.example.test", "ada", "")
        assertNull(screen.signedIn)
        assertEquals(SaveSyncAccount.Words.NEXTCLOUD_PASSWORD_EMPTY, screen.note)
        assertFalse(relay.calls.contains("setupNextcloud"))
    }

    @Test
    fun nextcloudRejectsMultilineUserAndServerUserInfoQueryOrFragment() {
        assertEquals(
            SaveSyncAccount.Words.NEXTCLOUD_USER_EMPTY,
            SaveSyncAccount.validateNextcloud("https://cloud.example.test", "ada\nbob", "app-pass")
        )
        assertEquals(
            SaveSyncAccount.Words.NEXTCLOUD_USER_EMPTY,
            SaveSyncAccount.validateNextcloud("https://cloud.example.test", "ada\rbob", "app-pass")
        )
        val badServers = listOf(
            "https://ada:secret@cloud.example.test",
            "https://cloud.example.test/nextcloud?foo=bar",
            "https://cloud.example.test/nextcloud#section"
        )
        for (url in badServers) {
            assertEquals(
                "Expected invalid server for: $url",
                SaveSyncAccount.Words.NEXTCLOUD_SERVER_INVALID,
                SaveSyncAccount.validateNextcloud(url, "ada", "app-pass")
            )
        }
    }

    @Test
    fun nextcloudRejectsColonInUserName() {
        assertEquals(
            SaveSyncAccount.Words.NEXTCLOUD_USER_INVALID,
            SaveSyncAccount.validateNextcloud("https://cloud.example.test", "ada:bob", "app-pass")
        )
        val screen = account.signInNextcloud("https://cloud.example.test", "ada:bob", "app-pass")
        assertNull(screen.signedIn)
        assertEquals(SaveSyncAccount.Words.NEXTCLOUD_USER_INVALID, screen.note)
        assertFalse(relay.calls.contains("setupNextcloud"))
    }

    @Test
    fun nextcloudWrongPasswordPreservesPreviousStateAndNeverEchoesPassword() {
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        relay.setupNextcloudAnswer = FakeAccountRelay.error("auth_failed")
        val secret = "synthetic-app-password-9999"

        val screen = account.signInNextcloud("https://cloud.example.test", "ada", secret)

        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), screen.signedIn)
        assertEquals(
            "Nextcloud did not accept the sign-in. Try again. Nothing changed.",
            screen.note
        )
        assertFalse(screen.note.orEmpty().contains(secret))
    }

    @Test
    fun nextcloudSignOutReturnsToNotSignedInWithSavesUntouched() {
        relay.status = FakeAccountRelay.signedInStatus("nextcloud", FakeAccountRelay.NC_ACCOUNT)
        relay.calls.clear()

        val screen = account.signOut()

        assertNull(screen.signedIn)
        assertNull(screen.note)
        assertEquals(listOf("signOut"), relay.calls)
    }

    @Test
    fun cancelAndForegroundPassThrough() {
        account.cancelSignIn()
        account.setForeground(false)

        assertEquals(listOf("cancel", "foreground:false"), relay.calls)
    }

    @Test
    fun aStatusAnswerThatIsNotSignedInOrNotReadableIsNotSignedIn() {
        assertNull(SaveSyncAccount.parseStatus("not json"))
        assertNull(SaveSyncAccount.parseStatus(""))
        assertNull(SaveSyncAccount.parseStatus(FakeAccountRelay.error("unreadable")))
        assertNull(
            SaveSyncAccount.parseStatus(FakeAccountRelay.signedInStatus("unknown", "x"))
        )
        val noName = SaveSyncAccount.parseStatus(FakeAccountRelay.signedInStatus("dropbox", ""))
        assertTrue(noName?.account.isNullOrEmpty())
    }

    // --- Issue #36: Sign in again ---

    @Test
    fun needsSignInStateIsReportedFromStoreAndStatusJson() {
        val store = NeedsSignInStore.Memory(initial = true)
        val acct = SaveSyncAccount(relay, store)
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)

        val fromStore = acct.current().signedIn
        assertEquals(
            SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT, needsSignIn = true),
            fromStore
        )

        val fromJson = SaveSyncAccount.parseStatus(
            FakeAccountRelay.signedInStatus(
                "dropbox",
                FakeAccountRelay.ACCOUNT,
                needsSignIn = true
            )
        )
        assertEquals(
            SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT, needsSignIn = true),
            fromJson
        )
    }

    @Test
    fun tappingDropboxInNeedsSignInStartsSignInDirectlyWithoutSignOut() {
        val store = NeedsSignInStore.Memory(initial = true)
        val acct = SaveSyncAccount(relay, store)
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)

        val before = acct.current().signedIn
        assertTrue(before?.needsSignIn == true)
        assertTrue(acct.canStartSignIn(before, SyncService.DROPBOX))
        assertFalse(acct.canStartSignIn(before, SyncService.GOOGLE_DRIVE))
        assertEquals(SyncService.DROPBOX, acct.signInAgainService(before))

        relay.calls.clear()
        var openedPage: String? = null
        val after = acct.signIn(SyncService.DROPBOX) { openedPage = it }

        assertEquals(
            SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT, needsSignIn = false),
            after.signedIn
        )
        assertNull(after.note)
        assertEquals(FakeAccountRelay.PAGE, openedPage)
        assertFalse(store.isNeeded())
        assertFalse(relay.calls.contains("signOut"))
        assertEquals(listOf("status", "start:dropbox", "finish", "status"), relay.calls)
    }

    @Test
    fun tappingGoogleDriveInNeedsSignInStartsSignInDirectlyWithoutSignOut() {
        val store = NeedsSignInStore.Memory(initial = true)
        val acct = SaveSyncAccount(relay, store)
        relay.status = FakeAccountRelay.signedInStatus("gdrive", FakeAccountRelay.GDRIVE_ACCOUNT)

        val before = acct.current().signedIn
        assertTrue(before?.needsSignIn == true)
        assertTrue(acct.canStartSignIn(before, SyncService.GOOGLE_DRIVE))
        assertEquals(SyncService.GOOGLE_DRIVE, acct.signInAgainService(before))

        relay.calls.clear()
        var openedPage: String? = null
        val after = acct.signIn(SyncService.GOOGLE_DRIVE) { openedPage = it }

        assertEquals(
            SignedIn(
                SyncService.GOOGLE_DRIVE,
                FakeAccountRelay.GDRIVE_ACCOUNT,
                needsSignIn = false
            ),
            after.signedIn
        )
        assertNull(after.note)
        assertEquals(FakeAccountRelay.GDRIVE_PAGE, openedPage)
        assertFalse(store.isNeeded())
        assertFalse(relay.calls.contains("signOut"))
    }

    @Test
    fun tappingNextcloudInNeedsSignInStartsSignInDirectlyWithoutSignOut() {
        val store = NeedsSignInStore.Memory(initial = true)
        val acct = SaveSyncAccount(relay, store)
        relay.status = FakeAccountRelay.signedInStatus("nextcloud", FakeAccountRelay.NC_ACCOUNT)

        val before = acct.current().signedIn
        assertTrue(before?.needsSignIn == true)
        assertTrue(acct.canStartSignIn(before, SyncService.NEXTCLOUD))
        assertEquals(SyncService.NEXTCLOUD, acct.signInAgainService(before))

        relay.calls.clear()
        val after = acct.signInNextcloud(
            "https://cloud.example.test",
            "ada",
            "new-app-pass-5678"
        )

        assertEquals(
            SignedIn(SyncService.NEXTCLOUD, FakeAccountRelay.NC_ACCOUNT, needsSignIn = false),
            after.signedIn
        )
        assertNull(after.note)
        assertFalse(store.isNeeded())
        assertFalse(relay.calls.contains("signOut"))
    }

    @Test
    fun failedReSignInPreservesNeedsSignInStateAndSignedOutHasNoSignInAgainService() {
        val store = NeedsSignInStore.Memory(initial = true)
        val acct = SaveSyncAccount(relay, store)
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        relay.finishAnswer = FakeAccountRelay.error("cancelled")

        val after = acct.signIn(SyncService.DROPBOX) {}
        assertEquals(
            SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT, needsSignIn = true),
            after.signedIn
        )
        assertTrue(store.isNeeded())

        relay.status = FakeAccountRelay.signedOutStatus()
        assertNull(acct.signInAgainService())
        assertFalse(store.isNeeded())
    }

    // --- save-relay#732 (X24): Two-cloud mirror ---

    @Test
    fun noSecondCloudHidesMirrorForSignedOutAndNextcloudAndOffersOppositeForDropboxAndDrive() {
        assertNull(account.mirrorCandidate(null))
        assertNull(account.current().mirror)
        assertEquals(MirrorStatus.None, account.mirrorStatus())
        assertNull(SaveSyncAccount.Words.mirrorStatusLine(MirrorStatus.None))

        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        assertEquals(SyncService.GOOGLE_DRIVE, account.mirrorCandidate(account.current().signedIn))

        relay.status = FakeAccountRelay.signedInStatus("gdrive", FakeAccountRelay.GDRIVE_ACCOUNT)
        assertEquals(SyncService.DROPBOX, account.mirrorCandidate(account.current().signedIn))

        relay.status = FakeAccountRelay.signedInStatus("nextcloud", FakeAccountRelay.NC_ACCOUNT)
        assertNull(account.mirrorCandidate(account.current().signedIn))
    }

    @Test
    fun addingSecondCloudSignsInThroughMirrorFlowAndReadsMirrorAccount() {
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        relay.calls.clear()

        var openedPage: String? = null
        val screen = account.signInMirror(SyncService.GOOGLE_DRIVE) { openedPage = it }

        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), screen.signedIn)
        assertEquals(
            MirrorAccount(SyncService.GOOGLE_DRIVE, FakeAccountRelay.GDRIVE_ACCOUNT, true),
            screen.mirror
        )
        assertNull(screen.note)
        assertEquals(FakeAccountRelay.GDRIVE_PAGE, openedPage)
        assertEquals(listOf("status", "mirrorStart:gdrive", "mirrorFinish", "status"), relay.calls)
    }

    @Test
    fun mirrorStatusParsesInSyncAndBehindCountsAndUnreachable() {
        relay.mirrorStatusAnswer = FakeAccountRelay.mirrorStatusJson(
            primary = "dropbox",
            secondary = "gdrive",
            games = listOf("3ds-0004000000f0e100" to "in_sync"),
            pending = emptyList()
        )
        val inSync = account.mirrorStatus()
        assertEquals(MirrorStatus.InSync(SyncService.DROPBOX, SyncService.GOOGLE_DRIVE), inSync)
        assertEquals(
            "Dropbox and Google Drive are in sync",
            SaveSyncAccount.Words.mirrorStatusLine(inSync)
        )

        relay.mirrorStatusAnswer = FakeAccountRelay.mirrorStatusJson(
            primary = "dropbox",
            secondary = "gdrive",
            games = listOf("3ds-0004000000f0e100" to "fast_forward"),
            pending = listOf("3ds-0004000000f0e100")
        )
        val behindOne = account.mirrorStatus()
        assertEquals(
            MirrorStatus.Behind(SyncService.DROPBOX, SyncService.GOOGLE_DRIVE, 1),
            behindOne
        )
        assertEquals(
            "Google Drive is behind: 1 game",
            SaveSyncAccount.Words.mirrorStatusLine(behindOne)
        )

        relay.mirrorStatusAnswer = FakeAccountRelay.mirrorStatusJson(
            primary = "dropbox",
            secondary = "gdrive",
            games = listOf(
                "3ds-0004000000f0e100" to "fast_forward",
                "3ds-0004000000f0e200" to "seed"
            ),
            pending = listOf("3ds-0004000000f0e100", "3ds-0004000000f0e200")
        )
        val behindTwo = account.mirrorStatus()
        assertEquals(
            MirrorStatus.Behind(SyncService.DROPBOX, SyncService.GOOGLE_DRIVE, 2),
            behindTwo
        )
        assertEquals(
            "Google Drive is behind: 2 games",
            SaveSyncAccount.Words.mirrorStatusLine(behindTwo)
        )

        relay.mirrorStatusAnswer = FakeAccountRelay.mirrorStatusJson(
            primary = "dropbox",
            secondary = "gdrive",
            games = emptyList(),
            pending = emptyList(),
            secondaryUnreachable = true
        )
        val unreachable = account.mirrorStatus()
        assertEquals(
            "Couldn't reach Google Drive",
            SaveSyncAccount.Words.mirrorStatusLine(unreachable)
        )
    }

    @Test
    fun mirrorSignInFailurePreservesPrimaryAndExplainsWhy() {
        relay.status = FakeAccountRelay.signedInStatus("dropbox", FakeAccountRelay.ACCOUNT)
        relay.mirrorStartAnswer = FakeAccountRelay.error("start_failed")

        val startFail = account.signInMirror(SyncService.GOOGLE_DRIVE) {}
        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), startFail.signedIn)
        assertNull(startFail.mirror)
        assertEquals("The sign-in did not finish. Try again. Nothing changed.", startFail.note)
        assertFalse(relay.calls.contains("mirrorFinish"))

        relay.calls.clear()
        relay.mirrorStartAnswer = FakeAccountRelay.OK
        relay.mirrorFinishAnswer = FakeAccountRelay.error("cancelled")
        val cancelled = account.signInMirror(SyncService.GOOGLE_DRIVE) {}
        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), cancelled.signedIn)
        assertNull(cancelled.mirror)
        assertEquals("The sign-in was cancelled. Nothing changed.", cancelled.note)

        relay.mirrorFinishAnswer = FakeAccountRelay.error("auth_failed")
        val authFail = account.signInMirror(SyncService.GOOGLE_DRIVE) {}
        assertEquals(
            "Google Drive did not accept the sign-in. Try again. Nothing changed.",
            authFail.note
        )
    }

    @Test
    fun mirrorOffRemovesSecondCloudAndKeepsPrimary() {
        relay.status = FakeAccountRelay.signedInStatus(
            "dropbox",
            FakeAccountRelay.ACCOUNT,
            mirrorService = "gdrive",
            mirrorAccount = FakeAccountRelay.GDRIVE_ACCOUNT
        )
        relay.calls.clear()

        val removed = account.removeMirror()
        assertEquals(SignedIn(SyncService.DROPBOX, FakeAccountRelay.ACCOUNT), removed.signedIn)
        assertNull(removed.mirror)
        assertNull(removed.note)
        assertEquals(listOf("mirrorOff", "status"), relay.calls)

        relay.status = FakeAccountRelay.signedInStatus(
            "dropbox",
            FakeAccountRelay.ACCOUNT,
            mirrorService = "gdrive",
            mirrorAccount = FakeAccountRelay.GDRIVE_ACCOUNT
        )
        relay.mirrorOffAnswer = FakeAccountRelay.error("credential_failed")
        val failed = account.removeMirror()
        assertNotNull(failed.mirror)
        assertEquals(SaveSyncAccount.Words.MIRROR_REMOVE_FAILED, failed.note)
    }

    @Test
    fun mirrorSyncTracksBusyStateAndPreventsConcurrentDoubleFire() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        relay.onMirrorSync = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
        }
        relay.mirrorSyncAnswer = FakeAccountRelay.mirrorSyncJson(
            synced = listOf("3ds-0004000000f0e100"),
            pending = emptyList()
        )

        var firstOutcome: MirrorSyncOutcome? = null
        val worker = Thread { firstOutcome = account.syncMirror() }
        worker.start()

        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertTrue(account.mirrorSyncBusy)

        val concurrent = account.syncMirror()
        assertFalse(concurrent.started)
        assertFalse(concurrent.ok)

        release.countDown()
        worker.join(5000)

        assertFalse(account.mirrorSyncBusy)
        assertEquals(
            MirrorSyncOutcome(
                started = true,
                ok = true,
                syncedCount = 1,
                pendingCount = 0,
                note = "Second cloud is now in sync."
            ),
            firstOutcome
        )
        assertEquals(1, relay.calls.count { it == "mirrorSync" })
    }
}

/** A fake of the save-relay account calls, and the helper's cancel and foreground, as JSON. */
class FakeAccountRelay : AccountRelay {
    var status: String = signedOutStatus()
    var startAnswer: String = OK
    var finishAnswer: String = OK
    var setupNextcloudAnswer: String = OK
    var signOutAnswer: String = OK
    var mirrorStartAnswer: String = OK
    var mirrorFinishAnswer: String = OK
    var mirrorOffAnswer: String = OK
    var mirrorStatusAnswer: String = error("usage", message = "no second cloud is set up")
    var mirrorSyncAnswer: String = mirrorSyncJson(emptyList(), emptyList())
    var onMirrorSync: (() -> Unit)? = null

    var lastNextcloudServer: String? = null
    var lastNextcloudUser: String? = null
    var lastNextcloudPassword: String? = null

    private var startedService: String = "dropbox"
    private var startedMirrorService: String = "gdrive"
    private var primaryService: String = "dropbox"
    private var primaryAccount: String = ACCOUNT

    /**
     * Calls in order: status, start:<service>, finish, setupNextcloud, signOut, cancel,
     * foreground:<bool>.
     */
    val calls = mutableListOf<String>()

    override fun accountStatus(): String {
        calls += "status"
        return status
    }

    override fun signInStart(service: String, openPage: (String) -> Unit): String {
        calls += "start:$service"
        startedService = service
        if (startAnswer == OK) {
            openPage(if (service == "gdrive") GDRIVE_PAGE else PAGE)
        }
        return startAnswer
    }

    override fun signInFinish(): String {
        calls += "finish"
        if (finishAnswer == OK) {
            val accountName = if (startedService == "gdrive") GDRIVE_ACCOUNT else ACCOUNT
            status = signedInStatus(startedService, accountName)
        }
        return finishAnswer
    }

    override fun signInCancel() {
        calls += "cancel"
    }

    override fun setupNextcloud(server: String, user: String, password: String): String {
        calls += "setupNextcloud"
        lastNextcloudServer = server
        lastNextcloudUser = user
        lastNextcloudPassword = password
        if (setupNextcloudAnswer == OK) {
            status = signedInStatus("nextcloud", NC_ACCOUNT)
        }
        return setupNextcloudAnswer
    }

    override fun signOut(): String {
        calls += "signOut"
        if (signOutAnswer == OK) status = signedOutStatus()
        return signOutAnswer
    }

    override fun mirrorSignInStart(service: String, openPage: (String) -> Unit): String {
        calls += "mirrorStart:$service"
        startedMirrorService = service
        if (mirrorStartAnswer == OK) {
            openPage(if (service == "gdrive") GDRIVE_PAGE else PAGE)
        }
        return mirrorStartAnswer
    }

    override fun mirrorSignInFinish(): String {
        calls += "mirrorFinish"
        if (mirrorFinishAnswer == OK) {
            val currentPrimary = SaveSyncAccount.parseStatus(status)
            primaryService = currentPrimary?.service?.key ?: primaryService
            primaryAccount = currentPrimary?.account ?: primaryAccount
            val mirrorAccount = if (startedMirrorService == "gdrive") GDRIVE_ACCOUNT else ACCOUNT
            status = signedInStatus(
                primaryService,
                primaryAccount,
                mirrorService = startedMirrorService,
                mirrorAccount = mirrorAccount
            )
        }
        return mirrorFinishAnswer
    }

    override fun mirrorSignInCancel() {
        calls += "mirrorCancel"
    }

    override fun mirrorOff(): String {
        calls += "mirrorOff"
        if (mirrorOffAnswer == OK) {
            val currentPrimary = SaveSyncAccount.parseStatus(status)
            if (currentPrimary != null) {
                status = signedInStatus(currentPrimary.service.key, currentPrimary.account)
            }
        }
        return mirrorOffAnswer
    }

    override fun mirrorStatus(): String {
        calls += "mirrorStatus"
        return mirrorStatusAnswer
    }

    override fun mirrorSync(): String {
        calls += "mirrorSync"
        onMirrorSync?.invoke()
        return mirrorSyncAnswer
    }

    override fun setForeground(active: Boolean) {
        calls += "foreground:$active"
    }

    companion object {
        /** Synthetic (M14). */
        const val ACCOUNT = "ada@example.test"
        const val GDRIVE_ACCOUNT = "Ada Lovelace"
        const val NC_ACCOUNT = "ada@cloud.example.test"
        const val PAGE = "https://www.dropbox.test/oauth2/authorize?state=synthetic"
        const val GDRIVE_PAGE = "https://accounts.google.test/o/oauth2/v2/auth?state=synthetic"
        const val OK = """{"ok":true,"command":"sign-in","data":{}}"""

        fun error(code: String, errorClass: String = "fatal", message: String? = null): String {
            val msgPart = if (message != null) ""","message":"$message"""" else ""
            return """{"ok":false,"command":"sign-in","error":{"code":"$code",""" +
                """"class":"$errorClass"$msgPart}}"""
        }

        fun signedInStatus(
            service: String,
            account: String,
            needsSignIn: Boolean = false,
            mirrorService: String? = null,
            mirrorAccount: String = ""
        ): String {
            val reauthPart = if (needsSignIn) ""","needs_sign_in":true""" else ""
            val mirrorPart = if (mirrorService != null) {
                """{"service":"$mirrorService","user":"$mirrorAccount","signed_in":true}"""
            } else {
                "null"
            }
            return """{"ok":true,"command":"status","data":{""" +
                """"configured":true,"service":"$service",""" +
                """"account":"$account"$reauthPart,"mirror":$mirrorPart}}"""
        }

        fun mirrorStatusJson(
            primary: String,
            secondary: String,
            games: List<Pair<String, String>>,
            pending: List<String>,
            secondaryUnreachable: Boolean = false
        ): String {
            val gamesJson = games.joinToString(",") { (game, verdict) ->
                """{"game":"$game","verdict":"$verdict"}"""
            }
            val pendingJson = pending.joinToString(",") { """"$it"""" }
            return """{"ok":true,"command":"mirror","data":{"primary":"$primary",""" +
                """"secondary":"$secondary","games":[$gamesJson],"pending":[$pendingJson],""" +
                """"secondary_unreachable":$secondaryUnreachable}}"""
        }

        fun mirrorSyncJson(synced: List<String>, pending: List<String>): String {
            val syncedJson = synced.joinToString(",") { """"$it"""" }
            val pendingJson = pending.joinToString(",") { """"$it"""" }
            return """{"ok":true,"command":"mirror","data":{"synced":[$syncedJson],""" +
                """"pending":[$pendingJson]}}"""
        }

        fun signedOutStatus(): String =
            """{"ok":true,"command":"status","data":{"configured":false,""" +
                """"service":null,"account":null,"mirror":null}}"""
    }
}
