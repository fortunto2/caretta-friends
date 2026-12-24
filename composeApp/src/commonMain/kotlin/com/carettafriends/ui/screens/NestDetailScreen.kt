package com.carettafriends.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.carettafriends.content.AppStrings
import com.carettafriends.content.appStrings
import com.carettafriends.data.CarettaRepository
import com.carettafriends.data.LocalStore
import com.carettafriends.data.LookAlike
import com.carettafriends.data.SaveOutcome
import com.carettafriends.data.platformShareImage
import com.carettafriends.data.platformSharePdf
import com.carettafriends.data.MAX_BACKDATE_DAYS
import com.carettafriends.data.nestDay
import com.carettafriends.data.localDateOf
import com.carettafriends.data.lookAlikes
import com.carettafriends.data.today
import com.carettafriends.domain.AppState
import com.carettafriends.domain.Nest
import com.carettafriends.domain.NestConfidence
import com.carettafriends.domain.NestStatus
import com.carettafriends.domain.NestUpdate
import com.carettafriends.domain.ObsCondition
import com.carettafriends.domain.SunExposure
import com.carettafriends.domain.UpdateKind
import com.carettafriends.domain.distanceLabel
import com.carettafriends.ui.components.CarettaCard
import com.carettafriends.ui.components.CountdownRing
import com.carettafriends.ui.components.GhostButton
import com.carettafriends.ui.components.LocalPhoto
import com.carettafriends.ui.components.NestPhoto
import com.carettafriends.ui.components.Pill
import com.carettafriends.ui.components.PrimaryButton
import com.carettafriends.ui.components.SectionLabel
import com.carettafriends.ui.components.SexRangeBar
import com.carettafriends.ui.components.StatusPill
import com.carettafriends.ui.components.TopBar
import com.carettafriends.ui.DialogAction
import com.carettafriends.ui.DialogStyle
import com.carettafriends.ui.PickedPhoto
import com.carettafriends.ui.PlatformChoiceDialog
import com.carettafriends.ui.SaveFailure
import com.carettafriends.ui.nestLockedText
import com.carettafriends.ui.rememberFormSave
import com.carettafriends.ui.rememberGalleryPicker
import com.carettafriends.ui.theme.caretta
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.Instant
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.daysUntil
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime

