package com.voicecontrol.app

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DictationTermsTest {
    private val asset = File("src/main/assets/dictation_terms.tsv")
    private val terms = asset.useLines(block = DictationTerms::fromLines)

    @Test
    fun normalizesModernMixedTermsAndKnownChineseTypos() {
        assertEquals(
            "我用ChatGPT聊多模态模型，想做图生视频，再分享给B站。",
            terms.correct("我用chat gpt聊多摸态模型，想做图声视频，再分享给b 站。"),
        )
        assertEquals("GLM-5.3 和 Wi-Fi密码", terms.correct("g l m5.3 和 wifi 密码"))
    }

    @Test fun fixesOnlyTheMisspelledWordAndRespectsPersonalSpellings() {
        assertEquals("炎症", terms.correct("严症"))
        assertEquals("炎症很严重，要严肃对待。", terms.correct("严症很严重，要严肃对待。"))
        assertEquals("严症", terms.correct("严症", listOf("严症")))
        assertEquals("严重、严正、验证、炎症和天空", terms.correct("严重、严正、验证、炎症和天空"))
    }

    @Test
    fun prefersLongerAliasAndHandlesMoreThanOneOccurrence() {
        assertEquals(
            "DeepSeek V4 Pro，DeepSeek，DeepSeek V4 Pro。",
            terms.correct("deep seek v4 pro，deep seek，deep seek v4 pro。"),
        )
    }

    @Test
    fun preservesPersonalWordsEvenWhenTheyOverlapAnAlias() {
        assertEquals("多摸态模型和ChatGPT", terms.correct("多摸态模型和chat gpt", listOf("多摸态")))
    }

    @Test
    fun preservesOrdinaryTextAndPartialEnglishNames() {
        val text = "继续看评论，别按返回。多模式模型。mychat gpt。chat gptPlus。g l m5.3.1"
        assertEquals(text, terms.correct(text))
    }

    @Test
    fun usesRecognizerSpacesForEnglishAndCompactsChineseBeforeCorrection() {
        val raw = "  我 用 chat g p t 做 多摸态 模型 ， 再用 Vibe Coding。  "
        val formatted = DictationTerms.preserveWordSpacing(raw)
        assertEquals("我用 chat g p t 做多摸态模型，再用 Vibe Coding。", formatted)
        assertEquals("我用 ChatGPT 做多模态模型，再用 Vibe Coding。", terms.correct(formatted))
    }

    @Test
    fun correctsMixedWordsAndKnownTyposInLongUtterances() {
        assertEquals(
            "我先去 B站看教程学会 P图以后再决定封面上的 C位放什么",
            terms.correct("我先去 B 站看教程学会 P 图以后再决定封面上的 C 位放什么"),
        )
        assertEquals(
            "我用 AI 做图生视频然后把文生图的流程分享到 B站",
            terms.correct("我用 AI 做图生视频然后把文声图的流程分享到 B 站"),
        )
        assertEquals(
            "他刚发了个可爱的表情包，还说不用着急，事情顺其自然就行",
            terms.correct("他刚发了个可爱的表情抱，还说不用着急，事情顺其自燃就行"),
        )
    }

    @Test
    fun respectsClauseBoundariesAndKeepsOrdinaryLongUtterances() {
        for (text in listOf(
            "她选的是一出治愈戏，电影的风格也很自然",
            "别把刚才的照片做成图生视频，我想留着原来的样子",
            "这件事情已经安排得有条不紊剩下的就顺其自然吧",
            "这个窗口可以查看评论也可以按返回退出页面",
            "晚饭的时候请把声音调低一点，免得吵到隔壁",
        )) assertEquals(text, terms.correct(text))
    }

    @Test
    fun preservesKnownLongerWordsContainingAnAlias() {
        val text = "朋友送了我一个可爱的表情抱枕"
        assertEquals(text, terms.correct(text))
        assertEquals("朋友发了个可爱的表情包", terms.correct("朋友发了个可爱的表情抱"))
    }

    @Test
    fun keepsUnlistedUnicodeSpellingsWhenCaseInsensitiveRegexMatches() {
        assertEquals("我打开了vıbe coding", terms.correct("我打开了vıbe coding"))
    }

    @Test
    fun bundledDictionaryStaysSmallAndIncludesAttribution() {
        assertTrue(asset.length() < 200_000)
        val lines = asset.readText(Charsets.UTF_8)
        assertTrue(lines.contains("rime-wanxiang/blob/v18.2.0/dicts/mixed.dict.yaml"))
        assertTrue(lines.contains("rime-wanxiang/blob/v18.2.1/dicts/jichu.dict.yaml"))
        assertTrue(lines.contains("creativecommons.org/licenses/by/4.0/"))
        assertTrue(lines.lineSequence().count { it.isNotBlank() && !it.startsWith('#') && '\t' !in it } in 3000..4000)
    }
}
