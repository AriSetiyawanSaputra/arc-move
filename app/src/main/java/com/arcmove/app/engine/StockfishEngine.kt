package com.arcmove.app.engine

import android.content.Context
import android.util.Log
import com.arcmove.app.model.EngineAnalysisResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Local ARM64 Stockfish UCI bridge running `${nativeLibraryDir}/libstockfish.so`
 * via ProcessBuilder on Dispatchers.IO with Mutex-protected stream I/O.
 */
class StockfishEngine(context: Context) {

    private val appContext: Context = context.applicationContext
    private val uciMutex = Mutex()
    private val writerLock = Any()
    private val isSearching = AtomicBoolean(false)
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var process: Process? = null

    @Volatile
    private var reader: BufferedReader? = null

    @Volatile
    private var writer: BufferedWriter? = null

    @Volatile
    private var isInitialized: Boolean = false

    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    /**
     * Returns the expected path of the extracted native Stockfish binary.
     */
    fun getBinaryFile(): File {
        return File(appContext.applicationInfo.nativeLibraryDir, BINARY_NAME)
    }

    /**
     * Analyzes [fen] with MultiPV=3 for [moveTimeMs] milliseconds.
     * If a previous analysis is currently running, sends `stop` first so the new
     * request starts cleanly without stream collision.
     *
     * Never throws unhandled process exceptions; on engine failure returns an empty
     * candidate list and updates [lastError].
     */
    suspend fun analyzeFen(
        fen: String,
        moveTimeMs: Long = DEFAULT_MOVE_TIME_MS
    ): EngineAnalysisResult {
        val sanitizedFen = fen.trim()
        if (sanitizedFen.isEmpty() || sanitizedFen.contains('\n') || sanitizedFen.contains('\r')) {
            _lastError.value = "Format FEN tidak valid."
            return emptyResult(sanitizedFen)
        }

        val clampedMoveTime = moveTimeMs.coerceIn(MIN_MOVE_TIME_MS, MAX_MOVE_TIME_MS)

        // If another search is active, ask Stockfish to stop immediately so uciMutex unlocks promptly.
        if (isSearching.get()) {
            withContext(Dispatchers.IO) {
                sendCommandRaw("stop")
            }
        }

        return withContext(Dispatchers.IO) {
            uciMutex.withLock {
                // Retry once with a fresh Stockfish process if the native stream hits an unexpected EOF.
                for (attempt in 0..1) {
                    val outcome = runSingleAnalysisLocked(sanitizedFen, clampedMoveTime)
                    if (outcome != null) {
                        return@withLock outcome
                    }
                    if (attempt == 0) {
                        Log.w(TAG, "Stockfish stream ended unexpectedly; restarting engine for retry.")
                    }
                }
                emptyResult(sanitizedFen)
            }
        }
    }

    /**
     * Runs one locked analysis cycle. Returns null ONLY when a recoverable EOF/IO error
     * occurred so the caller can restart Stockfish and retry once.
     */
    private suspend fun runSingleAnalysisLocked(
        sanitizedFen: String,
        clampedMoveTime: Long
    ): EngineAnalysisResult? {
        return try {
            if (!ensureInitializedLocked()) {
                return emptyResult(sanitizedFen)
            }

            _lastError.value = null

            // Sync before starting a new search so no stale output remains in the buffer.
            if (!waitForReadyLocked()) {
                destroyProcessLocked()
                _lastError.value = "Stockfish tidak merespons sinkronisasi isready."
                return null
            }

            val accumulator = UciParser.Accumulator(maxCandidates = MULTI_PV)
            isSearching.set(true)
            try {
                coroutineScope {
                    val watchdog = launch {
                        delay(clampedMoveTime + WATCHDOG_EXTRA_MS)
                        if (isSearching.get()) {
                            Log.w(TAG, "Stockfish search exceeded watchdog; sending stop.")
                            sendCommandRaw("stop")
                            delay(WATCHDOG_KILL_GRACE_MS)
                            if (isSearching.get()) {
                                Log.e(TAG, "Stockfish did not stop after watchdog; destroying process.")
                                destroyProcessLocked()
                            }
                        }
                    }

                    try {
                        sendCommandLocked("position fen $sanitizedFen")
                        sendCommandLocked("go movetime $clampedMoveTime")

                        val currentReader = reader ?: throw IOException("Stream pembaca Stockfish tertutup.")
                        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                            val line = currentReader.readLine()
                            if (line == null) {
                                destroyProcessLocked()
                                _lastError.value = "Proses Stockfish berhenti secara tak terduga."
                                return@coroutineScope null
                            }
                            accumulator.processLine(line)
                            if (line.trim().startsWith("bestmove ")) {
                                break
                            }
                        }

                        if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                            sendCommandRaw("stop")
                            throw CancellationException("Analisis Stockfish dibatalkan.")
                        }
                        Unit
                    } finally {
                        watchdog.cancel()
                    }
                } ?: return null
            } catch (e: CancellationException) {
                sendCommandRaw("stop")
                throw e
            } finally {
                isSearching.set(false)
            }

            val parsed = accumulator.build()
            if (parsed.candidates.isEmpty()) {
                _lastError.value = "Tidak ada langkah legal yang ditemukan untuk posisi FEN ini."
            }

