package com.mytvb.feature.radio.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Outline
import android.util.TypedValue
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.ImageView
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.ui.focus.VideoCardFocusHelper
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.databinding.CellRadioStationBinding
import com.mytvb.feature.radio.model.RadioStation

class RadioStationAdapter(
    private val onClick: (RadioStation) -> Unit,
    private val onLongClick: (RadioStation) -> Unit,
    private val onItemFocused: (Int) -> Unit,
    private val onTopEdgeUp: () -> Boolean,
    private val onLeftEdge: () -> Boolean,
    private val onBottomEdgeDown: () -> Boolean,
    private val onRightEdge: (() -> Boolean)? = null,
) : ListAdapter<RadioStation, RadioStationAdapter.ViewHolder>(DIFF_CALLBACK) {

    enum class PlaybackVisual { NONE, LOADING, PLAYING }

    private var favoriteIds: Set<String> = emptySet()
    private var playingStationId: String? = null
    private var playbackVisual: PlaybackVisual = PlaybackVisual.NONE

    fun updateFavoriteIds(ids: Set<String>) {
        favoriteIds = ids
    }

    fun updatePlayingStationId(stationId: String?, visual: PlaybackVisual) {
        if (playingStationId == stationId && playbackVisual == visual) return
        val previousId = playingStationId
        playingStationId = stationId
        playbackVisual = visual
        val list = currentList
        if (previousId == stationId) {
            // 同一台的连接中/播放/暂停切换,只刷新该条目
            if (stationId != null) {
                val index = list.indexOfFirst { it.id == stationId }
                if (index >= 0) {
                    notifyItemChanged(index, PAYLOAD_PLAYING)
                }
            }
            return
        }
        if (previousId != null) {
            val oldIndex = list.indexOfFirst { it.id == previousId }
            if (oldIndex >= 0) {
                notifyItemChanged(oldIndex, PAYLOAD_PLAYING)
            }
        }
        if (stationId != null) {
            val newIndex = list.indexOfFirst { it.id == stationId }
            if (newIndex >= 0) {
                notifyItemChanged(newIndex, PAYLOAD_PLAYING)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = CellRadioStationBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(getItem(position))
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        val station = getItem(position)
        var handled = false
        for (payload in payloads) {
            when (payload) {
                PAYLOAD_FAVORITE -> {
                    holder.bindFavoriteState(station.id)
                    handled = true
                }
                PAYLOAD_PLAYING -> {
                    holder.bindPlayingState(station.id)
                    handled = true
                }
            }
        }
        if (!handled) {
            holder.bind(station)
        }
    }

    override fun onViewRecycled(holder: ViewHolder) {
        holder.onRecycled()
    }

    inner class ViewHolder(
        private val binding: CellRadioStationBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val primaryTextColor = resolveThemeColor(binding.root.context, android.R.attr.textColorPrimary)
        private val secondaryTextColor = resolveThemeColor(binding.root.context, android.R.attr.textColorSecondary)
        private val accentColor = resolveThemeColor(binding.root.context, androidx.appcompat.R.attr.colorAccent)
        // 播放动效条恒用紫 accent 资源色:粉/经典主题的 attr colorAccent 是 B 站粉,与卡片底同色系看不清
        private val playingBarColor = ContextCompat.getColor(binding.root.context, R.color.colorAccent)
        private val focusedTextColor = resolveThemeColor(
            binding.root.context,
            com.google.android.material.R.attr.colorOnPrimary,
        ).takeIf { it != 0 } ?: ContextCompat.getColor(binding.root.context, R.color.white)
        private var boundStationId: String? = null

        init {
            val radius = binding.root.resources.getDimension(R.dimen.px16)
            binding.ivStationLogo.clipToOutline = true
            binding.ivStationLogo.outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }

            binding.root.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    onClick(getItem(position))
                }
            }
            binding.root.setOnLongClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    onLongClick(getItem(position))
                    true
                } else {
                    false
                }
            }
            binding.root.setOnFocusChangeListener { view, hasFocus ->
                val targetScale = if (hasFocus) FOCUS_SCALE else 1f
                view.animate()
                    .scaleX(targetScale)
                    .scaleY(targetScale)
                    .setDuration(FOCUS_ANIM_DURATION_MS)
                    .start()
                applyFocusColors(hasFocus)
                if (hasFocus) {
                    val position = bindingAdapterPosition
                    if (position != RecyclerView.NO_POSITION) {
                        onItemFocused(position)
                    }
                }
            }
            VideoCardFocusHelper.bindSidebarExit(
                view = binding.root,
                onTopEdgeUp = onTopEdgeUp,
                onLeftEdge = onLeftEdge,
                onRightEdge = onRightEdge ?: { true },
                onBottomEdgeDown = onBottomEdgeDown,
                handleListDpadDown = true,
            )
        }

        fun bind(station: RadioStation) {
            boundStationId = station.id
            binding.root.animate().cancel()
            val scale = if (binding.root.isFocused) FOCUS_SCALE else 1f
            binding.root.scaleX = scale
            binding.root.scaleY = scale

            binding.tvStationName.text = station.name
            bindPlayingState(station.id)

            if (station.program.isNotBlank()) {
                binding.tvStationProgram.text = station.program
                binding.tvStationProgram.visibility = View.VISIBLE
            } else {
                binding.tvStationProgram.text = ""
                binding.tvStationProgram.visibility = View.GONE
            }

            bindFavoriteState(station.id)

            if (station.logo.isBlank()) {
                ImageLoader.clear(binding.ivStationLogo)
                binding.ivStationLogo.scaleType = ImageView.ScaleType.CENTER_INSIDE
                binding.ivStationLogo.setColorFilter(secondaryTextColor)
                binding.ivStationLogo.setImageResource(R.drawable.ic_radio_station_placeholder)
            } else {
                binding.ivStationLogo.scaleType = ImageView.ScaleType.CENTER_CROP
                binding.ivStationLogo.clearColorFilter()
                ImageLoader.loadStationLogo(
                    imageView = binding.ivStationLogo,
                    url = station.logo,
                    placeholder = R.drawable.ic_radio_station_placeholder,
                    error = R.drawable.ic_radio_station_placeholder,
                )
            }
        }

        fun bindFavoriteState(stationId: String) {
            binding.ivStationFavorite.visibility =
                if (stationId in favoriteIds) View.VISIBLE else View.GONE
            ImageViewCompat.setImageTintList(
                binding.ivStationFavorite,
                ColorStateList.valueOf(
                    if (binding.root.isFocused) focusedTextColor else accentColor,
                ),
            )
        }

        fun bindPlayingState(stationId: String) {
            boundStationId = stationId
            val visual = if (boundStationId == playingStationId) playbackVisual else PlaybackVisual.NONE
            val showPlaying = visual == PlaybackVisual.PLAYING
            val showLoading = visual == PlaybackVisual.LOADING
            binding.ivStationPlaying.visibility = if (showPlaying) View.VISIBLE else View.GONE
            binding.ivStationPlaying.setPlaying(showPlaying)
            binding.flStationLoading.visibility = if (showLoading) View.VISIBLE else View.GONE
            applyFocusColors(binding.root.isFocused)
        }

        fun onRecycled() {
            binding.ivStationPlaying.setPlaying(false)
            binding.flStationLoading.visibility = View.GONE
        }

        private fun applyFocusColors(hasFocus: Boolean) {
            if (hasFocus) {
                binding.tvStationName.setTextColor(focusedTextColor)
                binding.tvStationProgram.setTextColor(focusedTextColor)
                binding.ivStationPlaying.setBarColor(focusedTextColor)
                ImageViewCompat.setImageTintList(
                    binding.ivStationFavorite,
                    ColorStateList.valueOf(focusedTextColor),
                )
            } else {
                val isPlaying = boundStationId != null && boundStationId == playingStationId
                binding.tvStationName.setTextColor(
                    if (isPlaying) accentColor else primaryTextColor,
                )
                binding.tvStationProgram.setTextColor(secondaryTextColor)
                binding.ivStationPlaying.setBarColor(playingBarColor)
                ImageViewCompat.setImageTintList(
                    binding.ivStationFavorite,
                    ColorStateList.valueOf(accentColor),
                )
            }
        }
    }

    companion object {
        const val PAYLOAD_FAVORITE = "favorite"
        const val PAYLOAD_PLAYING = "playing"

        private const val FOCUS_SCALE = 1.02f
        private const val FOCUS_ANIM_DURATION_MS = 120L

        private val DIFF_CALLBACK = object : DiffUtil.ItemCallback<RadioStation>() {
            override fun areItemsTheSame(oldItem: RadioStation, newItem: RadioStation): Boolean {
                return oldItem.id == newItem.id
            }

            override fun areContentsTheSame(oldItem: RadioStation, newItem: RadioStation): Boolean {
                return oldItem == newItem
            }
        }
    }
}

internal fun resolveThemeColor(context: Context, attr: Int): Int {
    val typedValue = TypedValue()
    return if (context.theme.resolveAttribute(attr, typedValue, true)) {
        if (typedValue.resourceId != 0) {
            context.getColor(typedValue.resourceId)
        } else {
            typedValue.data
        }
    } else {
        0
    }
}
