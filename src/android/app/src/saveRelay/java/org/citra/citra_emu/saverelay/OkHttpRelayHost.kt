// Copyright 2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.
// Azahar-Universal: save-relay's host on OkHttp, for WebDAV too (#30). Compiled only when the
// build links save-relay (docs/save-relay.md).

package org.citra.citra_emu.saverelay

import java.nio.charset.StandardCharsets
import org.saverelay.FileCredentialStore
import org.saverelay.SaveRelayHost
import org.saverelay.SaveRelayResponse

/**
 * save-relay's [SaveRelayHost] for this app: the network through [RelayHttp], which sends any
 * method (Nextcloud's PROPFIND, MKCOL, MOVE and COPY included), and the credentials in
 * save-relay's own [FileCredentialStore].
 */
class OkHttpRelayHost(
    private val credentials: FileCredentialStore,
    private val network: RelayHttp
) : SaveRelayHost {
    override fun credentialGet(account: String): ByteArray? = try {
        credentials.get(account)?.toByteArray(StandardCharsets.UTF_8)
    } catch (_: Exception) {
        null
    }

    override fun credentialSet(account: String, secret: String): Boolean = try {
        credentials.set(account, secret)
    } catch (_: Exception) {
        false
    }

    override fun credentialDelete(account: String): Boolean = try {
        credentials.delete(account)
    } catch (_: Exception) {
        false
    }

    override fun http(
        method: String,
        url: String,
        headers: String?,
        body: ByteArray,
        maxResponseBytes: Long
    ): ByteArray? = network.send(method, url, headers, body, maxResponseBytes)?.let {
        SaveRelayResponse(it.status, it.headers, it.body).toWire()
    }
}