            EngineAnalysisResult(
                fen = sanitizedFen,
                candidates = parsed.candidates,
                depth = parsed.maxDepth,
                timestampMs = System.currentTimeMillis()
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Stockfish analysis failed: ${e.message}")
            destroyProcessLocked()
            _lastError.value = buildFriendlyError(e)
            emptyResult(sanitizedFen)
        }
    }

    /**
     * Stops any ongoing search, sends `quit`, closes streams, and destroys the native process.
     */
    suspend fun shutdown() {
        if (isSearching.get()) {
            withContext(Dispatchers.IO) {
                sendCommandRaw("stop")
            }
        }
        withContext(Dispatchers.IO) {
            uciMutex.withLock {
                destroyProcessLocked()
            }
        }
    }

    /**
     * Non-blocking teardown helper safe to invoke from Activity/Service `onDestroy()`.
     */
    fun shutdownAsync() {
        teardownScope.launch {
            try {
                shutdown()
            } catch (_: Exception) {
                // Best-effort cleanup on lifecycle destroy.
            } finally {
                teardownScope.cancel()
            }
        }
    }

    private fun ensureInitializedLocked(): Boolean {
        val existing = process
        if (existing != null && existing.isAlive && isInitialized && reader != null && writer != null) {
            return true
        }

        destroyProcessLocked()

        val binary = getBinaryFile()
        if (!binary.exists()) {
            _lastError.value =
                "Binary $BINARY_NAME tidak ditemukan di ${binary.parent}. Pastikan perangkat berarsitektur arm64-v8a."
            return false
        }

        return try {
            val startedProcess = ProcessBuilder(binary.absolutePath)
                .redirectErrorStream(true)
                .start()

            process = startedProcess
            reader = BufferedReader(InputStreamReader(startedProcess.inputStream))
            writer = BufferedWriter(OutputStreamWriter(startedProcess.outputStream))

            // Mandatory UCI initialization sequence (PRD.md & AGENTS.md)
            sendCommandLocked("uci")
            if (!readUntilTokenLocked("uciok")) {
                destroyProcessLocked()
                _lastError.value = "Gagal inisialisasi UCI (tidak menerima uciok)."
                return false
            }

            sendCommandLocked("setoption name Threads value $ENGINE_THREADS")
            sendCommandLocked("setoption name Hash value $ENGINE_HASH_MB")
            sendCommandLocked("setoption name MultiPV value $MULTI_PV")

            if (!waitForReadyLocked()) {
                destroyProcessLocked()
                _lastError.value = "Gagal inisialisasi opsi Stockfish (tidak menerima readyok)."
                return false
            }

            isInitialized = true
            true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start Stockfish process: ${e.message}")
            destroyProcessLocked()
            _lastError.value = buildFriendlyError(e)
            false
        }
    }

    private fun waitForReadyLocked(): Boolean {
        sendCommandLocked("isready")
        return readUntilTokenLocked("readyok")
    }

    private fun readUntilTokenLocked(expectedToken: String): Boolean {
        val currentReader = reader ?: return false
        var linesRead = 0
        while (linesRead < MAX_HANDSHAKE_LINES) {
            val line = currentReader.readLine() ?: return false
            if (line.trim() == expectedToken) {
                return true
            }
            linesRead++
        }
        return false
    }

    private fun sendCommandLocked(command: String) {
        synchronized(writerLock) {
            val currentWriter = writer ?: throw IOException("Stream penulis Stockfish belum siap.")
            currentWriter.write(command)
            currentWriter.newLine()
            currentWriter.flush()
        }
    }

    private fun sendCommandRaw(command: String) {
        synchronized(writerLock) {
            try {
                writer?.apply {
                    write(command)
                    newLine()
                    flush()
                }
            } catch (_: Exception) {
                // Ignore if process already closed.
            }
        }
    }

    private fun destroyProcessLocked() {
        isInitialized = false
        isSearching.set(false)
        sendCommandRaw("quit")

        val proc = process
        process = null
        try {
            proc?.destroy()
        } catch (_: Exception) {
        }
        try {
            if (proc != null && proc.isAlive) {
                proc.destroyForcibly()
            }
        } catch (_: Exception) {
        }

        synchronized(writerLock) {
            try {
                writer?.close()
            } catch (_: Exception) {
            }
            writer = null
        }

        try {
            reader?.close()
        } catch (_: Exception) {
        }
        reader = null
    }

    private fun emptyResult(fen: String): EngineAnalysisResult {
        return EngineAnalysisResult(
            fen = fen,
            candidates = emptyList(),
            depth = 0,
            timestampMs = System.currentTimeMillis()
        )
    }

    private fun buildFriendlyError(error: Exception): String {
        val msg = error.message.orEmpty()
        return when {
            msg.contains("Exec format error", ignoreCase = true) ||
                msg.contains("error=8", ignoreCase = true) -> {
                "Binary Stockfish (arm64-v8a) tidak kompatibel dengan CPU perangkat/emulator ini. Uji pada HP fisik ARM64."
            }
            msg.contains("Permission denied", ignoreCase = true) ||
                msg.contains("error=13", ignoreCase = true) -> {
                "Izin eksekusi libstockfish.so ditolak OS. Pastikan extractNativeLibs=true dan useLegacyPackaging=true."
            }
            else -> "Gagal menjalankan Stockfish: ${msg.ifBlank { error.javaClass.simpleName }}"
        }
    }

    companion object {
        private const val TAG = "StockfishEngine"
        private const val BINARY_NAME = "libstockfish.so"
        private const val ENGINE_THREADS = 2
        private const val ENGINE_HASH_MB = 32
        private const val MULTI_PV = 3
        private const val DEFAULT_MOVE_TIME_MS = 600L
        private const val MIN_MOVE_TIME_MS = 100L
        private const val MAX_MOVE_TIME_MS = 10_000L
        private const val WATCHDOG_EXTRA_MS = 2_500L
        private const val WATCHDOG_KILL_GRACE_MS = 1_000L
        private const val MAX_HANDSHAKE_LINES = 500
    }
}
