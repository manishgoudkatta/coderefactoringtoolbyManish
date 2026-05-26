package com.manish.codereview.model;

import java.util.List;

public record PRReview(
    int prNumber,
    String repoFullName,
    List<ReviewComment> comments,
    String summary,
    int mergeSafetyScore,
    int analyzerFindings,
    int llmTokensUsed
) {}
