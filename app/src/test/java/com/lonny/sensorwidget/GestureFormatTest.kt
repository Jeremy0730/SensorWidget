package com.lonny.sensorwidget

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class GestureFormatTest {
    private fun appDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        if (File(cwd, "src/main/res/values/strings.xml").exists()) return cwd
        if (File(cwd, "app/src/main/res/values/strings.xml").exists()) return File(cwd, "app")
        error("Cannot locate app module from ${cwd.absolutePath}")
    }

    @Test
    fun gestureResourceStringsFormatCleanly() {
        val root = appDir()
        val files = listOf(
            File(root, "src/main/res/values/strings.xml"),
            File(root, "src/main/res/values-zh/strings.xml"),
        )
        val bad = mutableListOf<String>()
        val re = Regex("""<string name="((?:tool_)?gesture[^"]*)">(.*?)</string>""")
        for (f in files) {
            for (m in re.findAll(f.readText())) {
                val name = m.groupValues[1]
                val value = m.groupValues[2].replace("&amp;", "&")
                if (!value.contains('%')) continue
                try {
                    probe(value)
                } catch (e: Exception) {
                    bad += "${f.name}:$name = $value (${e.javaClass.simpleName}: ${e.message})"
                }
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    @Test
    fun gestureKotlinFormatLiteralsFormatCleanly() {
        val root = appDir()
        val files = listOf("GestureActivity.kt", "GestureTriggerService.kt", "GestureActionExecutor.kt", "ToolsScreen.kt")
            .map { File(root, "src/main/java/com/lonny/sensorwidget/$it") }
        val bad = mutableListOf<String>()
        val call = Regex("\"([^\"]*)\"\\.format\\(")
        for (f in files) {
            f.readLines().forEachIndexed { idx, line ->
                for (m in call.findAll(line)) {
                    val pattern = m.groupValues[1]
                    if (!pattern.contains('%')) continue
                    try {
                        probe(pattern)
                    } catch (e: Exception) {
                        bad += "${f.name}:${idx + 1}: $pattern (${e.javaClass.simpleName}: ${e.message})"
                    }
                }
            }
        }
        assertTrue(bad.joinToString("\n"), bad.isEmpty())
    }

    private fun probe(pattern: String) {
        val attempts = listOf(
            arrayOf<Any>("gesture", 2, 1.5, 1.5f),
            arrayOf<Any>(1.5, 1.5, 2, "gesture"),
            arrayOf<Any>(2, 2, 1.5f, 1.5),
            arrayOf<Any>(1.5f, 1.5f, "gesture", 2),
        )
        var last: Exception? = null
        for (args in attempts) {
            try {
                String.format(Locale.US, pattern, *args)
                return
            } catch (e: java.util.IllegalFormatConversionException) {
                last = e
            } catch (e: java.util.MissingFormatArgumentException) {
                last = e
            }
        }
        throw last ?: IllegalStateException(pattern)
    }
}
