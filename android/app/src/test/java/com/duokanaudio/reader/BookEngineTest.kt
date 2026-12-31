package com.duokanaudio.reader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BookEngineTest {

    @get:Rule
    val tmpFolder = TemporaryFolder()

    private fun makeMinimalEpub(target: File) {
        ZipOutputStream(target.outputStream()).use { zos ->
            fun add(name: String, content: String) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
            add("mimetype", "application/epub+zip")
            add(
                "META-INF/container.xml",
                """<?xml version="1.0"?>
<container version="1.0" xmlns="urn:oasis:names:tc:opendocument:xmlns:container">
  <rootfiles><rootfile full-path="OEBPS/content.opf" media-type="application/oebps-package+xml"/></rootfiles>
</container>""",
            )
            add(
                "OEBPS/content.opf",
                """<?xml version="1.0" encoding="utf-8"?>
<package xmlns="http://www.idpf.org/2007/opf" version="2.0">
  <metadata xmlns:dc="http://purl.org/dc/elements/1.1/">
    <dc:title>山海测试录</dc:title>
    <dc:creator>测试作者</dc:creator>
  </metadata>
  <manifest>
    <item id="ncx" href="toc.ncx" media-type="application/x-dtbncx+xml"/>
    <item id="ch1" href="text/ch1.xhtml" media-type="application/xhtml+xml"/>
    <item id="ch2" href="text/ch2.xhtml" media-type="application/xhtml+xml"/>
  </manifest>
  <spine toc="ncx">
    <itemref idref="ch1"/>
    <itemref idref="ch2"/>
  </spine>
</package>""",
            )
            add(
                "OEBPS/toc.ncx",
                """<?xml version="1.0" encoding="utf-8"?>
<ncx xmlns="http://www.daisy.org/z3986/2005/ncx/" version="2005-1">
  <navMap>
    <navPoint id="n1"><navLabel><text>第一回 启程</text></navLabel><content src="text/ch1.xhtml"/></navPoint>
    <navPoint id="n2"><navLabel><text>第二回 归途</text></navLabel><content src="text/ch2.xhtml"/></navPoint>
  </navMap>
</ncx>""",
            )
            add(
                "OEBPS/text/ch1.xhtml",
                """<html><head><title>ignore</title><style>p{color:red}</style></head>
<body><h1>第一回 启程</h1><p>长孙先生踏雪而来，风声猎猎。</p><p>前方灯火未熄。</p></body></html>""",
            )
            add(
                "OEBPS/text/ch2.xhtml",
                """<html><body><h2>第二回 归途</h2><p>山河已暮，归鸟入林。</p></body></html>""",
            )
        }
    }

    @Test
    fun testTxtGbkEpubSearchBookmarksHighlightsAndSecrets() {
        val engine = BookEngine(tmpFolder.newFolder("app_data"))

        // 1. GBK TXT 分章与长段切分
        val rawTxt = "楔子\n很久以前，山中有一座古寺。\n\n第一章 风起\n第一段包含逗号，不按逗号切碎。第二句。\n\n第二章 雨落\n夜雨敲窗。\n"
        val gbkBytes = rawTxt.toByteArray(Charset.forName("GB18030"))
        val parsedTxt = BookEngine.parseTxtBook(gbkBytes, "测试小说")
        assertEquals(3, parsedTxt.chapters.size)
        assertEquals("第一章 风起", parsedTxt.chapters[1].title)
        assertEquals(1, parsedTxt.chapters[1].paragraphs.size)

        // 2. 导入 EPUB
        val epubFile = File(tmpFolder.root, "demo.epub")
        makeMinimalEpub(epubFile)
        val meta = engine.importBookFile("demo.epub", epubFile)
        val bookId = meta.getString("id")
        assertEquals("山海测试录", meta.getString("title"))
        assertEquals(2, meta.getInt("chapter_count"))

        // 3. 章节进度字数统计 + 全书搜索
        val ch0 = engine.getBookChapter(bookId, 0)
        assertEquals("第一回 启程", ch0.getString("title"))
        assertEquals(2, ch0.getJSONArray("paragraphs").length())
        assertTrue(ch0.getInt("book_total_chars") > 10)

        val search = engine.searchBook(bookId, "长孙")
        assertEquals(1, search.getInt("total_matches"))
        val hit = search.getJSONArray("results").getJSONObject(0)
        assertEquals(0, hit.getInt("chapter_index"))

        // 4. 多音字替换
        engine.savePronunciationMap(JSONObject().put("长孙", "掌孙"))
        assertEquals("掌孙先生踏雪而来。", engine.applyPronunciation("长孙先生踏雪而来。"))

        // 5. 书签 + 划词高亮 + Markdown 导出
        val bmAdd = engine.toggleBookmark(bookId, 0, 0)
        assertTrue(bmAdd.getBoolean("added"))
        val hl = engine.upsertHighlight(bookId, 0, 0, 0, 4, "jade", "好句子")
        val hlId = hl.getJSONObject("highlight").getString("id")
        val (_, md) = engine.exportNotesMarkdown(bookId)
        assertTrue(md.contains("好句子"))
        assertTrue(md.contains("## 书签"))
        engine.deleteHighlight(bookId, hlId)
        val bmDel = engine.toggleBookmark(bookId, 0, 0)
        assertFalse(bmDel.getBoolean("added"))

        // 6. 配置与密钥脱敏
        engine.saveSecrets(JSONObject().put("minimax_api_key", "mm-key-1234567890"))
        val status = engine.getSecretStatus()
        assertTrue(status.getJSONObject("minimax").getBoolean("has_key"))
        assertFalse(status.toString().contains("1234567890"))
        val savedCfg = engine.saveConfig(
            JSONObject().put("theme", "parchment").put("provider", "minimax").put("volume", 0.65).put("tts_batch_chars", 450)
        )
        assertEquals("parchment", savedCfg.getString("theme"))
        assertEquals("minimax", savedCfg.getString("provider"))
        assertEquals(0.65, savedCfg.getDouble("volume"), 0.001)
        assertEquals(450, savedCfg.getInt("tts_batch_chars"))

        // 7. 按字数合并短段调度
        val shortParas = listOf("“不可！”", "“为何？”", "韩世忠冷笑一声。", "大帐内顿时安静下来。".repeat(12))
        val b0 = BookEngine.buildNarrationBatch(shortParas, 0, 100)!!
        assertEquals(0, b0.startIdx)
        assertEquals(2, b0.endIdx)
        assertTrue(b0.text.contains("韩世忠"))
        val b1 = BookEngine.buildNarrationBatch(shortParas, b0.endIdx + 1, 100)!!
        assertEquals(3, b1.startIdx)
        assertEquals(3, b1.endIdx)
        val bSingle = BookEngine.buildNarrationBatch(shortParas, 0, 0)!!
        assertEquals(0, bSingle.endIdx)

        // 8. GitHub 更新器版本号对比、仓库名规范化与加速前缀拼接
        assertTrue(AppUpdater.compareVersions("v1.0.4", "1.0.3") > 0)
        assertTrue(AppUpdater.compareVersions("1.0.10", "1.0.3") > 0)
        assertTrue(AppUpdater.compareVersions("v1.1.0", "1.0.9") > 0)
        assertEquals(0, AppUpdater.compareVersions("v1.0.3", "1.0.3"))
        assertTrue(AppUpdater.compareVersions("1.0.2", "1.0.3") < 0)
        assertEquals("Goochuu/audiobook", AppUpdater.normalizeRepoSlug("https://github.com/Goochuu/audiobook/"))
        assertEquals(
            "https://gh-proxy.com/https://github.com/Goochuu/audiobook/releases/download/v1.0.4/a.apk",
            AppUpdater.applyOptionalProxy(
                "https://github.com/Goochuu/audiobook/releases/download/v1.0.4/a.apk",
                "https://gh-proxy.com",
            ),
        )
    }
}
