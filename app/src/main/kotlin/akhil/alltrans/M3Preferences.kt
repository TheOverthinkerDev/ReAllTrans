package akhil.alltrans

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Rect
import android.graphics.drawable.Drawable
import android.graphics.drawable.RippleDrawable
import android.os.Bundle
import android.text.InputType
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.annotation.AttrRes
import androidx.appcompat.content.res.AppCompatResources
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceScreen
import androidx.preference.PreferenceViewHolder
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.shape.MaterialShapeDrawable
import com.google.android.material.shape.ShapeAppearanceModel
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * Material 3 look for the AndroidX Preference screens:
 *  - rows between two headings form one rounded group (large outer corners,
 *    small inner ones, 2dp gaps), like current Android settings;
 *  - list and text preferences open Material 3 dialogs.
 * Preferences, keys and stored values are unchanged.
 */
abstract class M3PreferenceFragment : PreferenceFragmentCompat() {

    override fun onCreateAdapter(preferenceScreen: PreferenceScreen): RecyclerView.Adapter<*> =
        GroupedPreferenceAdapter(preferenceScreen)

    override fun onCreateRecyclerView(inflater: LayoutInflater, parent: ViewGroup, savedInstanceState: Bundle?): RecyclerView {
        val list = super.onCreateRecyclerView(inflater, parent, savedInstanceState)
        list.addItemDecoration(GroupSpacing(list.context))
        list.clipToPadding = false
        list.isVerticalScrollBarEnabled = false
        list.setPadding(0, 0, 0, dp(list.context, 24))
        return list
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setDivider(null) // groups are separated by space, not lines
    }

    @Suppress("DEPRECATION")
    override fun onDisplayPreferenceDialog(preference: Preference) {
        when (preference) {
            is ListPreference -> showListDialog(preference)
            is EditTextPreference -> showEditTextDialog(preference)
            else -> super.onDisplayPreferenceDialog(preference)
        }
    }

    private fun showListDialog(pref: ListPreference) {
        val entries = pref.entries ?: return
        val values = pref.entryValues ?: return
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(pref.dialogTitle ?: pref.title)
            .setSingleChoiceItems(entries, pref.findIndexOfValue(pref.value)) { dialog, which ->
                val value = values[which].toString()
                // Same contract as ListPreferenceDialogFragmentCompat.
                if (pref.callChangeListener(value)) pref.value = value
                dialog.dismiss()
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun showEditTextDialog(pref: EditTextPreference) {
        val context = requireContext()
        val numeric = pref.key in NUMERIC_KEYS
        val body = LayoutInflater.from(context).inflate(R.layout.dialog_edit_text, null)
        val layout = body.findViewById<TextInputLayout>(R.id.input_layout)
        val field = body.findViewById<TextInputEditText>(R.id.input).apply {
            setText(pref.text)
            inputType = if (numeric) InputType.TYPE_CLASS_NUMBER else InputType.TYPE_CLASS_TEXT
            setSelection(text?.length ?: 0)
        }
        if (numeric) layout.suffixText = "ms"
        MaterialAlertDialogBuilder(context)
            .setTitle(pref.dialogTitle ?: pref.title)
            .setView(body)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(android.R.string.ok) { _, _ ->
                val value = field.text?.toString().orEmpty()
                if (pref.callChangeListener(value)) pref.text = value
            }
            .show()
        field.requestFocus()
    }

    /** "%s ms · hint" summary for a delay field. */
    protected fun delaySummary(pref: EditTextPreference?, format: Int) {
        pref?.summaryProvider = Preference.SummaryProvider<EditTextPreference> { p ->
            getString(format, p.text?.takeIf { it.isNotBlank() } ?: "0")
        }
    }

    companion object {
        private val NUMERIC_KEYS = setOf("Delay", "DelayWebView")
    }
}

internal fun dp(context: Context, value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

internal fun themeColor(context: Context, @AttrRes attr: Int): Int =
    MaterialColors.getColor(context, attr, android.graphics.Color.GRAY)

/** Rounded fill with a ripple clipped to the same shape. */
internal fun roundedBackground(context: Context, fill: ColorStateList, top: Float, bottom: Float): Drawable {
    val shape = ShapeAppearanceModel.builder()
        .setTopLeftCornerSize(top).setTopRightCornerSize(top)
        .setBottomLeftCornerSize(bottom).setBottomRightCornerSize(bottom)
        .build()
    val content = MaterialShapeDrawable(shape).apply { fillColor = fill }
    val mask = MaterialShapeDrawable(shape).apply { fillColor = ColorStateList.valueOf(android.graphics.Color.WHITE) }
    val ripple = ColorStateList.valueOf(themeColor(context, androidx.appcompat.R.attr.colorControlHighlight))
    return RippleDrawable(ripple, content, mask)
}

/** Where a row sits in its group decides its corners and spacing. */
private enum class RowKind { HEADING, STANDALONE, ROW }

private fun kindOf(pref: Preference?): RowKind? = when (pref) {
    null -> null
    is PreferenceCategory -> RowKind.HEADING
    is MainSwitchPreference, is AppHeaderPreference -> RowKind.STANDALONE
    else -> RowKind.ROW
}

private class GroupedPreferenceAdapter(group: PreferenceGroup) : PreferenceGroupAdapter(group) {
    private val itemCountSafe get() = itemCount

    override fun onBindViewHolder(holder: PreferenceViewHolder, position: Int) {
        super.onBindViewHolder(holder, position)
        val pref = getItem(position)
        val context = holder.itemView.context
        when (kindOf(pref)) {
            RowKind.ROW -> {
                val first = kindOf(if (position > 0) getItem(position - 1) else null) != RowKind.ROW
                val last = kindOf(if (position < itemCountSafe - 1) getItem(position + 1) else null) != RowKind.ROW
                val big = dp(context, 20).toFloat()
                val small = dp(context, 4).toFloat()
                holder.itemView.background = roundedBackground(
                    context, AppCompatResources.getColorStateList(context, R.color.group_card),
                    if (first) big else small, if (last) big else small
                )
            }
            RowKind.STANDALONE -> if (pref is AppHeaderPreference) {
                val big = dp(context, 28).toFloat()
                holder.itemView.background = roundedBackground(
                    context, AppCompatResources.getColorStateList(context, R.color.group_card), big, big
                )
            }
            else -> Unit
        }
    }
}

/** Side margins for rows, 2dp gaps inside a group, room around stand-alone rows. */
private class GroupSpacing(context: Context) : RecyclerView.ItemDecoration() {
    private val side = dp(context, 16)
    private val gap = dp(context, 2)
    private val block = dp(context, 12)

    override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
        val adapter = parent.adapter as? PreferenceGroupAdapter ?: return
        val position = parent.getChildAdapterPosition(view)
        if (position == RecyclerView.NO_POSITION) return
        val kind = kindOf(adapter.getItem(position))
        val previous = kindOf(if (position > 0) adapter.getItem(position - 1) else null)
        when (kind) {
            RowKind.ROW -> {
                outRect.left = side; outRect.right = side
                outRect.top = when (previous) {
                    RowKind.ROW -> gap
                    RowKind.STANDALONE -> block
                    else -> 0
                }
            }
            RowKind.STANDALONE -> {
                outRect.left = side; outRect.right = side
                outRect.top = if (previous == null) dp(parent.context, 8) else block
            }
            else -> Unit
        }
    }
}

/**
 * The page's main on/off switch (master switch, "Translate this app"): a large
 * pill, filled with the primary container colour while on.
 */
class MainSwitchPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : LockableSwitchPreference(context, attrs) {
    init {
        layoutResource = R.layout.m3_preference_main_switch
        widgetLayoutResource = 0
    }

    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        val context = holder.itemView.context
        val on = isChecked
        val fill = themeColor(context, if (on) com.google.android.material.R.attr.colorPrimaryContainer
            else com.google.android.material.R.attr.colorSurfaceContainerHighest)
        val text = themeColor(context, if (on) com.google.android.material.R.attr.colorOnPrimaryContainer
            else com.google.android.material.R.attr.colorOnSurface)
        val radius = dp(context, 28).toFloat()
        holder.itemView.background = roundedBackground(context, ColorStateList.valueOf(fill), radius, radius)
        (holder.findViewById(android.R.id.title) as? TextView)?.setTextColor(text)
        (holder.findViewById(android.R.id.summary) as? TextView)?.apply {
            setTextColor(text)
            alpha = 0.8f
        }
    }
}

/**
 * Top of an app's page: icon, name, package, what is in effect (translation or
 * the app's built-in language), the LSPosed scope, and "Force stop & reopen".
 */
class AppHeaderPreference @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : Preference(context, attrs) {

