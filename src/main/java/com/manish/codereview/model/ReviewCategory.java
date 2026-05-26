package com.manish.codereview.model;

import com.fasterxml.jackson.annotation.JsonValue;

public enum ReviewCategory {
    bug_risk("bug_risk"),
    security("security"),
    readability("readability"),
    performance("performance"),
    tests("tests"),
    style("style");

    private final String value;

    ReviewCategory(String value) {
        this.value = value;
    }

    @JsonValue
    public String getValue() {
        return value;
    }

    public static ReviewCategory fromString(String text) {
        for (ReviewCategory rc : ReviewCategory.values()) {
            if (rc.value.equalsIgnoreCase(text) || rc.name().equalsIgnoreCase(text)) {
                return rc;
            }
        }
        return readability; // fallback
    }
}
