package com.carettafriends.content

import com.carettafriends.domain.Community
import com.carettafriends.domain.Excavation
import com.carettafriends.domain.Nest
import com.carettafriends.domain.coordinateLabel

/** Where the nest is, for people: its coordinates, or that nobody recorded them. */
fun spotLabel(nest: Nest, s: AppStrings): String =
    if (nest.spotKnown) coordinateLabel(nest.point) else s.spotUnknown

/** Build the excavation record (tutanak): a title + "Label: value" lines for the PDF export. */
fun excavationReport(
    nest: Nest,
    exc: Excavation,
    community: Community,
    s: AppStrings,
    beachName: String,
): Pair<String, List<String>> {
    val d = exc.excavatedOn
    val dateStr = d?.let { "${it.dayOfMonth} ${s.months[it.month.ordinal]} ${it.year}" } ?: ""
    val authority = community.authorityName.ifBlank { s.authorityGeneric }
    val lines = listOf(
        nest.code + if (beachName.isNotBlank()) " · $beachName" else "",
        spotLabel(nest, s),
        "${s.excDateLabel}: $dateStr",
        "${s.excTeamLabel}: ${exc.team}",
        "",
        "${s.excShells}: ${exc.shells}",
        "${s.excUnhatched}: ${exc.unhatched}",
        "${s.excPipped}: ${exc.pipped}",
        "${s.excInNest}: ${exc.inNest}",
        "${s.excHelpedOut}: ${exc.helpedOut}",
        // Clutch size belongs in the record: it's the denominator of both percentages below, and a
        // tutanak without it can't be checked by whoever receives it.
        "${s.excClutchTotal}: ${exc.eggsTotal}",
        "",
        "${s.excHatchingSuccess}: ${exc.hatchSuccessPct ?: 0}%",
        "${s.excEmergenceSuccess}: ${exc.emergenceSuccessPct ?: 0}%",
        "${s.hatchlingsReached}: ${exc.hatchlingsToSea}",
        "",
        "${s.excReportCoord}: $authority",
        "Caretta Friends",
    )
    return s.excReportTitle to lines
}
