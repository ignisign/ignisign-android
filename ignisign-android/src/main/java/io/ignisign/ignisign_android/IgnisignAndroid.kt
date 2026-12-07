package io.ignisign.ignisign_android

import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.util.Log
import android.webkit.*
import com.google.gson.JsonObject
import io.ignisign.ignisign_android.public.IgnisignDocumentPrivateFileDto
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

private val ignisignHost = Regex("^([a-z0-9-]+\\.)*ignisign\\.io$")

/**
 * HTTPS hosts under ignisign.io, read from the raw authority.
 *
 * Android 8.0 and older [android.net.Uri.getHost] / [android.net.Uri.getUserInfo]
 * disagree on an authority that has both userinfo and a port. An OPEN_URL
 * bridge message such as `https://ignisign.io:443@evil.example/` could then
 * pass the allowlist while the WebView loaded the foreign host. Userinfo is
 * rejected, and the host must match [ignisignHost] exactly.
 */
internal fun isIgnisignHttpsUrl(url: String): Boolean {
    if (url.isEmpty() || url.any { it.isISOControl() || it == ' ' }) return false
    val schemeSep = url.indexOf(':')
    if (schemeSep != 5 || !url.regionMatches(0, "https", 0, 5, ignoreCase = true)) return false
    if (!url.startsWith("://", schemeSep)) return false

    val authStart = schemeSep + 3
    var authEnd = url.length
    for (i in authStart until url.length) {
        val c = url[i]
        if (c == '/' || c == '?' || c == '#') {
            authEnd = i
            break
        }
    }
    if (authEnd == authStart) return false

    var hostEnd = authEnd
    var portStart = -1
    for (i in authStart until authEnd) {
        val c = url[i]
        if (c == ':') {
            if (portStart != -1) return false
            hostEnd = i
            portStart = i + 1
            continue
        }
        val inHost = portStart == -1
        val allowed = if (inHost) {
            c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '.' || c == '-'
        } else {
            c in '0'..'9'
        }
        if (!allowed) return false
    }
    if (hostEnd == authStart) return false

    if (portStart != -1) {
        if (portStart >= authEnd || url[portStart] == '0') return false
        var port = 0
        for (i in portStart until authEnd) {
            port = port * 10 + (url[i] - '0')
            if (port > 65535) return false
        }
    }

    return ignisignHost.matches(url.substring(authStart, hostEnd).lowercase(Locale.US))
}

data class IgnisignSignatureSessionDimensions (
    var width: String,
    var height: String
)

enum class IgnisignJsEvents {
    IGNISIGN_LOADED,
    IFRAME_TOO_SMALL
}

data class IgnisignJSSignatureSessionsDisplayOptions (
    var showTitle: Boolean,
    var showDescription: Boolean,
    var darkMode: Boolean = false,
    var forceLanguage: IgnisignSignatureLanguages,
    var forceShowDocumentInformations: Boolean = false
) {
    fun convertToQueryString(): String {
        val propertiesMap = mapOf(
            "showTitle" to showTitle,
            "showDescription" to showDescription,
            "darkMode" to darkMode,
            "forceLanguage" to forceLanguage?.name,
            "forceShowDocumentInformations" to forceShowDocumentInformations
        )

        return propertiesMap.entries
            .filter { it.value != null }
            .joinToString("&") { "${it.key}=${it.value}" }
    }
}

data class IgnisignInitParams (
    var idFrame: String,
    var signatureRequestId: String,
    var signerId: String,
    var signatureSessionToken: String,
    var signerAuthSecret: String,
    var sessionCallbacks: ISessionCallbacks,
    var closeOnFinish: Boolean,
    var dimensions: IgnisignSignatureSessionDimensions,
    var displayOptions: IgnisignJSSignatureSessionsDisplayOptions
)

class IgnisignAndroid: WebView, IJSEventListener {
    private val TAG: String = "IgnisignAndroid"
    private val IGNISIGN_CLIENT_SIGN_URL = "https://sign.ignisign.io"

    lateinit var appId: String
    lateinit var env: IgnisignApplicationEnv

    lateinit var idFrame: String
    lateinit var ignisignClientSignUrl: String
    lateinit var signatureRequestId: String
    lateinit var signerId: String
    lateinit var signatureSessionToken: String
    lateinit var signerAuthToken: String
    lateinit var sessionCallbacks: ISessionCallbacks
    var closeOnFinish: Boolean = true
    lateinit var dimensions: IgnisignSignatureSessionDimensions
    lateinit var displayOptions: IgnisignJSSignatureSessionsDisplayOptions

