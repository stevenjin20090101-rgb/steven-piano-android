// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.ui

import dev.stevenjin.stevenpiano.faces.BinderFacesLink
import dev.stevenjin.stevenpiano.faces.FacesHost
import dev.stevenjin.stevenpiano.faces.FacesStatus

/**
 * The camera in words (M90): the tablet's Camera card (Piano › System), the "Camera on" mark, the greeting; the web
 * panel's Settings › Camera says the same (settings.js). Pure.
 */
object FacesCopy {
    const val TITLE = "Camera"
    const val LINE = "Who comes to the piano"

    // ---- The switches (Piano › System) ------------------------------------------------------------------------------
    const val SWITCH = "Camera"
    const val SWITCH_NOTE = "The front camera learns who comes to the piano and records the minutes with movement. Everything stays on this tablet; recordings are kept 7 days. No sound."
    const val GREET_SWITCH = "Greeting"
    const val GREET_NOTE = "Says hi on this screen to people ticked Greet on the web panel's People page. No one else's name is ever shown here."
    const val NOT_ALLOWED = "Android didn't allow the camera. Allow it for Steven Piano in Android's settings, then turn this on."
    const val PEOPLE = "Name people, see visitors and play recordings on the web panel's People page, opened over Tailscale. It isn't on the internet link."

    // ---- The mark, on every screen while the camera runs --------------------------------------------------------------
    const val MARK = "Camera on"

    // ---- The greeting -----------------------------------------------------------------------------------------------
    const val CLOSE = "Close"
    const val PLAY = "Play"
    const val THEIR_PIECES = "Your pieces"

    fun hello(name: String) = "Hi $name"

    /** What the camera is doing, under the switches; null while it's off. */
    fun state(status: FacesStatus, on: Boolean): String? {
        if (!on) return null
        return when (status.state) {
            FacesHost.ON -> buildString {
                append(if (status.recording) "On · recording" else "On · looking")
                if (status.lookMs > 0) append(" · a look takes ${status.lookMs} ms")
                if (status.cpuPct > 0) append(" · ${status.cpuPct}% of the processor")
            }
            FacesHost.MODELS -> if (status.progress >= 0) "Fetching the face models… ${status.progress}%" else "Fetching the face models…"
            BinderFacesLink.RESTARTING -> "The camera is starting again…"
            FacesHost.PROBLEM, FacesHost.UNAVAILABLE -> status.problem ?: "The camera couldn't start."
            else -> "Starting the camera…"
        }
    }
}
