package nocom.rian.clipboardmanager.db

import androidx.room.ColumnInfo

data class ClipboardSummary(
    val id: Int,
    @ColumnInfo(name = "date") val date: String,
    @ColumnInfo(name = "time") val time: String,
    @ColumnInfo(name = "timestamp") val timestamp: Long,
    @ColumnInfo(name = "clip_preview") val clipPreview: String?,
    @ColumnInfo(name = "clip_length") val clipLength: Int,
    @ColumnInfo(name = "is_truncated") val isTruncated: Boolean,
    @ColumnInfo(name = "label") val label: String?,
    @ColumnInfo(name = "appName") val appName: String?,
    @ColumnInfo(name = "packageName") val packageName: String?,
    @ColumnInfo(name = "window_label") val windowLabel: String?,
    @ColumnInfo(name = "activity_name") val activityName: String?,
    @ColumnInfo(name = "previous_app_name") val previousAppName: String?,
    @ColumnInfo(name = "previous_package_name") val previousPackageName: String?,
    @ColumnInfo(name = "previous_window_label") val previousWindowLabel: String?,
    @ColumnInfo(name = "previous_activity_name") val previousActivityName: String?,
    @ColumnInfo(name = "mime_type") val mimeType: String?,
    @ColumnInfo(name = "image_hash") val imageHash: String?,
    @ColumnInfo(name = "file_path") val filePath: String?,
    @ColumnInfo(name = "is_pinned") val isPinned: Boolean,
    @ColumnInfo(name = "is_sensitive") val isSensitive: Boolean,
    @ColumnInfo(name = "is_favorite") val isFavorite: Boolean
) {
    val isImage: Boolean
        get() = mimeType?.startsWith("image/") == true

    companion object {
        const val PREVIEW_MAX_CHARS = 500
    }
}

data class ScrollBubbleInfo(
    @ColumnInfo(name = "timestamp") val timestamp: Long,
    @ColumnInfo(name = "clip_head") val clipHead: String?,
    @ColumnInfo(name = "appName") val appName: String?,
    @ColumnInfo(name = "mime_type") val mimeType: String?
)
