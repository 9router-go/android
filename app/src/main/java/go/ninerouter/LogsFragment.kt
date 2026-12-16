package go.ninerouter.app
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.view.LayoutInflater
import android.view.Menu
import android.view.MenuInflater
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.widget.addTextChangedListener
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayoutMediator
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import java.io.IOException
/**
 * Shows the two logs side by side, one tab each.
 *
 * This exists because the gateway's own output is the only diagnosis that is
 * always available: when a request fails and the dashboard gives no reason, the
 * line the gateway wrote about it is the answer. Today that file is reachable
 * only over `adb run-as`, which means the operator cannot read the log of a
 * gateway they are trying to fix on the same phone.
 *
 * Two logs, not one. The gateway writes `gateway.log` through the JVM's own
 * redirect; the app writes `app.log` through [AppLog]. They answer different
 * questions - "why did that request fail" against "why did the app fail to
 * reach the gateway" - and mixing them in one list means an operator reading
 * the gateway's failure also reads a hundred lines of the app's own housekeeping.
 * [LogTab] names which file a page reads, and everything else here is written
 * against that enum rather than against the file, so a third log is a new enum
 * entry and nothing else.
 *
 * Each page reads off the main thread and in full on each refresh, which is
 * bounded by [LogReader]: the read is capped at the last 128 KiB, so a phone
 * pays for one small read rather than a scan of a file that grows without
 * limit. Auto-refresh is deliberately absent - a poll here would be a background
 * wake on a device whose gateway is usually idle.
 *
 * Four actions live in the host's app bar rather than in the page. Export and
 * share are what the log is *for*: a line an operator cannot get out of the
 * phone is a line that only helps the person holding the phone, and the person
 * holding the phone is the one who already read it. Clear is the destructive
 * one, so it is the last item in the menu and it confirms first - see
 * [confirmClear]. All four act on the tab the operator is looking at, because
 * a clear that emptied the other file would be a surprise.
 *
 * The app bar belongs to the host now, so the menu is contributed from here
 * with the fragment menu API: it appears while this fragment is the one
 * showing and disappears with it, which is the same visibility the activity's
 * own toolbar used to get by being created with it.
 */
class LogsFragment : Fragment() {
    /** The main-thread hop every filesystem result comes back on. */
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var tabs: TabLayout
    private lateinit var pager: ViewPager2
    private lateinit var adapter: LogPagerAdapter
    private lateinit var levelGroup: ChipGroup
    private lateinit var searchInput: TextInputEditText
    /**
     * The terminal card's filename strip, showing which log the visible page
     * reads. Set from the tab listener so a swipe and a tap update it
     * together with the pager.
     */
    private var terminalFilename: TextView? = null
    /**
     * The filter state, held by the fragment rather than by a page.
     *
     * The pager destroys and rebuilds its pages as it is swiped, so a filter
     * kept on a page would be lost by the swipe that looks like nothing. The
     * fragment lives across both pages, and [LogPageHolder.applyFilter] pushes
     * the state into whichever page is showing when it changes.
     */
    private var level: LogLevel = LogLevel.ALL
    private var query: String = ""
    /** What the pager adapter reads on bind. Internal so [LogPagerAdapter] sees it. */
    internal val filterLevel: LogLevel get() = level
    internal val filterQuery: String get() = query
    /** Which log the actions act on, read at the moment the action is taken. */
    private val activeTab: LogTab
        get() = LogTab.entries[pager.currentItem]

