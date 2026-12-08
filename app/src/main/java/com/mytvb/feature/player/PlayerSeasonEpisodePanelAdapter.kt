package com.mytvb.feature.player

import android.content.Context
import android.graphics.Outline
import android.graphics.Typeface
import android.util.TypedValue
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.LinearLayout
import androidx.core.content.ContextCompat
import androidx.media3.common.util.UnstableApi
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.common.format.NumberUtils
import com.mytvb.core.common.time.TimeUtils
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.core.ui.video.resolveThemedTextColor
import com.mytvb.databinding.CellSeasonArchiveGroupBinding
import com.mytvb.databinding.CellSeasonArchivePageBinding
import com.mytvb.feature.player.SeasonArchiveGrouping.ArchiveGroup

/**
 * 合集面板列表（issue#190 3-4）：一个稿件一张主卡片，多P稿件的分P以 2 列宫格
 * 挂在卡片下方。当前播放稿件默认展开并整块高亮，其余多P收起，卡片上提示
 * 「选集 · 共 N P · OK 展开」。
 *
 * 播放器内部仍是扁平下标：[onClick] 收到的是 PlayableEpisode 的全局下标。
 */
@UnstableApi
class PlayerSeasonEpisodePanelAdapter(
    private val onClick: (globalIndex: Int) -> Unit,
    private val onGroupEdge: (fromPosition: Int, down: Boolean) -> Unit
) : RecyclerView.Adapter<PlayerSeasonEpisodePanelAdapter.ArchiveGroupViewHolder>() {

    private var groups: List<ArchiveGroup> = emptyList()
    private var selectedGlobalIndex: Int = -1
    private val expandedKeys = linkedSetOf<String>()
    private var recyclerView: RecyclerView? = null

    override fun onAttachedToRecyclerView(recyclerView: RecyclerView) {
        super.onAttachedToRecyclerView(recyclerView)
        this.recyclerView = recyclerView
    }

    override fun onDetachedFromRecyclerView(recyclerView: RecyclerView) {
        super.onDetachedFromRecyclerView(recyclerView)
        this.recyclerView = null
    }

    fun submitGroups(
        newGroups: List<ArchiveGroup>,
        selectedGlobalIndex: Int,
        expandedKeys: Collection<String>
    ) {
        groups = newGroups
        this.selectedGlobalIndex = selectedGlobalIndex
        this.expandedKeys.clear()
        this.expandedKeys.addAll(expandedKeys)
        notifyDataSetChanged()
    }

    fun setSelectedGlobalIndex(index: Int) {
        if (selectedGlobalIndex == index) return
        selectedGlobalIndex = index
        notifyDataSetChanged()
    }

    fun groupIndexOf(globalIndex: Int): Int =
        SeasonArchiveGrouping.groupIndexOf(groups, globalIndex)

    fun groupKeyOf(globalIndex: Int): String? =
        groups.getOrNull(groupIndexOf(globalIndex))?.key

    fun isExpanded(group: ArchiveGroup): Boolean = group.key in expandedKeys

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ArchiveGroupViewHolder {
        val binding = CellSeasonArchiveGroupBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return ArchiveGroupViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ArchiveGroupViewHolder, position: Int) {
        holder.bind(groups[position])
    }

    override fun getItemCount(): Int = groups.size

    inner class ArchiveGroupViewHolder(
        private val binding: CellSeasonArchiveGroupBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private val context = binding.root.context
        // 主题强调色：六主题各自跟随，不写死 B 站粉
        private val accent = resolveThemeColor(context, R.attr.focusEdgeColor, 0xFFFB7299.toInt())
        private val normalTextColor = resolveThemedTextColor(
            context,
            android.R.attr.textColorPrimary,
            0xFFEEEEEE.toInt()
        )
        private val chipGap = context.resources.getDimensionPixelSize(R.dimen.px8)
        private val chipHeight = context.resources.getDimensionPixelSize(R.dimen.px64)
        private val chipViews = ArrayList<View>()
        private var boundGroup: ArchiveGroup? = null

        init {
            // 封面圆角与首页视频卡片一致（px15）；裁剪挂封面父容器，底部信息条一起收角
            (binding.imageCover.parent as? ViewGroup)?.let { coverBox ->
                coverBox.clipToOutline = true
                coverBox.outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(
                            0,
                            0,
                            view.width,
                            view.height,
                            view.resources.getDimension(R.dimen.px15)
                        )
                    }
                }
            }
            binding.cardRow.setOnFocusChangeListener { _, hasFocus ->
                val group = boundGroup ?: return@setOnFocusChangeListener
                val playing = group.pages.any { it.globalIndex == selectedGlobalIndex }
                binding.textTitle.isSelected = hasFocus || playing
            }
            binding.cardRow.setOnClickListener {
                val position = bindingAdapterPosition
                val group = groups.getOrNull(position) ?: return@setOnClickListener
                if (SeasonArchiveGrouping.isMultiPage(group)) {
                    if (isExpanded(group)) {
                        collapseGroupAt(position)
                    } else {
                        expandAt(position)
                    }
                } else {
                    onClick(group.pages.first().globalIndex)
                }
            }
            binding.cardRow.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                val position = bindingAdapterPosition
                val group = groups.getOrNull(position) ?: return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        if (SeasonArchiveGrouping.isMultiPage(group) && isExpanded(group)) {
                            focusPageOf(group)
                        } else {
                            onGroupEdge(position, true)
                        }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        onGroupEdge(position, false)
                        true
                    }
                    else -> false
                }
            }
        }

        fun bind(group: ArchiveGroup) {
            boundGroup = group
            val playing = group.pages.any { it.globalIndex == selectedGlobalIndex }
            binding.groupRoot.isSelected = playing
            binding.textTitle.text = group.card.archiveTitle.ifBlank { group.card.title }
            binding.textTitle.setTextColor(if (playing) accent else normalTextColor)
            binding.textTitle.setTypeface(
                null,
                if (playing) Typeface.BOLD else Typeface.NORMAL
            )
            binding.textPubDate.text = TimeUtils.formatPubDate(group.card.pubDate)
            binding.textPubDate.visibility =
                if (group.card.pubDate > 0L) View.VISIBLE else View.GONE
            binding.textPlayCount.text = NumberUtils.formatCount(group.card.playCount)
            binding.groupPlay.visibility =
                if (group.card.playCount > 0L) View.VISIBLE else View.GONE
            binding.textDanmaku.text = NumberUtils.formatCount(group.card.danmakuCount)
            binding.groupDanmaku.visibility =
                if (group.card.danmakuCount > 0L) View.VISIBLE else View.GONE
            binding.textDuration.text = NumberUtils.formatDuration(group.card.duration)
            binding.textDuration.visibility =
                if (group.card.duration > 0L) View.VISIBLE else View.GONE
            ImageLoader.loadVideoCover(binding.imageCover, group.card.cover)

            val multi = SeasonArchiveGrouping.isMultiPage(group)
            val expanded = multi && isExpanded(group)
            binding.textMorePages.visibility = if (multi && !expanded) View.VISIBLE else View.GONE
            binding.textMorePages.text = context.getString(
                R.string.player_archive_pages_hint,
                group.pages.size
            )
            if (expanded) {
                rebuildPageChips(group)
            } else {
                chipViews.clear()
                binding.pagesContainer.removeAllViews()
            }
            binding.pagesContainer.visibility = if (expanded) View.VISIBLE else View.GONE
            binding.textTitle.isSelected = playing || binding.cardRow.hasFocus()
        }

        fun focusCard() {
            binding.cardRow.requestFocus()
        }

        /** 组内默认焦点：展开的多P稿件落当前P/第一格，其余落卡片。 */
        fun focusDefault() {
            val group = boundGroup ?: return
            if (SeasonArchiveGrouping.isMultiPage(group) && isExpanded(group)) {
                focusPageOf(group)
            } else {
                focusCard()
            }
        }

        fun focusPageOf(group: ArchiveGroup) {
            val targetGlobal = if (group.pages.any { it.globalIndex == selectedGlobalIndex }) {
                selectedGlobalIndex
            } else {
                group.pages.first().globalIndex
            }
            val localIndex = group.pages.indexOfFirst { it.globalIndex == targetGlobal }
            chipViews.getOrNull(localIndex)?.requestFocus()
        }

        /**
         * 2 列宫格。最后一行不足 2 个时右侧补同权重空位，保证每格等宽。
         */
        private fun rebuildPageChips(group: ArchiveGroup) {
            chipViews.clear()
            binding.pagesContainer.removeAllViews()
            val pages = group.pages
            var rowStart = 0
            while (rowStart < pages.size) {
                val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
                for (column in 0..1) {
                    val index = rowStart + column
                    if (index >= pages.size) {
                        row.addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
                        continue
                    }
                    val page = pages[index]
                    val chipBinding = CellSeasonArchivePageBinding.inflate(
                        LayoutInflater.from(context),
                        row,
                        false
                    )
                    val chip = chipBinding.root
                    val playing = page.globalIndex == selectedGlobalIndex
                    chipBinding.textPage.text = page.episode.pageTitle
                        .ifBlank { page.episode.title }
                    chipBinding.textPage.setTextColor(if (playing) accent else normalTextColor)
                    chipBinding.textPage.setTypeface(
                        null,
                        if (playing) Typeface.BOLD else Typeface.NORMAL
                    )
                    chip.isSelected = playing
                    chipBinding.ivPagePlaying.visibility =
                        if (playing) View.VISIBLE else View.GONE
                    if (playing) {
                        chipBinding.ivPagePlaying.setBarColor(accent)
                        chipBinding.ivPagePlaying.setPlaying(true)
                    }
                    chip.setOnClickListener { onClick(page.globalIndex) }
                    chip.setOnKeyListener { _, keyCode, event ->
                        handleChipKey(group, rowStart, column, index, keyCode, event)
                    }
                    val params = LinearLayout.LayoutParams(0, chipHeight, 1f).apply {
                        if (column == 1) marginStart = chipGap
                    }
                    row.addView(chip, params)
                    chipViews.add(chip)
                }
                val rowParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (rowStart > 0) topMargin = chipGap
                }
                binding.pagesContainer.addView(row, rowParams)
                rowStart += 2
            }
        }

        private fun handleChipKey(
            group: ArchiveGroup,
            rowStart: Int,
            column: Int,
            index: Int,
            keyCode: Int,
            event: KeyEvent
        ): Boolean {
            if (event.action != KeyEvent.ACTION_DOWN) return false
            val count = group.pages.size
            return when (keyCode) {
                KeyEvent.KEYCODE_DPAD_LEFT -> {
                    if (column == 0) true else {
                        chipViews.getOrNull(index - 1)?.requestFocus()
                        true
                    }
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (index + 1 >= count) true else {
                        chipViews.getOrNull(index + 1)?.requestFocus()
                        true
                    }
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (rowStart == 0) {
                        binding.cardRow.requestFocus()
                    } else {
                        chipViews.getOrNull(index - 2)?.requestFocus()
                    }
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (index + 2 < count) {
                        chipViews.getOrNull(index + 2)?.requestFocus()
                    } else {
                        val position = bindingAdapterPosition
                        if (position != RecyclerView.NO_POSITION) {
                            onGroupEdge(position, true)
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun expandAt(position: Int) {
        val group = groups.getOrNull(position) ?: return
        expandedKeys.add(group.key)
        notifyItemChanged(position)
        focusGroupAfterRebind(position, group, preferPage = true, retries = 4)
    }

    fun collapseGroupAt(position: Int) {
        val group = groups.getOrNull(position) ?: return
        expandedKeys.remove(group.key)
        notifyItemChanged(position)
        focusGroupAfterRebind(position, group, preferPage = false, retries = 4)
    }

    private fun focusGroupAfterRebind(
        position: Int,
        group: ArchiveGroup,
        preferPage: Boolean,
        retries: Int
    ) {
        recyclerView?.post {
            val holder = recyclerView?.findViewHolderForAdapterPosition(position)
                as? ArchiveGroupViewHolder
            when {
                holder == null && retries > 0 ->
                    focusGroupAfterRebind(position, group, preferPage, retries - 1)
                holder != null ->
                    if (preferPage) holder.focusPageOf(group) else holder.focusCard()
            }
        }
    }
private fun resolveThemeColor(context: Context, attr: Int, fallback: Int): Int {
    val value = TypedValue()
    if (!context.theme.resolveAttribute(attr, value, true)) return fallback
    return if (value.resourceId != 0) ContextCompat.getColor(context, value.resourceId) else value.data
}

}
