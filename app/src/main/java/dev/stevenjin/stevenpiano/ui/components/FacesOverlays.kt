// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.stevenjin.stevenpiano.R
import dev.stevenjin.stevenpiano.faces.Greeting
import dev.stevenjin.stevenpiano.graph
import dev.stevenjin.stevenpiano.ui.FacesCopy
import dev.stevenjin.stevenpiano.ui.PlaybackStarter
import dev.stevenjin.stevenpiano.ui.theme.Motion
import dev.stevenjin.stevenpiano.ui.theme.rememberReducedMotion
import kotlinx.coroutines.delay

/**
 * "Camera on" (M90): while the camera runs, on every screen, the resting screen too, a small quiet capsule at the top
 * end: the camera glyph and the words, in ink (never red: red is the notes' alone; never amber: amber asks for
 * attention). It doesn't move, blink or fade; it's there while the camera is, and gone after. Touches go through it.
 */
@Composable
fun CameraMark(modifier: Modifier = Modifier) {
    val graph = LocalContext.current.graph
    val status by graph.faces.status.collectAsStateWithLifecycle()
    if (!status.on) return
    GlassSurface(
        modifier
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        shape = CircleShape,
        edge = GlassEdge.Outline,
        blur = false,
    ) {
        Row(
            Modifier
                .heightIn(min = 28.dp)
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(painterResource(R.drawable.ic_g_camera), contentDescription = null, modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurface)
            Spacer(Modifier.width(6.dp))
            Text(FacesCopy.MARK, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurface)
        }
    }
}

/**
 * The greeting (M90): "Hi Jane" for a person ticked Greet on the panel's People page, matched at the bench while Greeting
 * is on (the faces process decides: once a visit, a few times a day, never for anyone unticked or unknown), with their
 * recent and most played pieces first, each with Play. A glass card at the top, gone by itself after [SHOWN_MS] or with
 * Close; it fades in and out (a cut under reduced motion) and nothing in it moves.
 */
@Composable
fun GreetingCard(playback: PlaybackStarter, modifier: Modifier = Modifier) {
    val graph = LocalContext.current.graph
    val reduced = rememberReducedMotion()
    var shown by remember { mutableStateOf<Shown?>(null) }
    LaunchedEffect(Unit) {
        graph.faces.greetings.collect { greeting ->
            shown = Shown(greeting, pieces(graph, greeting))
        }
    }
    val current = shown
    LaunchedEffect(current) {
        if (current != null) {
            delay(SHOWN_MS)
            if (shown === current) shown = null
        }
    }
    var last by remember { mutableStateOf<Shown?>(null) }
    if (current != null) last = current
    AnimatedVisibility(
        visible = current != null,
        modifier = modifier,
        enter = Motion.enter(fadeIn(tween(Motion.StandardMs, easing = Motion.Enter)), reduced),
        exit = Motion.exit(fadeOut(tween(Motion.QuickMs, easing = Motion.Leave)), reduced),
        label = "greeting",
    ) {
        val card = last ?: return@AnimatedVisibility
        GlassSurface(
            Modifier
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 16.dp, vertical = 48.dp)
                .widthIn(max = 480.dp),
            shape = RoundedCornerShape(24.dp),
            edge = GlassEdge.Outline,
            fill = GlassFill.Sheet,
        ) {
            Column(
                Modifier
                    .padding(horizontal = 20.dp, vertical = 16.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        FacesCopy.hello(card.greeting.name),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = { shown = null }) { Text(FacesCopy.CLOSE) }
                }
                if (card.pieces.isNotEmpty()) {
                    Text(FacesCopy.THEIR_PIECES, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    for ((id, title) in card.pieces) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                title,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            TextButton(onClick = {
                                playback.play(id, card.pieces.map { it.first })
                                shown = null
                            }) { Text(FacesCopy.PLAY) }
                        }
                    }
                }
            }
        }
    }
}

private class Shown(val greeting: Greeting, val pieces: List<Pair<Long, String>>)

/** The greeting's pieces that are still in the library, in its order, with their titles. */
private suspend fun pieces(graph: dev.stevenjin.stevenpiano.AppGraph, greeting: Greeting): List<Pair<Long, String>> =
    greeting.pieces.take(MAX_PIECES).mapNotNull { id -> runCatching { graph.library.piece(id) }.getOrNull()?.let { id to it.title } }

private const val SHOWN_MS = 12_000L
private const val MAX_PIECES = 4
