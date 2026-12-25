package com.carettafriends.data

import com.carettafriends.domain.AppState
import com.carettafriends.domain.Beach
import com.carettafriends.domain.GeoPoint
import com.carettafriends.domain.PendingPhoto
import com.carettafriends.domain.beachAt
import com.carettafriends.domain.nearestBeach
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus

/**
 * The part of the new-find form that its photo fills in.
 *
 * Every photo, from the camera or from the gallery, comes in through [withPhoto]. It takes the place
 * of the one before it together with everything that one had filled in, so a picture can't be saved
 * at another picture's place or date. Only what the volunteer chose by hand stays.
 */
data class FindDraft(
    val beach: Beach,
    val photo: PendingPhoto? = null,
    /** Null: the photo doesn't say when, and the volunteer hasn't either. */
    val foundDate: LocalDate? = today(),
    val beachPicked: Boolean = false,
    private val datePicked: Boolean = false,
    /** The phone is still finding out where the photo was taken. Saved now, the nest would lie at the
     *  beach centre for good, so Save waits: a matter of seconds. */
    val locating: Boolean = false,
) {
    /** [locating]: if it has no place, one is being looked for and comes with [withPlaceOf]. */
    fun withPhoto(new: PendingPhoto, state: AppState, locating: Boolean = false): FindDraft = copy(
        photo = new,
        locating = locating && new.fix == null,
        beach = if (beachPicked) beach else state.beachFor(new.fix),
        foundDate = if (datePicked) foundDate else dateOf(new),
    )

    /** The place of a photo that came without one, or that none was found, unless another photo has
     *  replaced it meanwhile. */
    fun withPlaceOf(located: PendingPhoto, state: AppState): FindDraft =
        if (photo?.path == located.path) withPhoto(located, state) else this

    fun withBeach(picked: Beach) = copy(beach = picked, beachPicked = true)

    fun withDate(picked: LocalDate) = copy(foundDate = picked, datePicked = true)
}

/** An empty form, or one opened with the photo that is waiting. */
fun newFindDraft(photo: PendingPhoto?, state: AppState): FindDraft =
    FindDraft(state.beachFor(null)).let { if (photo == null) it else it.withPhoto(photo, state) }

/** The beach a photo was taken ON, before the one whose centre happens to be nearest: neighbouring
 *  beaches here share a shoreline. Without a position, the volunteer's own beach. */
private fun AppState.beachFor(fix: GeoPoint?): Beach =
    fix?.let { beachAt(it, beaches)?.first ?: nearestBeach(it, beaches)?.first }
        ?: beaches.firstOrNull { it.id == profile.homeBeachId }
        ?: beaches.first()

/** The day it was taken, if the photo says so and a find may be dated that far back. */
private fun dateOf(photo: PendingPhoto): LocalDate? =
    photo.takenMillis?.let { localDateOf(it) }
        ?.takeIf { it in today().minus(DatePeriod(days = MAX_BACKDATE_DAYS))..today() }
