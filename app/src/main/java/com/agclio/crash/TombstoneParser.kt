package com.agclio.crash

/**
 * Zero-dependency wire-format decoder for Android AOSP `tombstone.proto` binaries
 * returned by `ApplicationExitInfo.getTraceInputStream()` on `REASON_CRASH_NATIVE`.
 *
 * Formats native crash headers, signal/abort causes, crashing thread backtrace (capped at
 * [MAX_FRAMES]), and sibling thread top frames into a compact debuggerd-style text report.
 */
object TombstoneParser {
    private const val MAX_FRAMES = 128
    private const val MAX_CHARS = 200_000
    private const val MAX_PRINTABLE_SCAN_BYTES = 16 * 1024

    fun parse(bytes: ByteArray): String? = runCatching {
        if (bytes.isEmpty()) return null
        val t = parseTombstone(Cursor(bytes, 0, bytes.size))
        if (t.pid == 0 && t.tid == 0 && t.signal == null && t.threads.isEmpty() && t.abortMessage.isEmpty()) {
            return null
        }
        format(t)
    }.getOrNull()

    /**
     * Fallback extractor when a native trace stream is not a valid protobuf tombstone.
     * Scans up to 16 KiB and collects printable ASCII runs of length >= 4.
     */
    fun extractPrintableHead(bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        val limit = minOf(bytes.size, MAX_PRINTABLE_SCAN_BYTES)
        val out = StringBuilder()
        val run = StringBuilder()
        for (i in 0 until limit) {
            val b = bytes[i].toInt() and 0xFF
            if (b in 0x20..0x7E || b == '\n'.code || b == '\t'.code) {
                run.append(b.toChar())
            } else {
                if (run.length >= 4) {
                    if (out.isNotEmpty()) out.append('\n')
                    out.append(run)
                }
                run.setLength(0)
            }
        }
        if (run.length >= 4) {
            if (out.isNotEmpty()) out.append('\n')
            out.append(run)
        }
        return out.toString().trim().takeIf { it.isNotEmpty() }
    }

    private data class SignalInfo(
        var number: Int = 0,
        var name: String = "",
        var code: Int = 0,
        var codeName: String = "",
        var hasFaultAddress: Boolean = false,
        var faultAddress: Long = 0L,
    )

    private data class BacktraceFrame(
        var relPc: Long = 0L,
        var pc: Long = 0L,
        var sp: Long = 0L,
        var functionName: String = "",
        var functionOffset: Long = 0L,
        var fileName: String = "",
        var buildId: String = "",
    )

    private data class ThreadInfo(
        var id: Int = 0,
        var name: String = "",
        val frames: MutableList<BacktraceFrame> = mutableListOf(),
    )

    private data class TombstoneData(
        var arch: Int = 0,
        var buildFingerprint: String = "",
        var timestamp: String = "",
        var pid: Int = 0,
        var tid: Int = 0,
        var uid: Int = 0,
        var selinuxLabel: String = "",
        val commandLine: MutableList<String> = mutableListOf(),
        var signal: SignalInfo? = null,
        var abortMessage: String = "",
        val causes: MutableList<String> = mutableListOf(),
        val threads: LinkedHashMap<Int, ThreadInfo> = LinkedHashMap(),
    )

    private class Cursor(val buf: ByteArray, var pos: Int, val end: Int) {
        fun hasMore(): Boolean = pos < end

        fun readVarint(): Long {
            var result = 0L
            var shift = 0
            while (true) {
                if (pos >= end) throw IllegalArgumentException("Truncated varint")
                if (shift > 63) throw IllegalArgumentException("Varint overflow")
                val b = buf[pos++].toInt() and 0xFF
                result = result or ((b and 0x7F).toLong() shl shift)
                if ((b and 0x80) == 0) return result
                shift += 7
            }
        }

        fun readLen(): Int {
            val len = readVarint()
            if (len < 0 || len > Int.MAX_VALUE || pos + len.toInt() > end) {
                throw IllegalArgumentException("Invalid length-delimited field: $len")
            }
            return len.toInt()
        }

        fun readString(): String {
            val n = readLen()
            val s = String(buf, pos, n, Charsets.UTF_8)
            pos += n
            return s
        }