    enum class Tone { GOOD, NEUTRAL, WARNING }

    data class Status(val text: CharSequence, val icon: Int, val tone: Tone, val onClick: (() -> Unit)? = null)

    var appIcon: Drawable? = null
    var appLabel: CharSequence? = null
    var packageName: String? = null
    var mode: Status? = null
        set(value) { field = value; notifyChanged() }
    var scope: Status? = null
        set(value) { field = value; notifyChanged() }
    var forceStopBusy = false
        set(value) { field = value; notifyChanged() }
    var onForceStop: (() -> Unit)? = null

    init {
        layoutResource = R.layout.pref_app_header
        isSelectable = false
        isPersistent = false
    }

    @SuppressLint("SetTextI18n")
    override fun onBindViewHolder(holder: PreferenceViewHolder) {
        super.onBindViewHolder(holder)
        (holder.findViewById(R.id.header_icon) as ImageView).setImageDrawable(appIcon)
        (holder.findViewById(R.id.header_label) as TextView).text = appLabel
        (holder.findViewById(R.id.header_package) as TextView).text = packageName
        bindChip(holder.findViewById(R.id.header_mode) as Chip, mode)
        bindChip(holder.findViewById(R.id.header_scope) as Chip, scope)
        (holder.findViewById(R.id.header_force_stop) as MaterialButton).apply {
            isEnabled = !forceStopBusy
            setOnClickListener { onForceStop?.invoke() }
        }
    }

    private fun bindChip(chip: Chip, status: Status?) {
        chip.visibility = if (status == null) View.GONE else View.VISIBLE
        status ?: return
        val context = chip.context
        val (container, content) = when (status.tone) {
            Tone.GOOD -> com.google.android.material.R.attr.colorPrimaryContainer to
                com.google.android.material.R.attr.colorOnPrimaryContainer
            Tone.NEUTRAL -> com.google.android.material.R.attr.colorSurfaceContainerHigh to
                com.google.android.material.R.attr.colorOnSurfaceVariant
            Tone.WARNING -> com.google.android.material.R.attr.colorErrorContainer to
                com.google.android.material.R.attr.colorOnErrorContainer
        }
        chip.text = status.text
        chip.setChipIconResource(status.icon)
        chip.chipBackgroundColor = ColorStateList.valueOf(themeColor(context, container))
        chip.chipStrokeWidth = 0f
        val fg = ColorStateList.valueOf(themeColor(context, content))
        chip.setTextColor(fg)
        chip.chipIconTint = fg
        chip.setOnClickListener(status.onClick?.let { action -> View.OnClickListener { action() } })
        chip.isClickable = status.onClick != null
    }
}