    /** The pager's selected position, read by [LogPagerAdapter] on bind. */
    internal val currentPage: Int
        get() = if (::pager.isInitialized) pager.currentItem else 0
    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.fragment_logs, container, false)
        tabs = view.findViewById(R.id.log_tabs)
        pager = view.findViewById(R.id.log_pager)
        levelGroup = view.findViewById(R.id.log_level_group)
        searchInput = view.findViewById(R.id.log_search_input)
        terminalFilename = view.findViewById(R.id.log_terminal_filename)
        adapter = LogPagerAdapter(this)
        pager.adapter = adapter
        // The mediator owns the tab strip's labels and the pager's selection in
        // one place, so a swipe and a tap cannot disagree about which log is
        // showing - which is what a hand-written listener pair eventually does.
        TabLayoutMediator(tabs, pager) { tab, position ->
            tab.setText(LogTab.entries[position].labelRes)
        }.attach()
        // Updates the terminal card's filename strip whenever the pager
        // lands on a page, so a swipe and a tap both update it. The visible
        // page is read here rather than in onBindViewHolder: the pager binds
        // both pages on open, and reading and laying out 128 KiB of text for
        // the page nobody is looking at is half the cost of opening the
        // screen. A page that has not been shown yet holds no lines and draws
        // nothing, which is cheaper than a TextView it has to measure.
        pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                updateTerminalFilename(position)
                refreshActivePage()
            }
        })
        updateTerminalFilename(pager.currentItem)
        bindLevelFilter()
        bindSearch()
        bindActions(view)
        return view
    }
    /**
     * The level chips.
     *
     * The listener is on the group, not on each chip: the group knows which
     * chip changed and one callback covers all five. `setOnCheckedStateChange`
     * rather than per-chip listeners also means the state is read from the
     * group, which is the single source of truth the layout declared with
     * `singleSelection`.
     */
    private fun bindLevelFilter() {
        levelGroup.setOnCheckedStateChangeListener { _, checkedIds ->
            level = when (checkedIds.firstOrNull()) {
                R.id.log_level_error -> LogLevel.ERROR
                R.id.log_level_warn -> LogLevel.WARN
                R.id.log_level_info -> LogLevel.INFO
                R.id.log_level_debug -> LogLevel.DEBUG
                // No chip, or "All". An empty checked set is transient while a
                // selection moves, and treating it as "All" rather than as a
                // state of its own keeps the log visible through the move.
                else -> LogLevel.ALL
            }
            applyFilterToPages()
        }
    }
    /**
     * The search box.
     *
     * Filtered on every text change rather than on the IME action: an operator
     * looking for a word in 128 KiB of lines wants the list to narrow as they
     * type, and the action key's Search label is for dismissing the keyboard,
     * not for being the only thing that triggers the filter. The action is
     * still handled so it does not insert a newline into a single-line field.
     */
    private fun bindSearch() {
        searchInput.addTextChangedListener(afterTextChanged = { text ->
            query = text?.toString().orEmpty()
            applyFilterToPages()
        })
        searchInput.setOnEditorActionListener { _, actionId, _ ->
            // Hide the keyboard on the action the field declared, so the log is
            // not behind it when the operator reads the result.
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                searchInput.hideKeyboard()
                true
            } else {
                false
            }
        }
    }
    /**
     * Pushes the current filter into every page that is laid out.
     *
     * The pager's RecyclerView holds only the pages near the current one, so
     * this reaches the visible page and the one the operator is swiping to -
     * which is exactly the set that needs it. A page built later gets the same
     * state from [LogPagerAdapter], which asks the fragment for it on bind.
     */
    private fun applyFilterToPages() {
        pager.children()
            .filterIsInstance<RecyclerView>()
            .flatMap { it.children() }
            .mapNotNull { it.tag as? LogPageHolder }
            .forEach { it.applyFilter(level, query) }
    }
    /**
     * The bottom action bar. Every action reads [activeTab] first, so the verb
     * applies to the log the operator is looking at.
     *
     * These three buttons replace the overflow-menu route: the host never
     * called `setSupportActionBar`, so the fragment's `setHasOptionsMenu(true)`
     * was a no-op and the actions were unreachable. A visible bottom bar is
     * what the design shows and it cannot be silently hidden by a missing
     * support-action-bar call.
     */
    private fun bindActions(view: View) {
        view.findViewById<View>(R.id.log_action_export).setOnClickListener {
            exportLog()
        }
        view.findViewById<View>(R.id.log_action_share).setOnClickListener {
            shareLog()
        }
        view.findViewById<View>(R.id.log_action_clear).setOnClickListener {
            confirmClear(activeTab)
        }
    }
    /**
     * Sets the terminal card's filename strip to the active tab's file name.
     * Called from the tab listener so a swipe updates the strip alongside the
     * pager's selection.
     */
    private fun updateTerminalFilename(position: Int) {
        val name = when (LogTab.entries[position]) {
            LogTab.GATEWAY -> getString(R.string.log_terminal_filename_gateway)
            LogTab.APP -> getString(R.string.log_terminal_filename_app)
        }
        terminalFilename?.text = name
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }
    /**
     * Re-reads the page that is showing.
     *
     * The holder is found rather than cached: a refresh asked for between two
     * page changes would otherwise write into the page the operator just left.
     * Finding nothing is not an error - the page may not be laid out yet on the
     * first call - and the refresh button on the page itself covers that case.
     */
    private fun refreshActivePage() {
        val position = pager.currentItem
        val holder = (pager.getChildAt(0) as? RecyclerView)
            ?.findViewHolderForAdapterPosition(position) as? LogPageHolder
        holder?.showLog(requireContext())
    }
    /**
     * Saves both logs into the device's Downloads folder.
     *
     * Both, not the visible tab: a bug report about "the app cannot reach the
     * gateway" needs the app log's side of it as much as the gateway's, and
     * asking the operator to come back and export the other tab is how half a
     * report arrives. The names carry the same timestamp so the pair is
     * obviously one capture: `9router-go-logs-gateway-<stamp>.txt` and
     * `9router-go-logs-app-<stamp>.txt`.
     *
     * MediaStore rather than a raw path: Downloads through MediaStore needs no
     * storage permission from API 29, and minSdk here is 29, so writing to the
     * app's own cache would have been the only permission-free alternative -
     * and a file in the cache directory is invisible to the operator who is
     * told to "send the log".
     *
     * The whole file, not the rendered tail: an export is for reading later on
     * something bigger than a phone, and the tail is the part this screen
     * already shows.
     */
    private fun exportLog() {
        val context = requireContext()
        val stamp = LogExport.timestamp()
        val sources = LogExport.sources(context, stamp)
            .filter { it.file.isFile && it.file.length() > 0L }
        if (sources.isEmpty()) {
            Toast.makeText(context, R.string.log_export_empty, Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            val written = mutableListOf<String>()
            var error: String? = null
            for (source in sources) {
                try {
                    LogExport.writeToDownloads(context, source)
                    written += source.name
                } catch (e: Exception) {
                    error = e.message ?: e.javaClass.simpleName
                    break
                }
            }
            mainHandler.post {
                if (view == null) return@post
                if (error == null) {
                    Toast.makeText(
                        context,
                        getString(R.string.log_export_title) + ": " + written.joinToString("\n"),
                        Toast.LENGTH_LONG,
                    ).show()
                } else {
                    Toast.makeText(
                        context,
                        getString(R.string.log_export_failed, error),
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }.start()
    }

    /**
     * Hands both logs to another app as two attached text files.
     *
     * Two files, not one concatenated body: the gateway and app lines
     * interleave in time and cannot be merged back into a readable order, and a
     * receiving app that gets `EXTRA_TEXT` collapses it into a chat message
     * that nobody can grep. `ACTION_SEND_MULTIPLE` with `EXTRA_STREAM` keeps
     * them as attachments.
     *
     * The files are written to the share cache and handed out through
     * FileProvider: a `file://` Uri throws FileUriExposedException from API 24,
     * and the grant is per-Uri so only these two files are readable.
     */
    private fun shareLog() {
        val context = requireContext()
        shareLogsOnThread(context)
    }

    private fun shareLogsOnThread(context: android.content.Context) {
        val stamp = LogExport.timestamp()
        val sources = LogExport.sources(context, stamp)
            .filter { it.file.isFile && it.file.length() > 0L }
        if (sources.isEmpty()) {
            Toast.makeText(context, R.string.log_share_empty, Toast.LENGTH_LONG).show()
            return
        }
        Thread {
            val uris = ArrayList<android.net.Uri>()
            var error: String? = null
            for (source in sources) {
                try {
                    uris += LogExport.uriFor(context, source)
                } catch (e: Exception) {
                    error = e.message ?: e.javaClass.simpleName
                    break
                }
            }
            mainHandler.post {
                if (view == null) return@post
                if (error != null) {
                    Toast.makeText(
                        context,
                        getString(R.string.log_export_failed, error),
                        Toast.LENGTH_LONG,
                    ).show()
                    return@post
                }
                val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                    type = "text/plain"
                    putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                    putExtra(Intent.EXTRA_SUBJECT, getString(R.string.log_share_subject))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(send, getString(R.string.log_share_subject)))
            }
        }.start()
    }
    /**
     * Empties the log file, after asking.
     *
     * The confirmation is not ceremony: both files are append-only and nothing
     * keeps a copy, so a cleared line is gone unless it was exported or shared
     * first. Saying that in the dialog is what lets the operator decide, rather
     * than discovering it afterwards.
     */
    private fun confirmClear(tab: LogTab) {
        MaterialAlertDialogBuilder(requireContext())
            .setTitle(tab.clearTitleRes)
            .setMessage(tab.clearMessageRes)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.log_clear_confirm) { _, _ -> clearLog(tab) }
            .show()
    }
    /**
     * Truncates the log and re-renders.
     *
     * The file is opened for write and closed immediately, which is what
     * truncates it: nothing is written, so the length the writer sees next is
     * zero. Deleting the file instead would work for the reader, but the writer
     * holds its own handle and would keep appending to a file that no longer
     * exists under that name - the log would silently stop being readable until
     * the next restart. That is true of the gateway, which redirects its own
     * output, and of the app, which holds the file open through [AppLog].
     */
    private fun clearLog(tab: LogTab) {
        val file = tab.file(requireContext())
        Thread {
            try {
                file.outputStream().use { /* truncating by writing nothing */ }
            } catch (e: IOException) {
                mainHandler.post {
                    if (view == null) return@post
                    Toast.makeText(
                        requireContext(),
                        getString(R.string.log_export_failed, e.message ?: e.javaClass.simpleName),
                        Toast.LENGTH_LONG,
                    ).show()
                }
                return@Thread
            }
            mainHandler.post {
                if (view == null) return@post
                refreshActivePage()
            }
        }.start()
    }
}
/**
 * The two logs the screen shows, and the three things that differ per tab:
 * its label, its empty-state sentence, and the file it reads.
 *
 * Export and share are deliberately absent. Both act on both logs at once -
 * a report is the pair - so a per-tab export name or share subject would be
 * read by a caller that no longer has a tab in hand. What a tab still owns is
 * what a tab means: which file this page shows, and how to word "nothing yet".
 */
enum class LogTab(
    val labelRes: Int,
    val emptyRes: Int,
    val clearTitleRes: Int,
    val clearMessageRes: Int,
    private val file: (android.content.Context) -> File,
) {
    GATEWAY(
        labelRes = R.string.log_tab_gateway,
        emptyRes = R.string.log_empty,
        clearTitleRes = R.string.log_clear_title,
        clearMessageRes = R.string.log_clear_message,
        file = { LogReader.logFile(GatewayLaunch.dataDir(it)) },
    ),
    APP(
        labelRes = R.string.log_tab_app,
        emptyRes = R.string.log_app_empty,
        clearTitleRes = R.string.log_app_clear_title,
        clearMessageRes = R.string.log_app_clear_message,
        file = { LogReader.appLogFile(it.filesDir) },
    ),
    ;
    /** The file this tab reads, resolved from the app context. */
    fun file(context: android.content.Context): File = file.invoke(context)
}
/**
 * Binds one [LogTab] per page.
 *
 * A [RecyclerView] adapter rather than a FragmentStateAdapter: the pages hold
 * two views and no lifecycle of their own, so a fragment would be a lifecycle
 * owner per tab for nothing. The holder id is the page position, which is what
 * makes [LogsFragment.refreshActivePage] able to find the page it wants.
 */
private class LogPagerAdapter(
    private val host: LogsFragment,
) : RecyclerView.Adapter<LogPageHolder>() {
    private val inflater = LayoutInflater.from(host.requireContext())
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): LogPageHolder =
        LogPageHolder(inflater.inflate(R.layout.view_log_page, parent, false)).apply {
            // The fragment's filter state is pushed on bind, not on the next
            // change: a page built while a filter is already set has to come up
            // filtered, or the operator sees the unfiltered log and taps the
            // chip they are already on to get back to where they were.
            itemView.tag = this
        }

    override fun onBindViewHolder(holder: LogPageHolder, position: Int) {
        holder.bind(
            LogTab.entries[position],
            host.filterLevel,
            host.filterQuery,
        )
        // The pager binds every page it keeps around, including the one off
        // screen. Only the page the operator can see is read; the rest draw
        // their empty state and are read when the pager selects them.
        if (position == host.currentPage) {
            holder.showLog(holder.itemView.context)
        }
    }
    override fun getItemCount(): Int = LogTab.entries.size
}
/**
 * One page's views and its own read.
 *
 * The read is dispatched off the main thread even though it is bounded:
 * [LogReader.tail] touches the filesystem, and the app's rule is that no view
 * path does I/O. An empty log is a state to render, not an error, so the two
 * views are swapped rather than a message being shown over the log.
 */
