package akhil.alltrans

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Bundle
import android.util.Log
import android.view.*
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.Filter
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.fragment.app.activityViewModels
import androidx.lifecycle.lifecycleScope
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.CircularProgressIndicator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.util.*

class AppListFragment : Fragment(), SearchableFragment {

    private var listview: ListView? = null
    private var loadingIndicator: CircularProgressIndicator? = null
    private var swipeRefresh: SwipeRefreshLayout? = null
    private var adapter: StableArrayAdapter? = null

    private val mainViewModel: MainViewModel by activityViewModels()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        Utils.debugLog("AppListFragment: onCreateView")
        return inflater.inflate(R.layout.apps_list, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        Utils.debugLog("AppListFragment: onViewCreated. Initial ViewModel query: '${mainViewModel.activeSearchQuery.value}'")
        loadingIndicator = view.findViewById(R.id.loading_indicator)
        listview = view.findViewById(R.id.AppsList)
        swipeRefresh = view.findViewById<SwipeRefreshLayout>(R.id.swipe_refresh)?.apply {
            setColorSchemeColors(MaterialColors.getColor(this, androidx.appcompat.R.attr.colorPrimary))
            setProgressBackgroundColorSchemeColor(
                MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh)
            )
            // Pull down: read the installed apps, the scope and every app's settings again.
            setOnRefreshListener { loadPackagesAndSetupAdapter(pulled = true) }
        }

        // Companion object property, can be accessed via class name
        AppListFragment.settings = requireActivity().getSharedPreferences("AllTransPref", Context.MODE_PRIVATE)

