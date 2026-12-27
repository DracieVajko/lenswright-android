package eu.dracievajko.lenswright

import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import com.google.android.material.textfield.TextInputLayout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Search a site for a repository, then pick one of the models in it. */
class ModelFinder(
    private val app: MainActivity,
    private val title: String,
    private val site: ModelSources.Site,
    private val picked: (ModelBundle) -> Unit,
) {
    private val view = app.layoutInflater.inflate(R.layout.dialog_find_model, null)
    private val layout: TextInputLayout = view.findViewById(R.id.findModelLayout)
    private val field: EditText = view.findViewById(R.id.findModelText)
    private val status: TextView = view.findViewById(R.id.findModelStatus)
    private val list: LinearLayout = view.findViewById(R.id.findModelList)
    private lateinit var dialog: AlertDialog
    private var job: Job? = null
    private var words = ""
    /** Null while repositories are shown; otherwise the field filters these. */
    private var models: List<ModelBundle>? = null

    fun show() {
        dialog = app.dialog(title).setView(view)
            .setPositiveButton(R.string.action_search, null)
            .setNegativeButton(R.string.action_cancel, null)
            .setNeutralButton(R.string.action_back, null)
            .setOnDismissListener { job?.cancel() }
            .create()
        dialog.setOnShowListener {
            button(AlertDialog.BUTTON_POSITIVE).setOnClickListener { search() }
            button(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { field.setText(words); search() }
            showButtons()
        }
        field.setOnEditorActionListener { _, action, _ ->
            (action == EditorInfo.IME_ACTION_SEARCH).also { if (it && models == null) search() }
        }
        field.doAfterTextChanged { if (models != null) showModels() }
        dialog.show()
    }

    private fun button(which: Int) = dialog.getButton(which)

    private fun showButtons() {
        button(AlertDialog.BUTTON_POSITIVE).isVisible = models == null
        button(AlertDialog.BUTTON_NEUTRAL).isVisible = models != null
        layout.hint = app.getString(if (models == null) R.string.find_words else R.string.find_filter)
    }

    private fun search() {
        words = field.text.toString().trim()
        models = null
        showButtons()
        if (words.isEmpty()) return
        // The keyboard would cover the results.
        WindowCompat.getInsetsController(dialog.window ?: return, field).hide(WindowInsetsCompat.Type.ime())
        load({ ModelSources.search(site, words) }) { repos ->
            status.setText(if (repos.isEmpty()) R.string.find_nothing else R.string.find_repo)
            for (repo in repos) {
                val sign = if (site == ModelSources.Site.GITHUB) "★" else "↓"
                val count = if (repo.popularity > 0) "\n$sign ${Format.count(repo.popularity)}" else ""
                row(repo.id + count) { openRepo(repo) }
            }
        }
    }

    private fun openRepo(repo: ModelSources.Repo) = load({ ModelSources.choices(repo) }) { found ->
        models = found
        showButtons()
        field.setText("")
        showModels()
    }

    private fun showModels() {
        val all = models ?: return
        val filter = field.text.toString().trim()
        val shown = all.filter { filter.isEmpty() || it.name.contains(filter, true) }
        list.removeAllViews()
        status.setText(if (all.isEmpty()) R.string.find_no_files else if (shown.isEmpty()) R.string.find_nothing else R.string.find_file)
        for (model in shown.take(MAX_ROWS)) row("${model.name}\n${Format.size(model.size)}") { dialog.dismiss(); picked(model) }
    }

    private fun row(text: String, click: () -> Unit) {
        val row = app.layoutInflater.inflate(R.layout.item_text_row, list, false) as TextView
        row.text = text
        row.setOnClickListener { click() }
        list.addView(row)
    }

    private fun <T> load(work: () -> T, done: (T) -> Unit) {
        job?.cancel()
        list.removeAllViews()
        status.setText(R.string.find_searching)
        job = app.lifecycleScope.launch {
            try {
                done(withContext(Dispatchers.IO) { work() })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status.text = app.getString(R.string.error_with_reason, e.message.orEmpty())
            }
        }
    }

    private companion object {
        const val MAX_ROWS = 80
    }
}
