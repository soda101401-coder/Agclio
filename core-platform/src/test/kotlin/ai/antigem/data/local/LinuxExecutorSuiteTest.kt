package ai.antigem.data.local

import org.junit.Assert.*
import org.junit.Test

class LinuxExecutorSuiteTest {

    private enum class SuiteCheckStatus {
        PASS, FAIL, UNSUPPORTED, MISSING, SKIPPED;

        companion object {
            fun parse(raw: String): SuiteCheckStatus? = when (raw) {
                "pass" -> PASS
                "fail" -> FAIL
                "unsupported" -> UNSUPPORTED
                "missing" -> MISSING
                "skipped" -> SKIPPED
                else -> null
            }
        }
    }

    private data class BenchMetric(
        val value: Double,
        val unit: String
    )

    private data class SuiteReport(
        val executor: String,
        val complete: Boolean,
        val checks: Map<String, SuiteCheckStatus>,
        val benchmarks: Map<String, BenchMetric>
    )

    private data class SuiteComparison(
        val regressions: List<String>,
        val improvements: List<String>,
        val speedupRatios: Map<String, Double>
    )

    private fun parseSuiteOutput(executor: String, stdout: String, exitCode: Int): SuiteReport {
        val checks = LinkedHashMap<String, SuiteCheckStatus>()
        val benchmarks = LinkedHashMap<String, BenchMetric>()
        var sawComplete = false
        var valid = (exitCode == 0)

        for (rawLine in stdout.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            when {
                line == "agclio-suite:complete" -> {
                    if (sawComplete) valid = false
                    sawComplete = true
                }
                line.startsWith("agclio-suite:") -> {
                    val body = line.removePrefix("agclio-suite:")
                    val eq = body.indexOf('=')
                    if (eq <= 0) {
                        valid = false
                        continue
                    }
                    val key = body.substring(0, eq)
                    val status = SuiteCheckStatus.parse(body.substring(eq + 1))
                    if (!key.contains('.') || status == null || checks.containsKey(key)) {
                        valid = false
                    } else {
                        checks[key] = status
                    }
                }
                line.startsWith("agclio-bench:") -> {
                    val body = line.removePrefix("agclio-bench:")
                    val eq = body.indexOf('=')
                    val colon = body.lastIndexOf(':')
                    if (eq <= 0 || colon <= eq + 1) {
                        valid = false
                        continue
                    }
                    val metric = body.substring(0, eq)
                    val value = body.substring(eq + 1, colon).toDoubleOrNull()
                    val unit = body.substring(colon + 1)
                    if (value == null || !value.isFinite() || unit.isEmpty() || benchmarks.containsKey(metric)) {
                        valid = false
                    } else {
                        benchmarks[metric] = BenchMetric(value, unit)
                    }
                }
            }
        }

        return SuiteReport(
            executor = executor,
            complete = valid && sawComplete,
            checks = checks,
            benchmarks = benchmarks
        )
    }

    private fun compareReports(baseline: SuiteReport, candidate: SuiteReport): SuiteComparison {
        val regressions = mutableListOf<String>()
        val improvements = mutableListOf<String>()
        val allKeys = (baseline.checks.keys + candidate.checks.keys).sorted()
        for (key in allKeys) {
            val b = baseline.checks[key]
            val c = candidate.checks[key]
            if (b == SuiteCheckStatus.PASS && c == SuiteCheckStatus.FAIL) {
                regressions += key
            } else if ((b == SuiteCheckStatus.FAIL || b == SuiteCheckStatus.UNSUPPORTED) && c == SuiteCheckStatus.PASS) {
                improvements += key
            }
        }

        val speedups = LinkedHashMap<String, Double>()
        for ((metric, bVal) in baseline.benchmarks) {
            val cVal = candidate.benchmarks[metric] ?: continue
            if (bVal.unit != cVal.unit || bVal.value <= 0.0 || cVal.value <= 0.0) continue
            val ratio = if (metric.endsWith("_mbps") || bVal.unit == "MB/s") {
                cVal.value / bVal.value
            } else {
                bVal.value / cVal.value
            }
            speedups[metric] = ratio
        }

        return SuiteComparison(regressions, improvements, speedups)
    }

