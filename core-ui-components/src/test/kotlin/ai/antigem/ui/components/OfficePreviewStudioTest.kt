package ai.antigem.ui.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class OfficePreviewStudioTest {

    @Test
    fun extractMarkdownTables_extractsMultipleTablesWithHeadingNames() {
        val md = """
            # Q4 计划
            
            ## 预算明细
            | 项目 | 单价 | 数量 |
            | --- | --- | --- |
            | 服务器 | 1280 | 4 |
            | API | 3600 | 2 |
            
            ## 排期
            | 阶段 | 状态 |
            | --- | --- |
            | Phase 1 | 完成 |
        """.trimIndent()

        val tables = extractMarkdownTables(md)
        assertEquals(2, tables.size)
        assertEquals("预算明细", tables[0].name)
        assertEquals(3, tables[0].rows.size)
        assertEquals(listOf("项目", "单价", "数量"), tables[0].rows[0])
        assertEquals("排期", tables[1].name)
        assertEquals(2, tables[1].rows.size)
    }

    @Test
    fun extractOfficeDocumentTitle_usesFirstHeadingOrFallback() {
        assertEquals("Q4 架构方案", extractOfficeDocumentTitle("# Q4 架构方案\n正文内容", "文档"))
        assertEquals("默认文档", extractOfficeDocumentTitle("   \n", "默认文档"))
    }

    @Test
    fun buildExcelSpreadsheetXml_andCsv_preserveValuesAndTypes() {
        val sheet = OfficeSheetData(
            name = "预算表",
            rows = listOf(
                listOf("项目", "金额"),
                listOf("云服务器", "5120")
            )
        )
        val xml = buildExcelSpreadsheetXml(sheet)
        assertTrue(xml.contains("""ss:Name="预算表""""))
        assertTrue(xml.contains("""<Data ss:Type="Number">5120</Data>"""))
        assertTrue(xml.contains("""<Data ss:Type="String">云服务器</Data>"""))

        val csv = buildCsvContent(sheet)
        assertTrue(csv.startsWith("\uFEFF"))
        assertTrue(csv.contains("项目,金额\n云服务器,5120"))
    }

    @Test
    fun detectOfficeArtifactKind_matchesDedicatedAndCsvFences() {
        assertEquals(OfficeArtifactKind.EXCEL, detectOfficeArtifactKind("office-sheet"))
        assertEquals(OfficeArtifactKind.EXCEL, detectOfficeArtifactKind("CSV"))
        assertEquals(OfficeArtifactKind.WORD, detectOfficeArtifactKind("office-doc"))
        assertEquals(OfficeArtifactKind.WORD, detectOfficeArtifactKind("docx"))
        assertEquals(null, detectOfficeArtifactKind("kotlin"))
    }

    @Test
    fun extractOfficeSheets_parsesCsvFallbackWhenNoMarkdownTable() {
        val sheets = extractOfficeSheets("模块,预算,负责人\nAndroid,18.5,林晨\nRust,14.0,周航", "csv")
        assertEquals(1, sheets.size)
        assertEquals(3, sheets.first().rows.size)
        assertEquals(listOf("Android", "18.5", "林晨"), sheets.first().rows[1])
    }
}
