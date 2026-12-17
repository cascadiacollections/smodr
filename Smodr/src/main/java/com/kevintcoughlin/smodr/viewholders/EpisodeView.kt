package com.kevintcoughlin.smodr.viewholders

import android.content.res.Resources
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.text.HtmlCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.recyclerview.widget.DiffUtil
import com.cascadiacollections.jamoka.adapter.BinderRecyclerAdapter
import com.kevintcoughlin.smodr.R
import com.kevintcoughlin.smodr.databinding.ItemListEpisodeLayoutBinding
import com.kevintcoughlin.smodr.feed.parseDurationSeconds
import com.kevintcoughlin.smodr.viewmodels.EpisodeRow
import com.kevintcoughlin.smodr.views.formatElapsedTime
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.chrono.IsoChronology
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.FormatStyle
import java.time.format.ResolverStyle
import java.util.Locale
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Binds an episode row to an EpisodeViewHolder for display in a RecyclerView.
 *
 * Each row shows the title, the date (with the year when it isn't this year), the length and,
 * for an episode left part way, where it resumes. TalkBack reads one sentence per row, with
 * the date and length spelled out, and announces the click as "Play" or "Resume".
 *
 * @param onClick Called with the row the listener tapped.
 * @see BinderRecyclerAdapter
 * @see EpisodeViewHolder
 * @see EpisodeRow
 */
class EpisodeView(
    private val onClick: (EpisodeRow) -> Unit = {},
) : BinderRecyclerAdapter.ViewHolderBinder<EpisodeRow, EpisodeViewHolder> {

    /**
     * Binds the episode data to the view holder's views.
     *
     * @param model The episode item to bind.
     * @param viewHolder The view holder containing the views.
     * @param position The position in the adapter.
     */
    override fun bind(model: EpisodeRow, viewHolder: EpisodeViewHolder, position: Int) {
        viewHolder.row = model
        viewHolder.binding.render(model)
    }

    /**
     * Creates a new EpisodeViewHolder using ViewBinding.
     *
     * @param parent The parent ViewGroup.
     * @param viewType The view type (unused).
     * @return A new EpisodeViewHolder instance.
     */
    override fun createViewHolder(parent: ViewGroup, viewType: Int): EpisodeViewHolder {
        val binding = ItemListEpisodeLayoutBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        val holder = EpisodeViewHolder(binding)
        binding.root.setOnClickListener { holder.row?.let(onClick) }
        return holder
    }

    private fun ItemListEpisodeLayoutBinding.render(model: EpisodeRow) {
        val resources = root.resources
        val item = model.item
        val zone = ZoneId.systemDefault()
        val locale = resources.configuration.locales[0] ?: Locale.getDefault()
        val episodeTitle = item.title?.takeIf { it.isNotBlank() } ?: resources.getString(R.string.untitled_episode)
        val seconds = parseDurationSeconds(item.duration)
        val resume = model.resumeAtMs.takeIf { it > 0 }?.milliseconds?.formatElapsedTime(locale)
        title.text = episodeTitle
        // Plain text: one line of it shows, and an <img> in a description would show as a box.
        description.text = HtmlCompat.fromHtml(item.summary.orEmpty(), HtmlCompat.FROM_HTML_MODE_LEGACY)
            .toString().replace(WHITESPACE, " ").trim()
        metadata.text = listOfNotNull(
            formatDate(item.pubDate, zone, locale, LocalDate.now(zone)).ifEmpty { null },
            seconds?.seconds?.formatElapsedTime(locale),
            resume?.let { resources.getString(R.string.resume_at, it) },
        ).joinToString(SEPARATOR)
        root.contentDescription = listOfNotNull(
            episodeTitle,
            formatSpokenDate(item.pubDate, zone, locale).ifEmpty { null },
            seconds?.let { spokenDuration(resources, it) },
            resume?.let { resources.getString(R.string.resume_at, it) },
        ).joinToString(". ")
        val action = if (resume != null) R.string.action_resume_episode else R.string.action_play_episode
        ViewCompat.setAccessibilityDelegate(
            root,
            object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.addAction(
                        AccessibilityActionCompat(
                            AccessibilityNodeInfoCompat.ACTION_CLICK,
                            resources.getString(action),
                        ),
                    )
                }
            },
        )
    }

    /** Rows are the same episode when their keys match, so a refresh moves rows instead of redrawing them. */
    object Diff : DiffUtil.ItemCallback<EpisodeRow>() {
        override fun areItemsTheSame(oldItem: EpisodeRow, newItem: EpisodeRow) = oldItem.item.guid == newItem.item.guid
        override fun areContentsTheSame(oldItem: EpisodeRow, newItem: EpisodeRow) = oldItem == newItem
    }

    companion object {
        private const val SEPARATOR = " • "
        private val WHITESPACE = Regex("\\s+")

        /** "6 hours 18 minutes", for TalkBack, which reads "6:18:37" as a time of day. */
        private fun spokenDuration(resources: Resources, totalSeconds: Long): String {
            val hours = (totalSeconds / 3600).toInt()
            val minutes = ((totalSeconds % 3600) / 60).toInt().let { if (hours == 0 && it == 0) 1 else it }
            return listOfNotNull(
                hours.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.duration_hours, it, it) },
                minutes.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.duration_minutes, it, it) },
            ).joinToString(" ")
        }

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
        // Strict like the first: a built formatter resolves SMART by default, which read
        // "2026-02-30T10:00:00+0000" as Feb 28 and "T24:00:00" as the next day.
        private val ISO_FORMATS: List<DateTimeFormatter> = listOf(
            DateTimeFormatter.ISO_OFFSET_DATE_TIME,
            DateTimeFormatterBuilder()
                .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .appendOffset("+HHMM", "Z")
                .toFormatter(Locale.ROOT)
                .withChronology(IsoChronology.INSTANCE)
                .withResolverStyle(ResolverStyle.STRICT),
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
            // java.time reads a signed year ("+12026-12-16T…"); a feed date starts with a digit.
            if (text[0].isDigit()) for (format in ISO_FORMATS) {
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
            today: LocalDate? = null,
        ): String {
            val date = parsePubDate(dateTimeString) ?: return ""
            return runCatching {
                val local = date.atZoneSameInstant(zone)
                // A ten-year back catalogue needs the year on everything but this year's episodes.
                val pattern = if (today != null && local.year != today.year) "dd MMM yyyy" else "dd MMM"
                local.format(DateTimeFormatter.ofPattern(pattern, locale))
            }.getOrDefault("")
        }

        /** The date in full ("14 December 2026"), for TalkBack; empty when it isn't a date. */
        fun formatSpokenDate(
            dateTimeString: String?,
            zone: ZoneId = ZoneId.systemDefault(),
            locale: Locale = Locale.getDefault(),
        ): String {
            val date = parsePubDate(dateTimeString) ?: return ""
            return runCatching {
                date.atZoneSameInstant(zone).format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG).withLocale(locale))
            }.getOrDefault("")
        }
    }
}
