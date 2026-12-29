package com.omnilabel.backend.dto;

import java.util.List;

public record CreateLabelRequest(
        String name,
        String prompt,
        String icon,
        String gmailQuery,
        List<String> exampleEmailIds
) {}
