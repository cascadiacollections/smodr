package com.kevintcoughlin.smodr.viewholders

import androidx.recyclerview.widget.RecyclerView
import com.kevintcoughlin.smodr.databinding.ItemListEpisodeLayoutBinding
import com.kevintcoughlin.smodr.viewmodels.EpisodeRow

class EpisodeViewHolder(
    val binding: ItemListEpisodeLayoutBinding
) : RecyclerView.ViewHolder(binding.root) {
    /** The row this holder shows, for its click listener. */
    var row: EpisodeRow? = null
}
