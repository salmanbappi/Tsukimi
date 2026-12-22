package org.koitharu.kotatsu.browser

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import androidx.activity.result.contract.ActivityResultContract
import androidx.lifecycle.lifecycleScope
import com.google.android.material.snackbar.Snackbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import org.koitharu.kotatsu.R
import org.koitharu.kotatsu.core.exceptions.InteractiveActionRequiredException
import org.koitharu.kotatsu.core.nav.AppRouter
import org.koitharu.kotatsu.core.nav.router
import org.koitharu.kotatsu.core.parser.ParserMangaRepository
import org.koitharu.kotatsu.core.util.ext.getDisplayMessage
import org.koitharu.kotatsu.core.util.ext.printStackTraceDebug
import org.koitharu.kotatsu.parsers.model.MangaSource

@AndroidEntryPoint
class BrowserActivity : BaseBrowserActivity() {

	override fun onCreate2(savedInstanceState: Bundle?, source: MangaSource, repository: ParserMangaRepository?) {
		setDisplayHomeAsUp(isEnabled = true, showUpAsClose = true)
		viewBinding.webView.webViewClient = BrowserClient(this)
		bindChromeBottomBar()
		lifecycleScope.launch {
			try {
				proxyProvider.applyWebViewConfig()
			} catch (e: Exception) {
				e.printStackTraceDebug()
				Snackbar.make(viewBinding.webView, e.getDisplayMessage(resources), Snackbar.LENGTH_LONG).show()
			}
			if (savedInstanceState == null) {
				val url = intent?.dataString
				if (url.isNullOrEmpty()) {
					finishAfterTransition()
				} else {
					onTitleChanged(
						intent?.getStringExtra(AppRouter.KEY_TITLE) ?: getString(R.string.loading_),
						url,
					)
					viewBinding.webView.loadUrl(url)
				}
			}
			updateNavigationState()
		}
	}

	private fun bindChromeBottomBar() {
		viewBinding.browserBottomDivider.visibility = android.view.View.VISIBLE
		viewBinding.browserBottomBar.visibility = android.view.View.VISIBLE
		viewBinding.buttonBrowserBack.setOnClickListener {
			if (viewBinding.webView.canGoBack()) {
				viewBinding.webView.goBack()
			}
			updateNavigationState()
		}
		viewBinding.buttonBrowserForward.setOnClickListener {
			if (viewBinding.webView.canGoForward()) {
				viewBinding.webView.goForward()
			}
			updateNavigationState()
		}
		viewBinding.buttonBrowserReload.setOnClickListener {
			viewBinding.webView.reload()
		}
		viewBinding.buttonBrowserShare.setOnClickListener {
			val url = viewBinding.webView.url
			if (!url.isNullOrEmpty()) {
				val shareIntent = Intent(Intent.ACTION_SEND).apply {
					type = "text/plain"
					putExtra(Intent.EXTRA_TEXT, url)
					putExtra(Intent.EXTRA_SUBJECT, viewBinding.webView.title)
				}
				startActivity(Intent.createChooser(shareIntent, getString(R.string.share)))
			}
		}
		viewBinding.buttonBrowserExternal.setOnClickListener {
			val url = viewBinding.webView.url.orEmpty()
			if (!router.openExternalBrowser(url, getString(R.string.open_in_browser))) {
				Snackbar.make(viewBinding.webView, R.string.operation_not_supported, Snackbar.LENGTH_SHORT).show()
			}
		}
	}

	override fun onHistoryChanged() {
		super.onHistoryChanged()
		updateNavigationState()
	}

	private fun updateNavigationState() {
		if (!hasViewBinding()) return
		val canBack = viewBinding.webView.canGoBack()
		val canForward = viewBinding.webView.canGoForward()
		viewBinding.buttonBrowserBack.isEnabled = canBack
		viewBinding.buttonBrowserBack.alpha = if (canBack) 1f else 0.38f
		viewBinding.buttonBrowserForward.isEnabled = canForward
		viewBinding.buttonBrowserForward.alpha = if (canForward) 1f else 0.38f
	}

	override fun onCreateOptionsMenu(menu: Menu): Boolean {
		super.onCreateOptionsMenu(menu)
		menuInflater.inflate(R.menu.opt_browser, menu)
		return true
	}

	override fun onOptionsItemSelected(item: MenuItem): Boolean = when (item.itemId) {
		android.R.id.home -> {
			viewBinding.webView.stopLoading()
			finishAfterTransition()
			true
		}

		R.id.action_browser -> {
			if (!router.openExternalBrowser(viewBinding.webView.url.orEmpty(), item.title)) {
				Snackbar.make(viewBinding.webView, R.string.operation_not_supported, Snackbar.LENGTH_SHORT).show()
			}
			true
		}

		else -> super.onOptionsItemSelected(item)
	}

	class Contract : ActivityResultContract<InteractiveActionRequiredException, Unit>() {
		override fun createIntent(
			context: Context,
			input: InteractiveActionRequiredException
		): Intent = AppRouter.browserIntent(
			context = context,
			url = input.url,
			source = input.source,
			title = null,
		)

		override fun parseResult(resultCode: Int, intent: Intent?): Unit = Unit
	}

	companion object {

		const val TAG = "BrowserActivity"
	}
}
