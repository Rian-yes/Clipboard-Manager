package nocom.rian.clipboardmanager.ui

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.Pager
import androidx.paging.PagingConfig
import androidx.paging.PagingData
import androidx.paging.cachedIn
import androidx.paging.map
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nocom.rian.clipboardmanager.db.AppDatabase
import nocom.rian.clipboardmanager.db.ClipFilter
import nocom.rian.clipboardmanager.db.ClipQueryParams
import nocom.rian.clipboardmanager.db.ClipSearchField
import nocom.rian.clipboardmanager.db.ClipSortOrder
import nocom.rian.clipboardmanager.db.ClipboardItem
import nocom.rian.clipboardmanager.db.ClipboardRepository
import nocom.rian.clipboardmanager.db.ClipboardSummary
import nocom.rian.clipboardmanager.db.ScrollBubbleInfo
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class, FlowPreview::class)
class ClipboardViewModel(application: Application) : AndroidViewModel(application) {

    private data class ClipFlagOverride(
        val isPinned: Boolean,
        val isFavorite: Boolean,
        val isSensitive: Boolean
    )

    private val repository: ClipboardRepository

    val pagedClips: Flow<PagingData<ClipboardSummary>>
    val filteredCount: StateFlow<Int>
    val selectedAllPinned: StateFlow<Boolean>

    private val _localOverrides = MutableStateFlow<Map<Int, ClipFlagOverride>>(emptyMap())

    private val _expandedIds = MutableStateFlow<Set<Int>>(emptySet())
    val expandedIds: StateFlow<Set<Int>> = _expandedIds

    private val _expandedFullTexts = MutableStateFlow<Map<Int, String>>(emptyMap())
    val expandedFullTexts: StateFlow<Map<Int, String>> = _expandedFullTexts

    private val _selectedIds = MutableStateFlow<Set<Int>>(emptySet())
    val selectedIds: StateFlow<Set<Int>> = _selectedIds

    private val _isSelectionMode = MutableStateFlow(false)
    val isSelectionMode: StateFlow<Boolean> = _isSelectionMode

    private val _revealedSensitiveIds = MutableStateFlow<Set<Int>>(emptySet())
    val revealedSensitiveIds: StateFlow<Set<Int>> = _revealedSensitiveIds

    private val _searchQuery = MutableStateFlow("")

    enum class Filter { ALL, PINNED, FAVORITES, IMAGES, SENSITIVE, LABELED }
    private val _activeFilter = MutableStateFlow(Filter.ALL)
    val activeFilter: StateFlow<Filter> = _activeFilter

    enum class SearchField {
        ALL,
        CONTENT,
        APP_NAME,
        LABEL,
        PACKAGE,
        WINDOW,
        ACTIVITY,
        PREVIOUS_APP_NAME,
        PREVIOUS_PACKAGE,
        PREVIOUS_WINDOW,
        PREVIOUS_ACTIVITY
    }
    private val _searchField = MutableStateFlow(SearchField.ALL)
    val searchField: StateFlow<SearchField> = _searchField

    enum class SortOrder { NEWEST, OLDEST, LAST_USED, ALPHA, ALPHA_APP, TYPE }
    private val _sortOrder = MutableStateFlow(SortOrder.NEWEST)
    val sortOrder: StateFlow<SortOrder> = _sortOrder

    private val queryParams: StateFlow<ClipQueryParams>

    // Tracks sequential execution per (itemId, flag) so rapid toggles on different flags never cancel each other
    private val dbWriteJobs = mutableMapOf<String, Job>()
    private val fullTextFetchJobs = mutableMapOf<Int, Job>()

    // ── 1. INITIALIZATION & REACTIVE STREAMS ───────────────────────────────────

    init {
        val dao = AppDatabase.getDatabase(application).clipboardDao()
        repository = ClipboardRepository(dao)

        val debouncedQuery = _searchQuery
            .debounce { query -> if (query.isBlank()) 0L else 200L }
            .distinctUntilChanged()

        queryParams = combine(
            debouncedQuery,
            _activeFilter,
            _searchField,
            _sortOrder
        ) { query, filter, searchField, sortOrder ->
            ClipQueryParams(
                query = query,
                filter = filter.toClipFilter(),
                searchField = searchField.toClipSearchField(),
                sortOrder = sortOrder.toClipSortOrder()
            )
        }.stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = ClipQueryParams()
        )