    private val IFRAME_MIN_WIDTH  = 200;
    private val IFRAME_MIN_HEIGHT = 400;

    // SECURITY: Debug should be controlled by BuildConfig, not hardcoded
    // For now set to false to prevent production logging
    private val debug = false

    // Checked by the JS bridge. Only the origin-checked main-frame listener receives it.
    // Volatile: written on the UI thread, read on the WebView JavaBridge thread.
    @Volatile
    private var bridgeToken: String? = null

    constructor(context: Context) : super(context) {}
    constructor(context: Context, attrs: AttributeSet) : super(context, attrs) {}
    constructor(context: Context, attrs: AttributeSet, defStyleAttr: Int) : super(context, attrs, defStyleAttr) {}

    fun debugPrint(message: String) {
        if (debug) {
            Log.d(TAG, message)
        }
    }

    fun setValues(appId: String, env: IgnisignApplicationEnv, ignisignClientSignUrl: String? = null) {
        this.appId = appId
        this.env = env
        if (ignisignClientSignUrl != null) {
            this.ignisignClientSignUrl = ignisignClientSignUrl
        } else {
            this.ignisignClientSignUrl = Config.defaultIgnisignClientSignUrl
        }
    }

    fun initSignatureSession(initParams: IgnisignInitParams) {
        // SECURITY: Configure WebView with security best practices
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        @Suppress("DEPRECATION")
        settings.allowFileAccessFromFileURLs = false
        @Suppress("DEPRECATION")
        settings.allowUniversalAccessFromFileURLs = false
        settings.javaScriptCanOpenWindowsAutomatically = false
        settings.setSupportMultipleWindows(false)
        settings.setGeolocationEnabled(false)
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            settings.safeBrowsingEnabled = true
        }
        
        // Redact sensitive params from logs
        val safeParams = initParams.copy(
            signatureSessionToken = "[REDACTED]",
            signerAuthSecret = "[REDACTED]"
        )
        debugPrint("trace initSignatureSession : params: " + safeParams.toString())

        this.idFrame = initParams.idFrame
        this.signerId = initParams.signerId
        this.signatureRequestId = initParams.signatureRequestId
        this.closeOnFinish = initParams.closeOnFinish
        this.displayOptions = initParams.displayOptions

        this.signerAuthToken = initParams.signerAuthSecret
        this.signatureSessionToken = initParams.signatureSessionToken
        this.sessionCallbacks = initParams.sessionCallbacks
        this.dimensions = initParams.dimensions

        this.ignisignClientSignUrl = IGNISIGN_CLIENT_SIGN_URL
        bridgeToken = newBridgeToken()

        val signatureSessionLink = getUrlSessionLink(signatureRequestId, signerId, signatureSessionToken, signerAuthToken, displayOptions)

