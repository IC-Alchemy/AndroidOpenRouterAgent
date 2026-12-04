package com.example.openrouteragent

import com.example.openrouteragent.data.swarm.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Base64
import java.util.zip.GZIPInputStream
import kotlin.random.Random

class ReplayFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun item(id: String, created: Long, goal: String = "goal $id") =
        RunListItem(id, goal, "COMPLETED", reason = null, spent = 0.25, createdAt = created, updatedAt = created + 10, agents = 3)

    // --- the store ---

    @Test fun storeRoundTripNewestFirst() {
        val store = ReplayStore(tmp.newFolder("replays"))
        assertTrue(store.list().isEmpty())
        store.save("a", """{"run":"a"}""", item("a", 100))
        store.save("c", """{"run":"c"}""", item("c", 300))
        store.save("b", """{"run":"b"}""", item("b", 200))
        assertEquals(listOf("c", "b", "a"), store.list().map { it.id })
        assertEquals(item("b", 200), store.list()[1])
        assertEquals("""{"run":"b"}""", store.load("b"))
        // A new store over the same folder (the app restarted) sees the same replays.
        assertEquals(listOf("c", "b", "a"), ReplayStore(tmp.root.resolve("replays")).list().map { it.id })
        store.delete("b")
        assertEquals(listOf("c", "a"), store.list().map { it.id })
        assertNull(store.load("b"))
        assertEquals("""{"run":"a"}""", store.load("a"))
    }

    @Test fun savingAgainReplacesTheEntryAndTheBundle() {
        val store = ReplayStore(tmp.newFolder("replays"))
        store.save("a", """{"v":1}""", item("a", 100).copy(status = "RUNNING"))
        store.save("a", """{"v":2}""", item("a", 100).copy(status = "COMPLETED", spent = 1.5))
        assertEquals(1, store.list().size)
        assertEquals("COMPLETED", store.list().single().status)
        assertEquals(1.5, store.list().single().spent, 0.0)
        assertEquals("""{"v":2}""", store.load("a"))
    }

    @Test fun unicodeAndLargeBundlesComeBackByteForByte() {
        val store = ReplayStore(tmp.newFolder("replays"))
        val bundle = """{"text":"café ☃ 🚀 </script> $1 \\ "}""" + " ".repeat(50_000)
        store.save("u", bundle, item("u", 1, goal = "Café ☃"))
        assertEquals(bundle, store.load("u"))
        assertEquals("Café ☃", store.list().single().goal)
    }

    @Test fun missingAndHostileIdsAreHarmless() {
        val dir = tmp.newFolder("replays")
        val store = ReplayStore(dir)
        assertNull(store.load("nope"))
        store.delete("nope")
        // A run id comes from the network: it must never name a file outside the folder.
        val outside = tmp.root.resolve("secret.json").apply { writeText("keep") }
        for (bad in listOf("../secret", "..\\secret", "a/b", "", ".", "..", "index", "a b")) {
            assertNull(bad, store.load(bad))
            store.delete(bad)
            assertThrows(bad, IllegalArgumentException::class.java) { store.save(bad, "{}", item("x", 1)) }
        }
        assertEquals("keep", outside.readText())
        assertTrue(store.list().isEmpty())
    }

    private fun bundleOf(id: String, goal: String, created: Long) =
        """{"format":"swarm-run-bundle","version":1,"run":{"id":"$id","goal":"$goal","status":"COMPLETED","reason":null,"spent":0.5,"createdAt":$created,"updatedAt":${created + 5}},""" +
            """"nodes":[{"id":"l","kind":"LOCAL_AGENT"},{"id":"s","kind":"OR_SUBAGENT"},{"id":"c","kind":"LOCAL_AGENT"}],"events":[],"summary":null}"""

    @Test fun aDamagedOrMissingIndexIsRebuiltFromTheSavedBundles() {
        val dir = tmp.newFolder("replays")
        val store = ReplayStore(dir)
        store.save("a", bundleOf("a", "first", 100), item("a", 100))
        store.save("b", bundleOf("b", "second", 200), item("b", 200))
        dir.resolve("c.json").writeText("not a bundle")
        for (damage in listOf<(java.io.File) -> Unit>({ it.writeText("{not json") }, { it.delete() })) {
            damage(dir.resolve("index.json"))
            val rebuilt = ReplayStore(dir).list()
            // Newest first, taken from each bundle's own run header; a file that is no bundle is not listed.
            assertEquals(listOf("b", "a"), rebuilt.map { it.id })
            assertEquals(RunListItem("b", "second", "COMPLETED", null, 0.5, 200, 205, agents = 2), rebuilt[0])
        }
        // The next save keeps what the rebuild found.
        dir.resolve("index.json").writeText("[[")
        store.save("d", bundleOf("d", "third", 300), item("d", 300))
        assertEquals(listOf("d", "b", "a"), store.list().map { it.id })
    }

    @Test fun aFolderWithNoSavesListsNothing() {
        assertTrue(ReplayStore(tmp.root.resolve("never-made")).list().isEmpty())
        assertTrue(ReplayStore(tmp.newFolder("empty")).list().isEmpty())
    }

    @Test fun anIndexEntryWhoseFileIsGoneIsNotListed() {
        val dir = tmp.newFolder("replays")
        val store = ReplayStore(dir)
        store.save("a", "{}", item("a", 1))
        store.save("b", "{}", item("b", 2))
        assertTrue(dir.resolve("a.json").delete())
        assertEquals(listOf("b"), store.list().map { it.id })
    }

    @Test fun saveLeavesNoTemporaryFilesBehind() {
        val dir = tmp.newFolder("replays")
        val store = ReplayStore(dir)
        store.save("a", "{}", item("a", 1))
        store.save("a", "{}", item("a", 1))
        assertEquals(setOf("a.json", "index.json"), dir.list()!!.toSet())
    }

    // --- the export ---

    private val player = """<!doctype html><html><head><meta charset="utf-8"><title>Replay</title></head><body>
        |<script type="application/octet-stream" id="bundle"></script>
        |<script>const el = document.getElementById("bundle");</script></body></html>""".trimMargin()

    private fun embedded(html: String): String {
        val open = "id=\"bundle\">"
        val from = html.indexOf(open) + open.length
        return html.substring(from, html.indexOf("</script>", from))
    }
    private fun gunzip(base64: String) = GZIPInputStream(ByteArrayInputStream(Base64.getDecoder().decode(base64))).use { String(it.readBytes(), Charsets.UTF_8) }

    @Test fun exportEmbedsDecodableBundle() {
        val bundle = """{"format":"swarm-run-bundle","version":1,"note":"café ☃ 🚀 </script><script>alert(1)</script> ${'$'}1 \\ \n"}"""
        val html = ReplayExport.html(player, bundle)
        assertEquals("exactly one bundle element", 1, Regex("id=\"bundle\"").findAll(html).count())
        val base64 = embedded(html)
        assertTrue("not empty", base64.isNotEmpty())
        assertTrue("one unbroken base64 line: $base64", base64.matches(Regex("[A-Za-z0-9+/]+={0,2}")))
        assertEquals(bundle, gunzip(base64))
        // The rest of the player is untouched, and nothing the bundle holds can close the element early.
        assertEquals(player.substringBefore("id=\"bundle\">"), html.substringBefore("id=\"bundle\">"))
        assertEquals(player.substringAfter("id=\"bundle\">"), html.substringAfter(base64))
        assertEquals(2, Regex("</script>").findAll(html).count())
    }

    @Test fun exportWorksWhateverTheAttributeOrder() {
        val html = ReplayExport.html("<body><script id=\"bundle\" type=\"application/octet-stream\"></script></body>", "{}")
        val body = html.substringAfter("type=\"application/octet-stream\">").substringBefore("</script>")
        assertEquals("{}", gunzip(body))
    }

    @Test fun exportRefusesAPlayerWithoutExactlyOneEmptyBundleElement() {
        for (bad in listOf("<html></html>",
            "<script id=\"bundle\"></script><script id=\"bundle\"></script>",
            "<script id=\"bundle\">already full</script>")) {
            assertThrows(bad, IllegalArgumentException::class.java) { ReplayExport.html(bad, "{}") }
        }
    }

    @Test fun exportAddsNothingButTheBundle() {
        // The export is the player plus the bundle and nothing else.
        val html = ReplayExport.html(player, """{"run":{"id":"r"}}""")
        assertEquals(player.length + embedded(html).length, html.length)
    }

    @Test fun bigBundleExportsAndDecodes() {
        val bundle = syntheticBundle(20_000)
        assertTrue("bundle is big enough to matter", bundle.length > 3_000_000)
        val started = System.nanoTime()
        val html = ReplayExport.html(player, bundle)
        val decoded = gunzip(embedded(html))
        val ms = (System.nanoTime() - started) / 1_000_000
        assertEquals(bundle, decoded)
        assertTrue("20 000 events took $ms ms", ms < 2_000)
    }

    private fun syntheticBundle(events: Int): String {
        val random = Random(7)
        val words = listOf("oscillator", "filter", "aliasing", "BLEP", "x86", "SIMD", "buffer", "latency", "tool", "agent", "plan", "review", "{", "}", "\"quote\"", "\\", "é", "🚀")
        return buildString {
            append("""{"format":"swarm-run-bundle","version":1,"exportedAt":1,"inProgress":false,"run":{"id":"r","goal":"g"},"nodes":[{"id":"lead","name":"Lead"}],"events":[""")
            repeat(events) { i ->
                if (i > 0) append(',')
                val text = (0 until 40).joinToString(" ") { words[random.nextInt(words.size)] }
                    .replace("\\", "\\\\").replace("\"", "\\\"")
                append("""{"id":${i + 1},"t":${1_000L + i * 37},"type":"TEXT","node":"lead","p":{"text":"$text","tEnd":${1_000L + i * 37 + 20}}}""")
            }
            append("""],"summary":null}""")
        }
    }

    // --- the file name ---

    private fun at(zone: ZoneId, y: Int, mo: Int, d: Int, h: Int, mi: Int) = ZonedDateTime.of(y, mo, d, h, mi, 0, 0, zone).toInstant().toEpochMilli()

    @Test fun fileNameSlug() {
        val utc = ZoneId.of("UTC")
        assertEquals("swarm-design-a-anti-aliassed-oscillator-for-th-20261202-1827.html",
            ReplayExport.fileName("Design a anti aliassed oscillator for the x86 at...", at(utc, 2026, 12, 2, 18, 27), utc))
        // The date is in the phone's zone, not UTC.
        val tokyo = ZoneId.of("Asia/Tokyo")
        assertEquals("swarm-hi-20261203-0327.html", ReplayExport.fileName("Hi", at(utc, 2026, 12, 2, 18, 27), tokyo))
        // The slug is cut at 40 characters and never ends on a dash.
        assertEquals("swarm-" + "a".repeat(39) + "-20261202-1827.html",
            ReplayExport.fileName("a".repeat(39) + "-bbb", at(utc, 2026, 12, 2, 18, 27), utc))
        // Accents fold, punctuation and symbols collapse into one dash, and an empty slug still names the file.
        assertEquals("swarm-cafe-au-lait-20261202-1827.html", ReplayExport.fileName("  Café -- au / lait!! ", at(utc, 2026, 12, 2, 18, 27), utc))
        assertEquals("swarm-run-20261202-1827.html", ReplayExport.fileName("☃ 🚀 ...", at(utc, 2026, 12, 2, 18, 27), utc))
        assertEquals("swarm-run-20261202-1827.html", ReplayExport.fileName("", at(utc, 2026, 12, 2, 18, 27), utc))
        // Nothing in it can leave a folder.
        val name = ReplayExport.fileName("../../etc/passwd \\ x", at(utc, 2026, 12, 2, 18, 27), utc)
        assertTrue(name, name.matches(Regex("swarm-[a-z0-9-]+-\\d{8}-\\d{4}\\.html")))
    }
}
