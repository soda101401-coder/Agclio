package com.agclio.data.session

import org.junit.Assert.assertEquals
import org.junit.Test

class AutomaticTitleSeedTest {
    @Test fun chineseAndEnglishSeedsAreShort() {
        assertEquals("修复历史对话页面打开后反", automaticTitleSeed("  修复历史对话页面打开后反复刷新和跳动"))
        assertEquals("Fix Git branch refresh", automaticTitleSeed("Fix Git branch refresh now"))
    }

    @Test fun onlyFirstLineAndRealTermsAreUsed() {
        assertEquals("AGY 登录问题", automaticTitleSeed("  AGY\u3000\u00A0登录问题\nsecond line"))
        assertEquals("Fix Git branch", automaticTitleSeed("Fix\t\u00A0Git\u3000branch"))
        assertEquals("", automaticTitleSeed("  \u3000\u00A0 "))
        assertEquals("𠀀中文", automaticTitleSeed("𠀀中文"))
    }
}
