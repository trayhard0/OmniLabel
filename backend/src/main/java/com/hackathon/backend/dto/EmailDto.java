package com.hackathon.backend.dto;

public record EmailDto(
        String id,
        String from,
        String subject,
        String snippet,
        String date,
        long internalDate,
        boolean isPromotional
) {
    public static final EmailDto EOF = new EmailDto("__EOF__", "", "", "", "", 0L, false);

    public EmailDto(String id, String from, String subject, String snippet, String date, long internalDate) {
        this(id, from, subject, snippet, date, internalDate, false);
    }

    public EmailDto(String id, String from, String subject, String snippet, String date) {
        this(id, from, subject, snippet, date, 0L, false);
    }
}
