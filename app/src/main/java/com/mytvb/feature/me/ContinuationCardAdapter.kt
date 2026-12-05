package com.mytvb.feature.me

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.core.common.format.NumberUtils
import com.mytvb.core.ui.image.ImageLoader
import com.mytvb.databinding.ItemContinuationCardBinding
import com.mytvb.model.video.HistoryVideoModel

/**
 * 历史页「继续观看」横条卡片。点击复用历史条目的跳播放链路；
 * 进度行显示「看到 N」。
 */
class ContinuationCardAdapter(
    private val onItemClick: (HistoryVideoModel) -> Unit,
) : RecyclerView.Adapter<ContinuationCardAdapter.ViewHolder>() {

    private val items = ArrayList<HistoryVideoModel>()

    fun submitList(list: List<HistoryVideoModel>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding =
            ItemContinuationCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return ViewHolder(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    inner class ViewHolder(
        private val binding: ItemContinuationCardBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: HistoryVideoModel) {
            // iv_cover 是 250×150dip 的 16:9 视频封面：与首页卡片同款链路（CDN 16:9 质量档 + RGB_565）；
            // placeholder/error 传 0 保持原 load() 的灰块占位观感（0 走 ImageLoader 内置灰色 ColorDrawable）
            ImageLoader.loadVideoCover(
                binding.ivCover,
                item.cover,
                placeholder = 0,
                error = 0,
                priority = ImageLoader.Priority.NORMAL
            )
            binding.tvTitle.text = item.title
            binding.tvProgress.text =
                binding.root.context.getString(
                    com.mytvb.R.string.history_watched_progress,
                    NumberUtils.formatDuration(item.progress),
                )
            binding.root.setOnClickListener { onItemClick(item) }
        }
    }
}
