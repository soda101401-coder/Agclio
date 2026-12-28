package com.agclio.ui.ide

import com.agclio.data.daemon.*
import io.github.rosemoe.sora.lang.diagnostic.DiagnosticRegion

internal fun CodeEditorView.clearLspDiagnostics(path:String){
    if(currentFilePath()==path)setLspDiagnostics(emptyList())
}
internal fun CodeEditorView.applyLspDiagnostics(path:String,expectedText:String,diagnostics:List<LspDiagnostic>){
    if(currentFilePath()!=path || getText()!=expectedText){clearLspDiagnostics(path);return}
    val content=editor.text
    val regions=mutableListOf<DiagnosticRegion>()
    diagnostics.forEach { diagnostic->
        val r=diagnostic.range
        if(!LspPositionCodec.validRange(expectedText,r))return@forEach
        val start=content.indexer.getCharIndex(r.start.line,r.start.character)
        val end=content.indexer.getCharIndex(r.end.line,r.end.character).coerceAtLeast(start+1).coerceAtMost(content.length)
        if(start>=end)return@forEach
        val severity=when(diagnostic.severity){
            1->DiagnosticRegion.SEVERITY_ERROR;2->DiagnosticRegion.SEVERITY_WARNING;else->DiagnosticRegion.SEVERITY_TYPO
        }
        regions.add(DiagnosticRegion(start,end,severity))
    }
    setLspDiagnostics(regions)
}
/** Explicit selected completion only. Never apply an edit captured for a stale buffer or cursor. */
internal fun CodeEditorView.applyLspCompletion(path:String,expectedText:String,position:LspPosition,item:LspCompletion):Boolean{
    if(currentFilePath()!=path || isReadOnly || getText()!=expectedText ||
        editor.cursor.leftLine!=position.line || editor.cursor.leftColumn!=position.character)return false
    val lines=expectedText.split('\n')
    val line=lines.getOrNull(position.line)?.removeSuffix("\r")?:return false
    if(position.character !in 0..line.length)return false
    val range=item.range?:run{
        var start=position.character
        while(start>0 && (line[start-1].isLetterOrDigit()||line[start-1]=='_'))start--
        val prefix=line.substring(start,position.character)
        if(!item.insertText.startsWith(prefix))start=position.character
        LspRange(LspPosition(position.line,start),position)
    }
    if(!LspPositionCodec.validRange(expectedText,range))return false
    editor.text.replace(range.start.line,range.start.character,range.end.line,range.end.character,item.insertText)
    val inserted=item.insertText.split('\n')
    val lineAfter=range.start.line+inserted.size-1
    val columnAfter=(if(inserted.size==1)range.start.character else 0)+inserted.last().removeSuffix("\r").length
    editor.setSelection(lineAfter,columnAfter.coerceAtMost(editor.text.getColumnCount(lineAfter)))
    editor.ensureSelectionVisible()
    flushPendingContent()
    return true
}