@Composable
fun NestDetailScreen(
    nest: Nest,
    repo: CarettaRepository,
    onBack: () -> Unit,
    onExcavate: () -> Unit,
    onOpenMember: (String) -> Unit = {},
    onOpenMap: () -> Unit = {},
) {
    val c = caretta
    // React to repo updates (Add update / Comment) so the timeline stays live.
    val state by repo.state.collectAsState()
    val n = state.nest(nest.id) ?: nest
    val beach = state.beach(n.beachId)
    val s = appStrings(state.profile.language)
    val watching = n.id in state.profile.watchedNestIds
    val locked = nestLockedText(n, state, s)
    var sheet by remember { mutableStateOf(DetailSheet.NONE) }
    var showMenu by remember { mutableStateOf(false) }
    // Excavation is offered once the nest has hatched (or its window passed) — a lifecycle gate, not
    // just an admin one. Hoisted so both the "⋮" menu and the bottom CTA share it.
    val readyToExcavate = n.status == NestStatus.HATCHED ||
        n.status == NestStatus.EXCAVATED ||
        nestDay(n) > n.incubationDaysEst

    // Context-aware bottom "+" (B3): when the shell requests an add-update for THIS nest, open the dialog.
    LaunchedEffect(state.addUpdateFor) {
        if (state.addUpdateFor == n.id) {
            sheet = if (locked == null) DetailSheet.UPDATE else DetailSheet.LOCKED
            repo.clearAddUpdate()
        }
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        val canExcavateNow = state.profile.canExcavate && readyToExcavate && locked == null
        val hasExcavation = n.excavation != null
        TopBar(
            n.code,
            onBack = onBack,
            trailing = if (canExcavateNow || hasExcavation) {
                {
                    Box {
                        Box(
                            Modifier.size(34.dp).clip(RoundedCornerShape(11.dp)).background(c.surface)
                                .border(1.dp, c.line, RoundedCornerShape(11.dp)).clickable { showMenu = true },
                            contentAlignment = Alignment.Center,
                        ) { Text("⋮", color = c.deep, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold) }
                        DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                            if (canExcavateNow) {
                                DropdownMenuItem(
                                    text = { Text(s.excavation) },
                                    onClick = { showMenu = false; onExcavate() },
                                )
                            }
                            if (hasExcavation) {
                                DropdownMenuItem(
                                    text = { Text("📄 ${s.excReportBtn}") },
                                    onClick = {
                                        showMenu = false
                                        val (title, lines) = excavationReport(n, n.excavation!!, state.community, s, beach?.name ?: "")
                                        platformSharePdf("caretta_${n.code}", title, lines)
                                    },
                                )
                            }
                        }
                    }
                }
            } else {
                null
            },
        )

        // Hero header — sea→deep gradient with a big egg + Watch toggle.
        Box(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 15.dp)
                .height(120.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Brush.linearGradient(listOf(c.sea, c.deep))),
        ) {
            val cover = n.photos.firstOrNull()
            if (cover != null) {
                NestPhoto(cover, Modifier.fillMaxSize(), maxPx = 2048)
            } else {
                Text(
                    n.photos.firstOrNull()?.placeholder ?: "🥚",
                    fontSize = 56.sp,
                    modifier = Modifier.align(Alignment.Center),
                )
            }
            Pill(
                if (watching) s.watching else s.watch,
                fg = if (watching) c.deep else Color.White,
                bg = if (watching) c.sunlit else Color.Black.copy(alpha = 0.33f),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(10.dp)
                    .clip(CircleShape)
                    .clickable { repo.toggleWatch(n.id) },
            )
            // Share the photo (watermarked with the nest code · beach · date).
            n.photos.firstOrNull()?.localUri?.let { path ->
                Pill(
                    "↗",
                    fg = Color.White,
                    bg = Color.Black.copy(alpha = 0.33f),
                    modifier = Modifier
                        .align(Alignment.TopStart)
                        .padding(10.dp)
                        .clip(CircleShape)
                        .clickable {
                            LocalStore.locatePhoto(path)?.let {
                                platformShareImage(it, "${n.code} · ${beach?.name ?: ""} · ${fmtFoundDate(n, s)}")
                            }
                        },
                )
            }
        }

        Column(
            Modifier.padding(horizontal = 15.dp).padding(top = 12.dp, bottom = 22.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Title row: code + beach + found + status.
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(n.code, color = c.deep, fontSize = 22.sp, fontWeight = FontWeight.ExtraBold)
                    Text(
                        "${beach?.name ?: s.beachWord} · ${if (n.foundDateKnown) "${s.foundWord} " else ""}${fmtFoundDate(n, s)}" + if (locked == null) "  ✎" else "",
                        color = c.muted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(enabled = locked == null) { sheet = DetailSheet.DATE }
                            .padding(vertical = 2.dp),
                    )
                }
                StatusPill(n.status, s)
            }

            if (n.id in state.waiting.nests) NoticeBox(s.notSentYet, c.warn)
            remember(n, state.nests) { state.lookAlikes(n) }.take(MAX_LOOK_ALIKES).forEach {
                NoticeBox(lookAlikeText(it, state, s), c.muted)
            }

            if (n.awaitsShoreCheck) NoticeBox(s.shoreUnchecked, c.warn)

            // Unconfirmed banner (informational — a nest is confirmed by adding a photo/observation).
            // Only nag when there's genuinely no photo — a photographed nest (even without precise GPS)
            // shouldn't be told it "needs a photo".
            if (n.confidence == NestConfidence.UNCONFIRMED && n.photos.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(c.warn.copy(alpha = 0.16f))
                        .border(1.dp, c.warn.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(
                        s.needsConfirm,
                        color = c.warn,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }

            // Hatch window is open — the ~55-day wait is up; watch for emerging hatchlings.
            if ((n.status == NestStatus.INCUBATING || n.status == NestStatus.HATCHING) &&
                nestDay(n) >= n.incubationDaysEst - 3
            ) {
                Box(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                        .background(c.good.copy(alpha = 0.16f))
                        .border(1.dp, c.good.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                ) {
                    Text(s.hatchWindowOpen, color = c.good, fontSize = 12.5.sp, fontWeight = FontWeight.ExtraBold)
                }
            }

            // Who found this nest — tap through to their profile.
            Text(
                "🔎 ${s.foundByWord} ${n.foundBy} ›",
                color = c.sea,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                // The uid when the record carries one — display names collide (guardian names come
                // from a small vocabulary), and a name match would open the WRONG volunteer.
                modifier = Modifier.clickable { onOpenMember(n.foundByUserId ?: n.foundBy) },
            )

            // Where the nest is — tap to centre the in-app map on this exact spot.
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(c.surface)
                    .border(1.dp, c.line, RoundedCornerShape(14.dp))
                    .clickable {
                        repo.focusMap(n.point)
                        onOpenMap()
                    }
                    .padding(12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(c.sea.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center,
                ) { Text("📍", fontSize = 20.sp) }
                Column(Modifier.weight(1f)) {
                    Text(s.onMapWord, color = c.deep, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold)
                    Text(
                        "${beach?.name?.plus(" · ") ?: ""}${fmtCoord(n.point.lat)}, ${fmtCoord(n.point.lng)}",
                        color = c.muted, fontSize = 12.sp,
                    )
                }
                Text("›", color = c.muted, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
            }

            // Countdown + hatch window + predicted sex range + conditions.
            CarettaCard {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (n.foundDateKnown) CountdownRing(day = nestDay(n), total = n.incubationDaysEst, dayLabel = s.dayLabel)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            SectionLabel(s.hatchWindow)
                            Text(
                                hatchWindowLabel(n, s),
                                color = c.deep,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.ExtraBold,
                            )
                            if (n.predictedFemaleLow != null && n.predictedFemaleHigh != null) {
                                SexRangeBar(n.predictedFemaleLow!!, n.predictedFemaleHigh!!)
                                Text(
                                    s.predictedModel,
                                    color = c.muted,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                        }
                    }
                    // Conditions strip.
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        ConditionChip("${exposureEmoji(n.exposure)} ${exposureLabel(n.exposure, s)}")
                        n.airTempC?.let { ConditionChip("🌡️ ${it.toInt()}° ${s.airWord}") }
                        n.rainMm7d?.let { ConditionChip("🌧️ ${s.rain7d} · ${it.toInt()}mm") }
                    }
                }
            }

            // Timeline.
            SectionLabel(s.timeline)
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                n.updates.asReversed().forEach { u -> TimelineRow(u, n, s, onOpenMember) }
            }

            // ONE "add update" — photo + note + condition in a single entity (was 3 buttons).
            if (locked == null) {
                GhostButton(s.addUpdate, modifier = Modifier.fillMaxWidth()) { sheet = DetailSheet.UPDATE }
            } else {
                NoticeBox(locked, c.muted)
            }

            when (sheet) {
                DetailSheet.UPDATE -> AddUpdateDialog(s = s, onDismiss = { sheet = DetailSheet.NONE }) { body, cond, photoPath, date ->
                    repo.addUpdate(n.id, UpdateKind.OBSERVATION, body, cond, obsDate = date, photoPath = photoPath)
                }
                DetailSheet.DATE -> EditFoundDateDialog(n.foundDate, s, onDismiss = { sheet = DetailSheet.NONE }) { d ->
                    repo.setFoundDate(n.id, d)
                }
                DetailSheet.LOCKED -> PlatformChoiceDialog(
                    title = n.code,
                    message = locked,
                    actions = listOf(DialogAction(s.close, DialogStyle.CANCEL)),
                    onDismiss = { sheet = DetailSheet.NONE },
                )
                DetailSheet.NONE -> {}
            }

            // Excavation payoff — ONLY once the nest has hatched (or its window has passed). Never a
            // dig CTA on a live incubating nest. Then it's gated to experienced volunteers / leaders.
            // (readyToExcavate is hoisted above so the "⋮" menu shares it.)
            if (readyToExcavate && locked == null) {
                if (state.profile.canExcavate) {
                    PrimaryButton(s.excavation, onClick = onExcavate)
                } else {
                    CarettaCard {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("🔒", fontSize = 20.sp)
                            Column(Modifier.weight(1f)) {
                                Text(s.excavation, color = c.deep, fontSize = 14.sp, fontWeight = FontWeight.ExtraBold)
                                Text(
                                    s.excavationLockedSub,
                                    color = c.muted,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Medium,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** More than a few boxes would bury the nest itself. */
private const val MAX_LOOK_ALIKES = 3

private fun lookAlikeText(hit: LookAlike, state: AppState, s: AppStrings): String {
    val other = hit.nest
    val reason = (if (hit.sameNest) s.maybeSameNest else s.sameCodeElsewhere).replace("%s", other.code)
    val which = listOfNotNull(
        state.beach(other.beachId)?.name, distanceLabel(hit.distanceM), fmtFoundDate(other, s), other.foundBy,
    )
    return "$reason\n${which.joinToString(" · ")}"
}

/** One thing the volunteer should know about this nest. */
@Composable
private fun NoticeBox(text: String, color: Color) {
    Box(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(color.copy(alpha = 0.16f))
            .border(1.dp, color.copy(alpha = 0.5f), RoundedCornerShape(14.dp))
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Text(text, color = color, fontSize = 12.5.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ConditionChip(text: String) {
    val c = caretta
    Box(
        Modifier
            .clip(RoundedCornerShape(11.dp))
            .background(c.sand)
            .border(1.dp, c.line, RoundedCornerShape(11.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Text(text, color = c.ink, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
    }
}

/** Timeline meta line — the author name is tappable (→ their profile), followed by date/condition. */
@Composable
private fun AuthorMeta(author: String, authorKey: String, rest: String, onOpenMember: (String) -> Unit) {
    val c = caretta
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            author,
            color = c.sea,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.ExtraBold,
            modifier = Modifier.clickable { onOpenMember(authorKey) },
        )
        Text(rest, color = c.muted, fontSize = 10.5.sp, fontWeight = FontWeight.Bold)
    }
}

/** Format a lat/lng to ~5 decimals (~1 m) without String.format (unavailable in commonMain). */
private fun fmtCoord(v: Double): String {
    val scaled = (v * 100000).let { if (it < 0) (it - 0.5).toLong() else (it + 0.5).toLong() }
    val whole = scaled / 100000
    val frac = (if (scaled < 0) -scaled else scaled) % 100000
    return "$whole." + frac.toString().padStart(5, '0')
}

/** Localized body for an auto-generated timeline entry — derived from the nest so it stays in the
 *  current language even for data stored (in English) before this screen existed. User-typed
 *  observations/comments keep their own text. */
internal fun timelineBody(u: NestUpdate, n: Nest, s: AppStrings): String = when (u.kind) {
    UpdateKind.FOUND -> if (n.isNest) s.tlNestFound else s.tlFalseCrawl
    UpdateKind.EXCAVATED ->
        "${s.excavatedWord.replaceFirstChar { it.uppercase() }} · ${n.excavation?.hatchSuccessPct ?: 0}% ${s.tlHatchSuccess}"
    else -> u.body
}

@Composable
private fun TimelineRow(u: NestUpdate, n: Nest, s: AppStrings, onOpenMember: (String) -> Unit) {
    val c = caretta
    val body = timelineBody(u, n, s)
    val dot = dotColor(u)
    val isComment = u.kind == UpdateKind.COMMENT
    val dateStr = when {
        u.obsDate != null -> fmtDate(u.obsDate, s)
        u.kind == UpdateKind.FOUND && !n.foundDateKnown -> s.foundDateUnknown
        u.dateLabel.isBlank() || u.dateLabel == "Today" -> s.today
        else -> u.dateLabel
    }
    val metaRest = " · $dateStr${conditionSuffix(u, s)}"
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // rail dot
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(4.dp))
            Box(Modifier.size(11.dp).clip(CircleShape).background(dot).border(2.dp, c.surface, CircleShape))
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // Attached photo (builds the nest's photo history over time).
            u.photo?.let { shot ->
                NestPhoto(
                    shot,
                    Modifier.fillMaxWidth().height(150.dp).clip(RoundedCornerShape(13.dp)),
                    hideWhenMissing = true,
                )
            }
            if (isComment) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(13.dp))
                        .background(c.sand)
                        .border(1.dp, c.line, RoundedCornerShape(13.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("“$body”", color = c.ink, fontSize = 13.sp, fontStyle = FontStyle.Italic)
                        AuthorMeta(u.author, u.authorUserId ?: u.author, metaRest, onOpenMember)
                    }
                }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    if (body.isNotBlank()) {
                        Text(body, color = c.ink, fontSize = 13.5.sp, fontWeight = FontWeight.Bold)
                    }
                    AuthorMeta(u.author, u.authorUserId ?: u.author, metaRest, onOpenMember)
                }
            }
        }
    }
}

/** " · ⚠ predated" style suffix for notable observation conditions (OK stays clean). */
private fun conditionSuffix(u: NestUpdate, s: AppStrings): String = when (u.condition) {
    null, ObsCondition.OK, ObsCondition.OTHER -> ""
    ObsCondition.HATCHING -> " · 🐣 ${s.condHatching.lowercase()}"
    ObsCondition.HATCHED -> " · 🐢 ${s.condHatched.lowercase()}"
    ObsCondition.DISTURBED -> " · ⚠ ${s.condDisturbed.lowercase()}"
    ObsCondition.PREDATED -> " · ⚠ ${s.condPredated.lowercase()}"
    ObsCondition.WASHED_OVER -> " · 🌊 ${s.condWashed.lowercase()}"
    ObsCondition.POACHED -> " · 🚫 ${s.condPoached.lowercase()}"
    ObsCondition.RELOCATED -> " · ➡"
}

// --- helpers -------------------------------------------------------------

internal fun fmtDate(d: LocalDate, s: AppStrings): String = "${s.months[d.month.ordinal]} ${d.dayOfMonth}"

internal fun fmtFoundDate(n: Nest, s: AppStrings): String =
    if (n.foundDateKnown) fmtDate(n.foundDate, s) else s.foundDateUnknown

private fun hatchWindowLabel(n: Nest, s: AppStrings): String {
    if (n.incubationDaysEst <= 0) return "—"
    if (!n.foundDateKnown) return "~${n.incubationDaysEst}d · ${s.foundDateUnknown}"
    val start = n.foundDate.plus(DatePeriod(days = (n.incubationDaysEst - 3).coerceAtLeast(0)))
    val end = n.foundDate.plus(DatePeriod(days = n.incubationDaysEst + 4))
    return "~${n.incubationDaysEst}d · ${fmtDate(start, s)}–${fmtDate(end, s)}"
}

private fun exposureEmoji(e: SunExposure?): String = when (e) {
    SunExposure.FULL_SUN -> "☀️"
    SunExposure.PARTIAL -> "⛅"
    SunExposure.SHADE -> "🌴"
    null -> "🌡️"
}

private fun exposureLabel(e: SunExposure?, s: AppStrings): String = when (e) {
    SunExposure.FULL_SUN -> s.exFullSun
    SunExposure.PARTIAL -> s.exPartial
    SunExposure.SHADE -> s.exShade
    null -> s.exUnknown
}

@Composable
private fun dotColor(u: NestUpdate): Color {
    val c = caretta
    return when (u.kind) {
        UpdateKind.HATCHED -> c.good
        UpdateKind.COMMENT -> c.muted
        UpdateKind.FOUND -> c.sea
        UpdateKind.RELOCATED -> c.warn
        UpdateKind.EXCAVATED -> c.good
        UpdateKind.STATUS_CHANGE -> statusColor(u.newStatus, c.sea)
        UpdateKind.OBSERVATION -> when (u.condition) {
            ObsCondition.OK, ObsCondition.HATCHED, ObsCondition.HATCHING -> c.good
            ObsCondition.PREDATED, ObsCondition.WASHED_OVER, ObsCondition.POACHED -> c.risk
            ObsCondition.DISTURBED -> c.warn
            else -> c.sea
        }
    }
}

@Composable
private fun statusColor(status: NestStatus?, fallback: Color): Color {
    val c = caretta
    return when (status) {
        NestStatus.HATCHED, NestStatus.EXCAVATED -> c.good
        NestStatus.HATCHING -> c.warn
        NestStatus.PREDATED, NestStatus.WASHED_OVER, NestStatus.POACHED -> c.risk
        NestStatus.LOST, NestStatus.FALSE_CRAWL -> c.muted
        else -> fallback
    }
}

// --- add-update / back-date dialogs --------------------------------------

/** Which dialog is open on the nest detail. LOCKED says why there is no add-update. */
private enum class DetailSheet { NONE, UPDATE, DATE, LOCKED }

@Composable
private fun AddUpdateDialog(
    s: AppStrings,
    onDismiss: () -> Unit,
    onSave: suspend (body: String, condition: ObsCondition?, photoPath: String?, obsDate: LocalDate) -> SaveOutcome,
) {
    val c = caretta
    val form = rememberFormSave()
    // Not while a save is running: its answer would have nowhere to appear.
    val close = { if (!form.locked) onDismiss() }
    var body by remember { mutableStateOf("") }
    var condition by remember { mutableStateOf(ObsCondition.OK) }
    var photo by remember { mutableStateOf<PickedPhoto?>(null) }
    val pick = rememberGalleryPicker { picked -> if (picked != null) photo = picked }
    // An old gallery photo back-dates the update via its EXIF (capped a month); a live note = today.
    val obsDate = photo?.exifEpochMillis?.let { millis ->
        localDateOf(millis).coerceIn(today().minus(DatePeriod(days = MAX_BACKDATE_DAYS)), today())
    } ?: today()
    Dialog(onDismissRequest = close) {
        Surface(shape = RoundedCornerShape(20.dp), color = c.surface) {
            // Scrolls: with a photo and the failure message, Save would not fit on a small phone.
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(s.addUpdate, color = c.deep, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold)
                // Photo (optional) — one add-update entity: a photo, a note, and/or a status change.
                val p = photo
                if (p != null) {
                    LocalPhoto(
                        p.path,
                        Modifier.fillMaxWidth().height(160.dp).clip(RoundedCornerShape(13.dp)).clickable { pick() },
                    )
                } else {
                    GhostButton(s.addPhoto, modifier = Modifier.fillMaxWidth()) { pick() }
                }
                OutlinedTextField(
                    value = body,
                    onValueChange = { body = it },
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text(s.whatObserved) },
                    minLines = 2,
                )
                SectionLabel(s.condition)
                ConditionPicker(condition, s) { condition = it }
                SaveFailure(form, s)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = close, modifier = Modifier.weight(1f)) { Text(s.cancel, color = c.muted) }
                    // A status change alone (e.g. "hatched") is enough to save — no note/photo required,
                    // so witnessing a hatch is one tap: pick the condition → Save.
                    PrimaryButton(
                        s.save,
                        modifier = Modifier.weight(1f),
                        enabled = !form.locked &&
                            (body.isNotBlank() || photo != null || condition != ObsCondition.OK),
                    ) {
                        form.run(onDismiss) { onSave(body.trim(), condition, photo?.path, obsDate) }
                    }
                }
            }
        }
    }
}

