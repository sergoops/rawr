package com.rawr.camera.integration

import com.rawr.camera.integration.StillPublicationQueue.DngCompletion
import com.rawr.camera.integration.StillPublicationQueue.JpegCompletion
import com.rawr.camera.integration.StillPublicationQueue.OfferResult
import com.rawr.camera.integration.StillPublicationQueue.Ready
import com.rawr.camera.integration.StillPublicationQueue.Target
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StillPublicationQueueTest {
    @Test
    fun ordersOutOfOrderCompletionsBeforePublishing() {
        val queue = StillPublicationQueue()
        queue.begin(
            1,
            listOf(
                Target.Dng("base.dng", merged = false),
                Target.Dng("merged.dng", merged = true),
                Target.Jpeg("out.jpg"),
            )
        )
        assertEquals(OfferResult.Accepted, queue.offerJpeg(1, JpegCompletion(true, "", false)))
        assertNull(queue.next(1), "JPEG must wait for both DNGs")
        assertEquals(OfferResult.Accepted, queue.offerDng(1, DngCompletion("merged.dng", true, "")))
        assertNull(queue.next(1), "merged DNG must wait for the base DNG")

        assertEquals(OfferResult.Accepted, queue.offerDng(1, DngCompletion("base.dng", false, "disk")))
        val base = queue.next(1) as Ready.Dng
        assertEquals(DngCompletion("base.dng", false, "disk"), base.completion)
        val merged = queue.next(1) as Ready.Dng
        assertEquals("merged.dng", merged.completion.displayName)
        val jpeg = queue.next(1) as Ready.Jpeg
        assertTrue(jpeg.completion.success)
        assertNull(queue.next(1))
    }

    @Test
    fun duplicateAndLateCompletionsAreIgnored() {
        val queue = StillPublicationQueue()
        assertNull(queue.next(7))
        assertEquals(OfferResult.NoTarget, queue.offerDng(7, DngCompletion("base.dng", true, "")))
        queue.begin(7, listOf(Target.Dng("base.dng", merged = false), Target.Jpeg("out.jpg")))
        val completion = DngCompletion("base.dng", true, "")
        assertEquals(OfferResult.Accepted, queue.offerDng(7, completion))
        assertEquals(OfferResult.Duplicate, queue.offerDng(7, completion))
        assertEquals(OfferResult.Accepted, queue.offerJpeg(7, JpegCompletion(true, "", false)))
        assertEquals(OfferResult.Duplicate, queue.offerJpeg(7, JpegCompletion(false, "late", false)))
        assertEquals(OfferResult.NoTarget, queue.offerDng(7, DngCompletion("unknown.dng", true, "")))
        assertEquals(Ready.Dng(completion), queue.next(7))
        assertEquals(OfferResult.Duplicate, queue.offerDng(7, completion))
        assertEquals(Ready.Jpeg(JpegCompletion(true, "", false)), queue.next(7))
        assertEquals(OfferResult.Duplicate, queue.offerJpeg(7, JpegCompletion(true, "", false)))
        queue.forget(7)
        assertEquals(OfferResult.NoTarget, queue.offerJpeg(7, JpegCompletion(true, "", false)))
        assertEquals(OfferResult.NoTarget, queue.offerDng(7, completion))
        assertNull(queue.next(7))
    }

    @Test
    fun failureAliasNormalizesMergedName() {
        val queue = StillPublicationQueue()
        queue.begin(2, listOf(Target.Dng("base.dng", merged = false), Target.Dng("merged.dng", merged = true)))
        assertEquals(OfferResult.Accepted, queue.offerDng(2, DngCompletion("base.dng", true, "")))
        assertEquals(OfferResult.Accepted, queue.offerDng(2, DngCompletion("merged", false, "merge_failed")))
        assertEquals("base.dng", (queue.next(2) as Ready.Dng).completion.displayName)
        val merged = queue.next(2) as Ready.Dng
        assertEquals("merged.dng", merged.completion.displayName)
        assertFalse(merged.completion.success)
        assertEquals("merge_failed", merged.completion.error)
        assertEquals(OfferResult.Duplicate, queue.offerDng(2, DngCompletion("merged.dng", false, "again")))
    }

    @Test
    fun filmFallbackAppendsDngAfterTriggeringJpeg() {
        val queue = StillPublicationQueue()
        queue.begin(3, listOf(Target.Dng("base.dng", merged = false), Target.Jpeg("out.jpg")))
        assertEquals(OfferResult.Accepted, queue.offerDng(3, DngCompletion("base.dng", true, "")))
        assertEquals(OfferResult.Accepted, queue.offerJpeg(3, JpegCompletion(false, "film_memory", true)))
        assertEquals("base.dng", (queue.next(3) as Ready.Dng).completion.displayName)
        assertTrue((queue.next(3) as Ready.Jpeg).completion.filmFallbackMemory)
        assertTrue(queue.expectFallbackDng(3, "merged.dng", merged = true))
        assertFalse(queue.expectFallbackDng(3, "merged.dng", merged = true))
        assertEquals(OfferResult.Accepted, queue.offerDng(3, DngCompletion("merged.dng", true, "")))
        assertEquals("merged.dng", (queue.next(3) as Ready.Dng).completion.displayName)
        assertNull(queue.next(3))
    }

    @Test
    fun fallbackDngBeforeUndeliveredJpegKeepsDngFirst() {
        val queue = StillPublicationQueue()
        queue.begin(4, listOf(Target.Dng("base.dng", merged = false), Target.Jpeg("out.jpg")))
        assertEquals(OfferResult.Accepted, queue.offerDng(4, DngCompletion("base.dng", true, "")))
        assertEquals("base.dng", (queue.next(4) as Ready.Dng).completion.displayName)
        assertTrue(queue.expectFallbackDng(4, "extra.dng", merged = false))
        assertEquals(OfferResult.Accepted, queue.offerDng(4, DngCompletion("extra.dng", true, "")))
        assertEquals(OfferResult.Accepted, queue.offerJpeg(4, JpegCompletion(true, "", false)))
        assertEquals("extra.dng", (queue.next(4) as Ready.Dng).completion.displayName)
        assertTrue((queue.next(4) as Ready.Jpeg).completion.success)
    }
}
