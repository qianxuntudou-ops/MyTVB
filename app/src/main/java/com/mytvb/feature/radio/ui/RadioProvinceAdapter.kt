package com.mytvb.feature.radio.ui

import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.mytvb.R
import com.mytvb.core.ui.focus.FocusAutoSwitch
import com.mytvb.core.ui.focus.VideoCardFocusHelper
import com.mytvb.databinding.CellRadioProvinceBinding
import com.mytvb.feature.radio.model.RadioProvince

class RadioProvinceAdapter(
    private val onSelect: (RadioProvince) -> Unit,
    private val onTopEdgeUp: () -> Boolean,
    private val onDownToList: () -> Boolean,
    private val onLeftEdge: () -> Boolean,
    private val onRightEdge: () -> Boolean,
) : RecyclerView.Adapter<RadioProvinceAdapter.ViewHolder>() {

    private val items = ArrayList<RadioProvince>()
    private var selectedCode: String? = null

    fun submitProvinces(provinces: List<RadioProvince>, selectedCode: String?) {
        if (provinces == items) {
            if (selectedCode == this.selectedCode) return
            if (selectedCode != null) {
                selectProvince(selectedCode)
                return
            }
            val oldIndex = items.indexOfFirst { it.code == this.selectedCode }
            this.selectedCode = null
            if (oldIndex >= 0) {
                notifyItemChanged(oldIndex)
            }
            return
        }
        items.clear()
        items.addAll(provinces)
        this.selectedCode = selectedCode
        notifyDataSetChanged()
    }

    fun selectProvince(code: String) {
        if (selectedCode == code) return
        val oldIndex = items.indexOfFirst { it.code == selectedCode }
        val newIndex = items.indexOfFirst { it.code == code }
        selectedCode = code
        if (oldIndex >= 0) {
            notifyItemChanged(oldIndex)
        }
        if (newIndex >= 0) {
            notifyItemChanged(newIndex)
        }
    }

    fun selectedPosition(): Int {
        if (items.isEmpty()) return RecyclerView.NO_POSITION
        val idx = items.indexOfFirst { it.code == selectedCode }
        return if (idx >= 0) idx else 0
    }

    override fun getItemCount(): Int = items.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val binding = CellRadioProvinceBinding.inflate(
            LayoutInflater.from(parent.context),
            parent,
            false,
        )
        return ViewHolder(binding)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position])
    }

    inner class ViewHolder(
        private val binding: CellRadioProvinceBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        private val primaryTextColor = resolveThemeColor(binding.root.context, android.R.attr.textColorPrimary)
        private val focusedTextColor = resolveThemeColor(
            binding.root.context,
            com.google.android.material.R.attr.colorOnPrimary,
        ).takeIf { it != 0 } ?: ContextCompat.getColor(binding.root.context, R.color.white)

        /** 省份小页签的焦点停留自动切换（issue#190 5）：token 防连发划过时连续切省。 */
        private var autoSwitchToken = 0

        init {
            binding.root.setOnClickListener {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) {
                    onSelect(items[position])
                }
            }
            binding.root.setOnFocusChangeListener { _, hasFocus ->
                applyTextColor(hasFocus)
                autoSwitchToken++
                if (!hasFocus || !FocusAutoSwitch.enabled()) return@setOnFocusChangeListener
                val token = autoSwitchToken
                binding.root.postDelayed({
                    if (token != autoSwitchToken) return@postDelayed
                    if (!binding.root.hasFocus()) return@postDelayed
                    val position = bindingAdapterPosition
                    if (position == RecyclerView.NO_POSITION) return@postDelayed
                    val province = items[position]
                    if (province.code != selectedCode) onSelect(province)
                }, FocusAutoSwitch.DWELL_DELAY_MS)
            }
            val edgeKeyListener = View.OnKeyListener { _, keyCode, event ->
                if (event.action != KeyEvent.ACTION_DOWN) return@OnKeyListener false
                val position = bindingAdapterPosition
                if (position == RecyclerView.NO_POSITION) return@OnKeyListener false
                when (keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> onTopEdgeUp()
                    KeyEvent.KEYCODE_DPAD_DOWN -> onDownToList()
                    KeyEvent.KEYCODE_DPAD_LEFT -> {
                        // 行边缘按键吞掉,焦点停在原地,不外流回侧栏
                        if (position == 0) true else false
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        if (position == items.lastIndex) true else false
                    }
                    else -> false
                }
            }
            VideoCardFocusHelper.bindSidebarExit(
                view = binding.root,
                onTopEdgeUp = onTopEdgeUp,
                onLeftEdge = onLeftEdge,
                onRightEdge = onRightEdge,
                handleListDpadDown = false,
                chainedListener = edgeKeyListener,
            )
        }

        fun bind(province: RadioProvince) {
            val selected = province.code == selectedCode
            binding.tvRadioProvince.text = province.name
            binding.tvRadioProvince.isSelected = selected
            applyTextColor(binding.root.isFocused)
        }

        private fun applyTextColor(hasFocus: Boolean) {
            binding.tvRadioProvince.setTextColor(
                if (hasFocus || binding.tvRadioProvince.isSelected) focusedTextColor else primaryTextColor,
            )
        }
    }
}
