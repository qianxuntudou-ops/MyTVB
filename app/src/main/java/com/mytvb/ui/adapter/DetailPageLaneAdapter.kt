package com.mytvb.ui.adapter

import android.graphics.Typeface
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.ui.video.resolveThemedTextColor
import com.mytvb.databinding.CellDetailPageItemBinding
import com.mytvb.model.video.VideoModel

/**
 * 详情页「分集」横向列表（issue#190）：纯文字方块，不重复封面。
 * 每格 = 集号 + 分P名；当前播放集用主题色文字 + 波形，焦点态主题色描边。
 */
class DetailPageLaneAdapter(
    private val onClick: (VideoModel) -> Unit
) : RecyclerView.Adapter<DetailPageLaneAdapter.PageViewHolder>() {

    private val items = ArrayList<VideoModel>()
    private var currentCid: Long = 0L

    fun submit(pages: List<VideoModel>, currentCid: Long) {
        items.clear()
        items.addAll(pages)
        this.currentCid = currentCid
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): PageViewHolder {
        val binding = CellDetailPageItemBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false
        )
        return PageViewHolder(binding)
    }

    override fun onBindViewHolder(holder: PageViewHolder, position: Int) {
        holder.bind(items[position], position)
    }

    override fun getItemCount(): Int = items.size

    inner class PageViewHolder(
        private val binding: CellDetailPageItemBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        private val context = binding.root.context
        private val accent = resolveAccent()
        private val normalTextColor = resolveThemedTextColor(
            context,
            android.R.attr.textColorPrimary,
            0xFFEEEEEE.toInt()
        )
        private val subTextColor = resolveThemedTextColor(
            context,
            android.R.attr.textColorSecondary,
            0xFF9AA1AB.toInt()
        )

        init {
            binding.pageItemRoot.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    onClick(items[position])
                }
            }
            // 横向 lane 首/末项左右键吞掉，防焦点外流（对齐详情页横向 lane 惯例）
            binding.pageItemRoot.setOnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> bindingAdapterPosition == 0
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        val position = bindingAdapterPosition
                        position == RecyclerView.NO_POSITION || position == itemCount - 1
                    }
                    else -> false
                }
            }
        }

        fun bind(page: VideoModel, position: Int) {
            // 格子之间留出与设计稿一致的间距；首格与「分集（N）」标题左对齐
            (binding.root.layoutParams as? RecyclerView.LayoutParams)?.let { params ->
                params.marginStart = if (position == 0) {
                    0
                } else {
                    context.resources.getDimensionPixelSize(R.dimen.px16)
                }
                binding.root.layoutParams = params
            }
            val no = position + 1
            val name = page.title.trim()
            val playing = currentCid > 0L && page.cid == currentCid
            binding.pageItemRoot.isSelected = playing
            binding.textPageNo.text = no.toString()
            binding.textPageNo.setTextColor(if (playing) accent else subTextColor)
            binding.textPageName.text = if (name.equals("P$no", ignoreCase = true)) "" else name
            binding.textPageName.setTextColor(if (playing) accent else normalTextColor)
            binding.textPageName.setTypeface(
                null,
                if (playing) Typeface.BOLD else Typeface.NORMAL
            )
            binding.ivPagePlaying.visibility =
                if (playing) android.view.View.VISIBLE else android.view.View.GONE
            if (playing) {
                binding.ivPagePlaying.setBarColor(accent)
                binding.ivPagePlaying.setPlaying(true)
            }
        }

        private fun resolveAccent(): Int {
            val value = android.util.TypedValue()
            return if (context.theme.resolveAttribute(R.attr.focusEdgeColor, value, true)) {
                if (value.resourceId != 0) ContextCompat.getColor(context, value.resourceId)
                else value.data
            } else {
                ContextCompat.getColor(context, R.color.biliPink)
            }
        }
    }
}