        // SECURITY: Redact sensitive parameters from logs
        val safeLink = signatureSessionLink.replace(Regex("token=[^&]+"), "token=[REDACTED]")
            .replace(Regex("signerSecret=[^&]+"), "signerSecret=[REDACTED]")
        debugPrint("trace session link : " + safeLink)

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                // API 24+. Do not delegate to super: its default calls the String
                // overload, which cannot tell a subframe from the main frame.
                // Subframes stay unfiltered so embedded identity providers can load.
                val url = request?.url?.toString() ?: return true
                if (request.isForMainFrame) {
                    return handleMainFrameNavigation(url)
                }
                return false
            }

            @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
            @Deprecated("Deprecated in API 24. Required for API 21-23, which have no frame flag.")
            override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean {
                if (url == null || url.isEmpty()) return true
                return handleMainFrameNavigation(url)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url == null || !isIgnisignHttpsUrl(url)) return
                injectOriginCheckedBridge()
            }
        }

        debugPrint("trace webview - display iFrame with id : " + idFrame)

        val jsInterface = JavaScriptInterface()
        jsInterface.listener = this
        addJavascriptInterface(jsInterface, "AndroidInterface")
        if (!isIgnisignHttpsUrl(signatureSessionLink)) {
            debugPrint("refusing to open a session URL outside IgniSign")
            return
        }
        loadUrl(signatureSessionLink)
    }

    public fun cancelSignatureSession() {
        closeIFrame()
    }

    /*** private ***/

    private fun closeIFrame() {
        CoroutineScope(Dispatchers.Main).launch {
            loadUrl("")
            destroy()
        }
    }

    private class JavaScriptInterface {
        lateinit var listener: IJSEventListener
        @JavascriptInterface
        fun onMessageReceived(token: String?, message: String?) {
            val host = listener as? IgnisignAndroid ?: return
            if (!host.bridgeTokenMatches(token)) return
            if (message == null || message.isEmpty()) return
            host.handleEvent(message)
        }
    }

    override fun handleEvent(message: String) {
        try {
        val args = jsonToMap(message)
        debugPrint("trace webview : map args : " + args)
        if (args.containsKey("type") && args.containsKey("data")) {
            val type = args["type"]
            val data = args["data"] as Map<String, Any>
            if (type == IgnisignBroadcastableActions.NEED_PRIVATE_FILE_URL.name) {
                debugPrint("trace webview - case private file url")
                val documentId = data["documentId"] as? String
                val externalDocumentId = data["externalDocumentId"] as? String
                val privateFileRequestDto = documentId?.let {
                    IgnisignBroadcastableActionPrivateFileRequestDto.PrivateFileRequestData(
                        documentId = it,
                        externalDocumentId = externalDocumentId
                    )
                }?.let {
                    IgnisignBroadcastableActionPrivateFileRequestDto(
                        type = IgnisignBroadcastableActions.NEED_PRIVATE_FILE_URL,
                        data = it
                    )
                }

                if (privateFileRequestDto != null) {
                    managePrivateFileInfoProvisioning(privateFileRequestDto)
                }
            }  else if (type == IgnisignBroadcastableActions.OPEN_URL.name) {
                debugPrint( "trace webview - case open url")
                val url = data["url"] as? String
                if (url != null) {
                    // SECURITY: never load javascript:/file:/foreign URLs requested via postMessage
                    if (isIgnisignHttpsUrl(url)) {
                        post { loadUrl(url) }
                    } else {
                        openExternally(url)
                    }
                }
            } else if(type == IgnisignBroadcastableActions.SIGNATURE_FINALIZED.name) {
                debugPrint("trace webview - case finalized")
                val signatureIds = data["signatureIds"]?.let { convertAnyToStringList(it) }
                val signatureRequestDto = signatureIds?.let {
                    IgnisignBroadcastableActionSignatureFinalizedDto.SignatureFinalizedData(
                        signatureIds = it
                    )
                }?.let {
                    IgnisignBroadcastableActionSignatureFinalizedDto(
                        type = IgnisignBroadcastableActions.SIGNATURE_FINALIZED,
                        data = it
                    )
                }

                if (signatureRequestDto != null) {
                    finalizeSignatureRequest(signatureRequestDto)
                }
            } else if (type == IgnisignBroadcastableActions.SIGNATURE_ERROR.name) {
                debugPrint("trace webview - case error")
                var errorCode = ""
                (data["errorCode"] as? String).let {
                    if (it != null) {
                        errorCode = it
                    }
                }
                val errorContext = data["errorContext"] as? Any

                debugPrint("trace errorCode : " + errorCode)
                debugPrint("trace errorContext : " + errorCode)

                val signatureErrorDto = IgnisignBroadcastableActionSignatureErrorDto(
                    type = IgnisignBroadcastableActions.SIGNATURE_ERROR,
                    data = IgnisignBroadcastableActionSignatureErrorDto.SignatureErrorData(
                        errorCode = errorCode,
                        errorContext = errorContext
                    )
                )
                manageSignatureRequestError(signatureErrorDto)

            }
        } else if (args.containsKey("type") && (!args.containsKey("data") || (args.containsKey("data") && (args["data"] as? Map<String, Any>)?.entries?.isEmpty() == true))) {
            sessionCallbacks.handleSignatureSessionError(
                "IGNISIGN_JS_HANDLE_EVENT_ERROR",
                args,
                signerId,
                signatureRequestId
            )
        }
        } catch (ignored: Exception) {
            debugPrint("rejected bridge message")
        }
    }

    private fun managePrivateFileInfoProvisioning(action: IgnisignBroadcastableActionPrivateFileRequestDto) { //Ignisign Broadcastble Action
        val documentId = action.data.documentId
        val externalDocumentId = action.data.externalDocumentId

        if (documentId != null && externalDocumentId != null) {
            sessionCallbacks.handlePrivateFileInfoProvisioning(
                documentId,
                externalDocumentId,
                signerId,
                signatureRequestId
            )
        }

        if (closeOnFinish) {
            closeIFrame()
        }
    }

    private fun finalizeSignatureRequest(action: IgnisignBroadcastableActionSignatureFinalizedDto) {
        val signatureIds = action.data.signatureIds
        if (signatureIds != null) {
            sessionCallbacks.handleSignatureSessionFinalized(
                signatureIds,
                signerId,
                signatureRequestId
            )
        }

        if (closeOnFinish) {
            closeIFrame()
        }
    }

    private fun manageSignatureRequestError(action: IgnisignBroadcastableActionSignatureErrorDto) {
        var errorCode = action.data.errorCode
        var errorContext = action.data.errorContext

        if (errorCode != null /*&& errorContext != null*/) {
            sessionCallbacks.handleSignatureSessionError(
                errorCode,
                errorContext,
                signerId,
                signatureRequestId
            )
        }

        if (closeOnFinish) {
            closeIFrame()
        }
    }

    private fun convertAnyToStringList(value: Any): List<String>? {
        return when (value) {
            is Array<*> -> value.filterIsInstance<String>()
            is List<*> -> value.filterIsInstance<String>()
            is String -> listOf(value)
            else -> null
        }
    }

    private fun getUrlSessionLink(signatureRequestId: String, signerId: String, signatureSessionToken: String, signerAuthSecret: String, displayOptions: IgnisignJSSignatureSessionsDisplayOptions): String {
        val requestId = android.net.Uri.encode(signatureRequestId)
        val signer = android.net.Uri.encode(signerId)
        val token = android.net.Uri.encode(signatureSessionToken)
        val secret = android.net.Uri.encode(signerAuthSecret)
        return "${this.ignisignClientSignUrl}/signature-requests/$requestId/signers/$signer/sign?token=$token&signerSecret=$secret&${displayOptions.convertToQueryString()}"
    }

    private fun newBridgeToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val hex = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            hex.append("%02x".format(b))
        }
        return hex.toString()
    }

    private fun bridgeTokenMatches(presented: String?): Boolean {
        val expected = bridgeToken ?: return false
        if (presented == null) return false
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            presented.toByteArray(Charsets.UTF_8)
        )
    }

    /**
     * Installs the postMessage forwarder in the main frame. The token stays in that
     * closure, so a cross-origin iframe that can see AndroidInterface still cannot use it.
     */
    private fun injectOriginCheckedBridge() {
        val token = bridgeToken ?: return
        val script = "(function(){" +
            "if(window.__ignisignBridgeInstalled)return;" +
            "window.__ignisignBridgeInstalled=true;" +
            "var bridgeToken='" + token + "';" +
            "function receiveMessage(event){" +
            "if(!/^https:\\/\\/([a-z0-9-]+\\.)*ignisign\\.io$/.test(event.origin))return;" +
            "AndroidInterface.onMessageReceived(bridgeToken, JSON.stringify(event.data));" +
            "}" +
            "window.addEventListener('message', receiveMessage, false);" +
            "})();"
        evaluateJavascript(script, null)
    }

    /**
     * @return true when the WebView must not load [url].
     */
    private fun handleMainFrameNavigation(url: String): Boolean {
        if (isIgnisignHttpsUrl(url)) return false
        openExternally(url)
        return true
    }

    /**
     * Opens an http(s) URL outside the WebView (system browser). Other schemes are dropped.
     */
    private fun openExternally(url: String) {
        try {
            if (url.any { it.isISOControl() }) return
            val uri = android.net.Uri.parse(url)
            if (!uri.isHierarchical) return
            if (!uri.userInfo.isNullOrEmpty()) return
            val scheme = uri.scheme?.toLowerCase(Locale.US) ?: return
            if (scheme != "https" && scheme != "http") return
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW, uri)
            intent.addCategory(android.content.Intent.CATEGORY_BROWSABLE)
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        } catch (ignored: Exception) {
            debugPrint("Unable to open URL externally")
        }
    }

    private fun jsonToMap(json: String): Map<String, Any> {
        val gson = Gson()
        val type = object : TypeToken<Map<String, Any>>() {}.type
        return gson.fromJson(json, type)
    }
}