        fun subCursor(): Cursor {
            val n = readLen()
            val start = pos
            pos += n
            return Cursor(buf, start, start + n)
        }

        fun skip(wireType: Int) {
            when (wireType) {
                0 -> readVarint()
                1 -> {
                    pos += 8
                    if (pos > end) throw IllegalArgumentException("Truncated 64-bit field")
                }
                2 -> {
                    // Evaluate readLen() before mutating pos so varint advancement is not overwritten.
                    val n = readLen()
                    pos += n
                }
                5 -> {
                    pos += 4
                    if (pos > end) throw IllegalArgumentException("Truncated 32-bit field")
                }
                else -> throw IllegalArgumentException("Unsupported wire type: $wireType")
            }
        }
    }

    private fun parseTombstone(c: Cursor): TombstoneData {
        val out = TombstoneData()
        while (c.hasMore()) {
            val tag = c.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 1 && wire == 0 -> out.arch = c.readVarint().toInt()
                field == 2 && wire == 2 -> out.buildFingerprint = c.readString()
                field == 4 && wire == 2 -> out.timestamp = c.readString()
                field == 5 && wire == 0 -> out.pid = c.readVarint().toInt()
                field == 6 && wire == 0 -> out.tid = c.readVarint().toInt()
                field == 7 && wire == 0 -> out.uid = c.readVarint().toInt()
                field == 8 && wire == 2 -> out.selinuxLabel = c.readString()
                field == 9 && wire == 2 -> out.commandLine.add(c.readString())
                field == 10 && wire == 2 -> out.signal = parseSignal(c.subCursor())
                field == 14 && wire == 2 -> out.abortMessage = c.readString()
                field == 15 && wire == 2 -> parseCause(c.subCursor())?.let { out.causes.add(it) }
                field == 16 && wire == 2 -> parseThreadMapEntry(c.subCursor(), out.threads)
                else -> c.skip(wire)
            }
        }
        return out
    }

    private fun parseSignal(c: Cursor): SignalInfo {
        val sig = SignalInfo()
        while (c.hasMore()) {
            val tag = c.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 1 && wire == 0 -> sig.number = c.readVarint().toInt()
                field == 2 && wire == 2 -> sig.name = c.readString()
                field == 3 && wire == 0 -> sig.code = c.readVarint().toInt()
                field == 4 && wire == 2 -> sig.codeName = c.readString()
                field == 6 && wire == 0 -> sig.hasFaultAddress = c.readVarint() != 0L
                field == 7 && wire == 0 -> sig.faultAddress = c.readVarint()
                else -> c.skip(wire)
            }
        }
        return sig
    }

    private fun parseCause(c: Cursor): String? {
        var humanReadable: String? = null
        while (c.hasMore()) {
            val tag = c.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            if (field == 1 && wire == 2) {
                humanReadable = c.readString()
            } else {
                c.skip(wire)
            }
        }
        return humanReadable?.takeIf { it.isNotBlank() }
    }

    private fun parseThreadMapEntry(c: Cursor, dest: LinkedHashMap<Int, ThreadInfo>) {
        var key = 0
        var thread: ThreadInfo? = null
        while (c.hasMore()) {
            val tag = c.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 1 && wire == 0 -> key = c.readVarint().toInt()
                field == 2 && wire == 2 -> thread = parseThread(c.subCursor())
                else -> c.skip(wire)
            }
        }
        if (thread != null) {
            val tid = if (thread.id != 0) thread.id else key
            thread.id = tid
            dest[tid] = thread
        }
    }

    private fun parseThread(c: Cursor): ThreadInfo {
        val info = ThreadInfo()
        while (c.hasMore()) {
            val tag = c.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 1 && wire == 0 -> info.id = c.readVarint().toInt()
                field == 2 && wire == 2 -> info.name = c.readString()
                field == 4 && wire == 2 -> {
                    if (info.frames.size < MAX_FRAMES) {
                        info.frames.add(parseFrame(c.subCursor()))
                    } else {
                        c.skip(wire)
                    }
                }
                else -> c.skip(wire)
            }
        }
        return info
    }

    private fun parseFrame(c: Cursor): BacktraceFrame {
        val f = BacktraceFrame()
        while (c.hasMore()) {
            val tag = c.readVarint()
            val field = (tag ushr 3).toInt()
            val wire = (tag and 0x7L).toInt()
            when {
                field == 1 && wire == 0 -> f.relPc = c.readVarint()
                field == 2 && wire == 0 -> f.pc = c.readVarint()
                field == 3 && wire == 0 -> f.sp = c.readVarint()
                field == 4 && wire == 2 -> f.functionName = c.readString()
                field == 5 && wire == 0 -> f.functionOffset = c.readVarint()
                field == 6 && wire == 2 -> f.fileName = c.readString()
                field == 9 && wire == 2 -> f.buildId = c.readString()
                else -> c.skip(wire)
            }
        }
        return f
    }

    private fun archName(arch: Int): String = when (arch) {
        0 -> "arm"
        1 -> "arm64"
        2 -> "x86"
        3 -> "x86_64"
        4 -> "riscv64"
        else -> "arch($arch)"
    }

    private fun format(t: TombstoneData): String {
        val sb = StringBuilder()
        sb.appendLine("*** *** *** *** *** *** *** *** *** *** *** *** *** *** *** ***")
        if (t.buildFingerprint.isNotEmpty()) sb.appendLine("Build fingerprint: '${t.buildFingerprint}'")
        sb.appendLine("ABI: '${archName(t.arch)}'")
        if (t.timestamp.isNotEmpty()) sb.appendLine("Timestamp: ${t.timestamp}")
        if (t.commandLine.isNotEmpty()) sb.appendLine("Cmdline: ${t.commandLine.joinToString(" ")}")
        val crashThread = t.threads[t.tid]
        val threadLabel = crashThread?.name?.takeIf { it.isNotEmpty() } ?: "unknown"
        sb.appendLine("pid: ${t.pid}, tid: ${t.tid}, name: $threadLabel >>> uid: ${t.uid} <<<")
        if (t.selinuxLabel.isNotEmpty()) sb.appendLine("selinux: ${t.selinuxLabel}")
        t.signal?.let { s ->
            val name = s.name.ifEmpty { "SIG${s.number}" }
            val code = s.codeName.ifEmpty { "${s.code}" }
            val fault = if (s.hasFaultAddress) ", fault addr 0x${s.faultAddress.toULong().toString(16)}" else ""
            sb.appendLine("signal ${s.number} ($name), code ${s.code} ($code)$fault")
        }
        if (t.abortMessage.isNotEmpty()) sb.appendLine("Abort message: '${t.abortMessage}'")
        t.causes.forEach { cause -> sb.appendLine("Cause: $cause") }

        if (crashThread != null && crashThread.frames.isNotEmpty()) {
            sb.appendLine("backtrace:")
            crashThread.frames.forEachIndexed { idx, frame ->
                sb.appendLine(formatFrame(idx, frame))
                if (sb.length >= MAX_CHARS) return sb.substring(0, MAX_CHARS) + "\n… (truncated)"
            }
        }

        val others = t.threads.values.filter { it.id != t.tid && it.frames.isNotEmpty() }
        if (others.isNotEmpty() && sb.length < MAX_CHARS) {
            sb.appendLine()
            sb.appendLine("other threads (${others.size}):")
            for (th in others) {
                sb.appendLine("  tid ${th.id} (${th.name.ifEmpty { "unnamed" }}): ${formatFrame(0, th.frames.first()).trim()}")
                if (sb.length >= MAX_CHARS) break
            }
        }
        return if (sb.length > MAX_CHARS) sb.substring(0, MAX_CHARS) + "\n… (truncated)" else sb.toString().trimEnd()
    }

    private fun formatFrame(index: Int, f: BacktraceFrame): String {
        val pcHex = f.relPc.toULong().toString(16).padStart(16, '0')
        val file = f.fileName.ifEmpty { "<anonymous>" }
        val fn = if (f.functionName.isNotEmpty()) {
            val off = if (f.functionOffset != 0L) "+${f.functionOffset}" else ""
            " (${f.functionName}$off)"
        } else ""
        val bid = if (f.buildId.isNotEmpty()) " (BuildId: ${f.buildId})" else ""
        return "    #${index.toString().padStart(2, '0')} pc $pcHex  $file$fn$bid"
    }
}
