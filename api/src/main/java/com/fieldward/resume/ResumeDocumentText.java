package com.fieldward.resume;

import java.util.regex.Pattern;

/** Common SQL projection of a submitted version and its account-owned upload or OCR. */
public final class ResumeDocumentText {
    private ResumeDocumentText() {}

    public static final String UPLOAD_JOINS = """
            LEFT JOIN resume_uploads upload ON upload.account_id=version.account_id AND upload.request_id=version.upload_request_id
            LEFT JOIN mentor_document_ocr ocr ON ocr.account_id=version.account_id AND ocr.sha256=upload.sha256
            """;
    public static final String BODY = "COALESCE(NULLIF(upload.extracted_text,''),ocr.body,mentor_resume_body(version.content),'')";
    private static final Pattern EMAIL = Pattern.compile("(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\\.[a-z]{2,}");
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(?:\\+?86[ -]?)?1[3-9]\\d(?:[ -]?\\d){8}(?!\\d)");

    public static String redactContacts(String text) {
        return PHONE.matcher(EMAIL.matcher(text).replaceAll("[邮箱已隐藏]")).replaceAll("[手机号已隐藏]");
    }
}
