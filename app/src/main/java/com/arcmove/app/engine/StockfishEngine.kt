package com.arcmove.app.engine

import android.content.Context
import android.util.Log
import com.arcmove.app.model.EngineAnalysisResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
 * via ProcessBuilder on Dispatchers.IO with Mutex-protected stream I/O and
 * a strict 3,500 ms watchdog + automatic process restart & 1x retry.
 */
class StockfishEngine(context: Context) {

    private val appContext: Context = context.applicationContext
    private val uciMutex = Mutex()
    private val writerLock = Any()
    private val isSearching = AtomicBoolean(false)
    private val teardownScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val watchdogCoordinator = StockfishWatchdogCoordinator(
        watchdogTimeoutMs = WATCHDOG_TIMEOUT_MS,
        maxRecoverableRetries = 1
    )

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
     * Immediately sends `stop` to any active Stockfish search (used by Mode 2 Force Reset
     * so a fresh manual scan never waits behind a previous calculation).
     */
    suspend fun stopCurrentSearch() {
        if (isSearching.get()) {
            withContext(Dispatchers.IO) {
                sendCommandRaw("stop")
            }
        }
    }

    /**
     * Analyzes [fen] with MultiPV=3 for [moveTimeMs] milliseconds after validating FEN sanity.
     * Protected by [StockfishWatchdogCoordinator]: if `bestmove` does not arrive within 3,500 ms
     * or the native stream dies/EOF, sends `stop`, restarts `libstockfish.so`, and retries once.
     */
    suspend fun analyzeFen(
        fen: String,
        moveTimeMs: Long = DEFAULT_MOVE_TIME_MS
    ): EngineAnalysisResult {
        val sanitizedFen = fen.trim()
        when (val check = FenSanityValidator.validate(sanitizedFen)) {
            is FenValidationResult.Invalid -> {
                _lastError.value = check.reason
                return emptyResult(sanitizedFen)
            }
            is FenValidationResult.Valid -> Unit
        }

        val clampedMoveTime = moveTimeMs.coerceIn(MIN_MOVE_TIME_MS, MAX_MOVE_TIME_MS)

        // Interrupt any active search immediately so uciMutex unlocks promptly.
        stopCurrentSearch()

        return withContext(Dispatchers.IO) {
            uciMutex.withLock {
                val (result, errorMsg) = watchdogCoordinator.executeWithWatchdog(
                    fen = sanitizedFen,
                    onSendStop = { sendCommandRaw("stop") },
                    onRestartProcess = {
                        Log.w(TAG, "Stockfish watchdog/EOF triggered; restarting libstockfish.so.")
                        destroyProcessLocked()
                    },
                    onRunAttempt = {
                        runSingleAttemptLocked(sanitizedFen, clampedMoveTime)
                    }
                )

                if (result != null) {
                    _lastError.value = if (result.candidates.isEmpty()) {
                        "Tidak ada langkah legal yang ditemukan untuk posisi FEN ini."
                    } else {
                        null
                    }
                    result
                } else {
                    _lastError.value = errorMsg ?: "Gagal menganalisis posisi dengan Stockfish."
                    emptyResult(sanitizedFen)
                }
            }
        }
    }

    private suspend fun runSingleAttemptLocked(
        sanitizedFen: String,
        clampedMoveTime: Long
    ): EngineAttemptOutcome {
        val binary = getBinaryFile()
        if (!binary.exists()) {
            return EngineAttemptOutcome.FatalFailure(
                "Binary $BINARY_NAME tidak ditemukan di ${binary.parent}. Pastikan perangkat berarsitektur arm64-v8a."
            )
        }

        if (!ensureInitializedLocked()) {
            val err = _lastError.value ?: "Gagal menginisialisasi proses Stockfish."
            val isFatal = err.contains("tidak kompatibel", ignoreCase = true) ||
                err.contains("ditolak OS", ignoreCase = true)
            return if (isFatal) {
                EngineAttemptOutcome.FatalFailure(err)
            } else {
                EngineAttemptOutcome.RecoverableFailure(err)
            }
        }

        if (!waitForReadyLocked()) {
            return EngineAttemptOutcome.RecoverableFailure(
                "Stockfish tidak merespons sinkronisasi isready."
            )
        }

        val accumulator = UciParser.Accumulator(maxCandidates = MULTI_PV)
        isSearching.set(true)
        try {
            sendCommandLocked("position fen $sanitizedFen")
            sendCommandLocked("go movetime $clampedMoveTime")

            val currentReader = reader ?: throw IOException("Stream pembaca Stockfish tertutup.")
            while (kotlinx.coroutines.currentCoroutineContext().isActive) {
                val line = currentReader.readLine()
                    ?: return EngineAttemptOutcome.RecoverableFailure(
                        "Proses Stockfish berhenti secara tak terduga (EOF)."
                    )
                accumulator.processLine(line)
                if (line.trim().startsWith("bestmove ")) {
                    break
                }
            }

            if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                sendCommandRaw("stop")
                throw CancellationException("Analisis Stockfish dibatalkan.")
            }

            val parsed = accumulator.build()
            return EngineAttemptOutcome.Completed(
                EngineAnalysisResult(
                    fen = sanitizedFen,
                    candidates = parsed.candidates,
                    depth = parsed.maxDepth,
                    timestampMs = System.currentTimeMillis()
                )
            )
        } catch (ce: CancellationException) {
            sendCommandRaw("stop")
            throw ce
        } catch (e: IOException) {
            return EngineAttemptOutcome.RecoverableFailure(
                "Stream I/O Stockfish terputus: ${e.message ?: "IOException"}"
            )
        } catch (e: Exception) {
            return EngineAttemptOutcome.RecoverableFailure(buildFriendlyError(e))
        } finally {
            isSearching.set(false)
        }
    }

    /**
     * Stops any ongoing search, sends `quit`, closes streams, and destroys the native process.
     */
    suspend fun shutdown() {
        stopCurrentSearch()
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

            // Mandatory UCI initialization sequence (AGENTS.md §4)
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
        private const val MAX_MOVE_TIME_MS = 3_000L
        const val WATCHDOG_TIMEOUT_MS = 3_500L
        private const val MAX_HANDSHAKE_LINES = 500
    }
}
