package com.agclio.ui.components

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.buildAnnotatedString
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MarkdownDecorationLayoutTest {
    @Test fun equalLengthOrOldRangesCannotReuseLayout() {
        val text = buildAnnotatedString {
            append("AB"); addStringAnnotation("decoration", "x", 0, 1)
        }
        val same = buildAnnotatedString {
            append("AB"); addStringAnnotation("decoration", "x", 0, 1)
        }
        val differentRange = buildAnnotatedString {
            append("AB"); addStringAnnotation("decoration", "x", 1, 2)
        }
        val layoutWithLinkStyle = buildAnnotatedString {
            append(same); addStyle(SpanStyle(fontWeight = FontWeight.Bold), 0, 1)
        }
        assertTrue(inlineDecorationLayoutMatches(text, same, same))
        assertTrue(inlineDecorationLayoutMatches(text, same, layoutWithLinkStyle))
        assertFalse(inlineDecorationLayoutMatches(text, differentRange, same))
        assertFalse(inlineDecorationLayoutMatches(text, text, AnnotatedString("CD")))
        assertFalse(inlineDecorationLayoutMatches(AnnotatedString(""), AnnotatedString(""), AnnotatedString("")))
    }
}
