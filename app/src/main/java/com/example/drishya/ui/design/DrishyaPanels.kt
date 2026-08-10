package com.example.drishya.ui.design

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Shared presentation vocabulary for Drishya's management screens (Profile, Map).
 *
 * These screens had drifted into per-screen styling: emoji headings, one-off chip shapes,
 * three different card paddings, accent colour used both for "this is a heading" and "this
 * is the active item". That reads as a prototype. Everything here exists so a screen states
 * WHAT a thing is (a panel, a data row, a status) and the look is decided in one place.
 *
 * Conventions encoded below:
 *  - accent colour marks ACTION and ACTIVE STATE only, never decoration;
 *  - status meaning is carried by [StatusTone], not by hand-picked hex values;
 *  - type scale is 10/11/13/15/22sp — anything else is a one-off and should not be;
 *  - icons come from material-icons-core (already a dependency; the extended set is a
 *    multi-megabyte artifact this app does not need).
 */

/** Semantic meaning of a status indicator, so colour is never chosen at the call site. */
enum class StatusTone { POSITIVE, WARNING, DANGER, NEUTRAL, ACCENT }

/**
 * The resolved palette for one screen. Built once per screen from the theme values
 * MainScreen already threads around, so call sites keep their existing signatures instead
 * of every component taking seven colour parameters.
 */
data class DrishyaPalette(
    val isLight: Boolean,
    val textPrimary: Color,
    val textSecondary: Color,
    val accent: Color,
    val accentSecondary: Color,
    val cardBackground: Color,
    val cardBorder: Color
) {
    /** Inset surfaces (metric tiles, empty states) — one step off the card, never a new hue. */
    val surfaceSubtle: Color
        get() = if (isLight) Color(0xFFF1F5F9) else Color(0x14FFFFFF)

    /** Hairline rule between data rows. Deliberately weaker than the card border. */
    val hairline: Color
        get() = if (isLight) Color(0xFFE2E8F0) else Color(0x1AFFFFFF)

    /** Readable foreground on top of a filled accent button. */
    val onAccent: Color
        get() = if (isLight) Color.White else Color(0xFF04211C)

    fun toneColor(tone: StatusTone): Color = when (tone) {
        // Light-mode variants are darkened for contrast on white; the dark-mode ones are
        // the vivid HUD colours, which would fail contrast on a white card.
        StatusTone.POSITIVE -> if (isLight) Color(0xFF15803D) else Color(0xFF34C759)
        StatusTone.WARNING -> if (isLight) Color(0xFFB45309) else Color(0xFFFFB020)
        StatusTone.DANGER -> if (isLight) Color(0xFFB91C1C) else Color(0xFFFF5C5C)
        StatusTone.NEUTRAL -> textSecondary
        StatusTone.ACCENT -> accent
    }
}

/**
 * A titled container. The header (icon tile + title + optional subtitle + optional trailing
 * control) is part of the component rather than hand-assembled per screen, which is what
 * kept producing subtly different heading sizes and paddings.
 */
@Composable
fun Panel(
    palette: DrishyaPalette,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    title: String? = null,
    subtitle: String? = null,
    /** Highlights the whole panel — used for the item currently in force, nothing else. */
    emphasized: Boolean = false,
    borderColor: Color? = null,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = palette.cardBackground),
        border = BorderStroke(
            width = if (emphasized) 1.5.dp else 1.dp,
            color = borderColor ?: if (emphasized) palette.accent else palette.cardBorder
        )
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            if (title != null) {
                // Top-aligned, NOT centred: with a two-or-more-line subtitle, centring pushes
                // the icon down beside the body text and leaves the title floating above it
                // with nothing to its left.
                Row(verticalAlignment = Alignment.Top) {
                    if (icon != null) {
                        Box(
                            modifier = Modifier
                                .size(34.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(palette.accent.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        Spacer(modifier = Modifier.width(11.dp))
                    }
                    // Nudged down so the title's optical centre lines up with the middle of
                    // the 34dp icon tile rather than its very top edge.
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(top = 6.dp)
                    ) {
                        Text(
                            text = title,
                            color = palette.textPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                        if (subtitle != null) {
                            Text(
                                text = subtitle,
                                color = palette.textSecondary,
                                fontSize = 11.sp,
                                lineHeight = 15.sp
                            )
                        }
                    }
                    if (trailing != null) {
                        Spacer(modifier = Modifier.width(10.dp))
                        Box(modifier = Modifier.padding(top = 5.dp)) { trailing() }
                    }
                }
                Spacer(modifier = Modifier.height(14.dp))
            }
            content()
        }
    }
}

