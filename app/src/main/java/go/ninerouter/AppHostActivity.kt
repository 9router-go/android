package go.ninerouter.app
import android.Manifest
import android.content.res.Configuration
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import androidx.appcompat.widget.PopupMenu
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.GravityCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.fragment.app.Fragment
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.navigation.NavigationView

/**
 * The app's host: one activity, a drawer for navigation, and a fragment
 * container for content.
 *
 * The drawer is the sole navigation surface. Dashboard lives there too:
 * selecting it replaces the host container with a full-screen WebView that
 * carries its own browser bar (back / forward / URL / App-exit) at the
 * bottom. No bottom navigation bar remains.
 */
class AppHostActivity : AppCompatActivity() {

    /**
     * The native screens.
     *
     * Thirteen entries that only ever wrapped a WebView of a dashboard page
     * were removed with their drawer rows: the Dashboard footer opens the
     * dashboard itself, whose sidebar is the real navigation for those pages.
     * What remains is a screen that does something the WebView cannot — the
     * host's own diagnostics, the instances an operator sells, and the three
     * that configure or inspect them.
     */
    enum class AppScreen {
        HOME, SETTINGS, LOGS, ABOUT,
    }

    private lateinit var drawer: DrawerLayout
    private lateinit var navigation: NavigationView
    private lateinit var appBar: View
    private lateinit var appBarMenu: ImageView
    private lateinit var appBarSubtitle: TextView
    private lateinit var appBarAccount: ImageView

    // The drawer footer's Dashboard row. Kept as fields because the active
    // state has to follow the screen: the row is not a menu item, so nothing
    // sets its checked state for us.
    private lateinit var drawerFooter: View
    private lateinit var drawerFooterIcon: ImageView
    private lateinit var drawerFooterLabel: TextView

