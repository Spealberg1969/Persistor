package com.persistor

fun mb(bytes: Long) = tr(R.string.x_mb, "%.1f".format(bytes / 1048576.0))

fun subjectFor(template: String, zipName: String) =
    template.replace("{date}", zipName.removeSuffix(".zip"))

// Стандартная тема письма на всех языках приложения.
private val DEFAULT_SUBJECTS = setOf(
    "დოკუმენტები {date}",
    "Փաստաթղթեր {date}",
    "Ҳуҷҷатҳо {date}",
    "Resminamalar {date}",
    "Дакументы {date}",
    "Sənədlər {date}",
    "Hujjatlar {date}",
    "Құжаттар {date}",
    "Документтер {date}",
    "Dokumenty {date}",
    "Doiciméid {date}",
    "Sgrìobhainnean {date}",
    "Documenten {date}",
    "Dokumenter {date}",
    "Dokument {date}",
    "Skjöl {date}",
    "Skjøl {date}",
    "Asiakirjat {date}",
    "Dokumendid {date}",
    "Dokumenti {date}",
    "Dokumentai {date}",
    "Dokumentumok {date}",
    "Documente {date}",
    "書類 {date}",
    "Belgeler {date}",
    "Documenti {date}",
    "Documentos {date}",
    "Documents {date}",
    "Dokumen {date}",
    "Dokumente {date}",
    "Документи {date}",
    "Документы {date}",
    "מסמכים {date}",
    "مستندات {date}",
    "दस्तावेज़ {date}",
    "文档 {date}",
    "문서 {date}",
)

/** Нетронутую стандартную тему показывает на текущем языке, свою оставляет как есть. */
internal fun localizedSubject(saved: String): String =
    if (saved in DEFAULT_SUBJECTS) tr(R.string.subject_default) else saved
