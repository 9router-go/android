package go.ninerouter.app
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
/**
 * The about screen: what this app is, and the two version numbers an operator
 * needs when reporting a problem.
 *
 * Split out of Settings for the same reason the tunnels screen was: the two
 * versions are not one number. The gateway's carries the `-exp` marker the
 * update channel filters on, the app's is the package version Android shows,
 * and a bug report that quotes only one of them is missing half the answer.
 * The gateway row reports the staged release when one has been downloaded -
 * the copy the next start actually runs, marked as staged - and the bundled
 * release otherwise.
 *
 * The screen also carries the addresses and the source repository, because
 * they are the three things an operator needs the moment they want to use the
 * gateway from another device or report a problem with it. Each is selectable
 * (long-press to copy), which is what the design system does for every
 * address row.
 *
 * The versions card also answers the question the two rows above it cannot:
 * whether a newer gateway release exists. That answer is the gateway's own,
 * from its cached updater info, and it is the signal the update path on
 * Settings was waiting for.
 */
class AboutFragment : Fragment() {

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        val view = inflater.inflate(R.layout.fragment_about, container, false)
        view.findViewById<TextView>(R.id.about_app_version).text =
            getString(R.string.about_app_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE)
        view.findViewById<TextView>(R.id.about_gateway_version).text = gatewayVersion()
        // The docs row opens the published documentation in the browser.
        view.findViewById<TextView>(R.id.about_url_docs).apply {
            text = WIKI_URL
            setOnClickListener { openUrl(WIKI_URL) }
        }
        // The repo row opens the GitHub repository in the browser.
        view.findViewById<TextView>(R.id.about_url_repo).apply {
            text = REPO_URL
            setOnClickListener { openUrl(REPO_URL) }
        }
        return view
    }

    /**
     * Opens a URL in the browser, guarded the way [DonateDialog] guards the
     * same action: a device with nothing handling ACTION_VIEW — a
     * browser-disabled work profile, a stripped ROM — must not take the app
     * down with the tap.
     */
    private fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    /**
     * Fills the address rows once the view exists.
     *
     * showAccess reaches its rows through requireView(), which throws before
     * onCreateView has returned, so the first fill moves here.
     */
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        showAccess()
        // The gateway's cached updater info and the status of the check
        // behind it, read once per view creation — the host opens a fresh
        // fragment each time this screen is shown, so a row filled after a
        // Settings restart is filled again here. Both are reads: the check
        // that fills them stays with the gateway's own dashboard (see
        // DashboardApi.gatewayVersion).
        viewLifecycleOwner.lifecycleScope.launch {
            val api = DashboardApi(requireContext())
            val info = api.gatewayVersion()
            val status = api.gatewayUpdateStatus()
            // The parameter can never be null: getView() is what says the
            // read outlived this fragment's view (a rotation), and the paint
            // behind it requireView()s.
            if (getView() == null) return@launch
            showGatewayUpdate(info, status)
        }
    }

    override fun onResume() {
        super.onResume()
        // Reread on resume: the tunnel URL arrives asynchronously, so the row
        // is often still empty on the pass that runs while the screen opens.
        showAccess()
    }

    /**
     * Fills the local address row.
     *
     * The local row is always populated - it is the stored configuration, and
     * it is the one address that is available whether or not the gateway is
     * running. The public/tunnel address is not shown here: Home's
     * Publishing & Tunnels section is the single place that surfaces it.
     */
    private fun showAccess() {
        val config = GatewayConfig(requireContext())
        requireView().findViewById<TextView>(R.id.about_url_local).text = config.dashboardUrl()
    }

    /**
     * The gateway version this screen reports: the staged release when one
     * exists, the bundled one otherwise.
     *
     * The staged copy is what the next start runs. Showing only the bundled
     * number after a binary-only update is what made an operator read the
     * update as having done nothing (see [GatewayBinaryStage]), and a version
     * this APK does not carry is marked rather than shown bare, so the two
     * can be told apart at a glance.
     */
    private fun gatewayVersion(): String {
        val staged = GatewayBinaryStage.stagedVersion(requireContext())
            ?: return BuildConfig.GATEWAY_VERSION
        return getString(R.string.about_gateway_staged, staged)
    }

    /**
     * Fills the newer-gateway row from the gateway's cached version info.
     *
     * Three states while the gateway answers: a check running right now —
     * the row says so and links nowhere, because the cached release under it
     * is mid-flight and the Settings update button would stage the same
     * binary twice — a newer release exists, the row names it and links to
     * Settings, where the update the app can stage lives — or nothing newer
     * was found, and the row says so. A gateway that did not answer leaves
     * the row hidden: it has not said the running release is the newest one,
     * and claiming it has is the failure this guard exists for.
     */
    internal fun showGatewayUpdate(
        info: GatewayVersion?,
        status: GatewayUpdateStatus? = null,
    ) {
        val row = requireView().findViewById<TextView>(R.id.about_gateway_update)
        if (status?.updateInProgress == true) {
            row.visibility = View.VISIBLE
            row.text = getString(R.string.about_gateway_update_in_progress)
            return
        }
        if (info == null) {
            row.visibility = View.GONE
            return
        }
        row.visibility = View.VISIBLE
        if (!info.hasNewer) {
            row.text = getString(R.string.about_gateway_up_to_date)
            // This state links nowhere — the Settings row only helps when a
            // newer release exists — so the layout's tap ripple is cleared:
            // a ripple promises a tap that does nothing.
            row.background = null
            return
        }
        row.text = getString(R.string.about_gateway_newer, info.latestVersion)
        row.setOnClickListener {
            (activity as? AppHostActivity)
                ?.showAppScreen(AppHostActivity.AppScreen.SETTINGS)
        }
    }

    internal companion object {
        /** The published docs. Same URL the removed WikiActivity loaded. */
        const val WIKI_URL = "https://luqman-v1.github.io/9router-go/"
        /** The source repository. Same repo that builds both the app and the gateway. */
        const val REPO_URL = "https://github.com/luqman-v1/9router-go"
    }
}