private class LogPageHolder(view: View) : RecyclerView.ViewHolder(view) {
    private val scrollView: ScrollView = view.findViewById(R.id.log_scroll)
    private val logView: TextView = view.findViewById(R.id.log_text)
    private val emptyView: TextView = view.findViewById(R.id.log_empty)
    private val filteredEmptyView: TextView = view.findViewById(R.id.log_filter_empty)
    private val countView: TextView = view.findViewById(R.id.log_filter_count)
    private val refreshButton: Button = view.findViewById(R.id.log_refresh)
    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var tab: LogTab
    /**
     * What this page shows, as the fragment last set it.
     *
     * Held per page rather than read from the fragment at render time: a
     * refresh lands on whichever page is laid out, and the filter that applies
     * to it is the one it was bound with. Defaults to [LogLevel.ALL] so a page
     * rendered before the operator touches a chip shows the whole log.
     */
    private var level: LogLevel = LogLevel.ALL
    private var query: String = ""
    /** Every line the last read produced, kept for re-filtering. */
    private var allLines: List<LogReader.LogLine> = emptyList()

    fun bind(tab: LogTab, level: LogLevel = LogLevel.ALL, query: String = "") {
        this.tab = tab
        this.level = level
        this.query = query
        emptyView.setText(tab.emptyRes)
        // The log is a TextView inside a ScrollView, so the ScrollView owns the
        // gesture. A ScrollingMovementMethod here would fight it: the TextView
        // never takes focus, so its movement method never scrolls, and the
        // screen reads as frozen even though the content is there.
        // `textIsSelectable` is what makes a line copyable - a log line is
        // something an operator pastes into a report, not just reads - and it
        // is the reason the movement method is not simply dropped.
        logView.setTextIsSelectable(true)
        refreshButton.setOnClickListener { showLog() }
        // No read here. The pager binds both pages when the screen opens, and
        // a bind that reads would pay for the page the operator is not looking
        // at. The visible page is read by LogsFragment when the pager selects
        // it. Only a page that already has lines repaints on rebind; an unread
        // page stays blank rather than claiming the log is empty.
        if (allLines.isNotEmpty()) renderFiltered()
    }
    fun showLog(context: android.content.Context) {
        val file = tab.file(context)
        Thread {
            val lines = LogReader.formatted(file)
            mainHandler.post {
                // The fragment's view can be gone while the read is in flight;
                // posting back onto a dead view would throw rather than paint.
                if (context is android.app.Activity &&
                    (context.isFinishing || context.isDestroyed)
                ) {
                    return@post
                }
                allLines = lines
                renderFiltered()
            }
        }.start()
    }
    private fun showLog() {
        showLog(itemView.context)
    }