/**
 * Uppercase group label for content that sits OUTSIDE a panel (e.g. a list heading above
 * several cards). Inside a panel, use the panel's own title.
 */
@Composable
fun SectionLabel(
    text: String,
    palette: DrishyaPalette,
    modifier: Modifier = Modifier
) {
    Text(
        text = text,
        modifier = modifier,
        color = palette.textSecondary,
        fontSize = 10.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.2.sp
    )
}

/**
 * One label/value line. Values right-align into a consistent column so a stack of these
 * scans as a table rather than as loose sentences. [mono] is for machine identifiers (UIDs,
 * keys) where character alignment matters and proportional digits read as noise.
 */
@Composable
fun DataRow(
    palette: DrishyaPalette,
    label: String,
    value: String,
    mono: Boolean = false,
    valueTone: StatusTone? = null,
    divider: Boolean = true,
    trailing: (@Composable RowScope.() -> Unit)? = null
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = palette.textSecondary,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f)
        )
        Spacer(modifier = Modifier.width(12.dp))
        Text(
            text = value,
            color = valueTone?.let { palette.toneColor(it) } ?: palette.textPrimary,
            fontSize = if (mono) 11.sp else 13.sp,
            fontWeight = FontWeight.Medium,
            fontFamily = if (mono) FontFamily.Monospace else null,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1.4f),
            textAlign = androidx.compose.ui.text.style.TextAlign.End
        )
        if (trailing != null) {
            Spacer(modifier = Modifier.width(8.dp))
            trailing()
        }
    }
    if (divider) HairlineDivider(palette)
}

/** Hairline rule used between data rows. */
@Composable
fun HairlineDivider(palette: DrishyaPalette, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(palette.hairline)
    )
}

/**
 * Compact state badge. Tinted background rather than a solid fill so several can sit on one
 * screen without competing with the accent-coloured primary action.
 */
@Composable
fun StatusChip(
    text: String,
    tone: StatusTone,
    palette: DrishyaPalette,
    icon: ImageVector? = null,
    modifier: Modifier = Modifier
) {
    val color = palette.toneColor(tone)
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.13f))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = color,
                modifier = Modifier.size(12.dp)
            )
            Spacer(modifier = Modifier.width(4.dp))
        }
        Text(
            text = text,
            color = color,
            fontSize = 10.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.5.sp
        )
    }
}

/**
 * A single headline number with its caption — used where a screen needs to report a
 * quantity (pending logs, enrolled people, map destinations) at a glance.
 */
@Composable
fun MetricTile(
    value: String,
    label: String,
    palette: DrishyaPalette,
    modifier: Modifier = Modifier,
    tone: StatusTone = StatusTone.NEUTRAL
) {
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(10.dp))
            .background(palette.surfaceSubtle)
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        Text(
            text = value,
            color = if (tone == StatusTone.NEUTRAL) palette.textPrimary else palette.toneColor(tone),
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            color = palette.textSecondary,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            letterSpacing = 0.4.sp
        )
    }
}

/** Muted placeholder shown where a list has nothing in it yet. */
@Composable
fun EmptyState(
    text: String,
    palette: DrishyaPalette,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(palette.surfaceSubtle)
            .padding(horizontal = 14.dp, vertical = 16.dp)
    ) {
        Text(
            text = text,
            color = palette.textSecondary,
            fontSize = 12.sp,
            lineHeight = 17.sp
        )
    }
}

/** Standard vertical rhythm between panels on a management screen. */
val PanelSpacing = 12.dp
