package cz.pizavo.omnisign.domain.model.validation

import cz.pizavo.omnisign.domain.model.parameters.RawReportFormat

/**
 * Supported formats for exporting a [ValidationReport] to a file.
 *
 * Each entry carries a conventional [extension] for the saved file and a [fileStem]
 * identifying the report kind within a generated file name. The name and description
 * a UI shows for an entry belong to the UI, in its language: the desktop and web
 * export menu reads them from its string resources.
 *
 * @property extension Conventional file extension (without a leading dot).
 * @property fileStem Report-kind segment used in default file names, e.g. `report`
 *   for [TXT]/[JSON] or `simple` for [XML_SIMPLE]. Keeps the four XML variants distinct.
 * @property rawReportFormat When non-null, exporting in this format requires the
 *   corresponding raw DSS report stored in [ValidationReport.rawReports].
 */
enum class ReportExportFormat(
    val extension: String,
    val fileStem: String,
    val rawReportFormat: RawReportFormat? = null,
) {
    /**
     * Plain-text human-readable summary generated from the domain model.
     */
    TXT(
        extension = "txt",
        fileStem = "report",
    ),

    /**
     * Structured JSON representation of the domain [ValidationReport].
     */
    JSON(
        extension = "json",
        fileStem = "report",
    ),

    /**
     * ETSI EN 319 102-1 detailed report XML produced by the DSS library.
     */
    XML_DETAILED(
        extension = "xml",
        fileStem = "detailed",
        rawReportFormat = RawReportFormat.XML_DETAILED,
    ),

    /**
     * DSS simple report XML — a concise summary suitable for human-readable tooling.
     */
    XML_SIMPLE(
        extension = "xml",
        fileStem = "simple",
        rawReportFormat = RawReportFormat.XML_SIMPLE,
    ),

    /**
     * DSS diagnostic data XML — full low-level cryptographic evidence.
     */
    XML_DIAGNOSTIC(
        extension = "xml",
        fileStem = "diagnostic",
        rawReportFormat = RawReportFormat.XML_DIAGNOSTIC,
    ),

    /**
     * ETSI TS 119 102-2 signature validation report (SVR) XML.
     */
    XML_ETSI(
        extension = "xml",
        fileStem = "etsi",
        rawReportFormat = RawReportFormat.XML_ETSI,
    ),
    ;

    /**
     * Build the default save name (without the trailing [extension]) for a report exported
     * from the document named [documentName]. The source name's directory and extension are
     * dropped and the [fileStem] is appended, so "contract.pdf" with [XML_SIMPLE] yields
     * "contract.simple". A blank source name falls back to "validation-report".
     */
    fun suggestedBaseName(documentName: String): String {
        val fileName = documentName.substringAfterLast('/').substringAfterLast('\\')
        val base = fileName.substringBeforeLast('.', fileName).trim().ifBlank { "validation-report" }
        return "$base.$fileStem"
    }
}
