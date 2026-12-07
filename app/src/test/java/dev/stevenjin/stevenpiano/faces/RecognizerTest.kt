// ============================================================================
//  Steven Piano - Android player for the self-playing acoustic piano
//  Copyright (c) 2026 Steven Jin <stevenjin20090101@gmail.com>
//  Original author & creator: Steven Jin.
//  Licensed under the MIT License (see LICENSE). This copyright and attribution
//  notice MUST be preserved in all copies or substantial portions of the work.
//  Authorship provenance (Ed25519 fingerprint): eab16a502f679465  - see PROVENANCE.md
// ============================================================================

package dev.stevenjin.stevenpiano.faces

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Palm's matching rules (M90) on made-up features: random unit vectors, and faces built to sit at an exact likeness to
 * them. No real face is used anywhere in these tests.
 */
class RecognizerTest {
    private val random = Random(90)
    private var nextId = 100L
    private val recognizer = Recognizer { nextId++ }

    /** A random unit feature. */
    private fun feature(): FloatArray = FaceMath.normalised(FloatArray(FaceMath.FEATURE) { (random.nextDouble() * 2 - 1).toFloat() })

    /** A unit feature at likeness [likeness] to each of [bases] (orthonormal), the rest random and orthogonal to them. */
    private fun near(vararg pairs: Pair<FloatArray, Float>): FloatArray {
        var noise = feature()
        for ((base, _) in pairs) {
            val dot = FaceMath.cosine(noise, base)
            noise = FloatArray(noise.size) { noise[it] - dot * base[it] }
        }
        noise = FaceMath.normalised(noise)
        val rest = sqrt(1.0 - pairs.sumOf { (it.second * it.second).toDouble() }).toFloat()
        return FaceMath.normalised(FloatArray(noise.size) { i -> pairs.sumOf { (it.first[i] * it.second).toDouble() }.toFloat() + rest * noise[i] })
    }

    /** Two features at right angles. */
    private fun orthogonalPair(): Pair<FloatArray, FloatArray> {
        val a = feature()
        val b = near(a to 0f)
        return a to b
    }

    private fun box(x: Float = 200f, w: Float = 100f, score: Float = 0.95f) = FaceBox(x, 150f, w, w * 1.2f, score, FloatArray(10))

    private fun seen(feature: FloatArray, x: Float = 200f, w: Float = 100f, score: Float = 0.95f, sharp: Double = 80.0) = Seen(box(x, w, score), feature, sharp)

    private fun know(id: Long, vararg pictures: FloatArray, named: Boolean = false, lastKeptAt: Long = 0L) {
        recognizer.people[id] = Known(named, pictures.toMutableList(), lastKeptAt)
    }

    @Test
    fun `a face is named at 0_50 to its closest picture, and not below`() {
        val a = feature()
        know(1, a)
        assertEquals(1L, recognizer.look(listOf(seen(near(a to 0.51f))), 0).single().personId)
        recognizer.reset()
        val below = recognizer.look(listOf(seen(near(a to 0.49f))), 10_000).single()
        assertNull("strangers scored up to 0.46 on Palm", below.personId)
        assertFalse(below.created)
    }

    @Test
    fun `a followed face holds at 0_30 with no break, and needs 0_40 after one`() {
        val a = feature()
        know(1, a)
        assertEquals(1L, recognizer.look(listOf(seen(near(a to 0.60f))), 0).single().personId)
        assertEquals("unbroken, strong 0.5 s ago", 1L, recognizer.look(listOf(seen(near(a to 0.33f))), 500).single().personId)
        assertEquals(1L, recognizer.look(listOf(seen(near(a to 0.33f))), 1_000).single().personId)
        // A break: 3 s unseen (more than 2 s).
        assertNull(recognizer.look(listOf(seen(near(a to 0.35f))), 4_000).single().personId)
        recognizer.reset()
        assertEquals(1L, recognizer.look(listOf(seen(near(a to 0.60f))), 20_000).single().personId)
        assertEquals("after a break, 0.40 still holds", 1L, recognizer.look(listOf(seen(near(a to 0.42f))), 22_600).single().personId)
    }

    @Test
    fun `the 0_30 hold lasts only 10 s after their own strong look`() {
        val a = feature()
        know(1, a)
        recognizer.look(listOf(seen(near(a to 0.60f))), 0)
        var t = 500L
        while (t <= 10_000) {
            assertEquals("at $t", 1L, recognizer.look(listOf(seen(near(a to 0.35f))), t).single().personId)
            t += 500
        }
        assertNull("no look of their own for 10.5 s: 0.35 is under 0.40", recognizer.look(listOf(seen(near(a to 0.35f))), 10_500).single().personId)
    }

    @Test
    fun `switching to someone else needs a 0_10 lead`() {
        val (a, b) = orthogonalPair()
        know(1, a)
        know(2, b)
        recognizer.look(listOf(seen(near(a to 0.60f))), 0)
        assertEquals("0.07 ahead is not enough", 1L, recognizer.look(listOf(seen(near(a to 0.45f, b to 0.52f))), 500).single().personId)
        assertEquals("0.15 ahead switches", 2L, recognizer.look(listOf(seen(near(a to 0.40f, b to 0.55f))), 1_000).single().personId)
    }

    @Test
    fun `one face claims one track and one person per look`() {
        val a = feature()
        know(1, a)
        val matches = recognizer.look(listOf(seen(near(a to 0.70f), x = 100f), seen(near(a to 0.60f), x = 400f)), 0)
        assertEquals(listOf(1L), matches.mapNotNull { it.personId })
    }

