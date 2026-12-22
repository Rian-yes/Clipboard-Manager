package nocom.rian.clipboardmanager.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.text.TextUtils
import android.util.Log
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.paging.PagingDataAdapter
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.color.MaterialColors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nocom.rian.clipboardmanager.R
import nocom.rian.clipboardmanager.databinding.ItemClipboardBinding
import nocom.rian.clipboardmanager.db.ClipboardSummary
import java.io.File

data class ClipDisplayConfig(
    val showAppName: Boolean = true,
    val showPackageName: Boolean = true,
    val showWindowLabel: Boolean = true,
    val showActivityName: Boolean = true,
    val showLabel: Boolean = true,
    val showTechnicalDetails: Boolean = true,
    val showPrevAppName: Boolean = true,
    val showPrevPackageName: Boolean = true,
    val showPrevWindowLabel: Boolean = true,
    val showPrevActivityName: Boolean = true,
    val showQuickCopy: Boolean = true,
    val showShare: Boolean = true
)

class ClipboardAdapter(
    private val onPinClick: (ClipboardSummary) -> Unit,
    private val onExpandClick: (ClipboardSummary) -> Unit,
    private val onLongClick: (ClipboardSummary) -> Unit,
    private val onDeleteClick: (ClipboardSummary) -> Unit,
    private val onCopyClick: (ClipboardSummary) -> Unit,
    private val onFavoriteClick: (ClipboardSummary) -> Unit,
    private val onSensitiveClick: (ClipboardSummary) -> Unit,
    private val onLabelEditClick: (ClipboardSummary) -> Unit,
    private val onRevealClick: (Int) -> Unit,
    private val onEditClick: (ClipboardSummary) -> Unit,
    private val onShareClick: (ClipboardSummary) -> Unit,
    private val initialConfig: ClipDisplayConfig = ClipDisplayConfig()
) : PagingDataAdapter<ClipboardSummary, ClipboardAdapter.ClipboardViewHolder>(DiffCallback) {

    private var expandedIds: Set<Int> = emptySet()
    private var expandedFullTexts: Map<Int, String> = emptyMap()
    private val pendingAnimationIds: MutableSet<Int> = mutableSetOf()
    private var localStateOverrides: Map<Int, ClipboardSummary> = emptyMap()
    private var revealedIds: Set<Int> = emptySet()
    private var selectedIds: Set<Int> = emptySet()
    private var displayConfig: ClipDisplayConfig = initialConfig
    private var isFastDragging: Boolean = false

    private var adapterScope: CoroutineScope = newAdapterScope()

    private val bitmapCache: LruCache<String, Bitmap> = run {
        val maxMemoryBytes = (Runtime.getRuntime().maxMemory() / 8L).toInt()
        val cacheSizeBytes = maxMemoryBytes.coerceAtMost(16 * 1024 * 1024)
        object : LruCache<String, Bitmap>(cacheSizeBytes.coerceAtLeast(1024 * 1024)) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }
    }

    private fun newAdapterScope() = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // =====================================================================
    // 1. Public State Configuration APIs
    // =====================================================================

    private fun notifyChangedIds(changed: Set<Int>) {
        if (changed.isEmpty()) return
        val items = snapshot()
        for (i in 0 until items.size) {
            val id = items[i]?.id ?: continue
            if (changed.contains(id)) notifyItemChanged(i)
        }
    }

    fun setExpandedIds(ids: Set<Int>) {
        val oldIds = expandedIds
        expandedIds = ids
        val changed = (oldIds - ids) + (ids - oldIds)
        pendingAnimationIds.addAll(changed)
        notifyChangedIds(changed)
    }

    fun setExpandedFullTexts(texts: Map<Int, String>) {
        val oldTexts = expandedFullTexts
        expandedFullTexts = texts
        val changed = (oldTexts.keys + texts.keys).filter { id ->
            oldTexts[id] != texts[id] && expandedIds.contains(id)
        }.toSet()
        notifyChangedIds(changed)
    }

    fun setRevealedIds(ids: Set<Int>) {
        val oldIds = revealedIds
        revealedIds = ids
        notifyChangedIds((oldIds - ids) + (ids - oldIds))
    }

    fun setSelectedIds(ids: Set<Int>) {
        val oldIds = selectedIds
        selectedIds = ids
        notifyChangedIds((oldIds - ids) + (ids - oldIds))
    }

    fun setDisplayConfig(config: ClipDisplayConfig) {
        if (config == displayConfig) return
        displayConfig = config
        notifyDataSetChanged()
    }

    /**
     * Suppresses Paging 3 load triggers while the user is actively dragging the fast-scrollbar
     * so intermediate positions don't hijack the anchor away from where the user actually stops.
     */
    fun setFastDragging(dragging: Boolean) {
        isFastDragging = dragging
    }

    /**
     * Ensures Paging 3 receives load hints for every unloaded placeholder currently visible.
     * Returns true if at least one unloaded position in firstVisible..lastVisible was requested.
     */
    fun requestLoadForRange(firstVisible: Int, lastVisible: Int): Boolean {
        val count = itemCount
        if (count == 0) return false
        val safeFirst = firstVisible.coerceIn(0, count - 1)
        val safeLast = lastVisible.coerceIn(safeFirst, count - 1)
        var requested = false
        for (pos in safeFirst..safeLast) {
            if (peek(pos) == null) {
                requested = true
                // Accessing getItem sends a ViewportHint.Access straight to Paging 3
                getItem(pos)
            }
        }
        return requested
    }

    // =====================================================================
    // 2. RecyclerView Adapter Lifecycle Methods
    // =====================================================================

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        if (!adapterScope.coroutineContext[Job]!!.isActive) {
            adapterScope = newAdapterScope()
        }
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        adapterScope.cancel()
        super.onDetachedFromRecyclerView(recyclerView)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ClipboardViewHolder {
        val binding = ItemClipboardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ClipboardViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ClipboardViewHolder, position: Int) {
        val item = if (isFastDragging) peek(position) else getItem(position)
        if (item == null) {
            holder.bindPlaceholder()
        } else {
            holder.bind(item)
        }
    }

    override fun onBindViewHolder(holder: ClipboardViewHolder, position: Int, payloads: List<Any>) {
        val item = if (isFastDragging) peek(position) else getItem(position)
        if (item == null) {
            holder.bindPlaceholder()
        } else if (payloads.isNotEmpty() && payloads.all { it == "STATE_CHANGE" }) {
            holder.bindState(item)
        } else {
            holder.bind(item)
        }
    }

    override fun onViewRecycled(holder: ClipboardViewHolder) {
        holder.cancelAsyncJobs()
        super.onViewRecycled(holder)
    }

    // =====================================================================
    // 3. Private Animation Helpers
    // =====================================================================

    private fun animateExpansion(binding: ItemClipboardBinding, expand: Boolean) {
        val view = binding.detailContainer
        val arrow = binding.expandArrow

        (view.tag as? android.animation.ValueAnimator)?.cancel()
        arrow.animate().cancel()

        if (expand) {
            view.visibility = View.VISIBLE
            view.measure(
                View.MeasureSpec.makeMeasureSpec(binding.root.width, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            val targetHeight = view.measuredHeight

            android.animation.ValueAnimator.ofInt(view.height, targetHeight).apply {
                duration = 250
                interpolator = android.view.animation.DecelerateInterpolator()
                addUpdateListener { animator ->
                    val value = animator.animatedValue as Int
                    view.layoutParams = view.layoutParams.apply { height = value }
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        view.tag = null
                        view.layoutParams = view.layoutParams.apply { height = ViewGroup.LayoutParams.WRAP_CONTENT }
                    }
                })
                view.tag = this
                start()
            }

            arrow.animate()
                .rotation(180f)
                .setDuration(250)
                .setInterpolator(android.view.animation.DecelerateInterpolator())
                .start()
        } else {
            val initialHeight = view.height

            android.animation.ValueAnimator.ofInt(initialHeight, 0).apply {
                duration = 250
                interpolator = android.view.animation.AccelerateInterpolator()
                addUpdateListener { animator ->
                    val value = animator.animatedValue as Int
                    view.layoutParams = view.layoutParams.apply { height = value }
                }
                addListener(object : android.animation.AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: android.animation.Animator) {
                        if (view.height == 0) {
                            view.visibility = View.GONE
                        }
                        view.tag = null
                    }
                })
                view.tag = this
                start()
            }

            arrow.animate()
                .rotation(0f)
                .setDuration(250)
                .setInterpolator(android.view.animation.AccelerateInterpolator())
                .start()
        }
    }

    // =====================================================================
    // 4. Inner ViewHolder Implementation
    // =====================================================================

    inner class ClipboardViewHolder(private val binding: ItemClipboardBinding) :
        RecyclerView.ViewHolder(binding.root) {

        private var imageLoadJob: Job? = null
        private var wordCountJob: Job? = null

        fun cancelAsyncJobs() {
            imageLoadJob?.cancel()
            imageLoadJob = null
            wordCountJob?.cancel()
            wordCountJob = null
            binding.clipImage.tag = null
            binding.wordCharCount.tag = null
        }

        fun bindPlaceholder() {
            cancelAsyncJobs()
            val colorOnSurfaceVar = MaterialColors.getColor(
                binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant
            )
            val colorOutlineVariant = MaterialColors.getColor(
                binding.root, com.google.android.material.R.attr.colorOutlineVariant
            )

            binding.apply {
                (detailContainer.tag as? android.animation.ValueAnimator)?.cancel()
                detailContainer.tag = null
                detailContainer.visibility = View.GONE
                detailContainer.layoutParams.height = 0
                expandArrow.rotation = 0f

                clipImage.visibility = View.GONE
                clipImage.setImageDrawable(null)
                clipText.visibility = View.VISIBLE
                clipText.text = "Loading…"
                clipText.setTextColor(colorOnSurfaceVar)
                clipText.maxLines = 2
                clipText.ellipsize = TextUtils.TruncateAt.END

                metaText.text = " "
                wordCharCount.visibility = View.GONE
                eyeIcon.visibility = View.GONE
                shareIcon.visibility = View.GONE
                quickCopy.visibility = View.INVISIBLE
                pinIcon.visibility = View.INVISIBLE
                favoriteIcon.visibility = View.INVISIBLE
                expandArrow.visibility = View.INVISIBLE

                root.isChecked = false
                root.setCardBackgroundColor(Color.TRANSPARENT)
                root.strokeWidth = 1
                root.strokeColor = colorOutlineVariant

                root.setOnClickListener(null)
                root.setOnLongClickListener(null)
                shareIcon.setOnClickListener(null)
                quickCopy.setOnClickListener(null)
                pinIcon.setOnClickListener(null)
                favoriteIcon.setOnClickListener(null)
                chipSensitive.setOnClickListener(null)
                eyeIcon.setOnClickListener(null)
                btnDelete.setOnClickListener(null)
                btnEdit.setOnClickListener(null)
                btnEditLabel.setOnClickListener(null)
            }
        }

        fun bind(item: ClipboardSummary) {
            cancelAsyncJobs()

            val effectiveItem = run {
                val ov = localStateOverrides[item.id]
                if (ov != null &&
                    ov.isPinned == item.isPinned &&
                    ov.isFavorite == item.isFavorite &&
                    ov.isSensitive == item.isSensitive
                ) {
                    localStateOverrides = localStateOverrides - item.id
                    item
                } else {
                    ov ?: item
                }
            }

            val isImage = item.isImage
            val isExpanded = expandedIds.contains(item.id)
            val isSelected = selectedIds.contains(item.id)
            val isSensitiveHidden = effectiveItem.isSensitive && !revealedIds.contains(item.id)
            val canExpand = isExpanded && !isSensitiveHidden
            val shouldAnimate = pendingAnimationIds.remove(item.id)

            val fullText = if (item.isTruncated) expandedFullTexts[item.id] else item.clipPreview
            val isLoadingFullText = canExpand && item.isTruncated && fullText == null

            val ctx = binding.root.context
            val colorOnSurface = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurface)
            val colorOnSurfaceVar = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)
            val colorOutlineVariant = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOutlineVariant)
            val colorPinActive = ContextCompat.getColor(ctx, R.color.color_pin_active)
            val colorSelectionBg = ContextCompat.getColor(ctx, R.color.color_selection_background)
            val colorSelectionStroke = ContextCompat.getColor(ctx, R.color.color_selection_stroke)
            val colorSensitiveMask = ContextCompat.getColor(ctx, R.color.color_sensitive_masked)

            binding.apply {
                pinIcon.visibility = View.VISIBLE
                favoriteIcon.visibility = View.VISIBLE
                expandArrow.visibility = View.VISIBLE

                if (isSensitiveHidden) {
                    clipImage.visibility = View.GONE
                    clipImage.setImageDrawable(null)
                    clipText.visibility = View.VISIBLE
                    clipText.text = "🔒  Sensitive"
                    clipText.setTextColor(colorSensitiveMask)
                    clipText.maxLines = 1
                    clipText.ellipsize = null
                } else if (isImage) {
                    clipText.visibility = View.GONE
                    clipImage.visibility = View.VISIBLE
                    loadImageAsync(clipImage, item.filePath ?: "")
                    if (isExpanded) {
                        clipImage.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        clipImage.scaleType = ImageView.ScaleType.FIT_CENTER
                    } else {
                        clipImage.layoutParams.height = 180.toPx(root.context)
                        clipImage.scaleType = ImageView.ScaleType.CENTER_CROP
                    }
                } else {
                    clipImage.visibility = View.GONE
                    clipImage.setImageDrawable(null)
                    clipText.visibility = View.VISIBLE
                    clipText.text = when {
                        canExpand && fullText != null -> fullText
                        canExpand && isLoadingFullText -> "${item.clipPreview.orEmpty()}…\nLoading full clip…"
                        item.isTruncated -> "${item.clipPreview.orEmpty()}…"
                        else -> item.clipPreview
                    }
                    clipText.setTextColor(colorOnSurface)
                    clipText.maxLines = if (canExpand) Int.MAX_VALUE else 2
                    clipText.ellipsize = if (canExpand) null else TextUtils.TruncateAt.END
                }

                val typeLabel = if (isImage) "Image" else item.appName ?: "Unknown"
                val truncatedSuffix = if (!isImage && item.isTruncated && !isSensitiveHidden) {
                    " · ${item.clipLength} chars"
                } else {
                    ""
                }
                metaText.text = "$typeLabel • ${getRelativeTime(item.timestamp, item.date)}$truncatedSuffix"
                metaText.setTextColor(colorOnSurfaceVar)

                if (displayConfig.showAppName) {
                    appNameText.visibility = View.VISIBLE
                    appNameText.text = "App: ${item.appName ?: "Unknown"}"
                    appNameText.setTextColor(colorOnSurface)
                } else {
                    appNameText.visibility = View.GONE
                }

                if (displayConfig.showPackageName) {
                    fullPackageText.visibility = View.VISIBLE
                    fullPackageText.text = "Package: ${item.packageName ?: "Unknown"}"
                    fullPackageText.setTextColor(colorOnSurfaceVar)
                } else {
                    fullPackageText.visibility = View.GONE
                }

                quickCopy.visibility = if (displayConfig.showQuickCopy) View.VISIBLE else View.GONE
                shareIcon.visibility = if (displayConfig.showShare && !isSensitiveHidden) View.VISIBLE else View.GONE

                val extraText = buildString {
                    if (displayConfig.showTechnicalDetails) {
                        append("ID: ${item.id}\n")
                        append("Type: ${item.mimeType ?: "text/plain"}\n")
                        append("Time: ${item.time}\n")
                        append("Date: ${item.date}\n")
                    }
                    if (displayConfig.showWindowLabel && item.windowLabel != null) {
                        append("Window: ${item.windowLabel}\n")
                    }
                    if (displayConfig.showActivityName && item.activityName != null) {
                        append("Activity: ${item.activityName}\n")
                    }
                    if (displayConfig.showLabel && item.label != null) {
                        append("Label: ${item.label}\n")
                    }
                    if (displayConfig.showPrevAppName && item.previousAppName != null) {
                        append("Prev App: ${item.previousAppName}\n")
                    }
                    if (displayConfig.showPrevPackageName && item.previousPackageName != null) {
                        append("Prev Package: ${item.previousPackageName}\n")
                    }
                    if (displayConfig.showPrevWindowLabel && item.previousWindowLabel != null) {
                        append("Prev Window: ${item.previousWindowLabel}\n")
                    }
                    if (displayConfig.showPrevActivityName && item.previousActivityName != null) {
                        append("Prev Activity: ${item.previousActivityName}\n")
                    }
                    if (displayConfig.showTechnicalDetails) {
                        if (isImage) append("Path: ${item.filePath}")
                        else append("Timestamp: ${item.timestamp}")
                    }
                }.trimEnd()

                if (extraText.isBlank()) {
                    extraDetailsText.visibility = View.GONE
                } else {
                    extraDetailsText.visibility = View.VISIBLE
                    extraDetailsText.text = extraText
                    extraDetailsText.setTextColor(colorOnSurfaceVar)
                }

                // Word / character count — compute only when expanded so scrolling stays free of regex work
                if (canExpand && !isImage && !isSensitiveHidden) {
                    val targetText = fullText
                    val charCount = targetText?.length ?: item.clipLength
                    if (targetText == null) {
                        wordCharCount.text = "$charCount chars · counting words…"
                        wordCharCount.visibility = View.VISIBLE
                    } else if (targetText.length <= 20_000) {
                        val wordCount = countWords(targetText)
                        wordCharCount.text = "$charCount chars · $wordCount words"
                        wordCharCount.visibility = View.VISIBLE
                    } else {
                        val tag = "${item.id}:${targetText.length}"
                        wordCharCount.tag = tag
                        wordCharCount.text = "$charCount chars · counting words…"
                        wordCharCount.visibility = View.VISIBLE
                        wordCountJob = adapterScope.launch(Dispatchers.Default) {
                            val wordCount = countWords(targetText)
                            withContext(Dispatchers.Main.immediate) {
                                if (wordCharCount.tag == tag) {
                                    wordCharCount.text = "$charCount chars · $wordCount words"
                                }
                            }
                        }
                    }
                } else {
                    wordCharCount.visibility = View.GONE
                }

                // Cancel any lingering animator tags left on recycled views before managing states
                (detailContainer.tag as? android.animation.ValueAnimator)?.cancel()
                detailContainer.tag = null

                if (shouldAnimate) {
                    animateExpansion(binding, canExpand)
                } else if (canExpand) {
                    detailContainer.visibility = View.VISIBLE
                    detailContainer.layoutParams.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    expandArrow.rotation = 180f
                } else {
                    detailContainer.visibility = View.GONE
                    detailContainer.layoutParams.height = 0
                    expandArrow.rotation = 0f
                }

                root.isChecked = isSelected
                root.setCardBackgroundColor(if (isSelected) colorSelectionBg else Color.TRANSPARENT)
                root.strokeWidth = if (isSelected) 4 else 1
                root.strokeColor = if (isSelected) colorSelectionStroke else colorOutlineVariant

                if (effectiveItem.isPinned) {
                    pinIcon.setImageResource(R.drawable.baseline_push_pin)
                    pinIcon.setColorFilter(colorPinActive)
                } else {
                    pinIcon.setImageResource(R.drawable.outline_push_pin)
                    pinIcon.setColorFilter(colorOnSurfaceVar)
                }

                favoriteIcon.setImageResource(
                    if (effectiveItem.isFavorite) android.R.drawable.btn_star_big_on
                    else android.R.drawable.btn_star_big_off
                )
                favoriteIcon.setColorFilter(
                    if (effectiveItem.isFavorite) colorPinActive else colorOnSurfaceVar
                )

                chipSensitive.isChecked = effectiveItem.isSensitive
                if (displayConfig.showLabel) {
                    labelText.visibility = View.VISIBLE
                    btnEditLabel.visibility = View.VISIBLE
                    labelText.text = item.label ?: ""
                } else {
                    labelText.visibility = View.GONE
                    btnEditLabel.visibility = View.GONE
                }

                if (effectiveItem.isSensitive) {
                    eyeIcon.visibility = View.VISIBLE
                    if (isSensitiveHidden) {
                        eyeIcon.setImageResource(R.drawable.ic_visibility)
                        eyeIcon.setColorFilter(colorOnSurfaceVar)
                    } else {
                        eyeIcon.setImageResource(R.drawable.ic_visibility_off)
                        eyeIcon.setColorFilter(colorOnSurface)
                    }
                    eyeIcon.setOnClickListener {
                        val pos = bindingAdapterPosition
                        if (pos != RecyclerView.NO_POSITION) {
                            peek(pos)?.let { onRevealClick(it.id) }
                        }
                    }
                } else {
                    eyeIcon.visibility = View.GONE
                    eyeIcon.setOnClickListener(null)
                }

                root.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                    val freshItem = peek(pos) ?: return@setOnClickListener
                    if (selectedIds.isNotEmpty()) {
                        onLongClick(freshItem)
                    } else if (!isSensitiveHidden) {
                        if (!displayConfig.showQuickCopy) {
                            onCopyClick(freshItem)
                        } else {
                            onExpandClick(freshItem)
                        }
                    }
                }

                root.setOnLongClickListener {
                    if (isSensitiveHidden) return@setOnLongClickListener true
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        peek(pos)?.let { onLongClick(it) }
                    }
                    true
                }

                quickCopy.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        peek(pos)?.let { onCopyClick(it) }
                    }
                }

                shareIcon.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        peek(pos)?.let { onShareClick(it) }
                    }
                }

                pinIcon.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                    val freshItem = peek(pos) ?: return@setOnClickListener
                    val currentVisual = localStateOverrides[freshItem.id] ?: freshItem
                    val updated = currentVisual.copy(isPinned = !currentVisual.isPinned)
                    localStateOverrides = localStateOverrides + (freshItem.id to updated)
                    bindState(freshItem)
                    onPinClick(freshItem)
                }

                favoriteIcon.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                    val freshItem = peek(pos) ?: return@setOnClickListener
                    val currentVisual = localStateOverrides[freshItem.id] ?: freshItem
                    val updated = currentVisual.copy(isFavorite = !currentVisual.isFavorite)
                    localStateOverrides = localStateOverrides + (freshItem.id to updated)
                    bindState(freshItem)
                    onFavoriteClick(freshItem)
                }

                chipSensitive.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos == RecyclerView.NO_POSITION) return@setOnClickListener
                    val freshItem = peek(pos) ?: return@setOnClickListener
                    val current = localStateOverrides[freshItem.id] ?: freshItem
                    val nextSensitive = !current.isSensitive
                    localStateOverrides = localStateOverrides + (freshItem.id to current.copy(isSensitive = nextSensitive))
                    notifyItemChanged(pos)
                    onSensitiveClick(freshItem)
                }

                btnDelete.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        peek(pos)?.let { onDeleteClick(it) }
                    }
                }
                btnEdit.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        peek(pos)?.let { onEditClick(it) }
                    }
                }
                btnEditLabel.setOnClickListener {
                    val pos = bindingAdapterPosition
                    if (pos != RecyclerView.NO_POSITION) {
                        peek(pos)?.let { onLabelEditClick(it) }
                    }
                }
            }
        }

        fun bindState(item: ClipboardSummary) {
            val effectiveItem = run {
                val ov = localStateOverrides[item.id]
                if (ov != null &&
                    ov.isPinned == item.isPinned &&
                    ov.isFavorite == item.isFavorite &&
                    ov.isSensitive == item.isSensitive
                ) {
                    localStateOverrides = localStateOverrides - item.id
                    item
                } else {
                    ov ?: item
                }
            }

            val ctx = binding.root.context
            val colorOnSurface = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurface)
            val colorOnSurfaceVar = MaterialColors.getColor(binding.root, com.google.android.material.R.attr.colorOnSurfaceVariant)
            val colorPinActive = ContextCompat.getColor(ctx, R.color.color_pin_active)
            val isRevealed = revealedIds.contains(item.id)

            if (effectiveItem.isPinned) {
                binding.pinIcon.setImageResource(R.drawable.baseline_push_pin)
                binding.pinIcon.setColorFilter(colorPinActive)
            } else {
                binding.pinIcon.setImageResource(R.drawable.outline_push_pin)
                binding.pinIcon.setColorFilter(colorOnSurfaceVar)
            }

            binding.favoriteIcon.setImageResource(
                if (effectiveItem.isFavorite) android.R.drawable.btn_star_big_on
                else android.R.drawable.btn_star_big_off
            )
            binding.favoriteIcon.setColorFilter(
                if (effectiveItem.isFavorite) colorPinActive else colorOnSurfaceVar
            )

            binding.chipSensitive.isChecked = effectiveItem.isSensitive

            if (effectiveItem.isSensitive) {
                binding.eyeIcon.visibility = View.VISIBLE
                if (isRevealed) {
                    binding.eyeIcon.setImageResource(R.drawable.ic_visibility_off)
                    binding.eyeIcon.setColorFilter(colorOnSurface)
                } else {
                    binding.eyeIcon.setImageResource(R.drawable.ic_visibility)
                    binding.eyeIcon.setColorFilter(colorOnSurfaceVar)
                }
            } else {
                binding.eyeIcon.visibility = View.GONE
            }
        }

        private fun loadImageAsync(imageView: ImageView, filePath: String) {
            imageLoadJob?.cancel()
            imageView.tag = filePath

            if (filePath.isBlank()) {
                imageView.setImageDrawable(null)
                return
            }

            val cached = bitmapCache.get(filePath)
            if (cached != null && !cached.isRecycled) {
                imageView.setImageBitmap(cached)
                return
            }

            imageView.setImageDrawable(null)
            imageLoadJob = adapterScope.launch(Dispatchers.IO) {
                val bitmap = decodeSampledBitmap(filePath)
                if (bitmap != null) {
                    bitmapCache.put(filePath, bitmap)
                }
                withContext(Dispatchers.Main.immediate) {
                    if (imageView.tag == filePath) {
                        imageView.setImageBitmap(bitmap)
                    }
                }
            }
        }

        private fun decodeSampledBitmap(filePath: String): Bitmap? {
            return try {
                val file = File(filePath)
                if (!file.exists()) return null

                val options = BitmapFactory.Options().apply {
                    inJustDecodeBounds = true
                }
                BitmapFactory.decodeFile(filePath, options)
                options.inSampleSize = calculateInSampleSize(options, reqWidth = 800, reqHeight = 600)
                options.inJustDecodeBounds = false
                BitmapFactory.decodeFile(filePath, options)
            } catch (e: Exception) {
                Log.e("ClipboardAdapter", "Failed to load image: $filePath", e)
                null
            }
        }

        private fun calculateInSampleSize(
            options: BitmapFactory.Options,
            reqWidth: Int,
            reqHeight: Int
        ): Int {
            val height = options.outHeight
            val width = options.outWidth
            var inSampleSize = 1
            if (height > reqHeight || width > reqWidth) {
                val halfHeight = height / 2
                val halfWidth = width / 2
                while (halfHeight / inSampleSize >= reqHeight &&
                    halfWidth / inSampleSize >= reqWidth
                ) {
                    inSampleSize *= 2
                }
            }
            return inSampleSize
        }

        private fun countWords(text: String): Int {
            var count = 0
            var inWord = false
            for (i in text.indices) {
                if (text[i].isWhitespace()) {
                    inWord = false
                } else if (!inWord) {
                    inWord = true
                    count++
                }
            }
            return count
        }

        private fun Int.toPx(context: Context): Int =
            (this * context.resources.displayMetrics.density).toInt()
    }

    // =====================================================================
    // 5. Companion Evaluation Objects (DiffUtil Callback)
    // =====================================================================

    companion object DiffCallback : DiffUtil.ItemCallback<ClipboardSummary>() {
        override fun areItemsTheSame(oldItem: ClipboardSummary, newItem: ClipboardSummary): Boolean =
            oldItem.id == newItem.id

        override fun areContentsTheSame(oldItem: ClipboardSummary, newItem: ClipboardSummary): Boolean =
            oldItem == newItem

        override fun getChangePayload(oldItem: ClipboardSummary, newItem: ClipboardSummary): Any? {
            val contentUnchanged =
                oldItem.clipPreview == newItem.clipPreview &&
                oldItem.clipLength == newItem.clipLength &&
                oldItem.isTruncated == newItem.isTruncated &&
                oldItem.filePath == newItem.filePath &&
                oldItem.timestamp == newItem.timestamp &&
                oldItem.appName == newItem.appName &&
                oldItem.label == newItem.label
            return if (contentUnchanged) "STATE_CHANGE" else null
        }
    }

    // =====================================================================
    // 6. Private Time Formatting Helpers
    // =====================================================================

    private fun getRelativeTime(timestamp: Long, fallbackDate: String): String {
        val diff = System.currentTimeMillis() - timestamp
        return when {
            diff < 60_000L -> "Just now"
            diff < 3_600_000L -> "${diff / 60_000L}m ago"
            diff < 86_400_000L -> "${diff / 3_600_000L}h ago"
            diff < 7 * 86_400_000L -> "${diff / 86_400_000L}d ago"
            diff < 30 * 86_400_000L -> "${diff / (7 * 86_400_000L)}w ago"
            else -> fallbackDate
        }
    }
}