    private fun readLinuxResource(name: String): String {
        val stream = javaClass.classLoader?.getResourceAsStream("linux/$name")
        assertNotNull("Expected classpath resource linux/$name to exist", stream)
        return stream!!.bufferedReader().use { it.readText() }
    }

    @Test
    fun allLinuxProbeResourcesExistOnClasspath() {
        val expectedFiles = listOf(
            "guest-filesystem-probe.c",
            "guest-hardlink-boundary.c",
            "guest-hardlink-probe.sh",
            "guest-ipc-probe.c",
            "guest-network-probe.sh",
            "guest-page-fixture.c",
            "guest-page-probe.c",
            "guest-proc-probe.c",
            "guest-process-probe.c",
            "guest-compat-extra.c",
            "guest-runtime-signals.sh",
            "guest-bench.sh",
            "guest-executor-suite.sh"
        )
        for (file in expectedFiles) {
            val content = readLinuxResource(file)
            assertTrue("Resource linux/$file should not be empty", content.isNotBlank())
        }

        val compatExtra = readLinuxResource("guest-compat-extra.c")
        assertTrue(compatExtra.contains("openat2"))
        assertTrue(compatExtra.contains("ro-mount"))
        assertTrue(compatExtra.contains("sysv-sem"))
        assertTrue(compatExtra.contains("page-16k-extra"))

        val runtimeSignals = readLinuxResource("guest-runtime-signals.sh")
        assertTrue(runtimeSignals.contains("GOMAXPROCS=2"))
        assertTrue(runtimeSignals.contains("agclio-runtime-signals=complete"))

        val bench = readLinuxResource("guest-bench.sh")
        assertTrue(bench.contains("exec_true_ms"))
        assertTrue(bench.contains("stat_10k_ms"))
        assertTrue(bench.contains("fstat_10k_ms"))
        assertTrue(bench.contains("--bind-dir"))
        assertTrue(bench.contains("open_read_close_5k_ms"))
        assertTrue(bench.contains("fork_pipe_200_ms"))
        assertTrue(bench.contains("tree_walk_ms"))
        assertTrue(bench.contains("seq_io_mbps"))
        assertTrue(bench.contains("runtime_cold_ms"))

        val suite = readLinuxResource("guest-executor-suite.sh")
        assertTrue(suite.contains("--executor"))
        assertTrue(suite.contains("--json-out"))
        assertTrue(suite.contains("agclio-suite:complete"))
    }

    @Test
    fun parsesSuiteChecksAndBenchmarksCleanly() {
        val sample = """
            agclio-suite:filesystem.core=pass
            agclio-suite:compat.openat2=pass
            agclio-suite:compat.ro-mount=pass
            agclio-suite:compat.sysv-sem=unsupported
            agclio-suite:runtime.go-gomaxprocs-sigterm=missing
            agclio-suite:network.direct-dns=skipped
            agclio-bench:exec_true_ms=420.50:ms
            agclio-bench:stat_10k_ms=95.25:ms
            agclio-bench:bind_fstat_10k_ms=90.00:ms
            agclio-bench:seq_io_mbps=310.00:MB/s
            agclio-suite:complete
        """.trimIndent()

        val report = parseSuiteOutput("crest", sample, 0)
        assertTrue(report.complete)
        assertEquals(SuiteCheckStatus.PASS, report.checks["filesystem.core"])
        assertEquals(SuiteCheckStatus.PASS, report.checks["compat.openat2"])
        assertEquals(SuiteCheckStatus.UNSUPPORTED, report.checks["compat.sysv-sem"])
        assertEquals(SuiteCheckStatus.MISSING, report.checks["runtime.go-gomaxprocs-sigterm"])
        assertEquals(SuiteCheckStatus.SKIPPED, report.checks["network.direct-dns"])
        assertEquals(420.50, report.benchmarks["exec_true_ms"]!!.value, 0.001)
        assertEquals("ms", report.benchmarks["exec_true_ms"]!!.unit)
        assertEquals(90.00, report.benchmarks["bind_fstat_10k_ms"]!!.value, 0.001)
        assertEquals(310.00, report.benchmarks["seq_io_mbps"]!!.value, 0.001)
        assertEquals("MB/s", report.benchmarks["seq_io_mbps"]!!.unit)
    }

