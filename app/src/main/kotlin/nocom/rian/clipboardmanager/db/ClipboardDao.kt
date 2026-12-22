package nocom.rian.clipboardmanager.db

import androidx.paging.PagingSource
import androidx.room.*
import androidx.sqlite.db.SupportSQLiteQuery
import kotlinx.coroutines.flow.Flow

@Dao
interface ClipboardDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(item: ClipboardItem)

    @Update
    suspend fun update(item: ClipboardItem)

    @Delete
    suspend fun delete(item: ClipboardItem)

    @Query("DELETE FROM clipboardmanager WHERE id = :id")
    suspend fun deleteById(id: Int)

    @Query("DELETE FROM clipboardmanager WHERE id IN (:ids)")
    suspend fun deleteByIds(ids: List<Int>)

    @Query("SELECT COUNT(*) FROM clipboardmanager")
    suspend fun getTotalClipCount(): Int
    
    @Query("SELECT * FROM clipboardmanager WHERE id = :id LIMIT 1")
    suspend fun findById(id: Int): ClipboardItem?

    @RawQuery(observedEntities = [ClipboardItem::class, ClipboardItemFts::class])
    fun getPagedSummaries(query: SupportSQLiteQuery): PagingSource<Int, ClipboardSummary>

    @RawQuery(observedEntities = [ClipboardItem::class, ClipboardItemFts::class])
    fun observeCount(query: SupportSQLiteQuery): Flow<Int>

    @RawQuery
    suspend fun getIds(query: SupportSQLiteQuery): List<Int>

    @RawQuery
    suspend fun getScrollBubbleInfo(query: SupportSQLiteQuery): ScrollBubbleInfo?

    @Query("SELECT file_path FROM clipboardmanager WHERE file_path IS NOT NULL")
    suspend fun getAllFilePaths(): List<String>

    @Query("SELECT file_path FROM clipboardmanager WHERE id IN (:ids) AND mime_type LIKE 'image/%' AND file_path IS NOT NULL")
    suspend fun getImagePathsForIds(ids: List<Int>): List<String>

    @Query("SELECT COUNT(*) FROM clipboardmanager WHERE id IN (:ids) AND is_pinned = 0")
    suspend fun countUnpinnedInIds(ids: List<Int>): Int

    @Query("UPDATE clipboardmanager SET is_pinned = :pinned WHERE id IN (:ids)")
    suspend fun updatePinStatusForIds(ids: List<Int>, pinned: Boolean)
    
    @Query("SELECT * FROM clipboardmanager ORDER BY is_pinned DESC, timestamp DESC")
    fun getAllClips(): Flow<List<ClipboardItem>>

    @Query("SELECT * FROM clipboardmanager WHERE clip LIKE :query ORDER BY is_pinned DESC, timestamp DESC")
    fun searchClips(query: String): Flow<List<ClipboardItem>>
    
    @Query("SELECT * FROM clipboardmanager WHERE is_favorite = 1 ORDER BY is_pinned DESC, timestamp DESC")
    fun getFavoriteClips(): Flow<List<ClipboardItem>>

    @Query("DELETE FROM clipboardmanager WHERE is_pinned = 0 AND is_favorite = 0")
    suspend fun clearUnpinnedHistory()

    @Query("SELECT * FROM clipboardmanager WHERE clip = :text LIMIT 1")
    suspend fun findByContent(text: String): ClipboardItem?

    @Query("SELECT * FROM clipboardmanager WHERE image_hash = :hash LIMIT 1")
    suspend fun findByHash(hash: String): ClipboardItem?

    @Query("SELECT * FROM clipboardmanager WHERE image_hash = :hash AND packageName = :packageName LIMIT 1")
    suspend fun findByHashAndPackage(hash: String, packageName: String): ClipboardItem?

    @Query("UPDATE clipboardmanager SET timestamp = :timestamp WHERE id = :id")
    suspend fun refreshExistingClip(id: Int, timestamp: Long)
    
    @Query("UPDATE clipboardmanager SET is_pinned = :pinned WHERE id = :id")
    suspend fun updatePinStatus(id: Int, pinned: Boolean)

    @Query("UPDATE clipboardmanager SET is_favorite = :isFavorite WHERE id = :id")
    suspend fun updateFavoriteStatus(id: Int, isFavorite: Boolean)

    @Query("UPDATE clipboardmanager SET is_sensitive = :isSensitive WHERE id = :id")
    suspend fun updateSensitiveStatus(id: Int, isSensitive: Boolean)

    @Query("UPDATE clipboardmanager SET label = :label WHERE id = :id")
    suspend fun updateLabel(id: Int, label: String?)

    @Query("""
        DELETE FROM clipboardmanager
        WHERE is_pinned = 0
        AND is_favorite = 0
        AND id NOT IN (
            SELECT id FROM clipboardmanager
            ORDER BY timestamp DESC
            LIMIT :keepCount
        )
    """)
    suspend fun deleteOldestUnpinnedExceedingCap(keepCount: Int)

    @Query("DELETE FROM clipboardmanager WHERE is_pinned = 0 AND is_favorite = 0 AND timestamp < :cutoffMs")
    suspend fun deleteClipsOlderThan(cutoffMs: Long)
    
    @Query("DELETE FROM clipboardmanager") 
    suspend fun deleteAll()

    @Query("SELECT * FROM clipboardmanager WHERE is_pinned = 0")
    suspend fun getUnpinnedItems(): List<ClipboardItem>

    @Query("""
        SELECT * FROM clipboardmanager
        WHERE is_pinned = 0
        AND is_favorite = 0
        AND id NOT IN (
            SELECT id FROM clipboardmanager
            ORDER BY timestamp DESC
            LIMIT :keepCount
        )
    """)
    suspend fun getUnpinnedExceedingCap(keepCount: Int): List<ClipboardItem>

    @Query("SELECT * FROM clipboardmanager WHERE is_pinned = 0 AND is_favorite = 0 AND timestamp < :cutoffMs")
    suspend fun getClipsOlderThan(cutoffMs: Long): List<ClipboardItem>
    
    @Query("SELECT * FROM clipboardmanager ORDER BY is_pinned DESC, timestamp DESC")
    suspend fun getAllClipsOnce(): List<ClipboardItem>

    @Query("SELECT * FROM clipboardmanager ORDER BY id ASC LIMIT :limit OFFSET :offset")
    suspend fun getClipsChunk(limit: Int, offset: Int): List<ClipboardItem>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(items: List<ClipboardItem>)

    @Query("SELECT COUNT(*) FROM clipboardmanager WHERE file_path = :path")
    suspend fun countByFilePath(path: String): Int

    @Query("SELECT * FROM clipboardmanager WHERE image_hash IS NOT NULL AND length(image_hash) = 32")
    suspend fun getMD5Items(): List<ClipboardItem>
}