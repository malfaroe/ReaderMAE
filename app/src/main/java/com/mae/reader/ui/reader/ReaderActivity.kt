package com.mae.reader.ui.reader

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Base64
import android.view.ActionMode
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.GestureDetectorCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.lifecycleScope
import com.mae.reader.databinding.ActivityReaderBinding
import com.mae.reader.epub.EpubBook
import com.mae.reader.epub.TocEntry
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import org.json.JSONObject
import kotlin.math.roundToInt

class ReaderActivity : AppCompatActivity() {

    private lateinit var binding: ActivityReaderBinding
    private val vm: ReaderViewModel by viewModels()
    private lateinit var gestureDetector: GestureDetectorCompat

    private var bookCache: EpubBook? = null
    private var uiVisible = true
    private var selectionMode: ActionMode? = null

    // Física de paginación en px físicos enteros — sin drift acumulativo
    private var density = 1f
    private var lineHeightPx = 0
    private var lineHeightCss = 30.0
    private var pageHeightPx = 0
    private var pageHeightCss = 0.0

    private var totalPages = 1
    private var currentPage = 0
    private var restorePageOnLoad: Int? = null
    private var goToLastPageOnLoad = false
    private var pendingTocEntry: TocEntry? = null

    private var fontSize = 18
    private var currentChapterHtml = ""

    companion object {
        const val TARGET_LINE_H = 30
        const val EXTRA_URI = "extra_uri"

        fun start(activity: AppCompatActivity, uri: Uri) {
            activity.startActivity(
                Intent(activity, ReaderActivity::class.java).putExtra(EXTRA_URI, uri)
            )
        }
    }

    // ── Lifecycle ──────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityReaderBinding.inflate(layoutInflater)
        setContentView(binding.root)

        density = resources.displayMetrics.density

        showLoading("Abriendo libro…")
        setupWebView()
        setupGestures()
        setupButtons()
        observeState()