    @Test
    fun `someone new is learned after three good looks running whose mean matches no one`() {
        val stranger = feature()
        val first = recognizer.look(listOf(seen(near(stranger to 0.9f))), 0).single()
        val second = recognizer.look(listOf(seen(near(stranger to 0.9f))), 500).single()
        assertTrue(first.personId == null && second.personId == null)
        val third = recognizer.look(listOf(seen(near(stranger to 0.9f))), 1_000).single()
        assertTrue(third.created && third.keep)
        assertEquals(100L, third.personId)
        assertEquals("and they are known from then on", 100L, recognizer.look(listOf(seen(near(stranger to 0.9f))), 1_500).single().personId)
    }

    @Test
    fun `no one is learned from small, unsure or blurred faces, or looks that don't run`() {
        val stranger = feature()
        fun three(start: Long, gapMs: Long = 500, make: () -> Seen): List<Match> = (0 until 3).flatMap { recognizer.look(listOf(make()), start + it * gapMs) }
        assertTrue(three(0) { seen(near(stranger to 0.9f), w = 50f) }.none { it.created })
        recognizer.reset()
        assertTrue(three(20_000) { seen(near(stranger to 0.9f), score = 0.85f) }.none { it.created })
        recognizer.reset()
        assertTrue(three(40_000) { seen(near(stranger to 0.9f), sharp = 20.0) }.none { it.created })
        recognizer.reset()
        // A look with no face between: the run starts again.
        recognizer.look(listOf(seen(near(stranger to 0.9f))), 60_000)
        recognizer.look(listOf(seen(near(stranger to 0.9f))), 60_500)
        recognizer.look(emptyList(), 61_000)
        assertFalse(recognizer.look(listOf(seen(near(stranger to 0.9f))), 61_500).single().created)
        recognizer.reset()
        assertTrue("faces under 36 px are not looked at", recognizer.look(listOf(seen(stranger, w = 30f)), 80_000).isEmpty())
        assertTrue(recognizer.people.isEmpty())
    }

    @Test
    fun `three weak looks whose mean is someone's are theirs, not a new person`() {
        val a = feature()
        know(1, a)
        val looks = (0 until 3).map { recognizer.look(listOf(seen(near(a to 0.45f))), it * 500L).single() }
        assertNull(looks[0].personId)
        assertEquals(1L, looks[2].personId)
        assertFalse(looks.any { it.created })
        assertEquals(setOf(1L), recognizer.people.keys)
    }

    @Test
    fun `a picture is kept only when surely them, unlike the rest, at most every 20 s and 12 in all`() {
        val (a, b) = orthogonalPair()
        know(1, a)
        know(2, b)
        assertTrue("0.60, alone, good", recognizer.look(listOf(seen(near(a to 0.60f))), 100_000).single().keep)
        assertEquals(2, recognizer.people.getValue(1).pictures.size)
        assertFalse("within 20 s", recognizer.look(listOf(seen(near(a to 0.60f))), 110_000).single().keep)
        recognizer.reset()
        assertFalse("0.85 alike to one kept", recognizer.look(listOf(seen(near(a to 0.85f))), 130_000).single().keep)
        recognizer.reset()
        assertFalse("not 0.10 ahead of someone else", recognizer.look(listOf(seen(near(a to 0.58f, b to 0.50f))), 160_000).single().keep)
        recognizer.reset()
        assertFalse("under 0.55", recognizer.look(listOf(seen(near(a to 0.52f))), 190_000).single().keep)
        recognizer.reset()
        val full = feature()
        know(3, *Array(12) { near(full to 0.6f) })
        assertFalse("twelve kept", recognizer.look(listOf(seen(near(full to 0.6f), x = 450f)), 200_000).single().keep)
    }

    @Test
    fun `automatic merging joins two unnamed people only, never named, never a pair kept apart`() {
        val base = feature()
        val one = Known(false, mutableListOf(near(base to 0.85f), near(base to 0.85f)))
        val two = Known(false, mutableListOf(near(base to 0.85f), near(base to 0.85f)))
        assertEquals(2L to 1L, Duplicates.nextMerge(mapOf(1L to one, 2L to two), emptySet()))
        assertNull("one is named", Duplicates.nextMerge(mapOf(1L to one, 2L to Known(true, two.pictures)), emptySet()))
        assertNull("seen in the same frame, or answered no", Duplicates.nextMerge(mapOf(1L to one, 2L to two), setOf(PersonPair.of(2, 1))))
        val far = Known(false, mutableListOf(near(base to 0.6f), near(base to 0.6f)))
        assertNull("average under 0.62", Duplicates.nextMerge(mapOf(1L to one, 3L to far), emptySet()))
    }

    @Test
    fun `look-alikes are suggested from 0_30 and a no is remembered`() {
        val base = feature()
        val people = mapOf(
            1L to Known(true, mutableListOf(near(base to 0.7f))),
            2L to Known(false, mutableListOf(near(base to 0.7f))),
            3L to Known(false, mutableListOf(feature())),
        )
        val suggestions = Duplicates.suggestions(people, emptySet())
        assertEquals(listOf(1L to 2L), suggestions.map { it.a to it.b })
        assertTrue(suggestions.single().likeness >= Duplicates.SUGGEST)
        assertTrue(Duplicates.suggestions(people, setOf(PersonPair.of(1, 2))).isEmpty())
    }
}
