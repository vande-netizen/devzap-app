package com.devzap.app

import android.net.Uri
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.util.UUID
import android.provider.OpenableColumns
import android.webkit.JavascriptInterface
import android.webkit.WebView
import com.arm.aichat.AiChat
import com.arm.aichat.InferenceEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class LlmBridge(private val act: MainActivity, private val web: WebView) {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private var job: Job? = null
    // Keep the loaded native model warm between chat turns; loading a 5.7 GB
    // GGUF on every message stalls Android and can trigger an ANR.
    private var loadedModelPath: String? = null
    private var loadedAdapterKey: String? = null
    private val dir: File
        get() = File(act.filesDir, "models").also { it.mkdirs() }
    private val loraDir: File
        get() = File(act.filesDir, "loras").also { it.mkdirs() }
    private val photoDir: File
        get() = File(act.filesDir, "character_photos").also { it.mkdirs() }

    private fun js(code: String) {
        act.runOnUiThread { web.evaluateJavascript(code, null) }
    }

    private fun q(s: String?): String = JSONObject.quote(s ?: "")

    @JavascriptInterface
    fun supported(): Boolean =
        Build.VERSION.SDK_INT >= 33 && Build.SUPPORTED_ABIS.contains("arm64-v8a")

    @JavascriptInterface
    fun models(): String {
        val arr = JSONArray()
        (dir.listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".gguf") }
            .sortedBy { it.name }.forEach {
                arr.put(JSONObject().put("name", it.name).put("size", it.length()))
            }
        return arr.toString()
    }

    @JavascriptInterface
    fun adapters(): String {
        val arr = JSONArray()
        (loraDir.listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".gguf") }.sortedBy { it.name }.forEach {
            arr.put(JSONObject().put("name",it.name).put("size",it.length()))
        }
        return arr.toString()
    }
    @JavascriptInterface fun pickLora() { act.runOnUiThread { act.pickLora() } }
    @JavascriptInterface fun deleteLora(name: String): Boolean = File(loraDir,File(name).name).delete()

    @JavascriptInterface fun pickPhoto() { act.runOnUiThread { act.pickPhoto() } }
    @JavascriptInterface fun photoData(name: String): String {
        val f=File(photoDir,File(name).name)
        if(!f.isFile || f.length()>3_000_000L) return ""
        return try { Base64.encodeToString(f.readBytes(),Base64.NO_WRAP) } catch (_:Throwable) { "" }
    }
    @JavascriptInterface fun deletePhoto(name: String): Boolean = File(photoDir,File(name).name).delete()

    fun onPickedPhoto(uri: Uri?) {
        if(uri==null){js("window.__rolePhotoPicked(null,'Nenhuma imagem selecionada')");return}
        scope.launch {
            var dest:File?=null
            try {
                val opts=BitmapFactory.Options().apply { inJustDecodeBounds=true }
                act.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it,null,opts) }
                if(opts.outWidth<=0 || opts.outHeight<=0) throw Exception("Não consegui ler esta imagem.")
                var sample=1
                while(opts.outWidth/sample>1400 || opts.outHeight/sample>1400) sample*=2
                val bitmap=BitmapFactory.Options().apply { inSampleSize=sample }.let { op -> act.contentResolver.openInputStream(uri)!!.use { BitmapFactory.decodeStream(it,null,op) } } ?: throw Exception("Imagem inválida.")
                val maxSide=1000
                val scaled=if(bitmap.width>maxSide||bitmap.height>maxSide){val f=minOf(maxSide.toFloat()/bitmap.width,maxSide.toFloat()/bitmap.height);Bitmap.createScaledBitmap(bitmap,(bitmap.width*f).toInt().coerceAtLeast(1),(bitmap.height*f).toInt().coerceAtLeast(1),true)}else bitmap
                val bytes=ByteArrayOutputStream().use { out -> scaled.compress(Bitmap.CompressFormat.JPEG,82,out);out.toByteArray() }
                if(scaled!==bitmap)scaled.recycle();bitmap.recycle()
                val id="photo_"+UUID.randomUUID().toString().replace("-","")+".jpg"
                dest=File(photoDir,id);dest!!.writeBytes(bytes)
                js("window.__rolePhotoPicked(${q(id)},null)")
            }catch(t:Throwable){dest?.delete();js("window.__rolePhotoPicked(null,${q(t.message?:"Erro ao importar imagem")})")}
        }
    }

    @JavascriptInterface
    fun pickModel() {
        act.runOnUiThread { act.pickModel() }
    }

    @JavascriptInterface
    fun deleteModel(name: String): Boolean = File(dir, File(name).name).delete()

    @JavascriptInterface
    fun stop() {
        job?.cancel()
    }

    fun onPicked(uri: Uri?) {
        if (uri == null) {
            js("window.__llmPicked(null,'cancelado')")
            return
        }
        scope.launch {
            var dest: File? = null
            try {
                var name = "modelo.gguf"
                var total = 0L
                act.contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (ni >= 0) name = c.getString(ni) ?: name
                        if (si >= 0) total = c.getLong(si)
                    }
                }
                name = File(name).name
                if (!name.endsWith(".gguf")) name += ".gguf"
                dest = File(dir, name)
                var last = -1
                act.contentResolver.openInputStream(uri)!!.use { input ->
                    dest!!.outputStream().use { out ->
                        val buf = ByteArray(1 shl 20)
                        var done = 0L
                        var first = true
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (first) {
                                first = false
                                if (n < 4 || String(buf, 0, 4, Charsets.ISO_8859_1) != "GGUF")
                                    throw Exception("Esse arquivo não é um modelo .gguf válido.")
                            }
                            out.write(buf, 0, n)
                            done += n
                            if (total > 0) {
                                val p = (done * 100 / total).toInt()
                                if (p != last) { last = p; js("window.__llmProg($p)") }
                            }
                        }
                    }
                }
                js("window.__llmPicked(${q(name)},null)")
            } catch (t: Throwable) {
                dest?.delete()
                js("window.__llmPicked(null,${q(t.message ?: t.toString())})")
            }
        }
    }

    fun onPickedLora(uri: Uri?) {
        if(uri==null){js("window.__llmLoraPicked(null,'cancelado')");return}
        scope.launch {
            var dest:File?=null
            try {
                var name="adapter.gguf"
                act.contentResolver.query(uri,null,null,null,null)?.use { c -> if(c.moveToFirst()){val ni=c.getColumnIndex(OpenableColumns.DISPLAY_NAME);if(ni>=0)name=c.getString(ni)?:name} }
                name=File(name).name;if(!name.endsWith(".gguf",true))throw Exception("LoRA precisa estar no formato GGUF (.gguf).")
                dest=File(loraDir,name)
                act.contentResolver.openInputStream(uri)!!.use { input -> dest!!.outputStream().use { out -> val buf=ByteArray(1 shl 20);var first=true;while(true){val n=input.read(buf);if(n<0)break;if(first){first=false;if(n<4||String(buf,0,4,Charsets.ISO_8859_1)!="GGUF")throw Exception("Arquivo não é um GGUF válido.")};out.write(buf,0,n)} } }
                js("window.__llmLoraPicked(${q(name)},null)")
            }catch(t:Throwable){dest?.delete();js("window.__llmLoraPicked(null,${q(t.message?:t.toString())})")}
        }
    }

    @JavascriptInterface
    fun generate(id: String, model: String, lora: String, loraScale: Float, temperature: Float, system: String, user: String, maxTokens: Int) {
        job?.cancel()
        job = scope.launch {
            var engine: InferenceEngine? = null
            try {
                if (!supported()) throw Exception("Precisa de Android 13+ e processador arm64.")
                val f = File(dir, File(model).name)
                if (!f.exists()) throw Exception("Modelo não encontrado. Adicione o .gguf em Editar.")
                val fileGb = f.length().toDouble() / 1_000_000_000.0
                val fileLabel = String.format(java.util.Locale.US, "%.2f", fileGb)
                val e = AiChat.getInferenceEngine(act)
                engine = e
                withTimeout(90000) {
                    e.state.first {
                        it is InferenceEngine.State.Initialized ||
                            it is InferenceEngine.State.ModelReady ||
                            it is InferenceEngine.State.Error
                    }
                }
                if (e.state.value is InferenceEngine.State.Error) {
                    e.cleanUp()
                    loadedModelPath = null
                    loadedAdapterKey = null
                }
                val adapterPath = if (lora.isBlank()) "" else File(loraDir, File(lora).name).absolutePath
                if (adapterPath.isNotEmpty() && !File(adapterPath).exists()) {
                    throw Exception("LoRA não encontrado. Adicione o arquivo GGUF de novo.")
                }
                val adapterKey = if (adapterPath.isEmpty()) "" else adapterPath + "@" + loraScale
                val mustReload = loadedModelPath != f.absolutePath || loadedAdapterKey != adapterKey
                if (e.state.value is InferenceEngine.State.ModelReady && mustReload) {
                    js("window.__llmSt(${q(id)},'Preparando para trocar o modelo/LoRA...')")
                    e.cleanUp()
                    loadedModelPath = null
                    loadedAdapterKey = null
                }
                if (e.state.value is InferenceEngine.State.Initialized) {
                    val start = SystemClock.elapsedRealtime()
                    js("window.__llmSt(${q(id)},'Carregando modelo local de $fileLabel GB pela primeira vez...')")
                    val ticker = scope.launch {
                        while (isActive) {
                            delay(3000)
                            val sec = (SystemClock.elapsedRealtime() - start) / 1000
                            js("window.__llmSt(${q(id)},'Primeiro carregamento: $fileLabel GB • ${sec}s')")
                        }
                    }
                    try { e.loadModel(f.absolutePath) } finally { ticker.cancel() }
                    loadedModelPath = f.absolutePath
                    loadedAdapterKey = ""
                } else if (e.state.value is InferenceEngine.State.ModelReady) {
                    js("window.__llmSt(${q(id)},'Modelo já carregado; preparando a conversa...')")
                }
                if (e.state.value !is InferenceEngine.State.ModelReady) {
                    throw Exception("Motor local em estado inesperado (${e.state.value.javaClass.simpleName}); tente novamente.")
                }
                if (adapterKey != loadedAdapterKey) {
                    if (adapterPath.isNotEmpty()) {
                        js("window.__llmSt(${q(id)},'Aplicando LoRA...')")
                        e.loadLoraAdapter(adapterPath, loraScale)
                    }
                    loadedAdapterKey = adapterKey
                }
                e.setTemperature(temperature)
                // Resets only the per-turn KV conversation state; the GGUF weights
                // remain resident, so later messages do not load the file again.
                e.setSystemPrompt(if (system.isBlank()) "Você é um assistente." else system)
                js("window.__llmSt(${q(id)},'Gerando resposta local...')")
                e.sendUserPrompt(user, maxTokens).collect { tok ->
                    js("window.__llmTok(${q(id)},${q(tok)})")
                }
                js("window.__llmDone(${q(id)})")
            } catch (c: CancellationException) {
                js("window.__llmDone(${q(id)})")
                throw c
            } catch (t: Throwable) {
                if (engine?.state?.value is InferenceEngine.State.Error) {
                    loadedModelPath = null
                    loadedAdapterKey = null
                }
                if (t is OutOfMemoryError) {
                    js("window.__llmErr(${q(id)},'O Android ficou sem memória durante a carga. Tente um modelo menor ou reinicie o telefone.')")
                } else {
                    js("window.__llmErr(${q(id)},${q(t.message ?: t.toString())})")
                }
            }
        }
    }

}



