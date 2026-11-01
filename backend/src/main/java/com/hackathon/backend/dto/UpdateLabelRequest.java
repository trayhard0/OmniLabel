package com.hackathon.backend.dto;

public record UpdateLabelRequest(
        String name,
        String prompt,
        String icon,
        String gmailQuery,
        Boolean resetModel,
        Boolean clearExistingEmails
) {
    public boolean isResetModel() {
        return resetModel != null && resetModel;
    }

    public boolean isClearExistingEmails() {
        return clearExistingEmails != null && clearExistingEmails;
    }
}
