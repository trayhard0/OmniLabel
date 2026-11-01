package com.hackathon.backend.dto;

public record EmailDto(
        String id,
        String from,
        String subject,
        String snippet,
        String date,
        long internalDate
) {
    public static final EmailDto EOF = new EmailDto("__EOF__", "", "", "", "", 0L);

    public EmailDto(String id, String from, String subject, String snippet, String date) {
        this(id, from, subject, snippet, date, 0L);
    }
}
