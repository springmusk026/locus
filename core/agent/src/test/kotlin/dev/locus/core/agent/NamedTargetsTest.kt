package dev.locus.core.agent

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NamedTargetsTest {
    @Test
    fun `a target counts as named only as a whole word or path part`() {
        assertFalse(namesTarget("make me happy", "app"))
        assertFalse(namesTarget("run the test suite", "te"))
        assertFalse(namesTarget("open app.js", "app"))
        assertFalse(namesTarget("anything", ""))
        assertTrue(namesTarget("look in /sdcard/app", "app"))
        assertTrue(namesTarget("the App folder, please", "app"))
        assertTrue(namesTarget("check git status", "git"))
        assertTrue(namesTarget("happy with the app", "app"))
        assertTrue(namesTarget("run ./gradlew test now", "./gradlew test"))
        assertTrue(namesTarget("open example.org.", "example.org"))
    }

    @Test
    fun `next to Chinese, Japanese or Korean characters a target stands alone`() {
        assertTrue(namesTarget("把照片文件夹清理一下", "照片"))
        assertTrue(namesTarget("放到app文件夹", "app"))
        assertTrue(namesTarget("appフォルダに保存して", "app"))
        assertTrue(namesTarget("app폴더에 저장", "app"))
        // Latin letters around it still make it part of a word.
        assertFalse(namesTarget("放到happy文件夹", "app"))
    }
}
