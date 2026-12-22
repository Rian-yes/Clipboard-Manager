package nocom.rian.clipboardmanager.db

import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteQuery
import java.util.Locale

enum class ClipFilter {
    ALL, PINNED, FAVORITES, IMAGES, SENSITIVE, LABELED
}

enum class ClipSearchField {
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

enum class ClipSortOrder {
    NEWEST, OLDEST, LAST_USED, ALPHA, ALPHA_APP, TYPE
}

data class ClipQueryParams(
    val query: String = "",
    val filter: ClipFilter = ClipFilter.ALL,
    val searchField: ClipSearchField = ClipSearchField.ALL,
    val sortOrder: ClipSortOrder = ClipSortOrder.NEWEST
)

object ClipboardQueryBuilder {

    private val WORD_TOKEN_REGEX = Regex("[\\p{L}\\p{N}]+")

    private val SUMMARY_SELECT_COLUMNS = """
        c.id,
        c.date,
        c.time,
        c.timestamp,
        SUBSTR(c.clip, 1, ${ClipboardSummary.PREVIEW_MAX_CHARS}) AS clip_preview,
        COALESCE(LENGTH(c.clip), 0) AS clip_length,
        CASE WHEN c.clip IS NOT NULL AND LENGTH(c.clip) > ${ClipboardSummary.PREVIEW_MAX_CHARS} THEN 1 ELSE 0 END AS is_truncated,
        c.label,
        c.appName,
        c.packageName,
        c.window_label,
        c.activity_name,
        c.previous_app_name,
        c.previous_package_name,
        c.previous_window_label,
        c.previous_activity_name,
        c.mime_type,
        c.image_hash,
        c.file_path,
        c.is_pinned,
        c.is_sensitive,
        c.is_favorite
    """.trimIndent()

    /**
     * Builds a sanitized SQLite FTS4 MATCH expression from raw user input.
     * - Extracts only Unicode letter/digit tokens so FTS4 syntax chars (-, *, :, ", (, ), ^)
     *   and punctuation like user@gmail.com or foo-bar can never throw SQLiteException.
     * - Lowercases and wraps each token in double quotes before appending '*' outside quotes
     *   (e.g. `"and"*`), neutralizing FTS4 reserved operators (AND, OR, NOT, NEAR).
     * - Returns null when the input contains no searchable word tokens (triggering LIKE fallback).
     */
    fun buildFtsMatchQuery(rawQuery: String, searchField: ClipSearchField): String? {
        val tokens = WORD_TOKEN_REGEX.findAll(rawQuery)
            .map { it.value.lowercase(Locale.ROOT) }
            .filter { it.isNotEmpty() }
            .distinct()
            .toList()

        if (tokens.isEmpty()) return null

        val columnPrefix = when (searchField) {
            ClipSearchField.ALL -> ""
            ClipSearchField.CONTENT -> "clip:"
            ClipSearchField.APP_NAME -> "appName:"
            ClipSearchField.LABEL -> "label:"
            ClipSearchField.PACKAGE -> "packageName:"
            ClipSearchField.WINDOW -> "window_label:"
            ClipSearchField.ACTIVITY -> "activity_name:"
            ClipSearchField.PREVIOUS_APP_NAME -> "previous_app_name:"
            ClipSearchField.PREVIOUS_PACKAGE -> "previous_package_name:"
            ClipSearchField.PREVIOUS_WINDOW -> "previous_window_label:"
            ClipSearchField.PREVIOUS_ACTIVITY -> "previous_activity_name:"
        }

        // Prefix '*' MUST stay outside double quotes in SQLite FTS4
        return tokens.joinToString(" ") { token ->
            val escaped = token.replace("\"", "")
            "$columnPrefix\"$escaped\"*"
        }
    }

    private fun escapeLikePattern(raw: String): String {
        val escaped = raw
            .replace("\\", "\\\\")
            .replace("%", "\\%")
            .replace("_", "\\_")
        return "%$escaped%"
    }

