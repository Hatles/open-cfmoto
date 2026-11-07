// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 Alexandru <https://alexandru.rocks> and the OpenCfMoto contributors.
// Part of OpenCfMoto. Free software under the GNU AGPL v3 or later; see LICENSE and NOTICE.
package dev.zanderp.opencfmoto

import androidx.annotation.StringRes

/**
 * One physical/logical link between the phone and the bike (or Android Auto). Protocols only
 * publish the kinds they actually use, so a CFMoto never shows a BLE chip and a Kove does.
 */
enum class LinkKind(@StringRes val labelRes: Int, val logLabel: String) {
    WIFI(R.string.link_wifi, "Wi-Fi"),
    BLE(R.string.link_ble, "BLE"),
    CONTROL(R.string.link_control, "Control"),
    VIDEO(R.string.link_video, "Video"),
    HEARTBEAT(R.string.link_heartbeat, "Heartbeat"),
    ANDROID_AUTO(R.string.link_android_auto, "Android Auto"),
}

enum class LinkState { DOWN, CONNECTING, UP, ERROR }

data class LinkStatus(
    val kind: LinkKind,
    val state: LinkState,
    /** Short human detail: SSID, MAC, peer address, error… */
    val detail: String,
    /** When [state] last changed. */
    val since: Long,
)

/**
 * Process-global, protocol-agnostic view of every link's state — the multi-link counterpart of
 * [ConnectionState]. Producers (Wi-Fi, Android Auto receiver, protocol engines, BLE companions)
 * call [update]; the main screen renders one chip per published [LinkKind].
 *
 * Adding a protocol needs no UI change: it simply publishes the kinds it owns (OCP).
 */
object LinkStatusBus {
    private val links = java.util.concurrent.ConcurrentHashMap<LinkKind, LinkStatus>()

    /** Observer (MainActivity) — receives the full snapshot on every change, on any thread. */
    @Volatile
    var listener: ((List<LinkStatus>) -> Unit)? = null

    fun snapshot(): List<LinkStatus> = links.values.sortedBy { it.kind.ordinal }

    fun get(kind: LinkKind): LinkStatus? = links[kind]

    fun update(kind: LinkKind, state: LinkState, detail: String = "") {
        val prev = links[kind]
        if (prev != null && prev.state == state && prev.detail == detail) return
        val since = if (prev?.state == state) prev.since else System.currentTimeMillis()
        links[kind] = LinkStatus(kind, state, detail, since)
        if (prev?.state != state) {
            LogBus.log("[LINK] ${kind.logLabel} → $state" + if (detail.isNotBlank()) " ($detail)" else "")
        }
        notifyListener()
    }

    /** Forget [kinds] (e.g. a protocol engine stopped); with no args, forget everything. */
    fun clear(vararg kinds: LinkKind) {
        if (kinds.isEmpty()) links.clear() else kinds.forEach { links.remove(it) }
        notifyListener()
    }

    private fun notifyListener() {
        try {
            listener?.invoke(snapshot())
        } catch (_: Exception) {
        }
    }
}