        listview?.choiceMode = ListView.CHOICE_MODE_MULTIPLE
        listview?.isFastScrollEnabled = false
        listview?.onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ ->
            val curApp = adapter?.getItem(position)
            if (curApp != null) {
                (activity as? MainActivity)?.searchView?.clearFocus()
                val localPreferenceFragment = LocalPreferenceFragment()
                localPreferenceFragment.applicationInfo = curApp
                parentFragmentManager.beginTransaction()
                    .replace(R.id.toReplace, localPreferenceFragment)
                    .addToBackStack(null)
                    .commit()
            } else {
                Log.e("AppListFragment", "Clicked item at position $position is null in adapter.")
            }
        }

        viewLifecycleOwner.lifecycleScope.launch {
            mainViewModel.activeSearchQuery.collectLatest { query ->
                Utils.debugLog("AppListFragment: Observed query from ViewModel: '$query'. Applying to adapter.")
                adapter?.filter?.filter(query)
            }
        }
        loadPackagesAndSetupAdapter()
    }

    override fun onResume() {
        super.onResume()
        Utils.debugLog("AppListFragment: onResume.")
        mainViewModel.updateCurrentFragmentType(MainViewModel.FragmentType.APPS)
        // Settings may have changed on an app's page: put every row in its group again.
        adapter?.resort()
    }

    override fun updateSearchQuery(query: String?) {
        Utils.debugLog("AppListFragment: updateSearchQuery (from SearchableFragment interface) called with: '$query'. ViewModel's query is '${mainViewModel.activeSearchQuery.value}'")
        // ViewModel is the source of truth, observer should handle it.
    }

    private fun loadPackagesAndSetupAdapter(pulled: Boolean = false) {
        val initialQueryFromViewModel = mainViewModel.activeSearchQuery.value
        Utils.debugLog("AppListFragment: loadPackagesAndSetupAdapter. Initial filter from ViewModel: '$initialQueryFromViewModel'")
        // A pull keeps the list on screen under the refresh spinner.
        if (!pulled) {
            loadingIndicator?.isVisible = true
            listview?.isVisible = false
        }

        // Capture a stable context before leaving the main thread. requireContext()
        // inside Dispatchers.IO can crash if the fragment is detached meanwhile.
        val appContext = requireContext().applicationContext
        val uiContext = requireContext()

        viewLifecycleOwner.lifecycleScope.launch(Dispatchers.Main) {
            val freshLoadedPackages = withContext(Dispatchers.IO) {
                Utils.debugLog("AppListFragment: Loading packages in IO thread...")
                val pm = appContext.packageManager
                val packages = getInstalledApplications(appContext)
                // Apps set up in AllTrans (translation, built-in language or own
                // settings) are ticked and stay on top.
                AppConfig.refreshScope()
                val configured = packages.map { it.packageName }.filter { pkg ->
                    // Built-in language changed elsewhere (follow it) or reset by Android (restore it).
                    if (AppConfig.mode(appContext, pkg) == AppConfig.Mode.BUILT_IN) {
                        val actual = SystemBridge.getLocales(appContext, pkg)
                        val declares = SystemBridge.appLocales(appContext, pkg).support == SystemBridge.LocaleSupport.SUPPORTED
                        AppConfig.reconcileBuiltIn(appContext, pkg, actual, declares)
                    }
                    AppConfig.mode(appContext, pkg) != AppConfig.Mode.NONE
                }.toHashSet()
                val labels = packages.associate { it.packageName to pm.getApplicationLabel(it).toString() }
                Utils.debugLog("AppListFragment: Loaded ${packages.size} packages in IO thread.")
                Triple(packages, configured, labels)
            }

            if (!isAdded || view == null) {
                Utils.debugLog("AppListFragment: Fragment view is gone; skipping adapter update.")
                return@launch
            }

            val (packages, configured, labels) = freshLoadedPackages
            Utils.debugLog("AppListFragment: Packages loaded, creating/updating adapter with ${packages.size} items.")
            val current = adapter
            if (current != null && listview?.adapter === current) {
                // Pulled: keep the adapter (and the scroll position), swap its data.
                current.setPackages(packages, configured, labels, mainViewModel.activeSearchQuery.value)
            } else {
                adapter = StableArrayAdapter(uiContext, packages, configured, labels)
                listview?.adapter = adapter
                // Rows appear once the (initial) filter has run on the sorted list.
                Utils.debugLog("AppListFragment: Applying initial ViewModel filter '$initialQueryFromViewModel' after new adapter set.")
                adapter?.filter?.filter(initialQueryFromViewModel)
            }

            listview?.isVisible = true
            loadingIndicator?.isVisible = false
            swipeRefresh?.isRefreshing = false
            Utils.debugLog("AppListFragment: loadPackagesAndSetupAdapter finished.")
        }
    }

    internal class ViewHolder {
        var section: TextView? = null
        var card: View? = null
        var textView: TextView? = null
        var textView2: TextView? = null
        var imageView: ImageView? = null
        var checkBox: CheckBox? = null
    }

    private inner class StableArrayAdapter(
        context: Context,
        initialPackages: List<ApplicationInfo>,
        configured: Set<String>,
        initialLabels: Map<String, String>
    ) : ArrayAdapter<ApplicationInfo>(context, R.layout.list_item, ArrayList<ApplicationInfo>()) {

        private val pm: PackageManager = context.packageManager
        private val inflater: LayoutInflater = LayoutInflater.from(context)
        private var labels: Map<String, String> = initialLabels
        // All apps, set-up ones first; the filter shows a subset in the same order.
        private var originalValues: List<ApplicationInfo> = sorted(initialPackages, configured)

        private fun label(app: ApplicationInfo): String =
            labels[app.packageName] ?: pm.getApplicationLabel(app).toString()

        private fun isSetUp(pkg: String): Boolean =
            AppConfig.mode(context, pkg) != AppConfig.Mode.NONE || AppConfig.isWaitingForScope(pkg)

        private fun sorted(apps: List<ApplicationInfo>, setUp: Set<String>): List<ApplicationInfo> {
            val locale = Locale.getDefault()
            return apps.sortedWith(
                compareBy<ApplicationInfo> { it.packageName !in setUp }
                    .thenBy { label(it).lowercase(locale) }
            )
        }

        /** New data from a reload (pull to refresh). */
        fun setPackages(apps: List<ApplicationInfo>, setUp: Set<String>, newLabels: Map<String, String>, query: String?) {
            labels = newLabels
            originalValues = sorted(apps, setUp)
            filter.filter(query)
        }

        /**
         * Moves rows to the group matching their current settings (ticked,
         * unticked, changed on the app's page). Without it a row keeps its old
         * place and the group headings repeat around it.
         */
        fun resort() {
            val setUp = originalValues.map { it.packageName }.filter { isSetUp(it) }.toHashSet()
            val resorted = sorted(originalValues, setUp)
            if (resorted == originalValues) {
                notifyDataSetChanged()
                return
            }
            originalValues = resorted
            filter.filter(mainViewModel.activeSearchQuery.value)
        }

        override fun getFilter(): Filter {
            return object : Filter() {
                override fun performFiltering(constraint: CharSequence?): FilterResults {
                    Utils.debugLog("StableArrayAdapter: performFiltering constraint: '$constraint', originalValues size: ${originalValues.size}")
                    val results = FilterResults()
                    val valuesToFilterFrom = ArrayList(originalValues) // Create a copy for filtering
                    val filterString = constraint?.toString()?.lowercase(Locale.getDefault())

                    if (filterString.isNullOrEmpty()) {
                        results.values = valuesToFilterFrom
                        results.count = valuesToFilterFrom.size
                    } else {
                        val filteredList = ArrayList<ApplicationInfo>() // Explicit type for clarity
                        for (appInfo in valuesToFilterFrom) {
                            val appName = label(appInfo).lowercase(Locale.getDefault())
                            val packageName = appInfo.packageName.lowercase(Locale.getDefault())
                            if (appName.contains(filterString) || packageName.contains(filterString)) {
                                filteredList.add(appInfo)
                            }
                        }
                        results.values = filteredList
                        results.count = filteredList.size
                    }
                    Utils.debugLog("StableArrayAdapter: performFiltering results count: ${results.count}")
                    return results
                }

                @Suppress("UNCHECKED_CAST")
                override fun publishResults(constraint: CharSequence?, results: FilterResults?) {
                    clear()
                    if (results?.values != null) {
                        try {
                            addAll(results.values as List<ApplicationInfo>)
                        } catch (e: ClassCastException) {
                            Log.e("AppListFragment", "Error casting filter results", e)
                            // Fallback to originalValues if constraint is empty, otherwise it might show an empty list on error
                            if (constraint.isNullOrEmpty()) addAll(ArrayList(originalValues))
                        }
                    } else if (constraint.isNullOrEmpty()) { // Ensure list is repopulated if results are null and constraint is empty
                        addAll(ArrayList(originalValues))
                    }
                    notifyDataSetChanged() // Ensure UI updates
                    Utils.debugLog("StableArrayAdapter: publishResults finished. Adapter count: $count")
                }
            }
        }
        private fun tintFor(mode: AppConfig.Mode): Int {
            if (mode == AppConfig.Mode.BUILT_IN) {
                // Clearly different from the translation tick: amber, tuned to the theme.
                return com.google.android.material.color.MaterialColors.harmonizeWithPrimary(context, 0xFFFFA000.toInt())
            }
            val attr = when (mode) {
                AppConfig.Mode.BUILT_IN -> com.google.android.material.R.attr.colorTertiary
                AppConfig.Mode.CONFIGURED -> com.google.android.material.R.attr.colorOutline
                AppConfig.Mode.TRANSLATION -> androidx.appcompat.R.attr.colorPrimary
                AppConfig.Mode.NONE -> com.google.android.material.R.attr.colorOnSurfaceVariant
            }
            return com.google.android.material.color.MaterialColors.getColor(context, attr, android.graphics.Color.GRAY)
        }

        /** Set-up apps first, then the rest: two rounded groups, each with a heading. */
        private fun inSetUpGroup(position: Int): Boolean? {
            if (position < 0 || position >= count) return null
            val pkg = getItem(position)?.packageName ?: return null
            return isSetUp(pkg)
        }

        private fun bindGroup(holder: ViewHolder, row: View, position: Int) {
            val group = inSetUpGroup(position)
            val first = position == 0 || inSetUpGroup(position - 1) != group
            val last = position == count - 1 || inSetUpGroup(position + 1) != group
            holder.section?.apply {
                visibility = if (first) View.VISIBLE else View.GONE
                setText(if (group == true) R.string.list_section_set_up else R.string.list_section_other)
            }
            row.setPadding(0, if (first) 0 else dp(context, 2), 0, 0)
            val big = dp(context, 20).toFloat()
            val small = dp(context, 4).toFloat()
            holder.card?.background = roundedBackground(
                context,
                androidx.appcompat.content.res.AppCompatResources.getColorStateList(context, R.color.group_card),
                if (first) big else small, if (last) big else small
            )
        }

        /** Package name, plus the built-in language or a missing-scope warning. */
        private fun statusLine(pkg: String): String {
            val parts = mutableListOf<String>()
            AppConfig.builtInLanguage(context, pkg)?.let {
                parts += context.getString(R.string.list_built_in_language, SystemBridge.shortName(it))
            }
            if (AppConfig.isWaitingForScope(pkg)) {
                parts += context.getString(R.string.list_waiting_scope)
            } else if (settings?.contains(pkg) == true && AppConfig.isInScope(pkg) == false) {
                parts += context.getString(R.string.list_not_in_scope)
            }
            parts += pkg
            return parts.joinToString(" · ")
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val currentView: View // Use val for the final assigned view
            val viewHolder: ViewHolder

            if (convertView == null) {
                currentView = inflater.inflate(R.layout.list_item, parent, false)
                viewHolder = ViewHolder()
                viewHolder.section = currentView.findViewById(R.id.section)
                viewHolder.card = currentView.findViewById(R.id.card)
                viewHolder.textView = currentView.findViewById(R.id.firstLine)
                viewHolder.textView2 = currentView.findViewById(R.id.secondLine)
                viewHolder.imageView = currentView.findViewById(R.id.icon)
                viewHolder.checkBox = currentView.findViewById(R.id.checkBox)
                currentView.tag = viewHolder
            } else {
                currentView = convertView
                viewHolder = currentView.tag as ViewHolder
            }

            val currentAppInfo = getItem(position)
            bindGroup(viewHolder, currentView, position)

            if (currentAppInfo != null) {
                val packageName = currentAppInfo.packageName ?: ""
                val label = label(currentAppInfo)
                val icon = pm.getApplicationIcon(currentAppInfo)

                viewHolder.textView?.text = label
                viewHolder.textView?.isSelected = true // for marquee
                viewHolder.textView2?.text = statusLine(packageName)
                viewHolder.textView2?.isSelected = true // for marquee
                viewHolder.imageView?.setImageDrawable(icon)

                viewHolder.checkBox?.tag = currentAppInfo // Store app info for the click listener
                val mode = AppConfig.mode(context, packageName)
                viewHolder.checkBox?.isChecked = mode != AppConfig.Mode.NONE || AppConfig.isWaitingForScope(packageName)
                viewHolder.checkBox?.buttonTintList = android.content.res.ColorStateList.valueOf(tintFor(mode))
                viewHolder.checkBox?.setOnClickListener { v ->
                    val checkBox = v as CheckBox
                    val appInfoFromTag = checkBox.tag as? ApplicationInfo ?: return@setOnClickListener
                    val pkgName = appInfoFromTag.packageName ?: return@setOnClickListener
                    // Use the row's context instead of requireActivity(); the
                    // fragment may already be detached when a late click lands.
                    val ctx = v.context
                    if (checkBox.isChecked) {
                        // Tick: translate this app once it is in the LSPosed scope. The
                        // row stays ticked ("waiting for approval") until the user
                        // approves; otherwise it unticks itself.
                        AppConfig.enableTranslation(ctx, pkgName) { resort() }
                        resort()
                    } else {
                        // Untick: forget the app (asks first, settings are deleted).
                        checkBox.isChecked = true
                        val label = label(appInfoFromTag)
                        com.google.android.material.dialog.MaterialAlertDialogBuilder(ctx)
                            .setTitle(label)
                            .setMessage(R.string.list_clear_confirm)
                            .setNegativeButton(android.R.string.cancel, null)
                            .setPositiveButton(android.R.string.ok) { _, _ ->
                                val appContext = ctx.applicationContext
                                Thread {
                                    AppConfig.clear(appContext, pkgName)
                                    android.os.Handler(android.os.Looper.getMainLooper()).post { resort() }
                                }.start()
                            }
                            .show()
                    }
                }
            } else {
                // Clear views if currentAppInfo is null (e.g. during filtering)
                viewHolder.textView?.text = ""
                viewHolder.textView2?.text = ""
                viewHolder.imageView?.setImageDrawable(null)
                viewHolder.checkBox?.tag = null
                viewHolder.checkBox?.isChecked = false
                viewHolder.checkBox?.setOnClickListener(null)
            }
            return currentView
        }
    }

    private fun getInstalledApplications(context: Context): MutableList<ApplicationInfo> {
        val pm = context.packageManager
        try {
            val launcherIntent = Intent(Intent.ACTION_MAIN).apply {
                addCategory(Intent.CATEGORY_LAUNCHER)
            }

            val launcherApps = pm.queryIntentActivities(launcherIntent, PackageManager.MATCH_ALL)
                .mapNotNull { it.activityInfo?.applicationInfo }
                .distinctBy { it.packageName }
                .toMutableList()

            if (launcherApps.isNotEmpty()) {
                return launcherApps
            }
        } catch (e: Exception) {
            Log.w("AppListFragment", "queryIntentActivities failed, trying getInstalledApplications.", e)
        }

        try {
            return pm.getInstalledApplications(PackageManager.GET_META_DATA)
                .toMutableList()
        } catch (e: Exception) {
            Log.w("AppListFragment", "getInstalledApplications failed, using fallback.", e)
        }

        // Fallback method
        val result: MutableList<ApplicationInfo> = ArrayList() // Explicit type for clarity
        var bufferedReader: BufferedReader? = null
        try {
            val process = Runtime.getRuntime().exec("pm list packages")
            bufferedReader = BufferedReader(InputStreamReader(process.inputStream))
            var line: String?
            while (bufferedReader.readLine().also { line = it } != null) {
                val currentLine = line // Use a val for the current line
                val packageName = currentLine?.substringAfter("package:", "")?.trim()
                if (!packageName.isNullOrEmpty()) {
                    try {
                        val applicationInfo = pm.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
                        result.add(applicationInfo)
                    } catch (e: PackageManager.NameNotFoundException) {
                        // Ignored: package listed but not found, could be uninstalling
                    } catch (e: Exception) {
                        Log.e("AppListFragment", "Error getting app info during fallback for $packageName", e)
                    }
                }
            }
            process.waitFor() // Wait for the process to complete
        } catch (e: Throwable) { // Catch Throwable for broader error handling including InterruptedException
            Log.e("AppListFragment", "Error during fallback getInstalledApplications with 'pm list packages'", e)
        } finally {
            try {
                bufferedReader?.close()
            } catch (e: IOException) {
                // Ignored
            }
        }
        Log.i("AppListFragment", "Fallback 'pm list packages' loaded ${result.size} packages.")
        return result
    }

    companion object {
        // settings is accessed and potentially modified by multiple instances if not careful,
        // but here it's likely a single AppListFragment. It's being assigned in onViewCreated.
        // Making it truly static and initialized once might be better if it's meant to be a singleton preference access.
        // However, for fragment-specific preferences that are re-read, this is okay.
        // For "AllTransPref", it's a global preference, so a static field is fine.
        var settings: SharedPreferences? = null
    }
}
