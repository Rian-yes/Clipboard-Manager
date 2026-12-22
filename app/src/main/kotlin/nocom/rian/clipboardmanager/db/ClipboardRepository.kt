package nocom.rian.clipboardmanager.db

import androidx.paging.PagingSource
import kotlinx.coroutines.flow.Flow
import androidx.room.withTransaction

class ClipboardRepository(private val clipboardDao: ClipboardDao) {

    companion object {
        private const val SQLITE_IN_CHUNK_SIZE = 900
    }

    val allClips: Flow<List<ClipboardItem>> = clipboardDao.getAllClips()
    val favoriteClips: Flow<List<ClipboardItem>> = clipboardDao.getFavoriteClips()

    fun getPagedSummaries(params: ClipQueryParams): PagingSource<Int, ClipboardSummary> =
        clipboardDao.getPagedSummaries(ClipboardQueryBuilder.buildPagedSummariesQuery(params))

    fun observeCount(params: ClipQueryParams): Flow<Int> =
        clipboardDao.observeCount(ClipboardQueryBuilder.buildCountQuery(params))

    suspend fun getIds(params: ClipQueryParams): List<Int> =
        clipboardDao.getIds(ClipboardQueryBuilder.buildIdsQuery(params))

    suspend fun getScrollBubbleInfo(params: ClipQueryParams, position: Int): ScrollBubbleInfo? =
        clipboardDao.getScrollBubbleInfo(ClipboardQueryBuilder.buildScrollBubbleQuery(params, position))

    suspend fun getAllFilePaths(): List<String> = clipboardDao.getAllFilePaths()

    suspend fun getImagePathsForIds(ids: Set<Int>): List<String> =
        if (ids.isEmpty()) emptyList()
        else ids.chunked(SQLITE_IN_CHUNK_SIZE).flatMap { chunk ->
            clipboardDao.getImagePathsForIds(chunk)
        }

    suspend fun areAllPinned(ids: Set<Int>): Boolean {
        if (ids.isEmpty()) return false
        return ids.chunked(SQLITE_IN_CHUNK_SIZE).all { chunk ->
            clipboardDao.countUnpinnedInIds(chunk) == 0
        }
    }

    suspend fun updatePinStatusForIds(ids: Set<Int>, pinned: Boolean) {
        ids.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
            clipboardDao.updatePinStatusForIds(chunk, pinned)
        }
    }

    suspend fun deleteById(id: Int) = clipboardDao.deleteById(id)

    suspend fun deleteByIds(ids: Set<Int>) {
        ids.chunked(SQLITE_IN_CHUNK_SIZE).forEach { chunk ->
            clipboardDao.deleteByIds(chunk)
        }
    }

    suspend fun updatePinStatus(id: Int, pinned: Boolean) =
        clipboardDao.updatePinStatus(id, pinned)

    suspend fun updateFavoriteStatus(id: Int, isFavorite: Boolean) =
        clipboardDao.updateFavoriteStatus(id, isFavorite)

    suspend fun updateSensitiveStatus(id: Int, isSensitive: Boolean) =
        clipboardDao.updateSensitiveStatus(id, isSensitive)

    suspend fun insert(item: ClipboardItem) = clipboardDao.insert(item)
    suspend fun update(item: ClipboardItem) = clipboardDao.update(item)
    suspend fun delete(item: ClipboardItem) = clipboardDao.delete(item)
    suspend fun count(): Int = clipboardDao.getTotalClipCount()

    suspend fun findById(id: Int): ClipboardItem? = clipboardDao.findById(id)
   
    suspend fun findByContent(text: String): ClipboardItem? = clipboardDao.findByContent(text)
    
    suspend fun findByHash(hash: String): ClipboardItem? = clipboardDao.findByHash(hash)

    suspend fun findByHashAndPackage(hash: String, packageName: String): ClipboardItem? =
        clipboardDao.findByHashAndPackage(hash, packageName)

    suspend fun refreshExistingClip(id: Int, timestamp: Long) =
        clipboardDao.refreshExistingClip(id, timestamp) 

    suspend fun togglePin(item: ClipboardItem) =
        clipboardDao.updatePinStatus(item.id, !item.isPinned)

    suspend fun toggleFavorite(item: ClipboardItem) =
        clipboardDao.updateFavoriteStatus(item.id, !item.isFavorite)

    suspend fun toggleSensitive(item: ClipboardItem) =
        clipboardDao.updateSensitiveStatus(item.id, !item.isSensitive)

    suspend fun updateLabel(id: Int, label: String?) =
        clipboardDao.updateLabel(id, label)

    suspend fun clearUnpinned() = clipboardDao.clearUnpinnedHistory()

    suspend fun enforceClipCap(maxClips: Int) =
        clipboardDao.deleteOldestUnpinnedExceedingCap(maxClips)

    suspend fun deleteOlderThan(cutoffMs: Long) =
        clipboardDao.deleteClipsOlderThan(cutoffMs)
    
    suspend fun deleteAll() = clipboardDao.deleteAll()
    
    suspend fun getUnpinnedItems(): List<ClipboardItem> =
        clipboardDao.getUnpinnedItems()

    suspend fun getUnpinnedExceedingCap(keepCount: Int): List<ClipboardItem> =
        clipboardDao.getUnpinnedExceedingCap(keepCount)

    suspend fun getClipsOlderThan(cutoffMs: Long): List<ClipboardItem> =
        clipboardDao.getClipsOlderThan(cutoffMs)
        
    suspend fun getAllClips(): List<ClipboardItem> = clipboardDao.getAllClipsOnce()

    suspend fun getClipsChunk(limit: Int, offset: Int): List<ClipboardItem> =
        clipboardDao.getClipsChunk(limit, offset)
        
    suspend fun insertAll(items: List<ClipboardItem>) = clipboardDao.insertAll(items)

    suspend fun countByFilePath(path: String): Int = clipboardDao.countByFilePath(path)

    suspend fun searchClips(query: String): Flow<List<ClipboardItem>> {
        return clipboardDao.searchClips("%$query%")
    }
    /**
     * Fetches expiring clips exceeding the cap, deletes their associated image files,
     * and clears them from the database atomically.
     */
    suspend fun enforceClipCapWithImages(maxClips: Int, onEachDeleted: (ClipboardItem) -> Unit, database: AppDatabase) {
        database.withTransaction {
            // 1. Get the exact items that are going to be deleted
            val itemsToDelete = clipboardDao.getUnpinnedExceedingCap(maxClips)
            
            // 2. Clear out their files via the callback passed from service
            itemsToDelete.forEach { onEachDeleted(it) }
            
            // 3. Perform the actual DB purge
            clipboardDao.deleteOldestUnpinnedExceedingCap(maxClips)
        }
    }

    /**
     * Fetches stale clips older than the cutoff, deletes their associated image files,
     * and clears them from the database atomically.
     */
    suspend fun deleteOlderThanWithImages(cutoffMs: Long, onEachDeleted: (ClipboardItem) -> Unit, database: AppDatabase) {
        database.withTransaction {
            // 1. Get the exact items matching the timestamp criteria
            val itemsToDelete = clipboardDao.getClipsOlderThan(cutoffMs)
            
            // 2. Clear out their files via the callback
            itemsToDelete.forEach { onEachDeleted(it) }
            
            // 3. Remove them from DB
            clipboardDao.deleteClipsOlderThan(cutoffMs)
        }
    }
}