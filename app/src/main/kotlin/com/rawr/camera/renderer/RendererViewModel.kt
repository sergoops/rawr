package com.rawr.camera.renderer

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.core.net.toUri
import androidx.lifecycle.viewModelScope
import com.rawr.camera.renderer.library.DngConvertQueue
import com.rawr.camera.renderer.library.DngEntry
import com.rawr.camera.renderer.library.DngLibrary
import com.rawr.camera.settings.model.SettingsCatalog
import com.rawr.camera.settings.preferences.SettingsPreferencesStore
import com.rawr.camera.storage.SafIo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class RendererUiState(
    val selectedId: String? = null,
    val loading: Boolean = false,
    val removing: RenderJob? = null,
    val confirmCancel: Boolean = false
)

internal data class OriginalDeletionUiState(
    val deleting: Boolean = false,
    val failed: List<Pair<DngEntry, String>> = emptyList()
)

internal data class OriginalDeletionRequest(
    val media: List<DngEntry>,
    val saf: List<DngEntry>
)

internal sealed interface RendererEffect {
    data class Message(val text: String) : RendererEffect
    data object Exit : RendererEffect
}

/** Screen state and commands; durable export jobs remain owned by RendererStore/RendererService. */
internal class RendererViewModel(application: Application) : AndroidViewModel(application) {
    val store = RendererStore.get(application)
    private val settings = SettingsPreferencesStore.editor(application, SettingsCatalog.initialState().values)
    private val mutableState = MutableStateFlow(RendererUiState())
    val state = mutableState.asStateFlow()
    private val effectQueue = Channel<RendererEffect>(Channel.BUFFERED)
    val effects = effectQueue.receiveAsFlow()
    private val mutableEditor = MutableStateFlow<RendererEditorSession?>(null)
    val editor = mutableEditor.asStateFlow()
    private val mutablePreview = MutableStateFlow<RendererPreviewSession?>(null)
    val preview = mutablePreview.asStateFlow()
    private var editorJobId: String? = null
    private var refreshJob: Job? = null
    private val convertQueue by lazy { DngConvertQueue.get(getApplication()) }
    private val mutableOriginalDeletion = MutableStateFlow(OriginalDeletionUiState())
    val originalDeletion = mutableOriginalDeletion.asStateFlow()
    private var pendingDeletion: OriginalDeletionRequest? = null

    init {
        viewModelScope.launch {
            store.jobs.collect { jobs ->
                val selected = state.value.selectedId
                if (selected != null && jobs.none { it.id == selected } && !state.value.loading) select(null)
                else synchronizeEditor()
            }
        }
        viewModelScope.launch {
            store.completion.filterNotNull().collect {
                select(null)
                report("Exported to gallery")
            }
        }
    }

