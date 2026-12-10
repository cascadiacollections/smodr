package com.kevintcoughlin.smodr.viewholders

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.text.HtmlCompat
import com.cascadiacollections.jamoka.adapter.BinderRecyclerAdapter
import com.kevintcoughlin.smodr.R
import com.kevintcoughlin.smodr.databinding.ItemListEpisodeLayoutBinding
import com.kevintcoughlin.smodr.models.Item
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * Binds an Episode (Item) to an EpisodeViewHolder for display in a RecyclerView.
 *
 * This binder uses ViewBinding and Material Design guidelines. It formats episode metadata
 * and summary using HTML compatibility and localized date formatting. The adapter is intended
 * for use with BinderRecyclerAdapter and supports DiffUtil for efficient list updates.
 *
 * @see BinderRecyclerAdapter
 * @see EpisodeViewHolder
 * @see Item
 */
class EpisodeView : BinderRecyclerAdapter.ViewHolderBinder<Item, EpisodeViewHolder> {

    /**
     * Binds the episode data to the view holder's views.
     *
     * @param model The episode item to bind.
     * @param viewHolder The view holder containing the views.
     * @param position The position in the adapter.
     */
    override fun bind(model: Item, viewHolder: EpisodeViewHolder, position: Int) =
        viewHolder.binding.render(model)

    /**
     * Creates a new EpisodeViewHolder using ViewBinding.
     *
     * @param parent The parent ViewGroup.
     * @param viewType The view type (unused).
     * @return A new EpisodeViewHolder instance.
     */
    override fun createViewHolder(parent: ViewGroup, viewType: Int): EpisodeViewHolder {
        val binding = ItemListEpisodeLayoutBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return EpisodeViewHolder(binding)
    }

    private fun ItemListEpisodeLayoutBinding.render(model: Item) {
        title.text = model.title
        description.text = HtmlCompat.fromHtml(model.summary.orEmpty(), HtmlCompat.FROM_HTML_MODE_LEGACY)
        metadata.text = root.resources.getString(
            R.string.metadata,
            formatDate(model.pubDate),
            model.duration.orEmpty(),
        )
    }

    companion object {
        private val RFC_822 = Regex(
            "^(?:[A-Za-z]{3},\\s*)?(\\d{1,2})\\s+([A-Za-z]{3})\\s+(\\d{2}|\\d{4})\\s+" +
                "(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?:\\s+([+-]\\d{4}|[A-Za-z]{1,5}))?$",
        )
        private val MONTHS = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")

        // RFC 822 zone names; anything else (military letters, unknown) reads as UTC.
        private val ZONES = mapOf(
            "edt" to -4, "est" to -5, "cdt" to -5, "cst" to -6,
            "mdt" to -6, "mst" to -7, "pdt" to -7, "pst" to -8,
        )

        /**
         * Parses a feed date leniently: RFC 822/1123 with or without the weekday (a
         * wrong weekday is ignored, as feeds often get it wrong), two- or four-digit
         * years, optional seconds, numeric offsets or zone names, surrounding
         * whitespace; or ISO 8601 as Atom uses. Returns null when it is not a date.
         */
        fun parsePubDate(dateTimeString: String?): OffsetDateTime? {
            val text = dateTimeString?.trim().orEmpty()
            if (text.isEmpty()) return null
            runCatching { return OffsetDateTime.parse(text) }
            val match = RFC_822.matchEntire(text) ?: return null
            val (day, mon, yr, hour, minute) = match.destructured
            val second = match.groupValues[6]
            val zone = match.groupValues[7]
            val month = MONTHS.indexOf(mon.lowercase()) + 1
            if (month == 0) return null
            val year = yr.toInt().let { if (yr.length == 2) (if (it < 50) 2000 + it else 1900 + it) else it }
            val offset = when {
                zone.startsWith("+") || zone.startsWith("-") -> runCatching { ZoneOffset.of(zone) }.getOrNull() ?: return null
                else -> ZoneOffset.ofHours(ZONES[zone.lowercase()] ?: 0)
            }
            return runCatching {
                OffsetDateTime.of(
                    year, month, day.toInt(), hour.toInt(), minute.toInt(),
                    if (second.isEmpty()) 0 else second.toInt(), 0, offset,
                )
            }.getOrNull()
        }

        private fun dateFormatOutput(): DateTimeFormatter =
            DateTimeFormatter.ofPattern("dd MMM", Locale.getDefault())

        /**
         * Formats a date string to a localized display format (e.g., "15 Nov").
         * Returns an empty string if parsing fails or input is null/empty.
         *
         * @param dateTimeString The RFC822 date string to format.
         * @return A localized date string or empty string if invalid.
         */
        fun formatDate(dateTimeString: String?): String {
            return parsePubDate(dateTimeString)?.format(dateFormatOutput()).orEmpty()
        }
    }
}
