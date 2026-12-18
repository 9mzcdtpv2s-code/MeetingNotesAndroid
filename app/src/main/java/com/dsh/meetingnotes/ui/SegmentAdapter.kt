package com.dsh.meetingnotes.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.dsh.meetingnotes.R
import com.dsh.meetingnotes.data.TranscriptSegment
import com.dsh.meetingnotes.databinding.ItemSegmentBinding

/**
 * 时间轴上的一条转写。
 *
 * [id] 是数据库主键，删改都靠它定位；[startMs] 是相对会议开始的偏移。
 */
data class TimelineRow(
    val id: String,
    val seq: Int,
    val startMs: Long,
    val text: String,
    val source: String
)

/**
 * 时间轴列表。
 *
 * 用 ListAdapter + DiffUtil 而不是"往 LinearLayout 里 addView"：
 * 用户现在可以编辑和删除任意一条，一旦中间某条变了，增量追加就失效了。
 * DiffUtil 会算出最小更新集，改一条只重绘一条，不会整屏闪。
 */
class SegmentAdapter(
    private val onStampClick: (TimelineRow) -> Unit
) : ListAdapter<TimelineRow, SegmentAdapter.VH>(DIFF) {

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemSegmentBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(getItem(position))
    }

    inner class VH(private val binding: ItemSegmentBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(row: TimelineRow) {
            binding.tvStamp.text = TranscriptSegment.stamp(row.startMs)
            binding.tvText.text = row.text
            binding.tvStamp.setOnClickListener { onStampClick(row) }
        }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<TimelineRow>() {
            override fun areItemsTheSame(a: TimelineRow, b: TimelineRow) = a.id == b.id

            override fun areContentsTheSame(a: TimelineRow, b: TimelineRow) =
                a.text == b.text && a.startMs == b.startMs && a.seq == b.seq
        }
    }
}