    @Test
    fun rejectsIncompleteDuplicateOrInvalidSuiteOutput() {
        val valid = """
            agclio-suite:filesystem.core=pass
            agclio-bench:exec_true_ms=100.0:ms
            agclio-suite:complete
        """.trimIndent()

        assertFalse(parseSuiteOutput("proot", valid, 1).complete)
        assertFalse(parseSuiteOutput("proot", valid.replace("agclio-suite:complete", ""), 0).complete)
        assertFalse(parseSuiteOutput("proot", "$valid\nagclio-suite:filesystem.core=fail", 0).complete)
        assertFalse(parseSuiteOutput("proot", valid.replace("=pass", "=unknown"), 0).complete)
        for (invalid in listOf("NaN", "Infinity", "-Infinity")) {
            assertFalse(parseSuiteOutput("proot", valid.replace("100.0:ms", "$invalid:ms"), 0).complete)
        }
    }

    @Test
    fun comparesProotVsCrestAndBurrowSpeedupsAndRegressions() {
        val prootOut = """
            agclio-suite:filesystem.core=pass
            agclio-suite:compat.openat2=pass
            agclio-suite:compat.ro-mount=unsupported
            agclio-bench:exec_true_ms=1000.0:ms
            agclio-bench:stat_10k_ms=400.0:ms
            agclio-bench:seq_io_mbps=150.0:MB/s
            agclio-suite:complete
        """.trimIndent()

        val crestOut = """
            agclio-suite:filesystem.core=pass
            agclio-suite:compat.openat2=pass
            agclio-suite:compat.ro-mount=pass
            agclio-bench:exec_true_ms=250.0:ms
            agclio-bench:stat_10k_ms=100.0:ms
            agclio-bench:seq_io_mbps=300.0:MB/s
            agclio-suite:complete
        """.trimIndent()

        val burrowOut = """
            agclio-suite:filesystem.core=pass
            agclio-suite:compat.openat2=fail
            agclio-suite:compat.ro-mount=pass
            agclio-bench:exec_true_ms=200.0:ms
            agclio-bench:stat_10k_ms=80.0:ms
            agclio-bench:seq_io_mbps=375.0:MB/s
            agclio-suite:complete
        """.trimIndent()

        val proot = parseSuiteOutput("proot", prootOut, 0)
        val crest = parseSuiteOutput("crest", crestOut, 0)
        val burrow = parseSuiteOutput("burrow", burrowOut, 0)

        val prootVsCrest = compareReports(proot, crest)
        assertTrue(prootVsCrest.regressions.isEmpty())
        assertEquals(listOf("compat.ro-mount"), prootVsCrest.improvements)
        assertEquals(4.0, prootVsCrest.speedupRatios["exec_true_ms"]!!, 0.001)
        assertEquals(4.0, prootVsCrest.speedupRatios["stat_10k_ms"]!!, 0.001)
        assertEquals(2.0, prootVsCrest.speedupRatios["seq_io_mbps"]!!, 0.001)

        val prootVsBurrow = compareReports(proot, burrow)
        assertEquals(listOf("compat.openat2"), prootVsBurrow.regressions)
        assertEquals(listOf("compat.ro-mount"), prootVsBurrow.improvements)
        assertEquals(5.0, prootVsBurrow.speedupRatios["exec_true_ms"]!!, 0.001)
        assertEquals(2.5, prootVsBurrow.speedupRatios["seq_io_mbps"]!!, 0.001)
    }
}
