// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.ui.screens.piano.pages

import android.Manifest
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.stevenjin.stevenpiano.graph
import dev.stevenjin.stevenpiano.ui.FacesCopy
import dev.stevenjin.stevenpiano.ui.KioskGate
import dev.stevenjin.stevenpiano.ui.components.NoteLine
import dev.stevenjin.stevenpiano.ui.components.SwitchRow
import dev.stevenjin.stevenpiano.ui.screens.piano.Anchored
import dev.stevenjin.stevenpiano.ui.screens.piano.PageRows
import kotlinx.coroutines.launch

/**
 * The camera (M90), a card of the System page: **Camera**, off by default, behind the kiosk PIN as the page's other
 * switches are; turning it on grants the camera as the tablet's device owner, else asks Android for it. **Greeting**, off
 * by default: a "Hi Jane" card here for people ticked Greet on the web panel's People page, and for no one else. Under them
 * what the camera is doing. The camera itself runs in its own process ([dev.stevenjin.stevenpiano.faces.FacesService]).
 */
@Composable
internal fun CameraCard(gate: KioskGate) {
    val graph = LocalContext.current.graph
    val settings by graph.settings.collectAsStateWithLifecycle()
    val status by graph.faces.status.collectAsStateWithLifecycle()
    var refused by rememberSaveable { mutableStateOf(false) }
    // The setting is changed first, whichever way: off must always reach it (never behind an `on && …`).
    val setCamera: (Boolean) -> Unit = { on ->
        graph.appScope.launch {
            val problem = graph.faces.setCamera(on)
            refused = on && problem != null
        }
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        refused = !granted
        if (granted) setCamera(true)
    }
    SystemCard(FacesCopy.TITLE, FacesCopy.LINE) {
        Anchored(PageRows.CAMERA.anchor) {
            SwitchRow(
                PageRows.CAMERA.label,
                checked = settings.cameraOn,
                onChange = { on ->
                    gate.run {
                        when {
                            !on -> setCamera(false)
                            graph.faces.cameraAllowed() || graph.faces.grantCameraAsOwner() -> setCamera(true)
                            else -> ask.launch(Manifest.permission.CAMERA)
                        }
                    }
                },
                note = FacesCopy.SWITCH_NOTE,
                locked = gate.locked,
            )
        }
        if (refused && !settings.cameraOn) NoteLine(FacesCopy.NOT_ALLOWED)
        Anchored(PageRows.GREETING.anchor) {
            SwitchRow(
                PageRows.GREETING.label,
                checked = settings.greetOn,
                onChange = { on -> gate.run { graph.appScope.launch { graph.faces.setGreet(on) } } },
                note = FacesCopy.GREET_NOTE,
                locked = gate.locked,
            )
        }
        FacesCopy.state(status, settings.cameraOn)?.let { line ->
            Text(
                line,
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        NoteLine(FacesCopy.PEOPLE)
    }
}
