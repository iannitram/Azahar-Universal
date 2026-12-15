// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.saverelay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Save sync screen's steps (#27) on a fake of the four save-relay calls, answered as
 * save-relay's JSON. Synthetic account and page only (M14).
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

    @Test
    fun googleDriveAndNextcloudAreNotAvailableYet() {
        for (service in listOf(SyncService.GOOGLE_DRIVE, SyncService.NEXTCLOUD)) {
            val screen = account.signIn(service) {}
            assertNull(screen.signedIn)
            assertEquals("${service.title} is not available yet.", screen.note)
        }
        assertEquals(emptyList<String>(), relay.calls.filter { it.startsWith("start") })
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
}

/** A fake of the four save-relay calls, and the helper's cancel and foreground, as JSON answers. */
class FakeAccountRelay : AccountRelay {
    var status: String = signedOutStatus()
    var startAnswer: String = OK
    var finishAnswer: String = OK
    var signOutAnswer: String = OK

    /** Calls in order: status, start:<service>, finish, signOut, cancel, foreground:<bool>. */
    val calls = mutableListOf<String>()

    override fun accountStatus(): String {
        calls += "status"
        return status
    }

    override fun signInStart(service: String, openPage: (String) -> Unit): String {
        calls += "start:$service"
        if (startAnswer == OK) openPage(PAGE)
        return startAnswer
    }

    override fun signInFinish(): String {
        calls += "finish"
        if (finishAnswer == OK) status = signedInStatus("dropbox", ACCOUNT)
        return finishAnswer
    }

    override fun signInCancel() {
        calls += "cancel"
    }

    override fun signOut(): String {
        calls += "signOut"
        if (signOutAnswer == OK) status = signedOutStatus()
        return signOutAnswer
    }

    override fun setForeground(active: Boolean) {
        calls += "foreground:$active"
    }

    companion object {
        /** Synthetic (M14). */
        const val ACCOUNT = "ada@example.test"
        const val PAGE = "https://www.dropbox.test/oauth2/authorize?state=synthetic"
        const val OK = """{"ok":true,"command":"sign-in","data":{}}"""

        fun error(code: String) =
            """{"ok":false,"command":"sign-in","error":{"code":"$code","class":"fatal"}}"""

        fun signedInStatus(service: String, account: String): String =
            """{"ok":true,"command":"status","data":{"configured":true,"service":"$service",""" +
                """"account":"$account","mirror":null}}"""

        fun signedOutStatus(): String =
            """{"ok":true,"command":"status","data":{"configured":false,""" +
                """"service":null,"account":null,"mirror":null}}"""
    }
}