    /**
     * Re-renders against the last read without touching the filesystem.
     *
     * A chip tap or a keystroke changes what is shown, not what was read, so
     * the lines are already in hand and only the filter is applied again.
     * Doing it this way is also what keeps a search from re-reading a 40 MB
     * file per character.
     */
    fun applyFilter(level: LogLevel, query: String) {
        this.level = level
        this.query = query
        // A page that has never been selected holds no lines. Rendering it now
        // would paint "the log is empty" over a log that simply has not been
        // read, so it is read here instead - with the filter that was just
        // chosen. Returning early left the page showing whatever the previous
        // page's read had produced, and the chip the operator tapped looked
        // ignored.
        if (allLines.isEmpty()) {
            showLog()
            return
        }
        renderFiltered()
    }

    /**
     * Applies the filter, then draws only when the resulting text changed.
     *
     * A keystroke that narrows nothing (typing `e` twice, or a character no
     * line contains) produced the same string as the last draw, and setting it
     * again makes the TextView re-measure and re-lay-out every line. Comparing
     * first is one string compare against that relayout.
     */
    private fun renderFiltered() {
        val lines = allLines.filterLogs(level, query)
        val rendered = if (lines.isEmpty()) {
            ""
        } else {
            buildString {
                lines.forEachIndexed { index, line ->
                    if (index > 0) append('\n')
                    append(LogSearch.rendered(line))
                }
            }
        }
        renderState(shown = lines.size, body = rendered)
    }

