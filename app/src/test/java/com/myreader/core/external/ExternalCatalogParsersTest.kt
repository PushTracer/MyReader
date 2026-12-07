package com.myreader.core.external

import com.myreader.core.storage.MediaType
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExternalCatalogParsersTest {
    @Test
    fun webDavReturnsOnlySuccessfulImmediateChildren() {
        val url = "https://reader.example/dav/My%20Books/".toHttpUrl()
        val page = parseWebDav(
            """
            <?xml version="1.0"?>
            <d:multistatus xmlns:d="DAV:" xmlns:x="DAV:">
              <d:response><d:href>/dav/My%20Books/</d:href><d:propstat>
                <d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status>
              </d:propstat></d:response>
              <x:response><x:href>Comics</x:href><x:propstat>
                <x:prop><x:displayname>漫画</x:displayname><x:resourcetype><x:collection/></x:resourcetype></x:prop>
                <x:status>HTTP/1.1 200 OK</x:status>
              </x:propstat></x:response>
              <d:response><d:href>/dav/My%20Books/%E6%B5%8B%E8%AF%95%20A.epub</d:href>
                <d:propstat><d:prop><d:getcontentlength>99</d:getcontentlength></d:prop>
                  <d:status>HTTP/1.1 404 Not Found</d:status></d:propstat>
                <d:propstat><d:prop><d:getcontentlength>65536</d:getcontentlength><d:getetag>&quot;rev1&quot;</d:getetag></d:prop>
                  <d:status>HTTP/1.1 200 OK</d:status></d:propstat>
              </d:response>
              <d:response><d:href>hidden.pdf</d:href><d:propstat>
                <d:prop><d:getcontenttype>application/pdf</d:getcontenttype></d:prop>
                <d:status>HTTP/1.1 403 Forbidden</d:status>
              </d:propstat></d:response>
              <d:response><d:href>Comics/nested.cbz</d:href><d:propstat>
                <d:prop><d:getcontenttype>application/zip</d:getcontenttype></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status>
              </d:propstat></d:response>
              <d:response><d:href>https://elsewhere.example/dav/My%20Books/shared.pdf</d:href><d:propstat>
                <d:prop><d:getcontenttype>application/pdf</d:getcontenttype></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status>
              </d:propstat></d:response>
              <d:response><d:href>setup.exe</d:href><d:propstat>
                <d:prop><d:getcontenttype>application/octet-stream</d:getcontenttype></d:prop>
                <d:status>HTTP/1.1 200 OK</d:status>
              </d:propstat></d:response>
            </d:multistatus>
            """.trimIndent().byteInputStream(),
            url
        )
        val (folder, book) = page.entries
        assertEquals(2, page.entries.size)
        assertEquals("漫画", folder.title)
        assertEquals("https://reader.example/dav/My%20Books/Comics/", folder.location)
        assertTrue(folder.isFolder)
        assertEquals("测试 A.epub", book.title)
        assertEquals(MediaType.EPUB, book.mediaType)
        assertEquals(65536L, book.size)
        assertTrue(book.revision.contains("\"rev1\""))
        assertNull(page.next)
    }

    @Test
    fun atomOpdsResolvesXmlBasePaginationAndDirectAcquisitions() {
        val page = parseOpds(
            """
            <a:feed xmlns:a="http://www.w3.org/2005/Atom" xml:base="/library/">
              <a:link rel="next" href="browse?page=2&amp;order=recent"/>
              <a:entry><a:title>分类</a:title>
                <a:link type="application/atom+xml;profile=opds-catalog" href="genres"/>
              </a:entry>
              <a:entry xml:base="books/">
                <a:id>urn:uuid:stable-book</a:id><a:title>书名 &amp; 副标题</a:title>
                <a:updated>2026-12-07T00:00:00Z</a:updated>
                <a:link rel="http://opds-spec.org/acquisition/buy" href="checkout" type="application/pdf"/>
                <a:link rel="http://opds-spec.org/acquisition" href="web.html" type="text/html"/>
                <a:link rel="http://opds-spec.org/acquisition/open-access" href="download?token=x" type="application/pdf" length="128"/>
              </a:entry>
              <a:entry><a:title>Invalid scheme</a:title>
                <a:link rel="http://opds-spec.org/acquisition" href="file:///private/book.pdf" type="application/pdf"/>
              </a:entry>
              <a:entry><a:title>Embedded credentials</a:title>
                <a:link rel="http://opds-spec.org/acquisition" href="https://name:password@reader.example/book.pdf"/>
              </a:entry>
            </a:feed>
            """.trimIndent().byteInputStream(),
            "https://reader.example/opds".toHttpUrl()
        )
        assertEquals(2, page.entries.size)
        val (navigation, publication) = page.entries
        assertTrue(navigation.isFolder)
        assertEquals("https://reader.example/library/genres", navigation.location)
        assertEquals("https://reader.example/library/books/download?token=x", publication.location)
        assertEquals("书名 & 副标题", publication.title)
        assertEquals("urn:uuid:stable-book", publication.identity)
        assertEquals("2026-12-07T00:00:00Z", publication.revision)
        assertEquals(128L, publication.size)
        assertFalse(publication.isFolder)
        assertEquals(MediaType.PDF, publication.mediaType)
        assertEquals("https://reader.example/library/browse?page=2&order=recent", page.next)
    }

    @Test
    fun jsonOpdsIncludesGroupedPublicationsAndSupportsStringOrArrayRelations() {
        val page = parseOpdsJson(
            """
            {
              "navigation": [{"href":"categories","title":"Categories"}],
              "publications": [{"metadata":{"title":"Preview only"},"links":[
                {"href":"sample.epub","rel":"http://opds-spec.org/acquisition/sample"}
              ]}],
              "groups": [{"publications":[{"metadata":{"title":"Comic","identifier":"urn:book:1"},
                "links":[{"href":"https://cdn.example/book","type":"application/vnd.comicbook+zip",
                  "rel":["alternate","http://opds-spec.org/acquisition"]}]}]}],
              "links":[{"rel":"next","href":"?page=2"}]
            }
            """.trimIndent(),
            "https://reader.example/catalog/".toHttpUrl()
        )
        assertEquals(listOf("Categories", "Comic"), page.entries.map { it.title })
        assertEquals("https://reader.example/catalog/categories", page.entries[0].location)
        assertEquals(MediaType.COMIC, page.entries[1].mediaType)
        assertEquals("urn:book:1", page.entries[1].identity)
        assertEquals("https://reader.example/catalog/?page=2", page.next)
    }

    @Test(expected = IllegalArgumentException::class)
    fun xmlCatalogRejectsDocumentTypeDeclarations() {
        parseOpds(
            """<!DOCTYPE feed SYSTEM "https://reader.example/external.dtd"><feed/>""".byteInputStream(),
            "https://reader.example/opds".toHttpUrl()
        )
    }
}
