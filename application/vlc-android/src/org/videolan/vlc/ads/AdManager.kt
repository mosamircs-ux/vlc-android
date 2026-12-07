package org.videolan.vlc.ads

import android.app.Activity
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
import android.view.View
import android.widget.FrameLayout
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdListener
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.videolan.tools.Settings
import org.videolan.vlc.BuildConfig
import java.util.concurrent.atomic.AtomicBoolean

object AdManager {
    private const val TAG = "VideoEditor/AdManager"
    private const val MIN_INTERSTITIAL_INTERVAL_MS = 120_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val initStarted = AtomicBoolean(false)
    private val initCompleted = AtomicBoolean(false)
    private val loadingInterstitial = AtomicBoolean(false)
    @Volatile
    private var interstitialAd: InterstitialAd? = null
    @Volatile
    private var lastInterstitialShownAt: Long = 0L
    @Volatile
    private var pendingAfterPlayback: Boolean = false

    fun initialize(context: Context, onReady: (() -> Unit)? = null) {
        if (Settings.showTvUi) return
        if (initCompleted.get()) {
            onReady?.let { mainHandler.post(it) }
            return
        }
        val appCtx = context.applicationContext
        if (!initStarted.compareAndSet(false, true)) {
            if (onReady != null) {
                mainHandler.postDelayed({ onReady() }, 1500L)
            }
            return
        }
        scope.launch {
            try {
                MobileAds.initialize(appCtx) {
                    initCompleted.set(true)
                    Log.d(TAG, "AdMob initialized on background thread")
                    mainHandler.post {
                        preloadInterstitial(appCtx)
                        onReady?.invoke()
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "AdMob initialization skipped: ${t.message}")
                initStarted.set(false)
            }
        }
    }

    fun loadBanner(activity: Activity, container: FrameLayout): AdView? {
        if (Settings.showTvUi) {
            container.visibility = View.GONE
            return null
        }
        return try {
            val adSize = getAdaptiveBannerSize(activity, container)
            val adView = AdView(activity).apply {
                adUnitId = BuildConfig.ADMOB_BANNER_ID
                setAdSize(adSize)
                adListener = object : AdListener() {
                    override fun onAdLoaded() {
                        container.visibility = View.VISIBLE
                    }

                    override fun onAdFailedToLoad(error: LoadAdError) {
                        Log.d(TAG, "Banner failed to load: ${error.message}")
                        container.visibility = View.GONE
                    }
                }
            }
            container.removeAllViews()
            container.addView(adView)
            initialize(activity) {
                if (!activity.isFinishing && !activity.isDestroyed) {
                    adView.loadAd(AdRequest.Builder().build())
                }
            }
            adView
        } catch (t: Throwable) {
            Log.w(TAG, "Banner setup failed: ${t.message}")
            container.visibility = View.GONE
            null
        }
    }

    fun preloadInterstitial(context: Context) {
        if (Settings.showTvUi || !initCompleted.get()) return
        if (interstitialAd != null || !loadingInterstitial.compareAndSet(false, true)) return
        try {
            val appCtx = context.applicationContext
            mainHandler.post {
                InterstitialAd.load(
                    appCtx,
                    BuildConfig.ADMOB_INTERSTITIAL_ID,
                    AdRequest.Builder().build(),
                    object : InterstitialAdLoadCallback() {
                        override fun onAdLoaded(ad: InterstitialAd) {
                            interstitialAd = ad
                            loadingInterstitial.set(false)
                            Log.d(TAG, "Interstitial preloaded")
                        }

                        override fun onAdFailedToLoad(error: LoadAdError) {
                            interstitialAd = null
                            loadingInterstitial.set(false)
                            Log.d(TAG, "Interstitial failed to load: ${error.message}")
                        }
                    }
                )
            }
        } catch (t: Throwable) {
            loadingInterstitial.set(false)
            Log.w(TAG, "Interstitial preload skipped: ${t.message}")
        }
    }

    fun markPlaybackCompleted() {
        if (!Settings.showTvUi) {
            pendingAfterPlayback = true
        }
    }

    fun maybeShowPendingInterstitial(activity: Activity) {
        if (Settings.showTvUi || !pendingAfterPlayback) return
        pendingAfterPlayback = false

        val now = SystemClock.elapsedRealtime()
        if (lastInterstitialShownAt != 0L && now - lastInterstitialShownAt < MIN_INTERSTITIAL_INTERVAL_MS) {
            return
        }

        val ad = interstitialAd
        if (ad == null) {
            preloadInterstitial(activity)
            return
        }

        ad.fullScreenContentCallback = object : FullScreenContentCallback() {
            override fun onAdShowedFullScreenContent() {
                lastInterstitialShownAt = SystemClock.elapsedRealtime()
                interstitialAd = null
            }

            override fun onAdDismissedFullScreenContent() {
                interstitialAd = null
                preloadInterstitial(activity)
            }

            override fun onAdFailedToShowFullScreenContent(error: AdError) {
                interstitialAd = null
                preloadInterstitial(activity)
            }
        }
        try {
            ad.show(activity)
        } catch (t: Throwable) {
            Log.w(TAG, "Interstitial show failed: ${t.message}")
            interstitialAd = null
        }
    }

    private fun getAdaptiveBannerSize(activity: Activity, container: FrameLayout): AdSize {
        val density = activity.resources.displayMetrics.density
        var adWidthPixels = container.width.toFloat()
        if (adWidthPixels == 0f) {
            adWidthPixels = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                activity.windowManager.currentWindowMetrics.bounds.width().toFloat()
            } else {
                @Suppress("DEPRECATION")
                val outMetrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                activity.windowManager.defaultDisplay.getMetrics(outMetrics)
                outMetrics.widthPixels.toFloat()
            }
        }
        val adWidthDp = (adWidthPixels / density).toInt().coerceAtLeast(320)
        return AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(activity, adWidthDp)
    }
}
