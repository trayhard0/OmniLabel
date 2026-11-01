package com.hackathon.backend.dto;

public record CreateLabelRequest(
        String name,
        String prompt,
        String icon,
        String gmailQuery
) {}

