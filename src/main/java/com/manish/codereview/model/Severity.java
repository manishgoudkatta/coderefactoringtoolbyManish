package com.manish.codereview.model;

import com.fasterxml.jackson.annotation.JsonValue;

public enum Severity {
    critical("critical"),
    high("high"),
    medium("medium"),
    low("low"),
    info("info");

    private final String value;

    Severity(String value) {
        this.value = value;
    }

    @JsonValue
    public String getValue() {
        return value;
    }

    public static Severity fromString(String text) {
        for (Severity s : Severity.values()) {
            if (s.value.equalsIgnoreCase(text)) {
                return s;
            }
        }
        return medium; // fallback
    }
}
