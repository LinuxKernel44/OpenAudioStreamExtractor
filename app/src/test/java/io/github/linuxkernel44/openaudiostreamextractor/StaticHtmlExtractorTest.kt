package io.github.linuxkernel44.openaudiostreamextractor

import io.github.linuxkernel44.openaudiostreamextractor.extract.PlaylistParser
import io.github.linuxkernel44.openaudiostreamextractor.extract.StaticHtmlExtractor
import io.github.linuxkernel44.openaudiostreamextractor.extract.StreamValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Test

class StaticHtmlExtractorTest {
    private val json = """{"hd":"https://streams.example-radios.fr/play/radios/fg/5gW/any/86400/17a.tok%2Fx%3D?format=hd","hls":"https://streams.example-radios.fr/play/radios/fg/5gW/any/86400/17a.tok%2Fx%3D?format=hls","id":"5gW","imageUrl":"https://cdn.example.com/a.jpeg","label":"RADIO FG","type":"RADIO"}"""

    @Test fun findsKeyedStreamsWithoutExtension() {
        val urls = PlaylistParser.findKeyedStreamUrls(json)
        assertEquals(2, urls.size)
        assertTrue(urls.all { it.contains("format=") })
    }

    @Test fun scanIgnoresImages() {
        val urls = StaticHtmlExtractor().scan(json, "https://www.radiofg.com/")
        assertFalse(urls.any { it.endsWith(".jpeg") })
        assertTrue(urls.any { it.contains("format=hd") })
    }

    @Test fun findsLabelNextToUrl() {
        val url = PlaylistParser.findKeyedStreamUrls(json).first()
        assertEquals("RADIO FG", StaticHtmlExtractor().nameNear(json, url))
    }

    @Test fun nameMatchesSiteHost() {
        assertTrue(StreamValidator.nameMatchesSite("RADIO FG", "https://www.radiofg.com/"))
        assertFalse(StreamValidator.nameMatchesSite("FG BOB SINCLAR", "https://www.radiofg.com/"))
    }

    @Test fun resolvesRadioMeStyleBroadcastApi() = runBlocking {
        val server = MockWebServer()
        server.dispatcher = object : mockwebserver3.Dispatcher() {
            override fun dispatch(request: mockwebserver3.RecordedRequest): MockResponse = when (request.url.encodedPath) {
                "/api/stream/1374" -> MockResponse.Builder().body("\"https:\\/\\/live.example.org:3635\\/stream\"").build()
                else -> MockResponse.Builder().body(
                    "<html><div class=\"playbutton-broadcast-page\" data-broadcast=\"1374\" data-name=\"Radio NTI\"></div>" +
                        "<div data-broadcast=\"99\" data-name=\"Other\"></div></html>"
                ).build()
            }
        }
        server.start()
        try {
            val found = StaticHtmlExtractor().extract(server.url("/nti").toString(), 5000)
            assertEquals(listOf("https://live.example.org:3635/stream"), found.map { it.url })
            assertEquals("Radio NTI", found.first().name)
        } finally {
            server.close()
        }
    }
}
