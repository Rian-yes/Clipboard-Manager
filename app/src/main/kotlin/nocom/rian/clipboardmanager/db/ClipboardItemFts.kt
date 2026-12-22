package nocom.rian.clipboardmanager.db

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Fts4
import androidx.room.FtsOptions

@Fts4(
    contentEntity = ClipboardItem::class,
    tokenizer = FtsOptions.TOKENIZER_UNICODE61
)
@Entity(tableName = "clipboardmanager_fts")
data class ClipboardItemFts(
    @ColumnInfo(name = "clip") val clip: String?,
    @ColumnInfo(name = "label") val label: String?,
    @ColumnInfo(name = "appName") val appName: String?,
    @ColumnInfo(name = "packageName") val packageName: String?,
    @ColumnInfo(name = "window_label") val windowLabel: String?,
    @ColumnInfo(name = "activity_name") val activityName: String?,
    @ColumnInfo(name = "previous_app_name") val previousAppName: String?,
    @ColumnInfo(name = "previous_package_name") val previousPackageName: String?,
    @ColumnInfo(name = "previous_window_label") val previousWindowLabel: String?,
    @ColumnInfo(name = "previous_activity_name") val previousActivityName: String?
)
