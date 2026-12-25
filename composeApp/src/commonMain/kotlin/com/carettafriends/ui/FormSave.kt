package com.carettafriends.ui

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.carettafriends.content.AppStrings
import com.carettafriends.data.SaveOutcome
import com.carettafriends.domain.AppState
import com.carettafriends.domain.Nest
import com.carettafriends.ui.theme.caretta
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The Save button of a form: the form closes only once the record is on disk. Otherwise it stays
 * exactly as it is and [SaveFailure] says why.
 */
class FormSave(private val scope: CoroutineScope) {
    /** A write is under way or has succeeded: a second tap, even while the form is sliding away,
     *  must not record the same thing twice. */
    var locked by mutableStateOf(false)
        private set

    /** Why the last attempt didn't work, or null. */
    var failure by mutableStateOf<SaveOutcome?>(null)
        private set

    fun run(close: () -> Unit, write: suspend () -> SaveOutcome) {
        if (locked) return
        locked = true
        failure = null
        scope.launch {
            val outcome = write()
            if (outcome == SaveOutcome.SAVED) {
                close()
            } else {
                failure = outcome
                locked = false
            }
        }
    }

    /** [run] for a new record: [write] returns its id, or null if the phone couldn't store it. */
    fun runNew(close: (String) -> Unit, write: suspend () -> String?) {
        var id: String? = null
        run({ id?.let(close) }) {
            id = write()
            if (id != null) SaveOutcome.SAVED else SaveOutcome.NOT_WRITTEN
        }
    }
}

@Composable
fun rememberFormSave(): FormSave {
    val scope = rememberCoroutineScope()
    return remember { FormSave(scope) }
}

/** What to tell the volunteer about a save that didn't work, or null if there is nothing to say. */
fun saveFailureText(failure: SaveOutcome?, s: AppStrings): String? = when (failure) {
    null, SaveOutcome.SAVED -> null
    SaveOutcome.NOT_WRITTEN -> s.saveFailed
    SaveOutcome.NEST_GONE -> s.saveNestGone
    SaveOutcome.NOT_YOURS -> s.saveNotYours
}

/** Why nothing can be added to this nest, or null if it can. Shown before anybody starts typing. */
fun nestLockedText(nest: Nest, state: AppState, s: AppStrings): String? =
    if (state.canEdit(nest)) null else s.nestLocked.replace("%s", nest.foundBy)

/** Goes right above the Save button, so the answer appears where the volunteer just tapped. */
@Composable
fun SaveFailure(form: FormSave, s: AppStrings) {
    saveFailureText(form.failure, s)?.let {
        Text(it, color = caretta.risk, fontSize = 13.sp, fontWeight = FontWeight.Bold)
    }
}

/** What the nest screen says while the others can't see what is recorded here; null once they can. */
fun notSharedText(nest: Nest, state: AppState, s: AppStrings): String? = when {
    nest.id !in state.waiting.nests -> null
    state.isRefused(nest) -> s.notAccepted
    else -> s.notSentYet
}