        val uri = intent.data ?: intent.getParcelableExtra<Uri>(EXTRA_URI)
        if (uri != null) vm.loadBook(uri)
    }

    override fun onPause() {
        super.onPause()
        vm.savePosition(currentPage)
    }

    // ── WebView ────────────────────────────────────────────────────────────

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        binding.webView.apply {
            settings.javaScriptEnabled = true
            settings.builtInZoomControls = false
            settings.setSupportZoom(false)
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(0xFF000000.toInt())
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView, url: String) {
                    view.postDelayed({ measurePagesAndRestore(view) }, 250)
                }
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = true
                @Deprecated("Android < 7 solo llama a esta variante")
                override fun shouldOverrideUrlLoading(view: WebView, url: String) = true
            }
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.KITKAT) addJavascriptInterface(JsBridge(), "MAEBridge")
        }
        binding.webView.post { fitWebViewToLineGrid() }
    }

    // evaluateJavascript existe desde Android 4.4; antes el resultado vuelve por un puente JS.
    private val jsCallbacks = HashMap<Int, (String?) -> Unit>()
    private var nextJsId = 0

    private inner class JsBridge {
        @JavascriptInterface
        fun result(id: Int, value: String?) {
            runOnUiThread { jsCallbacks.remove(id)?.invoke(value) }
        }
    }

    private fun runJs(js: String, callback: ((String?) -> Unit)? = null) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT) {
            binding.webView.evaluateJavascript(js, callback?.let { cb -> ValueCallback<String> { cb(it) } })
            return
        }
        val id = nextJsId++
        if (callback != null) jsCallbacks[id] = callback
        // En Base64 para que loadUrl no decodifique los % del script; escape+decodeURIComponent recupera el UTF-8
        val b64 = Base64.encodeToString(js.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        binding.webView.loadUrl(
            "javascript:(function(){var v=eval(decodeURIComponent(escape(atob('$b64'))));" +
                "MAEBridge.result($id,JSON.stringify(v===undefined?null:v));})()"
        )
    }

    private fun fitWebViewToLineGrid() {
        val webViewPx = binding.webView.height
        if (webViewPx <= 0) { binding.webView.postDelayed(::fitWebViewToLineGrid, 50); return }

        lineHeightPx  = (TARGET_LINE_H * density).roundToInt()
        lineHeightCss = lineHeightPx.toDouble() / density

        val linesPerPage = webViewPx / lineHeightPx
        pageHeightPx  = linesPerPage * lineHeightPx
        pageHeightCss = pageHeightPx.toDouble() / density

        if (binding.webView.height != pageHeightPx) {
            binding.webView.updateLayoutParams<ViewGroup.LayoutParams> { height = pageHeightPx }
        }
    }

    // ── Paginación ─────────────────────────────────────────────────────────

    private fun measurePagesAndRestore(view: WebView) {
        if (pageHeightPx <= 0) { fitWebViewToLineGrid(); return }

        val paddingCss = if (pageHeightCss > 0) pageHeightCss else 300.0
        runJs("document.documentElement.scrollHeight - $paddingCss") { result ->
            val contentCss = result?.trim()?.toDoubleOrNull()?.coerceAtLeast(lineHeightCss)
                ?: pageHeightCss
            val contentPx = (contentCss * density).roundToInt()
            // Ceiling: asegura que el último trozo de contenido siempre tenga su propia página
            totalPages = maxOf(1, (contentPx + pageHeightPx - 1) / pageHeightPx)

            currentPage = when {
                restorePageOnLoad != null -> {
                    val p = restorePageOnLoad!!.coerceAtMost(totalPages - 1)
                    restorePageOnLoad = null
                    p
                }
                goToLastPageOnLoad -> { goToLastPageOnLoad = false; totalPages - 1 }
                else -> 0
            }
            if (currentPage > 0) scrollToPage(currentPage)
            updateProgress()
            hideLoading()
            pendingTocEntry?.let { pendingTocEntry = null; jumpToTocEntry(it) }
        }
    }

    // Ubica la sección por su ancla; si la entrada no tiene (p.ej. libros de un
    // solo HTML), busca el bloque cuyo texto es exactamente el título. La
    // coincidencia exacta descarta el índice impreso, que lleva números de página.
    private fun jumpToTocEntry(entry: TocEntry) {
        val book = bookCache ?: return
        val firstOfChapter = book.toc.first { it.chapterIndex == entry.chapterIndex } == entry
        if (entry.anchor == null && firstOfChapter) { goToPage(0); return }

        val label = if (entry.anchor == null) entry.title else ""
        val js = """
            (function(a,l){
              function n(s){return s.replace(/\s+/g,' ').trim().replace(/[\s.:;,]+${'$'}/,'').toLowerCase();}
              var e=a?document.getElementById(a):null;
              if(!e&&l){
                var t=n(l),bs=document.querySelectorAll('h1,h2,h3,h4,h5,h6,p,li,div');
                for(var i=0;i<bs.length;i++){if(n(bs[i].textContent)===t){e=bs[i];break;}}
              }
              return e?e.getBoundingClientRect().top+window.scrollY:-1;
            })(${JSONObject.quote(entry.anchor ?: "")},${JSONObject.quote(label)})
        """.trimIndent()
        runJs(js) { result ->
            val topCss = result?.toDoubleOrNull() ?: -1.0
            goToPage(if (topCss < 0 || pageHeightPx <= 0) 0 else (topCss * density).roundToInt() / pageHeightPx)
        }
    }

    private fun goToPage(page: Int) {
        currentPage = page.coerceIn(0, totalPages - 1)
        scrollToPage(currentPage)
        updateProgress()
    }

    private fun scrollToPage(page: Int) {
        val scrollCss = page.toDouble() * pageHeightCss
        runJs("window.scrollTo(0,$scrollCss);void 0;")
    }

    private fun updateProgress() {
        binding.tvProgress.text = "${currentPage + 1} / $totalPages"
    }

    // ── Tamaño de fuente (sin recargar la página) ──────────────────────────

    private fun changeFontSize(delta: Int) {
        val newSize = (fontSize + delta).coerceIn(14, 24)
        if (newSize == fontSize || currentChapterHtml.isEmpty()) return
        fontSize = newSize

        // Cambia tamaño directamente en el DOM — sin reload, sin overlay, sin salto
        val js = """
            (function(){
              var s=document.body.style;
              s.fontSize='${fontSize}px';
              Array.prototype.forEach.call(document.querySelectorAll('h1'),function(e){e.style.fontSize='${fontSize+6}px';});
              Array.prototype.forEach.call(document.querySelectorAll('h2'),function(e){e.style.fontSize='${fontSize+2}px';});
              Array.prototype.forEach.call(document.querySelectorAll('h3'),function(e){e.style.fontSize='${fontSize}px';});
            })();void 0;
        """.trimIndent()

        runJs(js) {
            // Tras el reflow del DOM, recalcular páginas y volver a la posición actual
            binding.webView.postDelayed({ silentRemeasure() }, 200)
        }
    }

    private fun silentRemeasure() {
        if (pageHeightPx <= 0) return
        val paddingCss = if (pageHeightCss > 0) pageHeightCss else 300.0
        runJs("document.documentElement.scrollHeight - $paddingCss") { result ->
            val contentCss = result?.trim()?.toDoubleOrNull()?.coerceAtLeast(lineHeightCss)
                ?: pageHeightCss
            val contentPx = (contentCss * density).roundToInt()
            totalPages = maxOf(1, (contentPx + pageHeightPx - 1) / pageHeightPx)
            currentPage = currentPage.coerceAtMost(totalPages - 1)
            scrollToPage(currentPage)
            updateProgress()
        }
    }

    // ── Navegación ────────────────────────────────────────────────────────

    private fun navigateNext() {
        if (currentPage < totalPages - 1) {
            currentPage++; scrollToPage(currentPage); updateProgress()
        } else { vm.nextChapter() }
    }

    private fun navigatePrevious() {
        if (currentPage > 0) {
            currentPage--; scrollToPage(currentPage); updateProgress()
        } else { goToLastPageOnLoad = true; vm.previousChapter() }
    }

    // ── Gestos ────────────────────────────────────────────────────────────

    @SuppressLint("ClickableViewAccessibility")
    private fun setupGestures() {
        gestureDetector = GestureDetectorCompat(this,
            object : GestureDetector.SimpleOnGestureListener() {
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    if (selectionMode != null) return false
                    val x = e.x; val w = binding.webView.width.toFloat()
                    when {
                        x < w * 0.3f -> navigatePrevious()
                        x > w * 0.7f -> navigateNext()
                        else         -> toggleUi()
                    }
                    return true
                }
            })
        // Solo se bloquea el arrastre (sin scroll táctil → sin drift); toque largo llega al WebView para seleccionar texto
        binding.webView.setOnTouchListener { _, event ->
            gestureDetector.onTouchEvent(event)
            event.actionMasked == MotionEvent.ACTION_MOVE && selectionMode == null
        }
    }

    override fun onActionModeStarted(mode: ActionMode) {
        super.onActionModeStarted(mode)
        selectionMode = mode
    }

    override fun onActionModeFinished(mode: ActionMode) {
        super.onActionModeFinished(mode)
        selectionMode = null
        // La selección puede haber desplazado el WebView; re-alinear a la página actual
        scrollToPage(currentPage)
    }

    // ── Botones ───────────────────────────────────────────────────────────

    private fun setupButtons() {
        binding.btnToc.setOnClickListener      { showTocDialog() }
        binding.btnPrev.setOnClickListener     { navigatePrevious() }
        binding.btnNext.setOnClickListener     { navigateNext() }
        binding.btnFontDown.setOnClickListener { changeFontSize(-2) }
        binding.btnFontUp.setOnClickListener   { changeFontSize(+2) }
    }

    // ── Observadores ──────────────────────────────────────────────────────

    private fun observeState() {
        lifecycleScope.launch {
            vm.state.collectLatest { state ->
                when (state) {
                    is ReaderState.Loading -> showLoading()
                    is ReaderState.Ready   -> {
                        bookCache = state.book
                        binding.tvTitle.text = state.book.title
                        binding.tvLoadingTitle.text = state.book.title
                        restorePageOnLoad = vm.savedPageIndex
                        collectChapterChanges()
                    }
                    is ReaderState.Error   -> { hideLoading(); binding.tvTitle.text = state.message }
                    else -> Unit
                }
            }
        }
    }

    private fun collectChapterChanges() {
        lifecycleScope.launch {
            vm.chapterIndex.collectLatest { idx ->
                val book    = bookCache ?: return@collectLatest
                val chapter = book.chapters.getOrNull(idx) ?: return@collectLatest
                val title   = chapter.title.ifEmpty { book.title }
                binding.tvTitle.text = title
                showLoading(title)
                binding.webView.scrollTo(0, 0)
                currentChapterHtml = chapter.htmlContent
                renderChapter(currentChapterHtml)
            }
        }
    }

    // ── Renderizado ───────────────────────────────────────────────────────

    private fun renderChapter(html: String) {
        val lh      = if (lineHeightCss > 0) lineHeightCss else TARGET_LINE_H.toDouble()
        // padding-bottom = pageHeightCss garantiza que la última página siempre sea scrolleable
        val padding = if (pageHeightCss > 0) pageHeightCss else 300.0
        // lang habilita el corte con guión del idioma del libro; sin él, el
        // justificado en columna angosta deja huecos grandes entre palabras
        val lang = bookCache?.language?.replace("\"", "").orEmpty()
        val full = """
            <!DOCTYPE html><html lang="$lang"><head>
            <meta name="viewport" content="width=device-width,initial-scale=1.0">
            <style>
              *,html,body{margin:0;padding:0;box-sizing:border-box;background:#000}
              body{
                font-family:Georgia,'Times New Roman',serif;
                font-size:${fontSize}px;
                line-height:${lh}px;
                color:#E8E8E8;
                padding:0 22px ${padding}px 22px;
                -webkit-text-size-adjust:none;
                overflow-x:hidden;
                hyphens:auto;-webkit-hyphens:auto;
              }
              p {text-align:justify;margin:0 0 ${lh}px 0;}
              p,div,li,blockquote,dd{text-align:justify !important;}
              center,[align=center],[style*="text-align:center"],[style*="text-align: center"]{text-align:center !important;}
              [align=right],[style*="text-align:right"],[style*="text-align: right"]{text-align:right !important;}
              h1{color:#fff;font-size:${fontSize + 6}px;line-height:${lh}px;margin:${lh}px 0;}
              h2{color:#fff;font-size:${fontSize + 2}px;line-height:${lh}px;margin:${lh}px 0;}
              h3{color:#ddd;font-size:${fontSize}px;line-height:${lh}px;margin:${lh}px 0;}
              img{max-width:100%;height:auto;display:block;margin:${lh}px auto;}
              a{color:#aaa;text-decoration:none;}
            </style>
            </head><body>$html</body></html>
        """.trimIndent()
        binding.webView.loadDataWithBaseURL("about:blank", full, "text/html", "UTF-8", null)
    }

    // ── UI helpers ────────────────────────────────────────────────────────

    private fun showLoading(title: String = "Abriendo libro…") {
        binding.loadingOverlay.isVisible = true
        binding.tvLoadingTitle.text = title
    }

    private fun hideLoading() { binding.loadingOverlay.isVisible = false }

    // Tap central: oculta/muestra barras sin redimensionar el WebView
    private fun toggleUi() {
        uiVisible = !uiVisible
        val vis = if (uiVisible) View.VISIBLE else View.INVISIBLE
        binding.overlayTop.visibility    = vis
        binding.overlayBottom.visibility = vis
    }

    private fun showTocDialog() {
        val book = bookCache ?: return
        val titles = book.toc.map { it.title }.toTypedArray()
        if (titles.isEmpty()) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Índice")
            .setItems(titles) { _, which ->
                val entry = book.toc[which]
                if (entry.chapterIndex == vm.chapterIndex.value) { jumpToTocEntry(entry); return@setItems }
                restorePageOnLoad  = null
                goToLastPageOnLoad = false
                pendingTocEntry    = entry
                vm.goToChapter(entry.chapterIndex)
            }.show()
    }
}