    fun onVisible() {
        store.visible = true
        mutablePreview.value?.setVisible(true)
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            store.awaitReady()
            withContext(Dispatchers.IO) { store.refresh() }
            runCatching { DngLibrary.get(getApplication()).requestScan() }
            runCatching { store.resumeInterrupted() }.onFailure { report(it.message) }
            while (isActive) {
                delay(1_000)
                withContext(Dispatchers.IO) { store.refresh() }
            }
        }
    }

    fun onHidden() {
        store.visible = false
        refreshJob?.cancel()
        refreshJob = null
        mutablePreview.value?.setVisible(false)
        store.releasePreview()
    }

    private fun select(id: String?) {
        mutableState.update { it.copy(selectedId = id) }
        synchronizeEditor()
    }

    private fun synchronizeEditor() {
        val selected = store.jobs.value.firstOrNull { it.id == state.value.selectedId && it.width > 0 }
        if (selected?.id != editorJobId) {
            mutablePreview.value?.close()
            editorJobId = selected?.id
            mutableEditor.value = selected?.let { job ->
                val initial = RendererRecipe.decode(job.draft, settings.state.value)
                var presets = initial.filmPresets to initial.agxLooks
                RendererEditorSession(initial) {
                    store.updateDraft(job.id, it)
                    // Presets saved or edited here belong to the shared library.
                    // Push only this editor's own changes, never its stale copy.
                    val next = it.filmPresets to it.agxLooks
                    if (next != presets) {
                        val before = presets
                        presets = next
                        settings.update { global -> global.copy(
                            filmPresets = if (next.first != before.first) next.first else global.filmPresets,
                            agxLooks = if (next.second != before.second) next.second else global.agxLooks) }
                    }
                }
            }
            mutablePreview.value = selected?.let { RendererPreviewSession(it, store, ::report) }
            if (!store.visible) mutablePreview.value?.setVisible(false)
        }
        if (selected != null) mutablePreview.value?.updateJob(selected)
    }

    private val operationRunner by lazy {
        RendererOperationRunner(viewModelScope, mutableState, { store.busy.value }, { store.awaitReady() }, { report(it) }, ::synchronizeEditor)
    }

    private fun operation(work: suspend () -> Unit) {
        operationRunner.launch(work)
    }

    fun import(uri: Uri) = operation { select(store.import(uri, settings.values.first()).id) }
    fun edit(job: RenderJob) = operation { select(store.edit(job, settings.values.first()).id) }
    fun renderOriginal(job: RenderJob) = operation {
        val values = settings.values.first()
        val ready = store.edit(job, values)
        store.export(ready.id, original = true, saveLocationId = values.saveLocationId)
    }
    fun renderAll(items: List<Pair<Uri, String>>) {
        store.renderAll(items) { settings.values.first() }
    }
    fun export(id: String) = operation {
        val saveLocationId = settings.values.first().saveLocationId
        store.export(id, saveLocationId = saveLocationId)
    }

    /**
     * Starts original deletion and returns the MediaStore items for which the
     * caller must show the system delete dialog (null when none remain, a deletion
     * is already running, or SAF-only items were deleted directly). Work runs on
     * [viewModelScope], so rotation during the dialog neither cancels it nor
     * resets the concurrent-delete guard.
     */
    fun beginOriginalDeletion(): List<DngEntry>? {
        if (mutableOriginalDeletion.value.deleting) return null
        val items = convertQueue.deletableOriginals()
        if (items.isEmpty()) return null
        val media = items.filterNot { it.isDocument }
        val saf = items.filter { it.isDocument }
        mutableOriginalDeletion.update { it.copy(deleting = true) }
        pendingDeletion = OriginalDeletionRequest(media, saf)
        if (media.isEmpty()) {
            pendingDeletion = null
            finishOriginalDeletion(saf, confirmed = true)
            return null
        }
        return media
    }

    fun finishOriginalDeletion(confirmed: Boolean) {
        val request = pendingDeletion
        pendingDeletion = null
        if (request == null) {
            mutableOriginalDeletion.update { it.copy(deleting = false) }
            return
        }
        finishOriginalDeletion(request.saf + request.media, confirmed)
    }

    private fun finishOriginalDeletion(items: List<DngEntry>, confirmed: Boolean) {
        val app = getApplication<Application>()
        viewModelScope.launch {
            try {
                val safResults = withContext(Dispatchers.IO) {
                    items.filter { it.isDocument }.map { entry ->
                        val error = runCatching {
                            val tree = entry.treeUri?.toUri() ?: error("Missing SAF folder")
                            if (!SafIo.hasWritePermission(app, tree)) {
                                error("Folder access was revoked. Choose the folder again.")
                            }
                            SafIo.delete(app, entry.uri)
                        }.exceptionOrNull()?.let { it.message ?: "Couldn't delete file" }
                        entry to error
                    }
                }
                safResults.forEach { (entry, error) -> convertQueue.recordDeletion(entry, error) }

                val mediaItems = items.filterNot { it.isDocument }
                if (confirmed) {
                    val deleted = withContext(Dispatchers.IO) {
                        confirmedDeletedMedia(mediaItems) { uri ->
                            runCatching {
                                app.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                            }.getOrDefault(false)
                        }
                    }
                    deleted.forEach { convertQueue.recordDeletion(it, null) }
                }

                val failures = safResults.mapNotNull { (entry, error) -> error?.let { entry to it } }
                mutableOriginalDeletion.update { it.copy(failed = failures) }
                if (confirmed && failures.isEmpty()) convertQueue.dismissResults()
                DngLibrary.get(app).requestScan()
            } finally {
                mutableOriginalDeletion.update { it.copy(deleting = false) }
            }
        }
    }

    fun backToQueue() { select(null); store.cancel() }
    fun back() {
        when {
            store.busy.value -> mutableState.update { it.copy(confirmCancel = true) }
            state.value.loading -> Unit
            state.value.selectedId != null -> backToQueue()
            else -> operation { store.closePreview(); effectQueue.send(RendererEffect.Exit) }
        }
    }
    fun askRemove(job: RenderJob?) { mutableState.update { it.copy(removing = job) } }
    fun remove(job: RenderJob) { askRemove(null); operation { store.remove(job) } }
    fun dismissCancel() { mutableState.update { it.copy(confirmCancel = false) } }
    fun cancelExport() { store.cancel(); dismissCancel() }
    companion object {
        internal fun confirmedDeletedMedia(items: List<DngEntry>, exists: (Uri) -> Boolean): List<DngEntry> =
            items.filterNot { it.isDocument }.filterNot { exists(it.uri) }
    }

    fun report(message: String?) {
        if (!message.isNullOrBlank()) viewModelScope.launch { effectQueue.send(RendererEffect.Message(message)) }
    }
    fun importEditorLut(target: String?, uri: Uri) {
        val session = mutableEditor.value ?: return
        if (store.busy.value) return
        viewModelScope.launch {
            try {
                val stage = withContext(Dispatchers.IO) {
                    com.rawr.camera.settings.preferences.LutProfileFileStore(getApplication()).importCube(uri)
                }
                if (!store.busy.value && mutableEditor.value === session) {
                    session.controller.value.dispatch(com.rawr.camera.settings.architecture.ImportLutStage(target, stage))
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { report(e.message) }
        }
    }

    fun setAdaptiveToneMode(job: RenderJob, mode: com.rawr.camera.settings.model.AutoKeyExposure) {
        if (state.value.loading || store.busy.value) return
        store.updateAdaptiveToneMode(job.id, mode)
    }

    fun setLocalTone(job: RenderJob, shadowsEv: Float) {
        if (state.value.loading || store.busy.value) return
        store.updateLocalTone(job.id, shadowsEv)
    }

    fun saveResolution(job: RenderJob, megapixels: Double) = operation {
        withContext(Dispatchers.IO) { store.save(store.current(job.id).copy(megapixels = megapixels)) }
    }

    override fun onCleared() {
        mutablePreview.value?.close()
        store.releasePreview()
    }
}

/** Admits one exclusive renderer operation, awaiting store readiness before work. */
internal class RendererOperationRunner(
    private val scope: CoroutineScope,
    private val state: MutableStateFlow<RendererUiState>,
    private val isBusy: () -> Boolean,
    private val awaitReady: suspend () -> Unit,
    private val onError: (String?) -> Unit,
    private val onFinished: () -> Unit = {}
) {
    fun launch(work: suspend () -> Unit): Job? {
        if (state.value.loading || isBusy()) return null
        state.update { it.copy(loading = true) }
        return scope.launch {
            try {
                awaitReady()
                work()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError(e.message)
            } finally {
                state.update { it.copy(loading = false) }
                onFinished()
            }
        }
    }
}