    private fun buildFromAndWhere(params: ClipQueryParams): Pair<String, MutableList<Any>> {
        val args = mutableListOf<Any>()
        val conditions = mutableListOf<String>()
        val trimmedQuery = params.query.trim()
        var useFtsJoin = false

        when (params.filter) {
            ClipFilter.ALL -> Unit
            ClipFilter.PINNED -> conditions.add("c.is_pinned = 1")
            ClipFilter.FAVORITES -> conditions.add("c.is_favorite = 1")
            ClipFilter.SENSITIVE -> conditions.add("c.is_sensitive = 1")
            ClipFilter.IMAGES -> conditions.add("c.mime_type LIKE 'image/%'")
            ClipFilter.LABELED -> conditions.add("c.label IS NOT NULL AND TRIM(c.label) != ''")
        }

        if (trimmedQuery.isNotEmpty()) {
            val ftsMatch = buildFtsMatchQuery(trimmedQuery, params.searchField)
            if (ftsMatch != null) {
                useFtsJoin = true
                conditions.add("clipboardmanager_fts MATCH ?")
                args.add(ftsMatch)
            } else {
                // Symbol-only query (e.g. "://", "@@", "%", "_") — safe parameterized LIKE fallback
                val pattern = escapeLikePattern(trimmedQuery)
                val columns = when (params.searchField) {
                    ClipSearchField.ALL -> listOf(
                        "c.clip",
                        "c.appName",
                        "c.label",
                        "c.packageName",
                        "c.window_label",
                        "c.activity_name",
                        "c.previous_app_name",
                        "c.previous_package_name",
                        "c.previous_window_label",
                        "c.previous_activity_name"
                    )
                    ClipSearchField.CONTENT -> listOf("c.clip")
                    ClipSearchField.APP_NAME -> listOf("c.appName")
                    ClipSearchField.LABEL -> listOf("c.label")
                    ClipSearchField.PACKAGE -> listOf("c.packageName")
                    ClipSearchField.WINDOW -> listOf("c.window_label")
                    ClipSearchField.ACTIVITY -> listOf("c.activity_name")
                    ClipSearchField.PREVIOUS_APP_NAME -> listOf("c.previous_app_name")
                    ClipSearchField.PREVIOUS_PACKAGE -> listOf("c.previous_package_name")
                    ClipSearchField.PREVIOUS_WINDOW -> listOf("c.previous_window_label")
                    ClipSearchField.PREVIOUS_ACTIVITY -> listOf("c.previous_activity_name")
                }
                val likeClause = columns.joinToString(" OR ") { "$it LIKE ? ESCAPE '\\'" }
                conditions.add("($likeClause)")
                repeat(columns.size) { args.add(pattern) }
            }
        }

        val fromClause = if (useFtsJoin) {
            "FROM clipboardmanager c JOIN clipboardmanager_fts ON c.id = clipboardmanager_fts.docid"
        } else {
            "FROM clipboardmanager c"
        }

        val whereClause = if (conditions.isEmpty()) {
            ""
        } else {
            " WHERE " + conditions.joinToString(" AND ")
        }

        return "$fromClause$whereClause" to args
    }

    private fun buildOrderBy(sortOrder: ClipSortOrder): String = when (sortOrder) {
        ClipSortOrder.NEWEST,
        ClipSortOrder.LAST_USED ->
            "ORDER BY c.is_pinned DESC, c.timestamp DESC, c.id DESC"
        ClipSortOrder.OLDEST ->
            "ORDER BY c.is_pinned DESC, c.timestamp ASC, c.id DESC"
        // Content-only alphabetical sort for text clips; image clips follow sorted by date
        ClipSortOrder.ALPHA ->
            "ORDER BY c.is_pinned DESC, CASE WHEN c.mime_type LIKE 'image/%' THEN 1 ELSE 0 END ASC, LOWER(COALESCE(c.clip, '')) ASC, c.timestamp DESC, c.id DESC"
        ClipSortOrder.ALPHA_APP ->
            "ORDER BY c.is_pinned DESC, LOWER(COALESCE(c.appName, '')) ASC, c.timestamp DESC, c.id DESC"
        ClipSortOrder.TYPE ->
            "ORDER BY c.is_pinned DESC, COALESCE(c.mime_type, 'text/plain') ASC, c.timestamp DESC, c.id DESC"
    }

    fun buildPagedSummariesQuery(params: ClipQueryParams): SupportSQLiteQuery {
        val (fromWhere, args) = buildFromAndWhere(params)
        val orderBy = buildOrderBy(params.sortOrder)
        // Important: NO trailing semicolon — Room wraps @RawQuery PagingSource in a subquery
        val sql = "SELECT $SUMMARY_SELECT_COLUMNS $fromWhere $orderBy"
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    fun buildCountQuery(params: ClipQueryParams): SupportSQLiteQuery {
        val (fromWhere, args) = buildFromAndWhere(params)
        val sql = "SELECT COUNT(*) $fromWhere"
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    fun buildIdsQuery(params: ClipQueryParams): SupportSQLiteQuery {
        val (fromWhere, args) = buildFromAndWhere(params)
        val orderBy = buildOrderBy(params.sortOrder)
        val sql = "SELECT c.id $fromWhere $orderBy"
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }

    fun buildScrollBubbleQuery(params: ClipQueryParams, position: Int): SupportSQLiteQuery {
        val (fromWhere, args) = buildFromAndWhere(params)
        val orderBy = buildOrderBy(params.sortOrder)
        args.add(position.coerceAtLeast(0))
        val sql = "SELECT c.timestamp, SUBSTR(c.clip, 1, 16) AS clip_head, c.appName, c.mime_type $fromWhere $orderBy LIMIT 1 OFFSET ?"
        return SimpleSQLiteQuery(sql, args.toTypedArray())
    }
}
