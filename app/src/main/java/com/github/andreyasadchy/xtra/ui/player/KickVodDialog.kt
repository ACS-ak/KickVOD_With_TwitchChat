package com.github.andreyasadchy.xtra.ui.player

import android.annotation.SuppressLint
import android.os.Bundle
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.github.andreyasadchy.xtra.R
import com.github.andreyasadchy.xtra.databinding.DialogKickVodBinding
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.time.Instant

class KickVodDialog : BottomSheetDialogFragment() {

    companion object {
        private const val ARG_CHANNEL_LOGIN = "channel_login"
        private const val ARG_TWITCH_CREATED_AT = "twitch_created_at"
        private const val ARG_IS_KICK_ACTIVE = "is_kick_active"
        private const val ARG_IS_KICK_DVR = "is_kick_dvr"
        private const val ARG_IS_LIVE_STREAM = "is_live_stream"
        private const val ARG_USE_LIVE_CHAT_DVR = "use_live_chat_dvr"
        private const val ARG_HAS_DVR_TWITCH_VOD = "has_dvr_twitch_vod"
        private const val ARG_CHAT_OFFSET_MS = "chat_offset_ms"

        const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        fun newInstance(
            channelLogin: String?,
            twitchCreatedAt: String?,
            isKickActive: Boolean,
            isKickDvr: Boolean,
            isLiveStream: Boolean,
            useLiveChatDuringDvr: Boolean,
            hasDvrTwitchVod: Boolean,
            chatOffsetMs: Long,
        ): KickVodDialog {
            return KickVodDialog().apply {
                arguments = Bundle().apply {
                    putString(ARG_CHANNEL_LOGIN, channelLogin)
                    putString(ARG_TWITCH_CREATED_AT, twitchCreatedAt)
                    putBoolean(ARG_IS_KICK_ACTIVE, isKickActive)
                    putBoolean(ARG_IS_KICK_DVR, isKickDvr)
                    putBoolean(ARG_IS_LIVE_STREAM, isLiveStream)
                    putBoolean(ARG_USE_LIVE_CHAT_DVR, useLiveChatDuringDvr)
                    putBoolean(ARG_HAS_DVR_TWITCH_VOD, hasDvrTwitchVod)
                    putLong(ARG_CHAT_OFFSET_MS, chatOffsetMs)
                }
            }
        }

        fun formatOffset(offsetMs: Long): String {
            val sign = when {
                offsetMs > 0 -> "+"
                offsetMs < 0 -> "-"
                else -> ""
            }
            return "$sign${DateUtils.formatElapsedTime(abs(offsetMs) / 1000L)}"
        }

        fun parseTimestampMs(raw: String?): Long? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            Instant.parseOrNull(trimmed)?.toEpochMilliseconds()?.takeIf { it > 0L }?.let { return it }
            val isoCandidate = trimmed.replace(" ", "T").let {
                if (it.endsWith("Z") || it.contains("+")) it else "${it}Z"
            }
            return Instant.parseOrNull(isoCandidate)?.toEpochMilliseconds()?.takeIf { it > 0L }
        }