    private var currentScreen = AppScreen.HOME
    private val permissionFlow by lazy { PermissionFlow(this) }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted && permissionFlow.notificationPermanentlyDenied()) {
                runCatching { startActivity(permissionFlow.appSettingsIntent()) }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_app_host)
        drawer = findViewById(R.id.drawer_layout)
        navigation = findViewById(R.id.nav_view)
        appBar = findViewById(R.id.app_bar)
        appBarMenu = findViewById(R.id.app_bar_menu)
        appBarSubtitle = findViewById(R.id.app_bar_subtitle)
        appBarAccount = findViewById(R.id.app_bar_account)

        // The exit dialog answers as a fragment result, so the listener is
        // registered here on every creation: a rotation restores the dialog
        // without its fields, and an instance callback set on the destroyed
        // activity would be null on the restored one.
        supportFragmentManager.setFragmentResultListener(
            ExitDialog.REQUEST_KEY, this,
        ) { _, args ->
            when (args.getString(ExitDialog.KEY_ACTION)) {
                ExitDialog.ACTION_LEAVE -> {
                    GatewayService.stop(this)
                    finishAffinity()
                }
                ExitDialog.ACTION_BACKGROUND -> finishAffinity()
            }
        }

        appBarMenu.setOnClickListener { drawer.openDrawer(GravityCompat.START) }
        appBarAccount.setOnClickListener { anchor -> showAccountMenu(anchor) }

        navigation.setNavigationItemSelectedListener { item ->
            val screen = when (item.itemId) {
                R.id.nav_home -> AppScreen.HOME
                R.id.nav_settings -> AppScreen.SETTINGS
                R.id.nav_logs -> AppScreen.LOGS
                R.id.nav_about -> AppScreen.ABOUT
                else -> return@setNavigationItemSelectedListener false
            }
            showAppScreen(screen)
            drawer.closeDrawers()
            true
        }
        // The Dashboard shortcut is a pinned footer below the menu, not a menu
        // row: the dashboard is a full-screen surface, not one of the native
        // screens, so it does not belong in either group.
        drawerFooter = findViewById(R.id.drawer_footer_dashboard)
        drawerFooterIcon = findViewById(R.id.drawer_footer_icon)
        drawerFooterLabel = findViewById(R.id.drawer_footer_label)
        drawerFooter.setOnClickListener {
            showDashboard()
            drawer.closeDrawers()
        }
        bindDrawerHeader()
        installGroupSeparators()

        // The drawer's state row is a mirror of Home's hero card, so it is
        // refreshed when the drawer becomes visible rather than polled: the
        // drawer is closed most of the time and a second 1 Hz poller would
        // wake the CPU for a view nobody is looking at.
        drawer.addDrawerListener(object : DrawerLayout.SimpleDrawerListener() {
            override fun onDrawerOpened(drawerView: View) = refreshDrawerState()
        })

        if (savedInstanceState != null) {
            currentScreen = screenFromSavedOrdinal(
                savedInstanceState.getInt(STATE_SCREEN, AppScreen.HOME.ordinal),
            )
            if (savedInstanceState.getBoolean(STATE_DASHBOARD, false)) {
                showDashboard()
            } else {
                showAppScreen(currentScreen, reselect = false)
            }
        } else {
            showAppScreen(AppScreen.HOME)
        }

        if (savedInstanceState == null) {
            // One gateway, one switch. Starting it as the app opens is the
            // default because the app exists to serve it; turning the switch
            // off makes a cold open show a gateway the operator starts by hand.
            if (GatewayConfig(this).startOnAppOpen) GatewayService.start(this)
        }

        if (savedInstanceState == null) requestNotificationPermissionIfNeeded()
    }

    /**
     * Fills the drawer header's version chip and gateway state row.
     *
     * The version comes from BuildConfig so the chip and About can never
     * disagree; the state is painted by [refreshDrawerState] and only needs
     * a first value here so the row is never blank in the instant before the
     * drawer opens.
     */
    private fun bindDrawerHeader() {
        // The header is inflated by NavigationView from `app:headerLayout`, so
        // its ids are reachable only through getHeaderView — an Activity-level
        // findViewById does not descend into a child view's inflated header and
        // returns null, which took the activity down on a NullPointerException
        // the first time this ran.
        val header = navigation.getHeaderView(0)
        header.findViewById<TextView>(R.id.drawer_version).text =
            getString(R.string.drawer_version_chip, BuildConfig.GATEWAY_VERSION)
        refreshDrawerState()
    }

    /**
     * Paints the drawer's gateway state: a coloured dot plus a word.
     *
     * The word is not decoration. A dot alone carries its meaning in colour,
     * which is the one channel a colourblind operator cannot read, and the
     * two states that matter here (serving / stopped) are exactly the pair
     * that reads as green/red. The label is what makes the dot legible; the
     * colour only makes it fast for everyone else.
     *
     * Called when the drawer opens rather than on a timer: the drawer is
     * closed most of the time, and Home's poller already owns the live view.
     */
    private fun refreshDrawerState() {
        val alive = runCatching { GatewayService.isRunning() }.getOrDefault(false)
        val header = navigation.getHeaderView(0)
        val dot = header.findViewById<View>(R.id.drawer_state_dot)
        val label = header.findViewById<TextView>(R.id.drawer_state_label)
        dot.setBackgroundResource(
            if (alive) R.drawable.bg_status_dot_ok else R.drawable.bg_status_dot_idle,
        )
        label.setText(
            if (alive) R.string.drawer_state_running else R.string.drawer_state_stopped,
        )
    }

    /**
     * Marks the drawer's Dashboard footer as the active row, or clears it.
     *
     * The footer is a plain view, not a MenuItem, so `setCheckedItem` does not
     * reach it and nothing else would ever set its state — it would have been
     * the one row in the drawer that never showed where the operator was.
     * The tint and the label colour are set here from the same two theme
     * attributes the menu rows use, so the footer and the rows agree in both
     * themes.
     */
    private fun setDashboardFooterChecked(checked: Boolean) {
        if (!::drawerFooter.isInitialized) return
        // colorAccentText, not colorPrimary: the footer's checked plate is
        // tinted with the accent, and the accent on its own tint is 2.75:1 in
        // light mode — under the 4.5:1 floor. See drawer_item_text.xml.
        val accent = com.google.android.material.color.MaterialColors.getColor(
            this, R.attr.colorAccentText, android.graphics.Color.GRAY,
        )
        val muted = com.google.android.material.color.MaterialColors.getColor(
            this, com.google.android.material.R.attr.colorOnSurfaceVariant, android.graphics.Color.GRAY,
        )
        val color = if (checked) accent else muted
        drawerFooterIcon.setColorFilter(color)
        drawerFooterLabel.setTextColor(color)
        drawerFooter.background = if (checked) {
            androidx.core.content.ContextCompat.getDrawable(this, R.drawable.bg_drawer_footer_selected)
        } else {
            null
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (!permissionFlow.needsNotificationPermission()) return
        if (permissionFlow.needsNotificationRationale()) {
            showNotificationRationale()
        } else {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun showNotificationRationale() {
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.notification_permission_title)
            .setMessage(R.string.notification_permission_rationale)
            .setPositiveButton(R.string.notification_permission_continue) { _, _ ->
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(STATE_SCREEN, currentScreen.ordinal)
        outState.putBoolean(STATE_DASHBOARD, isDashboardVisible())
    }

    // ── Navigation ──────────────────────────────────────────────────────

    private fun isDashboardVisible(): Boolean =
        (supportFragmentManager.findFragmentByTag(TAG_DASHBOARD) as? DashboardFragment)?.isVisible == true

    /** Shows the dashboard full-screen. Replaces the app bar and container. */
    fun showDashboard() {
        appBar.visibility = View.GONE
        setDashboardFooterChecked(true)
        val existing = supportFragmentManager.findFragmentByTag(TAG_DASHBOARD) as? DashboardFragment
        // onExitListener is a plain field the framework never restores: a
        // rotation recreates this activity with the dashboard fragment already
        // attached, and the restored one would reach the App button with no
        // listener at all. Assign it on every path, restored or fresh.
        val fragment = (existing ?: DashboardFragment()).also {
            it.onExitListener = { showAppScreen(currentScreen, reselect = true) }
        }
        supportFragmentManager.beginTransaction()
            .replace(R.id.host_container, fragment, TAG_DASHBOARD)
            .commit()
    }

    /**
     * Shows a native app screen, exiting the dashboard if visible.
     *
     * The screen transaction is pushed on the back stack, so Back from any
     * non-Home screen returns to the screen it was opened from. The dashboard
     * leaves with the same transaction rather than a separate `remove`: a
     * remove committed before this one would be popped by the framework
     * independently, which fights the replace the stack entry records.
     *
     * Home's own first transaction — the root of the container — is not
     * pushed, so `backStackEntryCount` is 0 there and [onBackPressed] still
     * asks the exit question at the root. A screen already on screen is not
     * pushed either: a rotation calls this again for the same screen, and one
     * entry per rotation would make Back walk through them one at a time.
     */
    fun showAppScreen(screen: AppScreen, reselect: Boolean = true) {
        currentScreen = screen
        appBar.visibility = View.VISIBLE
        val screenFragment = fragmentFor(screen)
        val shown = supportFragmentManager.findFragmentByTag(TAG_APP)
        val push = !(screen == AppScreen.HOME && supportFragmentManager.backStackEntryCount == 0) &&
            (shown == null || shown.javaClass != screenFragment.javaClass)
        supportFragmentManager.beginTransaction()
            .replace(R.id.host_container, screenFragment, TAG_APP)
            .let { if (push) it.addToBackStack(TAG_APP) else it }
            .commit()
        if (reselect) {
            val id = when (screen) {
                AppScreen.HOME -> R.id.nav_home
                AppScreen.SETTINGS -> R.id.nav_settings
                AppScreen.LOGS -> R.id.nav_logs
                AppScreen.ABOUT -> R.id.nav_about
            }
            navigation.setCheckedItem(id)
        }
        setDashboardFooterChecked(false)
        updateSubtitle(screen)
    }

    private fun fragmentFor(screen: AppScreen): Fragment =
        when (screen) {
            AppScreen.HOME -> HomeFragment()
            AppScreen.SETTINGS -> SettingsFragment()
            AppScreen.LOGS -> LogsFragment()
            AppScreen.ABOUT -> AboutFragment()
        }

    fun updateSubtitle(screen: AppScreen) {
        val res = when (screen) {
            AppScreen.HOME -> R.string.subtitle_home
            AppScreen.SETTINGS -> R.string.subtitle_settings
            AppScreen.LOGS -> R.string.subtitle_logs
            AppScreen.ABOUT -> R.string.subtitle_about
        }
        appBarSubtitle.setText(res)
        // Which screen is actually on screen. A tap that lands on the wrong
        // drawer row looks exactly like a bug in the page it seemed to open,
        // and this line is what tells the two apart without a guess.
        AppLog.i("Nav", "screen=${screen.name}")
    }

    // ── Account menu ────────────────────────────────────────────────────


    /**
     * Draws one short rule to the left of each group label.
     *
     * The label used to be told apart from its rows by air alone, which is
     * what the previous spacing pass could not make work: the gap from a label
     * to its own first row (36dp) and the gap between groups (48dp) were too
     * close to read as different relationships. A rule beside the word marks
     * the boundary directly, so the gaps are free to be whatever the rhythm
     * wants.
     *
     * Drawn by an ItemDecoration rather than in the menu XML because
     * NavigationMenuPresenter owns the label's view: it inflates a TextView of
     * fixed height with its own padding and no compound drawable support, and
     * a decoration is the only way to paint beside it without replacing the
     * presenter.
     *
     * This function existed before but was never called - the drawer shipped
     * with no separators at all. It is called from onCreate now.
     */
    private fun installGroupSeparators() {
        val menuView = navigation.findViewById<androidx.recyclerview.widget.RecyclerView>(
            com.google.android.material.R.id.design_navigation_view,
        ) ?: return
        val paint = android.graphics.Paint().apply {
            color = androidx.core.content.ContextCompat.getColor(this@AppHostActivity, R.color.drawer_separator)
            strokeWidth = resources.displayMetrics.density
            strokeCap = android.graphics.Paint.Cap.ROUND
            isAntiAlias = true
        }
        val density = resources.displayMetrics.density
        // The rule runs from the label's last glyph to the row's right edge,
        // so the label reads as "Workspace --------" - a section heading with
        // its own rule, which is what separates the groups without a second
        // full-width bar. A short tick in the left gutter was tried first and
        // read as a stray fragment: 10dp long, hugging the drawer's edge at
        // 4.6dp, with the text starting 15dp away from it.
        val gapAfterText = (8 * density)
        val trailingInset = (16 * density)
        val minRunPx = (16 * density)
        // The label's text baseline sits inside its fixed-height box; centring
        // the rule on the box puts it on the capital's optical centre, which is
        // where the word's mass is.
        menuView.addItemDecoration(object : androidx.recyclerview.widget.RecyclerView.ItemDecoration() {
            // onDrawOver, not onDraw: onDraw paints *under* the rows, and each
            // row fills its own bounds, so the rule was drawn and then covered
            // every frame (the gutter measured a flat #1E2022 on device while
            // isLabelRow was already returning true for both labels).
            override fun onDrawOver(
                c: android.graphics.Canvas,
                parent: androidx.recyclerview.widget.RecyclerView,
                state: androidx.recyclerview.widget.RecyclerView.State,
            ) {
                for (i in 0 until parent.childCount) {
                    val child = parent.getChildAt(i)
                    val text = labelText(child) ?: continue
                    val y = child.y + child.height / 2f
                    val start = child.x + text.x + text.paint.measureText(text.text.toString()) + gapAfterText
                    val end = child.x + child.width - trailingInset
                    // A label wider than its row would otherwise draw a
                    // backwards line; skipping keeps the failure invisible
                    // rather than ugly.
                    if (end - start < minRunPx) continue
                    c.drawLine(start, y, end, y, paint)
                }
            }
        })
    }

    /**
     * The rendered text of a drawer group label, or null for any other row.
     *
     * Neither the view type, the adapter position nor the icon slot separates
     * a label from a destination. Probed on device: the RecyclerView holds ten
     * rows for six menu items (a header, three 30px divider rows the presenter
     * inserts itself, and six NavigationMenuItemViews), so a label is the same
     * view class as a destination; the dividers shift every adapter position,
     * which made `menu.getItem(position)` read "Home" for the Workspace row;
     * and the icon slot is not GONE for a label, so testing its visibility
     * caught nothing.
     *
     * The label's own text is the one unambiguous thing, so it is identified by
     * the string the presenter actually rendered. Returning the TextView (not
     * a Boolean) lets the decoration place the rule after the text it measured
     * rather than after a guessed offset.
     */
    private fun labelText(child: View): android.widget.TextView? {
        val tv = child.findViewById<android.widget.TextView>(
            com.google.android.material.R.id.design_menu_item_text,
        ) ?: return null
        val label = tv.text?.toString() ?: return null
        return if (label == getString(R.string.drawer_group_workspace) ||
            label == getString(R.string.drawer_group_system)
        ) {
            tv
        } else {
            null
        }
    }

    /**
     * Flips the app's night mode off the current one.
     *
     * ThemeController owns this state: the delegate call alone left `app_theme`
     * holding the previous mode, so the next process start re-applied the mode
     * the operator just left, and the Settings theme row showed a mode that was
     * no longer live. The stored mode is written first, so the process start
     * and the row both read the mode the toggle just made live.
     */
    internal fun toggleTheme() {
        val isDark = (resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        ThemeController(this).mode =
            if (isDark) ThemeController.MODE_LIGHT else ThemeController.MODE_DARK
        AppCompatDelegate.setDefaultNightMode(
            if (isDark) AppCompatDelegate.MODE_NIGHT_NO
            else AppCompatDelegate.MODE_NIGHT_YES
        )
    }

    private fun showAccountMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        // PopupMenu hides item icons by default. The appcompat variant's
        // popup helper is what draws them, and it reads its `setForceShowIcon`
        // flag at item-inflation time, so the flag has to be set BEFORE
        // `inflate`: set it later and every row was already measured
        // iconless. Only the `mPopup` field is private, so one reflection
        // step reaches the public switch. A failure leaves the menu
        // iconless but working, which is the right degradation: icons are
        // polish, the actions are the feature.
        runCatching {
            val field = androidx.appcompat.widget.PopupMenu::class.java
                .getDeclaredField("mPopup")
            field.isAccessible = true
            val helper = field.get(popup) as androidx.appcompat.view.menu.MenuPopupHelper
            helper.setForceShowIcon(true)
        }.onFailure {
            AppLog.w("AppHost", "forceShowIcon failed", it)
        }
        popup.menuInflater.inflate(R.menu.account_menu, popup.menu)
        tintMenuIcons(popup)
        // The theme item's label and icon name the action, not the current
        // state: in dark mode the menu offers "Switch to light mode" with the
        // light-mode glyph, and vice versa - the same pair the dashboard's
        // account menu shows.
        val themeItem = popup.menu.findItem(R.id.action_theme_toggle)
        val isDarkNow = (resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        themeItem.setTitle(
            if (isDarkNow) R.string.action_theme_to_light else R.string.action_theme_to_dark,
        )
        themeItem.setIcon(
            if (isDarkNow) R.drawable.ic_light_mode else R.drawable.ic_dark_mode,
        )
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_changelog -> {
                    ChangelogDialog().show(supportFragmentManager, TAG_CHANGELOG_DIALOG)
                    true
                }
                R.id.action_donate -> {
                    DonateDialog().show(supportFragmentManager, TAG_DONATE_DIALOG)
                    true
                }
                R.id.action_theme_toggle -> {
                    toggleTheme()
                    true
                }
                // The menu's Exit item is the deliberate version of the back
                // press on Home, so it asks the same question rather than
                // jumping straight to `finishAffinity`: closing the screen
                // and stopping the gateway are two different decisions.
                R.id.action_exit -> {
                    showExitDialog()
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    /**
     * Re-tints the menu's icons to the app's muted icon colour.
     *
     * The vector drawables carry `android:tint="?attr/colorOnSurfaceVariant"`,
     * which is correct when the app's own Material3 theme inflates them — and
     * wrong when an appcompat PopupMenu inflates them, because its popup
     * context is not the activity's theme, so the attribute does not resolve
     * and the icons keep their raw white fill, which is invisible on the
     * light popup. Re-tinting with a colour resolved against this activity
     * (a Material3 theme, where the attribute always resolves) fixes both
     * themes: the same call yields the muted-on-light colour in day mode and
     * the muted-on-dark one in night mode.
     */
    private fun tintMenuIcons(popup: androidx.appcompat.widget.PopupMenu) {
        val color = com.google.android.material.color.MaterialColors.getColor(
            this,
            com.google.android.material.R.attr.colorOnSurfaceVariant,
            android.graphics.Color.GRAY,
        )
        for (i in 0 until popup.menu.size()) {
            popup.menu.getItem(i).icon?.apply {
                mutate()
                setTint(color)
            }
        }
    }

    @Deprecated("onBackPressed is deprecated but the fragment path has no equivalent yet")
    override fun onBackPressed() {
        // First branch, before anything else: the drawer. With it open, Back
        // is the operator saying "close the drawer" - DrawerLayout does not
        // consume back presses itself, so without this branch Back at Home
        // raised the exit dialog over the open drawer and Back anywhere else
        // finished the activity.
        if (drawer.isDrawerOpen(GravityCompat.START)) {
            drawer.closeDrawers()
            return
        }
        val dashboard = supportFragmentManager.findFragmentByTag(TAG_DASHBOARD) as? DashboardFragment
        if (dashboard != null && dashboard.isVisible) {
            if (dashboard.goBack()) return
            // WebView is at its first page: exit the dashboard back to the app.
            showAppScreen(currentScreen, reselect = true)
            return
        }
        // Back on Home is the operator saying they are done, not navigation:
        // Home is the root of the drawer and has nowhere to go back to. Ask
        // the exit question instead of finishing silently, because "close the
        // screen" and "stop the gateway" are different answers and the phone's
        // back gesture carries no way to say which. Every other screen keeps
        // the ordinary back behaviour (return to the previous fragment stack).
        if (currentScreen == AppScreen.HOME && supportFragmentManager.backStackEntryCount == 0) {
            showExitDialog()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    /**
     * Asks whether to leave the app or keep the gateway running.
     *
     * Both answers close the screen: the difference is the service, and the
     * gateway's notification is what tells the operator it is still up. The
     * dialog is not re-shown when one is already on screen, so a double back
     * press cannot stack two.
     */
    private fun showExitDialog() {
        if (supportFragmentManager.findFragmentByTag(TAG_EXIT_DIALOG) != null) return
        // The callbacks are not set here: a field set on this instance is lost
        // to the rotation that restores the dialog, which is exactly how
        // "Stop and leave" became a no-op after a rotate. The dialog publishes
        // a fragment result and the listener registered in onCreate answers it.
        ExitDialog().show(supportFragmentManager, TAG_EXIT_DIALOG)
    }

    internal companion object {
        /**
         * The screen a saved ordinal names, or [AppScreen.HOME] when it names none.
         *
         * `entries[ordinal]` throws `ArrayIndexOutOfBoundsException` on a bundle
         * written by a build that had more entries: a downgrade, or state
         * surviving a process death across an update. The bundle is not this
         * build's, so the trusted response to an ordinal it cannot honour is
         * the default screen, not a crash in `onCreate` — the one callback
         * that cannot recover from one.
         */
        internal fun screenFromSavedOrdinal(ordinal: Int): AppScreen =
            AppScreen.entries.getOrNull(ordinal) ?: AppScreen.HOME

        const val TAG_APP = "app"
        const val TAG_DASHBOARD = "dashboard"
        const val TAG_CHANGELOG_DIALOG = "dialog_changelog"
        const val TAG_DONATE_DIALOG = "dialog_donate"
        const val TAG_EXIT_DIALOG = "dialog_exit"
        const val STATE_DASHBOARD = "host.dashboard"
        const val STATE_SCREEN = "host.screen"
    }
}
