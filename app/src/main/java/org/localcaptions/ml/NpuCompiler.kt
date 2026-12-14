package org.localcaptions.ml

import android.app.Service
import android.content.*
import android.os.*
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import kotlinx.coroutines.suspendCancellableCoroutine
import org.localcaptions.ml.nemotron.LiteRtEngine
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlin.coroutines.resume

internal fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().buffered().use { input ->
        val buffer = ByteArray(128 * 1024)
        while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

// A bound private process: unbinding (including client death) stops the native compiler.
class NpuCompiler : Service() {
    @android.annotation.SuppressLint("RestrictedApi") // Pinned LiteRT 2.4.1: never publish a CPU fallback as HTP.
    override fun onBind(intent: Intent): IBinder {
        val result = checkNotNull(intent.getParcelableExtra("result", ResultReceiver::class.java))
        val attempt = UUID.fromString(intent.getStringExtra("attempt")).toString()
        Thread {
            val success = runCatching {
                val models = ModelRepository(this)
                val key = checkNotNull(models.jitKey)
                models.npuRoot.listFiles()?.filter { it.name != key }?.forEach { check(it.deleteRecursively()) }
                val stage = File(models.npuRoot, attempt)
                check(stage.mkdirs())
                val source = File(models.directory("nemotron"), LiteRtEngine.ENCODER)
                check(source.isFile)
                val cache = File(cacheDir, source.nameWithoutExtension)
                check(cache.deleteRecursively()) // never ask LiteRT to reuse an interrupted compilation
                val libs = applicationInfo.nativeLibraryDir
                Environment.create(this, mapOf(Environment.Option.CompilerPluginLibraryDir to libs,
                    Environment.Option.DispatchLibraryDir to libs), true).use { env ->
                    CompiledModel.create(source.path, CompiledModel.Options(Accelerator.NPU).disableAutoFallbackToCpu(), env).close()
                }
                val graph = File(stage, "graph.tflite")
                check(cache.walkTopDown().single { it.isFile && it.extension == "tflite" }.renameTo(graph))
                File(stage, "sha256").writeText(sha256(graph))
            }.onFailure { android.util.Log.w("NpuCompiler", "Preparation failed", it) }.isSuccess
            result.send(if (success) 1 else 0, null)
        }.start()
        return Binder()
    }
    override fun onUnbind(intent: Intent): Boolean { android.os.Process.killProcess(android.os.Process.myPid()); return false }
}

// Called on Main. Only the client publishes a completed attempt.
internal suspend fun Context.compileNpu(models: ModelRepository, key: String) {
    val attempt = UUID.randomUUID().toString()
    var bound: ServiceConnection? = null
    val ok = try { suspendCancellableCoroutine { continuation ->
        fun finish(ok: Boolean) { if (continuation.isActive) continuation.resume(ok) }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) = Unit
            override fun onServiceDisconnected(name: ComponentName) = finish(false)
            override fun onBindingDied(name: ComponentName) = finish(false)
        }
        val receiver = object : ResultReceiver(Handler(Looper.getMainLooper())) {
            override fun onReceiveResult(code: Int, data: Bundle?) = finish(code == 1)
        }
        val intent = Intent(this, NpuCompiler::class.java).putExtra("result", receiver).putExtra("attempt", attempt)
        if (bindService(intent, connection, Context.BIND_AUTO_CREATE)) {
            bound = connection
        } else finish(false)
    } } finally { bound?.let(::unbindService) }
    check(ok)
    val target = File(models.npuRoot, key)
    check(target.deleteRecursively() && File(models.npuRoot, attempt).renameTo(target))
}
