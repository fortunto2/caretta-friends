package com.carettafriends.data

import com.carettafriends.domain.Beach
import com.carettafriends.domain.PendingPhoto
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.TimeZone
import kotlinx.datetime.atStartOfDayIn
import kotlinx.datetime.minus
import kotlin.test.Test
import kotlin.test.assertEquals

/** What a photo fills in on the new-find form, and what happens to it when the photo is replaced. */
class FindDraftTest {
    private val east = TEST_POINT.copy(lng = TEST_POINT.lng + 0.2)
    private val home = Beach("home", "c", "Home", "", TEST_POINT.copy(lat = TEST_POINT.lat + 1.0))
    private val state = installedState().let {
        it.copy(
            beaches = listOf(home, Beach("a", "c", "A", "", TEST_POINT), Beach("b", "c", "B", "", east)),
            profile = it.profile.copy(homeBeachId = "home"),
        )
    }
    private val lastWeek = today().minus(DatePeriod(days = 7))
    private val fromGallery = PendingPhoto("/gallery.jpg", TEST_POINT.lat, TEST_POINT.lng, "md5:gallery", lastWeek.millis())
    private val fromCamera = PendingPhoto("/camera.jpg", east.lat, east.lng, null, today().millis())

    private fun kotlinx.datetime.LocalDate.millis() =
        atStartOfDayIn(TimeZone.currentSystemDefault()).toEpochMilliseconds() + 3_600_000

    @Test
    fun a_new_photo_replaces_the_old_one_and_all_that_came_from_it() {
        val first = newFindDraft(null, state).withPhoto(fromGallery, state)
        assertEquals(listOf("a", lastWeek), listOf(first.beach.id, first.foundDate))

        val second = first.withPhoto(fromCamera, state)
        assertEquals(fromCamera, second.photo)
        assertEquals(listOf("b", today()), listOf(second.beach.id, second.foundDate))

        val third = first.withPhoto(fromCamera.copy(lat = null, lng = null), state)
        assertEquals(null, third.photo?.fix)
        assertEquals("home", third.beach.id, "the beach of a photo that is gone was kept")
    }

    /** Neither the phone's position nor today: whoever reads the record would take it for the photo's. */
    @Test
    fun a_photo_that_does_not_say_leaves_place_and_date_unknown() {
        val silent = newFindDraft(null, state).withPhoto(PendingPhoto("/chat.jpg", null, null), state)
        assertEquals(null, silent.photo?.fix)
        assertEquals(null, silent.foundDate)
        val old = fromGallery.copy(takenMillis = today().minus(DatePeriod(days = MAX_BACKDATE_DAYS + 20)).millis())
        assertEquals(null, silent.withPhoto(old, state).foundDate, "last season's photo passes for a new find")

        assertEquals(today(), silent.withDate(today()).foundDate, "the volunteer may know")
        assertEquals(today(), newFindDraft(null, state).foundDate, "a find without a photo is made now")
    }

    @Test
    fun a_place_found_late_goes_to_its_own_photo_only() {
        val unplaced = fromCamera.copy(lat = null, lng = null)
        val waiting = newFindDraft(null, state).withPhoto(unplaced, state)
        assertEquals("b", waiting.withPlaceOf(fromCamera, state).beach.id)
        assertEquals(fromCamera, waiting.withPlaceOf(fromCamera, state).photo)

        val replaced = waiting.withPhoto(fromGallery, state)
        assertEquals(replaced, replaced.withPlaceOf(fromCamera, state), "the photo taken back came again")
    }

    /** Save waits as long as this says so: it must end, whatever comes. */
    @Test
    fun the_place_is_looked_for_until_it_is_found_or_not_or_another_photo_comes() {
        val unplaced = fromCamera.copy(lat = null, lng = null)
        val waiting = newFindDraft(null, state).withPhoto(unplaced, state, locating = true)
        assertEquals(true, waiting.locating)
        assertEquals(false, waiting.withPlaceOf(fromCamera, state).locating)
        assertEquals(false, waiting.withPlaceOf(unplaced, state).locating, "no place was found, and Save waits for ever")
        assertEquals(false, waiting.withPhoto(fromGallery, state).locating)
        assertEquals(false, newFindDraft(null, state).withPhoto(fromCamera, state, locating = true).locating)
    }

    @Test
    fun what_the_volunteer_chose_by_hand_survives_another_photo() {
        val chosen = newFindDraft(fromGallery, state).withBeach(home).withDate(today()).withPhoto(fromGallery, state)
        assertEquals(listOf("home", today()), listOf(chosen.beach.id, chosen.foundDate))
    }
}
