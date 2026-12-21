package com.rawr.camera.renderer

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.rawr.camera.renderer.library.DngConvertState
import com.rawr.camera.renderer.library.DngConvertTask
import com.rawr.camera.renderer.library.DngConversion
import com.rawr.camera.renderer.library.DngEntry
import com.rawr.camera.renderer.library.reduceDeletion
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RendererReviewFixesTest {
    private val appContext = ApplicationProvider.getApplicationContext<Context>()

    private fun entry(key: String, uri: String, treeUri: String? = null) = DngEntry(
        key = key,
        uri = Uri.parse(uri),
        name = "$key.dng",
        relativePath = "DCIM/Camera",
        size = 1,
        modifiedMs = 1,
        takenMs = 1,
        treeUri = treeUri,
        documentId = if (treeUri != null) "root/$key.dng" else null,
        treeDocumentId = if (treeUri != null) "root" else null
    )

    @Test fun failedExportTargetCleanupNeverDeletesPublishedMediaStoreRows() {
        val media = Uri.parse("content://media/external/images/media/10")
        val saf = Uri.parse("content://com.example.provider/tree/root/document/root%2Fa.dng")
        assertFalse(shouldDeleteFailedExportTarget(null) { true })
        assertFalse(shouldDeleteFailedExportTarget(media) { true })
        assertFalse(shouldDeleteFailedExportTarget(media) { throw SecurityException("Revoked") })
        assertTrue(shouldDeleteFailedExportTarget(media) { false })
        assertTrue(shouldDeleteFailedExportTarget(saf) { true })
    }

    @Test fun deletionFailureKeepsOriginalDeletableAndClearsOnRetrySuccess() {
        val item = entry("a", "content://media/external/images/media/11")
        val task = DngConvertTask(item, DngConversion.Quarter)
        val initial = DngConvertState(done = 1, succeeded = listOf(task))

        val failed = reduceDeletion(initial, item, "Cannot delete")
        assertEquals(listOf(task), failed.succeeded)
        assertEquals(1, failed.deletionFailed.size)
        assertEquals("Cannot delete", failed.deletionFailed.single().second)

        val failedAgain = reduceDeletion(failed, item, "Still cannot delete")
        assertEquals(1, failedAgain.deletionFailed.size)
        assertEquals(listOf(task), failedAgain.succeeded)

        val succeeded = reduceDeletion(failedAgain, item, null)
        assertTrue(succeeded.deletionFailed.isEmpty())
        assertTrue(succeeded.succeeded.isEmpty())
    }

    @Test fun confirmedDeletedMediaKeepsOnlyMediaRowsThatActuallyDisappeared() {
        val mediaGone = entry("gone", "content://media/external/images/media/12")
        val mediaKept = entry("kept", "content://media/external/images/media/13")
        val safItem = entry("saf", "content://com.example.provider/document/root%2Fsaf.dng", "content://com.example.provider/tree/root")

        val deleted = RendererViewModel.confirmedDeletedMedia(listOf(mediaGone, mediaKept, safItem)) { uri ->
            uri == mediaKept.uri
        }
        assertEquals(listOf(mediaGone), deleted)
    }

    @Test fun operationAwaitsReadinessBeforeWorkAndGuardsConcurrentAdmission() = runTest {
        val state = MutableStateFlow(RendererUiState())
        val gate = CompletableDeferred<Unit>()
        val events = mutableListOf<String>()
        val runner = RendererOperationRunner(this, state, { false }, { gate.await() }, { events += "error:$it" })

        val first = runner.launch { events += "work" }
        runCurrent()
        assertTrue(state.value.loading)
        assertNull(runner.launch { events += "second" })
        assertEquals(emptyList<String>(), events)

        gate.complete(Unit)
        first?.join()
        assertEquals(listOf("work"), events)
        assertFalse(state.value.loading)
    }

    @Test fun operationRejectsWhenStoreBusyAndReportsFailuresWithoutStuckLoading() = runTest {
        val state = MutableStateFlow(RendererUiState())
        var busy = true
        val errors = mutableListOf<String?>()
        var finished = 0
        val runner = RendererOperationRunner(this, state, { busy }, {}, { errors += it }, { finished++ })

        assertNull(runner.launch { throw AssertionError("must not run while busy") })
        assertFalse(state.value.loading)

        busy = false
        runner.launch { throw IllegalStateException("boom") }?.join()
        assertEquals(listOf<String?>("boom"), errors)
        assertEquals(1, finished)
        assertFalse(state.value.loading)

        runner.launch { throw CancellationException("stop") }?.join()
        assertEquals(listOf<String?>("boom"), errors)
        assertFalse(state.value.loading)
    }
}