        filteredCount = queryParams
            .flatMapLatest { params -> repository.observeCount(params) }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = 0
            )

        selectedAllPinned = _selectedIds
            .mapLatest { ids ->
                if (ids.isEmpty()) false
                else withContext(Dispatchers.IO) { repository.areAllPinned(ids) }
            }
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000L),
                initialValue = false
            )

        val basePagedClips = queryParams
            .flatMapLatest { params ->
                Pager(
                    config = PagingConfig(
                        pageSize = 60,
                        initialLoadSize = 120,
                        prefetchDistance = 40,
                        enablePlaceholders = true,
                        maxSize = PagingConfig.MAX_SIZE_UNBOUNDED,
                        jumpThreshold = 500
                    ),
                    pagingSourceFactory = { repository.getPagedSummaries(params) }
                ).flow
            }
            .cachedIn(viewModelScope)

        pagedClips = combine(basePagedClips, _localOverrides) { pagingData, overrides ->
            if (overrides.isEmpty()) {
                pagingData
            } else {
                pagingData.map { item ->
                    val ov = overrides[item.id] ?: return@map item
                    item.copy(
                        isPinned = ov.isPinned,
                        isFavorite = ov.isFavorite,
                        isSensitive = ov.isSensitive
                    )
                }
            }
        }
    }

    private fun Filter.toClipFilter(): ClipFilter = when (this) {
        Filter.ALL -> ClipFilter.ALL
        Filter.PINNED -> ClipFilter.PINNED
        Filter.FAVORITES -> ClipFilter.FAVORITES
        Filter.IMAGES -> ClipFilter.IMAGES
        Filter.SENSITIVE -> ClipFilter.SENSITIVE
        Filter.LABELED -> ClipFilter.LABELED
    }

    private fun SearchField.toClipSearchField(): ClipSearchField = when (this) {
        SearchField.ALL -> ClipSearchField.ALL
        SearchField.CONTENT -> ClipSearchField.CONTENT
        SearchField.APP_NAME -> ClipSearchField.APP_NAME
        SearchField.LABEL -> ClipSearchField.LABEL
        SearchField.PACKAGE -> ClipSearchField.PACKAGE
        SearchField.WINDOW -> ClipSearchField.WINDOW
        SearchField.ACTIVITY -> ClipSearchField.ACTIVITY
        SearchField.PREVIOUS_APP_NAME -> ClipSearchField.PREVIOUS_APP_NAME
        SearchField.PREVIOUS_PACKAGE -> ClipSearchField.PREVIOUS_PACKAGE
        SearchField.PREVIOUS_WINDOW -> ClipSearchField.PREVIOUS_WINDOW
        SearchField.PREVIOUS_ACTIVITY -> ClipSearchField.PREVIOUS_ACTIVITY
    }

    private fun SortOrder.toClipSortOrder(): ClipSortOrder = when (this) {
        SortOrder.NEWEST -> ClipSortOrder.NEWEST
        SortOrder.OLDEST -> ClipSortOrder.OLDEST
        SortOrder.LAST_USED -> ClipSortOrder.LAST_USED
        SortOrder.ALPHA -> ClipSortOrder.ALPHA
        SortOrder.ALPHA_APP -> ClipSortOrder.ALPHA_APP
        SortOrder.TYPE -> ClipSortOrder.TYPE
    }

    // ── Helper for per-flag sequential atomic DB updates ───────────────────────

    private fun safelyExecuteFlagWrite(
        itemId: Int,
        flagKey: String,
        expected: ClipFlagOverride,
        block: suspend () -> Unit
    ) {
        val jobKey = "$itemId:$flagKey"
        dbWriteJobs[jobKey]?.cancel()
        dbWriteJobs[jobKey] = viewModelScope.launch(Dispatchers.IO) {
            block()
            val dbItem = repository.findById(itemId)
            val currentOverride = _localOverrides.value[itemId]
            if (dbItem != null && currentOverride == expected &&
                dbItem.isPinned == expected.isPinned &&
                dbItem.isFavorite == expected.isFavorite &&
                dbItem.isSensitive == expected.isSensitive
            ) {
                _localOverrides.value = _localOverrides.value - itemId
            }
        }
    }

    // ── 2. SEARCH & FILTER SETTERS ─────────────────────────────────────────────

    fun setSearchQuery(query: String) { _searchQuery.value = query }
    fun setFilter(filter: Filter) { _activeFilter.value = filter }
    fun setSearchField(field: SearchField) { _searchField.value = field }
    fun setSortOrder(order: SortOrder) { _sortOrder.value = order }

    suspend fun getScrollBubbleInfo(position: Int): ScrollBubbleInfo? =
        withContext(Dispatchers.IO) {
            repository.getScrollBubbleInfo(queryParams.value, position)
        }

    // ── 3. SELECTION & EXPANSION MANAGEMENT ────────────────────────────────────

    fun toggleExpand(item: ClipboardSummary) {
        val current = _expandedIds.value
        val collapsing = current.contains(item.id)
        if (collapsing) {
            _expandedIds.value = current - item.id
            fullTextFetchJobs.remove(item.id)?.cancel()
            if (_expandedFullTexts.value.containsKey(item.id)) {
                _expandedFullTexts.value = _expandedFullTexts.value - item.id
            }
        } else {
            _expandedIds.value = current + item.id
            if (item.isTruncated && !_expandedFullTexts.value.containsKey(item.id)) {
                ensureFullTextLoaded(item.id)
            }
        }
    }

    fun ensureFullTextLoaded(itemId: Int) {
        if (_expandedFullTexts.value.containsKey(itemId)) return
        fullTextFetchJobs[itemId]?.cancel()
        fullTextFetchJobs[itemId] = viewModelScope.launch(Dispatchers.IO) {
            val fullClip = repository.findById(itemId)?.clip ?: return@launch
            if (_expandedIds.value.contains(itemId)) {
                _expandedFullTexts.value = _expandedFullTexts.value + (itemId to fullClip)
            }
        }
    }

    fun toggleSelection(item: ClipboardSummary) {
        val current = _selectedIds.value
        _selectedIds.value = if (current.contains(item.id)) current - item.id else current + item.id
        _isSelectionMode.value = _selectedIds.value.isNotEmpty()
    }

    fun selectAllCurrentFilter() = viewModelScope.launch {
        val totalVisible = filteredCount.value
        if (totalVisible > 0 && _selectedIds.value.size == totalVisible) {
            clearSelection()
            return@launch
        }
        val ids = withContext(Dispatchers.IO) {
            repository.getIds(queryParams.value).toSet()
        }
        _selectedIds.value = ids
        _isSelectionMode.value = ids.isNotEmpty()
    }

    fun clearSelection() {
        _selectedIds.value = emptySet()
        _isSelectionMode.value = false
    }

    // ── 4. ITEM STATE TOGGLES (OPTIMISTIC, TARGETED COLUMN UPDATES) ───────────

    private fun currentFlags(item: ClipboardSummary): ClipFlagOverride =
        _localOverrides.value[item.id] ?: ClipFlagOverride(
            isPinned = item.isPinned,
            isFavorite = item.isFavorite,
            isSensitive = item.isSensitive
        )

    fun toggleFavorite(item: ClipboardSummary) {
        val updated = currentFlags(item).let { it.copy(isFavorite = !it.isFavorite) }
        _localOverrides.value = _localOverrides.value + (item.id to updated)

        safelyExecuteFlagWrite(item.id, "favorite", updated) {
            repository.updateFavoriteStatus(item.id, updated.isFavorite)
        }
    }

    fun toggleSensitive(item: ClipboardSummary) {
        val updated = currentFlags(item).let { it.copy(isSensitive = !it.isSensitive) }
        _localOverrides.value = _localOverrides.value + (item.id to updated)

        if (updated.isSensitive && _expandedIds.value.contains(item.id)) {
            _expandedIds.value = _expandedIds.value - item.id
            fullTextFetchJobs.remove(item.id)?.cancel()
            _expandedFullTexts.value = _expandedFullTexts.value - item.id
        }

        safelyExecuteFlagWrite(item.id, "sensitive", updated) {
            repository.updateSensitiveStatus(item.id, updated.isSensitive)
        }
    }

    fun togglePin(item: ClipboardSummary) {
        val updated = currentFlags(item).let { it.copy(isPinned = !it.isPinned) }
        _localOverrides.value = _localOverrides.value + (item.id to updated)

        safelyExecuteFlagWrite(item.id, "pin", updated) {
            repository.updatePinStatus(item.id, updated.isPinned)
        }
    }

    fun toggleRevealSensitive(itemId: Int) {
        val current = _revealedSensitiveIds.value
        val willBeHidden = current.contains(itemId)

        _revealedSensitiveIds.value = if (willBeHidden) current - itemId else current + itemId

        if (willBeHidden) {
            _expandedIds.value = _expandedIds.value - itemId
            fullTextFetchJobs.remove(itemId)?.cancel()
            _expandedFullTexts.value = _expandedFullTexts.value - itemId
        }
    }

    fun togglePinSelectedClips() = viewModelScope.launch {
        val ids = _selectedIds.value
        if (ids.isEmpty()) return@launch

        withContext(Dispatchers.IO) {
            val allPinned = repository.areAllPinned(ids)
            repository.updatePinStatusForIds(ids, !allPinned)
        }
        clearSelection()
    }

    // ── 5. DATABASE MUTATIONS (INSERT / UPDATE) ───────────────────────────────

    fun insert(clip: String) = viewModelScope.launch(Dispatchers.IO) {
        repository.insert(
            ClipboardItem(
                clip = clip,
                appName = "Manual Entry",
                packageName = "nocom.rian.clipboardmanager",
                timestamp = System.currentTimeMillis()
            )
        )
    }

    fun updateLabel(item: ClipboardSummary, label: String?) = viewModelScope.launch(Dispatchers.IO) {
        repository.updateLabel(item.id, label)
    }

    fun restoreClip(item: ClipboardItem) = viewModelScope.launch(Dispatchers.IO) {
        repository.insert(item.copy(id = 0))
    }

    fun updateClipById(
        itemId: Int,
        newClip: String?,
        newLabel: String?,
        newAppName: String?,
        newPackageName: String?,
        newWindowLabel: String?,
        newActivityName: String?,
        newPreviousAppName: String?,
        newPreviousPackageName: String?,
        newPreviousWindowLabel: String?,
        newPreviousActivityName: String?
    ) = viewModelScope.launch(Dispatchers.IO) {
        val item = repository.findById(itemId) ?: return@launch
        repository.update(
            item.copy(
                clip = if (item.mimeType?.startsWith("image/") == true) item.clip else newClip,
                label = newLabel,
                appName = newAppName,
                packageName = newPackageName,
                windowLabel = newWindowLabel,
                activityName = newActivityName,
                previousAppName = newPreviousAppName,
                previousPackageName = newPreviousPackageName,
                previousWindowLabel = newPreviousWindowLabel,
                previousActivityName = newPreviousActivityName
            )
        )
    }

    // ── 6. DELETION ACTIONS & HELPERS (WITH FILE REF COUNTING) ────────────────

    private suspend fun deleteImageFileIfUnreferenced(mimeType: String?, filePath: String?) {
        if (mimeType?.startsWith("image/") == true && filePath != null) {
            val remainingRefs = repository.countByFilePath(filePath)
            if (remainingRefs == 0) {
                val file = File(filePath)
                if (file.exists()) {
                    Log.d("ClipboardViewModel", "Image deleted: $filePath")
                    file.delete()
                }
            } else {
                Log.d("ClipboardViewModel", "Image file $filePath kept as it is referenced by $remainingRefs other item(s)")
            }
        }
    }

    /**
     * Fetches the full [ClipboardItem] before deleting by ID so Undo can restore
     * truncated clips without losing any text.
     */
    fun delete(
        item: ClipboardSummary,
        deleteFile: Boolean = true,
        onDeleted: ((ClipboardItem) -> Unit)? = null
    ) = viewModelScope.launch(Dispatchers.IO) {
        val fullItem = repository.findById(item.id)
        repository.deleteById(item.id)
        if (deleteFile) {
            deleteImageFileIfUnreferenced(
                fullItem?.mimeType ?: item.mimeType,
                fullItem?.filePath ?: item.filePath
            )
        }

        fullTextFetchJobs.remove(item.id)?.cancel()
        _expandedIds.value = _expandedIds.value - item.id
        _expandedFullTexts.value = _expandedFullTexts.value - item.id
        _localOverrides.value = _localOverrides.value - item.id
        if (_selectedIds.value.contains(item.id)) {
            val remaining = _selectedIds.value - item.id
            _selectedIds.value = remaining
            _isSelectionMode.value = remaining.isNotEmpty()
        }

        if (fullItem != null && onDeleted != null) {
            withContext(Dispatchers.Main) { onDeleted(fullItem) }
        }
    }

    fun deleteImageFile(item: ClipboardItem) = viewModelScope.launch(Dispatchers.IO) {
        deleteImageFileIfUnreferenced(item.mimeType, item.filePath)
    }

    fun deleteAllUnpinned() = viewModelScope.launch(Dispatchers.IO) {
        val unpinnedPaths = repository.getUnpinnedItems()
            .filter { it.mimeType?.startsWith("image/") == true }
            .mapNotNull { it.filePath }
            .toSet()
        repository.clearUnpinned()
        unpinnedPaths.forEach { path ->
            deleteImageFileIfUnreferenced("image/*", path)
        }
    }

    fun deleteSelectedClips() = viewModelScope.launch {
        val ids = _selectedIds.value
        if (ids.isEmpty()) return@launch

        withContext(Dispatchers.IO) {
            val candidateImagePaths = repository.getImagePathsForIds(ids).toSet()
            repository.deleteByIds(ids)
            candidateImagePaths.forEach { path ->
                deleteImageFileIfUnreferenced("image/*", path)
            }
        }
        clearSelection()
    }

    // ── 7. SYSTEM INTERACTION (CLIPBOARD COPY & SHARE) ────────────────────────

    fun copyToClipboard(
        context: Context,
        item: ClipboardSummary,
        onComplete: (() -> Unit)? = null
    ) {
        val appContext = context.applicationContext
        val clipboard = appContext.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager

        if (item.isImage) {
            val file = File(item.filePath ?: run { onComplete?.invoke(); return })
            if (!file.exists()) {
                Log.e("ClipboardViewModel", "Image missing: ${item.filePath}")
                onComplete?.invoke()
                return
            }
            val uri = FileProvider.getUriForFile(
                appContext, "${appContext.packageName}.fileprovider", file
            )
            clipboard.setPrimaryClip(ClipData.newUri(appContext.contentResolver, "Copied Image", uri))
            viewModelScope.launch(Dispatchers.IO) {
                repository.refreshExistingClip(item.id, System.currentTimeMillis())
            }
            onComplete?.invoke()
            return
        }

        if (!item.isTruncated) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Copied Clip", item.clipPreview ?: ""))
            viewModelScope.launch(Dispatchers.IO) {
                repository.refreshExistingClip(item.id, System.currentTimeMillis())
            }
            onComplete?.invoke()
            return
        }

        val cachedFull = _expandedFullTexts.value[item.id]
        if (cachedFull != null) {
            clipboard.setPrimaryClip(ClipData.newPlainText("Copied Clip", cachedFull))
            viewModelScope.launch(Dispatchers.IO) {
                repository.refreshExistingClip(item.id, System.currentTimeMillis())
            }
            onComplete?.invoke()
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            val fullText = repository.findById(item.id)?.clip ?: item.clipPreview ?: ""
            repository.refreshExistingClip(item.id, System.currentTimeMillis())
            withContext(Dispatchers.Main) {
                clipboard.setPrimaryClip(ClipData.newPlainText("Copied Clip", fullText))
                onComplete?.invoke()
            }
        }
    }

    fun shareSummary(
        context: Context,
        item: ClipboardSummary,
        onStarted: (() -> Unit)? = null
    ) {
        if (item.isImage || !item.isTruncated) {
            shareClip(
                context,
                ClipboardItem(
                    id = item.id,
                    date = item.date,
                    time = item.time,
                    timestamp = item.timestamp,
                    clip = item.clipPreview,
                    mimeType = item.mimeType,
                    filePath = item.filePath
                )
            )
            onStarted?.invoke()
            return
        }

        val cachedFull = _expandedFullTexts.value[item.id]
        if (cachedFull != null) {
            shareClip(
                context,
                ClipboardItem(
                    id = item.id,
                    date = item.date,
                    time = item.time,
                    timestamp = item.timestamp,
                    clip = cachedFull,
                    mimeType = item.mimeType,
                    filePath = item.filePath
                )
            )
            onStarted?.invoke()
            return
        }

        viewModelScope.launch(Dispatchers.IO) {
            val fullItem = repository.findById(item.id) ?: return@launch
            withContext(Dispatchers.Main) {
                shareClip(context, fullItem)
                onStarted?.invoke()
            }
        }
    }

    // ── 8. GARBAGE COLLECTION ──────────────────────────────────────────────────

    fun cleanupOrphanedFiles(vararg directories: File) = viewModelScope.launch(Dispatchers.IO) {
        val validPaths = repository.getAllFilePaths().toSet()

        directories.forEach { directory ->
            if (directory.exists() && directory.isDirectory) {
                directory.listFiles()?.forEach { file ->
                    if (!validPaths.contains(file.absolutePath)) {
                        Log.d("ClipboardViewModel", "Garbage collected orphaned file: ${file.name}")
                        file.delete()
                    }
                }
            }
        }
    }
}

fun shareClip(context: Context, item: ClipboardItem) {
    val sendIntent = android.content.Intent().apply {
        action = android.content.Intent.ACTION_SEND
        if (item.mimeType?.startsWith("image/") == true) {
            val file = File(item.filePath ?: return)
            if (!file.exists()) {
                android.widget.Toast.makeText(context, "Image file not found", android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            val uri = FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", file
            )
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            type = item.mimeType
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } else {
            putExtra(android.content.Intent.EXTRA_TEXT, item.clip)
            type = "text/plain"
        }
    }
    val shareIntent = android.content.Intent.createChooser(sendIntent, "Share Clip")
    if (context !is android.app.Activity) {
        shareIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    context.startActivity(shareIntent)
}
