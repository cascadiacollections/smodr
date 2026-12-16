package com.kevintcoughlin.smodr.viewholders

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.text.HtmlCompat
import com.cascadiacollections.jamoka.adapter.BinderRecyclerAdapter
import com.kevintcoughlin.smodr.R
import com.kevintcoughlin.smodr.databinding.ItemListEpisodeLayoutBinding
import com.kevintcoughlin.smodr.models.Item
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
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
        // The weekday is optional and ignored. Month and weekday names may be spelled out; a
        // trailing "(PDT)"-style comment (RFC 2822 CFWS) is allowed; offsets may carry a colon.
        private val RFC_822 = Regex(
            "^(?:[A-Za-z]{3,9},\\s*)?(\\d{1,2})\\s+([A-Za-z]{3,9})\\s+(\\d{2}|\\d{4})\\s+" +
                "(\\d{1,2}):(\\d{2})(?::(\\d{2}))?(?:\\s+([+-]\\d{2}:?\\d{2}|[A-Za-z]{1,5}))?" +
                "(?:\\s*\\([^()]{0,32}\\))?$",
        )
        private val MONTHS = listOf(
            "january", "february", "march", "april", "may", "june",
            "july", "august", "september", "october", "november", "december",
        )

        // ISO 8601 as Atom uses it ("+00:00"), and with a "+0000" offset, which the first rejects.
        private val ISO_FORMATS: List<DateTimeFormatter> = listOf(
            DateTimeFormatter.ISO_OFFSET_DATE_TIME,
            DateTimeFormatterBuilder()
                .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .appendOffset("+HHMM", "Z")
                .toFormatter(Locale.ROOT),
        )

        // RFC 822 zone names; anything else (military letters, unknown) reads as UTC.
        private val ZONES = mapOf(
            "edt" to -4, "est" to -5, "cdt" to -5, "cst" to -6,
            "mdt" to -6, "mst" to -7, "pdt" to -7, "pst" to -8,
        )

        private fun monthNumber(name: String): Int {
            val lower = name.lowercase(Locale.ROOT)
            val index = MONTHS.indexOfFirst { full ->
                full == lower || full.take(3) == lower || (lower == "sept" && full == "september")
            }
            return index + 1
        }

        /**
         * Parses a feed date leniently: RFC 822/1123 with or without the weekday (a
         * wrong weekday is ignored, as feeds often get it wrong), two- or four-digit
         * years, optional seconds, numeric offsets with or without a colon, or zone
         * names, spelled-out weekday and month names, a trailing zone comment,
         * surrounding whitespace; or ISO 8601 as Atom uses. Returns null when it is not a date.
         */
        fun parsePubDate(dateTimeString: String?): OffsetDateTime? {
            val text = dateTimeString?.trim().orEmpty()
            if (text.isEmpty()) return null
            for (format in ISO_FORMATS) {
                runCatching { OffsetDateTime.parse(text, format) }.getOrNull()?.let { return it }
            }
            val match = RFC_822.matchEntire(text) ?: return null
            val (day, mon, yr, hour, minute) = match.destructured
            val second = match.groupValues[6]
            val zone = match.groupValues[7]
            val month = monthNumber(mon)
            if (month == 0) return null
            val year = yr.toInt().let { if (yr.length == 2) (if (it < 50) 2000 + it else 1900 + it) else it }
            val offset = when {
                zone.startsWith("+") || zone.startsWith("-") ->
                    runCatching { ZoneOffset.of(zone) }.getOrNull() ?: return null
                else -> ZoneOffset.ofHours(ZONES[zone.lowercase(Locale.ROOT)] ?: 0)
            }
            return runCatching {
                OffsetDateTime.of(
                    year, month, day.toInt(), hour.toInt(), minute.toInt(),
                    if (second.isEmpty()) 0 else second.toInt(), 0, offset,
                )
            }.getOrNull()
        }

        /**
         * Formats a feed date as the day it is for the listener (e.g., "15 Nov"): an
         * episode published at 23:30 in Los Angeles shows the next day in New York.
         * Returns an empty string if parsing fails or input is null/empty.
         *
         * @param dateTimeString The feed date string to format.
         * @param zone The listener's time zone.
         * @param locale The locale for the month name.
         * @return A localized date string or empty string if invalid.
         */
        fun formatDate(
            dateTimeString: String?,
            zone: ZoneId = ZoneId.systemDefault(),
            locale: Locale = Locale.getDefault(),
        ): String {
            val date = parsePubDate(dateTimeString) ?: return ""
            return runCatching {
                date.atZoneSameInstant(zone).format(DateTimeFormatter.ofPattern("dd MMM", locale))
            }.getOrDefault("")
        }
    }
}
