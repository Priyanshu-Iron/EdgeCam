package com.edgecam.core.thermal

import java.io.File
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals

class ThermalLogTest {
    @Test fun header() = assertEquals("elapsed_s,phase,thermalStatus,thermalHeadroom,battery,hardwareProperties,sysfsThermal", ThermalLog.header())

    @Test fun rowLeavesMissingValuesEmpty() = assertEquals(
        "12.3,2,0.00,,31.46,,",
        ThermalLog.row(12_345, 2, mapOf("battery" to 31.456f, "thermalStatus" to 0f, "thermalHeadroom" to Float.NaN)),
    )

    @Test fun fileName() = assertEquals("1970-01-01_00-00-00.csv", ThermalLog.fileName(0, ZoneId.of("UTC")))

    /** tools/tests/test_bench_astro.py parses the same committed file. */
    @Test fun fixtureForPythonIsCurrent() {
        val rows = (0..5).map { ThermalLog.row(it * 10_000L, it / 3, mapOf("battery" to 30f + it / 10f, "thermalStatus" to 0f)) }
        val text = (listOf(ThermalLog.header()) + rows).joinToString("\n", postfix = "\n")
        assertEquals(text, File("../tools/tests/data/thermal_kotlin.csv").readText())
    }
}
