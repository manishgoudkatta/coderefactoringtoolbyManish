package com.manish.codereview.model;

public record ReviewComment(
    String path,
    int line,
    Severity severity,
    ReviewCategory category,
    String message,
    String suggestion,
    String rule
) {}
