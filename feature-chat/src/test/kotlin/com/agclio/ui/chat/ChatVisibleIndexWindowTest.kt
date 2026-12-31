package com.agclio.ui.chat

import androidx.compose.foundation.lazy.LazyListItemInfo
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class ChatVisibleIndexWindowTest {
    private fun row(i: Int, start: Int, length: Int) = object : LazyListItemInfo {
        override val index = i
        override val offset = start
        override val size = length
        override val key: Any = i
        override val contentType: Any? = null
    }

    @Test fun singlePassMatchesPreviousVisibleSetAndExtrema() {
        val random = Random(18)
        repeat(1000) {
            val rows = List(random.nextInt(0, 25)) { row(random.nextInt(200), random.nextInt(-100, 200), random.nextInt(0, 100)) }
            val start = random.nextInt(-50, 50)
            val end = start + random.nextInt(1, 130)
            val scrolling = random.nextBoolean()
            val oldSet = rows.filter { it.offset < end && it.offset + it.size > start }.map { it.index }.toSet()
            assertEquals(ChatVisibleIndexWindow(oldSet, oldSet.minOrNull(), oldSet.maxOrNull(), scrolling),
                ChatVisibleIndexWindow.from(rows, start, end, scrolling))
        }
    }
}