    /** Whether the last state drawn is still on screen, so a repeat is skipped. */
    private var lastBody: String = ""
    private var lastShown: Int = -1
    private var lastTotal: Int = -1

    private fun renderState(shown: Int, body: String = "") {
        val total = allLines.size
        // Nothing changed: keep the view as it is. The visibility switches and
        // the TextView's text are all cheap to compare but expensive to apply
        // (each setText is a full measure + layout of up to 128 KiB).
        if (shown == lastShown && total == lastTotal && body == lastBody) return
        lastShown = shown
        lastTotal = total
        lastBody = body
        // Two different "nothing here" states, and telling them apart is the
        // point. An empty log means the gateway has not written; a filtered
        // log means the operator asked a question the log cannot answer. Both
        // sentences name the next step, and neither is shown when the log
        // simply has lines the filter let through.
        emptyView.visibility = if (total == 0) View.VISIBLE else View.GONE
        filteredEmptyView.visibility =
            if (total > 0 && shown == 0) View.VISIBLE else View.GONE
        // Never GONE. This is the weighted row in the page's vertical stack:
        // hiding it hands its space to nobody, the Refresh button rises into
        // the message above it, and the two overlap - measured on device, where
        // "Refresh" printed across "No line matches this filter". An empty
        // scroll view occupies the band and draws nothing.
        scrollView.visibility = View.VISIBLE
        countView.visibility = if (total > 0) View.VISIBLE else View.GONE
        if (total > 0) {
            countView.text = itemView.context.resources.getQuantityString(
                R.plurals.log_filter_count,
                total,
                shown,
                total,
            )
        }
        if (shown > 0) {
            logView.text = body
            scrollToTop()
        } else {
            logView.text = ""
        }
    }
    /**
     * Shows the newest line, which is the first row.
     *
     * The gesture belongs to the ScrollView, not to the TextView, so this
     * scrolls the ScrollView. Posting it waits for the new text to be laid
     * out: scrolling before the measurement would land on the previous height
     * and leave the view wherever it happened to be.
     */
    private fun scrollToTop() {
        scrollView.post { scrollView.scrollTo(0, 0) }
    }
}

/**
 * A [ViewGroup]'s direct children as a sequence.
 *
 * Used to walk into ViewPager2's RecyclerView, whose internals are not part of
 * its contract: the pages are children of a RecyclerView, but nothing in the
 * public API hands them over. Walking the children is the only way, and doing
 * it here keeps the cast in one place rather than at each call site.
 */
private fun ViewGroup.children(): Sequence<View> = sequence {
    for (i in 0 until childCount) yield(getChildAt(i))
}

/** Hides the soft keyboard from [this] view. */
private fun View.hideKeyboard() {
    val manager = ContextCompat.getSystemService(context, InputMethodManager::class.java) ?: return
    manager.hideSoftInputFromWindow(windowToken, 0)
}