@Composable
private fun EditFoundDateDialog(
    initial: LocalDate,
    s: AppStrings,
    onDismiss: () -> Unit,
    onSave: suspend (LocalDate) -> SaveOutcome,
) {
    val c = caretta
    val form = rememberFormSave()
    val close = { if (!form.locked) onDismiss() }
    var date by remember { mutableStateOf(initial) }
    Dialog(onDismissRequest = close) {
        Surface(shape = RoundedCornerShape(20.dp), color = c.surface) {
            Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(s.nestFoundDate, color = c.deep, fontSize = 17.sp, fontWeight = FontWeight.ExtraBold)
                Text(
                    s.backDateHelp,
                    color = c.muted, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                )
                DateStepper(date, s) { date = it }
                SaveFailure(form, s)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = close, modifier = Modifier.weight(1f)) { Text(s.cancel, color = c.muted) }
                    PrimaryButton(s.save, modifier = Modifier.weight(1f), enabled = !form.locked) {
                        form.run(onDismiss) { onSave(date) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ConditionPicker(selected: ObsCondition, s: AppStrings, onSelect: (ObsCondition) -> Unit) {
    val opts = listOf(
        ObsCondition.OK to s.condOk,
        ObsCondition.HATCHING to s.condHatching,
        ObsCondition.HATCHED to s.condHatched,
        ObsCondition.DISTURBED to s.condDisturbed,
        ObsCondition.PREDATED to s.condPredated,
        ObsCondition.WASHED_OVER to s.condWashed,
    )
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        opts.forEach { (cond, label) -> SelectableChip(label, selected == cond) { onSelect(cond) } }
    }
}

@Composable
private fun SelectableChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val c = caretta
    Box(
        Modifier
            .clip(RoundedCornerShape(11.dp))
            .background(if (selected) c.sea else c.sand)
            .border(1.dp, if (selected) c.sea else c.line, RoundedCornerShape(11.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        Text(label, color = if (selected) Color.White else c.ink, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    }
}

/** Date picker with no platform dialog: −/+ day steppers clamped to [today-[MAX_BACKDATE_DAYS], today].
 *  "3 days ago" is three taps on −. Identical on iOS & Android. */
@Composable
private fun DateStepper(date: LocalDate, s: AppStrings, onChange: (LocalDate) -> Unit) {
    val minDate = today().minus(DatePeriod(days = MAX_BACKDATE_DAYS))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        StepButton("−", date > minDate) { onChange(date.minus(DatePeriod(days = 1))) }
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(fmtDate(date, s), color = caretta.deep, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold)
            Text(dayAgoLabel(date, s), color = caretta.muted, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
        StepButton("+", date < today()) { onChange(date.plus(DatePeriod(days = 1))) }
    }
}

@Composable
private fun StepButton(symbol: String, enabled: Boolean, onClick: () -> Unit) {
    val c = caretta
    Box(
        Modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(if (enabled) c.sand else c.sand.copy(alpha = 0.5f))
            .border(1.dp, c.line, CircleShape)
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(symbol, color = if (enabled) c.deep else c.muted, fontSize = 20.sp, fontWeight = FontWeight.ExtraBold)
    }
}

private fun dayAgoLabel(date: LocalDate, s: AppStrings): String = when (val d = date.daysUntil(today())) {
    0 -> s.today
    1 -> s.yesterday
    else -> s.daysAgo.replace("%d", d.toString())
}