        fun extractChannelSlugFromUrl(url: String): String? {
            val regex = Regex("""https?://(?:www\.)?kick\.com/([a-zA-Z0-9_-]+)(?:/|$|\?)""", RegexOption.IGNORE_CASE)
            val match = regex.find(url) ?: return null
            val slug = match.groupValues[1].lowercase()
            return if (slug in setOf("categories", "browse", "following", "video", "videos", "api")) null else slug
        }
    }

    private enum class ResolverMode {
        NONE,
        FETCH_VOD_LIST,
        FETCH_LIVE_DVR,
        FETCH_LIVE_REALTIME,
        SNIFF_PAGE_M3U8,
    }

    private data class KickVodItem(
        val title: String,
        val uuid: String,
        val createdAtRaw: String?,
        val createdAtMs: Long?,
        val durationMs: Long,
        val isLive: Boolean,
        val sourceUrl: String?,
        val watchUrl: String,
    )

    private var _binding: DialogKickVodBinding? = null
    private val binding get() = _binding!!

    private var isLiveStream = false
    private var twitchCreatedAtMs: Long? = null
    private var resolverMode = ResolverMode.NONE
    private var pendingKickCreatedAtMs: Long? = null
    private var pendingChannelSlug: String? = null
    private var pendingIsDvr = false
    private var pendingStartAtBeginning = true
    private var resolvedAlready = false
    private var cfRetryCount = 0

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        _binding = DialogKickVodBinding.inflate(inflater, container, false)
        return binding.root
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val behavior = BottomSheetBehavior.from(view.parent as View)
        behavior.skipCollapsed = true
        behavior.state = BottomSheetBehavior.STATE_EXPANDED

        val args = requireArguments()
        val channelLogin = args.getString(ARG_CHANNEL_LOGIN).orEmpty()
        twitchCreatedAtMs = parseTimestampMs(args.getString(ARG_TWITCH_CREATED_AT))
        val isKickActive = args.getBoolean(ARG_IS_KICK_ACTIVE, false)
        val isKickDvr = args.getBoolean(ARG_IS_KICK_DVR, false)
        isLiveStream = args.getBoolean(ARG_IS_LIVE_STREAM, false)
        val useLiveChatDuringDvr = args.getBoolean(ARG_USE_LIVE_CHAT_DVR, false)
        val hasDvrTwitchVod = args.getBoolean(ARG_HAS_DVR_TWITCH_VOD, false)
        val initialOffset = args.getLong(ARG_CHAT_OFFSET_MS, 0L)

        with(binding) {
            kickChannelInput.setText(channelLogin)

            if (isLiveStream) {
                kickDialogTitle.setText(R.string.kick_live_title)
                kickChannelSectionLabel.setText(R.string.kick_live_channel_label)
                findKickVodsButton.visibility = View.GONE
                kickLiveActionsContainer.visibility = View.VISIBLE
                val showDvrSync = isKickActive && isKickDvr && hasDvrTwitchVod
                chatSyncSection.visibility = if (showDvrSync) View.VISIBLE else View.GONE
                if (showDvrSync) {
                    updateOffsetText(initialOffset)
                    toggleDvrChatModeButton.visibility = View.VISIBLE
                    toggleDvrChatModeButton.setText(
                        if (useLiveChatDuringDvr) R.string.kick_switch_to_synced_dvr_chat
                        else R.string.kick_switch_to_live_chat
                    )
                    toggleDvrChatModeButton.setOnClickListener {
                        (parentFragment as? PlayerFragment)?.toggleDvrChatMode()
                        dismiss()
                    }
                }
                kickStatusText.text = getString(
                    when {
                        isKickActive && isKickDvr && hasDvrTwitchVod && !useLiveChatDuringDvr -> R.string.kick_status_live_dvr_synced
                        isKickActive && isKickDvr -> R.string.kick_status_live_dvr_active
                        isKickActive -> R.string.kick_status_live_active
                        else -> R.string.kick_status_twitch_live
                    }
                )
                switchBackToTwitchButton.setText(R.string.kick_switch_back_twitch_live)
            } else {
                kickDialogTitle.setText(R.string.kick_vod_title)
                kickChannelSectionLabel.setText(R.string.kick_find_vods_label)
                findKickVodsButton.visibility = View.VISIBLE
                kickLiveActionsContainer.visibility = View.GONE
                chatSyncSection.visibility = View.VISIBLE
                toggleDvrChatModeButton.visibility = View.GONE
                kickStatusText.text = getString(
                    if (isKickActive) R.string.kick_status_active else R.string.kick_status_twitch
                )
                switchBackToTwitchButton.setText(R.string.kick_switch_back_twitch)
                updateOffsetText(initialOffset)
            }

            switchBackToTwitchButton.visibility = if (isKickActive) View.VISIBLE else View.GONE

            setupResolverWebView(kickResolverWebView)

            findKickVodsButton.setOnClickListener {
                val slug = kickChannelInput.text?.toString()?.trim()?.lowercase().orEmpty()
                if (slug.isBlank()) {
                    Toast.makeText(requireContext(), R.string.kick_enter_channel_toast, Toast.LENGTH_SHORT).show()
                } else {
                    startChannelRequest(slug, ResolverMode.FETCH_VOD_LIST, getString(R.string.kick_fetching_vods, slug))
                }
            }

            loadKickLiveDvrButton.setOnClickListener {
                val slug = kickChannelInput.text?.toString()?.trim()?.lowercase().orEmpty()
                if (slug.isBlank()) {
                    Toast.makeText(requireContext(), R.string.kick_enter_channel_toast, Toast.LENGTH_SHORT).show()
                } else {
                    startChannelRequest(slug, ResolverMode.FETCH_LIVE_DVR, getString(R.string.kick_fetching_live_dvr, slug))
                }
            }

            loadKickLiveRealtimeButton.setOnClickListener {
                val slug = kickChannelInput.text?.toString()?.trim()?.lowercase().orEmpty()
                if (slug.isBlank()) {
                    Toast.makeText(requireContext(), R.string.kick_enter_channel_toast, Toast.LENGTH_SHORT).show()
                } else {
                    startChannelRequest(slug, ResolverMode.FETCH_LIVE_REALTIME, getString(R.string.kick_fetching_live, slug))
                }
            }

            loadKickUrlButton.setOnClickListener {
                val input = kickUrlInput.text?.toString()?.trim().orEmpty()
                if (input.isBlank()) {
                    Toast.makeText(requireContext(), R.string.kick_enter_url_toast, Toast.LENGTH_SHORT).show()
                } else {
                    handleManualUrl(input)
                }
            }

            offsetMinus30.setOnClickListener { nudgeOffset(-30_000L) }
            offsetMinus5.setOnClickListener { nudgeOffset(-5_000L) }
            offsetMinus1.setOnClickListener { nudgeOffset(-1_000L) }
            offsetReset.setOnClickListener {
                (parentFragment as? PlayerFragment)?.resetChatOffset()
                updateOffsetText(0L)
            }
            offsetPlus1.setOnClickListener { nudgeOffset(1_000L) }
            offsetPlus5.setOnClickListener { nudgeOffset(5_000L) }
            offsetPlus30.setOnClickListener { nudgeOffset(30_000L) }

            switchBackToTwitchButton.setOnClickListener {
                (parentFragment as? PlayerFragment)?.switchBackToTwitch()
                dismiss()
            }
        }
    }

    private fun nudgeOffset(deltaMs: Long) {
        val player = parentFragment as? PlayerFragment ?: return
        player.adjustChatOffset(deltaMs)
        updateOffsetText(player.getChatOffsetMs())
    }

    private fun updateOffsetText(offsetMs: Long) {
        if (_binding == null) return
        binding.chatOffsetValueText.text = getString(R.string.kick_chat_offset_value, formatOffset(offsetMs))
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupResolverWebView(webView: WebView) {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            userAgentString = DESKTOP_USER_AGENT
        }
        webView.addJavascriptInterface(KickJsBridge(), "KickBridge")
        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val url = request?.url?.toString() ?: return super.shouldInterceptRequest(view, request)
                if ((resolverMode == ResolverMode.SNIFF_PAGE_M3U8 || resolverMode == ResolverMode.FETCH_LIVE_REALTIME) &&
                    !resolvedAlready &&
                    isPlayableKickM3u8(url)
                ) {
                    resolvedAlready = true
                    val cookies = CookieManager.getInstance().getCookie("https://kick.com")
                    view?.post {
                        onM3u8Resolved(url, cookies, pendingKickCreatedAtMs, pendingIsDvr, pendingStartAtBeginning)
                    }
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (_binding == null || view == null || url == null || resolvedAlready) return
                executeModeJs(view, url)
            }
        }
    }

    private fun executeModeJs(view: WebView, url: String) {
        when (resolverMode) {
            ResolverMode.FETCH_VOD_LIST, ResolverMode.FETCH_LIVE_DVR -> {
                if (url.startsWith("https://kick.com/")) {
                    val slug = pendingChannelSlug ?: return
                    val js = """
                        (function() {
                            fetch('https://kick.com/api/v2/channels/$slug/videos', { credentials: 'include' })
                                .then(function(r) { return r.text(); })
                                .then(function(txt) { KickBridge.onVideosJson(txt); })
                                .catch(function(e) { KickBridge.onRequestError(String(e)); });
                        })();
                    """.trimIndent()
                    view.evaluateJavascript(js, null)
                }
            }
            ResolverMode.FETCH_LIVE_REALTIME -> {
                if (url.startsWith("https://kick.com/")) {
                    val slug = pendingChannelSlug ?: return
                    val js = """
                        (function() {
                            fetch('https://kick.com/api/v2/channels/$slug', { credentials: 'include' })
                                .then(function(r) { return r.text(); })
                                .then(function(txt) { KickBridge.onChannelJson(txt); })
                                .catch(function(e) { KickBridge.onRequestError(String(e)); });
                        })();
                    """.trimIndent()
                    view.evaluateJavascript(js, null)
                }
            }
            ResolverMode.SNIFF_PAGE_M3U8 -> {
                val js = """
                    (function() {
                        try {
                            var html = document.documentElement.innerHTML;
                            var m = html.match(/https?:\\\/\\\/[^"'\\s]+master\.m3u8[^"'\\s]*/i)
                                || html.match(/https?:\/\/[^"'\s]+master\.m3u8[^"'\s]*/i)
                                || html.match(/https?:\\\/\\\/[^"'\\s]+live-video\.net[^"'\\s]+\.m3u8[^"'\\s]*/i)
                                || html.match(/https?:\/\/[^"'\s]+live-video\.net[^"'\s]+\.m3u8[^"'\s]*/i);
                            if (m && m[0]) {
                                KickBridge.onM3u8Found(m[0].replace(/\\\//g, '/'));
                            }
                        } catch (e) {}
                    })();
                """.trimIndent()
                view.evaluateJavascript(js, null)
            }
            ResolverMode.NONE -> Unit
        }
    }

    private fun scheduleCloudflareRetryOrFail() {
        if (_binding == null || !isAdded || resolvedAlready) return
        if (cfRetryCount < 1 && resolverMode != ResolverMode.NONE) {
            cfRetryCount += 1
            binding.kickResolverWebView.postDelayed({
                if (_binding != null && isAdded && !resolvedAlready && resolverMode != ResolverMode.NONE) {
                    val currentUrl = binding.kickResolverWebView.url ?: "https://kick.com/${pendingChannelSlug.orEmpty()}"
                    executeModeJs(binding.kickResolverWebView, currentUrl)
                }
            }, 2500L)
        } else {
            resolverMode = ResolverMode.NONE
            setLoading(false, getString(R.string.kick_cloudflare_retry_hint))
        }
    }

    private fun isPlayableKickM3u8(url: String): Boolean {
        val lower = url.lowercase()
        return lower.contains(".m3u8") && !lower.contains("ads") && (
            lower.contains("master.m3u8") ||
                lower.contains("stream.kick.com") ||
                lower.contains("live-video.net") ||
                lower.contains("playback")
            )
    }

    private fun startChannelRequest(slug: String, mode: ResolverMode, loadingMsg: String) {
        resolverMode = mode
        resolvedAlready = false
        cfRetryCount = 0
        pendingChannelSlug = slug
        pendingKickCreatedAtMs = null
        pendingIsDvr = mode == ResolverMode.FETCH_LIVE_DVR
        pendingStartAtBeginning = mode != ResolverMode.FETCH_LIVE_REALTIME
        binding.kickVodListContainer.removeAllViews()
        setLoading(true, loadingMsg)
        binding.kickResolverWebView.loadUrl("https://kick.com/$slug")
    }

    private fun handleManualUrl(input: String) {
        val cleaned = input.trim()
        if (cleaned.contains(".m3u8", ignoreCase = true)) {
            val cookies = CookieManager.getInstance().getCookie("https://kick.com")
            val isLivePlayback = cleaned.contains("live-video.net", ignoreCase = true) && !cleaned.contains("video/v1/vod", ignoreCase = true)
            val dvr = isLiveStream && !isLivePlayback
            onM3u8Resolved(cleaned, cookies, null, dvr, !isLivePlayback)
            return
        }
        val targetUrl = if (cleaned.startsWith("http://") || cleaned.startsWith("https://")) {
            cleaned
        } else {
            "https://$cleaned"
        }
        if (!targetUrl.contains("/videos/", ignoreCase = true)) {
            val slug = extractChannelSlugFromUrl(targetUrl)
            if (slug != null) {
                startChannelRequest(
                    slug = slug,
                    mode = if (isLiveStream) ResolverMode.FETCH_LIVE_DVR else ResolverMode.FETCH_LIVE_REALTIME,
                    loadingMsg = getString(R.string.kick_fetching_live, slug),
                )
                return
            }
        }
        resolveKickPageM3u8(targetUrl, null, isDvr = isLiveStream, startAtBeginning = true)
    }

    private fun resolveKickPageM3u8(vodPageUrl: String, createdAtMs: Long?, isDvr: Boolean, startAtBeginning: Boolean) {
        resolverMode = ResolverMode.SNIFF_PAGE_M3U8
        resolvedAlready = false
        cfRetryCount = 0
        pendingKickCreatedAtMs = createdAtMs
        pendingIsDvr = isDvr
        pendingStartAtBeginning = startAtBeginning
        setLoading(true, getString(R.string.kick_resolving_stream))
        binding.kickResolverWebView.loadUrl(vodPageUrl)
    }

    private fun onM3u8Resolved(
        m3u8Url: String,
        cookies: String?,
        kickCreatedAtMs: Long?,
        isDvr: Boolean,
        startAtBeginning: Boolean,
    ) {
        if (_binding == null || !isAdded) return
        resolverMode = ResolverMode.NONE
        setLoading(false, null)
        binding.kickResolverWebView.stopLoading()
        (parentFragment as? PlayerFragment)?.switchToKickStream(
            m3u8Url = m3u8Url,
            cookie = cookies,
            kickCreatedAtMs = kickCreatedAtMs,
            isDvr = isDvr,
            startAtBeginning = startAtBeginning,
        )
        dismiss()
    }

    private fun setLoading(loading: Boolean, message: String?) {
        if (_binding == null) return
        binding.kickLoadingProgress.visibility = if (loading) View.VISIBLE else View.GONE
        binding.kickLoadingStatus.visibility = if (!message.isNullOrBlank()) View.VISIBLE else View.GONE
        binding.kickLoadingStatus.text = message.orEmpty()
        binding.findKickVodsButton.isEnabled = !loading
        binding.loadKickUrlButton.isEnabled = !loading
        binding.loadKickLiveDvrButton.isEnabled = !loading
        binding.loadKickLiveRealtimeButton.isEnabled = !loading
    }

    private fun parseVodItems(slug: String, jsonText: String): List<KickVodItem> {
        val array = JSONArray(jsonText)
        val items = mutableListOf<KickVodItem>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            val videoObj = obj.optJSONObject("video")
            val uuid = videoObj?.optString("uuid").orEmpty()
            if (uuid.isBlank()) continue
            val title = obj.optString("session_title").ifBlank { "Kick VOD" }
            val createdRaw = obj.optString("created_at").ifBlank { obj.optString("start_time") }
            val createdMs = parseTimestampMs(createdRaw)
            val durationMs = obj.optLong("duration", 0L)
            val isLive = obj.optBoolean("is_live", false)
            val source = obj.optString("source").takeIf { it.contains(".m3u8", ignoreCase = true) }
            items.add(
                KickVodItem(
                    title = title,
                    uuid = uuid,
                    createdAtRaw = createdRaw,
                    createdAtMs = createdMs,
                    durationMs = durationMs,
                    isLive = isLive,
                    sourceUrl = source,
                    watchUrl = "https://kick.com/$slug/videos/$uuid",
                )
            )
        }
        return items
    }

    private fun handleLiveDvrVideos(slug: String, jsonText: String) {
        if (_binding == null || !isAdded) return
        try {
            val items = parseVodItems(slug, jsonText)
            val liveVod = items.firstOrNull { it.isLive } ?: items.firstOrNull()
            if (liveVod == null) {
                resolverMode = ResolverMode.NONE
                setLoading(false, getString(R.string.kick_no_live_dvr_found))
                return
            }
            if (!liveVod.sourceUrl.isNullOrBlank()) {
                val cookies = CookieManager.getInstance().getCookie("https://kick.com")
                onM3u8Resolved(
                    m3u8Url = liveVod.sourceUrl,
                    cookies = cookies,
                    kickCreatedAtMs = liveVod.createdAtMs,
                    isDvr = true,
                    startAtBeginning = true,
                )
            } else {
                resolveKickPageM3u8(
                    vodPageUrl = liveVod.watchUrl,
                    createdAtMs = liveVod.createdAtMs,
                    isDvr = true,
                    startAtBeginning = true,
                )
            }
        } catch (_: Exception) {
            resolverMode = ResolverMode.NONE
            setLoading(false, getString(R.string.kick_parse_error))
        }
    }

    private fun handleChannelLiveJson(jsonText: String) {
        if (_binding == null || !isAdded || resolvedAlready) return
        try {
            val obj = JSONObject(jsonText)
            val playbackUrl = obj.optString("playback_url").takeIf { it.contains(".m3u8", ignoreCase = true) }
            val livestream = obj.optJSONObject("livestream")
            if (livestream == null && playbackUrl == null) {
                resolverMode = ResolverMode.NONE
                setLoading(false, getString(R.string.kick_channel_offline))
                return
            }
            if (playbackUrl != null) {
                resolvedAlready = true
                val cookies = CookieManager.getInstance().getCookie("https://kick.com")
                onM3u8Resolved(
                    m3u8Url = playbackUrl,
                    cookies = cookies,
                    kickCreatedAtMs = null,
                    isDvr = false,
                    startAtBeginning = false,
                )
            } else {
                resolverMode = ResolverMode.SNIFF_PAGE_M3U8
                pendingIsDvr = false
                pendingStartAtBeginning = false
                setLoading(true, getString(R.string.kick_resolving_stream))
            }
        } catch (_: Exception) {
            scheduleCloudflareRetryOrFail()
        }
    }

    private fun renderVodList(slug: String, jsonText: String) {
        if (_binding == null || !isAdded) return
        resolverMode = ResolverMode.NONE
        setLoading(false, null)
        try {
            val items = parseVodItems(slug, jsonText)
            if (items.isEmpty()) {
                binding.kickLoadingStatus.visibility = View.VISIBLE
                binding.kickLoadingStatus.text = getString(R.string.kick_no_vods_found)
                return
            }

            val closestUuid = twitchCreatedAtMs?.let { twMs ->
                items.filter { it.createdAtMs != null }
                    .minByOrNull { abs(it.createdAtMs!! - twMs) }
                    ?.takeIf { abs(it.createdAtMs!! - twMs) <= 6L * 3600_000L }
                    ?.uuid
            }

            val container = binding.kickVodListContainer
            container.removeAllViews()
            val dp12 = (12 * resources.displayMetrics.density).toInt()
            val dp8 = (8 * resources.displayMetrics.density).toInt()

            items.take(10).forEach { item ->
                val row = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(dp12, dp8, dp12, dp8)
                    val outValue = android.util.TypedValue()
                    context.theme.resolveAttribute(android.R.attr.selectableItemBackground, outValue, true)
                    setBackgroundResource(outValue.resourceId)
                    isClickable = true
                    isFocusable = true
                }
                val isMatch = item.uuid == closestUuid
                val prefix = when {
                    item.isLive -> "[LIVE DVR] "
                    isMatch -> "[Closest match] "
                    else -> ""
                }
                val titleView = TextView(requireContext()).apply {
                    text = "$prefix${item.title}"
                    maxLines = 2
                }
                val durationText = if (item.durationMs > 0L) {
                    DateUtils.formatElapsedTime(item.durationMs / 1000L)
                } else {
                    ""
                }
                val offsetPreview = if (item.createdAtMs != null && twitchCreatedAtMs != null) {
                    " • Auto offset ${formatOffset(item.createdAtMs - twitchCreatedAtMs!!)}"
                } else {
                    ""
                }
                val metaView = TextView(requireContext()).apply {
                    text = listOfNotNull(
                        item.createdAtRaw?.take(16)?.replace("T", " "),
                        durationText.takeIf { it.isNotBlank() }
                    ).joinToString(" • ") + offsetPreview
                    textSize = 12f
                    alpha = 0.75f
                }
                row.addView(titleView)
                row.addView(metaView)
                row.setOnClickListener {
                    if (!item.sourceUrl.isNullOrBlank()) {
                        val cookies = CookieManager.getInstance().getCookie("https://kick.com")
                        onM3u8Resolved(item.sourceUrl, cookies, item.createdAtMs, isDvr = item.isLive, startAtBeginning = true)
                    } else {
                        resolveKickPageM3u8(item.watchUrl, item.createdAtMs, isDvr = item.isLive, startAtBeginning = true)
                    }
                }
                container.addView(row)
            }
        } catch (_: Exception) {
            binding.kickLoadingStatus.visibility = View.VISIBLE
            binding.kickLoadingStatus.text = getString(R.string.kick_parse_error)
        }
    }

    private inner class KickJsBridge {
        @JavascriptInterface
        fun onVideosJson(jsonText: String) {
            val slug = pendingChannelSlug ?: return
            val mode = resolverMode
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                val trimmed = jsonText.trim()
                val arrayJson = when {
                    trimmed.startsWith("[") -> trimmed
                    trimmed.startsWith("{") -> try {
                        JSONObject(trimmed).optJSONArray("data")?.toString()
                    } catch (_: Exception) {
                        null
                    }
                    else -> null
                }
                if (arrayJson == null) {
                    scheduleCloudflareRetryOrFail()
                    return@runOnUiThread
                }
                if (mode == ResolverMode.FETCH_LIVE_DVR) {
                    handleLiveDvrVideos(slug, arrayJson)
                } else {
                    renderVodList(slug, arrayJson)
                }
            }
        }

        @JavascriptInterface
        fun onChannelJson(jsonText: String) {
            activity?.runOnUiThread {
                if (!isAdded || _binding == null || resolvedAlready) return@runOnUiThread
                val trimmed = jsonText.trim()
                if (trimmed.startsWith("{")) {
                    handleChannelLiveJson(trimmed)
                } else {
                    scheduleCloudflareRetryOrFail()
                }
            }
        }

        @JavascriptInterface
        fun onRequestError(error: String) {
            activity?.runOnUiThread {
                if (!isAdded || _binding == null) return@runOnUiThread
                scheduleCloudflareRetryOrFail()
            }
        }

        @JavascriptInterface
        fun onM3u8Found(url: String) {
            activity?.runOnUiThread {
                if (!isAdded || _binding == null || resolvedAlready) return@runOnUiThread
                if (isPlayableKickM3u8(url)) {
                    resolvedAlready = true
                    val cookies = CookieManager.getInstance().getCookie("https://kick.com")
                    onM3u8Resolved(url, cookies, pendingKickCreatedAtMs, pendingIsDvr, pendingStartAtBeginning)
                }
            }
        }
    }

    override fun onDestroyView() {
        _binding?.kickResolverWebView?.apply {
            stopLoading()
            destroy()
        }
        _binding = null
        super.onDestroyView()
    }
}
