package nocom.rian.clipboardmanager.ui

import nocom.rian.clipboardmanager.db.ClipboardSummary
import nocom.rian.clipboardmanager.db.ScrollBubbleInfo
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object ScrollBubbleFormatter {

    fun format(item: ClipboardSummary, sortOrder: ClipboardViewModel.SortOrder): String =
        format(
            timestamp = item.timestamp,
            textHead = item.clipPreview,
            appName = item.appName,
            isImage = item.isImage,
            sortOrder = sortOrder
        )

    fun format(info: ScrollBubbleInfo, sortOrder: ClipboardViewModel.SortOrder): String =
        format(
            timestamp = info.timestamp,
            textHead = info.clipHead,
            appName = info.appName,
            isImage = info.mimeType?.startsWith("image/") == true,
            sortOrder = sortOrder
        )

    private fun format(
        timestamp: Long,
        textHead: String?,
        appName: String?,
        isImage: Boolean,
        sortOrder: ClipboardViewModel.SortOrder
    ): String = when (sortOrder) {
        ClipboardViewModel.SortOrder.ALPHA -> {
            if (!isImage) firstLabelChar(textHead) ?: formatDate(timestamp)
            else formatDate(timestamp)
        }
        ClipboardViewModel.SortOrder.ALPHA_APP -> {
            firstLabelChar(appName) ?: formatDate(timestamp)
        }
        ClipboardViewModel.SortOrder.NEWEST,
        ClipboardViewModel.SortOrder.OLDEST,
        ClipboardViewModel.SortOrder.LAST_USED,
        ClipboardViewModel.SortOrder.TYPE -> formatDate(timestamp)
    }

    private fun firstLabelChar(raw: String?): String? {
        val trimmed = raw?.trimStart() ?: return null
        if (trimmed.isEmpty()) return null
        val codePoint = trimmed.codePointAt(0)
        val charCount = Character.charCount(codePoint)
        return trimmed.substring(0, charCount).uppercase(Locale.getDefault())
    }

    private fun formatDate(timestamp: Long): String {
        val itemCalendar = Calendar.getInstance().apply { timeInMillis = timestamp }
        val currentCalendar = Calendar.getInstance()
        val pattern = if (itemCalendar.get(Calendar.YEAR) == currentCalendar.get(Calendar.YEAR)) {
            "dd MMM"
        } else {
            "dd MMM yyyy"
        }
        return SimpleDateFormat(pattern, Locale.getDefault()).format(Date(timestamp))
    }
}
